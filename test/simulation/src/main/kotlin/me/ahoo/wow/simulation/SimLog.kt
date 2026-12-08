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
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** One run of a node between restarts: [node] and its [incarnation]. */
data class Writer(val node: Int, val incarnation: Int)

/**
 * The store every node's [SimLog] writes: one [InMemoryEventLog], whose appends take their sequence under the lock that
 * commits them, as PostgreSQL's counter row is held to the commit, so no sequence is ever open below a commit. It also
 * keeps which run of a node appended each entry, which the owner's tail ([SimTail]) needs to tell its own commits from
 * others'. With a [context] it holds that context's streams alone, as a node's log does.
 */
class SimStore(val partitions: Int, context: String? = null) {
    val log = InMemoryEventLog(partitions, context)
    private val writers = ConcurrentHashMap<LogPosition, Writer>()

    /** The run of a node that appended the entry at [position]; null for none. */
    fun writerOf(position: LogPosition): Writer? = writers[position]

    internal fun wrote(position: LogPosition, writer: Writer) {
        writers[position] = writer
    }
}

/**
 * Incarnation [incarnation] of node [node]'s log over [store]: what it does is the store's, and each call is a seam of
 * [sim] that draws its latency and, rarely, a failure of the store.
 *
 * - An append has a seam before it writes and one after (the commit made, its answer on its way back). A failure
 *   before it writes nothing, and is thrown or answered [AppendOutcome.Unknown], as the run draws: a store may do
 *   either. One after it leaves a commit whose caller is told [AppendOutcome.Unknown]. Each commit is recorded
 *   ([Commit]) as soon as the store's append returns, with nothing that suspends in between, so on the scheduler's one
 *   thread its step is the commit's.
 * - A read has a seam before the store serves it, where a failure throws [IOException], and one after, its answer on
 *   its way back: the store is read at the step the read is recorded ([Read]), and the caller goes on later.
 * - With [versionFirst], an append of a version already taken is a conflict before its request key is checked, as
 *   some stores report it; otherwise the request key comes first, as the in-memory log checks. Only a single append
 *   is checked so: a group goes to the store as it is.
 *
 * Without a [sim] it is the store with no seam, as the event log's contract suite runs it; [hold], when given, is
 * called before each write, as the suite's writer held in flight is.
 */
class SimLog(
    private val store: SimStore,
    private val node: Int,
    private val sim: Sim? = null,
    private val incarnation: Int = 0,
    private val versionFirst: Boolean = false,
    private val hold: (() -> Unit)? = null,
) : EventLog by store.log {
    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        failedBeforeWrite("append.before")?.let { return it }
        hold?.invoke()
        val outcome = conflictFirst(stream) ?: store.log.append(stream, transport)
        if (outcome is AppendOutcome.Committed) committed(stream, outcome.position)
        return failedAt("append.after")?.let { AppendOutcome.Unknown.of(it) } ?: outcome
    }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        failedBeforeWrite("appendAll.before")?.let { failed -> return streams.map { failed } }
        hold?.invoke()
        val outcomes = store.log.appendAll(streams)
        streams.zip(outcomes).forEach { (append, outcome) ->
            if (outcome is AppendOutcome.Committed) committed(append.stream, outcome.position)
        }
        // A call of parts never throws once a part may be written: each part is told it is unknown.
        return failedAt("appendAll.after")?.let { failure -> streams.map { AppendOutcome.Unknown.of(failure) } }
            ?: outcomes
    }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
        reading("read", ref) { store.log.read(ref, fromVersion, toVersion).toList() }.forEach { emit(it) }
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        reading("readTail", ref) { store.log.readTail(ref, fromVersion, earlier) }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
        reading("readEntries", ref) { store.log.readEntries(ref, fromVersion, toVersion).toList() }.forEach { emit(it) }
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        reading("positionOf", ref) { store.log.positionOf(ref, version) }

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? =
        reading("findByRequestId", ref) { store.log.findByRequestId(ref, requestId) }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): EventStreamRecord? =
        reading("findByRequestId", null) { store.log.findByRequestId(type, tenantId, requestId) }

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

    /** The seam [name] before a write: its failure thrown or answered unknown, as the run draws; null when it writes. */
    private suspend fun failedBeforeWrite(name: String): AppendOutcome? {
        val sim = sim ?: return null
        val failure = failedAt(name) ?: return null
        if (sim.tape.chance(THROWN_PERCENT)) throw failure
        return AppendOutcome.Unknown.of(failure)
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

        /** How often a failure before a write is thrown rather than answered unknown. */
        private const val THROWN_PERCENT = 50

        /** Whether [failure], or one of its causes, is a failure this log was made to give. */
        fun injected(failure: Throwable): Boolean =
            causesOf(failure).any { it is IOException && it.message?.startsWith(STORE_FAILED) == true }
    }
}
