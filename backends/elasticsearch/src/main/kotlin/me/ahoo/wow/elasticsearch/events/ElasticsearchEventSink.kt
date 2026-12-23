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
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.get.GetResult
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider.Companion.TYPE
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments.Stamped
import me.ahoo.wow.elasticsearch.query.orTooMuch
import me.ahoo.wow.elasticsearch.query.smallerPage
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import tools.jackson.databind.node.ObjectNode
import java.util.IdentityHashMap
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
 *   [IllegalStateException]. A conflict a stamp did not get past fails as a [StorageUnavailableException] too, where
 *   the store's guarded writes answer it themselves: the stamp's retry reads the document again. The records a failed
 *   write wrote stay; the retry's `create`s of them answer `409`.
 *
 * - **Access attributes**: a document holds the attributes of the latest version ([StateEventRecord.accessVersion]),
 *   also when its record is read again or a stamp was cut short. After a write, a record stamps its attributes over
 *   the aggregate's earlier documents ([stampAll], the last such record of each aggregate only) when the stream before
 *   it still owes them ([owes]): its commit changed them, or the log had them stamped as of a later version when it
 *   was read, and that stream holds an earlier one's. That stream is the record before it in the write, the last one
 *   this Sink wrote of the aggregate ([capacity] of them remembered), or else its document. A record of a later
 *   version's attributes whose document was there already stamps that one too: its `409` does not say which it holds,
 *   so the document is looked at. A log read again with nothing to stamp costs its writes and, for the documents of
 *   such records, one look a write. A stamp reads each document by id, in real time, so the documents just written
 *   are among them without a refresh.
 *
 * The index is an alias of one concrete index ([ElasticsearchIndices]), made sure of before the first write as the
 * store's DDL mode says (`auto` creates the pair, `validate` requires it, `none` assumes it), and its primary waited
 * for, as the snapshot indices are. Every `_bulk` carries `require_alias`, so a write to a missing alias is refused,
 * naming it, instead of having Elasticsearch create an index with a mapping it guesses; under `auto` the next write
 * creates the pair again, with a warning. Elasticsearch reads no document by id through an alias of several indices, so
 * the alias holds one: `auto` and `validate` refuse any other, and under `none` a stamp through one fails.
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
) : Sink,
    AccessStamps {
    init {
        require(maxBatch >= 1) { "A write takes at least one record." }
    }

    /** The type's events index. */
    val index: String = names.events(type.context, type.name)

    private val indices = ElasticsearchIndices(client)

    @Volatile
    private var ensured = false

    /** The last record this Sink wrote of each aggregate: its version and its attributes. */
    private val last = object : LinkedHashMap<AggregateRef, Pair<Int, Stamped>>(INITIAL, LOAD, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AggregateRef, Pair<Int, Stamped>>) =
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
        if (records.isEmpty()) return
        records.forEach { record ->
            require(record.ref.type == type) { "The Sink of $type does not write ${record.ref}." }
        }
        // A record written before is answered 409 by its create: written.
        val items = bulk(records.map(::create), "streams")
        val again = records.zip(items) { record, item ->
            record.takeIf { item.status() == ElasticsearchFailures.CONFLICT && it.asOf > it.version }
        }
        follow(records, again.filterNotNull())
    }

    /** The version the attributes of this record are of. */
    private val StateEventRecord.asOf: Int get() = accessVersion ?: version

    /**
     * Stamps the attributes of each aggregate's records over the documents that still owe them; see the class. [again]
     * are the records of a later version's attributes whose documents were there already.
     */
    private suspend fun follow(records: List<StateEventRecord>, again: List<StateEventRecord>) {
        val pending = walkPending()
        val startedEpoch = synchronized(last) { memoryEpoch }
        val firsts = records.distinctBy { it.ref }.filter { it.version > 1 }
        val before = if (pending) HashMap() else remembered(firsts)
        val unknown = firsts.filterNot { it.ref in before }
        val held = heldOf(unknown.map { it.ref to it.version - 1 } + again.map { it.ref to it.version })
        unknown.zip(held) { record, stamped -> before[record.ref] = stamped }
        val own = again.zip(held.drop(unknown.size)).toMap(IdentityHashMap())
        val changed = LinkedHashMap<AggregateRef, AccessStamp>()
        records.forEach { record ->
            val reread = record in own
            val earlierOwe = record.version > 1 && record.owes(before[record.ref])
            if (earlierOwe || (reread && record.owes(own[record]))) {
                val until = if (reread) record.version + 1 else record.version
                changed[record.ref] = AccessStamp(record.ref, checkNotNull(record.access), record.asOf, 1, until)
            }
            before[record.ref] = Stamped(record.access, record.accessVersion)
        }
        synchronized(last) {
            if (!walkPending() && memoryEpoch == startedEpoch) {
                records.forEach { last[it.ref] = it.version to Stamped(it.access, it.accessVersion) }
            } else {
                records.forEach { last.remove(it.ref) }
            }
        }
        stampAll(changed.values.toList())
    }

    /**
     * Whether the documents up to one that holds [held], or that the index lacks (null), still owe this record's
     * attributes: as [Stamped.owes] tells, but for those of its own commit, which changed nothing when they are equal.
     */
    private fun StateEventRecord.owes(held: Stamped?): Boolean {
        val access = access ?: return false
        return held == null || (held.owes(access, asOf) && (asOf > version || held.access != access))
    }

    /** What the last record this Sink wrote before each of [firsts] held, of those it remembers. */
    private fun remembered(firsts: List<StateEventRecord>): MutableMap<AggregateRef, Stamped?> = synchronized(last) {
        firsts.mapNotNull { record ->
            last[record.ref]?.takeIf { it.first == record.version - 1 }?.let { record.ref to it.second }
        }.toMap(HashMap())
    }

    /**
     * What the documents of [streams], each an aggregate's at a version, hold, read in one `mget`; null for one the
     * index lacks. A document it could not read (a failure item) fails the write as [ElasticsearchFailures.readFailure]
     * tells it, naming its aggregate and the failure's type, never its reason: a shard not ready or a node gone is
     * retried, as a failed request is, rather than stamped from attributes it did not read; one no retry clears stays a
     * defect (#9828).
     */
    private suspend fun heldOf(streams: List<Pair<AggregateRef, Int>>): List<Stamped?> {
        if (streams.isEmpty()) return emptyList()
        val ids = streams.map { (ref, version) -> ElasticsearchNames.streamId(ref, version) }
        val response = whenShardReady {
            client.mget(
                { it.index(index).ids(ids).sourceIncludes(ElasticsearchEventDocuments.STAMPED) },
                ObjectNode::class.java,
            ).awaitElasticsearch()
        }
        return response.docs().zip(streams) { doc, (ref, version) ->
            if (doc.isFailure) throw unreadable(ref, version, doc.failure().error().type())
            doc.result().source()?.let(ElasticsearchEventDocuments::stamped)
        }
    }

    private fun unreadable(ref: AggregateRef, version: Int, error: String?) =
        ElasticsearchFailures.readFailure("the stream of $ref at version $version", error)

    /** Writes [access] as of [asOf] over the documents of [ref] from [from] until [until]: [stampAll] of one stamp. */
    override suspend fun stamp(ref: AggregateRef, access: Map<String, Any?>, asOf: Int, from: Int, until: Int): Int =
        stampAll(listOf(AccessStamp(ref, access, asOf, from, until)))

    /**
     * Writes each of [stamps] over its documents, at most [MAX_STAMP_PAGE] at a time and never more than [maxBatch]: read
     * whole by their ids ([ElasticsearchNames.streamId]) in one `mget`, and those that still owe the stamp
     * ([Stamped.owes]) written back whole in one `_bulk` request. Returns how many it wrote. A commit's numbers have
     * to read as committed, so none is a partial or a scripted update, for which Elasticsearch writes the `_source`
     * anew with its decimals as doubles.
     *
     * - **Every write that returned**: a document is read in real time, searchable or not, and one not found is asked
     *   for on its primary, since the copy that was read may be behind. So a stamp writes every stream of its range
     *   whose write returned before it began, at `refresh: none` and from any node (#7546). At the store's default
     *   refresh it asks for none, which under write load would add a segment a stamp; at `immediate` (for tests) each
     *   of its writes refreshes, as every write does. A version the index does not hold is passed over: its write has
     *   not returned, and its record carries the attributes its log held when the Sink read it.
     * - **Never older**: the Sink writes a document with `create`, which never replaces one, and a stamp writes over the
     *   document it read, by its sequence number: a document another write changed meanwhile is read and decided again,
     *   [MAX_STAMP_RUNS] times at most, then the stamp fails as transient and its retry writes only what the guard finds
     *   still to write. So of two stamps the later wins whatever their order, and stamps of one aggregate are written
     *   one after another, in their order.
     * - **The last document speaks for the others**: a stamp counts as written only when every earlier document holds
     *   it. [follow] looks at the last one alone to tell, so the last one that owes the stamp, whatever the range
     *   reaches past it, is written once the others are: each range is read from its last version down, and the first
     *   document that owes the stamp is held back ([dueNow]).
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
        if (ranges.distinctBy { it.ref }.size < ranges.size) return super.stampAll(ranges)
        val pageSize = minOf(maxBatch, MAX_STAMP_PAGE)
        val streams = ranges.asSequence().flatMap { stamp ->
            (stamp.until - 1 downTo stamp.from).asSequence().map { StreamStamp(stamp, it) }
        }
        val lasts = LinkedHashMap<AggregateRef, StreamStamp>()
        return streams.chunked(pageSize).sumOf { stampPage(it, lasts) } +
            lasts.values.chunked(pageSize).sumOf { stampPage(it, null) }
    }

    /** One stream's share of [stamp]: the document of [version]. */
    private class StreamStamp(val stamp: AccessStamp, val version: Int) {
        val id: String = ElasticsearchNames.streamId(stamp.ref, version)
    }

    /**
     * Which document is to be written now that [stream]'s was found to owe its stamp: itself, or none when it is the last
     * one found of its stamp, held back in [lasts] in place of an earlier one, which is then due. [lasts] is null once
     * they are due themselves; a stamp of one document has no others to wait for.
     */
    private fun dueNow(stream: StreamStamp, lasts: MutableMap<AggregateRef, StreamStamp>?): StreamStamp? {
        val stamp = stream.stamp
        if (lasts == null || stamp.until - stamp.from == 1) return stream
        val heldBack = lasts[stamp.ref]
        if (heldBack != null && heldBack.version > stream.version) return stream
        lasts[stamp.ref] = stream
        return heldBack.takeIf { it !== stream }
    }

    /**
     * Stamps the documents of [page], of distinct streams, but the last of each stamp, which it leaves in [lasts], after
     * [runs] runs that did not get past them; returns how many it wrote. A page that does not fit in memory is read in
     * smaller ones.
     */
    private suspend fun stampPage(
        page: List<StreamStamp>,
        lasts: MutableMap<AggregateRef, StreamStamp>?,
        runs: Int = 0,
    ): Int {
        val answers = orTooMuch(page.size) {
            val writes = writesOf(page, lasts)
            if (writes.isEmpty()) emptyList() else writes.keys.zip(bulk(writes.values.toList(), "access stamps"))
        } ?: return page.chunked(smallerPage(page.size)).sumOf { stampPage(it, lasts, runs) }
        // A document whose write another one beat, or whose primary holds it though the read did not find it.
        val again = answers.filter { (_, item) -> (item.error() == null) == item.asked() }.map { it.first }
        if (again.isNotEmpty() && runs == MAX_STAMP_RUNS) {
            throw StorageUnavailableException(
                "Other writes, or a copy that is behind, kept ${again.size} documents of [$index] from their access " +
                    "stamps in ${runs + 1} runs (${again.take(MAX_REPORTED).joinToString { it.id }}).",
            )
        }
        val written = answers.count { (_, item) -> item.error() == null && !item.asked() }
        return written + if (again.isEmpty()) 0 else stampPage(again, lasts, runs + 1)
    }

    /** Whether this item answers a question ([ask]), not a write. */
    private fun BulkResponseItem.asked(): Boolean = operationType() == OperationType.Update

    /**
     * Reads the documents of [page]; the write of each that owes its stamp and is due ([dueNow]), and a question to the
     * primary ([ask]) for each to be read again: one not found, and one no longer held back. One that could not be read
     * fails the stamp as [heldOf] says, a missing alias by name.
     */
    private suspend fun writesOf(
        page: List<StreamStamp>,
        lasts: MutableMap<AggregateRef, StreamStamp>?,
    ): Map<StreamStamp, BulkOperation> {
        prepare()
        val ids = page.map { it.id }
        val docs = whenShardReady {
            client.mget({ it.index(index).ids(ids) }, ObjectNode::class.java).awaitElasticsearch()
        }.docs()
        val writes = LinkedHashMap<StreamStamp, BulkOperation>()
        page.zip(docs).forEach { (stream, doc) ->
            val stamp = stream.stamp
            if (doc.isFailure) {
                val error = doc.failure().error().type()
                if (ElasticsearchFailures.isMissingAlias(ElasticsearchFailures.NOT_FOUND, error)) throw missingAlias()
                throw unreadable(stamp.ref, stream.version, error)
            }
            val document = doc.result().source()
            if (document == null) {
                writes[stream] = ask(stream.id)
            } else if (ElasticsearchEventDocuments.stamped(document).owes(stamp.access, stamp.asOf)) {
                ElasticsearchEventDocuments.stamp(document, stamp.access, stamp.asOf)
                val due = dueNow(stream, lasts)
                if (due != null) writes[due] = if (due === stream) replace(doc.result(), document) else ask(due.id)
            }
        }
        return writes
    }

    /** Writes [document] over the one [read] holds, unless another write did since. */
    private fun replace(read: GetResult<ObjectNode>, document: ObjectNode) = BulkOperation.of { operation ->
        operation.index<ObjectNode> {
            it.id(read.id()).document(document).ifSeqNo(read.seqNo()).ifPrimaryTerm(read.primaryTerm())
        }
    }

    /** Asks the primary of the document [id] whether it is there, and changes nothing: an update of no field. */
    private fun ask(id: String) = BulkOperation.of { operation ->
        operation.update<ObjectNode, Map<String, Any?>> { update -> update.id(id).action { it.doc(emptyMap()) } }
    }

    /**
     * Sends [operations], which write [what], in one `_bulk` request at the store's refresh; its items, each done,
     * beaten by another write (`409`) or of a document the index does not hold. Any other fails the request as the
     * class says, a missing alias first.
     */
    private suspend fun bulk(operations: List<BulkOperation>, what: String): List<BulkResponseItem> {
        prepare()
        val request = BulkRequest.of { bulk ->
            bulk.index(index).requireAlias(true)
            refresh?.let(bulk::refresh)
            bulk.operations(operations)
        }
        val response = whenShardReady { client.bulk(request).awaitElasticsearch() }
        if (!response.errors()) return response.items()
        val failed = response.items().mapNotNull { item ->
            item.error()?.takeUnless { item.status() == ElasticsearchFailures.CONFLICT || it.type() == DOCUMENT_MISSING }
                ?.let { item to it }
        }
        if (failed.isEmpty()) return response.items()
        if (failed.any { (item, error) -> ElasticsearchFailures.isMissingAlias(item.status(), error.type()) }) {
            throw missingAlias()
        }
        val reported = failed.take(MAX_REPORTED).joinToString("; ") { (item, error) ->
            "${item.id()}: ${item.status()} ${error.type()}"
        }
        val failure = "${failed.size} of ${operations.size} $what the Elasticsearch Sink of $type wrote to [$index] " +
            "($reported)"
        val (item, error) = failed.minBy { (item) -> rankOf(item.status()) }
        throw ElasticsearchFailures.itemFailure(item.status(), failure, error.type())
    }

    /**
     * Which failed item decides a request's failure, the lowest first: one a retry may get past soonest. An
     * unavailable cluster, then a rejection, then a refused document.
     */
    private fun rankOf(status: Int): Int = when (status) {
        ElasticsearchFailures.TOO_MANY_REQUESTS -> RANK_REJECTED
        ElasticsearchFailures.BAD_REQUEST -> RANK_REFUSED
        else -> if (ElasticsearchFailures.isTransient(status)) RANK_UNAVAILABLE else RANK_OTHER
    }

    /**
     * The failure of a request that met no alias (deleted under a running node, or never created under `none`). Forgets
     * that the events index was made sure of: the next write makes sure of it again, which under `auto` creates the pair
     * afresh.
     */
    private fun missingAlias(): IllegalStateException {
        ensured = false
        if (ddl.creates) {
            logger.warn {
                "The Elasticsearch alias [$index] is missing, its index deleted under a running node: ddl auto " +
                    "creates it again at the next write, empty, and the streams it held come back only when its " +
                    "sink's subscription starts again from the beginning."
            }
        }
        return IllegalStateException(ElasticsearchIndices.missingAlias(index))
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

        /** How often a document another write beat a stamp to is read and decided again. */
        private const val MAX_STAMP_RUNS = 5

        /** The error of an update of a document the index does not hold. */
        private const val DOCUMENT_MISSING = "document_missing_exception"

        /** The documents a stamp reads and writes at a time: whole ones, held by the node, as a rewrite's page. */
        private const val MAX_STAMP_PAGE = 200
        private const val INITIAL = 16
        private const val LOAD = 0.75f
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
