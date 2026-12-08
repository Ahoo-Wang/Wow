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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The store every node's [SimLog] writes: one [InMemoryEventLog], whose appends take their sequence under the lock that
 * commits them, as PostgreSQL's counter row is held to the commit, so no sequence is ever open below a commit. It also
 * keeps which node appended each entry, which the owner's tail ([SimTail]) needs to tell its own commits from others'.
 * With a [context] it holds that context's streams alone, as a node's log does.
 */
class SimStore(val partitions: Int, context: String? = null) {
    val log = InMemoryEventLog(partitions, context)
    private val writers = ConcurrentHashMap<LogPosition, Int>()

    /** The node that appended the entry at [position]; null for none. */
    fun writerOf(position: LogPosition): Int? = writers[position]

    internal fun wrote(position: LogPosition, node: Int) {
        writers[position] = node
    }
}

/**
 * Node [node]'s log over [store]: what it does is the store's, and each call is a seam of [sim] that draws its latency
 * and, rarely, a failure of the store. An append has a seam before it writes and one after (the commit made, its answer
 * on its way back): a failure before it writes nothing, one after it leaves a commit whose caller is told
 * [AppendOutcome.Unknown]. A read that fails throws [IOException]. Each commit is recorded ([Commit]) as soon as the
 * store's append returns, with nothing that suspends in between, so on the scheduler's one thread its step is the
 * commit's.
 *
 * Without a [sim] it is the store with no seam, as the event log's contract suite runs it; [hold], when given, is
 * called before each write, as the suite's writer held in flight is.
 */
class SimLog(
    private val store: SimStore,
    private val node: Int,
    private val sim: Sim? = null,
    private val hold: (() -> Unit)? = null,
) : EventLog by store.log {
    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        failedAt("append.before")?.let { return AppendOutcome.Unknown.of(it) }
        hold?.invoke()
        val outcome = store.log.append(stream, transport)
        if (outcome is AppendOutcome.Committed) committed(stream, outcome.position)
        return failedAt("append.after")?.let { AppendOutcome.Unknown.of(it) } ?: outcome
    }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        failedAt("appendAll.before")?.let { failure -> return streams.map { AppendOutcome.Unknown.of(failure) } }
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
        reading("read")
        emitAll(store.log.read(ref, fromVersion, toVersion))
    }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
        reading("readTail")
        return store.log.readTail(ref, fromVersion, earlier)
    }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = flow {
        reading("readEntries")
        emitAll(store.log.readEntries(ref, fromVersion, toVersion))
    }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? {
        reading("positionOf")
        return store.log.positionOf(ref, version)
    }

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? {
        reading("findByRequestId")
        return store.log.findByRequestId(ref, requestId)
    }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): EventStreamRecord? {
        reading("findByRequestId")
        return store.log.findByRequestId(type, tenantId, requestId)
    }

    override suspend fun head(partition: Int): Long? {
        reading("head")
        return store.log.head(partition)
    }

    override suspend fun frontier(partition: Int): Long {
        reading("frontier")
        return store.log.frontier(partition)
    }

    private fun committed(stream: EventStreamRecord, position: LogPosition) {
        store.wrote(position, node)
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
            )
        }
    }

    /** The seam [name]: the store's failure there, null when it answers. */
    private suspend fun failedAt(name: String): IOException? {
        val sim = sim ?: return null
        sim.seam(node, name)
        return if (sim.storeFails(node, name)) IOException("The store failed at $name on node $node.") else null
    }

    private suspend fun reading(name: String) {
        failedAt(name)?.let { throw it }
    }
}
