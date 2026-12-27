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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.HandlerTimeoutException
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.FailureClass
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The pause of one subscription's partition (decision D243), driven step by step on a clock the test moves. */
class PartitionPauseTest {
    private val clock = MovableClock()
    private val failure = IllegalStateException("downstream 503")

    private fun pause(options: SystemicFailureOptions = SystemicFailureOptions(initialBackoff = 1.milliseconds)) =
        PartitionPause(testGroup("group"), "projection", 0, options, clock)

    @Test
    fun `a running partition admits every attempt and charges each aggregate its own failures`(): Unit = runBlocking {
        val pause = pause()
        pause.admit(never).assert().isFalse()
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("x"), FailureClass.UNRECOVERABLE, failure, probing = false).assert().isFalse()
        pause.isPaused.assert().isFalse()
        pause.state.assert().isNull()
        pause.awaitRunning()
    }

    @Test
    fun `a systemic failure pauses at once and the first success resumes`() {
        val pause = pause()
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
        pause.state!!.assert().satisfies({
            it.since.assert().isEqualTo(clock.millis())
            // The failure as a parked aggregate records it, never its message, which stays in the node's log.
            it.reason.assert().startsWith("a systemic failure: java.lang.IllegalStateException")
                .doesNotContain("downstream 503")
            // What the health details show: the class, without the message.
            it.failure.assert().isEqualTo("java.lang.IllegalStateException")
        })
        // Any failure while paused is the partition's, an unrecoverable one too.
        pause.failed(cart("y"), FailureClass.UNRECOVERABLE, failure, probing = true).assert().isTrue()
        pause.succeeded(cart("y"))
        pause.isPaused.assert().isFalse()
        pause.succeeded(cart("y"))
    }

    @Test
    fun `different aggregates failing within the window pause, the same one or older failures do not`() {
        val pause = pause()
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("y"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        clock.advance(11.seconds.inWholeMilliseconds)
        // x and y failed more than the window ago.
        pause.failed(cart("z"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("w"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        // A success in between forgets them too.
        pause.succeeded(cart("v"))
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("y"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("z"), FailureClass.RECOVERABLE, failure, probing = false).assert().isTrue()
        pause.state!!.reason.assert().startsWith("3 aggregates failed within 10s, the last (")
    }

    @Test
    fun `a handler's timeouts on different aggregates pause nothing, a store's timeouts do`() {
        val pause = pause()
        listOf("x", "y", "z", "w").forEach {
            val timedOut = HandlerTimeoutException("projection", cart(it), 1, 5.minutes)
            pause.failed(cart(it), FailureClass.RECOVERABLE, timedOut, probing = false).assert().isFalse()
        }
        pause.isPaused.assert().isFalse()
        val storeTimedOut = StorageTimeoutException(java.time.Duration.ofSeconds(30))
        pause.failed(cart("x"), FailureClass.RECOVERABLE, storeTimedOut, probing = false).assert().isFalse()
        pause.failed(cart("y"), FailureClass.RECOVERABLE, storeTimedOut, probing = false).assert().isFalse()
        pause.failed(cart("z"), FailureClass.RECOVERABLE, storeTimedOut, probing = false).assert().isTrue()
    }

    @Test
    fun `undecodable entries on different aggregates never pause the partition or count as failed probes`() {
        val pause = pause()
        listOf("x", "y", "z", "w").forEach {
            val undecodable = UndecodableEntryException(IllegalArgumentException("Envelope format 2"))
            pause.failed(cart(it), FailureClass.RECOVERABLE, undecodable, probing = false).assert().isFalse()
        }
        pause.isPaused.assert().isFalse()
        // While paused for a real systemic outage, an undecodable entry is charged to its aggregate alone.
        pause.failed(cart("a"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
        val undecodable = UndecodableEntryException(IllegalArgumentException("Unknown envelope kind future"))
        pause.failed(cart("b"), FailureClass.RECOVERABLE, undecodable, probing = true).assert().isFalse()
        pause.isPaused.assert().isTrue()
    }

    @Test
    fun `incomplete-history problem answers on different aggregates never pause the partition or count as failed probes`() {
        val pause = pause()
        listOf("x", "y", "z", "w").forEach {
            val incomplete = WowProblemException(
                FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
                500,
                RetryAdvice.NONE,
                null,
                "The history of shop.cart/t/$it is incomplete: version 2 is missing.",
            )
            pause.failed(cart(it), FailureClass.RECOVERABLE, incomplete, probing = false).assert().isFalse()
        }
        pause.isPaused.assert().isFalse()
        pause.failed(cart("a"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
        val incomplete = WowProblemException(
            FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
            500,
            RetryAdvice.NONE,
            null,
            "The history of shop.cart/t/b is incomplete: version 2 is missing.",
        )
        pause.failed(cart("b"), FailureClass.RECOVERABLE, incomplete, probing = true).assert().isFalse()
        pause.isPaused.assert().isTrue()
    }

    @Test
    fun `a handler's timeout between store timeouts neither counts nor clears the count`() {
        val pause = pause()
        val storeTimedOut = StorageTimeoutException(java.time.Duration.ofSeconds(30))
        pause.failed(cart("x"), FailureClass.RECOVERABLE, storeTimedOut, probing = false).assert().isFalse()
        pause.failed(cart("y"), FailureClass.RECOVERABLE, storeTimedOut, probing = false).assert().isFalse()
        val timedOut = HandlerTimeoutException("projection", cart("z"), 1, 5.minutes)
        pause.failed(cart("z"), FailureClass.RECOVERABLE, timedOut, probing = false).assert().isFalse()
        // x and y still count: the third different aggregate a store's timeout fails pauses.
        pause.failed(cart("w"), FailureClass.RECOVERABLE, storeTimedOut, probing = false).assert().isTrue()
    }

    @Test
    fun `an aggregate's own failure while paused should be charged to it and be no failed probe`() {
        LoggedEvents.of<PartitionPause>().use { logged ->
            val pause = pause()
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            val timedOut = HandlerTimeoutException("projection", cart("z"), 1, 5.minutes)
            // The hung aggregate's probe is its own failure: charged, and the pause stays.
            pause.failed(cart("z"), FailureClass.RECOVERABLE, timedOut, probing = true).assert().isFalse()
            pause.isPaused.assert().isTrue()
            pause.failed(cart("y"), FailureClass.SYSTEMIC, failure, probing = true).assert().isTrue()
            pause.succeeded(cart("y"))
            // One failed probe, y's: z's was no probe of the partition's.
            logged.messages.single { "resumes partition" in it }.assert().contains("(1 failed probes)")
        }
    }

    @Test
    fun `an aggregate's own failure while paused should neither end the pause nor hold it`() {
        val pause = pause(SLOW_PROBES)
        listOf("x", "y", "z").forEach { pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false) }
        val timedOut = HandlerTimeoutException("projection", cart("w"), 1, 5.minutes)
        clock.advance(BOUND - 1)
        pause.failed(cart("w"), FailureClass.RECOVERABLE, timedOut, probing = true).assert().isFalse()
        clock.advance(1)
        // Past the bound, the own failure does not end the pause: it is the aggregate's, not the partition's.
        pause.failed(cart("w"), FailureClass.RECOVERABLE, timedOut, probing = true).assert().isFalse()
        pause.isPaused.assert().isTrue()
        // Nor did it hold it: the bound runs from the pause, so the next failure of the partition's ends it.
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = true).assert().isFalse()
        pause.isPaused.assert().isFalse()
    }

    @Test
    fun `no failing aggregates pause when the count is off`() {
        val pause = pause(SystemicFailureOptions(failingAggregates = 0))
        listOf("x", "y", "z", "w").forEach {
            pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        }
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
    }

    @Test
    fun `a pause with no systemic failure runs out, charging each failure until a success`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<ObservedEvent>()
        val pause = PartitionPause(testGroup("group"), "projection", 0, SLOW_PROBES, clock, recording(events))
        listOf("x", "y").forEach {
            pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        }
        pause.failed(cart("z"), FailureClass.RECOVERABLE, failure, probing = false).assert().isTrue()
        val writer = async { pause.awaitRunning() }
        val waiting = async { pause.admit(never) }
        clock.advance(BOUND - 1)
        // Neither an unrecoverable failure nor backpressure holds it: only a systemic one does.
        pause.failed(cart("x"), FailureClass.UNRECOVERABLE, failure, probing = false).assert().isTrue()
        pause.failed(cart("y"), FailureClass.BACKPRESSURE, failure, probing = false).assert().isTrue()
        repeat(WAITS) { yield() }
        writer.isCompleted.assert().isFalse()
        clock.advance(1)
        // The bound passed: this failure is x's own, and the partition runs.
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.isPaused.assert().isFalse()
        withTimeout(10.seconds) { writer.await() }
        withTimeout(10.seconds) { waiting.await() }.assert().isFalse()
        events.map { it.javaClass.simpleName }.assert().containsExactly("PartitionPaused", "PartitionResumed")
        // No count pauses it until a success: each failure is its aggregate's, an unrecoverable one parks.
        listOf("x", "y", "z", "w").forEach {
            pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        }
        pause.failed(cart("u"), FailureClass.UNRECOVERABLE, failure, probing = false).assert().isFalse()
        pause.isPaused.assert().isFalse()
        // A success counts them again.
        pause.succeeded(cart("v"))
        listOf("x", "y").forEach {
            pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        }
        pause.failed(cart("z"), FailureClass.RECOVERABLE, failure, probing = false).assert().isTrue()
    }

    @Test
    fun `a systemic failure after a pause ran out pauses again`() {
        val pause = pause(SLOW_PROBES)
        listOf("x", "y", "z").forEach { pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false) }
        clock.advance(BOUND)
        pause.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
        pause.state!!.reason.assert().startsWith("a systemic failure")
    }

    @Test
    fun `a pause lasts while its failures are systemic, and runs out the bound after the last one`() {
        // Begun on a systemic failure, or on failing aggregates: the same.
        val outage = pause(SLOW_PROBES).also {
            it.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
        }
        val inferred = pause(SLOW_PROBES).also { pause ->
            listOf("x", "y", "z").forEach { pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false) }
        }
        listOf(outage, inferred).forEach { pause ->
            repeat(10) {
                clock.advance(BOUND)
                pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            }
            // The outage ended, a defect is left: the bound runs from the last systemic failure.
            clock.advance(BOUND - 1)
            pause.failed(cart("y"), FailureClass.RECOVERABLE, failure, probing = false).assert().isTrue()
            clock.advance(1)
            pause.failed(cart("y"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
            pause.isPaused.assert().isFalse()
        }
    }

    @Test
    fun `a paused partition lets one probe at a time, and a resume releases the waiting ones`(): Unit = runBlocking {
        val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 2.milliseconds))
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
        val probing = checkNotNull(pause.admit(never))
        probing.assert().isTrue()
        val waiting = async { pause.admit(never) }
        val writer = async { pause.awaitRunning() }
        repeat(WAITS) { yield() }
        waiting.isCompleted.assert().isFalse()
        writer.isCompleted.assert().isFalse()
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing).assert().isTrue()
        pause.succeeded(cart("x"))
        pause.release(probing)
        // The waiting one finds the partition running: it attempts, not probes.
        waiting.await().assert().isFalse()
        writer.await()
        pause.release(false)
    }

    @Test
    fun `a wait for the probe's turn ends when the partition resumes without waiting for the probe to be released`():
        Unit = runBlocking {
        val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
        val probing = checkNotNull(pause.admit(never))
        probing.assert().isTrue()
        val firstWaiting = async { pause.admit(never) }
        val secondWaiting = async { pause.admit(never) }
        repeat(WAITS) { yield() }
        firstWaiting.isCompleted.assert().isFalse()
        secondWaiting.isCompleted.assert().isFalse()

        // An earlier attempt succeeds and resumes the partition while the probe holder is still running.
        pause.succeeded(cart("other"))
        withTimeout(10.seconds) { firstWaiting.await() }.assert().isFalse()
        withTimeout(10.seconds) { secondWaiting.await() }.assert().isFalse()

        // Once the probe holder finally finishes, a later pause can still grant its probe cleanly.
        pause.release(probing)
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
        withTimeout(10.seconds) { pause.admit(never) }.assert().isTrue()
        pause.release(true)
    }

    @Test
    fun `a wait for the probe's turn passes a handed-over turn on when resume and re-pause race with release`():
        Unit = runBlocking {
        val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
        val firstProbe = checkNotNull(pause.admit(never))
        firstProbe.assert().isTrue()
        val waitingFirstPause = async(start = CoroutineStart.UNDISPATCHED) { pause.admit(never) }

        // Pause 1 resumes, Pause 2 starts before the waiter runs, and a new waiter queues for Pause 2.
        pause.succeeded(cart("other"))
        pause.failed(cart("y"), FailureClass.SYSTEMIC, failure, probing = false)
        val waitingSecondPause = async(start = CoroutineStart.UNDISPATCHED) { pause.admit(never) }
        // Releasing Pause 1's probe hands the turn to waitingFirstPause, which must pass it on to waitingSecondPause
        // and respect Pause 2 instead of stampeding past the gate.
        pause.release(firstProbe)
        withTimeout(10.seconds) { waitingSecondPause.await() }.assert().isTrue()
        waitingFirstPause.isCompleted.assert().isFalse()
        pause.release(true)
        withTimeout(10.seconds) { waitingFirstPause.await() }.assert().isTrue()
        pause.release(true)
    }

    @Test
    fun `a wait for the probe's turn returns stopped when stop completes before or on entry while paused`(): Unit =
        runBlocking {
            val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
            val probing = checkNotNull(pause.admit(never))
            val stop = CompletableDeferred<Unit>()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { pause.admit(stop) }
            stop.complete(Unit)
            pause.succeeded(cart("other"))
            withTimeout(10.seconds) { waiting.await() }.assert().isNull()
            pause.release(probing)
            // A call arriving after stop is already completed while paused returns null and leaves the probe free.
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
            pause.admit(stop).assert().isNull()
            withTimeout(10.seconds) { pause.admit(never) }.assert().isTrue()
            pause.release(true)
        }

    @Test
    fun `a caller waiting in backoff re-enters a new pause when resume and re-pause happen together`(): Unit =
        runBlocking {
            val pause = pause(SLOW_PROBES)
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { pause.admit(never) }
            // Pause 1 resumes while waiting is in its backoff, and Pause 2 starts before it proceeds.
            pause.succeeded(cart("x"))
            pause.failed(cart("y"), FailureClass.SYSTEMIC, failure, probing = false)
            repeat(WAITS) { yield() }
            waiting.isCompleted.assert().isFalse()
            pause.succeeded(cart("y"))
            withTimeout(10.seconds) { waiting.await() }.assert().isFalse()
        }

    @Test
    fun `a waiter that takes the turn just before the pause ends returns false and frees the probe`(): Unit =
        runBlocking {
            val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
            val firstProbe = checkNotNull(pause.admit(never))
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { pause.admit(never) }
            // Release completes the queued turn first (selecting TAKEN), then succeeded clears pause before waiter runs.
            pause.release(firstProbe)
            pause.succeeded(cart("x"))
            withTimeout(10.seconds) { waiter.await() }.assert().isFalse()
            // The probe freed by waiter's finally block must be available for a subsequent pause.
            pause.failed(cart("y"), FailureClass.SYSTEMIC, failure, probing = false)
            withTimeout(10.seconds) { pause.admit(never) }.assert().isTrue()
            pause.release(true)
        }

    @Test
    fun `a wait for the probe's turn ends when the pause runs out or preparation succeeds while the probe is held`():
        Unit = runBlocking {
        val inferred = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
        listOf("x", "y", "z").forEach { inferred.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false) }
        val inferredProbe = checkNotNull(inferred.admit(never))
        val waitingInferred = async { inferred.admit(never) }
        repeat(WAITS) { yield() }
        clock.advance(BOUND)
        inferred.failed(cart("x"), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
        withTimeout(10.seconds) { waitingInferred.await() }.assert().isFalse()
        inferred.release(inferredProbe)

        val preparing = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
        preparing.failedPreparation(failure)
        val prepProbe = checkNotNull(preparing.admit(never))
        val waitingPrep = async { preparing.admit(never) }
        repeat(WAITS) { yield() }
        preparing.prepared()
        withTimeout(10.seconds) { waitingPrep.await() }.assert().isFalse()
        preparing.release(prepProbe)
    }

    @Test
    fun `a wait for the probe's turn ends with the stop, and a turn handed over as it stops is passed on`(): Unit =
        runBlocking {
            // Certain as every test here: one thread, coroutines in start order, the probe held before the others
            // wait, in the order they started.
            val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
            val probing = checkNotNull(pause.admit(never))
            val first = CompletableDeferred<Unit>()
            val second = CompletableDeferred<Unit>()
            val stopped = async { pause.admit(first) }
            val handed = async { pause.admit(second) }
            val next = async { pause.admit(never) }
            repeat(WAITS) { yield() }
            // The first wait ends with its stop while the probe is still held.
            first.complete(Unit)
            withTimeout(10.seconds) { stopped.await() }.assert().isNull()
            // The second's stop and the probe's release come together: the turn handed to it is passed on.
            second.complete(Unit)
            pause.release(probing)
            withTimeout(10.seconds) { handed.await() }.assert().isNull()
            withTimeout(10.seconds) { next.await() }.assert().isTrue()
            pause.release(true)
        }

    @Test
    fun `a cancelled wait for the probe's turn leaves it to the next`(): Unit = runBlocking {
        // Certain as every test here: one thread, coroutines in start order, the probe held before the others wait.
        val pause = pause(SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds))
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
        val probing = checkNotNull(pause.admit(never))
        val cancelled = async { pause.admit(never) }
        val next = async { pause.admit(never) }
        repeat(WAITS) { yield() }
        cancelled.cancelAndJoin()
        pause.release(probing)
        withTimeout(10.seconds) { next.await() }.assert().isTrue()
        pause.release(true)
    }

    @Test
    fun `a wait out the probe's backoff ends with the stop and gives the probe back`(): Unit = runBlocking {
        // What makes it certain: UNDISPATCHED enters the backoff wait synchronously before stop completes, so only
        // stop ends the wait while holding the probe; the subsequent admit(never) while still paused can return true
        // only if stopped gave the probe back in its finally block.
        val pause = pause(SystemicFailureOptions(initialBackoff = 150.milliseconds, maxBackoff = 150.milliseconds))
        pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false)
        val stop = CompletableDeferred<Unit>()
        val stopped = async(start = CoroutineStart.UNDISPATCHED) { pause.admit(stop) }
        stop.complete(Unit)
        withTimeout(10.seconds) { stopped.await() }.assert().isNull()
        // Still paused: the next caller takes the probe and returns true after its backoff, proving no leak.
        withTimeout(10.seconds) { pause.admit(never) }.assert().isTrue()
        pause.release(true)
    }

    @Test
    fun `a wait for the partition to run ends the pause at its bound when no aggregate is left to meet the outage`(): Unit =
        runBlocking {
            val events = CopyOnWriteArrayList<ObservedEvent>()
            val pause = PartitionPause(testGroup("group"), "projection", 0, QUICK_RECHECKS, clock, recording(events))
            pause.failed(cart("h"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            pause.failed(cart("h"), FailureClass.RECOVERABLE, timedOut("h"), probing = true).assert().isFalse()
            val waits = List(2) { async { pause.awaitRunning() } }
            clock.advance(BOUND - 1)
            delay(RECHECKED)
            waits.none { it.isCompleted }.assert().isTrue()
            pause.isPaused.assert().isTrue()
            clock.advance(1)
            withTimeout(10.seconds) { waits.awaitAll() }
            pause.isPaused.assert().isFalse()
            // Both waits saw the bound pass, and one resumed the partition.
            events.map { it.javaClass.simpleName }.assert().containsExactly("PartitionPaused", "PartitionResumed")
            (events.last() as ObservedEvent.PartitionResumed).pausedMillis.assert().isEqualTo(BOUND)
            // As after a pause a failure ran out: no count pauses it until a success, a systemic failure still does.
            listOf("x", "y", "z").forEach {
                pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false).assert().isFalse()
            }
            pause.isPaused.assert().isFalse()
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
        }

    @Test
    fun `a wait for the partition to run holds past the bound while an aggregate that met the outage is to try again`(): Unit =
        runBlocking {
            val pause = pause(QUICK_RECHECKS)
            pause.failed(cart("x"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            pause.failed(cart("y"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            pause.failed(cart("x"), FailureClass.RECOVERABLE, timedOut("x"), probing = true).assert().isFalse()
            val waiting = async { pause.awaitRunning() }
            clock.advance(10 * BOUND)
            delay(RECHECKED)
            // y's last failure was systemic: its next attempt, however long it runs, may find the outage still there.
            waiting.isCompleted.assert().isFalse()
            pause.isPaused.assert().isTrue()
            // It fails on its own instead: nobody is left to meet the outage, and the bound is long past.
            pause.failed(cart("y"), FailureClass.RECOVERABLE, timedOut("y"), probing = true).assert().isFalse()
            withTimeout(10.seconds) { waiting.await() }
            pause.isPaused.assert().isFalse()
        }

    @Test
    fun `a wait for the partition to run ends at the bound by itself, not at the probes' longest backoff`(): Unit =
        runBlocking {
            // What makes it certain: nothing but the wait's own time ends the pause, on the system's clock, and the
            // longest backoff is a minute, past the test's bound of 10 s.
            val options = SystemicFailureOptions(
                initialBackoff = 1.minutes,
                maxBackoff = 1.minutes,
                maxInferredPause = 50.milliseconds,
            )
            val pause = PartitionPause(testGroup("group"), "projection", 0, options, Clock.systemUTC())
            pause.failed(cart("h"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            pause.failed(cart("h"), FailureClass.RECOVERABLE, timedOut("h"), probing = true).assert().isFalse()
            withTimeout(10.seconds) { pause.awaitRunning() }
            pause.isPaused.assert().isFalse()
        }

    @Test
    fun `a wait for the partition to run holds past the bound until a sink's preparation succeeds`(): Unit = runBlocking {
        // No aggregate stands behind a preparation that fails: it is tried again until it succeeds, however long.
        val begun = pause(QUICK_RECHECKS).also { it.failedPreparation(failure) }
        // The same in a pause an operator's retry of a parked aggregate began, and then left out of attempts.
        val joined = pause(QUICK_RECHECKS).also {
            it.failed(cart("h"), FailureClass.SYSTEMIC, failure, probing = false).assert().isTrue()
            it.failedPreparation(failure)
            it.failed(cart("h"), FailureClass.RECOVERABLE, timedOut("h"), probing = true).assert().isFalse()
        }
        listOf(begun, joined).forEach { pause ->
            val waiting = async { pause.awaitRunning() }
            clock.advance(10 * BOUND)
            delay(RECHECKED)
            waiting.isCompleted.assert().isFalse()
            pause.isPaused.assert().isTrue()
            pause.prepared()
            withTimeout(10.seconds) { waiting.await() }
            pause.isPaused.assert().isFalse()
        }
    }

    @Test
    fun `the options check their bounds and compare by value`() {
        assertThrows<IllegalArgumentException> { SystemicFailureOptions(failingAggregates = 1) }
        assertThrows<IllegalArgumentException> { SystemicFailureOptions(window = 0.seconds) }
        assertThrows<IllegalArgumentException> { SystemicFailureOptions(initialBackoff = 0.seconds) }
        assertThrows<IllegalArgumentException> {
            SystemicFailureOptions(initialBackoff = 2.seconds, maxBackoff = 1.seconds)
        }
        assertThrows<IllegalArgumentException> { SystemicFailureOptions(maxInferredPause = 0.seconds) }
        assertThrows<IllegalArgumentException> { SystemicFailureOptions(maxInferredPause = Duration.INFINITE) }
        val options = SystemicFailureOptions()
        options.assert().isEqualTo(SystemicFailureOptions()).isNotEqualTo(SystemicFailureOptions(failingAggregates = 4))
            .isNotEqualTo(SystemicFailureOptions(maxInferredPause = 2.minutes))
        options.hashCode().assert().isEqualTo(SystemicFailureOptions().hashCode())
        options.toString().assert().isEqualTo(
            "SystemicFailureOptions(failingAggregates=3, window=10s, initialBackoff=1s, maxBackoff=30s, " +
                "maxInferredPause=1m)"
        )
        options.backoff(1).assert().isEqualTo(1.seconds)
        options.backoff(10).assert().isEqualTo(30.seconds)
        SubscriptionOptions().copyWith(systemic = SystemicFailureOptions(failingAggregates = 0)).systemic
            .failingAggregates.assert().isZero()
    }

    @Test
    fun `soloResumes counts only another aggregate ending a systemic pause (#10337)`() {
        val pause = pause()
        pause.soloResumes.assert().isEqualTo(0L)

        // Sink preparation pause ended by prepared() never increments soloResumes.
        pause.failedPreparation(failure)
        pause.prepared()
        pause.soloResumes.assert().isEqualTo(0L)

        // Inferred pause (recoverable failures only) ended by another aggregate never increments soloResumes.
        listOf("a", "b", "c").forEach { pause.failed(cart(it), FailureClass.RECOVERABLE, failure, probing = false) }
        pause.isPaused.assert().isTrue()
        pause.succeeded(cart("h"))
        pause.soloResumes.assert().isEqualTo(0L)

        // Systemic pause ended by the failing systemic aggregate itself does not increment soloResumes.
        pause.failed(cart("a"), FailureClass.SYSTEMIC, failure, probing = false)
        pause.succeeded(cart("a"))
        pause.soloResumes.assert().isEqualTo(0L)

        // Systemic pause ended by another aggregate increments soloResumes (for 1 or 3+ systemic aggregates alike).
        pause.failed(cart("a"), FailureClass.SYSTEMIC, failure, probing = false)
        pause.succeeded(cart("h"))
        pause.soloResumes.assert().isEqualTo(1L)

        listOf("a", "b", "c").forEach { pause.failed(cart(it), FailureClass.SYSTEMIC, failure, probing = false) }
        pause.succeeded(cart("h"))
        pause.soloResumes.assert().isEqualTo(2L)
    }

    @Test
    fun `leaveOutage lets awaitRunning end the pause once no other aggregate holds it (#10337)`(): Unit = runBlocking {
        val pause = pause(QUICK_RECHECKS)
        pause.failed(cart("a"), FailureClass.SYSTEMIC, failure, probing = false)
        pause.failed(cart("b"), FailureClass.SYSTEMIC, failure, probing = false)
        clock.advance(BOUND)

        // Removing a while b still holds the outage keeps awaitRunning suspended.
        pause.leaveOutage(cart("a"))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { pause.awaitRunning() }
        delay(RECHECKED)
        waiting.isCompleted.assert().isFalse()

        // Removing b too clears outage so awaitRunning ends the pause past its bound.
        pause.leaveOutage(cart("b"))
        withTimeout(2.seconds) { waiting.await() }
        pause.isPaused.assert().isFalse()
    }

    private class MovableClock(private var now: Long = 1_000_000L) : Clock() {
        fun advance(millis: Long) {
            now += millis
        }

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?): Clock = this
    }

    /** Tells [events] what the pause observed. */
    private fun recording(events: MutableList<ObservedEvent>) = object : Observer {
        override fun observed(event: ObservedEvent) {
            events += event
        }
    }

    /** A handler's timeout: [id]'s own failure, which neither ends a pause nor holds it. */
    private fun timedOut(id: String) = HandlerTimeoutException("projection", cart(id), 1, 5.minutes)

    /** A stop that never comes. */
    private val never = CompletableDeferred<Unit>()

    private companion object {
        const val WAITS = 20

        /** Probes a minute apart: a test calls [PartitionPause.failed] itself. */
        val SLOW_PROBES = SystemicFailureOptions(initialBackoff = 1.minutes, maxBackoff = 1.minutes)

        /** A wait for the partition to run asks for the bound again at least every 5 ms, as the test moves its clock. */
        val QUICK_RECHECKS = SystemicFailureOptions(initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds)

        /** Several of [QUICK_RECHECKS]' longest waits. */
        val RECHECKED = 50.milliseconds

        /** The default bound, in milliseconds. */
        val BOUND = SystemicFailureOptions().maxInferredPause.inWholeMilliseconds
    }
}
