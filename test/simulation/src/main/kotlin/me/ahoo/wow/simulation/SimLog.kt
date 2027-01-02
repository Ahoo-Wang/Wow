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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.requireChains
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** One run of a node between restarts: [node] and its [incarnation]. */
data class Writer(val node: Int, val incarnation: Int)

/** How a store gives its sequences out: as each of the two shapes of durable log the framework ships does. */
enum class LogMode {
    /**
     * One counter held to the commit, as PostgreSQL's counter row is: an append takes its sequence under the lock that
     * commits it ([InMemoryEventLog]), so no sequence is ever open below a commit, and the frontier is the head.
     */
    COUNTER,

    /**
     * Blocks given out ahead of the writes, as MongoDB's log does ([BlockStore]): each node numbers its streams from
     * its own block before it writes them, so a sequence may stay open below other nodes' later commits, sequences go
     * unused, and a sequence left open past its grace is sealed by a tail ([BlockStore] says how this differs).
     */
    BLOCKS,
}

/**
 * The store every node's [SimLog] writes, in [mode]'s shape. [log] is its view for reads, which every node shares;
 * each run of a node writes through its own log ([writerFor]), which in [LogMode.BLOCKS] holds that run's blocks. It also
 * keeps which run of a node appended each entry, which the owner's tail ([SimTail]) needs to tell its own commits from
 * others'. With a [context] a counter store holds that context's streams alone, as a node's log does; [now] is the time
 * a block store reads its seals' grace against, and [rules] how it keeps the contract: only [BlockStore.Rules.CORRECT]
 * does, and a wrong rule shows what the simulation catches of a store that breaks it.
 */
class SimStore(
    val partitions: Int,
    val context: String? = null,
    val mode: LogMode = LogMode.COUNTER,
    now: () -> Long = { 0L },
    rules: BlockStore.Rules = BlockStore.Rules.CORRECT,
) {
    init {
        Partitioner.requirePartitions(partitions)
    }

    private val blocks: BlockStore? = if (mode == LogMode.BLOCKS) BlockStore(rules, now) else null

    val log: EventLog =
        blocks?.let { BlockLog(it, READER, partitions, poll = POLL) } ?: InMemoryEventLog(partitions, context)
    private val writers = ConcurrentHashMap<LogPosition, Writer>()

    /**
     * The log [writer] appends through: the shared one of a counter store; a block store's own for that run of a node,
     * which takes its sequences from its own blocks, calls [hold] and then [between] while a taken sequence is open, and
     * hands each commit to [committed] as it lands.
     */
    internal fun writerFor(
        writer: Writer,
        hold: (() -> Unit)?,
        between: (suspend () -> Unit)?,
        committed: (EventStreamRecord, LogPosition) -> Unit,
    ): EventLog = blocks?.let {
        BlockLog(it, writer.node * RUNS + writer.incarnation + 1, partitions, hold, between, committed, POLL)
    } ?: log

    /** The sequences of [partition] a tail seals, open since before [before]: none in a counter store. */
    internal fun sealStalled(partition: Int, before: Long): List<Long> =
        blocks?.sealStalled(partition, before).orEmpty()

    /** Every entry the store holds, in each partition's sequence order: what a run's commits are reconciled with. */
    internal suspend fun entries(): List<LogEntry> =
        blocks?.entries() ?: (0 until partitions).flatMap { deliverableAfter(it, 0L) }

    /** The entries of [partition] after [cursor] a tail may deliver now, in sequence order, without waiting. */
    internal suspend fun deliverableAfter(partition: Int, cursor: Long): List<LogEntry> {
        blocks?.let { return it.deliverable(partition, cursor) }
        val head = log.head(partition) ?: 0L
        return if (head <= cursor) emptyList() else log.tail(partition, cursor).take((head - cursor).toInt()).toList()
    }

    /** The run of a node that appended the entry at [position]; null for none. */
    fun writerOf(position: LogPosition): Writer? = writers[position]

    internal fun wrote(position: LogPosition, writer: Writer) {
        writers[position] = writer
    }

    private companion object {
        /** The id of the view every node reads through, which never writes. */
        const val READER = 0

        /** Room for each node's runs in a block store's node ids. */
        const val RUNS = 1_000

        /** How often a block store's tail looks again, in milliseconds of the run's time. */
        const val POLL = 50L
    }
}

/**
 * Incarnation [incarnation] of node [node]'s log over [store]: what it does is the store's, and each call is a seam of
 * [sim] that draws its latency and, rarely, a failure of the store.
 *
 * - An append has a seam before it writes and one after (the commit made, its answer on its way back). A failure
 *   before it writes nothing, and is answered [AppendOutcome.Unknown] or [AppendOutcome.Unwritable], or thrown; one
 *   after it leaves a commit, and is answered [AppendOutcome.Unknown] or thrown. The run draws which: a store may do
 *   any of them, so a throw tells its caller nothing. Each commit is recorded ([Commit]) as soon as the store's
 *   append returns, with nothing that suspends in between, so on the scheduler's one thread its step is the commit's.
 * - A read has a seam before the store serves it, where a failure throws [IOException], and one after, its answer on
 *   its way back: the store is read at the step the read is recorded ([Read]), and the caller goes on later.
 * - A void of a request is a write: a failure at the seam before it throws and writes nothing, one at the seam after
 *   it throws once the void is written, its answer lost, as a store's timeout leaves it. The caller voids again, and
 *   the second void answers the first.
 * - With [versionFirst], an append of a version already taken is a conflict before its request key is checked, as
 *   some stores report it; otherwise the request key comes first, as the in-memory log checks. Only a single append
 *   is checked so: a group goes to the store as it is.
 *
 * - In [LogMode.BLOCKS], a seam lies between the sequence taken from the run's block and the write (`append.open`),
 *   where the sequence is open below whatever the other nodes commit meanwhile.
 *
 * Without a [sim] it is the store with no seam, as the event log's contract suite runs it; [hold], when given, is
 * called before each write, as the suite's writer held in flight is (after the sequence is taken, in a block store).
 */
class SimLog(
    private val store: SimStore,
    private val node: Int,
    private val sim: Sim? = null,
    private val incarnation: Int = 0,
    private val versionFirst: Boolean = false,
    private val hold: (() -> Unit)? = null,
) : EventLog by store.log {
    /** Whether the store's own log hands each commit over as it lands ([LogMode.BLOCKS]); else it is recorded here. */
    private val handsOver = store.mode == LogMode.BLOCKS

    private val writer: EventLog = store.writerFor(
        Writer(node, incarnation),
        hold,
        sim?.let { sim -> { sim.seam(node, "append.open") } },
        ::committed,
    )

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        // A block store refuses what the in-memory log refuses, before anything is written.
        if (handsOver) store.context?.let { require(stream.ref.type.context == it) { "${stream.ref} is not in $it." } }
        failedBeforeWrite("append.before")?.let { return it }
        if (!handsOver) hold?.invoke()
        val outcome = conflictFirst(stream) ?: writer.append(stream, transport)
        if (!handsOver && outcome is AppendOutcome.Committed) committed(stream, outcome.position)
        failedAfterWrite("append.after")?.let { return it }
        acknowledged(stream, outcome)
        return outcome
    }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        if (handsOver && streams.size > 1) {
            val of = store.context ?: streams.first().stream.ref.type.context
            require(streams.all { it.stream.ref.type.context == of }) { "A group commit appends streams of $of." }
            requireChains(streams)
        }
        failedBeforeWrite("appendAll.before")?.let { failed -> return streams.map { failed } }
        if (!handsOver) hold?.invoke()
        val outcomes = writer.appendAll(streams)
        if (!handsOver) {
            streams.zip(outcomes).forEach { (append, outcome) ->
                if (outcome is AppendOutcome.Committed) committed(append.stream, outcome.position)
            }
        }
        failedAfterWrite("appendAll.after")?.let { failed -> return streams.map { failed } }
        streams.zip(outcomes).forEach { (append, outcome) -> acknowledged(append.stream, outcome) }
        return outcomes
    }

    /** Records that the node was answered [outcome] for [stream], when it is a commit. */
    private fun acknowledged(stream: EventStreamRecord, outcome: AppendOutcome) {
        if (outcome !is AppendOutcome.Committed) return
        sim?.record { step, at -> Acknowledged(step, at, node, stream.ref.id, stream.version, incarnation) }
    }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
        reading("read", ref) { store.log.read(ref, fromVersion, toVersion).toList() }.forEach { emit(it) }
    }

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
        reading("readKeyChanges", ref) { store.log.readKeyChanges(ref, fromVersion) }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        reading("readTail", ref) { store.log.readTail(ref, fromVersion, earlier) }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
        reading("readEntries", ref) { store.log.readEntries(ref, fromVersion, toVersion).toList() }.forEach { emit(it) }
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        reading("positionOf", ref) { store.log.positionOf(ref, version) }

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        reading("findByRequestId", ref) { store.log.findByRequestId(ref, requestId) }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        reading("findByRequestId", null) { store.log.findByRequestId(type, tenantId, requestId) }

    override suspend fun hasCreationClaims(type: AggregateType): Boolean =
        reading("hasCreationClaims", null) { store.log.hasCreationClaims(type) }

    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
        failedAt("voidRequest.before")?.let { throw it }
        val held = store.log.voidRequest(ref, requestId, sourceAppendId)
        failedAt("voidRequest.after")?.let { throw it }
        return held
    }

    override suspend fun head(partition: Int): Long? = reading("head", null) { store.log.head(partition) }

    override suspend fun frontier(partition: Int): Long = reading("frontier", null) { store.log.frontier(partition) }

    /** The conflict a store that checks the version first reports for [stream]; null to append. */
    private suspend fun conflictFirst(stream: EventStreamRecord): AppendOutcome? {
        if (!versionFirst) return null
        val current = store.log.read(stream.ref).toList().size
        return if (stream.version <= current) AppendOutcome.Conflict.of(current) else null
    }

    private fun committed(stream: EventStreamRecord, position: LogPosition) {
        store.wrote(position, Writer(node, incarnation))
        sim?.record { step, at ->
            Commit(
                step,
                at,
                node,
                stream.ref.id,
                stream.version,
                stream.requestId,
                stream.commandId,
                position.partition,
                position.sequence,
                incarnation,
            )
        }
    }

    /** The seam [name]: the store's failure there, null when it answers. */
    private suspend fun failedAt(name: String): IOException? {
        val sim = sim ?: return null
        sim.seam(node, name)
        return if (sim.storeFails(node, name)) IOException("$STORE_FAILED $name on node $node.") else null
    }

    /**
     * The seam [name] before a write: its failure answered unknown or unwritable, or thrown, as the run draws; null when
     * it writes.
     */
    private suspend fun failedBeforeWrite(name: String): AppendOutcome? {
        val sim = sim ?: return null
        val failure = failedAt(name) ?: return null
        return when (sim.tape.draw(ANSWERS_BEFORE)) {
            UNKNOWN -> AppendOutcome.Unknown.of(failure)
            UNWRITABLE -> AppendOutcome.Unwritable.of(failure)
            else -> throw failure
        }
    }

    /** The seam [name] after a write: its failure answered unknown or thrown, as the run draws; null when it answers. */
    private suspend fun failedAfterWrite(name: String): AppendOutcome? {
        val sim = sim ?: return null
        val failure = failedAt(name) ?: return null
        return if (sim.tape.draw(ANSWERS_AFTER) == UNKNOWN) AppendOutcome.Unknown.of(failure) else throw failure
    }

    /** [serve], the store's answer to the read [name] of [ref], with its seams before and after. */
    private suspend fun <T> reading(name: String, ref: AggregateRef?, serve: suspend () -> T): T {
        failedAt(name)?.let { throw it }
        val served = serve()
        val sim = sim ?: return served
        if (ref != null) sim.record { step, at -> Read(step, at, node, ref.id, name, incarnation) }
        sim.seam(node, "$name.reply")
        return served
    }

    companion object {
        /** How every failure the store is made to give begins: a failure that does not was not injected. */
        const val STORE_FAILED: String = "The store failed at"

        /** The draws of a failed append: answered unknown (the simplest), answered unwritable, or thrown. */
        private const val ANSWERS_BEFORE = 3
        private const val UNKNOWN = 0
        private const val UNWRITABLE = 1

        /** The draws once it wrote: answered unknown (the simplest), or thrown. */
        private const val ANSWERS_AFTER = 2

        /** Whether [failure], or one of its causes, is a failure this log was made to give. */
        fun injected(failure: Throwable): Boolean =
            causesOf(failure).any { it is IOException && it.message?.startsWith(STORE_FAILED) == true }
    }
}
