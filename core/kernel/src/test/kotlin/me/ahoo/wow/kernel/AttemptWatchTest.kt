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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A watch times out its lanes' attempts by sweeping them, no timer set per attempt (#8425). Each row holds
 * its order with gates: the clock is moved by hand and a sweep runs where the row puts it, never on a timer.
 */
class AttemptWatchTest {
    /** The watch's monotonic clock, in nanoseconds, which the rows move by hand. */
    private val now = AtomicLong(START)
    private val watch = AttemptWatch(TIMEOUT) { now.get() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun cancel() {
        scope.cancel()
    }

    /** Starts an attempt in [slot] that completes [entered] and then runs [rest]. */
    private fun <T : Any> attempt(slot: AttemptSlot, entered: CompletableDeferred<Unit>, rest: suspend () -> T) =
        scope.async {
            watch.run(slot) {
                entered.complete(Unit)
                rest()
            }
        }

    @Test
    fun `an attempt should be timed out once it ran its timeout, and not before`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val entered = CompletableDeferred<Unit>()
        val job = CompletableDeferred<Job>()
        val call = attempt<Unit>(slot, entered) {
            job.complete(currentCoroutineContext().job)
            awaitCancellation()
        }
        entered.await()

        advance(TIMEOUT - 1.milliseconds)
        watch.sweep(listOf(slot))
        // A sweep cancels at once or not at all: the attempt's own job, before its timeout, was not cancelled.
        job.await().isCancelled.assert().isFalse()
        call.isActive.assert().isTrue()

        advance(1.milliseconds)
        watch.sweep(listOf(slot))
        withTimeout(WITHIN) { call.await() }.assert().isNull()
        slot.running.assert().isFalse()
    }

    @Test
    fun `an attempt that ended just as the watch found it overdue should keep its result`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val call = attempt(slot, entered) {
            release.await()
            "done"
        }
        entered.await()
        advance(TIMEOUT)
        // The watch reads the attempt as overdue, then the attempt ends before the cancel lands.
        val overdue = slot.overdue(now.get(), TIMEOUT.inWholeNanoseconds)!!
        release.complete(Unit)
        withTimeout(WITHIN) { call.await() }.assert().isEqualTo("done")
        overdue.cancel(TimedOutAttempt())
        overdue.isCancelled.assert().isFalse()
    }

    @Test
    fun `a cancel that comes late should not reach the lane's next attempt`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val enteredFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val first = attempt(slot, enteredFirst) {
            releaseFirst.await()
            "first"
        }
        enteredFirst.await()
        advance(TIMEOUT)
        // The watch reads the first attempt as overdue; the attempt ends, and the lane starts its next one.
        val stale = slot.overdue(now.get(), TIMEOUT.inWholeNanoseconds)!!
        releaseFirst.complete(Unit)
        withTimeout(WITHIN) { first.await() }.assert().isEqualTo("first")
        val enteredSecond = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val second = attempt(slot, enteredSecond) {
            releaseSecond.await()
            "second"
        }
        enteredSecond.await()

        stale.cancel(TimedOutAttempt())
        releaseSecond.complete(Unit)
        withTimeout(WITHIN) { second.await() }.assert().isEqualTo("second")
    }

    @Test
    fun `a failure the attempt threw before a late cancel should leave as thrown, not as a timeout`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val refused = Refused("x is refused")
            val call = attempt<Unit>(slot, entered) {
                release.await()
                throw refused
            }
            entered.await()
            advance(TIMEOUT)
            // The watch reads the attempt as overdue; the attempt fails on its own before the cancel lands.
            val stale = slot.overdue(now.get(), TIMEOUT.inWholeNanoseconds)!!
            release.complete(Unit)
            val thrown = runCatching { withTimeout(WITHIN) { call.await() } }.exceptionOrNull()
            stale.cancel(TimedOutAttempt())
            thrown.assert().isInstanceOf(Refused::class.java)
        }

    @Test
    fun `a fatal error an attempt throws as it is timed out should stop its lane, not be retried`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val entered = CompletableDeferred<Unit>()
            val call = attempt<Unit>(slot, entered) {
                try {
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    throw OutOfMemoryError("Out of memory as the timeout cancelled it.")
                }
            }
            entered.await()
            advance(TIMEOUT)
            watch.sweep(listOf(slot))
            val thrown = runCatching { withTimeout(WITHIN) { call.await() } }.exceptionOrNull()
            thrown.assert().isInstanceOf(OutOfMemoryError::class.java)
        }

    @Test
    fun `a stop while an attempt is overdue should end it with the lane's cancellation, not a timeout`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val entered = CompletableDeferred<Unit>()
            val outcome = AtomicReference<String>()
            val timedOut = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val lane = scope.async {
                try {
                    watch.run(slot) {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            // Held until the stop came too: the watch's cancel and the lane's are both in.
                            withContext(NonCancellable) {
                                timedOut.complete(Unit)
                                stopped.await()
                            }
                        }
                    }
                    outcome.set("timed out")
                } catch (cancelled: CancellationException) {
                    outcome.set("stopped")
                    throw cancelled
                }
            }
            entered.await()
            advance(TIMEOUT * 2)
            watch.sweep(listOf(slot))
            timedOut.await()
            lane.cancel()
            stopped.complete(Unit)
            withTimeout(WITHIN) { lane.join() }
            outcome.get().assert().isEqualTo("stopped")
        }

    @Test
    fun `a blocking attempt the watch times out should have its thread interrupted`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val entered = CompletableDeferred<Unit>()
        val interrupts = AtomicInteger()
        val queue = LinkedBlockingQueue<Unit>()
        val call = scope.async {
            watch.run(slot) {
                BlockingDispatcher.interruptible {
                    entered.complete(Unit)
                    try {
                        queue.take()
                    } catch (interrupted: InterruptedException) {
                        interrupts.incrementAndGet()
                        throw interrupted
                    }
                }
            }
        }
        // On the virtual thread: an interrupt before it reaches take() sets the flag, which take() then throws on.
        entered.await()
        advance(TIMEOUT)
        watch.sweep(listOf(slot))
        withTimeout(WITHIN) { call.await() }.assert().isNull()
        interrupts.get().assert().isEqualTo(1)
        queue.put(Unit)
    }

    /** A failure an attempt wraps its cancellation in. */
    class Wrapped(cause: Throwable) : RuntimeException(cause)

    /** A failure of an attempt's own, which coroutines can copy: it has a constructor of its message. */
    class Refused(message: String) : IllegalStateException(message)

    @Test
    fun `an attempt that wraps the cancellation of its timeout should still be timed out`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val entered = CompletableDeferred<Unit>()
        val call = attempt<Unit>(slot, entered) {
            try {
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                throw Wrapped(cancelled)
            }
        }
        entered.await()
        advance(TIMEOUT)
        watch.sweep(listOf(slot))
        withTimeout(WITHIN) { call.await() }.assert().isNull()
    }

    @Test
    fun `an attempt's own failure should leave it as thrown`(): Unit = runBlocking {
        val refused = Refused("x is refused")
        // Thrown after the attempt suspended: coroutines' stack-trace recovery copies it as it leaves the scope.
        val thrown = runCatching {
            watch.run(AttemptSlot()) {
                delay(1.milliseconds)
                throw refused
            }
        }
        thrown.exceptionOrNull().assert().isSameAs(refused)
    }

    /** Launches [work] on the attempt's own context, outside any scope of the attempt's making (#10761). */
    private suspend fun child(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        work: suspend CoroutineScope.() -> Unit,
    ): Job = CoroutineScope(currentCoroutineContext()).launch(start = start, block = work)

    /** What an attempt running [block] fails with; null when it is answered, as one the watch timed out is. */
    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = withTimeout(WITHIN) {
        scope.async { runCatching { watch.run(AttemptSlot()) { block() } }.exceptionOrNull() }.await()
    }

    @Test
    fun `a child an attempt joined should fail it with the child's own failure, not as a timeout`(): Unit =
        runBlocking {
            val refused = Refused("the child is refused")
            thrownBy { child { throw refused }.join() }.assert().isSameAs(refused)
        }

    @Test
    fun `a child's fatal error should leave the attempt, not pass for a timeout`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("The child ran out of memory.")
        thrownBy { child { throw fatal }.join() }.assert().isSameAs(fatal)
    }

    @Test
    fun `a child's fatal error that comes second should leave the attempt, whatever failed it first`(): Unit =
        runBlocking {
            val fatal = OutOfMemoryError("The second child ran out of memory.")
            val thrown = thrownBy {
                // Undispatched: it waits by the time the other child's failure cancels it, so its error comes second.
                val second = child(CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        throw fatal
                    }
                }
                child { throw Refused("the first child is refused") }
                second.join()
            }
            thrown.assert().isSameAs(fatal)
        }

    @Test
    fun `a fatal error suppressed in what a scope ended with, or in what it threw, should come first`() {
        val fatal = OutOfMemoryError("Suppressed.")
        val refused = Refused("the scope ended with it")
        val job = Job().apply { completeExceptionally(refused) }
        val copy = Refused("the scope threw its copy")
        failureOf(job, copy).assert().isSameAs(refused)

        copy.addSuppressed(fatal)
        failureOf(job, copy).assert().isSameAs(fatal)
        refused.addSuppressed(fatal)
        failureOf(job, Refused("another copy, with nothing suppressed")).assert().isSameAs(fatal)
    }

    @Test
    fun `a fatal error in what a lane threw with no attempt running should be thrown at once`() {
        val slot = AttemptSlot()
        val fatal = OutOfMemoryError("Wrapped.")
        listOf(
            IllegalStateException("wrapped", fatal),
            IllegalStateException("outer").apply { addSuppressed(fatal) },
        ).forEach { failure ->
            runCatching { slot.ended(failure) }.exceptionOrNull().assert().isSameAs(fatal)
        }
        listOf(
            IllegalStateException("wrapped", StackOverflowError("nested")),
            CancellationException("stopped").apply { initCause(fatal) },
        ).forEach { failure ->
            slot.ended(failure).assert().isSameAs(failure)
        }
    }

    @Test
    fun `an attempt should run until its children ended, and be timed out while one still runs`(): Unit = runBlocking {
        val slot = AttemptSlot()
        // Undispatched: the block has returned once async does, and the attempt waits for its child alone.
        val call = scope.async(start = CoroutineStart.UNDISPATCHED) {
            watch.run(slot) {
                child { awaitCancellation() }
                "returned"
            }
        }
        slot.running.assert().isTrue()

        advance(TIMEOUT)
        watch.sweep(listOf(slot))
        withTimeout(WITHIN) { call.await() }.assert().isNull()
        slot.running.assert().isFalse()
    }

    @Test
    fun `a child that fails once the attempt's block returned should fail it with the child's own failure`(): Unit =
        runBlocking {
            val refused = Refused("the child is refused late")
            val release = CompletableDeferred<Unit>()
            // Undispatched, as above: the child fails only after the block returned.
            val thrown = scope.async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    watch.run(AttemptSlot()) {
                        child {
                            release.await()
                            throw refused
                        }
                        "returned"
                    }
                }.exceptionOrNull()
            }
            thrown.isActive.assert().isTrue()
            release.complete(Unit)
            withTimeout(WITHIN) { thrown.await() }.assert().isSameAs(refused)
        }

    @Test
    fun `an attempt that cancels its own context should fail with that cancellation, not as a timeout`(): Unit =
        runBlocking {
            val gaveUp = CancellationException("The attempt gave itself up.")
            val thrown = thrownBy {
                currentCoroutineContext().cancel(gaveUp)
                awaitCancellation()
            }
            thrown.assert().isSameAs(gaveUp)
        }

    @Test
    fun `a child that fails as the timeout cancels it should leave its attempt timed out`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val entered = CompletableDeferred<Unit>()
        val call = scope.async {
            watch.run(slot) {
                child {
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        throw Wrapped(cancelled)
                    }
                }.join()
            }
        }
        withTimeout(WITHIN) { entered.await() }
        advance(TIMEOUT)
        watch.sweep(listOf(slot))
        withTimeout(WITHIN) { call.await() }.assert().isNull()
    }

    /** Waits until it is cancelled, then fails with a failure that wraps the cancellation. */
    private suspend fun wrapsItsCancellation() {
        try {
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw Wrapped(cancelled)
        }
    }

    @Test
    fun `a child nobody joined that wraps the timeout's cancellation should leave its attempt timed out`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            // Undispatched: the block has returned once async does, and the attempt waits for its child alone.
            val call = scope.async(start = CoroutineStart.UNDISPATCHED) {
                watch.run(slot) {
                    child(CoroutineStart.UNDISPATCHED) { wrapsItsCancellation() }
                    "returned"
                }
            }
            advance(TIMEOUT)
            watch.sweep(listOf(slot))
            withTimeout(WITHIN) { call.await() }.assert().isNull()
        }

    @Test
    fun `a child that wrapped the timeout's cancellation before the block returned should leave it timed out`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val call = scope.async(start = CoroutineStart.UNDISPATCHED) {
                watch.run(slot) {
                    val wrapping = child(CoroutineStart.UNDISPATCHED) { wrapsItsCancellation() }
                    // The timeout does not end the block, which returns once its child has failed.
                    withContext(NonCancellable) { wrapping.join() }
                    "returned"
                }
            }
            advance(TIMEOUT)
            watch.sweep(listOf(slot))
            withTimeout(WITHIN) { call.await() }.assert().isNull()
        }

    @Test
    fun `a coroutine a child launched on the attempt's context should be waited for as the child is`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val release = CompletableDeferred<Unit>()
            val launched = CompletableDeferred<Unit>()
            val call = scope.async(start = CoroutineStart.UNDISPATCHED) {
                watch.run(slot) {
                    val attempt = CoroutineScope(currentCoroutineContext())
                    child {
                        release.await()
                        // Launched as the attempt waits for this child, which ends before it does.
                        attempt.launch(start = CoroutineStart.UNDISPATCHED) { wrapsItsCancellation() }
                        launched.complete(Unit)
                    }
                    "returned"
                }
            }
            release.complete(Unit)
            withTimeout(WITHIN) { launched.await() }
            slot.running.assert().isTrue()

            advance(TIMEOUT)
            watch.sweep(listOf(slot))
            withTimeout(WITHIN) { call.await() }.assert().isNull()
        }

    @Test
    fun `a child still ending after its own cancellation should be waited for, and timed out`(): Unit = runBlocking {
        val slot = AttemptSlot()
        val release = CompletableDeferred<Unit>()
        val call = scope.async(start = CoroutineStart.UNDISPATCHED) {
            watch.run(slot) {
                child(CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        withContext(NonCancellable) { release.await() }
                        throw Refused("it failed as it cleaned up")
                    }
                }.cancel()
                "returned"
            }
        }
        // The child is no longer active, but it runs: the timeout comes first, then its failure.
        advance(TIMEOUT)
        watch.sweep(listOf(slot))
        release.complete(Unit)
        withTimeout(WITHIN) { call.await() }.assert().isNull()
    }

    @Test
    fun `a child that ends with a cancellation of its own should not fail its attempt`(): Unit = runBlocking {
        val ended = AtomicInteger()
        val result = withTimeout(WITHIN) {
            watch.run(AttemptSlot()) {
                child {
                    try {
                        withTimeout(1.milliseconds) { awaitCancellation() }
                    } finally {
                        ended.incrementAndGet()
                    }
                }
                "returned"
            }
        }
        // Kotlin's rule, which the page on failures states: the attempt has its result, once the child ended.
        result.assert().isEqualTo("returned")
        ended.get().assert().isEqualTo(1)
    }

    @Test
    fun `an unstarted lazy child should not be started by waiting for children, and should time out`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val created = CompletableDeferred<Unit>()
            val ran = AtomicInteger()
            val call = scope.async {
                watch.run(slot) {
                    CoroutineScope(currentCoroutineContext()).async(start = CoroutineStart.LAZY) {
                        ran.incrementAndGet()
                    }
                    created.complete(Unit)
                    "returned"
                }
            }
            withTimeout(WITHIN) { created.await() }
            // Give the attempt a moment to reach awaitChildren; the lazy child must remain unstarted.
            delay(20.milliseconds)
            ran.get().assert().isEqualTo(0)
            call.isActive.assert().isTrue()
            advance(TIMEOUT)
            watch.sweep(listOf(slot))
            withTimeout(WITHIN) { call.await() }.assert().isNull()
            ran.get().assert().isEqualTo(0)
        }

    @Test
    fun `an attempt that meets another's timeout should fail with it, not pass for timed out itself`(): Unit =
        runBlocking {
            val slot = AttemptSlot()
            val shared = CompletableDeferred<Deferred<Unit>>()
            val other = scope.async {
                watch.run<Unit>(slot) {
                    shared.complete(CoroutineScope(currentCoroutineContext()).async { awaitCancellation() })
                    awaitCancellation()
                }
            }
            val awaited = withTimeout(WITHIN) { shared.await() }
            advance(TIMEOUT)
            // Only the other's: the attempt below runs in a slot of its own, which nothing sweeps.
            watch.sweep(listOf(slot))
            thrownBy { awaited.await() }.assert().isInstanceOf(TimedOutAttempt::class.java)
            withTimeout(WITHIN) { other.await() }.assert().isNull()
        }

    @Test
    fun `a decision's slot should time out at its own bound, and never when it has none`(): Unit = runBlocking {
        val bounded = DecideSlot(TIMEOUT) { now.get() }
        val unbounded = DecideSlot(kotlin.time.Duration.INFINITE)
        bounded.bounded.assert().isTrue()
        unbounded.bounded.assert().isFalse()
        val entered = CompletableDeferred<Unit>()
        val call = scope.async {
            AttemptWatch.watched<Unit>(bounded, bounded.nanos) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(WITHIN) { entered.await() }
        advance(TIMEOUT - 1.milliseconds)
        bounded.sweep()
        call.isActive.assert().isTrue()
        advance(1.milliseconds)
        bounded.sweep()
        withTimeout(WITHIN) { call.await() }.assert().isNull()
        // No bound: a sweep at any time ends nothing.
        unbounded.sweep(Long.MAX_VALUE)
        listOf(kotlin.time.Duration.ZERO, (-1).seconds).forEach {
            runCatching { DecideSlot(it) }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `a failure thrown while its job is still active should be what it ended with`() {
        val active = Job()
        val refused = Refused("still active")
        failureOf(active, refused).assert().isSameAs(refused)
        active.complete()
    }

    @Test
    fun `an attempt a lane already stopped runs should end with the lane's cancellation`(): Unit = runBlocking {
        val stopped = CancellationException("The lane stopped.")
        val slot = AttemptSlot()
        val ran = AtomicInteger()
        val thrown = AtomicReference<Throwable>()
        // The lane is cancelled as it calls run, which starts the attempt all the same: nothing suspends before it.
        val lane = scope.launch {
            currentCoroutineContext().cancel(stopped)
            thrown.set(runCatching { watch.run(slot) { ran.incrementAndGet() } }.exceptionOrNull())
        }
        withTimeout(WITHIN) { lane.join() }
        ran.get().assert().isEqualTo(1)
        thrown.get().assert().isSameAs(stopped)
        slot.running.assert().isFalse()
    }

    @Test
    fun `the sweep period should be a tenth of the timeout, at least a tenth of a second`() {
        AttemptWatch.periodOf(10.seconds).assert().isEqualTo(1.seconds)
        AttemptWatch.periodOf(5.minutes).assert().isEqualTo(30.seconds)
        AttemptWatch.periodOf(1.seconds).assert().isEqualTo(100.milliseconds)
        AttemptWatch.periodOf(50.milliseconds).assert().isEqualTo(100.milliseconds)
    }

    /** Moves the watch's clock by [by]. */
    private fun advance(by: kotlin.time.Duration) {
        now.addAndGet(by.inWholeNanoseconds)
    }

    private companion object {
        /** Where the watch's clock starts: a monotonic clock may read anything, negative values included. */
        const val START = -1_000_000_000L

        val TIMEOUT = 10.seconds

        /** How long a row waits in real time for what its gates already released. */
        val WITHIN = 5.seconds
    }
}
