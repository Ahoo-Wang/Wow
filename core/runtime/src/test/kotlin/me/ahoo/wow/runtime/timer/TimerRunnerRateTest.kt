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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The rate a partition's timers are sent at: one query a round, a backlog drained at the rate, a slow send's timers
 * kept in the wheel, and the backoff of a send that failed or was refused counted from its end.
 */
class TimerRunnerRateTest : TimerRunnerFixtures() {
    @Test
    fun `one loop reads each store once a round, for every partition it owns, and survives a failed read`() =
        runTimerTest {
            val reads = CopyOnWriteArrayList<Set<Int>>()
            var failing = true
            val counting = object : TimerStore by store {
                override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> {
                    reads += partitions
                    if (failing) {
                        failing = false
                        throw IllegalStateException("The store is unreachable.")
                    }
                    return store.due(partitions, until, perPartition)
                }
            }
            val other = InMemoryTimerStore()
            val otherReads = CopyOnWriteArrayList<Set<Int>>()
            val counted = object : TimerStore by other {
                override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> {
                    otherReads += partitions
                    return other.due(partitions, until, perPartition)
                }
            }
            val loop = loop()
            val first = runner(timers = counting, loop = loop)
            val second = runner(timers = counted, loop = loop)
            (0 until 4).forEach { first.startPartition(it) }
            second.startPartition(2)
            store.put(timer("pay", partition = 3))
            other.put(timer("remind", partition = 2))
            awaitUntil { status("pay").status == TimerStatus.FIRED }
            awaitUntil { other.find(order("o-1"), "remind")?.status == TimerStatus.FIRED }
            val rounds = loop.rounds
            rounds.assert().isGreaterThan(1)
            // Never more than one read of a store per round, each of all the partitions it owns there.
            reads.size.toLong().assert().isLessThanOrEqualTo(rounds)
            reads.last().assert().containsExactlyInAnyOrder(0, 1, 2, 3)
            otherReads.size.toLong().assert().isLessThanOrEqualTo(rounds)
            otherReads.last().assert().containsExactly(2)
        }

    @Test
    fun `a backlog of overdue timers drains at the partition's rate`() = runTimerTest {
        val backlog = (1..BACKLOG).map { timer("due-$it") }
        backlog.forEach { store.put(it) }
        clock.advance(10.minutes)
        runner(loop = loop(maxFireRate = RATE)).startPartition(0)
        awaitUntil { fired.size == BACKLOG }
        val spanMillis = (firedAt.max() - firedAt.min()) / 1_000_000
        // BACKLOG firings at RATE a second take exactly (BACKLOG - 1) / RATE seconds on virtual time.
        spanMillis.assert().isGreaterThanOrEqualTo(((BACKLOG - 1) * 1_000 / RATE).toLong())
        awaitUntil { backlog.all { status(it.key).status == TimerStatus.FIRED } }
    }

    @Test
    fun `a slow send keeps the partition's timers in its wheel, and they start at the rate once it ends`() =
        runTimerTest {
            val gate = CompletableDeferred<Unit>().also { gates["due-1"] = it }
            (1..BACKLOG).forEach { store.put(timer("due-$it")) }
            val runner = runner(loop = loop(maxFireRate = RATE, parallelism = 1))
            runner.startPartition(0)
            awaitUntil { fired.size == 1 }
            // Longer than the rate's allowance for every other timer: none of them leaves the wheel meanwhile.
            delay(((BACKLOG * 1_000) / RATE).toLong())
            fired.size.assert().isEqualTo(1)
            runner.loaded(0).assert().isEqualTo(BACKLOG - 1)
            gate.complete(Unit)
            awaitUntil { fired.size == BACKLOG }
            // Each send after the slow one starts at the rate, not at once.
            firedAt.drop(1).zipWithNext { earlier, later -> (later - earlier) / 1_000_000 }
                .assert().allMatch { it >= (1_000 / RATE).toLong() }
        }

    @Test
    fun `a failed send is due again its backoff after it failed, however long it took`() = runTimerTest {
        answers["pay"] = IllegalStateException("down")
        takes["pay"] = 5.seconds
        val started = clock.millis()
        store.put(timer("pay"))
        runner().startPartition(0)
        awaitUntil { status("pay").attempts == 1 }
        status("pay").dueAt.assert().isEqualTo(started + 5_000 + 1_000)
        advanceRounds(3)
        fired.size.assert().isEqualTo(1)
    }

    @Test
    fun `a busy target's refusal of a slow send is sent again the first backoff after the refusal`() = runTimerTest {
        answers["pay"] = CommandBusyException(order("o-1"), "pay", "The node already has 1 commands in flight.")
        takes["pay"] = 5.seconds
        val started = clock.millis()
        store.put(timer("pay"))
        runner().startPartition(0)
        awaitUntil { fired.size == 1 && status("pay").status == TimerStatus.PENDING }
        status("pay").dueAt.assert().isEqualTo(started + 5_000 + 1_000)
        status("pay").attempts.assert().isEqualTo(0)
    }

    @Test
    fun `an expired slot clears any prior busy refusal counter for the next slot`() = runTimerTest {
        answers["tick"] = CommandBusyException(order("o-1"), "tick", "busy")
        val firstDue = ((clock.millis() / 60_000) + 1) * 60_000
        clock.advance((firstDue - clock.millis()).milliseconds)
        store.put(
            timer("tick").copyWith(
                rule = ScheduleRule.Cron("0 * * * * *", "UTC", Misfire.CATCH_UP),
                dueAt = firstDue,
                slotDueAt = firstDue,
            ),
        )
        runner(loop = loop(expiresAfter = 30.seconds, maxBusyRetries = 1)).startPartition(0)
        // First refusal uses the sole busy retry (attempts stays 0, dueAt moves +1s).
        awaitUntil { fired.size == 1 && status("tick").status == TimerStatus.PENDING }
        status("tick").attempts.assert().isEqualTo(0)
        // Jump past expiresAfter while still before the next minute's slot so the retried slot expires and waits.
        clock.advance(45.seconds)
        awaitUntil { status("tick").outcome == TimerOutcomes.EXPIRED }
        status("tick").dueAt.assert().isEqualTo(firstDue + 60_000)
        // Advance to the next scheduled slot and hit another busy refusal: busy counter was cleared, so attempts stays 0.
        clock.advance(15.seconds)
        awaitUntil { fired.size == 2 && status("tick").outcome != TimerOutcomes.EXPIRED }
        status("tick").attempts.assert().isEqualTo(0)
    }

    @Test
    fun `a maxFireRate above 1000 per second preserves sub-millisecond spacing`() = runTimerTest {
        val runner = runner(loop = loop(maxFireRate = 2_000.0))
        runner.startPartition(0)
        runner.load(listOf(timer("a"), timer("b")))
        val wait = runner.dispatch(clock.millis())
        wait.assert().isEqualTo(500.microseconds)
    }
}
