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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.AttemptWatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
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

    private companion object {
        /** How long a row waits in real time for what its gates already released. */
        val WITHIN = 5.seconds

        /** What a loaded runner may add to a sweep's wake-up and the lane's resumption. */
        val LATE = 400.milliseconds
    }
}
