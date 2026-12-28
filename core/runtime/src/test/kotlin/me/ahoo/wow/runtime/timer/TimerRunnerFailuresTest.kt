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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.text
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a send that fails does to its timer: a busy target as backpressure, an error or a cancellation as a failed
 * attempt, a fatal error as the node's, and a stack overflow as neither, inside the sending or outside it.
 */
class TimerRunnerFailuresTest : TimerRunnerFixtures() {
    @Test
    fun `a busy target is backpressure, sent again without spending an attempt`(): Unit = runTimerTest {
        // Review R2.1-1: the node's in-flight bound never parks a timer.
        answers["pay"] = CommandBusyException(order("o-1"), "pay", "The node already has 1 commands in flight.")
        store.put(timer("pay"))
        runner().startPartition(0)
        repeat(5) { round ->
            awaitUntil { fired.size == round + 1 && status("pay").status == TimerStatus.PENDING }
            status("pay").attempts.assert().isEqualTo(0)
            status("pay").dueAt.assert().isEqualTo(clock.millis() + 1_000)
            clock.advance(1.seconds)
        }
        ledger.parked(SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION), order("o-1")).assert().isNull()
        answers.remove("pay")
        awaitUntil { status("pay").status == TimerStatus.FIRED }
        status("pay").attempts.assert().isEqualTo(1)
    }

    @Test
    fun `a target that stays busy spends an attempt after each run of busy retries, and parks the timer`(): Unit =
        runTimerTest {
            answers["pay"] = CommandBusyException(order("o-1"), "pay", "The node already has 1 commands in flight.")
            store.put(timer("pay"))
            runner(loop = loop(maxAttempts = 3, maxBusyRetries = 2)).startPartition(0)
            // Two busy retries, then the third refusal spends an attempt; twice more, and the third attempt parks it.
            listOf(0, 0, 1, 1, 1, 2, 2, 2).forEachIndexed { round, attempts ->
                awaitUntil { fired.size == round + 1 && status("pay").status == TimerStatus.PENDING }
                status("pay").attempts.assert().isEqualTo(attempts)
                clock.advance(2.seconds)
            }
            awaitUntil { status("pay").status == TimerStatus.PARKED }
            fired.size.assert().isEqualTo(9)
            status("pay").attempts.assert().isEqualTo(3)
            awaitUntil { ledger.parked(SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION), order("o-1")) != null }
        }

    data class Amount(val amount: Int)

    @Test
    fun `a failed send a describer knows is logged by its reason, retried and parked, and another with its message`():
        Unit = runTimerTest {
        val secret = "SECRETTIMER1"
        answers["pay"] = runCatching { WowJson.mapper.readValue("""{"amount":"$secret"}""", Amount::class.java) }
            .exceptionOrNull()!!
        answers["remind"] = ArithmeticException("the carrier is closed")
        store.put(timer("pay"))
        store.put(timer("remind"))
        LoggedEvents.of<TimerRunner>().use { logged ->
            runner(loop = loop(maxAttempts = 2)).startPartition(0)
            awaitUntil { status("pay").attempts == 1 && status("remind").attempts == 1 }
            clock.advance(1.seconds)
            awaitUntil { status("pay").status == TimerStatus.PARKED && status("remind").status == TimerStatus.PARKED }
            logged.text().assert()
                .contains("(attempt 1)", "parking it under", "cannot read 'amount'", "the carrier is closed")
                .doesNotContain(secret)
        }
    }

    @Test
    fun `an error or a cancellation the sending throws itself is a failed attempt, retried`(): Unit = runTimerTest {
        // Finding A1-12: neither may leave the timer stuck as being sent.
        answers["pay"] = NoClassDefFoundError("shop/CancelOrder")
        answers["remind"] = CancellationException("the target's own timeout")
        store.put(timer("pay"))
        store.put(timer("remind"))
        runner().startPartition(0)
        awaitUntil { status("pay").attempts == 1 && status("remind").attempts == 1 }
        status("pay").status.assert().isEqualTo(TimerStatus.PENDING)
        status("pay").outcome.assert().isEqualTo("java.lang.NoClassDefFoundError")
        status("remind").status.assert().isEqualTo(TimerStatus.PENDING)
        answers.clear()
        clock.advance(1.seconds)
        awaitUntil { status("pay").status == TimerStatus.FIRED && status("remind").status == TimerStatus.FIRED }
    }

    @Test
    fun `a fatal error is the node's, its timer sent again by the partition's next owner, never here`(): Unit =
        runTimerTest {
            // X-80: nothing retries it in this process; the claim lapses for the next owner.
            val fatals = NodeFatals("node-1")
            answers["pay"] = OutOfMemoryError("not really")
            store.put(timer("pay"))
            val runner = runner(loop = loop(fatals = fatals))
            runner.startPartition(0)
            awaitUntil { fired.size == 1 && fatals.isFatal }
            fatals.first!!.component.assert().isEqualTo(Component.TIMER)
            fatals.first!!.name.assert().isEqualTo(SHOP)
            fatals.first!!.partition.assert().isEqualTo(0)
            status("pay").status.assert().isEqualTo(TimerStatus.FIRING)
            answers.clear()
            clock.advance(CLAIM)
            // Three rounds, not two: a send dispatched in a round runs in its own coroutine, which records it
            // maybe after the next round starts.
            advanceRounds(3)
            fired.size.assert().isEqualTo(1)
            ledger.parked(SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION), order("o-1")).assert().isNull()
            // Handed off: the partition's next owner sends it once the claim lapsed.
            runner.stopPartition(0)
            runner(loop = loop()).startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.FIRED }
            fired.size.assert().isEqualTo(2)
        }

    @Test
    fun `a describer that throws an error should describe nothing, the failed send retried, never left firing`(): Unit =
        runTimerTest {
            val fatals = NodeFatals("node-1")
            answers["pay"] = ArithmeticException("the send failed")
            store.put(timer("pay"))
            val describer = FailureDescriber { throw NotImplementedError("TODO") }
            val describing = RuntimeFailures.of(describers = listOf(describer))
            runner(loop = loop(fatals = fatals), classification = describing).startPartition(0)
            awaitUntil { fired.size == 1 }
            advanceRounds(3)
            status("pay").status.assert().isEqualTo(TimerStatus.PENDING)
            status("pay").attempts.assert().isEqualTo(1)
            status("pay").outcome.assert().isEqualTo("java.lang.ArithmeticException")
            fatals.isFatal.assert().isFalse()
        }

    @Test
    fun `a stack overflow the sending throws is a failed attempt, retried, never the node's`(): Unit = runTimerTest {
        val fatals = NodeFatals("node-1")
        answers["pay"] = StackOverflowError()
        store.put(timer("pay"))
        runner(loop = loop(fatals = fatals)).startPartition(0)
        awaitUntil { status("pay").attempts == 1 }
        status("pay").status.assert().isEqualTo(TimerStatus.PENDING)
        status("pay").outcome.assert().startsWith(StackOverflowError::class.java.name)
        answers.clear()
        clock.advance(1.seconds)
        awaitUntil { status("pay").status == TimerStatus.FIRED }
        fatals.isFatal.assert().isFalse()
    }

    @Test
    fun `a stack overflow outside the sending leaves the timer to the next load, never the node's`(): Unit =
        runTimerTest {
            val fatals = NodeFatals("node-1")
            val overflowing = AtomicBoolean(true)
            val claiming = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (overflowing.compareAndSet(true, false)) throw StackOverflowError()
                    return store.settle(changes)
                }
            }
            store.put(timer("pay"))
            runner(timers = claiming, loop = loop(fatals = fatals)).startPartition(0)
            awaitUntil { status("pay").status == TimerStatus.FIRED }
            fired.assert().containsExactly(timer("pay").id)
            fatals.isFatal.assert().isFalse()
        }

    @Test
    fun `a cancelled flush during partition stop releases sending markers of other owned partitions`(): Unit =
        runTimerTest {
            val pauseNextPoll = AtomicBoolean(false)
            val pollPaused = CompletableDeferred<Unit>()
            val resumePoll = CompletableDeferred<Unit>()
            val blockOutcomeSettle = AtomicBoolean(false)
            val flushEntered = CompletableDeferred<Unit>()
            val stalling = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, limit: Int): List<Timer> {
                    if (pauseNextPoll.compareAndSet(true, false)) {
                        pollPaused.complete(Unit)
                        resumePoll.await()
                    }
                    return store.due(partitions, until, limit)
                }

                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.any { it.next.status != TimerStatus.FIRING } &&
                        blockOutcomeSettle.compareAndSet(true, false)
                    ) {
                        flushEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                    return store.settle(changes)
                }
            }
            store.put(timer("pay", partition = 1))
            gates["pay"] = CompletableDeferred()
            val runner = runner(timers = stalling)
            runner.startPartition(0)
            runner.startPartition(1)
            awaitUntil { fired.size == 1 && status("pay").status == TimerStatus.FIRING }
            pauseNextPoll.set(true)
            awaitUntil { pollPaused.isCompleted }
            gates.remove("pay")!!.complete(Unit)
            testScheduler.runCurrent()
            blockOutcomeSettle.set(true)
            val stopping = launch { runner.stopPartition(0) }
            awaitUntil { flushEntered.isCompleted }
            stopping.cancelAndJoin()
            resumePoll.complete(Unit)
            clock.advance(CLAIM)
            awaitUntil { status("pay").status == TimerStatus.FIRED }
            fired.size.assert().isEqualTo(2)
        }

    @Test
    fun `stop should stop later partitions and unregister when a flush throws a store cancellation (#10056)`(): Unit =
        runTimerTest {
            val pauseNextPoll = AtomicBoolean(false)
            val pollPaused = CompletableDeferred<Unit>()
            val resumePoll = CompletableDeferred<Unit>()
            val cancelFirstOutcomeFlush = AtomicBoolean(false)
            val stalling = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, limit: Int): List<Timer> {
                    if (pauseNextPoll.compareAndSet(true, false)) {
                        pollPaused.complete(Unit)
                        resumePoll.await()
                    }
                    return store.due(partitions, until, limit)
                }

                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.any { it.next.status != TimerStatus.FIRING } &&
                        cancelFirstOutcomeFlush.compareAndSet(true, false)
                    ) {
                        throw CancellationException("store flush timed out")
                    }
                    return store.settle(changes)
                }
            }
            store.put(timer("pay", partition = 0))
            store.put(timer("later", dueIn = 5.seconds, partition = 1))
            gates["pay"] = CompletableDeferred()
            val runner = runner(timers = stalling)
            runner.startPartition(0)
            runner.startPartition(1)
            awaitUntil { fired.size == 1 && status("pay").status == TimerStatus.FIRING }
            pauseNextPoll.set(true)
            awaitUntil { pollPaused.isCompleted }
            gates.remove("pay")!!.complete(Unit)
            testScheduler.runCurrent()
            cancelFirstOutcomeFlush.set(true)

            // Thrown once all of it has stopped, for the ownership to report.
            assertThrows<CancellationException> { runner.stop() }

            runner.partitions.assert().isEmpty()
            resumePoll.complete(Unit)
            clock.advance(10.seconds)
            testScheduler.advanceTimeBy(100.milliseconds)
            testScheduler.runCurrent()
            fired.assert().containsExactly(timer("pay", partition = 0).id)
        }

    @Test
    fun `stop should end on the caller's own cancellation without stopping later partitions (#10056)`(): Unit =
        runTimerTest {
            val pauseNextPoll = AtomicBoolean(false)
            val pollPaused = CompletableDeferred<Unit>()
            val resumePoll = CompletableDeferred<Unit>()
            val blockOutcomeFlush = AtomicBoolean(false)
            val flushEntered = CompletableDeferred<Unit>()
            val stalling = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, limit: Int): List<Timer> {
                    if (pauseNextPoll.compareAndSet(true, false)) {
                        pollPaused.complete(Unit)
                        resumePoll.await()
                    }
                    return store.due(partitions, until, limit)
                }

                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (changes.any { it.next.status != TimerStatus.FIRING } &&
                        blockOutcomeFlush.compareAndSet(true, false)
                    ) {
                        flushEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                    return store.settle(changes)
                }
            }
            store.put(timer("pay", partition = 0))
            gates["pay"] = CompletableDeferred()
            val runner = runner(timers = stalling)
            runner.startPartition(0)
            runner.startPartition(1)
            awaitUntil { fired.size == 1 && status("pay").status == TimerStatus.FIRING }
            pauseNextPoll.set(true)
            awaitUntil { pollPaused.isCompleted }
            gates.remove("pay")!!.complete(Unit)
            testScheduler.runCurrent()
            blockOutcomeFlush.set(true)

            val stopping = async { runner.stop() }
            awaitUntil { flushEntered.isCompleted }
            stopping.cancel()
            assertThrows<CancellationException> { stopping.await() }
            runner.partitions.assert().containsExactly(1)

            resumePoll.complete(Unit)
            runner.stop()
        }
}
