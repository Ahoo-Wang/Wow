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
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem
import co.elastic.clients.elasticsearch.core.bulk.OperationType
import co.elastic.clients.elasticsearch.core.get.GetResult
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.elasticsearch.ElasticsearchBulk
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.ElasticsearchIndexRefusedException
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventDocuments.Stamped
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinkMemory.Head
import me.ahoo.wow.elasticsearch.query.orTooMuch
import me.ahoo.wow.elasticsearch.query.smallerPage
import me.ahoo.wow.elasticsearch.whenShardReady
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.databind.node.ObjectNode
import java.util.IdentityHashMap
import kotlin.time.TimeSource

/**
 * The event search Sink of one aggregate type: writes each commit the
 * sink subscription hands it as one stream document ([ElasticsearchEventDocuments]) of the type's events index
 * ([ElasticsearchNames.events], [ElasticsearchEventIndex]), which the `events` queries of an Elasticsearch store read.
 *
 * - **Batch**: byte-bounded `_bulk` requests per [write] (normally one, split at [maxBulkBytes]), every record a
 *   `create` of its document. The sink subscription hands [write] the records of every aggregate's commits waiting
 *   together, at most [maxBatch] ([Sink.maxBatch]), so a sustained load is written in a few large requests instead of
 *   one per commit, and one stamp per aggregate whose attributes changed serves the whole write. When a later chunk
 *   fails, records written by earlier chunks stay durable and a retry's `create` of them is idempotent (`409`).
 * - **Idempotent by id**: a document's id is the commit's identity ([ElasticsearchNames.streamId]: tenant, aggregate
 *   id and version), and a record written before is answered `409` by its `create`, which counts as written: a
 *   record written again adds no document and leaves its events as they are, whether a retry, a replay or an old owner
 *   of the partition writes it. Only access attributes may move, to a later version's.
 * - **Durable on return**: Elasticsearch answers a bulk request once each document is in its shard's translog. A
 *   write does not wait for the next refresh (searches see it within the index's refresh interval, 1 s by default),
 *   unless the store's `refresh` is `true` (an immediate refresh, for tests): waiting for one would hold each
 *   aggregate's next commit for up to the interval.
 * - **Failure**: a request that fails, or any item it did not write, fails the call ([write], [stampAll]) as the
 *   store's other writes fail ([ElasticsearchFailures.itemFailure]), the item a retry may get past soonest deciding:
 *   an unavailable cluster (`502`, `503`, `504`, a connection failure) as a [StorageUnavailableException], which the
 *   runtime classifies systemic; a rejection (`429`, a full queue) as a [StorageBusyException], backpressure; a
 *   document refused (`400`, `413`) as a [StorageRefusedException], which parks its aggregate; any other as an
 *   [IllegalStateException]. A conflict a stamp did not get past fails as a [StorageUnavailableException] too, where
 *   the store's guarded writes answer it themselves: the stamp's retry reads the document again. The records a failed
 *   write wrote stay; the retry's `create`s of them answer `409`.
 * - **Refused index**: an events index that is missing or not as declared, or one the account may not prepare, fails
 *   the call as a [SinkRefusedException], which is no record's fault: the runtime fails the batch whole and retries it.
 *   Until its backoff is over ([ElasticsearchRefusalBackoff]) every call answers with that refusal, asking nothing.
 *
 * - **Access attributes**: a document holds the attributes of the latest version ([StateEventRecord.accessVersion]),
 *   also when its record is read again or a stamp was cut short. After a write, a record stamps its attributes over
 *   the aggregate's earlier documents ([stampAll], the last such record of each aggregate only) when the stream before
 *   it still owes them ([Stamped.owes]): its commit changed them, or the log had them stamped as of a later version
 *   when it was read, and that stream holds an earlier one's. That stream is the record before it in the write, the
 *   last one this Sink wrote of the aggregate ([capacity] of them remembered), or else its document
 *   ([HeldStreamStamp.tellsOfEarlier]). The documents up to that last one may still owe a stamp ([Head]), the Sink's
 *   own cut short or an access walk's that came since: the next record then stamps the whole history. A record whose
 *   document was there already looks at that one too, since its `409` does not say what it holds: of its attributes,
 *   the document's and those before it, the latest version's go over that document and the earlier ones. So once a
 *   write returned, the Sink has stamped the last change it found among the records over every document up to them
 *   that owed it. A stamp reads each document by id, in real time, so the documents just written are among them
 *   without a refresh.
 * - **A log read again** with nothing to stamp costs its writes and, over documents that are there already, one look a
 *   write, for the aggregates the Sink remembers. For any other, a document that a stamp wrote as of the record's
 *   version or a later one tells nothing of those before it, so each write can read the aggregate's whole earlier
 *   history again.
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
    /** The most records one write takes, sent in byte-bounded `_bulk` requests: see [Sink.maxBatch]. */
    override val maxBatch: Int = DEFAULT_MAX_BATCH,
    /** One-shot advisory server version check run on first preparation. */
    private val checkServerVersion: suspend () -> Unit = {},
    /** The subscription processor name of this sink's generation, used to check saved checkpoints. */
    private val processor: String = ElasticsearchEventSinks.PROCESSOR,
    /** Host checkpoint lookup, used to refuse recreating an index removed under an advanced checkpoint. */
    private val sinkCheckpoints: SinkCheckpoints? = null,
    /** The target UTF-8 byte ceiling of one `_bulk` request; a single larger document runs alone (#10754). */
    private val maxBulkBytes: Int = ElasticsearchBulk.DEFAULT_MAX_BYTES,
    /** The clock of the backoff after a refused preparation ([ElasticsearchRefusalBackoff]). */
    timeSource: TimeSource = TimeSource.Monotonic,
) : Sink,
    AccessStamps,
    PreparableSink {
    init {
        require(maxBatch >= 1) { "A write takes at least one record." }
        require(maxBulkBytes >= 1) { "maxBulkBytes must be at least 1, was $maxBulkBytes." }
    }

    /** The type's events index. */
    val index: String = names.events(type.context, type.name)

    private val indices = ElasticsearchIndices(client)
    private val restoreCheck = ElasticsearchEventSinkRestoreCheck(client, index, type, sinkCheckpoints)
    private val preparation = Mutex()

    @Volatile
    private var ensured = false

    /** What [prepare] was refused with last, read and changed under [preparation]. */
    private val refusals = ElasticsearchRefusalBackoff(timeSource)

    /** The [Head] of each aggregate this Sink wrote last, at most [capacity] of them. */
    private val memory = ElasticsearchEventSinkMemory(capacity)

    override suspend fun write(records: List<StateEventRecord>) {
        if (records.isEmpty()) return
        records.forEach { record ->
            require(record.ref.type == type) { "The Sink of $type does not write ${record.ref}." }
        }
        // A record written before is answered 409 by its create: written.
        val items = bulk(records.map(::create), "streams")
        val again = records.zip(items).filter { (_, item) -> item.status() == ElasticsearchFailures.CONFLICT }
        follow(records, again.map { it.first })
    }

    /**
     * Stamps the attributes of each aggregate's records over the documents that still owe them; see the class. [again]
     * are the records whose documents were there already. The [Head] of each aggregate owes a stamp from the start
     * ([ElasticsearchEventSinkMemory.claim]) until its documents hold what they are to
     * ([ElasticsearchEventSinkMemory.remember]): a write that fails before leaves it owing.
     */
    private suspend fun follow(records: List<StateEventRecord>, again: List<StateEventRecord>) {
        val firsts = records.distinctBy { it.ref }
        val claimed = records.associate { it.ref to Head(it.version, null) }
        val before = memory.claim(firsts, claimed)
        val unknown = firsts.filter { it.version > 1 && it.ref !in before }
        val held = heldOf(unknown.map { it.ref to it.version - 1 } + again.map { it.ref to it.version })
        unknown.zip(held) { record, document ->
            before[record.ref] = document?.takeIf { it.tellsOfEarlier(record.version) }?.stamped
        }
        val own = again.zip(held.drop(unknown.size)) { record, document ->
            record to (document ?: throw behind(record)).stamped
        }.toMap(IdentityHashMap())
        val changed = LinkedHashMap<AggregateRef, AccessStamp>()
        records.forEach { record ->
            val there = own[record]
            val latest = ElasticsearchEventDocuments.latestOf(record, there, before[record.ref])
            val ownOwes = there != null && latest.owesOwn(there, record.version)
            if (ownOwes || (record.version > 1 && latest.owes(before[record.ref], record.version))) {
                val until = if (ownOwes) record.version + 1 else record.version
                changed[record.ref] = AccessStamp(
                    record.ref,
                    checkNotNull(latest.access),
                    checkNotNull(latest.asOf),
                    latest.epoch,
                    1,
                    until,
                )
            }
            before[record.ref] = latest
        }
        // What owes no stamp is not in doubt when another aggregate's is cut short.
        memory.remember(claimed.filterKeys { it !in changed }, before)
        stampRanges(changed.values.toList())
        memory.remember(claimed.filterKeys { it in changed }, before)
    }

    private fun behind(record: StateEventRecord) = StorageUnavailableException(
        "The copy of [$index] that was read lacks ${ElasticsearchNames.streamId(record.ref, record.version)}, " +
            "which its primary holds.",
    )

    /**
     * What the documents of [streams], each an aggregate's at a version, hold, read in one `mget`; null for one the
     * index lacks. A missing alias (`index_not_found_exception`) fails through [missingAlias] (pausing with
     * [SinkDestinationRemovedException] once checkpoints advanced); any other unreadable document fails through
     * [ElasticsearchFailures.readFailure], naming its aggregate and the failure's type, never its reason (#9828).
     */
    private suspend fun heldOf(streams: List<Pair<AggregateRef, Int>>): List<HeldStreamStamp?> {
        if (streams.isEmpty()) return emptyList()
        val ids = streams.map { (ref, version) -> ElasticsearchNames.streamId(ref, version) }
        val response = onIndex {
            client.mget(
                { it.index(index).ids(ids).sourceIncludes(ElasticsearchEventDocuments.STAMPED) },
                ObjectNode::class.java,
            ).awaitElasticsearch()
        }
        return response.docs().zip(streams) { doc, (ref, version) ->
            if (doc.isFailure) {
                val error = doc.failure().error().type()
                if (ElasticsearchFailures.isMissingAlias(ElasticsearchFailures.NOT_FOUND, error)) throw missingAlias()
                throw unreadable(ref, version, error)
            }
            val read = doc.result()
            read.source()?.let { HeldStreamStamp(ElasticsearchEventDocuments.stamped(it), read.version() != CREATED) }
        }
    }

    private fun unreadable(ref: AggregateRef, version: Int, error: String?) =
        ElasticsearchFailures.readFailure("the stream of $ref at version $version", error)

    /** Writes [stamp] over its documents: [stampAll] of one stamp. */
    override suspend fun stamp(stamp: AccessStamp): Int = stampAll(listOf(stamp))

    /**
     * Writes each of [stamps] over its documents, at most [MAX_STAMP_PAGE] at a time and never more than [maxBatch]: read
     * whole by their ids ([ElasticsearchNames.streamId]) in one `mget`, and those that still owe the stamp
     * ([Stamped.owes]) written back whole in byte-bounded `_bulk` requests (normally one, split at [maxBulkBytes];
     * earlier chunks stay written if a later chunk fails, and a retry skips them). Returns how many it wrote. A commit's
     * numbers have to read as committed, so none is a partial or a scripted update, for which Elasticsearch writes the
     * `_source` anew with its decimals as doubles.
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
     * - **The last document last**: the last one that owes the stamp, whatever the range reaches past it, is written
     *   once the others are, so a stamp cut short leaves it owing, for the next record to find and stamp them all: each
     *   range is read from its last version down, and the first document that owes the stamp is held back ([dueNow]).
     * - **Not masked by the memory**: what the Sink remembers of an aggregate ([Head]) counts for nothing once a stamp
     *   reached below it, from its first request to its last, also what a write remembered meanwhile. The next record
     *   then stamps the whole history, or, after a stamp that covered it whole, goes by the document before it.
     */
    override suspend fun stampAll(stamps: List<AccessStamp>): Int {
        val ranges = stamps.filter { it.from < it.until }
        ranges.forEach { require(it.ref.type == type) { "The Sink of $type does not stamp ${it.ref}." } }
        val told = memory.doubt(ranges)
        try {
            return stampRanges(ranges).also { memory.forget(told) }
        } finally {
            memory.doubt(ranges)
        }
    }

    /** Writes each of [ranges], none of them empty, over its documents as [stampAll] says, whoever's they are. */
    private suspend fun stampRanges(ranges: List<AccessStamp>): Int {
        if (ranges.distinctBy { it.ref }.size < ranges.size) return ranges.sumOf { stampRanges(listOf(it)) }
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
        // What the page holds back counts once every chunk is taken; earlier chunks may have written before a later
        // chunk is refused as too large, so their written count is kept while the page is retried in smaller ones.
        val held = lasts?.let(::LinkedHashMap)
        var partialWritten = 0
        val answers = orTooMuch(page.size) {
            val writes = writesOf(page, held)
            if (writes.isEmpty()) {
                emptyList()
            } else {
                writes.keys.zip(
                    bulk(writes.values.toList(), "access stamps") { chunkItems ->
                        partialWritten += chunkItems.count { it.error() == null && !it.asked() }
                    },
                )
            }
        } ?: return partialWritten + page.chunked(smallerPage(page.size)).sumOf { stampPage(it, lasts, runs) }
        lasts?.putAll(held.orEmpty())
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
        val docs = onIndex {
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
            } else if (ElasticsearchEventDocuments.stamped(document).owes(stamp.access, stamp.asOf, stamp.epoch)) {
                ElasticsearchEventDocuments.stamp(document, stamp.access, stamp.asOf, stamp.epoch)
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
     * Sends [operations], which write [what], in byte-bounded `_bulk` requests ([maxBulkBytes]) at the store's refresh;
     * returns all items in input order, each done, beaten by another write (`409`) or of a document the index does not
     * hold. Any other fails the request as the class says, a missing alias first.
     */
    private suspend fun bulk(
        operations: List<BulkOperation>,
        what: String,
        onChunk: (List<BulkResponseItem>) -> Unit = {},
    ): List<BulkResponseItem> {
        prepare()
        if (operations.size == 1) {
            return bulkChunk(operations, what)
        }
        val items = ArrayList<BulkResponseItem>(operations.size)
        ElasticsearchBulk.forEachBatch(operations, maxBulkBytes, ElasticsearchBulk::operationBytes) { chunk ->
            val chunkItems = bulkChunk(chunk, what)
            onChunk(chunkItems)
            items.addAll(chunkItems)
        }
        return items
    }

    private suspend fun bulkChunk(operations: List<BulkOperation>, what: String): List<BulkResponseItem> {
        val request = BulkRequest.of { bulk ->
            bulk.index(index).requireAlias(true)
            refresh?.let(bulk::refresh)
            bulk.operations(operations)
        }
        val response = onIndex { client.bulk(request).awaitElasticsearch() }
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
        ElasticsearchFailures.BAD_REQUEST, ElasticsearchFailures.CONTENT_TOO_LARGE -> RANK_REFUSED
        else -> if (ElasticsearchFailures.isTransient(status)) RANK_UNAVAILABLE else RANK_OTHER
    }

    private suspend fun <T> onIndex(block: suspend () -> T): T = try {
        whenShardReady(block = block)
    } catch (failure: ElasticsearchException) {
        if (ElasticsearchFailures.isIndexNotFound(failure)) throw missingAlias(failure)
        throw failure
    }

    /**
     * The failure of a request that met no alias (deleted under a running node, or never created under `none`). Forgets
     * that the events index was made sure of and aligned with the log, and what its documents held ([memory]), since the
     * one that comes back may be another. Under a host checkpoint above `0` (in every DDL mode, `none` included), fails as
     * [SinkDestinationRemovedException] (systemic) so the partition pauses instead of recreating the index empty or
     * parking aggregates; else as [SinkRefusedException], which `none` backs off after, as only an operator makes the
     * index there. Under `auto` the next write creates the pair again, with a warning; under `validate` its preparation
     * refuses the missing alias itself.
     */
    private suspend fun missingAlias(cause: Throwable? = null): IllegalStateException = preparation.withLock {
        ensured = false
        restoreCheck.forget()
        memory.forgetAll()
        if (hasAdvanced()) {
            refusals.clear()
            return@withLock destinationRemoved(cause)
        }
        if (ddl.creates) {
            logger.warn {
                "The Elasticsearch alias [$index] is missing, its index deleted under a running node: ddl auto " +
                    "creates it again at the next write, empty, and the streams it held come back only when its " +
                    "sink's subscription starts again from the beginning."
            }
        }
        val refused = SinkRefusedException(ElasticsearchIndices.missingAlias(index), cause)
        if (ddl.checks) refused else refusals.record(refused)
    }

    private fun destinationRemoved(cause: Throwable? = null): SinkDestinationRemovedException {
        val remedy = if (!ddl.checks) {
            "If the index was never created under ddl=none, create it first (${ElasticsearchIndices.missingAlias(index)}); " +
                "otherwise raise the store's sink generation (sink.generation) and restart the nodes to fill it again from the log."
        } else {
            "Raise the store's sink generation (sink.generation) and restart the nodes to fill it again from the log."
        }
        return SinkDestinationRemovedException(
            "The Elasticsearch events index [$index] of $type was removed after checkpoints of $processor advanced " +
                "past 0, and is not recreated empty. $remedy",
            cause,
        )
    }

    /**
     * Makes sure of the events index, once, as the DDL mode says; under `none` again while it does not exist, as a
     * later version of Wow may make it in another layout; refuses recreating or writing to one removed under an
     * advanced checkpoint in every DDL mode. A refused index is not asked for again until its backoff is over
     * ([ElasticsearchRefusalBackoff]); one still missing under `none` does not end one, so its pauses keep growing.
     */
    override suspend fun prepare() {
        checkServerVersion()
        if (ensured) return
        preparation.withLock {
            if (ensured) return
            refusals.active()?.let { throw it }
            ensured = refusals.run(
                { "The Elasticsearch events index [$index] of $type could not be prepared." },
            ) { ensure() }
            if (ensured) refusals.clear()
        }
    }

    /** Whether the index is there, compared with the log. One missing or refused is forgotten: another may return. */
    private suspend fun ensure(): Boolean {
        val (kind, format) = ElasticsearchEventIndex.KIND to ElasticsearchEventIndex.FORMAT
        val result = try {
            indices.ensure(index, kind, format, ElasticsearchEventIndex.DEFINITION, ddl, ::hasAdvanced)
        } catch (refused: ElasticsearchIndexRefusedException) {
            restoreCheck.forget()
            memory.forgetAll()
            throw refused
        }
        if (result != ElasticsearchIndices.Ensured.PRESENT) {
            restoreCheck.forget()
            memory.forgetAll()
            if (result == ElasticsearchIndices.Ensured.REMOVED || hasAdvanced()) throw destinationRemoved()
            return false
        }
        restoreCheck.requireAligned(result)
        return true
    }

    /** An index that differs, is ahead of a restored log, or is missing under `validate` ([prepare]). */
    override suspend fun startupRefusal(): String? = try {
        val (kind, format) = ElasticsearchEventIndex.KIND to ElasticsearchEventIndex.FORMAT
        val found = indices.inspect(index, kind, format, ElasticsearchEventIndex.DEFINITION, ddl, ::hasAdvanced)
        restoreCheck.refusal(found)
    } catch (refused: ElasticsearchIndexRefusedException) {
        refused.message
    }

    /** Whether a checkpoint of this Sink's generation is above `0`: an index missing now was there, and was removed. */
    private suspend fun hasAdvanced(): Boolean = sinkCheckpoints?.hasAdvanced(type, processor) == true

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

        /** The `_version` of a document no write changed since its `create`. */
        private const val CREATED = 1L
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
    }
}

private val logger = KotlinLogging.logger {}
