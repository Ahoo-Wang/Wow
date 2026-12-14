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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.ScheduleNotDueException
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.ExecutorBusyException
import me.ahoo.wow.runtime.LruStateCache
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.ExecutionLease

/**
 * Node [index] of a run: a real [Kernel] and [Executor] over its [SimLog], caching its states in a real [LruStateCache]
 * (recorded, [RecordingStateCache]), with the owner's tail ([SimTail]) telling the cache of other nodes' commits. Its
 * coroutines run in its own scope on its own dispatcher of the run's scheduler, so a crash ([crash]) ends whatever it
 * was doing at its next suspension, and a restart ([start]) begins with an empty cache, as a new process does.
 */
class SimNode(
    val index: Int,
    private val sim: Sim,
    private val store: SimStore,
    private val topology: Topology,
) {
    private val dispatcher = sim.dispatcher("node-$index")
    private var incarnation = -1
    private lateinit var model: AggregateModel<Tank>
    private lateinit var scope: CoroutineScope
    private lateinit var executor: Executor

    /** The node's state cache, as its current incarnation holds it. */
    lateinit var cache: RecordingStateCache
        private set

    /** Whether the node runs: started and not crashed since. */
    var alive: Boolean = false
        private set

    /** Starts the node, or a new incarnation of it after a crash. */
    fun start() {
        check(!alive) { "Node $index runs already." }
        incarnation++
        scope = CoroutineScope(
            SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, failure -> sim.unexpected(index, failure) },
        )
        model = SimModel.of(index, incarnation, sim)
        cache = RecordingStateCache(LruStateCache(capacity = topology.cacheCapacity), index, incarnation, sim)
        val kernel = Kernel(
            log = SimLog(store, index, sim, incarnation, topology.versionFirst),
            clock = { sim.millisOf(index) },
            states = cache,
            ids = SeededIds(index, incarnation),
            blocking = dispatcher,
            options = KernelOptions(recentRequests = topology.recentRequests),
        )
        executor = Executor(
            kernel,
            laneCapacity = topology.laneCapacity,
            maxBatch = topology.maxBatch,
            clock = sim.clockOf(index),
        )
        alive = true
        if (incarnation > 0) sim.record { step, at -> Fault(step, at, index, "restarted") }
        SimTail(Writer(index, incarnation), sim, store, cache).start(scope)
    }

    /** Ends the node at once: its executions and its tail stop where they are, and nothing it held is kept. */
    fun crash() {
        if (!alive) return
        alive = false
        sim.record { step, at -> Fault(step, at, index, "crashed") }
        scope.cancel()
    }

    /** Stops the node at the end of a run, recording nothing. */
    fun stop() {
        if (alive) scope.cancel()
        alive = false
    }

    /** Drops the cached states of [partition], as a node does when the partition changes hands on it. */
    fun invalidate(partition: Int, partitions: Int) {
        if (alive) cache.invalidate(partition, partitions)
    }

    /**
     * Starts executing [command] on this node, under its partition's lease when [held]: the outcome, as the caller is
     * told it. A crash of the node cancels it, and so may its caller ([SimRouting]). A failure is expected when the
     * store injected it ([SimLog.injected]) or a slow seam/freeze tripped the kernel's read timeout
     * ([StorageUnavailableException]); any other, and an unknown outcome with any other cause, is unexpected (I0).
     */
    fun execute(command: Command<*>, held: Boolean): Deferred<Outcome> = scope.async {
        val incarnation = incarnation
        sim.record { step, at -> Exec(step, at, index, command.id, command.requestId, held, incarnation) }
        try {
            val lease = if (held) ExecutionLease.HELD else ExecutionLease.NOT_HELD
            val outcome = withContext(lease + Running(command.id)) { executor.execute(model, command) }
            outcomeOf(outcome).also { settled ->
                sim.record { step, at -> Settled(step, at, index, command.id, settled, incarnation) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (full: ExecutorBusyException) {
            Outcome.Busy
        } catch (later: ScheduleNotDueException) {
            Outcome.NotDue
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            if (expected(failure)) Outcome.Failed(failure.toString()) else Outcome.Unexpected(failure.toString())
        }
    }

    private fun outcomeOf(outcome: CommandOutcome): Outcome = when (outcome) {
        is CommandOutcome.Committed -> Outcome.Committed(outcome.stream.version)
        is CommandOutcome.AlreadyCommitted -> Outcome.Duplicate(outcome.stream.version)
        is CommandOutcome.Unchanged -> Outcome.Unchanged
        is CommandOutcome.Rejected -> outcome.version?.takeIf { outcome.duplicate }?.let(Outcome::Duplicate)
            ?: Outcome.Rejected
        is CommandOutcome.Contended -> Outcome.Contended
        is CommandOutcome.Unknown -> if (expected(outcome.cause)) {
            Outcome.Unknown(outcome.cause.toString())
        } else {
            Outcome.Unexpected("unknown, from a failure nothing injected: ${outcome.cause}")
        }
    }

    private fun expected(failure: Throwable): Boolean =
        SimLog.injected(failure) || failure is StorageUnavailableException
}
