/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch._types.Script
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.json.JsonData
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndexSettings
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider.Companion.TYPE
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap

/**
 * The event search Sink of one aggregate type: writes each commit the
 * sink subscription hands it as one stream document ([ElasticsearchEventDocuments]) of the type's events index
 * ([ElasticsearchNames.events], [ElasticsearchEventIndex]), which the `events` queries of an Elasticsearch store read.
 *
 * - **Batch**: one `_bulk` request per [write], every record a `create` of its document. The sink subscription hands
 *   [write] the records of every aggregate's commits waiting together, at most [maxBatch] ([Sink.maxBatch]), so a
 *   sustained load is written in a few large requests instead of one per commit, and one stamp per aggregate whose
 *   attributes changed serves the whole write.
 * - **Idempotent by id**: a document's id is the commit's identity ([ElasticsearchNames.streamId]: tenant, aggregate
 *   id and version), and a record written before is answered `409` by its `create`, which counts as written: a
 *   record written again changes nothing, whether a retry, a replay or an old owner of the partition writes it.
 * - **Durable on return**: Elasticsearch answers a bulk request once each document is in its shard's translog. A
 *   write does not wait for the next refresh (searches see it within the index's refresh interval, 1 s by default),
 *   unless the store's `refresh` is `true` (an immediate refresh, for tests): waiting for one would hold each
 *   aggregate's next commit for up to the interval.
 * - **Failure**: a request that fails, or any item it did not write, fails the call ([write], [stampAll]) as the
 *   store's other writes fail ([ElasticsearchFailures.itemFailure]), the item a retry may get past soonest deciding:
 *   an unavailable cluster (`502`, `503`, `504`, a connection failure) as a [StorageUnavailableException], which the
 *   runtime classifies systemic; a rejection (`429`, a full queue) as a [StorageBusyException], backpressure; a
 *   document refused (`400`) as a [StorageRefusedException], which parks its aggregate; any other as an
 *   [IllegalStateException]. A conflict an update's retries did not get past fails as a [StorageUnavailableException]
 *   too, where the store's guarded writes answer it themselves: the stamp's retry reads the document again. The
 *   records a failed write wrote stay; the retry's `create`s of them answer `409`.
 *
 * - **Access attributes**: a document holds its record's attributes with the version they are of
 *   ([StateEventRecord.accessVersion]). After a write, each record whose attributes differ from those of the
 *   aggregate's stream before it (the record before it in the write, the last one this Sink wrote of the aggregate,
 *   [capacity] of them remembered, or else that stream's document) stamps them over the aggregate's earlier
 *   documents ([stamp]), the last such record of each aggregate only. A stamp writes each document by id, read in real
 *   time ([stampAll]), so the documents just written are among them without a refresh. Records are written in log
 *   order, so the Sink follows the history it writes as the log does
 *   ([me.ahoo.wow.spi.access.AccessStamps]): a record read before a stamp of the log and one read after it differ,
 *   and the later version wins.
 *
 * The index is an alias of one concrete index ([ElasticsearchIndices]), made sure of before the first write as the
 * store's DDL mode says (`auto` creates the pair, `validate` requires it, `none` assumes it), and its primary waited
 * for, as the snapshot indices are. Every `_bulk` carries `require_alias`, so a write to a missing alias is refused,
 * naming it, instead of having Elasticsearch create an index with a mapping it guesses; under `auto` the next write
 * creates the pair again, with a warning. A stamp's updates by id reach the alias's write index alone, so the alias
 * holds one index: `auto` and `validate` refuse an alias of several, and under `none` nothing checks it.
 */
@InternalWowApi
class ElasticsearchEventSink internal constructor(
    private val client: ElasticsearchAsyncClient,
    names: ElasticsearchNames,
    val type: AggregateType,
    private val ddl: Ddl,
    private val refresh: Refresh?,
    private val capacity: Int = DEFAULT_CAPACITY,
    /** The most records one write takes, one `_bulk` request: see [Sink.maxBatch]. */
    override val maxBatch: Int = DEFAULT_MAX_BATCH,
    /** One-shot advisory server version check run on first preparation. */
    private val checkServerVersion: suspend () -> Unit = {},
    private val indexSettings: ElasticsearchIndexSettings = ElasticsearchIndexSettings.DEFAULT,
) : Sink,
    AccessStamps {
    init {
        require(maxBatch >= 1) { "A write takes at least one record." }
    }

    /** The type's events index. */
    val index: String = names.events(type.context, type.name)

    private val indices = ElasticsearchIndices(client, indexSettings)

    @Volatile
    private var ensured = false

    /** The last record this Sink wrote of each aggregate: its version and its attributes. */
    private val last = object : LinkedHashMap<AggregateRef, Pair<Int, Map<String, Any?>?>>(INITIAL, LOAD, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AggregateRef, Pair<Int, Map<String, Any?>?>>) =
            size > capacity
    }

    /** Incremented under [last] whenever [forget] or [stampAll] invalidates remembered attributes. */
    private var memoryEpoch: Long = 0L

    /** Whether an access walk of [type] is pending: while true, [last] is bypassed and not populated. */
    @Volatile
    private var walkPending: () -> Boolean = { false }

    override fun observeWalk(pending: () -> Boolean) {
        walkPending = pending
        if (pending()) {
            synchronized(last) {
                memoryEpoch++
                last.clear()
            }
        }
    }

    override fun forget(type: AggregateType) {
        if (type == this.type) {
            synchronized(last) {
                memoryEpoch++
                last.clear()
            }
        }
    }

    override suspend fun write(records: List<StateEventRecord>) {
        if (records.isNotEmpty()) {
            records.forEach { record ->
                require(record.ref.type == type) { "The Sink of $type does not write ${record.ref}." }
            }
            // A record written before is answered 409 by its create: written.
            bulk(records.map(::create), "streams") { it.status() == ElasticsearchFailures.CONFLICT }
        }
        follow(records)
    }

    /** Stamps the attributes of each aggregate whose records changed them over its earlier documents; see the class. */
    private suspend fun follow(records: List<StateEventRecord>) {
        val pending = walkPending()
        val startedEpoch = synchronized(last) { memoryEpoch }
        val before = beforeOf(records, pending)
        val changed = LinkedHashMap<AggregateRef, StateEventRecord>()
        records.forEach { record ->
            val access = record.access
            if (access != null && record.version > 1 && before[record.ref] != access) {
                changed[record.ref] = record
            }
            before[record.ref] = access
        }
        synchronized(last) {
            if (!walkPending() && memoryEpoch == startedEpoch) {
                records.forEach { last[it.ref] = it.version to it.access }
            } else {
                records.forEach { last.remove(it.ref) }
            }
        }
        changed.values.forEach { record ->
            stamp(record.ref, checkNotNull(record.access), record.accessVersion ?: record.version, 1, record.version)
        }
    }

    /**
     * The attributes of the stream before the first record of each aggregate in [records]: the last record this Sink
     * wrote of it when that is the one and no access walk is [pending], else that stream's document, read in one
     * `mget`; null for none. A document the `mget` could not read (a failure item) fails the write as
     * [ElasticsearchFailures.readFailure] tells it, naming its aggregate and the failure's type, never its reason: a
     * shard not ready or a node gone is retried, as a failed request is, rather than stamped from attributes it did
     * not read; one no retry clears stays a defect (#9828).
     */
    private suspend fun beforeOf(
        records: List<StateEventRecord>,
        pending: Boolean,
    ): MutableMap<AggregateRef, Map<String, Any?>?> {
        val firsts = records.distinctBy { it.ref }.filter { it.version > 1 }
        val before = HashMap<AggregateRef, Map<String, Any?>?>()
        val unknown = ArrayList<StateEventRecord>()
        if (pending) {
            unknown += firsts
        } else {
            synchronized(last) {
                firsts.forEach { record ->
                    val seen = last[record.ref]
                    if (seen != null && seen.first == record.version - 1) {
                        before[record.ref] = seen.second
                    } else {
                        unknown += record
                    }
                }
            }
        }
        if (unknown.isEmpty()) return before
        val ids = unknown.map { ElasticsearchNames.streamId(it.ref, it.version - 1) }
        val response = whenShardReady {
            client.mget({ it.index(index).ids(ids).sourceIncludes(EventStreamFields.ACCESS) }, ObjectNode::class.java)
                .awaitElasticsearch()
        }
        response.docs().zip(unknown).forEach { (doc, record) ->
            if (doc.isFailure) {
                throw ElasticsearchFailures.readFailure(
                    "the stream of ${record.ref} before version ${record.version}",
                    doc.failure().error().type(),
                )
            }
            before[record.ref] = doc.result().source()?.get(EventStreamFields.ACCESS)?.let(AccessValues::of)
        }
        return before
    }

    /** Writes [access] as of [asOf] over the documents of [ref] from [from] until [until]: [stampAll] of one stamp. */
    override suspend fun stamp(ref: AggregateRef, access: Map<String, Any?>, asOf: Int, from: Int, until: Int): Int =
        stampAll(listOf(AccessStamp(ref, access, asOf, from, until)))

    /**
     * Writes each of [stamps] over its documents, each by its id ([ElasticsearchNames.streamId]): `_bulk` requests of
     * at most [maxBatch] `update`s, each guarded in its script, which writes a document that has no
     * [ElasticsearchEventIndex.ACCESS_VERSION], one before the stamp's `asOf`, or `asOf` with other attributes (a new
     * model's). Returns how many it wrote.
     *
     * - **Every write that returned**: an update reads its document in real time on its primary, searchable or not,
     *   so a stamp writes every stream of its range whose write returned before it began, at `refresh: none` and
     *   from any node (#7546). At the store's default refresh it asks for none, which under write load would add a
     *   segment a stamp; at `immediate` (for tests) each of its requests refreshes, as every write does. A version
     *   the index does not hold is passed over (`document_missing_exception`): its write has not returned, and its
     *   record carries the attributes its log held when the Sink read it. An update reaches the alias's write index
     *   alone, so a document of another index behind the alias would be passed over as well: see the class.
     * - **Never older**: the Sink writes a document with `create` only, which never replaces one, and an update writes
     *   over the document it read, by its sequence number: a document another write changed meanwhile is read and
     *   decided again, [MAX_STAMP_RUNS] times at most, then the stamp fails as transient and its retry writes only
     *   what the guard finds still to write. So of two stamps the later wins whatever their order, and two stamps of
     *   one document in one request are applied in their order, each under the guard.
     */
    override suspend fun stampAll(stamps: List<AccessStamp>): Int {
        val ranges = stamps.filter { it.from < it.until }
        ranges.forEach { require(it.ref.type == type) { "The Sink of $type does not stamp ${it.ref}." } }
        if (ranges.isNotEmpty()) {
            synchronized(last) {
                memoryEpoch++
                ranges.forEach { stamp ->
                    val remembered = last[stamp.ref]
                    if (remembered != null && remembered.first in stamp.from until stamp.until) {
                        last.remove(stamp.ref)
                    }
                }
            }
        }
        return ranges.asSequence()
            .flatMap { stamp ->
                val script = scriptOf(stamp)
                (stamp.from until stamp.until).asSequence().map { version -> update(stamp.ref, version, script) }
            }
            .chunked(maxBatch)
            .sumOf { updates -> bulk(updates, "access stamps", ::unheld).count { it.result() == UPDATED } }
    }

    /** The script of [stamp]: [STAMP_SCRIPT] with its attributes and the version they are of. */
    private fun scriptOf(stamp: AccessStamp): Script = Script.of { script ->
        script.source { it.scriptString(STAMP_SCRIPT) }.params(
            mapOf(
                ACCESS_PARAM to JsonData.of(stamp.access),
                PRESENT_PARAM to JsonData.of(ElasticsearchAccessPresence.of(stamp.access)),
                NULLS_PARAM to JsonData.of(ElasticsearchAccessPresence.nulls(stamp.access)),
                AS_OF_PARAM to JsonData.of(stamp.asOf),
            ),
        )
    }

    /** The update of the document of [ref] at [version] by [script]. */
    private fun update(ref: AggregateRef, version: Int, script: Script): BulkOperation = BulkOperation.of { operation ->
        operation.update<ObjectNode, ObjectNode> { update ->
            update.id(ElasticsearchNames.streamId(ref, version))
                .retryOnConflict(MAX_STAMP_RUNS)
                .action { it.script(script) }
        }
    }

    /** Whether [item] is an update of a document the index does not hold: a version not written yet, passed over. */
    private fun unheld(item: BulkResponseItem): Boolean =
        item.status() == ElasticsearchFailures.NOT_FOUND && item.error()?.type() == DOCUMENT_MISSING

    /**
     * Sends [operations], which write [what], in one `_bulk` request at the store's refresh; its items, each one done
     * or [passed] over. Any other item fails the request as the class says, a missing alias first.
     */
    private suspend fun bulk(
        operations: List<BulkOperation>,
        what: String,
        passed: (BulkResponseItem) -> Boolean,
    ): List<BulkResponseItem> {
        prepare()
        val request = BulkRequest.of { bulk ->
            bulk.index(index).requireAlias(true)
            refresh?.let(bulk::refresh)
            bulk.operations(operations)
        }
        val response = whenShardReady { client.bulk(request).awaitElasticsearch() }
        if (!response.errors()) return response.items()
        val failed = response.items().mapNotNull { item ->
            item.error()?.takeUnless { passed(item) }?.let { item to it }
        }
        if (failed.isEmpty()) return response.items()
        if (failed.any { (item, error) -> ElasticsearchFailures.isMissingAlias(item.status(), error.type()) }) {
            forget()
            throw IllegalStateException(ElasticsearchIndices.missingAlias(index))
        }
        val reported = failed.take(MAX_REPORTED).joinToString("; ") { (item, error) ->
            "${item.id()}: ${item.status()} ${error.type()}"
        }
        val failure = "${failed.size} of ${operations.size} $what the Elasticsearch Sink of $type wrote to [$index] " +
            "($reported)"
        val (item, error) = failed.minBy { (item) -> rankOf(item.status()) }
        throw if (item.status() == ElasticsearchFailures.CONFLICT) {
            StorageUnavailableException("Elasticsearch answered ${item.status()} for $failure: ${error.type()}")
        } else {
            ElasticsearchFailures.itemFailure(item.status(), failure, error.type())
        }
    }

    /**
     * Which failed item decides a request's failure, the lowest first: one a retry may get past soonest. An
     * unavailable cluster or a conflict left after an update's retries, then a rejection, then a refused document.
     */
    private fun rankOf(status: Int): Int = when (status) {
        ElasticsearchFailures.TOO_MANY_REQUESTS -> RANK_REJECTED
        ElasticsearchFailures.BAD_REQUEST -> RANK_REFUSED
        ElasticsearchFailures.CONFLICT -> RANK_UNAVAILABLE
        else -> if (ElasticsearchFailures.isTransient(status)) RANK_UNAVAILABLE else RANK_OTHER
    }

    /**
     * Forgets that the events index was made sure of: its alias is gone (deleted under a running node, or never
     * created under `none`), and the next write makes sure of it again, which under `auto` creates the pair afresh.
     */
    private fun forget() {
        ensured = false
        if (ddl.creates) {
            logger.warn {
                "The Elasticsearch alias [$index] is missing, its index deleted under a running node: ddl auto " +
                    "creates it again at the next write, empty, and the streams it held come back only when its " +
                    "sink's subscription starts again from the beginning."
            }
        }
    }

    /** Makes sure of the events index, once, as the DDL mode says. */
    suspend fun prepare() {
        checkServerVersion()
        if (ensured) return
        indices.ensure(
            index,
            ElasticsearchEventIndex.KIND,
            ElasticsearchEventIndex.FORMAT,
            ElasticsearchEventIndex.DEFINITION,
            ddl,
        )
        ensured = true
    }

    private fun create(record: StateEventRecord): BulkOperation = BulkOperation.of { operation ->
        operation.create<ObjectNode> {
            it.id(ElasticsearchNames.streamId(record.ref, record.version))
                .document(ElasticsearchEventDocuments.document(record))
        }
    }

    override fun toString(): String = "ElasticsearchEventSink($index)"

    @InternalWowApi
    companion object {
        /** The aggregates whose last record a Sink remembers by default. */
        const val DEFAULT_CAPACITY: Int = 100_000

        /**
         * The records one write takes by default: a `_bulk` of this many stream documents, sized, as the ClickHouse
         * Sink's batch, for a write to fit the subscription handler's timeout.
         */
        const val DEFAULT_MAX_BATCH: Int = 1_000

        private const val MAX_REPORTED = 3
        private const val RANK_UNAVAILABLE = 0
        private const val RANK_REJECTED = 1
        private const val RANK_REFUSED = 2
        private const val RANK_OTHER = 3
        private const val MAX_STAMP_RUNS = 5
        private const val INITIAL = 16
        private const val LOAD = 0.75f
        private const val ACCESS_PARAM = "access"
        private const val AS_OF_PARAM = "asOf"
        private const val PRESENT_PARAM = "present"
        private const val PRESENT = ElasticsearchAccessPresence.FIELD
        private const val NULLS_PARAM = "nulls"
        private const val NULLS = ElasticsearchAccessPresence.NULL_FIELD
        private const val ACCESS_VERSION = ElasticsearchEventIndex.ACCESS_VERSION

        /** The result of an update that wrote its document; one its script left as it was is a `noop`. */
        private const val UPDATED = "updated"

        /** The error of an update of a document the index does not hold. */
        private const val DOCUMENT_MISSING = "document_missing_exception"

        /** The guard of a stamp on the document it writes: see [stampAll]. */
        private const val STAMP_SCRIPT =
            "def stamped = ctx._source.$ACCESS_VERSION; " +
                "if (stamped == null || stamped < params.$AS_OF_PARAM || " +
                "(stamped == params.$AS_OF_PARAM && ctx._source.${EventStreamFields.ACCESS} != params.$ACCESS_PARAM)) " +
                "{ ctx._source.${EventStreamFields.ACCESS} = params.$ACCESS_PARAM; " +
                "ctx._source.$PRESENT = params.$PRESENT_PARAM; " +
                "ctx._source.$NULLS = params.$NULLS_PARAM; " +
                "ctx._source.$ACCESS_VERSION = params.$AS_OF_PARAM; } else { ctx.op = 'noop'; }"
    }
}

/**
 * The event search Sinks of one Elasticsearch store: [sinkOf] gives the [ElasticsearchEventSink] of
 * an aggregate type, its index in the store's names (`index-prefix`), created as the store's DDL mode says. The host
 * assembles them as the published streams' sinks, each a sink subscription named `wow.elasticsearch-sink.<aggregate>`
 * ([PROCESSOR]).
 */
@InternalWowApi
class ElasticsearchEventSinks internal constructor(private val store: ElasticsearchStore) {
    private val sinks = ConcurrentHashMap<AggregateType, ElasticsearchEventSink>()

    /** The Sink of [aggregate] of [context]. */
    fun sinkOf(context: String, aggregate: String): ElasticsearchEventSink =
        sinks.computeIfAbsent(AggregateType(context, aggregate)) { type ->
            ElasticsearchEventSink(
                store.client,
                store.names,
                type,
                store.config.ddl,
                sinkRefresh(store.refresh),
                checkServerVersion = store::checkServerVersionOnce,
                indexSettings = store.indexSettings,
            )
        }

    override fun toString(): String = "ElasticsearchEventSinks(${store.name})"

    @InternalWowApi
    companion object {
        /** The processor name of the event search Sink's subscriptions: `wow.elasticsearch-sink.<aggregate>`. */
        const val PROCESSOR: String = "wow.elasticsearch-sink"

        /**
         * The processor name of the Sink's subscriptions in [generation] (a store's `sink.generation`): [PROCESSOR] in
         * the first, so that nothing is renamed, and `wow.elasticsearch-sink@<generation>` from the second on, a
         * new subscription that writes the store's events indices again from the beginning of the log (#7097).
         */
        @JvmStatic
        fun processorOf(generation: Int): String {
            require(generation >= 1) { "A sink generation is 1 or more, not $generation." }
            return if (generation == 1) PROCESSOR else "$PROCESSOR@$generation"
        }

        /**
         * The Sinks of the cluster [restClient] reaches, their indices named with [indexPrefix] as a store's
         * `index-prefix` names them, made sure of as [ddl] says: a tool's, outside a host's stores.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            restClient: Rest5Client,
            indexPrefix: String = "",
            ddl: Ddl = Ddl.AUTO
        ): ElasticsearchEventSinks =
            ElasticsearchEventSinks(
                ElasticsearchStore(
                    StoreConfig(TYPE, TYPE, ddl),
                    restClient,
                    ElasticsearchNames(indexPrefix),
                ),
            )

        /** The Sinks of [store], a store of type `elasticsearch`. */
        @JvmStatic
        fun of(store: Store): ElasticsearchEventSinks {
            require(store is ElasticsearchStore) { "${store.name} is not an Elasticsearch store." }
            return ElasticsearchEventSinks(store)
        }

        /** The refresh a Sink's write asks for: only the store's immediate one (see [ElasticsearchEventSink]). */
        internal fun sinkRefresh(refresh: Refresh): Refresh? = refresh.takeIf { it == Refresh.True }
    }
}

private val logger = KotlinLogging.logger {}
