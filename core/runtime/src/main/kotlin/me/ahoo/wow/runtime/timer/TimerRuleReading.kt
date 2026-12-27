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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.timer.Timer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a [TimerRunner]'s node works out from a timer's stored rule before the claim, and what it logs when it cannot
 * read the rule: the slots of a send ([slotsOf]), the step after the send with its fallback ([nextOf]), and the lines
 * of a rule this node cannot step through ([unreadable], [retrying], [parking]). The claim, the counting of a failed
 * attempt and the parking stay the runner's. Its lines are logged under the runner's name.
 */
internal class TimerRuleReading(private val loop: TimerLoop) {
    private val options: TimerOptions get() = loop.options

    /**
     * When a retry on a rule this node cannot step through is logged at WARN again, by the part of the rule that
     * fails; a test's seam, to run its interval on a clock of its own.
     */
    @Volatile
    internal var unreadableWarnings: RepeatedWarnings = RepeatedWarnings()

    /**
     * How a recurring timer's next slot is stepped to once its slot was sent ([ScheduleSlots.afterFired]); a test's
     * seam, to make the step after a send fail where no rule does.
     */
    @Volatile
    internal var stepAfterSend: (Timer, Long) -> Timer? = ScheduleSlots::afterFired

    /**
     * What [timer]'s rule says of sending it at [now], all of it computed before the claim: its slot caught up
     * ([ScheduleSlots.caughtUp]), whether that slot expired, and the slot after it ([ScheduleSlots.afterFired]), which
     * an expired slot moves on to and a sent one of a rule that catches up moves on to as it is. These are the
     * computations a send of this timer needs, all made before the send; a sent slot of a coalescing rule still steps
     * once more after the send ([nextOf]), and falls back on the slot after it read here only should that step fail.
     */
    fun slotsOf(timer: Timer, now: Long): Slots {
        val current = ScheduleSlots.caughtUp(timer, now)
        val expiry = options.expiresAfter
        val overdue = overdueMillis(now, current.expireFrom ?: current.dueAt)
        val expired = expiry != null && overdue > expiry.inWholeMilliseconds
        return Slots(current, expired, ScheduleSlots.afterFired(current, now), overdue.milliseconds)
    }

    /**
     * [timer]'s next slot once its slot was sent at [now]: [probe], the slot after it as read before the claim
     * ([slotsOf]), unless its rule coalesces, which steps again from [now] to the latest time due
     * ([ScheduleSlots.afterFired]). Should that step fail, which no rule the probe read reaches, the probe's slot it is:
     * a slot this node's attempt sent is never parked by it, nor sent again.
     */
    @Suppress("TooGenericExceptionCaught") // Any failure but a fatal one falls back on the probe's slot.
    fun nextOf(timer: Timer, now: Long, probe: Timer?): Timer? {
        val rule = timer.rule as? ScheduleRule.Cron ?: return probe
        if (probe == null || rule.misfire != Misfire.COALESCE) {
            return probe
        }
        return try {
            stepAfterSend(timer, now)
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            // The failure's message may quote the rule: at DEBUG only, where no describer knows it, and its class at WARN.
            logger.debug(FailureReasons.DEFAULT.forLog(failure)) {
                "Stepping the timer ${timer.id} to its next slot failed."
            }
            logger.warn {
                "Stepping the timer ${timer.id} to its next slot failed (${failure.javaClass.name}); it moves on to " +
                    "the slot read before its send."
            }
            probe
        }
    }

    /** The DEBUG line of [timer], claimed, whose rule this node cannot step through ([failure]), with the failure. */
    fun unreadable(timer: Timer, failure: UnreadableScheduleRuleException) {
        logger.debug(FailureReasons.DEFAULT.forLog(failure)) {
            "The rule of the timer ${timer.id} cannot be stepped through on this node: " +
                "${FailureReasons.DEFAULT.reasonOf(failure)}."
        }
    }

    /** The WARN line of [timer]'s retry after its [attempts] on an [unreadable] rule, at most once a minute a part. */
    fun retrying(timer: Timer, unreadable: UnreadableScheduleRuleException, attempts: Int, backoff: Duration) {
        unreadableWarnings.due(unreadable.part)?.let { held ->
            val since = if (held > 0) " ($held more retried so since the last line)" else ""
            logger.warn {
                "The ${unreadable.part} of the rule of the timer ${timer.id} cannot be read on this node " +
                    "(attempt $attempts); retrying in $backoff$since."
            }
        }
    }

    /** The ERROR line of [timer]'s parking once its [attempts] on an [unreadable] rule are spent. */
    fun parking(timer: Timer, unreadable: UnreadableScheduleRuleException, attempts: Int) {
        logger.error {
            "The ${unreadable.part} of the rule of the timer ${timer.id} could not be read on this node in $attempts " +
                "attempts; parking it under ${TimerOptions.PARKED_SUBSCRIPTION}."
        }
    }

    /**
     * What a timer's rule says of one send: its slot caught up, [current]; whether that slot [expired]; the slot
     * after it, [next], null when its rule has none; and how long [current] has been [overdue], saturated at zero
     * when not yet due and at [Duration.INFINITE] when the difference overflows.
     */
    class Slots(val current: Timer, val expired: Boolean, val next: Timer?, val overdue: Duration)

    internal companion object {
        val logger = KotlinLogging.logger(TimerRunner::class.java.name)

        /**
         * Milliseconds [dueAt] is behind [now], saturated at `0` when [dueAt] is not before [now] and at
         * [Long.MAX_VALUE] when the difference overflows signed 64-bit arithmetic.
         */
        fun overdueMillis(now: Long, dueAt: Long): Long {
            if (dueAt >= now) {
                return 0L
            }
            val diff = now - dueAt
            return if (diff < 0L) Long.MAX_VALUE else diff
        }
    }
}
