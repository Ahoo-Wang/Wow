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
import me.ahoo.wow.spi.timer.Timer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long the oldest slot this runner should have sent by [now] has waited, from when the slot was due
 * ([Timer.slotDueAt]): zero when none waits, null when the runner owns no partition. It counts the timers due in the
 * wheel, those being sent, and those whose claim the store failed, which stay due until the store lists them again.
 *
 * A timer that waits for its retry's backoff is not due yet, and is left out. So is one past [TimerOptions.expiresAfter],
 * which the application asked not to send: it is cancelled, or moved on to its next slot, not sent late.
 */
internal fun TimerRunner.overdue(now: Long = clock.millis()): Duration? {
    if (partitions.isEmpty()) {
        return null
    }
    val oldest = due(now).sortedBy { it.slotDueAt }.firstOrNull { it.slotDueAt <= now && !expired(it, now) }
    return oldest?.let { TimerRuleReading.overdueMillis(now, it.slotDueAt).milliseconds } ?: Duration.ZERO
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
        false // Its send logs the rule it cannot read, and parks the timer in the end.
    }
}
