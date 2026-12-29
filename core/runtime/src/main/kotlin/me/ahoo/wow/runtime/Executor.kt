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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AttemptWatch
import me.ahoo.wow.kernel.BatchOutcome
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.DecideBound
import me.ahoo.wow.kernel.DecideSlot
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.QueuedCommand
import me.ahoo.wow.kernel.answerOf
import me.ahoo.wow.kernel.retries
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.wait.ExecutionDeadline
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.TraceContext
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.LongSupplier
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Runs commands through [kernel], one at a time per aggregate and in arrival order, without one aggregate ever
 * waiting for another (step 3).
 *
 * Each aggregate with commands in flight has a lane: a queue of its commands in arrival order, run by one of the
 * callers' coroutines at a time, the lane's leader, so a decide function suspended on I/O holds up only its own
 * aggregate. A lane exists only while it has commands; at most [laneCapacity] may wait on one, and the next is refused
 * as busy rather than queued without bound.
 *
 * The leader runs its own command, the head of the queue, and when others queue behind it, up to [maxBatch] of them
 * with it as one batch ([Kernel.executeBatch]): decided in turn and committed with one append, so a
 * hot aggregate commits a batch per append instead of a command. It never waits to fill a batch: an idle aggregate's
 * command runs alone, as [Kernel.execute] runs it. The commands the batch did not finish
 * ([BatchOutcome.Again]) go back to the head of the queue, in order, and the leader hands the lane to the command at
 * the head, which leads the next batch in its own coroutine: a caller waits for its own command, never for others'.
 * A [maxBatch] of 1 runs every command alone.
 *
 * The node bounds its commands in flight as a whole too: every executor of a node shares one
 * [InFlightLimit], counted when a command enters, so a store that slows down (rather than fails) turns the commands
 * beyond it into `wow.command.busy` (429, with `Retry-After`) instead of an unbounded queue spread over many lanes.
 * A command that waits in its lane with a [WaitContext] whose deadline passes before a batch takes it is withdrawn: it
 * never enters the kernel ([CommandWithdrawnException]), so the caller's timed-out wait is not followed by an execution
 * nobody waits for, and a retry with the same request id runs it afresh.
 *
 * [close] stops taking commands at once (a late command fails instead of waiting on a lane nobody will run) and
 * returns when the commands already taken have finished, or its timeout passed.
 *
 * A fatal error ([Fatals.fatalIn]: out of memory, say) a batch meets is recorded as the node's ([fatals]) and fails
 * the batch's leader; the node then hands its partitions off. A [StackOverflowError] fails the batch as any error does.
 *
 * Each lane bounds its commands' decisions ([DecideSlot]): a decide function and after hooks that are not pure run in
 * it, and once they have run their aggregate type's bound ([decideTimeout], [DEFAULT_DECIDE_TIMEOUT] by default) the
 * node's watch ([sweep]) ends them: the command is answered `wow.command.decide-timeout` with nothing appended, and the
 * lane, its place in the node's bound and the commands behind it move on (#8484). The bound is each attempt's (a
 * command decided again after a version conflict starts its own), and ends what answers a cancellation or an interrupt:
 * a call that does neither (a monitor, `Lock.lock`, code that never suspends) holds the lane until it returns.
 *
 * When [views] are given, each commit's shared state is recorded in them before the lane moves on to the aggregate's
 * next batch, while nothing can change the state: the context's state consumers (the snapshot
 * subscription, the subscriptions of annotated processors) read it. It is taken just before the append
 * ([SharedStates.expect]), since the log may hand the commit to this node's subscriptions before the kernel returns,
 * and recorded once the append committed. A view is only an optimisation,
 * so failing to take one never fails the committed command: the failure is logged, and the consumers rebuild the
 * state instead.
 */
@InternalWowApi
class Executor(
    private val kernel: Kernel,
    private val laneCapacity: Int = DEFAULT_LANE_CAPACITY,
    /** The most commands of one aggregate a batch takes (`wow.executor.max-batch`); 1 runs each alone. */
    private val maxBatch: Int = DEFAULT_MAX_BATCH,
    private val views: SharedStates? = null,
    /** The node's bound on its commands in flight, shared by the executors of all its contexts. */
    private val limit: InFlightLimit = InFlightLimit(),
    private val clock: Clock = Clock.systemUTC(),
    /** Where a batch records the [VirtualMachineError] it meets, which then fails its caller: its node's. */
    private val fatals: NodeFatals = NodeFatals.NONE,
    /**
     * How long a decision of each aggregate type may run (`wow.executor.decide-timeout`, or the type's own):
     * [Duration.INFINITE] for none.
     */
    private val decideTimeout: (AggregateType) -> Duration = { DEFAULT_DECIDE_TIMEOUT },
    /** The monotonic clock decisions are timed by: [AttemptWatch.SYSTEM_NANOS]; a test's own to time them by hand. */
    private val decideNanos: LongSupplier = AttemptWatch.SYSTEM_NANOS,
) {
    private val lanes = ConcurrentHashMap<AggregateRef, Lane>()
    private val inFlight = AtomicInteger()
    private val expectCallbacks = ConcurrentHashMap<AggregateModel<*>, (EventStreamRecord, CachedState) -> Unit>()

    @Volatile
    private var closed = false
    private val drained = CompletableDeferred<Unit>()

    init {
        require(laneCapacity >= 1) { "A lane takes at least one command." }
        require(maxBatch >= 1) { "A batch takes at least one command." }
    }

    /** The aggregates with commands in flight. */
    val activeLanes: Int get() = lanes.size

    /** The commands taken and not finished, waiting in their lanes or in the kernel. */
    val commandsInFlight: Int get() = inFlight.get()

    /** The commands currently waiting in [ref]'s lane queue (excluding the leader's active batch). */
    internal fun queuedIn(ref: AggregateRef): Int =
        lanes[ref]?.let { lane -> synchronized(lane) { lane.queue.size } } ?: 0

    /**
     * Ends each decision of its lanes that has run its bound by [now] ([decideNanos]): what the node's watch runs,
     * every tenth of the shortest bound ([me.ahoo.wow.kernel.AttemptWatch.periodOf]).
     */
    fun sweep(now: Long = decideNanos.asLong) {
        lanes.values.forEach { it.made?.sweep(now) }
    }

    /** Whether [command] would be answered as the duplicate of [existing] ([Kernel.retries]): asked in no lane. */
    internal suspend fun retries(model: AggregateModel<*>, command: Command<*>, existing: EventStreamRecord): Boolean =
        kernel.retries(model, command, existing)

    /** What [retry] is answered by [existing] alone ([Kernel.answerOf]), null when it may not be: asked in no lane. */
    internal suspend fun answerOf(
        model: AggregateModel<*>,
        retry: Command<*>,
        existing: EventStreamRecord,
    ): CommandOutcome? = kernel.answerOf(model, retry, existing)

    /** Runs [command] through the kernel in its aggregate's lane; [wait] is passed on to [Kernel.execute]. */
    suspend fun execute(model: AggregateModel<*>, command: Command<*>, wait: WaitContext? = null): CommandOutcome {
        val lane = enter(command.ref)
        try {
            val deadline = currentCoroutineContext()[ExecutionDeadline]?.at ?: wait?.deadline
            val own = Queued(model, command, wait, currentCoroutineContext()[TraceContext], deadline)
            val leading = synchronized(lane) {
                lane.queue.addLast(own)
                !lane.leading.also { lane.leading = true }
            }
            val turn = if (leading) BatchOutcome.Again else turnOf(lane, own)
            return when (val outcome = if (turn is BatchOutcome.Again) lead(lane, own) else turn) {
                is BatchOutcome.Done -> outcome.outcome
                is BatchOutcome.Failed -> throw outcome.failure
                BatchOutcome.Again -> error("The leader's own command always runs.")
            }
        } finally {
            leave(command.ref)
        }
    }

    /**
     * Waits for [own]'s turn behind [lane]'s leader: its outcome, from the batch that took it, or [BatchOutcome.Again]
     * when the lane is handed to it to lead. When its [WaitContext]'s deadline passes while it is still queued, it is
     * withdrawn instead; a turn that came just as the deadline passed is kept: the command then runs.
     */
    private suspend fun turnOf(lane: Lane, own: Queued): BatchOutcome {
        try {
            val deadline = own.deadline ?: return own.turn.await()
            val remaining = (deadline - clock.millis()).coerceAtLeast(0).milliseconds
            withTimeoutOrNull(remaining) { own.turn.await() }?.let { return it }
            synchronized(lane) {
                if (!own.turn.isCompleted && lane.queue.remove(own)) {
                    throw CommandWithdrawnException(own.command.ref, own.command.id)
                }
            }
            // Taken by a batch, or handed the lane: no longer withdrawn.
            return own.turn.await()
        } catch (cancelled: CancellationException) {
            abandon(lane, own)
            throw cancelled
        }
    }

    /**
     * [own]'s caller was cancelled: it leaves the queue, and hands the lane on when it was handed it. A batch that took
     * it gives its outcome to nobody, and does not put it back when it did not finish it: nobody would lead it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun abandon(lane: Lane, own: Queued) = synchronized(lane) {
        if (!own.turn.isCompleted) {
            if (!lane.queue.remove(own)) own.abandoned = true
        } else if (own.turn.getCompleted() is BatchOutcome.Again) {
            lane.queue.remove(own)
            handOff(lane)
        }
    }

    /**
     * Runs a batch from the head of [lane]'s queue, [own] first, then hands the lane on: [own]'s outcome. The others
     * get theirs, or go back to the head of the queue, in order, when the batch did not finish them (or threw); those
     * whose callers were cancelled meanwhile are dropped instead, as unfinished means nothing of theirs committed.
     */
    private suspend fun lead(lane: Lane, own: Queued): BatchOutcome {
        val batch: List<Queued>? = synchronized(lane) {
            check(lane.queue.first() === own) { "The leader's command heads its lane." }
            if (maxBatch == 1 || lane.queue.size == 1) {
                lane.queue.removeFirst()
                null
            } else {
                List(minOf(maxBatch, lane.queue.size)) { lane.queue.removeFirst() }
            }
        }
        val model = own.model
        return if (batch == null) leadSingle(lane, own, model) else leadBatch(lane, own, batch, model)
    }

    @Suppress("TooGenericExceptionCaught") // Rethrown, the fatal error in it first.
    private suspend fun leadBatch(
        lane: Lane,
        own: Queued,
        batch: List<Queued>,
        model: AggregateModel<*>,
    ): BatchOutcome {
        var outcomes: List<BatchOutcome>? = null
        try {
            val appending = views?.let { expecting(it, model) }
            outcomes = kernel.executeBatch(
                model,
                batch.map { QueuedCommand(it.command, it.wait, it.trace) },
                lane,
                appending,
            )
            if (views != null) {
                for (outcome in outcomes) {
                    ((outcome as? BatchOutcome.Done)?.outcome as? CommandOutcome.Committed)?.let {
                        recordView(views, model, it, expectedOnly = true)
                    }
                }
            }
            return outcomes.first()
        } catch (failure: Throwable) {
            throwFatalIn(model, failure)
            throw failure
        } finally {
            // Before the lane moves on: the aggregate's next batch expects its own.
            views?.forget(own.command.ref)
            synchronized(lane) {
                for (at in batch.indices.reversed()) {
                    val again = outcomes == null || outcomes[at] is BatchOutcome.Again
                    if (at > 0 && again && !batch[at].abandoned) lane.queue.addFirst(batch[at])
                }
                handOff(lane)
            }
            outcomes?.forEachIndexed { at, outcome ->
                if (at > 0 && outcome !is BatchOutcome.Again) batch[at].turn.complete(outcome)
            }
        }
    }

    /** Single-command fast path: avoids batch/outcome list allocations and skips redundant [SharedStates.forget]. */
    @Suppress("TooGenericExceptionCaught") // Rethrown, the fatal error in it first.
    private suspend fun leadSingle(lane: Lane, own: Queued, model: AggregateModel<*>): BatchOutcome {
        var pendingCleared = false
        try {
            val appending = views?.let { expecting(it, model) }
            val outcome = kernel.execute(model, own.command, own.wait, lane, appending)
            if (views != null && outcome is CommandOutcome.Committed) {
                pendingCleared = recordView(views, model, outcome, expectedOnly = false)
            }
            return BatchOutcome.Done(outcome)
        } catch (failure: Throwable) {
            throwFatalIn(model, failure)
            throw failure
        } finally {
            if (!pendingCleared) {
                views?.forget(own.command.ref)
            }
            synchronized(lane) {
                handOff(lane)
            }
        }
    }

    /** Records and throws any fatal error in [failure] so the batch's caller fails with it and the lane moves on. */
    private fun throwFatalIn(model: AggregateModel<*>, failure: Throwable) {
        val fatal = Fatals.fatalIn(failure) as? VirtualMachineError ?: return
        fatals.record(Component.EXECUTOR, model.type.toString(), fatal)
        throw fatal
    }

    /** Hands [lane] to the command at the head of its queue, or leaves it without a leader; under [lane]'s monitor. */
    private fun handOff(lane: Lane) {
        val next = lane.queue.firstOrNull()
        if (next == null) {
            lane.leading = false
        } else {
            next.turn.complete(BatchOutcome.Again)
        }
    }

    /** What the kernel calls before each append of [model]'s aggregate: cached once per model. */
    private fun expecting(views: SharedStates, model: AggregateModel<*>): (EventStreamRecord, CachedState) -> Unit =
        expectCallbacks[model] ?: expectCallbacks.computeIfAbsent(model) { createExpecting(views, it) }

    private fun createExpecting(
        views: SharedStates,
        model: AggregateModel<*>,
    ): (EventStreamRecord, CachedState) -> Unit =
        { stream, state -> expectView(views, model, stream, state) }

    @Suppress("TooGenericExceptionCaught") // Whatever fails, the append goes on; the consumers rebuild the state.
    private fun expectView(
        views: SharedStates,
        model: AggregateModel<*>,
        stream: EventStreamRecord,
        state: CachedState,
    ) {
        try {
            views.expect(model, stream, state)
        } catch (failure: Exception) {
            logger.warn(FailureReasons.DEFAULT.forLog(failure)) { viewFailed(stream, failure) }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever fails, the command is committed; only cancellation propagates.
    private fun recordView(
        views: SharedStates,
        model: AggregateModel<*>,
        committed: CommandOutcome.Committed,
        expectedOnly: Boolean,
    ): Boolean = try {
        views.recordCommitted(model, committed, expectedOnly)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.warn(FailureReasons.DEFAULT.forLog(failure)) { viewFailed(committed.stream, failure) }
        false
    }

    private fun viewFailed(stream: EventStreamRecord, failure: Exception): String =
        "Failed to take the shared state of ${stream.ref}@${stream.version} " +
            "(${FailureReasons.DEFAULT.reasonOf(failure)}); skipping it."

    /**
     * Refuses new commands from now on, and returns once the commands in flight have finished: true, or false when
     * [timeout] passed first, logging the lanes still busy.
     */
    suspend fun close(timeout: Duration): Boolean {
        closed = true
        if (inFlight.get() == 0) {
            drained.complete(Unit)
        }
        if (withTimeoutOrNull(timeout) { drained.await() } != null) {
            return true
        }
        logger.warn {
            "The executor closes with ${inFlight.get()} commands still in flight, in ${lanes.size} lanes: " +
                ArrayList(lanes.keys).take(LOGGED_LANES).joinToString() + if (lanes.size > LOGGED_LANES) ", ..." else ""
        }
        return false
    }

    private fun enter(ref: AggregateRef): Lane {
        refuseWhenClosed()
        inFlight.incrementAndGet()
        if (!limit.tryAcquire()) {
            finish()
            throw ExecutorBusyException(ref, limit.max, node = true)
        }
        var busy = false
        val lane = lanes.compute(ref) { _, lane ->
            val current = lane ?: Lane(ref.type, decideTimeout, decideNanos)
            if (current.commands >= laneCapacity) {
                busy = true
            } else {
                current.commands++
            }
            current
        }!!
        if (busy) {
            limit.release()
            finish()
            throw ExecutorBusyException(ref, laneCapacity)
        }
        // Closed while entering: close() may already have seen nothing in flight and returned.
        refuseWhenClosed { leave(ref) }
        return lane
    }

    private inline fun refuseWhenClosed(release: () -> Unit = {}) {
        if (closed) {
            release()
            throw ExecutorClosedException()
        }
    }

    private fun leave(ref: AggregateRef) {
        lanes.compute(ref) { _, lane -> lane!!.also { it.commands-- }.takeIf { it.commands > 0 } }
        limit.release()
        finish()
    }

    private fun finish() {
        if (inFlight.decrementAndGet() == 0 && closed) {
            drained.complete(Unit)
        }
    }

    /**
     * [commands] changes only inside [ConcurrentHashMap.compute]; [queue] and [leading] only under the lane's monitor.
     * The lane has a leader while its queue is not empty, and its queue never holds an abandoned command: one is
     * abandoned only once a batch took it ([abandon]), and the batch never puts it back ([lead]). Its leader's decision
     * that is not pure runs in its [slot], made on the first such decision with the bound of the lane's [type]: a lane of
     * pure commands makes none.
     */
    private class Lane(
        private val type: AggregateType,
        private val decideTimeout: (AggregateType) -> Duration,
        private val decideNanos: LongSupplier,
    ) : DecideBound {
        /** The slot made, null until a decision that is not pure asks for it; written by the leader, read by the watch. */
        @Volatile
        var made: DecideSlot? = null
            private set

        override fun slot(): DecideSlot? = made
            ?: decideTimeout(type).takeIf { it.isFinite() }?.let { timeout ->
                DecideSlot(timeout, decideNanos).also { made = it }
            }

        var commands = 0
        val queue = ArrayDeque<Queued>()
        var leading = false
    }

    /**
     * A command in its lane: [turn] is its outcome, or [BatchOutcome.Again] when it is handed the lane to lead.
     * [abandoned], under the lane's monitor: its caller was cancelled while a batch had taken it. [trace] is its
     * caller's coroutine's, in which a batch led by another command observes its execution.
     */
    private class Queued(
        val model: AggregateModel<*>,
        val command: Command<*>,
        val wait: WaitContext?,
        val trace: TraceContext?,
        val deadline: Long?,
    ) {
        val turn = CompletableDeferred<BatchOutcome>()
        var abandoned = false
    }

    @InternalWowApi
    companion object {
        /** The commands one aggregate may have waiting by default (`wow.executor.lane-capacity`). */
        const val DEFAULT_LANE_CAPACITY: Int = 1_024

        /** A batch's commands decide on the same state one after another: 32 take well under a millisecond. */
        const val DEFAULT_MAX_BATCH: Int = 32

        /**
         * How long a decision may run by default (`wow.executor.decide-timeout`): 2 minutes. A bound frees the
         * aggregate's lane; it is not the caller's answer, whose wait is bounded already (60 seconds at most), so it
         * is set above the longest call of Wow's own a decision may make before that call fails in its own class: a
         * Wow client's command to another context with a wait, up to `wow.wait.max-timeout` (60 seconds) and its
         * answer's grace (2 seconds). A store call (`operation-timeout`) and a query (`QueryBudget`) fail within 30
         * seconds. Below 62 seconds, such a decision would be ended while the peer's own answer was still due. It stays
         * below a subscription handler's timeout (5 minutes), in whose attempt a saga's or the intake's command runs,
         * so the command is answered before the attempt is cut, and below the liveness stall (3 minutes).
         */
        val DEFAULT_DECIDE_TIMEOUT: Duration = 2.minutes
        private const val LOGGED_LANES = 10
        private val logger = KotlinLogging.logger {}
    }
}

/** The executor is closed: the command was not taken. */
internal class ExecutorClosedException : IllegalStateException("The executor is closed.")

/**
 * The command of [ref] was not taken: its aggregate already has [capacity] commands waiting, or, when [node], the node
 * already has [capacity] commands in flight ([InFlightLimit]).
 */
@InternalWowApi
class ExecutorBusyException(val ref: AggregateRef, val capacity: Int, val node: Boolean = false) :
    IllegalStateException(
        if (node) {
            "The node already has $capacity commands in flight; retry later."
        } else {
            "$ref already has $capacity commands waiting; retry later."
        },
    )

/**
 * A command the node's own code sent (a command topic's intake, a saga's derived command, a timer) was refused as
 * busy ([me.ahoo.wow.runtime.wait.ResultCodes.BUSY]): its aggregate's lane was full or the node had its most commands
 * in flight. It never ran. For an outside caller that is a 429 to back off from; for these sources
 * it is backpressure, not a failure: a subscription retries the entry after a backoff without spending
 * its retry budget, so a burst never parks an aggregate, and a timer is sent again without counting an attempt.
 */
internal class CommandBusyException(val ref: AggregateRef, val commandId: String, reason: String?) :
    IllegalStateException("The command $commandId on $ref was refused as busy ($reason); it is sent again later.")

/**
 * Command [commandId] of [ref] waited in its aggregate's lane past its wait's deadline and was withdrawn before it
 * entered the kernel: it never executed, so a retry with the same request id runs it.
 */
@InternalWowApi
class CommandWithdrawnException(val ref: AggregateRef, val commandId: String) :
    IllegalStateException("The wait timed out before command $commandId on $ref ran; it was withdrawn, not executed.")

/**
 * A node's bound on the commands in flight in its executors (`wow.executor.max-in-flight`): those
 * taken and not finished, waiting in their lanes or in the kernel. The executors of every context on a node share
 * one, so it bounds the node's memory and the work it queues ahead of its stores, whichever aggregates the commands
 * are for.
 *
 * The default, [DEFAULT_MAX], is sized by Little's law for a slow store: a node whose store commits
 * a few thousand appends a second (a connection pool of tens at a few milliseconds each, the backend's group commit
 * on top) drains 4096 commands in one to two seconds, well within the default 10-second wait; beyond that, queueing
 * longer only turns into wait timeouts, and an early 429 lets the client back off instead. A node with more cores or
 * a larger pool raises it.
 */
@InternalWowApi
class InFlightLimit(val max: Int = DEFAULT_MAX) {
    private val count = AtomicInteger()

    /** When a command last finished, or the first was taken while none was in flight: `System.nanoTime()`. */
    @Volatile
    private var progressedAt: Long = System.nanoTime()

    init {
        require(max >= 1) { "A node takes at least one command in flight." }
    }

    /** The commands in flight now. */
    val inFlight: Int get() = count.get()

    /**
     * When the executors last made progress, as `System.nanoTime()`: a command finished, or one was
     * taken while none was in flight. With commands in flight and no progress for long, the kernel is stuck.
     */
    internal val lastProgress: Long get() = progressedAt

    /**
     * The commands the node's command intakes execute at once, all contexts together: half of [max],
     * so a node that owns many partitions of a command topic's backlog never fills the bound alone, and the commands of
     * callers, sagas and timers always have the other half.
     */
    val intakes: Semaphore = Semaphore((max / 2).coerceAtLeast(1))

    /** Takes one place, or false when all [max] are taken. */
    fun tryAcquire(): Boolean {
        while (true) {
            val current = count.get()
            if (current >= max) {
                return false
            }
            if (count.compareAndSet(current, current + 1)) {
                if (current == 0) {
                    progressedAt = System.nanoTime()
                }
                return true
            }
        }
    }

    /** Gives back a place [tryAcquire] took. */
    fun release() {
        count.decrementAndGet()
        progressedAt = System.nanoTime()
    }

    @InternalWowApi
    companion object {
        const val DEFAULT_MAX: Int = 4_096
    }
}
