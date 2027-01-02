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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.Timers
import java.time.Instant
import java.time.ZoneId
import java.util.Collections

/**
 * The slots of a schedule's rule: when a timer is first due, which slot comes after one that fired,
 * and what a slot missed while no node fired it becomes. The runtime's firing loop, the `timers` subscription and the
 * test DSL share it, so a schedule steps through its slots the same way wherever it runs.
 *
 * - A rule due once ([ScheduleRule.At], [ScheduleRule.After]) has one slot.
 * - A [ScheduleRule.Cron] rule's first slot is the first time after the commit that set it; each next slot is the
 *   first time after the slot before it, never after now, so a late firing does not move the period.
 * - A slot found past due when it is claimed, or the next slot found past due when one fired, is caught up as the
 *   rule's [Misfire] says: [Misfire.COALESCE] moves to the latest time due, the ones in between counted in
 *   [Timer.skipped] and never sent; [Misfire.CATCH_UP] sends each in turn. A slot moved to is always a time its rule
 *   names, and it is due at that time ([Timer.dueAt] and [Timer.slotDueAt] alike), so how late it is, and whether it
 *   expired, is judged from its own time. Beyond [MAX_COUNTED] ([ScheduleContext.MAX_SKIPPED]) missed slots,
 *   [Timer.slot] advances by the maximum whole-second cron slots elapsed (`(latest - due) / 1_000`) so rebuilding the
 *   timer store from the log can never undershoot or reuse an already-sent slot even across gapped or DST rules, while
 *   [Timer.skipped] stops at [MAX_COUNTED] ("at least that many"), never reporting an estimate.
 */
@InternalWowApi
object ScheduleSlots {
    /** How many missed slots are counted before stopping at [ScheduleContext.MAX_SKIPPED] ("at least that many"). */
    const val MAX_COUNTED: Long = ScheduleContext.MAX_SKIPPED

    /**
     * How many parsed expressions are kept, the least recently used dropped first: an expression may
     * come from a command (a job's rule override, or a rule a domain builds from a command's fields), so the cache
     * must not grow with every distinct one. Parsing takes about 0.7 µs, a next time about 0.1 µs; the slots of one
     * rule are stepped through with one parse ([latest]), so the cache only spares a parse per timer.
     */
    internal const val CACHED_EXPRESSIONS: Int = 512

    private val expressions: MutableMap<String, CronExpression> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CronExpression>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CronExpression>): Boolean =
                size > CACHED_EXPRESSIONS
        }
    )

    /** What a refusal of a schedule's rule set by code says of a rule that came from input. */
    const val FROM_INPUT: String = "A rule from input is checked by the domain before it is scheduled."

    /** How many parsed expressions are cached now. */
    internal val cachedExpressions: Int get() = expressions.size

    /** The parsed expression of [rule], cached; an [IllegalArgumentException] when it is not valid. */
    @JvmStatic
    fun expressionOf(rule: ScheduleRule.Cron): CronExpression =
        expressions[rule.expression] ?: CronExpression.parse(rule.expression).also { expressions[rule.expression] = it }

    /**
     * The time zone of [rule]; an [IllegalArgumentException] when it is not one. Not cached: the JDK
     * keeps the rules of each region, and `ZoneId.of` takes some 20 ns.
     */
    @JvmStatic
    fun zoneOf(rule: ScheduleRule.Cron): ZoneId = try {
        ZoneId.of(rule.timeZone)
    } catch (invalid: java.time.DateTimeException) {
        throw IllegalArgumentException("\"${rule.timeZone}\" is not a time zone: ${invalid.message}", invalid)
    }

    /** Fails with an [IllegalArgumentException] unless [rule]'s expression and time zone are valid. */
    @JvmStatic
    fun validate(rule: ScheduleRule.Cron) {
        expressionOf(rule)
        zoneOf(rule)
    }

    /**
     * Fails with an [IllegalArgumentException] unless [rule] is valid ([validate]) and names a time that ever comes,
     * the reason naming its expression and time zone. [next] looks [CronExpression.MAX_YEARS] years ahead, a whole
     * cycle of the Gregorian calendar, so a rule without a time in them has none ever: `0 0 0 30 2 *` and `0 0 0 31 4 *`
     * are refused, while `0 0 0 29 2 *` comes every fourth year and a local time a zone's change skips on one day
     * comes on the others. A rule that comes finds its first time within its own period (at most eight years for 29
     * February, some microseconds); one that never comes costs a step per day of its months for those 400 years, under
     * a millisecond (about 0.1 ms for 30 February, 0.4 ms for the 31st of five 30-day months).
     *
     * Only for a rule that comes in new: a rule stored with a job's instance keeps running, or never running, as it
     * did ([validate] alone reads it).
     */
    @JvmStatic
    fun requireFires(rule: ScheduleRule.Cron) {
        validate(rule)
        requireNotNull(next(rule, 0L)) { "\"${rule.expression}\" in ${rule.timeZone} names no time that ever comes." }
    }

    /**
     * Why no schedule is kept under [key]: it is blank, or holds an unpaired UTF-16 surrogate; null when one may be. An
     * unpaired surrogate is refused where the schedule is set, not once its commit is made: no timer is made of it
     * ([Timer.key]), so its schedule would never fire.
     */
    @JvmStatic
    fun keyProblemOf(key: String): String? = when {
        key.isBlank() -> "A schedule needs a key."
        AggregateIds.hasLoneSurrogate(key) ->
            "A schedule's key holds an unpaired UTF-16 surrogate, which is not valid UTF-8."

        else -> null
    }

    /**
     * Why the schedule [key] cannot be set to run by [rule]: its key names none ([keyProblemOf]), or its rule is a cron
     * rule whose expression or time zone cannot be read, or that names no time that ever comes ([requireFires]); null
     * when it can. A schedule that comes in new is checked by it where it is set, never one already stored.
     */
    @JvmStatic
    fun problemOf(key: String, rule: ScheduleRule): String? {
        keyProblemOf(key)?.let { return it }
        if (rule !is ScheduleRule.Cron) return null
        return try {
            requireFires(rule)
            null
        } catch (invalid: IllegalArgumentException) {
            "The schedule $key cannot run by its rule: ${invalid.message}"
        }
    }

    /** The first time after [after] (epoch milliseconds) that [rule] names, or null when it names none. */
    @JvmStatic
    fun next(rule: ScheduleRule.Cron, after: Long): Long? = Parsed(rule).next(after)

    /** A rule's expression and time zone, parsed once for the slots stepped through. */
    private class Parsed(rule: ScheduleRule.Cron) {
        private val expression = expressionOf(rule)
        private val zone = zoneOf(rule)

        fun next(after: Long): Long? = expression.next(Instant.ofEpochMilli(after), zone)?.toEpochMilli()
    }

    /** When a schedule set by a commit at [commitTime] is first due: [Timers.NOT_EVALUATED] when never. */
    @JvmStatic
    fun firstDue(rule: ScheduleRule, commitTime: Long): Long = when (rule) {
        is ScheduleRule.Cron -> next(rule, commitTime) ?: Timers.NOT_EVALUATED
        else -> rule.firstDue(commitTime) ?: Timers.NOT_EVALUATED
    }

    /**
     * The timer [set], an event of [stream], makes in [partitions] partitions, its first slot evaluated: counted from
     * when the commit was written ([EventStreamRecord.writtenAt]), as [Timers.of] counts.
     */
    @JvmStatic
    fun timerOf(stream: EventStreamRecord, set: ScheduleSet, partitions: Int): Timer {
        val timer = Timers.of(stream, set, partitions)
        if (set.rule !is ScheduleRule.Cron) {
            return timer
        }
        val due = firstDue(set.rule, stream.writtenAt)
        return timer.copyWith(dueAt = due, slotDueAt = due)
    }

    /**
     * [timer], about to be claimed at [now]: a recurring slot past due by more than one time of its rule moves to the
     * latest one due, due at its own time, the others skipped, when its rule coalesces; otherwise [timer] as it is.
     */
    @JvmStatic
    fun caughtUp(timer: Timer, now: Long): Timer {
        val rule = timer.rule as? ScheduleRule.Cron ?: return timer
        if (rule.misfire != Misfire.COALESCE) {
            return timer
        }
        val (due, slotSteps) = latest(rule, timer.slotDueAt, now)
        if (slotSteps == 0L) {
            return timer
        }
        val skipped = if (timer.skipped >= MAX_COUNTED || slotSteps >= MAX_COUNTED - timer.skipped) {
            MAX_COUNTED
        } else {
            timer.skipped + slotSteps
        }
        return timer.copyWith(
            slot = timer.slot + slotSteps,
            slotDueAt = due,
            dueAt = due,
            skipped = skipped,
            expireFrom = null,
        )
    }

    /**
     * [timer] after its slot was sent at [now]: its next slot, PENDING with its attempts reset, or null when its rule
     * has no next time (a rule due once, a cron expression that names no later time) and the timer is done. The next
     * slot is the first time after the slot's own due time; past due already, a coalescing rule moves on to the latest
     * time due.
     */
    @JvmStatic
    fun afterFired(timer: Timer, now: Long): Timer? {
        val rule = timer.rule as? ScheduleRule.Cron ?: return null
        val next = next(rule, timer.slotDueAt) ?: return null
        val (due, slotSteps) = if (rule.misfire == Misfire.COALESCE) latest(rule, next, now) else next to 0L
        return timer.copyWith(
            status = TimerStatus.PENDING,
            slot = timer.slot + 1 + slotSteps,
            slotDueAt = due,
            dueAt = due,
            skipped = minOf(MAX_COUNTED, slotSteps),
            attempts = 0,
            expireFrom = null,
        )
    }

    /**
     * The latest time of [rule] due by [now] from [from], a time of it, and the slot advance from [from]: exact up to
     * [MAX_COUNTED], and past it `steps + (latest - due) / 1_000` (since cron slots are strictly increasing whole
     * seconds, this upper bound guarantees [Timer.slot] never falls behind already-sent slots across timer-store
     * rebuilds, even for gapped or DST rules; callers cap [Timer.skipped] at [MAX_COUNTED]).
     */
    private fun latest(rule: ScheduleRule.Cron, from: Long, now: Long): Pair<Long, Long> {
        val parsed = Parsed(rule)
        var due = from
        var steps = 0L
        while (true) {
            val next = parsed.next(due) ?: return due to steps
            if (next > now) {
                return due to steps
            }
            due = next
            steps++
            if (steps == MAX_COUNTED) {
                val latest = latestBy(parsed, due, now)
                return latest to steps + (latest - due) / 1_000L
            }
        }
    }

    /**
     * The latest time [parsed] names at or before [now], from [due], a time of it at or before [now]: always a time
     * of the rule, whatever its gaps (a weekday rule across a weekend). The times only go forward from an instant, so
     * it is the time after the latest instant whose next time is still due by [now], bisected between [due] and [now]:
     * about forty times, whatever the outage.
     */
    private fun latestBy(parsed: Parsed, due: Long, now: Long): Long {
        var latest = parsed.next(due)?.takeIf { it <= now } ?: return due
        // next(low) is latest, due by now; next(high) is not.
        var low = due
        var high = now
        while (high - low > 1) {
            val middle = low + (high - low) / 2
            val next = parsed.next(middle)
            if (next != null && next <= now) {
                low = middle
                latest = next
            } else {
                high = middle
            }
        }
        return latest
    }
}
