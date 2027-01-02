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

package me.ahoo.wow.kernel.schedule

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.Timers
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Instant

/** How a schedule steps through its slots (decision D198): first due, next slot, coalesced or caught up. */
class ScheduleSlotsTest {
    private val ref = AggregateType("billing", "account").ref("t", "a-1")
    private val monthly = ScheduleRule.Cron("0 0 0 1 * *")

    private fun at(text: String): Long = Instant.parse(text).toEpochMilli()

    private fun timer(rule: ScheduleRule, due: Long, slot: Long = 1, skipped: Long = 0) = Timer(
        id = "$ref#k@1",
        owner = ref,
        key = "k",
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = due,
        target = ref,
        commandType = "billing.account.Invoice",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
        slot = slot,
        status = TimerStatus.FIRING,
        attempts = 2,
        slotDueAt = due,
        skipped = skipped,
    )

    @Test
    fun `a rule that comes in new names a time that ever comes, within the calendar's 400-year cycle`() {
        // Every fourth year; and a local time the change to summer time skips on one day comes on the others.
        ScheduleSlots.requireFires(ScheduleRule.Cron("0 0 0 29 2 *"))
        ScheduleSlots.requireFires(ScheduleRule.Cron("0 30 2 * * *", "America/New_York"))
        listOf("0 0 0 30 2 *", "0 0 0 31 4 *").forEach { expression ->
            assertThrownBy<IllegalArgumentException> { ScheduleSlots.requireFires(ScheduleRule.Cron(expression)) }
                .hasMessage("\"$expression\" in UTC names no time that ever comes.")
            // Reading it alone accepts it: a stored rule goes on as it was.
            ScheduleSlots.validate(ScheduleRule.Cron(expression))
        }
        // An unreadable rule is refused by both, for its own reason.
        assertThrownBy<IllegalArgumentException> {
            ScheduleSlots.requireFires(ScheduleRule.Cron("0 0 0 30 2 *", "Mars/Olympus"))
        }.hasMessageContaining("Mars/Olympus")
    }

    @Test
    fun `a key that is blank or holds an unpaired surrogate is refused, whatever its rule`() {
        val unpaired = "A schedule's key holds an unpaired UTF-16 surrogate, which is not valid UTF-8."
        mapOf("" to "A schedule needs a key.", " " to "A schedule needs a key.", "pay\uD800" to unpaired)
            .forEach { (key, problem) ->
                ScheduleSlots.keyProblemOf(key).assert().isEqualTo(problem)
                ScheduleSlots.problemOf(key, ScheduleRule.At(1)).assert().isEqualTo(problem)
                // The key's problem comes before its rule's.
                ScheduleSlots.problemOf(key, ScheduleRule.Cron("nonsense")).assert().isEqualTo(problem)
            }
        ScheduleSlots.keyProblemOf("pay\uD83D\uDE00").assert().isNull()
        ScheduleSlots.problemOf("pay", monthly).assert().isNull()
    }

    @Test
    fun `the parsed expressions cached should be bounded, the least recently used dropped first`() {
        // Review X-11: an expression may come from a command, so each distinct one must not stay forever.
        val kept = ScheduleRule.Cron("0 0 12 * * *")
        val first = ScheduleSlots.expressionOf(kept)
        (0 until 24).flatMap { hour -> (0 until 60).map { minute -> "0 $minute $hour * * *" } }.forEach {
            ScheduleSlots.expressionOf(ScheduleRule.Cron(it))
            ScheduleSlots.expressionOf(kept)
        }
        ScheduleSlots.cachedExpressions.assert().isEqualTo(ScheduleSlots.CACHED_EXPRESSIONS)
        ScheduleSlots.expressionOf(kept).assert().isSameAs(first)
        ScheduleSlots.expressionOf(ScheduleRule.Cron("0 0 0 * * *")).assert().isNotSameAs(
            ScheduleSlots.expressionOf(ScheduleRule.Cron("0 1 0 * * *"))
        )
    }

    @Test
    fun `an invalid expression or time zone should be refused and nothing cached for it`() {
        ScheduleSlots.expressionOf(ScheduleRule.Cron("0 0 0 * * *"))
        val before = ScheduleSlots.cachedExpressions
        assertThrownBy<IllegalArgumentException> { ScheduleSlots.validate(ScheduleRule.Cron("not a cron")) }
        val mars = ScheduleRule.Cron("0 0 0 * * *", "Mars/Base")
        assertThrownBy<IllegalArgumentException> { ScheduleSlots.validate(mars) }.hasMessageContaining("Mars/Base")
        ScheduleSlots.cachedExpressions.assert().isEqualTo(before)
        ScheduleSlots.zoneOf(ScheduleRule.Cron("0 0 0 * * *", "+05:30")).id.assert().isEqualTo("+05:30")
    }

    @Test
    fun `a rule due once is first due as it says, a cron rule at its first time after the commit`() {
        val commit = at("2026-01-15T10:00:00Z")
        ScheduleSlots.firstDue(ScheduleRule.At(5), commit).assert().isEqualTo(5L)
        ScheduleSlots.firstDue(ScheduleRule.After(1_000), commit).assert().isEqualTo(commit + 1_000)
        ScheduleSlots.firstDue(monthly, commit).assert().isEqualTo(at("2026-02-01T00:00:00Z"))
        ScheduleSlots.firstDue(ScheduleRule.Cron("0 0 0 30 2 *"), commit).assert().isEqualTo(Timers.NOT_EVALUATED)
        ScheduleSlots.next(monthly, at("2026-02-01T00:00:00Z")).assert().isEqualTo(at("2026-03-01T00:00:00Z"))
    }

    @Test
    fun `the timer of a cron rule is first due at its first time, others as their rule says`() {
        val commit = at("2026-01-15T10:00:00Z")
        val stream = EventStreamRecord(
            ref = ref,
            version = 3,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "billing.account.Open",
            commitTime = commit,
            events = listOf(EventRecord("billing.account.Opened", 1, "{}")),
            scope = Scope.NONE,
        )
        val cron = ScheduleSlots.timerOf(
            stream,
            ScheduleSet("k", monthly, ref, "billing.account.Invoice", commandOf()),
            4
        )
        cron.dueAt.assert().isEqualTo(at("2026-02-01T00:00:00Z"))
        cron.slotDueAt.assert().isEqualTo(cron.dueAt)
        cron.slot.assert().isEqualTo(1L)
        val once = ScheduleSlots.timerOf(
            stream,
            ScheduleSet("k", ScheduleRule.After(10), ref, "billing.account.Invoice", commandOf()),
            4,
        )
        once.dueAt.assert().isEqualTo(commit + 10)
    }

    @Test
    fun `a slot past due by several times of a coalescing rule moves to the latest one, the others skipped`() {
        val due = timer(monthly, at("2026-02-01T00:00:00Z"), slot = 1)
        val caught = ScheduleSlots.caughtUp(due, at("2026-05-02T00:00:00Z"))
        caught.slot.assert().isEqualTo(4L)
        caught.slotDueAt.assert().isEqualTo(at("2026-05-01T00:00:00Z"))
        caught.skipped.assert().isEqualTo(3L)
        caught.context.skipped.assert().isEqualTo(3L)
        // Due at its own time, as a next slot is: how late it is is judged from it.
        caught.dueAt.assert().isEqualTo(caught.slotDueAt)
    }

    @Test
    fun `a slot due by its own time only, a catching-up rule or a rule due once is not caught up`() {
        val due = timer(monthly, at("2026-02-01T00:00:00Z"))
        ScheduleSlots.caughtUp(due, at("2026-02-15T00:00:00Z")).assert().isSameAs(due)
        val catchUp = timer(ScheduleRule.Cron("0 0 0 1 * *", misfire = Misfire.CATCH_UP), at("2026-02-01T00:00:00Z"))
        ScheduleSlots.caughtUp(catchUp, at("2026-06-01T00:00:00Z")).assert().isSameAs(catchUp)
        val once = timer(ScheduleRule.At(1), 1)
        ScheduleSlots.caughtUp(once, at("2026-06-01T00:00:00Z")).assert().isSameAs(once)
    }

    @Test
    fun `a fired slot moves on to the next time after its own, pending with its attempts reset`() {
        val fired = timer(monthly, at("2026-02-01T00:00:00Z"), slot = 1)
        val next = checkNotNull(ScheduleSlots.afterFired(fired, at("2026-02-01T00:00:03Z")))
        next.status.assert().isEqualTo(TimerStatus.PENDING)
        next.slot.assert().isEqualTo(2L)
        next.slotDueAt.assert().isEqualTo(at("2026-03-01T00:00:00Z"))
        next.dueAt.assert().isEqualTo(next.slotDueAt)
        next.skipped.assert().isEqualTo(0L)
        next.attempts.assert().isEqualTo(0)
    }

    @Test
    fun `a slot fired late coalesces the times it missed, or catches them up one by one`() {
        val late = at("2026-04-10T00:00:00Z")
        val coalesced = checkNotNull(ScheduleSlots.afterFired(timer(monthly, at("2026-02-01T00:00:00Z")), late))
        // March was missed: April runs as the third slot.
        coalesced.slot.assert().isEqualTo(3L)
        coalesced.slotDueAt.assert().isEqualTo(at("2026-04-01T00:00:00Z"))
        coalesced.skipped.assert().isEqualTo(1L)
        val catchUpRule = ScheduleRule.Cron("0 0 0 1 * *", misfire = Misfire.CATCH_UP)
        val caughtUp = checkNotNull(ScheduleSlots.afterFired(timer(catchUpRule, at("2026-02-01T00:00:00Z")), late))
        caughtUp.slot.assert().isEqualTo(2L)
        caughtUp.slotDueAt.assert().isEqualTo(at("2026-03-01T00:00:00Z"))
        caughtUp.skipped.assert().isEqualTo(0L)
    }

    @Test
    fun `a rule due once, or one without a next time, is done once fired`() {
        ScheduleSlots.afterFired(timer(ScheduleRule.At(1), 1), 2).assert().isNull()
        // February has no 30th: the expression names no time.
        val leap = timer(ScheduleRule.Cron("0 0 0 30 2 *"), at("2026-01-01T00:00:00Z"))
        ScheduleSlots.afterFired(leap, at("2026-01-01T00:00:00Z")).assert().isNull()
    }

    @Test
    fun `missed slots are counted exactly below the bound and stop at MAX_SKIPPED at and beyond it`() {
        ScheduleSlots.MAX_COUNTED.assert().isEqualTo(ScheduleContext.MAX_SKIPPED)
        val everySecond = ScheduleRule.Cron("* * * * * *")
        val from = at("2026-01-01T00:00:00Z")
        val bound = ScheduleContext.MAX_SKIPPED

        val below = from + (bound - 1) * 1_000
        val caughtBelow = ScheduleSlots.caughtUp(timer(everySecond, from), below + 500)
        caughtBelow.slotDueAt.assert().isEqualTo(below)
        caughtBelow.slot.assert().isEqualTo(bound)
        caughtBelow.skipped.assert().isEqualTo(bound - 1)

        val atBound = from + bound * 1_000
        val caughtAt = ScheduleSlots.caughtUp(timer(everySecond, from), atBound + 500)
        caughtAt.slotDueAt.assert().isEqualTo(atBound)
        caughtAt.slot.assert().isEqualTo(1 + bound)
        caughtAt.skipped.assert().isEqualTo(bound)

        val onePast = from + (bound + 1) * 1_000
        val caughtOnePast = ScheduleSlots.caughtUp(timer(everySecond, from), onePast + 500)
        caughtOnePast.slotDueAt.assert().isEqualTo(onePast)
        caughtOnePast.slot.assert().isEqualTo(1 + bound + 1)
        caughtOnePast.skipped.assert().isEqualTo(bound)

        val twoDays = from + 2 * 86_400_000L + 500
        val caughtTwoDays = ScheduleSlots.caughtUp(timer(everySecond, from), twoDays)
        caughtTwoDays.slotDueAt.assert().isEqualTo(twoDays - 500)
        caughtTwoDays.slot.assert().isEqualTo(1 + 2 * 86_400L)
        caughtTwoDays.skipped.assert().isEqualTo(bound)
        caughtTwoDays.context.skipped.assert().isEqualTo(bound)
        ScheduleContext.of(caughtTwoDays.context.headers()).assert().isEqualTo(caughtTwoDays.context)

        val after = checkNotNull(ScheduleSlots.afterFired(timer(everySecond, from), twoDays))
        after.slotDueAt.assert().isEqualTo(twoDays - 500)
        after.slot.assert().isEqualTo(1 + 2 * 86_400L)
        after.skipped.assert().isEqualTo(bound)
    }

    @Test
    fun `repeated coalescing catch-ups on an unfired timer stay clamped at MAX_SKIPPED while slot advances`() {
        val everySecond = ScheduleRule.Cron("* * * * * *")
        val from = at("2026-01-01T00:00:00Z")
        val bound = ScheduleContext.MAX_SKIPPED

        val firstHalf = ScheduleSlots.caughtUp(timer(everySecond, from), from + 60_000_500L)
        firstHalf.skipped.assert().isEqualTo(60_000L)
        val secondHalf = ScheduleSlots.caughtUp(firstHalf, from + 120_000_500L)
        secondHalf.slotDueAt.assert().isEqualTo(from + 120_000_000L)
        secondHalf.slot.assert().isEqualTo(120_001L)
        secondHalf.skipped.assert().isEqualTo(bound)

        val twoDays = from + 2 * 86_400_000L + 500
        val capped = ScheduleSlots.caughtUp(timer(everySecond, from), twoDays)
        val furtherMissed = ScheduleSlots.caughtUp(capped, twoDays + 5_000L)
        furtherMissed.slotDueAt.assert().isEqualTo(twoDays - 500 + 5_000L)
        furtherMissed.slot.assert().isEqualTo(capped.slot + 5L)
        furtherMissed.skipped.assert().isEqualTo(bound)
    }

    @Test
    fun `beyond the counted slots, the latest slot is still a time of the rule, across the rule's gaps`() {
        // Every second on weekdays, from a Monday to a Saturday noon: the latest is Friday's last second.
        val weekdays = ScheduleRule.Cron("* * * * * MON-FRI")
        val acrossWeekend = ScheduleSlots.caughtUp(
            timer(weekdays, at("2026-11-02T00:00:00Z")),
            at("2026-11-07T12:00:00Z"),
        )
        acrossWeekend.slotDueAt.assert().isEqualTo(at("2026-11-06T23:59:59Z"))
        acrossWeekend.dueAt.assert().isEqualTo(acrossWeekend.slotDueAt)
        acrossWeekend.skipped.assert().isEqualTo(ScheduleContext.MAX_SKIPPED)
        // Every second of business hours, over two weeks to a Saturday: Friday at 17:59:59.
        val businessHours = ScheduleRule.Cron("* * 9-17 * * MON-FRI")
        ScheduleSlots.caughtUp(timer(businessHours, at("2026-11-02T09:00:00Z")), at("2026-11-14T12:00:00Z"))
            .slotDueAt.assert().isEqualTo(at("2026-11-13T17:59:59Z"))
        // Every second of the 15th, from January to March 3rd: the last second of February 15th.
        val fifteenth = ScheduleRule.Cron("* * * 15 * *")
        ScheduleSlots.caughtUp(timer(fifteenth, at("2026-01-15T00:00:00Z")), at("2026-03-03T00:00:00Z"))
            .slotDueAt.assert().isEqualTo(at("2026-02-15T23:59:59Z"))
    }

    @Test
    fun `an invalid expression or time zone is refused`() {
        assertThrownBy<IllegalArgumentException> { ScheduleSlots.validate(ScheduleRule.Cron("nonsense")) }
        assertThrownBy<IllegalArgumentException> {
            ScheduleSlots.validate(ScheduleRule.Cron("0 0 0 * * *", "Mars/Olympus"))
        }.hasMessageContaining("Mars/Olympus")
        ScheduleSlots.validate(ScheduleRule.Cron("0 0 0 * * *", "Asia/Shanghai"))
        ScheduleSlots.expressionOf(monthly).assert().isSameAs(ScheduleSlots.expressionOf(monthly))
        ScheduleSlots.zoneOf(monthly).id.assert().isEqualTo("UTC")
    }

    @Test
    fun `across a half-hour gap a slot is due at the earliest time, first, after a run and coalesced`() {
        // 2026-10-04 02:00 (+10:30) jumps to 02:30 (+11:00): 02:40 is due at 15:40Z, before 02:20 shifted to 02:50.
        val zone = "Australia/Lord_Howe"
        val before = at("2026-10-03T15:29:00Z")
        val earliest = at("2026-10-03T15:40:00Z")
        val yesterday = at("2026-10-02T16:10:00Z")
        ScheduleSlots.firstDue(ScheduleRule.Cron("0 20,40 2 * * *", zone), before).assert().isEqualTo(earliest)
        val catchUp = ScheduleRule.Cron("0 20,40 2 * * *", zone, Misfire.CATCH_UP)
        checkNotNull(ScheduleSlots.afterFired(timer(catchUp, yesterday), before)).slotDueAt.assert().isEqualTo(earliest)
        // Claimed at 02:45, a coalescing slot of yesterday's 02:40 moves on to today's.
        val coalesce = ScheduleRule.Cron("0 20,40 2 * * *", zone, Misfire.COALESCE)
        ScheduleSlots.caughtUp(timer(coalesce, yesterday), at("2026-10-03T15:45:00Z")).slotDueAt.assert()
            .isEqualTo(earliest)
    }
}

private fun commandOf(vararg fields: Pair<String, String>): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply { fields.forEach { (name, value) -> put(name, value) } }
