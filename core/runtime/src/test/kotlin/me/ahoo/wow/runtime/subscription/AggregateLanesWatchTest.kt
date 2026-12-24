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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.AttemptWatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** A worker's lanes loop sweeps its lanes with its watch (#8425), in real time, as a node runs it. */
class AggregateLanesWatchTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun cancel() {
        scope.cancel()
    }

    @Test
    fun `the lanes' watch should end an attempt no sooner than its timeout, and within one period after`(): Unit =
        runBlocking {
            // Real time, through the loop the lanes run: the bounds a node keeps.
            val timeout = 500.milliseconds
            val watched = AttemptWatch(timeout)
            val monitor = Any()
            val took = CompletableDeferred<Long>()
            val lanes = AggregateLanes<String>(
                "watched",
                monitor,
                scope,
                handle = { _, lane, _ ->
                    val start = System.nanoTime()
                    watched.run(lane) { awaitCancellation() }
                    took.complete(System.nanoTime() - start)
                },
                stopped = { _, _, _ -> },
                watch = watched,
            )
            synchronized(monitor) { lanes.enqueue(cart("x"), "x", first = false) }
            val elapsed = withTimeout(WITHIN) { took.await() }.nanoseconds
            elapsed.assert().isGreaterThanOrEqualTo(timeout)
            // One period late at most, and what a loaded runner adds to wake the loop and the lane.
            elapsed.assert().isLessThan(timeout + watched.period + LATE)
        }

    @Test
    fun `a lane goes on after an attempt that hung or failed, its next item handled`(): Unit = runBlocking {
        val watched = AttemptWatch(150.milliseconds)
        val monitor = Any()
        val results = CopyOnWriteArrayList<String>()
        val done = CompletableDeferred<Unit>()
        val lanes = AggregateLanes<String>(
            "goes-on",
            monitor,
            scope,
            handle = { _, lane, item ->
                results += when (item) {
                    "hang" -> if (watched.run<Unit>(lane) { awaitCancellation() } == null) "timed-out" else "unexpected"
                    "fail" -> {
                        val failure = runCatching {
                            watched.run(lane) { throw IllegalStateException("handler-boom") }
                        }.exceptionOrNull()
                        failure.assert().isInstanceOf(IllegalStateException::class.java)
                        "failed-cleanly"
                    }
                    else -> watched.run(lane) {
                        delay(5.milliseconds)
                        item
                    } ?: "unexpected-timeout"
                }
                if (results.size == 10) {
                    done.complete(Unit)
                }
            },
            stopped = { _, _, _ -> },
            watch = watched,
        )
        val actions = synchronized(monitor) {
            buildList {
                add(lanes.enqueueLocked(cart("a-0"), "hang", first = false))
                add(lanes.enqueueLocked(cart("a-0"), "after-hang", first = false))
                add(lanes.enqueueLocked(cart("a-1"), "fail", first = false))
                add(lanes.enqueueLocked(cart("a-1"), "after-fail", first = false))
                for (i in 2..7) add(lanes.enqueueLocked(cart("a-$i"), "ok-$i", first = false))
            }
        }
        actions.forEach(lanes::dispatch)
        withTimeout(WITHIN) { done.await() }
        results.assert().containsExactlyInAnyOrder(
            "timed-out",
            "after-hang",
            "failed-cleanly",
            "after-fail",
            "ok-2",
            "ok-3",
            "ok-4",
            "ok-5",
            "ok-6",
            "ok-7",
        )
    }

    @Test
    fun `the lanes' watch times attempts by its own clock`(): Unit = runBlocking {
        val fakeNanos = AtomicLong(1_000_000L)
        val watched = AttemptWatch(500.milliseconds, nanos = { fakeNanos.get() })
        val monitor = Any()
        val entered = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<String>()
        val lanes = AggregateLanes<String>(
            "custom-clock",
            monitor,
            scope,
            handle = { _, lane, _ ->
                val result = watched.run<Unit>(lane) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                outcome.complete(if (result == null) "timed-out" else "unexpected")
            },
            stopped = { _, _, _ -> },
            watch = watched,
        )
        synchronized(monitor) { lanes.enqueue(cart("c-1"), "item", first = false) }
        withTimeout(WITHIN) { entered.await() }
        // Advance only 100ms on the custom clock: attempt must stay active across a real sweep period.
        fakeNanos.addAndGet(100.milliseconds.inWholeNanoseconds)
        delay(watched.period + 50.milliseconds)
        outcome.isCompleted.assert().isFalse()
        // Advance past the 500ms timeout on the custom clock: next sweep cancels it.
        fakeNanos.addAndGet(400.milliseconds.inWholeNanoseconds)
        withTimeout(WITHIN) { outcome.await() }.assert().isEqualTo("timed-out")
    }

    @Test
    fun `workers that exit cancel no attempt that ended, and the core idle ones stay`(): Unit =
        runBlocking {
            val watched = AttemptWatch(5.seconds)
            val monitor = Any()
            val allEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val entered = AtomicInteger()
            val attemptJobs = CopyOnWriteArrayList<Job>()
            val workerJobs = CopyOnWriteArrayList<Job>()
            val lanes = AggregateLanes<String>(
                "clean-exit",
                monitor,
                scope,
                handle = { _, lane, _ ->
                    workerJobs += currentCoroutineContext().job
                    watched.run(lane) {
                        attemptJobs += currentCoroutineContext().job
                        if (entered.incrementAndGet() == 6) {
                            allEntered.complete(Unit)
                        }
                        release.await()
                        "ok"
                    }
                },
                stopped = { _, _, _ -> },
                watch = watched,
                coreIdleWorkers = 2,
                maxIdleWorkers = 2,
            )
            val actions = synchronized(monitor) {
                (0 until 6).map { lanes.enqueueLocked(cart("clean-$it"), "item-$it", first = false) }
            }
            actions.forEach(lanes::dispatch)
            withTimeout(WITHIN) { allEntered.await() }
            lanes.workerCount.assert().isEqualTo(6)

            release.complete(Unit)
            eventually { lanes.workerCount == 2 && lanes.idleWorkerCount == 2 }

            // Each attempt had a job of its own, which ended with it: with the 4 workers that exited above
            // maxIdleWorkers, and with the 2 that stay idle.
            attemptJobs.toSet().assert().hasSize(6)
            attemptJobs.all { it.isCompleted && !it.isCancelled }.assert().isTrue()

            // clear() retires the 2 idle workers left, each ending without a cancellation as the 4 did.
            workerJobs.toSet().assert().hasSize(6)
            eventually { workerJobs.count { it.isActive } == 2 }
            synchronized(monitor) { lanes.clear() }
            eventually { lanes.workerCount == 0 && lanes.idleWorkerCount == 0 }
            withTimeout(WITHIN) { workerJobs.joinAll() }
            workerJobs.none { it.isCancelled }.assert().isTrue()
            attemptJobs.none { it.isCancelled }.assert().isTrue()
        }

    @Test
    fun `burst idle workers stay warm across spikes and trim back to core after idle TTL`(): Unit = runBlocking {
        val fakeNanos = AtomicLong(1_000_000_000L)
        val watched = AttemptWatch(500.milliseconds, nanos = { fakeNanos.get() })
        val monitor = Any()
        val release = CompletableDeferred<Unit>()
        val entered = AtomicInteger()
        val burstStarted = CompletableDeferred<Unit>()
        val secondWaveDone = CompletableDeferred<Unit>()
        val waveCount = AtomicInteger()
        val attemptJobs = CopyOnWriteArrayList<Job>()
        // The worker each item ran in, by its own job: "wave1-3" to the worker's.
        val workerJobs = ConcurrentHashMap<String, Job>()
        fun workersOf(wave: String): Set<Job> = workerJobs.filterKeys { it.startsWith(wave) }.values.toSet()
        val lanes = AggregateLanes<String>(
            "burst-trim", monitor, scope,
            handle = { _, lane, item ->
                workerJobs[item] = currentCoroutineContext().job
                watched.run(lane) {
                    attemptJobs += currentCoroutineContext().job
                    if (item.startsWith("wave1-")) {
                        if (entered.incrementAndGet() == 5) burstStarted.complete(Unit)
                        release.await()
                    } else if (waveCount.incrementAndGet() == 5) {
                        secondWaveDone.complete(Unit)
                    }
                    item
                }
            },
            stopped = { _, _, _ -> }, watch = watched,
            coreIdleWorkers = 2, maxIdleWorkers = 6, idleTtl = 500.milliseconds, idleNanos = { fakeNanos.get() },
        )
        fun dispatchWave(prefix: String) =
            synchronized(monitor) { (0 until 5).map { lanes.enqueueLocked(cart("b-$it"), "$prefix$it", false) } }
                .forEach(lanes::dispatch)
        dispatchWave("wave1-")
        withTimeout(WITHIN) { burstStarted.await() }
        release.complete(Unit)
        eventually { lanes.workerCount == 5 && lanes.idleWorkerCount == 5 }

        // Reuse all 5 warm workers on a second wave with zero extra worker spawns.
        dispatchWave("wave2-")
        withTimeout(WITHIN) { secondWaveDone.await() }
        eventually { lanes.idleWorkerCount == 5 }
        lanes.workerCount.assert().isEqualTo(5)
        // Exact: the 5 lanes of a wave open in one section of the monitor, so each takes an idle worker of its own.
        workersOf("wave1-").assert().hasSize(5)
        workersOf("wave2-").assert().isEqualTo(workersOf("wave1-"))
        // The worker is reused, the attempt's job never is.
        attemptJobs.toSet().assert().hasSize(10)

        // Advance less than idleTtl: burst workers remain warm.
        fakeNanos.addAndGet(200.milliseconds.inWholeNanoseconds)
        delay(watched.period + 50.milliseconds)
        lanes.workerCount.assert().isEqualTo(5)

        // Advance past idleTtl: watch sweep trims the 3 excess burst workers back to coreIdleWorkers = 2 cleanly.
        fakeNanos.addAndGet(400.milliseconds.inWholeNanoseconds)
        eventually { lanes.workerCount == 2 && lanes.idleWorkerCount == 2 }
        eventually { workersOf("wave1-").count { it.isCompleted } == 3 }
        workersOf("wave1-").none { it.isCancelled }.assert().isTrue()
        attemptJobs.all { it.isCompleted && !it.isCancelled }.assert().isTrue()
    }

    @Test
    fun `a failure that escapes an item, and the scope's cancellation, end workers without leaking them`(): Unit =
        runBlocking {
            val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val watched = AttemptWatch(5.seconds)
            val monitor = Any()
            val parkedReady = CompletableDeferred<Unit>()
            val stoppedError = CompletableDeferred<Throwable>()
            val endedAttemptJob = CompletableDeferred<Job>()
            val lanes = AggregateLanes<String>(
                "abnormal-close",
                monitor,
                localScope,
                handle = { _, lane, item ->
                    if (item == "boom") {
                        watched.run(lane) {
                            endedAttemptJob.complete(currentCoroutineContext().job)
                            "ended"
                        }
                        throw IllegalStateException("unhandled-worker-boom")
                    } else {
                        watched.run(lane) { "ok" }
                        parkedReady.complete(Unit)
                    }
                },
                stopped = { _, _, failure -> stoppedError.complete(failure) },
                watch = null,
                coreIdleWorkers = 2,
            )
            synchronized(monitor) { lanes.enqueue(cart("ok-1"), "ok", first = false) }
            withTimeout(WITHIN) { parkedReady.await() }
            eventually { lanes.idleWorkerCount == 1 }

            synchronized(monitor) { lanes.enqueue(cart("bad-1"), "boom", first = false) }
            withTimeout(WITHIN) { stoppedError.await() }.assert().isInstanceOf(IllegalStateException::class.java)
            // The worker that ran it ends, the lanes' only one; the attempt before the failure had ended on its own.
            eventually { lanes.workerCount == 0 }
            val endedJob = withTimeout(WITHIN) { endedAttemptJob.await() }
            endedJob.isCompleted.assert().isTrue()
            endedJob.isCancelled.assert().isFalse()

            // Re-park one worker and cancel the scope: parked waiter unregisters cleanly.
            val parkedAgain = CompletableDeferred<Unit>()
            val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val cancelLanes = AggregateLanes<String>(
                "cancel-parked",
                monitor,
                cancelScope,
                handle = { _, lane, _ ->
                    watched.run(lane) { "ok" }
                    parkedAgain.complete(Unit)
                },
                stopped = { _, _, _ -> },
                watch = null,
                coreIdleWorkers = 2,
            )
            synchronized(monitor) { cancelLanes.enqueue(cart("p-1"), "ok", first = false) }
            withTimeout(WITHIN) { parkedAgain.await() }
            eventually { cancelLanes.idleWorkerCount == 1 }

            cancelScope.cancel()
            eventually { cancelLanes.workerCount == 0 && cancelLanes.idleWorkerCount == 0 }
            localScope.cancel()
            eventually { lanes.workerCount == 0 && lanes.idleWorkerCount == 0 }
        }

    @Test
    fun `pooled item queues reuse across lanes, cap at pool limit, and handle clear while draining`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val monitor = Any()
            val gate = CompletableDeferred<Unit>()
            val started = java.util.concurrent.atomic.AtomicInteger()
            val finished = java.util.concurrent.atomic.AtomicInteger()
            val lanes = AggregateLanes<String>(
                name = "pool-test",
                monitor = monitor,
                scope = scope,
                handle = { _, _, _ ->
                    started.incrementAndGet()
                    gate.await()
                    finished.incrementAndGet()
                },
                stopped = { _, _, _ -> },
                watch = null,
            )
            // Enqueue > 256 concurrent lanes so completing them exercises both pool reuse and pool cap.
            val total = 270
            synchronized(monitor) {
                for (i in 0 until total) {
                    lanes.enqueue(cart("pool-$i"), "v-$i", first = false)
                }
            }
            eventually { started.get() == total }
            gate.complete(Unit)
            eventually { finished.get() == total }

            // Clear while a lane is actively draining so `wasDraining` branch runs cleanly.
            val drainEntered = CompletableDeferred<Unit>()
            val drainGate = CompletableDeferred<Unit>()
            val clearLanes = AggregateLanes<String>(
                name = "clear-drain",
                monitor = monitor,
                scope = scope,
                handle = { _, _, _ ->
                    drainEntered.complete(Unit)
                    drainGate.await()
                },
                stopped = { _, _, _ -> },
                watch = null,
            )
            synchronized(monitor) { clearLanes.enqueue(cart("c-drain"), "x", first = false) }
            withTimeout(WITHIN) { drainEntered.await() }
            synchronized(monitor) { clearLanes.clear() }
            drainGate.complete(Unit)
            eventually { clearLanes.attempts().isEmpty() }

            scope.cancel()
            eventually { lanes.workerCount == 0 && clearLanes.workerCount == 0 }
        }

    private companion object {
        /** How long a row waits in real time for what its gates already released. */
        val WITHIN = 5.seconds

        /** What a loaded runner may add to a sweep's wake-up and the lane's resumption. */
        val LATE = 400.milliseconds
    }
}
