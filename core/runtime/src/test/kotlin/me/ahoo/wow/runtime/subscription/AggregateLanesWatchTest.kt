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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.AttemptWatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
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
    fun `pooled lane fast watch times out hung attempts, propagates normal errors, and reuses workers across bursts`():
        Unit = runBlocking {
        val watched = AttemptWatch(150.milliseconds)
        val monitor = Any()
        val results = CopyOnWriteArrayList<String>()
        val done = CompletableDeferred<Unit>()
        val lanes = AggregateLanes<String>(
            "fast-watched",
            monitor,
            scope,
            handle = { _, lane, item ->
                results += when (item) {
                    "hang" -> if (lane.runWatched(watched) { awaitCancellation() } == null) "timed-out" else "unexpected"
                    "fail" -> {
                        val failure = runCatching {
                            lane.runWatched(watched) { throw IllegalStateException("handler-boom") }
                        }.exceptionOrNull()
                        failure.assert().isInstanceOf(IllegalStateException::class.java)
                        "failed-cleanly"
                    }
                    else -> lane.runWatched(watched) {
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
    fun `runWatched honors a custom AttemptWatch nanos clock`(): Unit = runBlocking {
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
                val result = lane.runWatched(watched) {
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
    fun `exiting workers complete their attempt job without cancellation and retain core idle workers`(): Unit =
        runBlocking {
            val watched = AttemptWatch(5.seconds)
            val monitor = Any()
            val allEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val entered = AtomicInteger()
            val attemptJobs = CopyOnWriteArrayList<Job>()
            val lanes = AggregateLanes<String>(
                "clean-exit",
                monitor,
                scope,
                handle = { _, lane, _ ->
                    lane.runWatched(watched) {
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

            // The 4 workers that exited above maxIdleWorkers completed their attemptJob cleanly (never cancelled).
            val completedCleanly = attemptJobs.count { it.isCompleted && !it.isCancelled }
            val stillActive = attemptJobs.count { it.isActive }
            completedCleanly.assert().isEqualTo(4)
            stillActive.assert().isEqualTo(2)
            attemptJobs.none { it.isCancelled }.assert().isTrue()

            // clear() retires remaining idle workers cleanly without cancelling their attempt jobs.
            synchronized(monitor) { lanes.clear() }
            eventually { lanes.workerCount == 0 && lanes.idleWorkerCount == 0 }
            attemptJobs.all { it.isCompleted && !it.isCancelled }.assert().isTrue()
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
        val lanes = AggregateLanes<String>(
            "burst-trim",
            monitor,
            scope,
            handle = { _, lane, item ->
                lane.runWatched(watched) {
                    if (item.startsWith("wave1-")) {
                        attemptJobs += currentCoroutineContext().job
                        if (entered.incrementAndGet() == 5) {
                            burstStarted.complete(Unit)
                        }
                        release.await()
                    } else if (waveCount.incrementAndGet() == 5) {
                        secondWaveDone.complete(Unit)
                    }
                    item
                }
            },
            stopped = { _, _, _ -> },
            watch = watched,
            coreIdleWorkers = 2,
            maxIdleWorkers = 6,
            idleTtl = 500.milliseconds,
            idleNanos = { fakeNanos.get() },
        )
        val wave1 = synchronized(monitor) {
            (0 until 5).map { lanes.enqueueLocked(cart("b-$it"), "wave1-$it", first = false) }
        }
        wave1.forEach(lanes::dispatch)
        withTimeout(WITHIN) { burstStarted.await() }
        release.complete(Unit)
        eventually { lanes.workerCount == 5 && lanes.idleWorkerCount == 5 }

        // Reuse all 5 warm workers on a second wave with zero extra worker spawns.
        val wave2 = synchronized(monitor) {
            (0 until 5).map { lanes.enqueueLocked(cart("b-$it"), "wave2-$it", first = false) }
        }
        wave2.forEach(lanes::dispatch)
        withTimeout(WITHIN) { secondWaveDone.await() }
        eventually { lanes.idleWorkerCount == 5 }
        lanes.workerCount.assert().isEqualTo(5)

        // Advance less than idleTtl: burst workers remain warm.
        fakeNanos.addAndGet(200.milliseconds.inWholeNanoseconds)
        delay(watched.period + 50.milliseconds)
        lanes.workerCount.assert().isEqualTo(5)

        // Advance past idleTtl: watch sweep trims the 3 excess burst workers back to coreIdleWorkers = 2 cleanly.
        fakeNanos.addAndGet(400.milliseconds.inWholeNanoseconds)
        eventually { lanes.workerCount == 2 && lanes.idleWorkerCount == 2 }
        attemptJobs.none { it.isCancelled }.assert().isTrue()
        attemptJobs.count { it.isCompleted && !it.isCancelled }.assert().isEqualTo(3)
    }

    @Test
    fun `scope cancellation and abnormal handler failure cancel attempt jobs without leaking workers`(): Unit =
        runBlocking {
            val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val watched = AttemptWatch(5.seconds)
            val monitor = Any()
            val parkedReady = CompletableDeferred<Unit>()
            val stoppedError = CompletableDeferred<Throwable>()
            val failedAttemptJob = CompletableDeferred<Job>()
            val lanes = AggregateLanes<String>(
                "abnormal-close",
                monitor,
                localScope,
                handle = { _, lane, item ->
                    if (item == "boom") {
                        lane.runWatched(watched) {
                            failedAttemptJob.complete(currentCoroutineContext().job)
                            "armed"
                        }
                        throw IllegalStateException("unhandled-worker-boom")
                    } else {
                        lane.runWatched(watched) { "ok" }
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
            val failedJob = withTimeout(WITHIN) { failedAttemptJob.await() }
            eventually { failedJob.isCancelled }

            // Re-park one worker and cancel the scope: parked waiter unregisters cleanly.
            val parkedAgain = CompletableDeferred<Unit>()
            val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val cancelLanes = AggregateLanes<String>(
                "cancel-parked",
                monitor,
                cancelScope,
                handle = { _, lane, _ ->
                    lane.runWatched(watched) { "ok" }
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
