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

package me.ahoo.wow.simulation

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.VersionPages
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap

/**
 * The store of a fake log that gives its sequences out ahead of its writes, as MongoDB's does: each node takes a block
 * of [BLOCK] sequences, numbers its streams from it before it writes them, and uses every other sequence, so that the
 * kit meets sequences a backend leaves unused. [rules] says how it answers the questions the contract asks of such a
 * log; only [Rules.CORRECT] keeps the contract.
 *
 * A sequence left open past a grace (its writer crashed, or is paused) is sealed ([sealStalled]): it is left unused,
 * the writer's block is dropped, and a write that comes to it late is taken again from a new block above ([commit]
 * answers null). [now] is the time the grace is read against. It seals more often than MongoDB's log does, which seals
 * only a sequence another node's block holds, that a tail waits at with something past it, a grace after the tail
 * found it missing: here any node's tail seals, the writer's own included, a grace after the sequence was taken, a lone
 * write at the top too. The only effect is a commit landing higher, which MongoDB's seals produce as well.
 */
class BlockStore(private val rules: Rules, private val now: () -> Long = { 0L }) {
    enum class Rules {
        /**
         * A node that would number a stream below another node's leaves its block for a new one above every sequence
         * given out, so nothing is taken below a commit; a tail and the frontier stop below the lowest stream in flight.
         */
        CORRECT,

        /**
         * A node keeps numbering from its own block, below the others' commits, and a tail delivers whatever committed
         * up to the highest sequence, with no rule for an open block. Its frontier stops below every open block and
         * stream in flight, so only the tail is wrong.
         */
        SKIPPING_TAIL,

        /** As [CORRECT], but its frontier is the head, which a stream in flight below it later commits under. */
        PASSED_FRONTIER,

        /** As [CORRECT], but its frontier lies one past its head. */
        FRONTIER_PAST_HEAD,

        /** As [CORRECT], but a commit's outcome names the sequence after the one it took. */
        MISREPORTED_POSITION,

        /**
         * As [CORRECT], but a group takes its sequences in reverse: an aggregate's later version lies below its
         * earlier one, and a tail gives them in that order.
         */
        REVERSED_GROUP,

        /** As [CORRECT], but a tail from the start (no position) starts at the frontier, as one from the end would. */
        START_AT_END,

        /** As [CORRECT], but a node held while it writes gives the write up, writing nothing, once it is let go. */
        GIVES_UP_HELD,

        /** As [CORRECT], but a node is held while it holds the store, so no other node writes until it is let go. */
        HOLDS_THE_STORE,

        /**
         * As [CORRECT], but a request is unique within a partition only, and each node keeps its creation claims in
         * its own memory: two nodes' attempts of one creation, drawn in two partitions, both commit.
         */
        NODE_CLAIMS,

        /**
         * As [CORRECT], but a stream's version and request are checked against the store and then written, two steps
         * that only the node's own lock makes one: two nodes' appends of one version both commit.
         */
        NODE_KEYS,
    }

    private class Block(var next: Long, val end: Long)

    private class Partition {
        var reserved = 0L
        val blocks = HashMap<Int, Block>()
        val inFlight = TreeSet<Long>()
        val committed = TreeMap<Long, LogEntry>()

        /** Which node took each sequence in flight, and when. */
        val takers = HashMap<Long, Pair<Int, Long>>()
        val sealed = HashSet<Long>()
    }

    private val partitions = HashMap<Int, Partition>()

    private fun partition(index: Int): Partition = partitions.getOrPut(index) { Partition() }

    /** The sequence [node] numbers its next stream of [index] with, in flight until [commit] settles it. */
    @Synchronized
    fun take(node: Int, index: Int): Long {
        val partition = partition(index)
        // What the others gave out: their open blocks, and what committed (a sealed writer's block is dropped, its
        // commits stay).
        val others = maxOf(
            partition.blocks.filterKeys { it != node }.values.maxOfOrNull { it.next } ?: 0L,
            partition.committed.lastEntry()?.key ?: 0L,
        )
        val current = partition.blocks[node]
        val below = rules != Rules.SKIPPING_TAIL && current != null && current.next < others
        val block = if (current == null || current.next > current.end || below) {
            Block(partition.reserved + 1, partition.reserved + BLOCK).also {
                partition.reserved += BLOCK
                partition.blocks[node] = it
            }
        } else {
            current
        }
        return block.next.also {
            block.next += STEP
            partition.inFlight += it
            partition.takers[it] = node to now()
        }
    }

    /**
     * Seals every sequence of [index] taken before [before] and still in flight, as a tail seals a stalled
     * block's sequences: left unused, its writer's block dropped. The sequences sealed, in order.
     */
    @Synchronized
    fun sealStalled(index: Int, before: Long): List<Long> {
        val partition = partition(index)
        val stalled = partition.inFlight.filter { (partition.takers[it]?.second ?: Long.MAX_VALUE) < before }
        stalled.forEach { sequence ->
            partition.inFlight -= sequence
            partition.sealed += sequence
            partition.takers.remove(sequence)?.let { (node, _) -> partition.blocks.remove(node) }
        }
        return stalled
    }

    /** Whether the store's keys hold a write: else a node checks them apart from its write ([Rules.NODE_KEYS]). */
    val keyed: Boolean get() = rules != Rules.NODE_KEYS

    /** Whether a group takes its sequences in reverse ([Rules.REVERSED_GROUP]). */
    val reversesGroups: Boolean get() = rules == Rules.REVERSED_GROUP

    /** Whether a held write is given up ([Rules.GIVES_UP_HELD]). */
    val givesUpHeld: Boolean get() = rules == Rules.GIVES_UP_HELD

    /** Whether a node is held while it holds the store ([Rules.HOLDS_THE_STORE]). */
    val holdsTheStore: Boolean get() = rules == Rules.HOLDS_THE_STORE

    /** Whether a node keeps its creation claims in its own memory ([Rules.NODE_CLAIMS]). */
    val claimsInNode: Boolean get() = rules == Rules.NODE_CLAIMS

    /** Whether a tail from the start starts at the frontier ([Rules.START_AT_END]). */
    val startsAtEnd: Boolean get() = rules == Rules.START_AT_END

    /**
     * Settles [sequence]: commits [stream] at it, or leaves it unused when the store's keys refuse the stream, or when
     * [refusal], a node's own check, did; null when the sequence was sealed meanwhile, so the write is taken again.
     */
    @Synchronized
    fun commit(
        index: Int,
        sequence: Long,
        stream: EventStreamRecord,
        transport: ByteArray?,
        refusal: AppendOutcome? = null,
    ): AppendOutcome? {
        val partition = partition(index)
        if (partition.sealed.remove(sequence)) return null
        partition.inFlight -= sequence
        partition.takers.remove(sequence)
        val outcome = refusal ?: if (keyed) refusal(stream, index) else null
        if (outcome != null) return outcome
        val position = LogPosition(index, sequence)
        partition.committed[sequence] = LogEntry.of(position, stream, transport)
        val reported = if (rules == Rules.MISREPORTED_POSITION) LogPosition(index, sequence + 1) else position
        return AppendOutcome.Committed.of(reported)
    }

    /**
     * The voids of requests ([EventLog.voidRequest]), by their key, each by the partition it lies in (a request
     * keyed within a partition, [Rules.NODE_CLAIMS], may be voided in several): held by the store's request keys beside
     * the streams, and seen by nothing else. Each keeps the source it was first written with.
     */
    private val voids = HashMap<Triple<AggregateType, String, String>, MutableMap<Int, RequestLookup.Voided>>()

    /**
     * What holds the request key of [requestId] for an append of [ref] to [index]: the stream committed for it, a void,
     * or null; a node that keeps its creation claims ([Rules.NODE_CLAIMS]) keys a request within a partition, as
     * MongoDB does.
     */
    @Synchronized
    fun requestHeld(ref: AggregateRef, requestId: String, index: Int): RequestLookup? {
        voids[Triple(ref.type, ref.tenantId, requestId)]?.let { if (claimsInNode) it[index] else it.values.first() }
            ?.let { return it }
        return partitions.values.flatMap { it.committed.values }.firstOrNull {
            it.stream.ref.type == ref.type && it.stream.ref.tenantId == ref.tenantId &&
                it.stream.requestId == requestId && (!claimsInNode || it.position.partition == index)
        }?.stream
    }

    /**
     * Voids [requestId], of a command of [sourceAppendId], where an append of [ref] to [index] meets its key, unless
     * something holds it: what does.
     */
    @Synchronized
    fun void(ref: AggregateRef, requestId: String, sourceAppendId: String?, index: Int): RequestLookup =
        requestHeld(ref, requestId, index) ?: RequestLookup.Voided.of(sourceAppendId).also {
            voids.getOrPut(Triple(ref.type, ref.tenantId, requestId)) { HashMap() }[index] = it
        }

    /** What holds [requestId]'s key in [type] and [tenantId], in any partition: a stream, a void, or null. */
    @Synchronized
    fun requestHeldAnywhere(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        entries().firstOrNull {
            it.stream.ref.type == type && it.stream.ref.tenantId == tenantId && it.stream.requestId == requestId
        }?.stream ?: voids[Triple(type, tenantId, requestId)]?.values?.first()

    /** What the store's keys answer [stream]: a duplicate of its request, a void, a conflict of its version, or null. */
    @Synchronized
    fun refusal(stream: EventStreamRecord, index: Int): AppendOutcome? {
        when (val held = requestHeld(stream.ref, stream.requestId, index)) {
            is EventStreamRecord -> return AppendOutcome.AlreadyCommitted.of(held)
            is RequestLookup.Voided -> return AppendOutcome.Voided.of(held.sourceAppendId)
            null -> Unit
        }
        val entries = partitions.values.flatMap { it.committed.values }
        val current = entries.filter { it.stream.ref == stream.ref }.maxOfOrNull { it.stream.version } ?: 0
        return if (stream.version != current + 1) AppendOutcome.Conflict.of(current) else null
    }

    /** What a tail after [cursor] may deliver now, in sequence order. */
    @Synchronized
    fun deliverable(index: Int, cursor: Long): List<LogEntry> {
        val partition = partition(index)
        val bound = if (rules == Rules.SKIPPING_TAIL) Long.MAX_VALUE else lowestOpen(partition, blocks = false)
        // A cursor at or past the lowest open sequence (a tail that started at the head) waits for it.
        if (bound <= cursor) return emptyList()
        return partition.committed.tailMap(cursor, false).headMap(bound, false).values.toList()
    }

    @Synchronized
    fun head(index: Int): Long? = partition(index).committed.lastEntry()?.key

    @Synchronized
    fun frontier(index: Int): Long {
        val partition = partition(index)
        val head = partition.committed.lastEntry()?.key ?: 0L
        return when (rules) {
            Rules.PASSED_FRONTIER -> head
            Rules.FRONTIER_PAST_HEAD -> head + 1
            Rules.SKIPPING_TAIL -> minOf(head, lowestOpen(partition, blocks = true) - 1)
            else -> minOf(head, lowestOpen(partition, blocks = false) - 1)
        }
    }

    /** The lowest sequence that may still commit: in flight, or, with [blocks], the next of an open block. */
    private fun lowestOpen(partition: Partition, blocks: Boolean): Long {
        val nexts = if (blocks) partition.blocks.values.filter { it.next <= it.end }.map { it.next } else emptyList()
        return (nexts + listOfNotNull(partition.inFlight.firstOrNull())).minOrNull() ?: Long.MAX_VALUE
    }

    @Synchronized
    fun entries(): List<LogEntry> = partitions.values.flatMap { it.committed.values }

    companion object {
        const val BLOCK = 16L
        const val STEP = 2L
    }
}

/**
 * A node's log over [store]: it numbers a stream from its block, calls [hold] (blocking, as the kit's held writer is),
 * then [between] (suspending, where a simulation interleaves the other nodes while the sequence is open), then writes
 * it; a sequence sealed meanwhile is taken again from a new block. Each commit is handed to [committed] as it lands.
 * Reads see what committed; a tail looks again every [poll] milliseconds.
 */
internal class BlockLog(
    private val store: BlockStore,
    private val node: Int,
    override val partitions: Int,
    private val hold: (() -> Unit)? = null,
    private val between: (suspend () -> Unit)? = null,
    private val committed: (EventStreamRecord, LogPosition) -> Unit = { _, _ -> },
    private val poll: Long = 1L,
) : EventLog {
    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        val partition = Partitioner.partitionOf(stream.ref, partitions)
        var sequence = store.take(node, partition)
        if (store.holdsTheStore) synchronized(store) { hold?.invoke() } else hold?.invoke()
        between?.invoke()
        if (hold != null && store.givesUpHeld) {
            val givenUp = AppendOutcome.Unknown.of(IllegalStateException("The held write was given up."))
            return store.commit(partition, sequence, stream, transport, givenUp) ?: givenUp
        }
        while (true) {
            settle(partition, sequence, stream, transport)?.let { return it }
            // Sealed while it waited: it lands from a new block above, as a write released past its grace does.
            sequence = store.take(node, partition)
        }
    }

    /** [stream] committed at [sequence], or refused; null when the sequence was sealed. */
    private suspend fun settle(
        partition: Int,
        sequence: Long,
        stream: EventStreamRecord,
        transport: ByteArray?,
    ): AppendOutcome? {
        val outcome = if (store.keyed) {
            store.commit(partition, sequence, stream, transport)
        } else {
            own.withLock {
                val refusal = store.refusal(stream, partition)
                // The check and the write apart: another node's append of the same version may check in between, the
                // longer as a run draws it.
                yield()
                between?.invoke()
                store.commit(partition, sequence, stream, transport, refusal)
            }
        }
        if (outcome is AppendOutcome.Committed) committed(stream, outcome.position)
        return outcome
    }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        if (!store.reversesGroups) return super.appendAll(streams)
        val partition = Partitioner.partitionOf(streams.first().stream.ref, partitions)
        val taken = streams.map { store.take(node, partition) }.reversed()
        return streams.zip(taken).map { (append, sequence) ->
            checkNotNull(store.commit(partition, sequence, append.stream, append.transport)) { "Sealed in a group." }
        }
    }

    /** What makes a node's check and write one where the store's keys do not ([BlockStore.Rules.NODE_KEYS]). */
    private val own = Mutex()

    private fun entriesOf(ref: AggregateRef, fromVersion: Int, toVersion: Int): List<LogEntry> =
        store.entries().filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }
            .sortedBy { it.stream.version }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        entriesOf(ref, fromVersion, toVersion).map { it.stream }.asFlow()

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        return entriesOf(ref, fromVersion, Int.MAX_VALUE).mapNotNull { it.stream.keyChanges }
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
        require(fromVersion >= 1) { "A stream has a version from 1." }
        require(earlier >= 0) { "At most a non-negative number of earlier requests." }
        val (tail, before) = entriesOf(ref, 1, Int.MAX_VALUE).map { it.stream }
            .partition { it.version >= fromVersion }
        val keys = before.takeLast(earlier).asReversed().map(CommittedRequest::of)
        return AggregateTail.of(tail.take(VersionPages.SIZE), keys)
    }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        entriesOf(ref, fromVersion, toVersion).asFlow()

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        entriesOf(ref, version, version).singleOrNull()?.position

    /** A void of the model lies where [ref]'s append goes, held by the store's request keys ([BlockStore.void]). */
    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup =
        store.void(ref, requestId, sourceAppendId, Partitioner.partitionOf(ref, partitions))

    /** Within a partition where a node keeps its claims, else across the type, as [BlockStore.requestHeld] keys it. */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
        one.type == other.type && one.tenantId == other.tenantId && (
            !store.claimsInNode ||
                Partitioner.partitionOf(one, partitions) == Partitioner.partitionOf(other, partitions)
            )

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        store.requestHeld(ref, requestId, Partitioner.partitionOf(ref, partitions))

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        store.requestHeldAnywhere(type, tenantId, requestId)

    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = if (store.claimsInNode) claims.getOrPut(Triple(type, tenantId, requestId)) { claim } else claim

    override suspend fun hasCreationClaims(type: AggregateType): Boolean =
        store.claimsInNode && claims.keys.any { it.first == type }

    /** This node's creation claims, where it keeps them ([BlockStore.Rules.NODE_CLAIMS]). */
    private val claims = ConcurrentHashMap<Triple<AggregateType, String, String>, CreationClaim>()

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
        var cursor = after ?: if (store.startsAtEnd) store.frontier(partition) else 0L
        while (true) {
            val next = store.deliverable(partition, cursor)
            next.forEach {
                emit(it)
                cursor = it.position.sequence
            }
            if (next.isEmpty()) delay(poll)
        }
    }

    override suspend fun head(partition: Int): Long? = store.head(checked(partition))

    override suspend fun frontier(partition: Int): Long = store.frontier(checked(partition))

    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> =
        heads(cursors.keys).filter { (partition, head) -> head != null && head > cursors.getValue(partition) }.keys

    override suspend fun handedOff(partition: Int) {
        checked(partition)
    }

    private fun checked(partition: Int): Int =
        partition.also { require(it in 0 until partitions) { "No partition $it among $partitions." } }
}
