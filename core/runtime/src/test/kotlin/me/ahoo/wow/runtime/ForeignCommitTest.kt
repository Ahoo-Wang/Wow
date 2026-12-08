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

package me.ahoo.wow.runtime

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.kernel.BatchOutcome
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.QueuedCommand
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * The partition's owner is not the aggregate's only writer (#8427): another node commits without the lease (a
 * forward that surely did not reach the owner, D71), so the owner's cached state may be behind the log. A decide that
 * does I/O is not run again for a request that already committed, whoever committed it, and a state the owner knows
 * to be behind is never cached again: neither when its tail's notice ([LruStateCache.dropBefore]) lands while a
 * command holds the state, nor when a lookup itself finds the request committed past it.
 *
 * Each interleaving is held by a hook the log or the decision runs at the point where the notice lands, not by time.
 */
class ForeignCommitTest {
    private val log = HookedLog(InMemoryEventLog())
    private val states = LruStateCache(capacity = 64)

    /** The decisions of [Check], the command whose decide does I/O. */
    private var checks = 0

    /** Run by [Fill]'s decision before it decides, once. */
    private var deciding: (() -> Unit)? = null

    /** The version of each state [Fill] was decided on. */
    private val fills = mutableListOf<Int>()

    private val model = aggregate<Tank>("tests", "tank") {
        initial { Tank() }
        decide<Open>(Creation.REQUIRED) { _, command -> Decision.events(Opened(command.limit)) }
        decide<Fill> { state, command ->
            deciding?.also { deciding = null }?.invoke()
            fills += state.version
            if (state.total + command.amount > state.limit) {
                Decision.reject("tank.full", "The tank holds ${state.limit}.")
            } else {
                Decision.events(Filled(command.amount))
            }
        }
        decide<Drain> { _, command -> Decision.events(Drained(command.amount)) }
        decideSuspending<Check> { _, command ->
            checks++
            Decision.events(Checked(command.tag))
        }
        evolve<Opened> {
            limit = it.limit
            version++
        }
        evolve<Filled> {
            total += it.amount
            version++
        }
        evolve<Drained> {
            total -= it.amount
            version++
        }
        evolve<Checked> { version++ }
    }

    private val ref = model.type.ref("tenant", "tank-1")

    /** The partition's owner, caching its states. */
    private val owner = Kernel(log, states = states)

    /** Another node, which caches nothing here. */
    private val other = Kernel(log)

    private var sequence = 0

    private fun command(body: Any, requestId: String = "request-${++sequence}") =
        Command("command-${++sequence}", requestId, ref, body)

    private suspend fun held(body: Any, requestId: String = "request-${++sequence}"): CommandOutcome =
        withContext(ExecutionLease.HELD) { owner.execute(model, command(body, requestId)) }

    /** [body] committed by another node, without the partition's lease. */
    private suspend fun elsewhere(body: Any, requestId: String = "request-${++sequence}"): EventStreamRecord =
        withContext(ExecutionLease.NOT_HELD) {
            (other.execute(model, command(body, requestId)) as CommandOutcome.Committed).stream
        }

    /** The owner's tail of the partition reading [stream], another node's commit, from the log. */
    private fun tailReads(stream: EventStreamRecord) {
        states.dropBefore(stream.ref, stream.version)
    }

    /** The version of the state the owner caches, null when none. */
    private fun cached(): Int? = states.take(ref)?.version

    @Test
    fun `a retry at the owner of a request another node committed does not run its decide that does I-O again`(): Unit =
        runTest {
            held(Open(10))
            elsewhere(Check("x"), requestId = "r").version.assert().isEqualTo(2)
            checks.assert().isEqualTo(1)
            // The owner's state is at version 1, its recent requests complete, its lease held; its tail has not read
            // the other node's commit yet.
            val retry = held(Check("x"), requestId = "r")
            (retry as CommandOutcome.AlreadyCommitted).stream.version.assert().isEqualTo(2)
            checks.assert().isEqualTo(1)
            cached().assert().isNull()
        }

    @Test
    fun `a duplicate the recent requests confirm is answered without caching a state the tail said is behind`(): Unit =
        runTest {
            held(Open(10))
            held(Fill(1), requestId = "p").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            // The notice lands while the retry holds the state, reading the stream that confirms its request.
            log.beforeRead = { tailReads(elsewhere(Fill(1))) }
            (held(Fill(1), requestId = "p") as CommandOutcome.AlreadyCommitted).stream.version.assert().isEqualTo(2)
            cached().assert().isNull()
        }

    @Test
    fun `a refusal whose request another node committed is a duplicate, the stale state not cached again`(): Unit =
        runTest {
            held(Open(2))
            held(Fill(2))
            elsewhere(Drain(1))
            elsewhere(Fill(1), requestId = "r").version.assert().isEqualTo(4)
            // Refused on the cached state at version 2, full; the lookup finds the request at version 4.
            (held(Fill(1), requestId = "r") as CommandOutcome.AlreadyCommitted).stream.version.assert().isEqualTo(4)
            cached().assert().isNull()
        }

    @Test
    fun `a duplicate a lookup finds past the cached state does not cache that state again`(): Unit = runTest {
        // No lease known (a Local router): states are cached, and a decide that does I/O looks its request id up.
        owner.execute(model, command(Open(10)))
        elsewhere(Check("x"), requestId = "r")
        (owner.execute(model, command(Check("x"), requestId = "r")) as CommandOutcome.AlreadyCommitted)
            .stream.version.assert().isEqualTo(2)
        checks.assert().isEqualTo(1)
        cached().assert().isNull()
    }

    @Test
    fun `a lookup that fails is answered unknown without caching a state the tail said is behind`(): Unit = runTest {
        owner.execute(model, command(Open(10)))
        log.beforeLookup = {
            tailReads(elsewhere(Fill(1)))
            throw IOException("The lookup failed.")
        }
        owner.execute(model, command(Check("x"))).assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        checks.assert().isZero()
        cached().assert().isNull()
    }

    @Test
    fun `a commit followed by another node's is not cached once the tail said so`(): Unit = runTest {
        held(Open(10))
        log.afterAppend = { tailReads(elsewhere(Fill(1))) }
        (held(Fill(1)) as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
        cached().assert().isNull()
        // The next command loads the log.
        (held(Fill(1)) as CommandOutcome.Committed).stream.version.assert().isEqualTo(4)
        cached().assert().isEqualTo(4)
    }

    @Test
    fun `a refusal on a state the log has moved past is decided again on the log`(): Unit = runTest {
        // Held on main as well: an answer that appends nothing reads the next version slot first.
        held(Open(1))
        held(Fill(1))
        log.beforeLookup = { tailReads(elsewhere(Drain(1))) }
        (held(Fill(1)) as CommandOutcome.Committed).stream.version.assert().isEqualTo(4)
        cached().assert().isEqualTo(4)
    }

    @Test
    fun `a state its partition was invalidated under is not cached again by the command holding it`(): Unit = runTest {
        held(Open(10))
        log.afterAppend = { states.invalidate(Partitioner.partitionOf(ref, log.partitions), log.partitions) }
        (held(Fill(1)) as CommandOutcome.Committed).stream.version.assert().isEqualTo(2)
        cached().assert().isNull()
    }

    @Test
    fun `a batch that cannot start does not cache again a state the tail said is behind`(): Unit = runTest {
        held(Open(1))
        held(Fill(1))
        val drained = elsewhere(Drain(1))
        // The notice lands while the batch holds the state, deciding its first command: refused, the tank full.
        deciding = { tailReads(drained) }
        fills.clear()
        val outcomes = withContext(ExecutionLease.HELD) {
            owner.executeBatch(model, listOf(QueuedCommand(command(Fill(1)))))
        }
        // Run again alone on the log, not on the state the batch was refused on: committed after the other node's drain.
        ((outcomes.single() as BatchOutcome.Done).outcome as CommandOutcome.Committed).stream.version
            .assert().isEqualTo(4)
        fills.assert().containsExactly(2, 3)
        cached().assert().isEqualTo(4)
    }

    @Test
    fun `a batch's commits followed by another node's are not cached once the tail said so`(): Unit = runTest {
        held(Open(10))
        log.afterAppend = { tailReads(elsewhere(Fill(1))) }
        val outcomes = withContext(ExecutionLease.HELD) {
            owner.executeBatch(model, listOf(QueuedCommand(command(Fill(1))), QueuedCommand(command(Fill(1)))))
        }
        outcomes.map { ((it as BatchOutcome.Done).outcome as CommandOutcome.Committed).stream.version }
            .assert().containsExactly(2, 3)
        cached().assert().isNull()
    }

    @Test
    fun `a batch whose own commits the tail reads back before it settles stays cached`(): Unit = runTest {
        held(Open(10))
        // An overflowed tail reads the batch's own commits back from the log before the batch puts its states.
        log.afterAppend = {
            states.dropBefore(ref, 2)
            states.dropBefore(ref, 3)
        }
        val outcomes = withContext(ExecutionLease.HELD) {
            owner.executeBatch(model, listOf(QueuedCommand(command(Fill(1))), QueuedCommand(command(Fill(1)))))
        }
        outcomes.map { ((it as BatchOutcome.Done).outcome as CommandOutcome.Committed).stream.version }
            .assert().containsExactly(2, 3)
        cached().assert().isEqualTo(3)
    }

    @Test
    fun `a scheduled command that waited for its slot looks its request id up again before deciding`(): Unit =
        runTest {
            val owner = Kernel(log, clock = { testScheduler.currentTime }, states = states)
            val other = Kernel(log, clock = { DUE })
            withContext(ExecutionLease.HELD) { owner.execute(model, command(Open(10))) }
            val slot = ScheduleContext("$ref#check@1", "check", 1, DUE).headers()
            val waiting = async {
                withContext(ExecutionLease.HELD) {
                    owner.execute(model, Command("c-owner", "r", ref, Check("x"), headers = slot))
                }
            }
            // Looked up, and waiting for its slot.
            runCurrent()
            withContext(ExecutionLease.NOT_HELD) {
                other.execute(model, Command("c-other", "r", ref, Check("x"), headers = slot))
            }.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            advanceUntilIdle()
            (waiting.await() as CommandOutcome.AlreadyCommitted).stream.version.assert().isEqualTo(2)
            checks.assert().isEqualTo(1)
        }

    @Test
    fun `a scheduled command that waits for its slot after its clock stepped back is decided again on the log`(): Unit =
        runTest {
            // Readings of the owner's clock, in turn, then the test's time past the slot: due when the command arrives,
            // stepped back when its attempt opens and when it starts waiting.
            val readings = ArrayDeque<Long>()
            val owner = Kernel(
                log,
                clock = { readings.removeFirstOrNull() ?: (testScheduler.currentTime + DUE) },
                states = states,
            )
            val other = Kernel(log, clock = { DUE })
            withContext(ExecutionLease.HELD) { owner.execute(model, command(Open(10))) }
            readings.addAll(listOf(DUE, 0, 0))
            val slot = ScheduleContext("$ref#check@1", "check", 1, DUE).headers()
            val waiting = async {
                withContext(ExecutionLease.HELD) {
                    owner.execute(model, Command("c-owner", "r", ref, Check("x"), headers = slot))
                }
            }
            runCurrent()
            withContext(ExecutionLease.NOT_HELD) {
                other.execute(model, Command("c-other", "r", ref, Check("x"), headers = slot))
            }.assert().isInstanceOf(CommandOutcome.Committed::class.java)
            advanceUntilIdle()
            (waiting.await() as CommandOutcome.AlreadyCommitted).stream.version.assert().isEqualTo(2)
            checks.assert().isEqualTo(1)
        }

    @Test
    fun `a conflict whose lookup failed looks the request id up again before deciding I-O again`(): Unit = runTest {
        // Without recent requests, only a lookup tells a committed request: the conflict's, or the next attempt's.
        val owner = Kernel(log, states = states, options = KernelOptions(recentRequests = 0))
        owner.execute(model, command(Open(10)))
        log.versionFirst = true
        // Another node commits the request while the owner decides it; the conflict's lookup then fails.
        log.beforeAppend = {
            elsewhere(Check("x"), requestId = "r")
            log.beforeLookup = { throw IOException("The lookup failed.") }
        }
        (owner.execute(model, command(Check("x"), requestId = "r")) as CommandOutcome.AlreadyCommitted)
            .stream.version.assert().isEqualTo(2)
        // The owner's first decision and the other node's: not a third.
        checks.assert().isEqualTo(2)
    }

    private companion object {
        /** The time a scheduled command's slot is due, within the kernel's longest early wait. */
        const val DUE = 1_000L
    }

    data class Open(val limit: Int)
    data class Fill(val amount: Int)
    data class Drain(val amount: Int)
    data class Check(val tag: String)
    data class Opened(val limit: Int)
    data class Filled(val amount: Int)
    data class Drained(val amount: Int)
    data class Checked(val tag: String)

    class Tank {
        var limit = 0
        var total = 0
        var version = 0
    }

    /** A log that runs a hook, once, at one point of a command's execution: where a notice lands. */
    private class HookedLog(private val delegate: EventLog) : EventLog by delegate {
        var beforeLookup: (suspend () -> Unit)? = null
        var beforeRead: (suspend () -> Unit)? = null
        var afterAppend: (suspend () -> Unit)? = null
        var beforeAppend: (suspend () -> Unit)? = null

        /** Whether an append to a version taken is a conflict before its request key is checked, as some backends do. */
        var versionFirst = false

        private suspend fun fire(hook: (suspend () -> Unit)?, clear: () -> Unit) {
            if (hook != null) {
                clear()
                hook()
            }
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? {
            fire(beforeLookup) { beforeLookup = null }
            return delegate.findByRequestId(ref, requestId)
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val hook = beforeRead ?: return delegate.read(ref, fromVersion, toVersion)
            beforeRead = null
            return flow {
                hook()
                emitAll(delegate.read(ref, fromVersion, toVersion))
            }
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            fire(beforeAppend) { beforeAppend = null }
            if (versionFirst) {
                val current = delegate.read(stream.ref).toList().size
                if (stream.version <= current) return AppendOutcome.Conflict(current)
            }
            return delegate.append(stream, transport).also { fire(afterAppend) { afterAppend = null } }
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            delegate.appendAll(streams).also { fire(afterAppend) { afterAppend = null } }
    }
}
