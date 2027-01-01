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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.FailureClass
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * An entry's handling waiting before its attempt, behind the partition's throttle or pause or for the room its record
 * takes, is given up by its worker's stop: the handler is never called, and the handling leaves the stop's count at
 * once. What an attempt entered with, that room among it, is given back however it ends.
 */
class EntryHandlingStopTest {
    private val attempts = AtomicInteger()
    private val subscription = Subscription("projection", SubscriptionFilter("shop")) { attempts.incrementAndGet() }
    private val options = testOptions()
    private val pause = PartitionPause(testGroup("group"), "projection", 0, options.systemic, Clock.systemUTC())
    private val throttles =
        PartitionThrottles(testGroup("group"), "projection", 0, 2, options.backpressure, Clock.systemUTC())
    private val throttle = throttles.live
    private val running = RunningHandlings()
    private val handling = EntryHandling(
        testGroup("group"),
        subscription,
        0,
        LogSource(InMemoryEventLog(partitions = 1)),
        options,
        options.retry,
        RuntimeFailures.DEFAULT,
        pause,
        throttles,
        Observer.NONE,
        Random(0),
        0L,
        running,
    )
    private val entry = SourcedEntry(
        LogPosition(0, 1),
        EventStreamRecord(
            cart("x"),
            1,
            "c-1",
            "r-1",
            "shop.cart.Act",
            0L,
            listOf(EventRecord(ADDED, 1, "{}")),
            Scope.NONE,
            appendId = "append-1",
        ),
        null,
    )

    /** A stop that never comes. */
    private val never = CompletableDeferred<Unit>()

    @Test
    fun `a handling waiting for room under the throttle is given up by the stop`(): Unit = runBlocking {
        // Certain as every step here: one thread, coroutines in start order. The throttle's room is one and held, so
        // the handling waits for it from its start, and only the stop ends that wait.
        throttle.backpressure(cart("y"))
        throttle.acquire(never).assert().isTrue()
        running.started()
        val handled = async { handling.handle(entry, AttemptSlot()) }
        repeat(WAITS) { yield() }
        running.value.assert().isEqualTo(1)
        running.stop()
        repeat(WAITS) { yield() }
        running.value.assert().isEqualTo(0)
        attempts.get().assert().isEqualTo(0)
        handled.cancelAndJoin()
        // It took no room: the one held is the throttle's only one, given back.
        throttle.release()
        throttle.acquire(never).assert().isTrue()
    }

    @Test
    fun `a handling waiting on a paused partition is given up by the stop`(): Unit = runBlocking {
        // Certain as every step here: one thread, coroutines in start order. The pause's probe backoff is a minute,
        // so the handling waits there from its start, and only the stop ends that wait.
        val paused = PartitionPause(
            testGroup("group"),
            "projection",
            0,
            SystemicFailureOptions(initialBackoff = 1.minutes, maxBackoff = 1.minutes),
            Clock.systemUTC(),
        )
        paused.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
        val behind = EntryHandling(
            testGroup("group"),
            subscription,
            0,
            LogSource(InMemoryEventLog(partitions = 1)),
            options,
            options.retry,
            RuntimeFailures.DEFAULT,
            paused,
            throttles,
            Observer.NONE,
            Random(0),
            0L,
            running,
        )
        running.started()
        val handled = async { behind.handle(entry, AttemptSlot()) }
        repeat(WAITS) { yield() }
        running.value.assert().isEqualTo(1)
        running.stop()
        repeat(WAITS) { yield() }
        running.value.assert().isEqualTo(0)
        attempts.get().assert().isEqualTo(0)
        handled.cancelAndJoin()
    }

    @Test
    fun `cancelling a lane suspended on throttle acquire while paused leaves the pause probe free (#8324)`(): Unit =
        runBlocking {
            // Throttle is acquired before pause admission (#10337), so a lane suspended on a full throttle never
            // holds PartitionPause's probe; cancelling it must still leave both throttle and probe free for later lanes.
            val paused = PartitionPause(
                testGroup("group"),
                "projection",
                0,
                SystemicFailureOptions(
                    initialBackoff = 1.milliseconds,
                    maxBackoff = 1.milliseconds,
                ),
                Clock.systemUTC(),
            )
            paused.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
            throttle.backpressure(cart("y"))
            throttle.acquire(never).assert().isTrue()
            val behind = EntryHandling(
                testGroup("group"),
                subscription,
                0,
                LogSource(InMemoryEventLog(partitions = 1)),
                options,
                options.retry,
                RuntimeFailures.DEFAULT,
                paused,
                throttles,
                Observer.NONE,
                Random(0),
                0L,
                running,
            )

            val probingLane = async { behind.handle(entry, AttemptSlot()) }
            delay(20.milliseconds)
            repeat(WAITS) { yield() }
            probingLane.cancelAndJoin()
            throttle.release()

            // Probe mutex was released: a subsequent lane acquires it and runs the handler.
            withTimeout(5.seconds) { behind.handle(entry, AttemptSlot()) }.isSuccess.assert().isTrue()
            attempts.get().assert().isEqualTo(1)
        }

    @Test
    fun `cancelling a lane suspended on a paused partition releases its throttle place`(): Unit = runBlocking {
        val paused = PartitionPause(
            testGroup("group"),
            "projection",
            0,
            SystemicFailureOptions(initialBackoff = 1.minutes, maxBackoff = 1.minutes),
            Clock.systemUTC(),
        )
        paused.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
        throttle.backpressure(cart("y"))
        val behind = EntryHandling(
            testGroup("group"),
            subscription,
            0,
            LogSource(InMemoryEventLog(partitions = 1)),
            options,
            options.retry,
            RuntimeFailures.DEFAULT,
            paused,
            throttles,
            Observer.NONE,
            Random(0),
            0L,
            running,
        )
        val waiting = async { behind.handle(entry, AttemptSlot()) }
        repeat(WAITS) { yield() }
        // Acquired the single live throttle slot, then suspended on pause.admit.
        throttle.tryAcquireFast().assert().isFalse()
        waiting.cancelAndJoin()
        attempts.get().assert().isEqualTo(0)
        // Cancelling gave back the live throttle slot (and did not decrement it below 0).
        throttle.tryAcquireFast().assert().isTrue()
        throttle.tryAcquireFast().assert().isFalse()
        throttle.release()
    }

    @Test
    fun `a parked retry waiting under its full throttle never holds the pause probe from live entries (#10337)`():
        Unit = runBlocking {
        val paused = PartitionPause(
            testGroup("group"),
            "projection",
            0,
            SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds),
            Clock.systemUTC(),
        )
        paused.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
        // Narrow parked-retry throttle to 1 and hold its only place (simulating a hanging parked retry).
        throttles.retries.backpressure(cart("y"))
        throttles.retries.acquire(never).assert().isTrue()
        val behind = EntryHandling(
            testGroup("group"),
            subscription,
            0,
            LogSource(InMemoryEventLog(partitions = 1)),
            options,
            options.retry,
            RuntimeFailures.DEFAULT,
            paused,
            throttles,
            Observer.NONE,
            Random(0),
            0L,
            running,
        )
        // Start a second parked retry first: it must suspend on throttles.retries without grabbing the pause probe.
        val waitingRetry = async { behind.handle(entry, AttemptSlot(), parkedRetry = true) }
        delay(20.milliseconds)
        repeat(WAITS) { yield() }
        try {
            // Live entry probes, succeeds, and resumes the partition while the parked-retry throttle stays full.
            withTimeout(5.seconds) { behind.handle(entry, AttemptSlot()) }.isSuccess.assert().isTrue()
            paused.isPaused.assert().isFalse()
            attempts.get().assert().isEqualTo(1)
            waitingRetry.isCompleted.assert().isFalse()
        } finally {
            waitingRetry.cancelAndJoin()
            throttles.retries.release()
        }
    }

    /**
     * A sink's handling whose every attempt builds a record that outweighs the room there is, for one record, and then
     * does as [ending] does. Its partition runs one attempt at a time: what one does not give back keeps the next out.
     */
    private inner class Bounded(
        backoff: Duration = 1.days,
        private val ending: suspend () -> Unit = {},
    ) {
        val budget = RecordBudget(slots = 1) { 100 }
        val pause = PartitionPause(
            testGroup("group"),
            "sink",
            0,
            SystemicFailureOptions(initialBackoff = backoff, maxBackoff = backoff),
            Clock.systemUTC(),
        )
        val throttles = PartitionThrottles(testGroup("group"), "sink", 0, 1, options.backpressure, Clock.systemUTC())
        val throttle = throttles.live
        val slot = AttemptSlot()

        /** What was held as the work after each retry ran, and whether it had room of its own. */
        val stamping = ArrayList<Pair<Long, Boolean>>()
        private val twice = testOptions(maxAttempts = 2).copyWith(
            backpressure = BackpressureOptions(maxAttempts = 2, initialBackoff = 1.milliseconds),
        )
        private val sink = Subscription.sink(
            "sink",
            SubscriptionFilter("shop"),
            StartFrom.BEGINNING,
            EntryDecoder.RECORDS,
            takesEventless = false,
            externalSink = ExternalSink(records = budget),
            afterRetry = { stamping += budget.heldBytes to (currentCoroutineContext()[RecordBudget.Grant] != null) },
        ) { built() }
        val handling = EntryHandling(
            testGroup("group"),
            sink,
            0,
            LogSource(InMemoryEventLog(partitions = 1)),
            twice,
            twice.retry,
            RuntimeFailures.DEFAULT,
            pause,
            throttles,
            Observer.NONE,
            Random(0),
            0L,
            running,
        )

        suspend fun built() {
            attempts.incrementAndGet()
            checkNotNull(currentCoroutineContext()[RecordBudget.Grant]).built(250)
            budget.heldBytes.assert().isEqualTo(250)
            ending()
        }

        /** Handles [entry] alone, or as a run of one; what it ended with, a failure thrown included. */
        suspend fun handled(asRun: Boolean, parkedRetry: Boolean = false): Throwable? = runCatching {
            if (asRun) {
                handling.attemptRun(entry, slot) {
                    built()
                    RunHandled(1, null)
                }.failure
            } else {
                handling.handle(entry, slot, parkedRetry = parkedRetry).exceptionOrNull()
            }
        }.fold({ it }, { it })

        /** Nothing is held or waited for: room for a record, both throttles' one place (exact), no pause's probe. */
        fun assertNothingHeld(case: String) {
            budget.heldBytes.assert().describedAs(case).isEqualTo(0)
            budget.waiters.assert().describedAs(case).isEqualTo(0)
            throttles.live.tryAcquireFast().assert().describedAs("$case live free").isTrue()
            throttles.live.tryAcquireFast().assert().describedAs("$case live exact").isFalse()
            throttles.live.release()
            throttles.retries.tryAcquireFast().assert().describedAs("$case retries free").isTrue()
            throttles.retries.tryAcquireFast().assert().describedAs("$case retries exact").isFalse()
            throttles.retries.release()
        }
    }

    /**
     * How an attempt ends, and how often the entry is attempted when it is handled alone, of two attempts at most; a
     * run is attempted once however it ends. [act] is what the test does to an attempt that would not end.
     */
    private class Ending(
        val name: String,
        val attempts: Int,
        val act: (Bounded.(Deferred<Throwable?>) -> Unit)? = null,
        val attempt: suspend () -> Unit,
    )

    private val endings = listOf(
        Ending("success", 1) {},
        Ending("error", 2) { error("broken") },
        Ending("stack overflow", 2) { throw StackOverflowError() },
        Ending("its own cancellation", 2) { throw CancellationException("The handler's own.") },
        Ending("a failed child", 2) { CoroutineScope(currentCoroutineContext()).launch { error("broken child") } },
        Ending("backpressure", 2) { throw CommandBusyException(cart("y"), "c-1", "full") },
        Ending("rejection", 1) { throw HandlingRejectedException(ErrorInfo("shop.refused", "No."), "refused") },
        Ending("fatal error", 1) { throw OutOfMemoryError("not really") },
        // A day later by the watch's clock, each attempt is past its timeout.
        Ending("timeout", 2, { handling.watch!!.sweep(listOf(slot), System.nanoTime() + 1.days.inWholeNanoseconds) }) {
            awaitCancellation()
        },
        Ending("the lane's cancellation", 1, { it.cancel() }) { awaitCancellation() },
    )

    @Test
    fun `an attempt gives back the room its records took however it ends, alone or as a run, having waited or not`():
        Unit = runBlocking {
        for (ending in endings) {
            for ((asRun, waits) in listOf(false to false, false to true, true to false, true to true)) {
                val case = "${ending.name}, as a run: $asRun, waited for room: $waits"
                attempts.set(0)
                val sink = Bounded(ending = ending.attempt)
                val holding = if (waits) sink.budget.tryEnter() else null
                val handled = async(start = CoroutineStart.UNDISPATCHED) { sink.handled(asRun) }
                sink.budget.waiters.assert().describedAs(case).isEqualTo(if (waits) 1 else 0)
                holding?.close()
                while (!handled.isCompleted) {
                    if (attempts.get() > 0) {
                        ending.act?.invoke(sink, handled)
                    }
                    yield()
                }
                val expected = if (asRun) 1 else ending.attempts
                attempts.get().assert().describedAs(case).isEqualTo(expected)
                (ending.name == "success").assert().describedAs(case)
                    .isEqualTo(!handled.isCancelled && handled.await() == null)
                sink.assertNothingHeld(case)
            }
        }
    }

    @Test
    fun `a handling waiting for room for its record is given up by the stop, holding nothing`(): Unit = runBlocking {
        val sink = Bounded()
        val holding = checkNotNull(sink.budget.tryEnter())
        running.started()
        val handled = async(start = CoroutineStart.UNDISPATCHED) { sink.handled(asRun = false) }
        sink.budget.waiters.assert().isEqualTo(1)
        // It waits as an attempt not started, under the throttle: the stop gives it up as it does those before it.
        sink.throttle.tryAcquireFast().assert().isFalse()
        running.value.assert().isEqualTo(1)
        running.stop()
        repeat(WAITS) { yield() }
        running.value.assert().isEqualTo(0)
        attempts.get().assert().isEqualTo(0)
        holding.close()
        sink.assertNothingHeld("stopped")
        handled.cancelAndJoin()
    }

    @Test
    fun `cancelling a handling that waits for room gives back all it passed, the pause's probe among them`(): Unit =
        runBlocking {
            val sink = Bounded(backoff = 1.milliseconds)
            sink.pause.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
            val holding = checkNotNull(sink.budget.tryEnter())
            val probing = async { sink.handled(asRun = false) }
            eventually { sink.budget.waiters == 1 }
            probing.cancelAndJoin()
            holding.close()
            attempts.get().assert().isEqualTo(0)
            sink.assertNothingHeld("cancelled")
            // The next one probes, waiting for room as it does, and resumes the partition.
            val held = checkNotNull(sink.budget.tryEnter())
            val next = async { sink.handled(asRun = false) }
            eventually { sink.budget.waiters == 1 }
            sink.pause.isPaused.assert().isTrue()
            held.close()
            next.await().assert().isNull()
            attempts.get().assert().isEqualTo(1)
            sink.pause.isPaused.assert().isFalse()
            sink.assertNothingHeld("probed")
        }

    @Test
    fun `a beforeFirstAttempt refusal or failure gives back the record room as well as pause and throttle`(): Unit =
        runBlocking {
            val sink = Bounded()
            sink.handling.handle(entry, sink.slot, beforeFirstAttempt = { false }).isFailure.assert().isTrue()
            attempts.get().assert().isEqualTo(0)
            sink.assertNothingHeld("beforeFirstAttempt=false")

            runCatching {
                sink.handling.handle(entry, sink.slot, beforeFirstAttempt = { error("lease check failed") })
            }.isFailure.assert().isTrue()
            attempts.get().assert().isEqualTo(0)
            sink.assertNothingHeld("beforeFirstAttempt throws")
        }

    /** Stamping access after a retry builds no record (#10807), so a sink with no room left for one still does it. */
    @Test
    fun `the work after a retry should run with no room left, taking none, its partition running or paused`(): Unit =
        runBlocking {
            val sink = Bounded(backoff = 1.milliseconds)
            val holding = checkNotNull(sink.budget.tryEnter()).also { it.built(250) }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { sink.budget.enter(never) }
            sink.budget.waiters.assert().isEqualTo(1)
            // Holding the live throttle's only slot does not block afterRetry: it uses the parked-retry throttle.
            sink.throttles.live.tryAcquireFast().assert().isTrue()

            try {
                withTimeout(5.seconds) { sink.handling.afterRetry(entry, sink.slot) }.isSuccess.assert().isTrue()
                // As the probe of a paused partition it waits for its turn, and for nothing else.
                sink.pause.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
                withTimeout(5.seconds) { sink.handling.afterRetry(entry, sink.slot) }.isSuccess.assert().isTrue()
                sink.pause.isPaused.assert().isFalse()
            } finally {
                sink.throttles.live.release()
            }

            sink.stamping.assert().containsExactly(250L to false, 250L to false)
            attempts.get().assert().isEqualTo(0)
            sink.budget.heldBytes.assert().isEqualTo(250)
            sink.budget.waiters.assert().isEqualTo(1)
            holding.close()
            waiting.await()!!.close()
            sink.assertNothingHeld("stamped")
        }

    @Test
    fun `a parked retry waiting for record room gives back its retry throttle and pause probe on cancel or pause`():
        Unit = runBlocking {
        val sink = Bounded(backoff = 1.milliseconds)
        // Cancel a probing parked retry while waiting for record room: must release retries throttle (not live).
        sink.pause.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
        val holding = checkNotNull(sink.budget.tryEnter())
        val probing = async { sink.handled(asRun = false, parkedRetry = true) }
        eventually { sink.budget.waiters == 1 }
        sink.throttles.retries.tryAcquireFast().assert().isFalse()
        sink.throttles.live.tryAcquireFast().assert().isTrue()
        sink.throttles.live.release()
        probing.cancelAndJoin()
        holding.close()
        attempts.get().assert().isEqualTo(0)
        sink.assertNothingHeld("parked retry cancelled waiting for room")

        // Unpause via a successful retry, then pause while a non-probing parked retry waits for record room.
        sink.handled(asRun = false, parkedRetry = true).assert().isNull()
        sink.pause.isPaused.assert().isFalse()
        val held = checkNotNull(sink.budget.tryEnter())
        val pausedWhileWaiting = async(start = CoroutineStart.UNDISPATCHED) {
            sink.handled(asRun = false, parkedRetry = true)
        }
        sink.budget.waiters.assert().isEqualTo(1)
        sink.pause.failed(cart("y"), FailureClass.SYSTEMIC, IllegalStateException("down"), probing = false)
        held.close()
        withTimeout(5.seconds) { pausedWhileWaiting.await() }.assert().isNull()
        sink.pause.isPaused.assert().isFalse()
        attempts.get().assert().isEqualTo(2)
        sink.assertNothingHeld("parked retry paused while waiting for room")
    }

    @Test
    fun `attemptRun uses the live throttle and is not blocked by a full parked-retry throttle`(): Unit = runBlocking {
        val sink = Bounded()
        sink.throttles.retries.tryAcquireFast().assert().isTrue()
        try {
            withTimeout(5.seconds) { sink.handled(asRun = true) }.assert().isNull()
            attempts.get().assert().isEqualTo(1)
        } finally {
            sink.throttles.retries.release()
        }

        sink.throttles.live.tryAcquireFast().assert().isTrue()
        val blocked = async(start = CoroutineStart.UNDISPATCHED) { sink.handled(asRun = true) }
        repeat(WAITS) { yield() }
        blocked.isCompleted.assert().isFalse()
        sink.throttles.live.release()
        withTimeout(5.seconds) { blocked.await() }.assert().isNull()
        attempts.get().assert().isEqualTo(2)
        sink.assertNothingHeld("attemptRun live throttle")
    }

    private companion object {
        const val WAITS = 20
    }
}
