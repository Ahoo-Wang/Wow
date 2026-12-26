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

package me.ahoo.wow.mongo.log

import com.mongodb.MongoWriteException
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoDatabases
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoTopology
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.TailPacer
import me.ahoo.wow.spi.log.requireChains
import me.ahoo.wow.spi.store.HeldStoreCallMarks
import me.ahoo.wow.spi.store.StoreCallMarks
import org.bson.Document
import org.bson.conversions.Bson
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The [EventLog] of one bounded context on MongoDB, a first-class log backend
 * (documentation/designs/03-log-and-snapshot.md §2). It needs a replica set, for its majority reads and writes.
 *
 * The log takes one collection per aggregate type, `wow_log__<context>__<aggregate>`; a context-level
 * collection holds one counter document per partition, so partitions, their sequences, leases and checkpoints stay
 * per context. A counter holds its partition's sequence and the partition's open blocks.
 *
 * **Appends**. An append is one `insertOne` acknowledged by a majority, at a sequence this node
 * allocated from a block it reserved on the partition's counter ([MongoSequencer]); no transaction. The unique keys
 * settle the rest: a taken version is a conflict, a taken request a duplicate, a taken position a block another node
 * sealed (the append takes a new sequence). Every sequence the tail passes is final: an entry, or a placeholder. A
 * sequence allocated and not written gets a placeholder at once (a conflict, a refusal) or as soon as it can (an
 * unknown outcome, written over by the stream if it landed); a block's unused remainder is closed by one range
 * placeholder; and the block of a node that stopped is sealed with a placeholder at each of its sequences, in
 * each collection it may write, so a late write of that node meets a taken position. Placeholders have no aggregate,
 * version or request: the reads by aggregate and the version and request keys never see them. An aggregate's next
 * stream takes a sequence after its previous one, which the log remembers from its reads and appends, so a partition
 * keeps each aggregate's streams in version order across owners.
 *
 * **Aggregate collections.** An aggregate type's collection and its indexes are created the first time this log
 * touches the type, or up front by [createCollection]; a new aggregate type needs no restart. Every aggregate collection is recorded in a registry collection ([REGISTRY]) before its first entry is
 * written, and [tail] reads the context's collections from it. Beside each, the claims of its creations
 * ([MongoCreationClaims]) keep one request to one aggregate, which the request key, unique per partition, does not.
 *
 * **Tail.** [tail] reads a partition in one aggregation: the partition's counter first, then, through `$unionWith`,
 * each aggregate collection's first entries and placeholders after the last sequence; it merges them by sequence and
 * emits the entries of the run from the last sequence that is final, stepping over placeholders. It never steps over
 * a missing sequence: an append of some node may still land there. A sequence this node never gave out of its
 * current block cannot fill, and is closed at once with the rest of the block. Any other missing for [STALL_GRACE] is
 * resolved through the counter's open blocks ([MongoMissingSequences]): this node's own remainder is closed, its own
 * unfilled sequence filled, another node's block (or a seal begun) sealed; entries past it may also be in a collection
 * this log does not know yet, so it reads the registry again. A node that hands a partition off closes its block's remainder then ([handedOff]),
 * and an append run without the partition's lease takes exactly its own sequence: neither leaves the next owner's tail
 * a grace to wait. A node that stops without handing off, a crash or a lost lease, still does, once per open block.
 *
 * **Read concern.** Every read, the tail, [head], the version slot reads ([readEntries], [positionOf]) and the
 * request lookups included, reads what a majority of the replica set has committed (`readConcern: majority`).
 * With the default (`local`), a tail could deliver an entry the primary committed and lost in a failover
 * before it replicated, which is then rolled back: its subscriptions would have acted on a fact that never was. The
 * cost is latency: an entry reaches the tail once a majority has it, about one replication round trip after its
 * commit (appends already wait for it, `w: majority`). The backend so needs a replica set whose majority can commit:
 * an arbiter that makes a majority unreachable stalls the tail. Two checks of a write read the primary as it stands
 * (`local`), as what they ask about may not have reached a majority yet: whether a refused append's own stream landed
 * ([MongoLogLookups.heldOnPrimary]), and whether a refused placeholder's position is empty ([MongoLogPlaceholders]).
 * What refused a void ([MongoLogLookups.voidIn]) is answered once a majority holds it (`linearizable`), or fails.
 *
 * **Request ids.** The request key is `(partition, tenant_id, request_id)`, unique in a partition as sharding needs: a
 * request id reused by another type, or on an aggregate of another partition, is not met and commits (#8545). The
 * kernel's lookup of a command's request, [findByRequestId] of its ref, reads the ref's partition of its collection.
 *
 * A stream's facts are fields of its document; the document has no aggregate name, the collection is the aggregate
 * type. The keys its commit reserved and released are one string, `key_changes`, the text
 * of the stream's [me.ahoo.wow.spi.log.KeyChanges], never read into; absent when it changed none. The transport is a
 * field of its own, `transport`, binary data holding the bytes the runtime
 * encoded, stored and given back unchanged, which only [tail] and [readEntries] read:
 * [read] and [findByRequestId] leave it out of their projection. Each event's payload is a BSON document whose
 * decimals are `Decimal128`, exact ([ExactBson]); an append whose payload holds a number MongoDB cannot store exactly
 * is refused with an [IllegalArgumentException].
 *
 * **Polling**. A tail polls every [MongoEventLogOptions.pollInterval] (50 ms by default) while it finds entries;
 * each poll that finds none doubles the wait, up to [MongoEventLogOptions.maxPollInterval] (1 s). A commit this log
 * makes wakes the partition's tails at once, and a poll it woke that finds the partition caught up keeps the backoff,
 * so a commit costs one read of the tail; an entry another node appends is read within the longest interval. A change
 * stream could wake the tails of every node; it is not used, the backoff keeping an idle cluster cheap without a
 * cursor per partition and node.
 *
 * Calls run on [dispatcher], virtual threads by default.
 */
@InternalWowApi
class MongoEventLog(
    private val client: MongoClient,
    databaseName: String,
    private val context: String,
    override val partitions: Int,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    /** Its settings: how its tails poll, how long its calls may take, how it manages and shards its collections. */
    options: MongoEventLogOptions = MongoEventLogOptions(),
) : EventLog {
    /** Validates the partition count first: a log of another count is refused when it is built. */
    private val pacer =
        TailPacer(Partitioner.requirePartitions(partitions), options.pollInterval, options.maxPollInterval)

    private val ddl = options.ddl

    private val database = MongoDatabases.of(client, databaseName, options.operationTimeout)

    /**
     * Topology probed once as the log is built under every DDL mode (#7619): whether the server is a mongos, whether
     * it is a standalone development mongod (no linearizable reads), and whether this log shards its collections.
     */
    private val hello: Document = MongoTopology.hello(client)
    private val mongos: Boolean = MongoTopology.isMongos(hello)
    private val standalone: Boolean = MongoTopology.standalone(hello)
    private val sharded: Boolean = options.sharding.shards(ddl, mongos)
    private val countersName = MongoNames.of(PARTITIONS_PREFIX, context)
    private val counters: MongoCollection<Document> = database.getCollection(countersName)

    /** The counters as a majority has committed them: what the tail and [head] read. */
    private val committedCounters: MongoCollection<Document> = counters.withReadConcern(ReadConcern.MAJORITY)
    private val registry: MongoCollection<Document> = database.getCollection(REGISTRY)

    /** The registry as a majority has committed it, which [head] reads with the collections' heads. */
    private val committedRegistry: MongoCollection<Document> = registry.withReadConcern(ReadConcern.MAJORITY)

    /** The registry the access walks are claimed in and read from: majority writes and reads, as the counters'. */
    private val walks: MongoCollection<Document> = committedRegistry.withWriteConcern(WriteConcern.MAJORITY)
    private val appendMillis = options.appendTimeout.inWholeMilliseconds

    private val sequencer =
        MongoSequencer(
            counters.withWriteConcern(WriteConcern.MAJORITY),
            UUID.randomUUID().toString(),
            BLOCK,
            partitions,
        )

    /** Each aggregate's last sequence as this log saw it: an aggregate's next stream is allocated after it. */
    private val lastSequences = LastSequences(LastSequences.lastSequencesFor(Runtime.getRuntime().maxMemory()))

    /** The context's aggregate collections and their registry. */
    private val collections =
        MongoLogCollections(client, database, registry, context, partitions, countersName, ddl, sharded, appendMillis)

    /** The documents of the streams and placeholders. */
    private val documents = MongoLogDocuments(context)

    /** The placeholders of the sequences no stream took. */
    private val placeholders = MongoLogPlaceholders(sequencer, collections)

    /** The reads of the partitions' tails. */
    private val tailReads = MongoTailReads(
        client,
        committedCounters,
        collections,
        sequencer,
        documents,
        options.tailBatch,
        committedRegistry,
        context,
        DoneBlocks(options.doneGrace),
        mongos,
        placeholders,
    )

    /** The frontiers of the partitions: the head, or the point below it nothing commits under any more. */
    private val frontiers =
        MongoFrontier(committedCounters, collections, sequencer, options.tailBatch, headOf = tailReads::headOf)

    /** Where an aggregate's streams are found. */
    private val lookups = MongoLogLookups(partitions, documents)

    /** The claims of the creations that name no aggregate, beside each aggregate type's collection. */
    private val creationClaims = MongoCreationClaims(dispatcher, collections)

    /** The reads of one aggregate's streams. */
    private val aggregateReads =
        MongoAggregateReads(client, standalone, dispatcher, collections, documents, lookups, lastSequences, partitions)

    /** The access attributes of the streams, and the walks of the aggregate types. */
    private val logAccess = MongoLogAccess(client, standalone, dispatcher, collections, lookups, walks, partitions)

    /** The walk and stamp capability of this log, stored once so callers observe a single instance. */
    override val accessWalks: AccessWalks = Walks()

    /** Other nodes' blocks the counters list, against those the last probe saw, and this node's they overtake. */
    private val foreignBlocks = MongoForeignBlocks(committedCounters, sequencer, placeholders, context, partitions)

    /** The appends of a stream alone. */
    private val appender =
        MongoLogAppender(context, partitions, sequencer, collections, documents, lookups, lastSequences, placeholders)

    /** The group appends, each stream appended again alone through [appender]. */
    private val groups = MongoLogGroupAppender(appender, sequencer, collections, lookups, lastSequences, placeholders)

    /**
     * Creates the partition counters when missing; refuses a missing counter whose partition still has entries
     * ([MongoLogCollections.checkNoSurvivingEntries]), another partition count, a log of another format
     * ([MongoFormat]), an account that may not record the walks of the types its node walks ([serve],
     * [MongoLogAccess.verifyWalkGrant]), and a listed collection of such a type that differs ([MongoLogCollections.ensureServed]).
     */
    fun createSchema() {
        MongoFormat.checkRecorded(database, countersName, FORMAT)
        MongoFormat.checkRecorded(database, REGISTRY, FORMAT)
        val existingIds = counters.find().projection(Projections.include(ID))
            .mapTo(HashSet()) { it.getInteger(ID) }
        val missing = (0 until partitions).filter { it !in existingIds }
        // Tell a damaged log apart from a fresh or smaller one before writing or raising a missing-format ddl refusal
        // (#8736, #11102, #11108). A healthy log whose counters and partition-count marker exist never lists the catalog.
        val recordedCount = if (existingIds.isEmpty()) {
            collections.checkNoSurvivingEntries(counters)
            null
        } else {
            collections.recordedPartitionsOrNull().also { marker ->
                val top = if (marker == null) maxOf(partitions, existingIds.max() + 1) else partitions
                val gaps = if (top == partitions) missing else (0 until top).filter { it !in existingIds }
                if (marker != null || top == partitions || gaps.isNotEmpty()) {
                    collections.checkNoSurvivingEntries(counters, gaps, beyond = top.takeIf { marker == null })
                }
            }
        }
        MongoFormat.claim(database, countersName, FORMAT, ddl)
        MongoFormat.claim(database, REGISTRY, FORMAT, ddl)
        // Every step is idempotent, so nodes creating a new log at once all succeed. The partition count
        // is recorded before any counter, so a node that finds counters also finds the count the log was created with
        // and refuses another one before it adds a counter.
        val count = if (existingIds.isNotEmpty()) existingIds.max() + 1 else partitions
        val recorded = recordedCount ?: if (count != partitions) count else collections.recordedPartitions(count)
        check(recorded == partitions) {
            "The log of $context has $recorded partitions, not $partitions: changing it is a repartition."
        }
        missing.forEach(::createCounter)
        val existing = counters.countDocuments()
        check(existing == partitions.toLong()) {
            "The log of $context has $existing partitions, not $partitions: changing it is a repartition."
        }
        logAccess.verifyWalkGrant(context, collections.served.keys)
        collections.ensureServed()
    }

    /** Creates the counter of [partition] at sequence 0 unless it exists; a concurrent insert wins. */
    private fun createCounter(partition: Int) {
        try {
            counters.updateOne(
                Filters.eq(ID, partition),
                Updates.setOnInsert(SEQUENCE, 0L),
                UpdateOptions().upsert(true),
            )
        } catch (raced: MongoWriteException) {
            if (!raced.isDuplicateKey()) {
                throw raced
            }
        }
    }

    /**
     * Creates the indexes of [aggregateName]'s log collection and registers it when missing, once per log; refuses a
     * collection recorded in another format version ([MongoFormat]), and an aggregate whose collection name another
     * aggregate has.
     */
    fun createCollection(aggregateName: String) {
        collections.of(aggregateName)
    }

    /**
     * Appends [stream] at a sequence of its partition's block: one of exactly that sequence when its command runs
     * without the partition's lease ([ExecutionLease.NOT_HELD]), so the node leaves no block open in a partition
     * another node owns ([MongoSequencer.allocate]). A collection the store cannot make sure of ([refusalsOf]), and any
     * other failure that surely wrote nothing ([MongoFailures.wroteNothing]), is [AppendOutcome.Unwritable].
     */
    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        val exact = withoutLease()
        return dispatcher.mongo {
            writable(listOf(Append.of(stream, transport))) {
                listOf(appender.appendNow(stream, transport, exact, AppendDeadline(appendMillis)))
            }.single()
        }.also { outcome ->
            if (outcome is AppendOutcome.Committed) pacer.committed(outcome.position.partition)
        }
    }

    /**
     * The refusal of each of [types] of this context whose collection the store, as it now stands, cannot make sure of
     * ([MongoLogCollections.writable]): one missing under `ddl: none` or `validate`, its unique keys or format not as
     * the store makes them, a grant missing to check them. That is the [IllegalStateException] the check throws; any
     * other failure of it, a store out of reach or this node's client closed ([MongoFailures.isClientClosed]), is
     * thrown: it is every stream's of the call ([writable]). The bound of the append (#6744) starts once they are made
     * sure of: that is the schema's, under its bounds, not the append's.
     */
    private fun refusalsOf(types: Collection<AggregateType>): Map<AggregateType, IllegalStateException> {
        var refusals: MutableMap<AggregateType, IllegalStateException>? = null
        types.forEach { type ->
            if (type.context != context) return@forEach
            try {
                collections.writable(type)
            } catch (refused: IllegalStateException) {
                if (MongoFailures.isClientClosed(refused)) throw refused
                val found = refusals ?: LinkedHashMap<AggregateType, IllegalStateException>().also { refusals = it }
                found[type] = refused
            }
        }
        return refusals ?: emptyMap()
    }

    /** Whether the append's command runs without its partition's lease, as the router marked it. */
    private suspend fun withoutLease(): Boolean =
        currentCoroutineContext()[ExecutionLease] === ExecutionLease.NOT_HELD

    /** A group may hold the streams of several partitions: each takes its own partition's sequence. */
    override val appendsAcrossPartitions: Boolean get() = true

    /**
     * Appends [streams], of one partition or of several, with one ordered `insertMany` per aggregate collection (group
     * commit): each stream takes its own partition's sequence, and gets the outcome [append]
     * would give it. A stream the store refuses alone fails alone, with its aggregate's later streams; a sequence no
     * stream took gets its placeholder; a stream whose position another node sealed is appended again alone. A group
     * whose write is unknown is unknown for each stream it held. Each stream of an aggregate type whose collection the
     * store cannot make sure of ([refusalsOf]) is [AppendOutcome.Unwritable], as [append] answers it, and the group goes
     * on with the other types. A failure that surely wrote nothing leaves the streams it kept from the store
     * [AppendOutcome.Unwritable] with it, and the others their outcomes.
     *
     * Per collection, a group the store refuses nothing of is one insert. With a refusal, the streams of the other
     * aggregates that insert did not reach take at most two more (each aggregate's next stream unordered, then its
     * later ones ordered), so at most three inserts of streams, and each refusal in a later ordered insert two more;
     * the placeholders then take one write more.
     *
     * A group the append queue clocks ([StoreCallMarks] in its context) is marked from its entry to its work done
     * ([MongoLogGroupAppender.appendGroup]); the store's connection is the driver's, checked out within each command,
     * so the call has none of its own: it is marked acquired once on its thread. A call of one stream is not marked.
     */
    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        if (streams.size <= 1) {
            return streams.map { append(it.stream, it.transport) }
        }
        require(streams.all { it.stream.ref.type.context == context }) {
            "A group commit appends streams of $context."
        }
        requireChains(streams)
        val marks = currentCoroutineContext()[StoreCallMarks]?.apply { entered() }
        val exact = withoutLease()
        return dispatcher.mongo {
            marks?.onThread()
            marks?.acquired()
            HeldStoreCallMarks.hold(marks)
            try {
                writable(streams) { groups.appendGroup(it, marks, exact, AppendDeadline(appendMillis)) }
                    .also { marks?.released() }
            } finally {
                HeldStoreCallMarks.release(marks)
            }
        }.also { outcomes ->
            outcomes.filterIsInstance<AppendOutcome.Committed>().map { it.position.partition }.distinct()
                .forEach { pacer.committed(it) }
        }
    }

    /**
     * The outcomes of [streams], whose collections are made sure of first ([refusalsOf]): [AppendOutcome.Unwritable]
     * for each stream of a type it refuses, with the refusal, and what [append] answers for the others, in their order,
     * when there are any. When making sure of them fails, nothing was sent: every stream is so, with that failure.
     */
    private inline fun writable(
        streams: List<Append>,
        append: (List<Append>) -> List<AppendOutcome>,
    ): List<AppendOutcome> {
        val refusals = try {
            refusalsOf(streams.mapTo(LinkedHashSet()) { it.stream.ref.type })
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever failed, no stream was sent.
            failure: RuntimeException,
        ) {
            val unwritable = AppendOutcome.Unwritable(MongoFailures.translate(failure))
            return streams.map { unwritable }
        }
        if (refusals.isEmpty()) return append(streams)
        val (refused, taken) = streams.indices.partition { streams[it].stream.ref.type in refusals }
        val outcomes = arrayOfNulls<AppendOutcome>(streams.size)
        refused.forEach { outcomes[it] = AppendOutcome.Unwritable(checkNotNull(refusals[streams[it].stream.ref.type])) }
        if (taken.isNotEmpty()) {
            append(taken.map { streams[it] }).forEachIndexed { at, outcome -> outcomes[taken[at]] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
    }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        aggregateReads.read(ref, fromVersion, toVersion, point = null)

    private inner class Walks : AccessWalks {
        override suspend fun stamp(stamp: AccessStamp): Int = logAccess.stamp(stamp)

        override suspend fun stampAll(stamps: List<AccessStamp>): Int = logAccess.stampAll(stamps)

        override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
            logAccess.aggregates(type, after, limit, point = null)

        override suspend fun holds(type: AggregateType): Boolean = logAccess.holds(type)

        override suspend fun walk(type: AggregateType): AccessWalk? = logAccess.walk(type)

        override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
            logAccess.replace(type, before, after)

        override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T {
            val (walk, point) = logAccess.claimPoint(type)
            return block(MongoClaimedLog(type, walk, point, aggregateReads, logAccess))
        }

        override fun serve(schemas: Map<AggregateType, String>) {
            collections.served = schemas.filterKeys { it.context == context }.mapKeys { (type, _) -> type.name }
        }
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        aggregateReads.readTail(ref, fromVersion, earlier)

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        aggregateReads.readEntries(ref, fromVersion, toVersion)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        aggregateReads.positionOf(ref, version, point = null)

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        aggregateReads.findByRequestId(ref, requestId)

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        aggregateReads.findByRequestId(type, tenantId, requestId)

    /**
     * A void is a document of [ref]'s type collection in [ref]'s partition, the request key alone and [VOID]
     * ([MongoLogLookups.voidIn]): it takes no sequence, so no tail, frontier or block sees it, and an append of the
     * request in that partition meets it.
     */
    override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup = dispatcher.mongo {
        lookups.voidIn(collections.writable(ref.type), ref, requestId, AppendDeadline(appendMillis))
    }

    /** The request key leads with the partition ([MongoLogLookups.sharesRequestKey]). */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        lookups.sharesRequestKey(one, other)

    /** The request key is unique within a partition: a creation's id is claimed ([MongoCreationClaims]). */
    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = creationClaims.claim(type, tenantId, requestId, claim)

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        var last = after ?: 0L
        var idle = pacer.interval
        var woken = false
        val missingSequences =
            MongoMissingSequences(
                context,
                partition,
                sequencer,
                placeholders,
                collections,
                committedCounters,
                dispatcher
            )
        while (true) {
            val mark = pacer.mark(partition)
            val batch = dispatcher.mongo { tailReads.read(partition, last) }
            batch.entries.forEach { emit(it) }
            last = batch.through
            val missing = batch.missing
            // Once it closed a remainder, the tail reads again at once: the placeholder lets it on.
            val closed = missingSequences.met(missing, batch.sealing)
            if (!batch.again && !closed) {
                val pace = pacer.await(partition, mark, batch.entries.isNotEmpty(), idle, woken && missing == null)
                idle = pace.idle
                woken = pace.woken
            }
        }
    }

    /**
     * Closes the remainder of this node's block of [partition], one range placeholder, so the next owner's tail does
     * not wait a grace at it. A node that stops without handing off leaves its block open: the tail resolves it
     * after [STALL_GRACE], as before. A closing that cannot be written now is left to the tail as well.
     */
    override suspend fun handedOff(partition: Int) {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        dispatcher.mongo { sequencer.handOff(partition)?.let { placeholders.close(it, deadline = null) } }
    }

    /**
     * The highest sequence of a stream in [partition], read counter-first through bounded `_id`-indexed tail-window
     * finds across the collections this log knows ([MongoLogHeads]); a placeholder is no stream, and a reader that
     * reads the tail up to the head waits for a stream there. The counter is the blocks reserved, not the streams
     * written. A stream may still land below it, in an open block: another node's, or this node's while its group
     * commit writes one collection after another. A caller that needs a point nothing lands below any more reads
     * [frontier].
     *
     * The read also checks the context's registry: a collection another node registered since this log last read it
     * (a new aggregate type's first commit, written by the partition's previous owner) makes it read the registry again
     * before scanning the collections, so the head never misses the streams of a collection it has not seen yet. It
     * starts from the partition's counter: a partition without one is refused.
     */
    override suspend fun head(partition: Int): Long? {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        return dispatcher.mongo { tailReads.headOf(partition) }
    }

    /**
     * The head, capped at the counter's own sequence as read, or below them the sequence before the first that an open
     * block may still take ([MongoFrontier]).
     */
    override suspend fun frontier(partition: Int): Long {
        require(partition in 0 until partitions) { "No partition $partition among $partitions." }
        return dispatcher.mongo { frontiers.frontierOf(partition) }
    }

    /** One find of the counters asked about, against the other nodes' blocks the last call saw ([MongoForeignBlocks]). */
    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> =
        dispatcher.mongo { foreignBlocks.appendedElsewhere(cursors) }

    /**
     * The heads of [partitions], as [head] gives each, through counter-first bounded `_id`-indexed tail-window finds
     * per collection ([MongoLogHeads]): their counters, the registry, and one bounded tail-window `find` per known
     * collection per 64-partition chunk (falling back below the window only when a trailing block holds no committed
     * stream).
     */
    override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
        partitions.forEach { require(it in 0 until this.partitions) { "No partition $it among ${this.partitions}." } }
        if (partitions.isEmpty()) {
            return emptyMap()
        }
        return dispatcher.mongo { tailReads.headsOf(partitions) }
    }

    internal companion object {
        /** The registry of aggregate collections, shared by the logs of every context. */
        const val REGISTRY = "wow_log_aggregate"
        const val PREFIX = "wow_log"
        const val PARTITIONS_PREFIX = "wow_log_partition"

        /** The registry document recording a log's partition count: its counters' name, then this. */
        const val PARTITIONS_MARKER = "#partitions"
        const val PARTITIONS = "partitions"

        const val AGGREGATE = "aggregate"
        const val BRANCH = "branch"
        const val HEAD = "head"

        /** The sequences one reservation of a partition's counter gives a node. */
        const val BLOCK = 256L

        /** The most blocks an append takes when each was sealed under it before it gives up. */
        const val MAX_SEALED = 4

        /** How long the tail waits at a missing sequence before it resolves it through the open blocks. */
        val STALL_GRACE: Duration = 1.seconds

        /** A placeholder's field: why its sequence holds no stream. */
        const val GAP = "gap"

        /** A range placeholder's last sequence. */
        const val GAP_TO = "gap_to"

        /** The node that wrote a placeholder. */
        const val GAP_NODE = "gap_node"

        /** A sequence whose stream was refused or conflicted. */
        const val GAP_FAILED = "failed"

        /** A sequence whose stream's write had an unknown outcome and did not land. */
        const val GAP_UNKNOWN = "unknown"

        /** A block's unused remainder. */
        const val GAP_CLOSED = "closed"

        /** A sequence of a block a seal covered: final only as [MongoTailReads.read] says (#7597). */
        const val GAP_SEALED = "sealed"

        const val ID = "_id"
        const val PARTITION = "partition"
        const val SEQUENCE = "sequence"
        const val TENANT_ID = "tenant_id"
        const val AGGREGATE_ID = "aggregate_id"
        const val VERSION = "version"
        const val COMMAND_ID = "command_id"
        const val REQUEST_ID = "request_id"

        /** The mark of a void ([EventLog.voidRequest]): a document of the request key alone, which no stream has. */
        const val VOID = "void"
        const val COMMAND_TYPE = "command_type"
        const val COMMIT_TIME = "commit_time"
        const val OWNER_ID = "owner_id"
        const val SPACE_ID = "space_id"
        const val CAUSATION = "causation"
        const val CORRELATION_ID = "correlation_id"
        const val CAUSATION_ID = "causation_id"
        const val HEADERS = "headers"

        /** The keys a commit reserved and released: the text of its [me.ahoo.wow.spi.log.KeyChanges]. */
        const val KEY_CHANGES = "key_changes"
        const val OPERATOR = "operator"
        const val ACCESS = "access"
        const val ACCESS_VERSION = "access_version"
        const val ACCESS_AS_OF_EPOCH = "access_as_of_epoch"

        /** The tenant-scoped keys of a stream's built-in access attributes ([me.ahoo.wow.mongo.MongoAccess.keys]). */
        const val ACCESS_KEY = "access_key"

        /** A registry document's access walk: `{schema, epoch, heads: {partition: head}, cursor, walked, completed, crossings}`. */
        const val ACCESS_WALK = "access_walk"
        const val TRANSPORT = "transport"
        const val CONTEXT = "context"
        const val EVENTS = "events"
        const val NAME = "name"
        const val REVISION = "revision"

        /** An event's data in a log document's `events`, `body` as the events query model names it. */
        const val BODY = "body"
        const val VERSION_KEY = "version_key"
        const val REQUEST_KEY = "request_key"

        /** The index of `_id`, an entry's position: the one a duplicate position names. */
        const val POSITION_INDEX = "index: _id_ "

        /** The index of the request key: the one a duplicate request names. */
        const val REQUEST_INDEX = "index: $REQUEST_KEY "

        /** The bits of a position's sequence in its `_id`, below its partition's (12 bits, at most 4,096 partitions). */
        const val SEQUENCE_BITS: Int = 51

        /** The highest sequence a position holds: `2^51 - 1`. A partition gives out no sequence above it. */
        const val MAX_SEQUENCE: Long = (1L shl SEQUENCE_BITS) - 1

        /**
         * An entry's `_id`: its position, `partition << 51 | sequence`, one long, so that the
         * position needs no index of its own and a partition's entries are one range of `_id`, in sequence order.
         */
        fun positionId(partition: Int, sequence: Long): Long = (partition.toLong() shl SEQUENCE_BITS) or sequence

        /**
         * The highest `_id` of [partition]'s positions, the upper bound of its range, inclusive. Not
         * `positionId(partition + 1, 0)`, which for the last of 4,096 partitions is `1 shl 63` and overflows to
         * `Long.MIN_VALUE` (#6746): here it is `Long.MAX_VALUE`.
         */
        fun lastPositionId(partition: Int): Long = positionId(partition, MAX_SEQUENCE)

        /** The version of this layout. */
        const val FORMAT = 1

        /** A stream's facts: every field but the transport. */
        val FACTS: Bson = Projections.exclude(TRANSPORT)
    }
}
