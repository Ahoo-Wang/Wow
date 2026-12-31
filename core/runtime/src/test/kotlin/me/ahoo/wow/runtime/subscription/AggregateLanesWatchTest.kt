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
        synchronized(monitor) {
            lanes.enqueue(cart("a-0"), "hang", first = false)
            lanes.enqueue(cart("a-0"), "after-hang", first = false)
            lanes.enqueue(cart("a-1"), "fail", first = false)
            lanes.enqueue(cart("a-1"), "after-fail", first = false)
            for (i in 2..7) lanes.enqueue(cart("a-$i"), "ok-$i", first = false)
        }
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
    fun `each lane has a coroutine of its own that ends with it, and cancels no attempt that ended`(): Unit =
        runBlocking {
            val watched = AttemptWatch(5.seconds)
            val monitor = Any()
            val allEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val entered = AtomicInteger()
            val attemptJobs = CopyOnWriteArrayList<Job>()
            val laneJobs = CopyOnWriteArrayList<Job>()
            val lanes = AggregateLanes<String>(
                "clean-exit",
                monitor,
                scope,
                handle = { _, lane, _ ->
                    laneJobs += currentCoroutineContext().job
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
            )
            synchronized(monitor) {
                for (i in 0 until 6) lanes.enqueue(cart("clean-$i"), "item-$i", first = false)
                lanes.enqueue(cart("clean-0"), "item-0-next", first = false)
            }
            withTimeout(WITHIN) { allEntered.await() }
            lanes.attempts().assert().hasSize(6)

            release.complete(Unit)
            eventually { lanes.attempts().isEmpty() }

            // The lane of two items ran both in its one coroutine, which ended without a cancellation, as the others.
            withTimeout(WITHIN) { laneJobs.joinAll() }
            laneJobs.toSet().assert().hasSize(6)
            laneJobs.none { it.isCancelled }.assert().isTrue()
            // Each attempt had a job of its own, which ended with it.
            attemptJobs.toSet().assert().hasSize(7)
            attemptJobs.all { it.isCompleted && !it.isCancelled }.assert().isTrue()
        }

    @Test
    fun `a failure that escapes an item ends its lane alone, and the scope's cancellation ends the others`(): Unit =
        runBlocking {
            val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val watched = AttemptWatch(5.seconds)
            val monitor = Any()
            val hung = CompletableDeferred<Unit>()
            val stoppedError = CompletableDeferred<Throwable>()
            val stoppedItems = CopyOnWriteArrayList<String>()
            val endedAttemptJob = CompletableDeferred<Job>()
            val handled = CopyOnWriteArrayList<String>()
            // The lane's coroutine each item ran in, by its own job.
            val laneJobs = ConcurrentHashMap<String, Job>()
            val lanes = AggregateLanes<String>(
                "abnormal-close",
                monitor,
                localScope,
                handle = { _, lane, item ->
                    laneJobs[item] = currentCoroutineContext().job
                    watched.run(lane) {
                        when (item) {
                            "boom" -> endedAttemptJob.complete(currentCoroutineContext().job)
                            "hang" -> {
                                hung.complete(Unit)
                                awaitCancellation()
                            }
                            else -> handled.add(item)
                        }
                    }
                    check(item != "boom") { "unhandled-lane-boom" }
                },
                stopped = { _, item, failure ->
                    stoppedItems += item
                    stoppedError.complete(failure)
                },
                watch = null,
            )
            synchronized(monitor) {
                lanes.enqueue(cart("bad-1"), "boom", first = false)
                lanes.enqueue(cart("bad-1"), "after-boom", first = false)
            }
            withTimeout(WITHIN) { stoppedError.await() }.assert().isInstanceOf(IllegalStateException::class.java)
            // The coroutine that ran it ends; the attempt before the failure had ended on its own.
            withTimeout(WITHIN) { laneJobs.getValue("boom").join() }
            val endedJob = withTimeout(WITHIN) { endedAttemptJob.await() }
            endedJob.isCompleted.assert().isTrue()
            endedJob.isCancelled.assert().isFalse()
            // Its lane stays open: what comes after the item it did not settle waits behind it.
            synchronized(monitor) { lanes.itemsLocked(cart("bad-1")).orEmpty().toList() }
                .assert().containsExactly("after-boom")

            // The other lanes go on.
            synchronized(monitor) { lanes.enqueue(cart("ok-1"), "ok", first = false) }
            eventually { "ok" in handled }

            // The scope's cancellation ends a lane that runs, and is no failure of its item.
            synchronized(monitor) { lanes.enqueue(cart("hung-1"), "hang", first = false) }
            withTimeout(WITHIN) { hung.await() }
            localScope.cancel()
            withTimeout(WITHIN) { laneJobs.values.joinAll() }
            laneJobs.getValue("hang").isCancelled.assert().isTrue()
            stoppedItems.assert().containsExactly("boom")
            handled.assert().containsExactly("ok")
        }

    @Test
    fun `many lanes run at once, and one cleared while it runs is swept until it ends, beside a new one`(): Unit =
        runBlocking {
            val monitor = Any()
            val gate = CompletableDeferred<Unit>()
            val started = AtomicInteger()
            val finished = AtomicInteger()
            val lanes = AggregateLanes<String>(
                name = "many",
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
            val total = 270
            synchronized(monitor) {
                for (i in 0 until total) {
                    lanes.enqueue(cart("many-$i"), "v-$i", first = false)
                }
            }
            eventually { started.get() == total }
            gate.complete(Unit)
            eventually { finished.get() == total && lanes.attempts().isEmpty() }

            // Clear while a lane runs its item: what it queued comes back, and the lane is swept until that item ends.
            val entered = listOf("old", "new").associateWith { CompletableDeferred<Unit>() }
            val gates = listOf("old", "new").associateWith { CompletableDeferred<Unit>() }
            val clearLanes = AggregateLanes<String>(
                name = "clear-drain",
                monitor = monitor,
                scope = scope,
                handle = { _, _, item ->
                    entered.getValue(item).complete(Unit)
                    gates.getValue(item).await()
                },
                stopped = { _, _, _ -> },
                watch = null,
            )
            val ref = cart("c-drain")
            synchronized(monitor) {
                clearLanes.enqueue(ref, "old", first = false)
                clearLanes.enqueue(ref, "queued", first = false)
            }
            withTimeout(WITHIN) { entered.getValue("old").await() }
            synchronized(monitor) { clearLanes.clear() }.assert().containsExactly("queued")
            synchronized(monitor) { clearLanes.busyLocked(ref) }.assert().isFalse()
            clearLanes.attempts().assert().hasSize(1)

            // The aggregate's next item opens a lane of its own, which the end of the one cleared leaves open.
            synchronized(monitor) { clearLanes.enqueue(ref, "new", first = false) }
            withTimeout(WITHIN) { entered.getValue("new").await() }
            clearLanes.attempts().assert().hasSize(2)
            gates.getValue("old").complete(Unit)
            eventually { clearLanes.attempts().size == 1 }
            synchronized(monitor) { clearLanes.busyLocked(ref) }.assert().isTrue()
            gates.getValue("new").complete(Unit)
            eventually { clearLanes.attempts().isEmpty() }
        }

    private companion object {
        /** How long a row waits in real time for what its gates already released. */
        val WITHIN = 5.seconds

        /** What a loaded runner may add to a sweep's wake-up and the lane's resumption. */
        val LATE = 400.milliseconds
    }
}
