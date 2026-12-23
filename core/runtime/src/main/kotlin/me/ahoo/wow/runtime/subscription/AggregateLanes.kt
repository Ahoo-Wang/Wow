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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.AttemptWatch
import me.ahoo.wow.kernel.TimedOutAttempt
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.launchWorker
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongSupplier
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The lanes of one [SubscriptionWorker], [name]d: one per aggregate with items queued, drained in [scope] one item
 * after another, in their order, until the lane is empty; the aggregate's next item opens a new lane. Each item is run
 * by [handle], which handles its own failures. Whatever escapes it, but the scope's stop, is told to [stopped] with
 * the aggregate, and ends the worker as a loop of the node ends ([launchWorker]), the worker's lanes named once: the
 * node's liveness is `DOWN`, or the node fatal for a fatal error.
 * The lane stays active, so the aggregate's later entries wait behind the one it did not settle rather than run past
 * it, until a restart reads the partition again from its checkpoint. Every section runs under [monitor], the worker's.
 *
 * A pool of warm worker coroutines (up to [CORE_IDLE_WORKERS] steady-state, bursting up to [MAX_IDLE_WORKERS] with
 * [DEFAULT_IDLE_TTL] idle expiry) is reused across lanes without spawning a new coroutine per entry, and each worker
 * reuses one child attempt [Job] across watched attempts (completed cleanly on normal worker exit and replaced only
 * when timed out), avoiding per-event `coroutineScope` / `ChildHandleNode` allocation and exit cancellation storms
 * while keeping exact timeout cancellation.
 *
 * Each lane is its running attempt's record ([AttemptSlot]): with a [watch], a loop of [scope] sweeps the lanes
 * ([attempts]) every [AttemptWatch.period], timing out an attempt that ran past its timeout and trimming expired
 * burst idle workers.
 */
internal class AggregateLanes<I : Any>(
    private val name: String,
    private val monitor: Any,
    private val scope: CoroutineScope,
    private val handle: suspend (ref: AggregateRef, lane: Lane<I>, item: I) -> Unit,
    private val stopped: (ref: AggregateRef, item: I, failure: Throwable) -> Unit,
    /** What times out the lanes' attempts; null when they have no timeout. */
    watch: AttemptWatch?,
    /** Optional hook invoked under [monitor] immediately after popping [item] from [lane]. */
    private val onPopLocked: ((lane: Lane<I>, item: I) -> Unit)? = null,
    private val coreIdleWorkers: Int = CORE_IDLE_WORKERS,
    private val maxIdleWorkers: Int = if (watch != null) MAX_IDLE_WORKERS else coreIdleWorkers,
    idleTtl: Duration = DEFAULT_IDLE_TTL,
    private val idleNanos: LongSupplier = AttemptWatch.SYSTEM_NANOS,
) {
    private val active = HashMap<AggregateRef, Lane<I>>()

    /** The lanes [clear] forgot while an item of theirs ran, until it ends: their attempts are still swept. */
    private val draining = HashSet<Lane<I>>()

    /** Newly opened lanes waiting for a worker coroutine to drain them. Guarded by [monitor]. */
    private val ready = ArrayDeque<Lane<I>>()

    /** Warm worker coroutines parked waiting for the next lane (LIFO). Guarded by [monitor]. */
    private val idleWorkers = ArrayDeque<WorkerWaiter<I>>()

    /** Recycled empty item queues reused across lanes to avoid per-entry ArrayDeque allocations. Guarded by [monitor]. */
    private val itemPool = ArrayDeque<ArrayDeque<I>>()

    /** Live worker coroutines currently owned by this instance. Guarded by [monitor]. */
    private var workers = 0

    private val idleTtlNanos = idleTtl.inWholeNanoseconds

    /** The loop name of every lane, made once: a lane opens for nearly every entry. */
    private val loop = "lanes of $name"

    /** Live worker coroutines owned by this instance; internal for tests. */
    internal val workerCount: Int get() = synchronized(monitor) { workers }

    /** Warm worker coroutines currently parked waiting for work; internal for tests. */
    internal val idleWorkerCount: Int get() = synchronized(monitor) { idleWorkers.size }

    init {
        watch?.let { watched ->
            val timeoutNanos = watched.timeout.inWholeNanoseconds
            scope.launchWorker("attempt watch of $name") {
                delay(watched.period)
                val now = watched.nanos.asLong
                for (lane in attempts()) {
                    lane.sweep(now, timeoutNanos)
                }
                trimIdle(idleNanos.asLong)
                true
            }
        }
    }

    /** One aggregate's ([ref]) queued items, and the attempt it runs. */
    class Lane<I>(
        val ref: AggregateRef,
        val items: ArrayDeque<I>,
    ) : AttemptSlot() {

        /** The pooled worker currently draining this lane; null outside [drainLane]. */
        internal var activeWorker: WorkerState? = null

        /** Monotonic token for fast watched attempts on this lane (0 = idle, >0 = active, -1 = timed out). */
        private val fastState = AtomicLong(IDLE)
        private var nextFastToken = 0L

        /** Start reading from the attempt watch's own [AttemptWatch.nanos] clock; published by [fastState]. */
        private var fastStartedAt = 0L

        /** The reusable attempt job for the active fast attempt; published by [fastState]. */
        @Volatile
        private var fastJob: CompletableJob? = null

        /** Sweeps this lane at [now] ([AttemptWatch.nanos]) against [timeoutNanos], cancelling an overdue attempt. */
        internal fun sweep(now: Long, timeoutNanos: Long) {
            val token = fastState.get()
            if (token > 0L) {
                val started = fastStartedAt
                val job = fastJob
                if (fastState.get() == token && now - started >= timeoutNanos) {
                    if (fastState.compareAndSet(token, TIMED_OUT)) {
                        job?.cancel(TimedOutAttempt())
                    }
                }
                return
            }
            overdue(now, timeoutNanos)?.cancel(TimedOutAttempt())
        }

        /**
         * Runs [block] as a watched attempt using the lane worker's reusable child [Job], avoiding per-event
         * `coroutineScope` / `ChildHandleNode` allocation while preserving exact timeout and cancellation semantics.
         */
        @Suppress("TooGenericExceptionCaught")
        internal suspend fun <T : Any> runWatched(watch: AttemptWatch, block: suspend () -> T): T? {
            val worker = activeWorker ?: return watch.run(this) { block() }
            val job = worker.ensureAttemptJob()
            val attemptContext = worker.contextFor(currentCoroutineContext(), job)
            val token = ++nextFastToken
            var timedOut = false
            var threw: Throwable? = null
            val result: T? = AttemptWatch.unwatched(this) {
                fastStartedAt = watch.nanos.asLong
                fastJob = job
                fastState.set(token)
                try {
                    runInContext(attemptContext, block)
                } catch (failure: Throwable) {
                    threw = failure
                    null
                } finally {
                    val clean = fastState.compareAndSet(token, IDLE)
                    if (!clean || job.isCancelled) {
                        timedOut = true
                        worker.clearAttemptJob()
                        fastState.set(IDLE)
                    }
                    fastJob = null
                }
            }
            val failure = threw
            if (failure != null) {
                currentCoroutineContext().ensureActive()
                if (timedOut && !NodeFatals.isFatal(failure)) {
                    return null
                }
                throw failure
            }
            if (timedOut) {
                currentCoroutineContext().ensureActive()
                return null
            }
            return result
        }
    }

    /**
     * Called under [monitor]: queues [item] on [ref]'s lane, [first] or last, opening the lane when it has none.
     * Returns an opaque action to pass to [dispatch] AFTER releasing [monitor] so worker wake/spawn never holds it.
     */
    fun enqueueLocked(ref: AggregateRef, item: I, first: Boolean): Any? {
        val existing = active[ref]
        if (existing != null) {
            if (first) existing.items.addFirst(item) else existing.items.addLast(item)
            return null
        }
        val pooledItems = itemPool.removeLastOrNull() ?: ArrayDeque(INITIAL_LANE_CAPACITY)
        val lane = Lane(ref, pooledItems)
        active[ref] = lane
        lane.items.addLast(item)
        val idle = idleWorkers.removeLastOrNull()
        if (idle != null) {
            idle.parked = false
            idle.lane = lane
            return idle
        }
        ready.addLast(lane)
        workers++
        return SPAWN_WORKER
    }

    /** Called under [monitor]: whether [ref] has a lane, an item of it queued or running. */
    fun busyLocked(ref: AggregateRef): Boolean = ref in active

    /** Completes the wake or spawn returned by [enqueueLocked]; must be called OUTSIDE [monitor]. */
    @Suppress("UNCHECKED_CAST")
    fun dispatch(action: Any?) {
        when {
            action == null -> Unit
            action === SPAWN_WORKER -> spawnWorker()
            action is WorkerWaiter<*> -> {
                val waiter = action as WorkerWaiter<I>
                val cont = waiter.continuation
                val lane = waiter.lane
                waiter.continuation = null
                waiter.lane = null
                cont?.resume(lane)
            }
        }
    }

    /** Convenience for callers holding [monitor]: enqueues [item] and dispatches its worker immediately. */
    fun enqueue(ref: AggregateRef, item: I, first: Boolean) {
        dispatch(enqueueLocked(ref, item, first))
    }

    /**
     * Called under the monitor: forgets every lane and empties it, returning the items still queued in them; a lane
     * running ends after the item it runs, its attempt swept until then.
     */
    fun clear(): List<I> {
        val queued = ArrayList<I>()
        val unstarted = if (ready.isNotEmpty()) HashSet(ready) else null
        for (lane in active.values) {
            if (lane.items.isNotEmpty()) {
                queued.addAll(lane.items)
                lane.items.clear()
            }
            if (unstarted == null || lane !in unstarted) {
                draining += lane
            }
        }
        active.clear()
        ready.clear()
        while (idleWorkers.isNotEmpty()) {
            val waiter = idleWorkers.removeFirst()
            waiter.parked = false
            waiter.lane = null
            val cont = waiter.continuation
            waiter.continuation = null
            cont?.resume(null)
        }
        return queued
    }

    /** The lanes whose attempts may run now: those active, and those [clear] forgot whose item has not ended. */
    fun attempts(): List<Lane<I>> = synchronized(monitor) {
        if (draining.isEmpty()) {
            ArrayList(active.values)
        } else {
            ArrayList<Lane<I>>(active.size + draining.size).apply {
                addAll(active.values)
                addAll(draining)
            }
        }
    }

    /**
     * The lane whose running attempt has run longest at [now] ([System.nanoTime]), with how long, null while none runs:
     * what reports a stalled partition reads.
     */
    fun oldestAttempt(now: Long): Pair<Lane<I>, Long>? {
        var oldest: Lane<I>? = null
        var longest = Long.MIN_VALUE
        for (lane in attempts()) {
            val since = lane.runningSince() ?: continue
            val age = now - since
            if (oldest == null || age > longest) {
                oldest = lane
                longest = age
            }
        }
        return oldest?.let { it to longest }
    }

    private fun spawnWorker() {
        scope.launchWorker(loop) {
            workerLoop()
            false
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun workerLoop() {
        val worker = WorkerState(currentCoroutineContext())
        val waiter = WorkerWaiter<I>()
        var failed = false
        var abnormal = false
        try {
            var lane = pollReady() ?: parkWorker(waiter)
            while (lane != null) {
                val next = drainLane(lane, worker)
                lane = if (currentCoroutineContext().isActive) {
                    next ?: parkWorker(waiter)
                } else {
                    if (next != null) {
                        synchronized(monitor) {
                            if (active[next.ref] === next) {
                                ready.addFirst(next)
                            }
                        }
                    }
                    abnormal = true
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            abnormal = true
            throw cancelled
        } catch (failure: Throwable) {
            failed = true
            abnormal = true
            throw failure
        } finally {
            worker.close(cancel = abnormal)
            var spawnReplacement = false
            synchronized(monitor) {
                workers--
                if (failed && ready.isNotEmpty() && idleWorkers.isEmpty()) {
                    workers++
                    spawnReplacement = true
                }
            }
            if (spawnReplacement) {
                spawnWorker()
            }
        }
    }

    private fun pollReady(): Lane<I>? = synchronized(monitor) {
        ready.removeFirstOrNull()
    }

    private suspend fun parkWorker(waiter: WorkerWaiter<I>): Lane<I>? = suspendCancellableCoroutine { cont ->
        var expired: List<WorkerWaiter<I>>? = null
        val immediate = synchronized(monitor) {
            ready.removeFirstOrNull()?.let { return@synchronized it }
            if (idleWorkers.size >= maxIdleWorkers) {
                return@synchronized RETIRE_WORKER
            }
            if (maxIdleWorkers > coreIdleWorkers) {
                val now = idleNanos.asLong
                waiter.parkedAtNanos = now
                expired = collectExpiredLocked(now)
            }
            waiter.lane = null
            waiter.continuation = cont
            waiter.parked = true
            idleWorkers.addLast(waiter)
            null
        }
        if (immediate != null) {
            @Suppress("UNCHECKED_CAST")
            cont.resume(if (immediate === RETIRE_WORKER) null else immediate as Lane<I>)
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation {
            synchronized(monitor) {
                if (waiter.parked && waiter.continuation === cont) {
                    waiter.parked = false
                    waiter.continuation = null
                    idleWorkers.remove(waiter)
                }
            }
        }
        expired?.let(::retireWaiters)
    }

    private fun trimIdle(now: Long) {
        val expired = synchronized(monitor) { collectExpiredLocked(now) } ?: return
        retireWaiters(expired)
    }

    /** Called under [monitor]: pops burst idle waiters above [coreIdleWorkers] whose idle time reached [idleTtlNanos]. */
    private fun collectExpiredLocked(now: Long): List<WorkerWaiter<I>>? {
        var expired: ArrayList<WorkerWaiter<I>>? = null
        while (idleWorkers.size > coreIdleWorkers) {
            val oldest = idleWorkers.first()
            if (now - oldest.parkedAtNanos < idleTtlNanos) {
                break
            }
            idleWorkers.removeFirst()
            oldest.parked = false
            oldest.lane = null
            (expired ?: ArrayList<WorkerWaiter<I>>().also { expired = it }).add(oldest)
        }
        return expired
    }

    private fun retireWaiters(waiters: List<WorkerWaiter<I>>) {
        for (i in waiters.indices) {
            val waiter = waiters[i]
            val cont = waiter.continuation
            waiter.continuation = null
            waiter.lane = null
            cont?.resume(null)
        }
    }

    /**
     * Drains every item of [lane] in order until empty, then forgets the lane under [monitor] and returns the next
     * ready lane (if any) from the same critical section to avoid a second lock acquisition.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever escaped the item ends the worker, its action answered first.
    private suspend fun drainLane(lane: Lane<I>, worker: WorkerState): Lane<I>? {
        lane.activeWorker = worker
        worker.nextLane = null
        try {
            var item = pollItem(lane, worker, takeNextLane = false)
            while (item != null) {
                try {
                    handle(lane.ref, lane, item)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    stopped(lane.ref, item, failure)
                    throw failure
                }
                item = if (currentCoroutineContext().isActive) {
                    pollItem(lane, worker, takeNextLane = true)
                } else {
                    null
                }
            }
        } finally {
            lane.activeWorker = null
        }
        @Suppress("UNCHECKED_CAST")
        val next = worker.nextLane as Lane<I>?
        worker.nextLane = null
        return next
    }

    private fun pollItem(lane: Lane<I>, worker: WorkerState, takeNextLane: Boolean): I? = synchronized(monitor) {
        val popped = lane.items.removeFirstOrNull()
        if (popped != null) {
            onPopLocked?.invoke(lane, popped)
            popped
        } else {
            active.remove(lane.ref, lane)
            val wasDraining = draining.isNotEmpty() && draining.remove(lane)
            if (!wasDraining && lane.items.isEmpty() && itemPool.size < MAX_POOLED_QUEUES) {
                itemPool.addLast(lane.items)
            }
            if (takeNextLane) {
                worker.nextLane = ready.removeFirstOrNull()
            }
            null
        }
    }

    internal class WorkerState(val baseContext: CoroutineContext) {
        private val parentJob: Job = baseContext.job
        private var attemptJob: CompletableJob? = null
        private var cachedContext: CoroutineContext? = null
        internal var nextLane: Lane<*>? = null

        fun ensureAttemptJob(): CompletableJob =
            attemptJob?.takeIf { it.isActive } ?: Job(parentJob).also {
                attemptJob = it
                cachedContext = baseContext + it
            }

        fun contextFor(callerContext: CoroutineContext, job: CompletableJob): CoroutineContext =
            if (callerContext === baseContext) {
                cachedContext ?: (baseContext + job).also { cachedContext = it }
            } else {
                callerContext + job
            }

        fun clearAttemptJob() {
            attemptJob?.cancel()
            attemptJob = null
            cachedContext = null
        }

        fun close(cancel: Boolean = false) {
            val job = attemptJob ?: return
            attemptJob = null
            cachedContext = null
            if (cancel) {
                job.cancel()
            } else {
                job.complete()
            }
        }
    }

    private class WorkerWaiter<I> {
        var continuation: CancellableContinuation<Lane<I>?>? = null
        var lane: Lane<I>? = null
        var parked: Boolean = false
        var parkedAtNanos: Long = 0L
    }

    private class AttemptContinuation<T>(
        private val outer: Continuation<T>,
        override val context: CoroutineContext,
    ) : Continuation<T> {
        override fun resumeWith(result: Result<T>) {
            outer.intercepted().resumeWith(result)
        }
    }

    private companion object {
        const val INITIAL_LANE_CAPACITY = 2
        const val MAX_POOLED_QUEUES = 256
        const val CORE_IDLE_WORKERS = 64
        const val MAX_IDLE_WORKERS = 256
        val DEFAULT_IDLE_TTL: Duration = 30.seconds
        const val IDLE = 0L
        const val TIMED_OUT = -1L
        val SPAWN_WORKER = Any()
        val RETIRE_WORKER = Any()

        suspend fun <T : Any> runInContext(context: CoroutineContext, block: suspend () -> T): T =
            suspendCoroutineUninterceptedOrReturn { outer ->
                block.startCoroutineUninterceptedOrReturn(AttemptContinuation(outer, context))
            }
    }
}
