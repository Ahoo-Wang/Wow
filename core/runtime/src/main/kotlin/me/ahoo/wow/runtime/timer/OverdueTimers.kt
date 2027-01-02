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

import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long the oldest slot this runner should have sent by [now] has waited, from when the slot was due
 * ([Timer.slotDueAt]): zero when none waits and reads succeed, null when the runner owns no partition or when nothing
 * is known due while reads are failing or a partition has not completed its first read. It counts every timer the node
 * could read whose slot is due: in the wheel, being sent, waiting for retry backoff (including backoffs beyond the
 * lookahead), or missed on claim/settle until sent, parked, cancelled, or expired.
 *
 * Only timers past [TimerOptions.expiresAfter] (which the application asked not to send: cancelled, or moved on to
 * their next slot, not sent late) and timers in [TimerStatus.PARKING] (waiting to finish parking after exhausting
 * attempts: their command is not sent again, and a failing ledger surfaces in `loops` health as `parks of <context>`)
 * are excluded. After a restart or partition hand-off, a timer whose retry backoff exceeds [TimerOptions.lookahead]
 * enters the gauge once its retry approaches the lookahead window.
 */
internal fun TimerRunner.overdue(now: Long = clock.millis()): Duration? {
    if (partitions.isEmpty()) {
        return null
    }
    val oldest = due(now).sortedBy { it.slotDueAt }
        .firstOrNull { it.status != TimerStatus.PARKING && it.slotDueAt <= now && !expired(it, now) }
    if (oldest != null) {
        return TimerRuleReading.overdueMillis(now, oldest.slotDueAt).milliseconds
    }
    if (reads.failing != null || !allLoaded()) {
        return null
    }
    return Duration.ZERO
}

/**
 * Whether [timer] is too late to be sent at [now], judged as its send judges it. A cron rule may coalesce the late slot
 * into a later one that is not, so its rule is asked, only once the slot itself is past the limit; a rule this node
 * cannot read says nothing, and its timer waits.
 */
private fun TimerRunner.expired(timer: Timer, now: Long): Boolean {
    val limit = options.expiresAfter ?: return false
    if (TimerRuleReading.overdueMillis(now, timer.expireFrom ?: timer.dueAt) <= limit.inWholeMilliseconds) {
        return false
    }
    if (timer.rule !is ScheduleRule.Cron) {
        return true
    }
    return try {
        ruleReading.slotsOf(timer, now).expired
    } catch (@Suppress("TooGenericExceptionCaught") unreadable: Exception) {
        Fatals.fatalIn(unreadable)?.let { throw it }
        false // Its send logs the rule it cannot read, and parks the timer in the end.
    }
}
