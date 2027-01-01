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
import kotlinx.coroutines.async
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How long the oldest timer due on a runner has waited to be sent ([overdue]): what a store that fails its claims, or a
 * target that does not answer, makes grow, and what a timer the application lets expire does not.
 */
class OverdueTimersTest : TimerRunnerFixtures() {
    private val timers = FlakyTimers(store)

    /** The timer of [key] on [rule], whose first slot is due [due]. */
    private fun recurring(key: String, rule: ScheduleRule.Cron, due: Long): Timer = Timer(
        id = "${order("o-1")}#$key@1",
        owner = order("o-1"),
        key = key,
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = due,
        target = order("o-1"),
        commandType = "shop.order.CancelOrder",
        body = """{"reason":"unpaid"}""",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private fun moveTo(time: Long) {
        clock.advance((time - clock.millis()).milliseconds)
    }

    @Test
    fun `a runner that owns no partition should tell nothing, before the first and after the last`(): Unit =
        runTimerTest {
            store.put(timer("pay"))
            timers.writesDown = true
            val runner = runner(timers = timers)
            runner.overdue().assert().isNull()

            runner.startPartition(0)
            // Before the first due-timer read completes, do not report a confident 0.
            runner.overdue().assert().isNull()
            advanceRounds(2)
            clock.advance(30.seconds)
            runner.overdue().assert().isEqualTo(30.seconds)

            runner.stopPartition(0)
            runner.overdue().assert().isNull()
        }

    @Test
    fun `a due timer the store does not let be claimed should grow overdue, until it is sent`(): Unit = runTimerTest {
        timers.writesDown = true
        store.put(timer("pay"))
        store.put(timer("remind", dueIn = 20.seconds))
        val runner = runner(timers = timers)
        runner.startPartition(0)
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(Duration.ZERO)

        // The oldest of them, in each round, whether a claim of it is under way or failed.
        repeat(3) { round ->
            clock.advance(30.seconds)
            advanceRounds(2)
            runner.overdue().assert().isEqualTo(30.seconds * (round + 1))
        }

        timers.writesDown = false
        awaitUntil { status("pay").status == TimerStatus.FIRED && status("remind").status == TimerStatus.FIRED }
        awaitUntil { runner.overdue() == Duration.ZERO }
        fired.size.assert().isEqualTo(2)
    }

    @Test
    fun `a timer whose target does not answer should grow overdue, until it does`(): Unit = runTimerTest {
        gates["pay"] = CompletableDeferred()
        store.put(timer("pay"))
        val runner = runner(timers = timers)
        runner.startPartition(0)
        awaitUntil { fired.size == 1 }

        clock.advance(40.seconds)
        advanceRounds(3)
        runner.overdue().assert().isEqualTo(40.seconds)

        gates.getValue("pay").complete(Unit)
        awaitUntil { runner.overdue() == Duration.ZERO }
        fired.size.assert().isEqualTo(1)
    }

    @Test
    fun `a due timer whose sends keep failing should grow overdue across retry backoffs, even past the lookahead`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay"))
        val runner = runner(timers = timers, loop = loop(maxAttempts = 5))
        runner.startPartition(0)
        // Attempt 1 fails immediately: backoff is 1s (within 1s lookahead).
        awaitUntil { status("pay").attempts == 1 }
        clock.advance(500.milliseconds)
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(500.milliseconds)

        // Attempt 2 fails after 1s: backoff is 2s (exceeds the 1s lookahead, so store.due omits it until near dueAt).
        clock.advance(600.milliseconds)
        awaitUntil { status("pay").attempts == 2 }
        advanceRounds(3)
        runner.overdue().assert().isEqualTo(1100.milliseconds)

        // Halfway through the 2s backoff (> lookahead), the gauge still grows from slotDueAt without dipping to 0.
        clock.advance(900.milliseconds)
        advanceRounds(3)
        runner.overdue().assert().isEqualTo(2.seconds)

        // Once the target recovers and the retry fires, overdue drops back to zero.
        answers.remove("pay")
        clock.advance(2.seconds)
        awaitUntil { status("pay").status == TimerStatus.FIRED }
        awaitUntil { runner.overdue() == Duration.ZERO }
    }

    @Test
    fun `a retrying timer cancelled while its backoff is past the lookahead should stop counting as overdue`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay"))
        val runner = runner(timers = timers, loop = loop(maxAttempts = 5))
        runner.startPartition(0)
        awaitUntil { status("pay").attempts == 1 }
        clock.advance(1.seconds)
        awaitUntil { status("pay").attempts == 2 }
        // In 2s backoff (> 1s lookahead): still overdue.
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(1.seconds)

        // Cancelled while outside the lookahead: immediately drops back to zero.
        store.cancel(order("o-1"), "pay", version = 2)
        runner.cancelled(order("o-1"), "pay")
        runner.overdue().assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `rescheduling a retrying timer for a later slot should drop the replaced version from overdue`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay"))
        val runner = runner(timers = timers, loop = loop(maxAttempts = 5))
        runner.startPartition(0)
        awaitUntil { status("pay").attempts == 1 }
        clock.advance(1.seconds)
        awaitUntil { status("pay").attempts == 2 }
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(1.seconds)

        // ScheduleSet writes a new version due tomorrow and offers it (without calling cancelled).
        val tomorrow = clock.millis() + 10.minutes.inWholeMilliseconds
        val rescheduled = Timer(
            id = "${order("o-1")}#pay@2",
            owner = order("o-1"),
            key = "pay",
            version = 2,
            partition = 0,
            rule = ScheduleRule.At(tomorrow),
            dueAt = tomorrow,
            target = order("o-1"),
            commandType = "shop.order.CancelOrder",
            body = """{"reason":"unpaid"}""",
            sourceRequestId = "req-1",
            sourceAppendId = "append-1",
        )
        store.put(rescheduled)
        runner.offer(rescheduled)
        runner.overdue().assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `truncation should be checked per partition so multi-partition load still evicts finished retrying timers`():
        Unit = runTimerTest {
        // batch = 2: 1 future timer in partition 0 and 1 in partition 1 => 2 total (>= batch) but neither partition is full.
        val smallBatchLoop = TimerLoop(
            TimerOptions(
                pollInterval = 5.milliseconds,
                lookahead = 1.seconds,
                batch = 2,
                retry = me.ahoo.wow.runtime.subscription.RetryPolicy(
                    maxAttempts = 5,
                    initialBackoff = 1.seconds,
                    maxBackoff = 1.minutes,
                ),
            ),
            clock,
            context = loopContext,
            timeSource = loopTimeSource,
        ).also { loops += it }
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay", partition = 0))
        val runner = runner(timers = timers, loop = smallBatchLoop)
        runner.startPartition(0)
        runner.startPartition(1)
        awaitUntil { status("pay").attempts == 1 }
        clock.advance(1.seconds)
        awaitUntil { status("pay").attempts == 2 }
        // pay is in 2s backoff (dueAt = now + 2s, > 1s lookahead).
        advanceRounds(2, smallBatchLoop)
        runner.overdue().assert().isEqualTo(1.seconds)

        // Another node fires/cancels pay in the store while 2 other due-soon timers exist across partitions 0 and 1.
        store.cancel(order("o-1"), "pay", version = 2)
        store.put(timer("other-0", dueIn = 1800.milliseconds, partition = 0))
        store.put(timer("other-1", dueIn = 1800.milliseconds, partition = 1))

        // Advance so pay's old dueAt (now + 2s) is inside the 1s lookahead: partition 0 returns 1 timer (< batch 2),
        // so pay is evicted even though total across partitions is 2 (>= batch 2).
        clock.advance(1500.milliseconds)
        advanceRounds(2, smallBatchLoop)
        runner.overdue().assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `a failed operator fireNow during a backoff past the lookahead should keep overdue positive and growing`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay"))
        val runner = runner(timers = timers, loop = loop(maxAttempts = 5))
        runner.startPartition(0)
        awaitUntil { status("pay").attempts == 1 }
        clock.advance(1.seconds)
        awaitUntil { status("pay").attempts == 2 }
        // In 2s backoff (> 1s lookahead): overdue is 1s.
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(1.seconds)

        // Operator invokes fireNow while target still throws; putBack restores the retrying timer atomically.
        val result = runner.fireNow(order("o-1"), "pay")
        result.status.assert().isEqualTo(me.ahoo.wow.runtime.node.TriggerStatus.FAILED)
        clock.advance(500.milliseconds)
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(1500.milliseconds)
    }

    @Test
    fun `a recurring cron timer advanced by another node during long backoff should evict retrying and keep firing`():
        Unit = runTimerTest {
        val cron = ScheduleRule.Cron("0/5 * * * * *")
        val firstDue = ScheduleSlots.firstDue(cron, clock.millis())
        moveTo(firstDue)
        answers["tick"] = IllegalStateException("The target refuses it.")
        store.put(recurring("tick", cron, firstDue))
        val runner = runner(timers = timers, loop = loop(maxAttempts = 8))
        runner.startPartition(0)
        // Drive backoff to 8s (> 5s cron interval, > 1s lookahead): dueAt = firstDue + 1s + 2s + 4s + 8s = firstDue + 15s.
        awaitUntil { status("tick").attempts == 1 }
        clock.advance(1.seconds)
        awaitUntil { status("tick").attempts == 2 }
        clock.advance(2.seconds)
        awaitUntil { status("tick").attempts == 3 }
        clock.advance(4.seconds)
        awaitUntil { status("tick").attempts == 4 }
        // Held in retrying with dueAt = now + 8s (firstDue + 15s); latest coalesced slot was firstDue + 5s (2s overdue).
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(2.seconds)

        // Another node fires the timer after target recovers, advancing to next slot (firstDue + 10s < firstDue + 15s).
        answers.remove("tick")
        val current = status("tick")
        val advanced = checkNotNull(ScheduleSlots.afterFired(current, clock.millis()))
        store.settle(listOf(me.ahoo.wow.spi.timer.TimerChange(current, advanced))).single().assert().isTrue()

        // Advance to the new slot's due time (before the old 8s retry time): owner must evict retrying and fire it!
        moveTo(advanced.dueAt)
        awaitUntil { status("tick").slot > advanced.slot }
        runner.overdue().assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `another node's lapsed claim during long backoff should still be taken over and fired by the owner`():
        Unit = runTimerTest {
        answers["pay"] = IllegalStateException("The target refuses it.")
        store.put(timer("pay"))
        val runner = runner(timers = timers, loop = loop(maxAttempts = 8))
        runner.startPartition(0)
        awaitUntil { status("pay").attempts == 1 }
        clock.advance(1.seconds)
        awaitUntil { status("pay").attempts == 2 }
        clock.advance(2.seconds)
        awaitUntil { status("pay").attempts == 3 }
        // Held in retrying with 4s backoff (> 1s lookahead, > 2s claim TTL).
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(3.seconds)

        // Non-owner node claims pay (FIRING, deadline = now + 2s < old retry dueAt = now + 4s) and crashes.
        val current = status("pay")
        val lapsed = current.copyWith(
            status = TimerStatus.FIRING,
            dueAt = clock.millis() + CLAIM.inWholeMilliseconds,
        )
        store.settle(listOf(me.ahoo.wow.spi.timer.TimerChange(current, lapsed))).single().assert().isTrue()

        // Target recovers and the claim lapses at +2s (before +4s retry): owner must take over and fire it!
        answers.remove("pay")
        clock.advance(CLAIM)
        awaitUntil { status("pay").status == TimerStatus.FIRED }
        awaitUntil { runner.overdue() == Duration.ZERO }
    }

    @Test
    fun `a failed fireNow whose putBack write fails should still recover via lapsed claim and fire`(): Unit =
        runTimerTest {
            answers["pay"] = IllegalStateException("The target refuses it.")
            store.put(timer("pay"))
            val runner = runner(timers = timers, loop = loop(maxAttempts = 8))
            runner.startPartition(0)
            awaitUntil { status("pay").attempts == 1 }
            clock.advance(1.seconds)
            awaitUntil { status("pay").attempts == 2 }
            clock.advance(2.seconds)
            awaitUntil { status("pay").attempts == 3 }
            // In 4s backoff (> 1s lookahead, > 2s claim TTL).
            advanceRounds(2)
            runner.overdue().assert().isEqualTo(3.seconds)

            // Operator calls fireNow: claim wins, send fails, then putBack write fails (store stays FIRING until +2s).
            gates["pay"] = CompletableDeferred()
            val failingFire = async { runner.fireNow(order("o-1"), "pay") }
            awaitUntil { status("pay").status == TimerStatus.FIRING }
            timers.writesDown = true
            gates.remove("pay")!!.complete(Unit)
            val result = failingFire.await()
            result.status.assert().isEqualTo(me.ahoo.wow.runtime.node.TriggerStatus.FAILED)

            // Store and target recover; at claim TTL (+2s < +4s backoff) the owner takes over the lapsed FIRING row.
            timers.writesDown = false
            answers.remove("pay")
            clock.advance(CLAIM)
            awaitUntil { status("pay").status == TimerStatus.FIRED }
            awaitUntil { runner.overdue() == Duration.ZERO }
        }

    @Test
    fun `a failed fireNow whose timer was cancelled while in flight should not re-add it to retrying`(): Unit =
        runTimerTest {
            answers["pay"] = IllegalStateException("The target refuses it.")
            store.put(timer("pay"))
            val runner = runner(timers = timers, loop = loop(maxAttempts = 5))
            runner.startPartition(0)
            awaitUntil { status("pay").attempts == 1 }
            clock.advance(1.seconds)
            awaitUntil { status("pay").attempts == 2 }
            advanceRounds(2)
            runner.overdue().assert().isEqualTo(1.seconds)

            // Operator invokes fireNow; while target is in flight, the timer is cancelled in the store.
            gates["pay"] = CompletableDeferred()
            val failingFire = async { runner.fireNow(order("o-1"), "pay") }
            awaitUntil { status("pay").status == TimerStatus.FIRING }
            store.cancel(order("o-1"), "pay", version = 2)
            gates.remove("pay")!!.complete(Unit)
            failingFire.await().status.assert().isEqualTo(me.ahoo.wow.runtime.node.TriggerStatus.FAILED)

            // putBack's settle returned false: retrying must NOT be re-populated with the cancelled timer.
            runner.overdue().assert().isEqualTo(Duration.ZERO)
        }

    @Test
    fun `while due-timer reads keep failing with nothing known due, overdue should omit 0 until reads recover`():
        Unit = runTimerTest {
        timers.readsDown = true
        gates["pay"] = CompletableDeferred()
        store.put(timer("pay"))
        val runner = runner(timers = timers)
        runner.startPartition(0)
        advanceRounds(3)
        runner.overdue().assert().isNull()

        // Once reads succeed, the overdue timer that piled up while reads failed is reported immediately.
        clock.advance(25.seconds)
        timers.readsDown = false
        awaitUntil { fired.size == 1 }
        runner.overdue().assert().isEqualTo(25.seconds)

        // If reads fail again while that timer is still in flight, overdue keeps growing; once it finishes firing and
        // nothing else is known due while reads fail, overdue omits 0 again.
        timers.readsDown = true
        clock.advance(5.seconds)
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(30.seconds)

        gates.getValue("pay").complete(Unit)
        awaitUntil { status("pay").status == TimerStatus.FIRED }
        advanceRounds(2)
        runner.overdue().assert().isNull()

        timers.readsDown = false
        advanceRounds(2)
        runner.overdue().assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `a timer the application lets expire should be left out, and the next one that has not expired told`(): Unit =
        runTimerTest {
            timers.writesDown = true
            store.put(timer("pay"))
            store.put(timer("remind", dueIn = 6.seconds))
            val runner = runner(expiresAfter = 10.seconds, timers = timers)
            runner.startPartition(0)
            clock.advance(10.seconds)
            advanceRounds(2)
            // Not a millisecond too late: its send would still be made.
            runner.overdue().assert().isEqualTo(10.seconds)

            clock.advance(1.seconds)
            advanceRounds(2)
            runner.overdue().assert().isEqualTo(5.seconds)

            clock.advance(1.minutes)
            advanceRounds(2)
            runner.overdue().assert().isEqualTo(Duration.ZERO)
        }

    @Test
    fun `a recurring timer whose latest slot expired too should be left out, as it moves on unsent`(): Unit =
        runTimerTest {
            timers.writesDown = true
            val monthly = ScheduleRule.Cron("0 0 0 1 * *")
            val due = ScheduleSlots.firstDue(monthly, clock.millis())
            store.put(recurring("invoice", monthly, due))
            val runner = runner(expiresAfter = 90.seconds, timers = timers)
            runner.startPartition(0)
            moveTo(due + 90.seconds.inWholeMilliseconds)
            advanceRounds(2)
            runner.overdue().assert().isEqualTo(90.seconds)

            clock.advance(30.seconds)
            advanceRounds(2)

            runner.overdue().assert().isEqualTo(Duration.ZERO)
        }

    @Test
    fun `a recurring timer that coalesces into a slot still in time should count from the slot it missed`(): Unit =
        runTimerTest {
            timers.writesDown = true
            val minutely = ScheduleRule.Cron("0 * * * * *")
            val due = ScheduleSlots.firstDue(minutely, clock.millis())
            store.put(recurring("poll", minutely, due))
            val runner = runner(expiresAfter = 90.seconds, timers = timers)
            runner.startPartition(0)

            moveTo(due + 10.minutes.inWholeMilliseconds)
            advanceRounds(2)

            // Its latest slot is due right now, and is sent once the store lets it be claimed.
            runner.overdue().assert().isEqualTo(10.minutes)
        }

    @Test
    fun `a recurring timer whose rule this node cannot read should count, whatever its rule would say`(): Unit =
        runTimerTest {
            timers.writesDown = true
            val unreadable = ScheduleRule.Cron("0 0 3 * * *", "Mars/Olympus")
            store.put(recurring("invoice", unreadable, clock.millis()))
            val runner = runner(expiresAfter = 10.seconds, timers = timers)
            runner.startPartition(0)

            clock.advance(1.minutes)
            advanceRounds(2)

            runner.overdue().assert().isEqualTo(1.minutes)
        }
}
