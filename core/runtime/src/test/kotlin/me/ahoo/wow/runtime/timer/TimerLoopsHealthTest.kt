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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.LoopsHealth
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The timers' reads, writes and parks each name themselves in the node's `loops` health while a store that may answer its
 * probe keeps failing them, and no longer once they work or the node owns no partition.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The failures are measured on the test scheduler's virtual time.
class TimerLoopsHealthTest : TimerRunnerFixtures() {
    private fun TestScope.fatals() = NodeFatals("node-1", nanos = { testScheduler.currentTime * NANOS_PER_MILLI })

    /** The loops the node's health names, all of them degraded. */
    private fun NodeFatals.failing(): List<String> = LoopsHealth.of(this, OPTIONS).components.map {
        it.status.assert().isEqualTo(HealthStatus.DEGRADED)
        it.name
    }

    @Test
    fun `reads of the timers due that keep failing should be named, until one works`(): Unit = runTimerTest {
        val fatals = fatals()
        val timers = FlakyTimers(store).also { it.readsDown = true }
        runner(timers = timers, loop = loop(fatals = fatals)).startPartition(0)
        advanceRounds(3)
        // They fail, and not for long yet.
        fatals.failingLoops.map { it.name }.assert().containsExactly(READS)
        fatals.failing().assert().isEmpty()

        awaitUntil { fatals.failing() == listOf(READS) }

        timers.readsDown = false
        advanceRounds(2)
        fatals.failing().assert().isEmpty()
        fatals.failingLoops.assert().isEmpty()
    }

    @Test
    fun `claims that keep failing should be named, until one works, and its timer is sent`(): Unit = runTimerTest {
        val fatals = fatals()
        val timers = FlakyTimers(store).also { it.writesDown = true }
        store.put(timer("pay"))
        runner(timers = timers, loop = loop(fatals = fatals)).startPartition(0)

        awaitUntil { fatals.failing() == listOf(WRITES) }
        fired.assert().isEmpty()

        timers.writesDown = false
        awaitUntil { status("pay").status == TimerStatus.FIRED }
        fatals.failing().assert().isEmpty()
        fatals.failingLoops.assert().isEmpty()
    }

    @Test
    fun `parks whose ledger entry keeps failing should be named, until one is recorded`(): Unit = runTimerTest {
        val fatals = fatals()
        val failing = FlakyLedger(ledger).also { it.down = true }
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay"))
        TimerRunner(SHOP, store, failing, firer, loop(maxAttempts = 1, fatals = fatals), RuntimeFailures.DEFAULT)
            .also { runners += it }
            .startPartition(0)

        // Each attempt parks the timer, which the ledger refuses, and is made again after the backoff.
        awaitUntil {
            clock.advance(1.minutes)
            fatals.failing() == listOf(PARKS)
        }
        val parked = SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION)
        ledger.parked(parked, order("o-1")).assert().isNull()

        failing.down = false
        awaitUntil {
            clock.advance(1.minutes)
            status("pay").status == TimerStatus.PARKED
        }
        ledger.parked(parked, order("o-1")).assert().isNotNull()
        fatals.failing().assert().isEmpty()
    }

    @Test
    fun `a runner whose last partition is handed off should name nothing, for the next owner tells how they go`(): Unit =
        runTimerTest {
            val fatals = fatals()
            val timers = FlakyTimers(store).also {
                it.readsDown = true
                it.writesDown = true
            }
            val runner = runner(timers = timers, loop = loop(fatals = fatals))
            runner.startPartition(0)
            runner.startPartition(1)
            awaitUntil { fatals.failing() == listOf(READS) }

            runner.stopPartition(0)
            // It still sends the timers of the other partition.
            fatals.failing().assert().containsExactly(READS)
            runner.stopPartition(1)

            fatals.failing().assert().isEmpty()
            // Idle loop suspends without polling while no runner owns a partition (#11354).
            val polled = loops.single().rounds
            testScheduler.advanceTimeBy(loops.single().options.pollInterval * 3)
            testScheduler.runCurrent()
            loops.single().rounds.assert().isEqualTo(polled)
            fatals.failingLoops.assert().isEmpty()
        }

    @Test
    fun `stopping the last partition should clear failing reads even when flush throws a store cancellation (#10056)`():
        Unit = runTimerTest {
        val fatals = fatals()
        val timers = FlakyTimers(store)
        var cancelSettle = false
        val cancelling = object : TimerStore by timers {
            override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                if (cancelSettle) throw CancellationException("store write timed out")
                return timers.settle(changes)
            }
        }
        val runner = runner(timers = cancelling, loop = loop(fatals = fatals))
        runner.startPartition(0)
        timers.readsDown = true
        awaitUntil { fatals.failing() == listOf(READS) }

        // Queue a pending flush change and make settle throw a store CancellationException while stopping partition 0.
        val sample = timer("pay")
        val part = checkNotNull(runner.partOf(0))
        runner.settle(part, sample, sample.copyWith(status = TimerStatus.FIRED))
        cancelSettle = true
        assertThrows<CancellationException> { runner.stopPartition(0) }

        fatals.failing().assert().isEmpty()
        fatals.failingLoops.assert().isEmpty()
    }

    @Test
    fun `runner stop should stop remaining partitions, unregister, and rethrow store cancellation at the end`(): Unit =
        runTimerTest {
            val timers = FlakyTimers(store)
            var cancelSettle = false
            val cancelling = object : TimerStore by timers {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (cancelSettle) throw CancellationException("store write timed out during stop")
                    return timers.settle(changes)
                }
            }
            val loop = loop()
            val runner = runner(timers = cancelling, loop = loop)
            runner.startPartition(0)
            runner.startPartition(1)
            val sample = timer("pay")
            val part = checkNotNull(runner.partOf(0))
            runner.settle(part, sample, sample.copyWith(status = TimerStatus.FIRED))
            cancelSettle = true
            loop.isRegistered(runner).assert().isTrue()

            assertThrows<CancellationException> { runner.stop() }
            runner.partitions.assert().isEmpty()
            runner.hasPartitions().assert().isFalse()
            loop.isRegistered(runner).assert().isFalse()
        }

    @Test
    fun `runner stop should unregister and throw its caller's cancellation when cancelled mid-stop`(): Unit =
        runTimerTest {
            var hang = false
            val hanging = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    if (hang) awaitCancellation()
                    return store.settle(changes)
                }
            }
            val loop = loop()
            val runner = runner(timers = hanging, loop = loop)
            runner.startPartition(0)
            runner.startPartition(1)
            val sample = timer("pay")
            val part = checkNotNull(runner.partOf(0))
            runner.settle(part, sample, sample.copyWith(status = TimerStatus.FIRED))
            hang = true

            // Undispatched: the stop writes the outcome itself, and hangs at it, before the loop runs a round.
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { runner.stop() }
            stopping.isActive.assert().isTrue()
            loop.isRegistered(runner).assert().isTrue()
            stopping.cancel()

            assertThrows<CancellationException> { stopping.await() }
            loop.isRegistered(runner).assert().isFalse()
            // It ended at once, the partition after the one it was stopping left alone.
            runner.partitions.assert().containsExactly(1)
        }

    @Test
    fun `runner stop should suppress a later partition's store cancellation in the first one it rethrows`(): Unit =
        runTimerTest {
            var writes = 0
            var settleLater: () -> Unit = {}
            val cancelling = object : TimerStore by store {
                override suspend fun settle(changes: List<TimerChange>): List<Boolean> {
                    writes++
                    // While partition 0 stops, a timer of partition 1 settles: its stop has an outcome to write too.
                    if (writes == 1) settleLater()
                    throw CancellationException("store write $writes timed out during stop")
                }
            }
            val runner = runner(timers = cancelling, loop = loop())
            runner.startPartition(0)
            runner.startPartition(1)
            val first = checkNotNull(runner.partOf(0))
            val second = checkNotNull(runner.partOf(1))
            val pay = timer("pay")
            val later = timer("later", partition = 1)
            settleLater = { runner.settle(second, later, later.copyWith(status = TimerStatus.FIRED)) }
            runner.settle(first, pay, pay.copyWith(status = TimerStatus.FIRED))

            val thrown = assertThrows<CancellationException> { runner.stop() }

            thrown.message.assert().isEqualTo("store write 1 timed out during stop")
            thrown.suppressed.map { it.message }.assert().containsExactly("store write 2 timed out during stop")
            runner.partitions.assert().isEmpty()
        }

    /** [ledger], whose writes fail while [down]. */
    private class FlakyLedger(private val ledger: FailureLedger) : FailureLedger by ledger {
        @Volatile
        var down = false

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            if (down) throw StorageUnavailableException("The ledger cannot be written.")
            return ledger.replace(before, after)
        }
    }

    private companion object {
        const val READS = "timer/timers/reads of $SHOP"
        const val WRITES = "timer/timers/writes of $SHOP"
        const val PARKS = "timer/timers/parks of $SHOP"
        const val NANOS_PER_MILLI = 1_000_000L

        /** Ten polls of the loop. */
        val OPTIONS = HealthOptions(storeDownAfter = 50.milliseconds)
    }
}
