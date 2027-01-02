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

package me.ahoo.wow.test

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus

/**
 * A read-only view of one schedule an aggregate in an [AggregateSpec] keeps, in whatever [status]: its [id], [key],
 * owner [version], [rule], next [dueAt] and current [slotDueAt] (epoch milliseconds), [target] aggregate,
 * [commandType], [slot], [skipped] slots, [attempts], last [outcome], slot [requestId], propagated [headers],
 * [operator] and [scope].
 */
class ScheduledTimer internal constructor(
    val id: String,
    val key: String,
    val version: Int,
    val rule: ScheduleRule,
    val dueAt: Long,
    val slotDueAt: Long,
    val target: AggregateRef,
    val commandType: String,
    val slot: Long,
    val skipped: Long,
    val status: Status,
    val attempts: Int,
    val outcome: String?,
    val requestId: String,
    val headers: Map<String, String>,
    val operator: Operator?,
    val scope: Scope,
) {
    /**
     * Where a [ScheduledTimer] is.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Status {
        /** Waiting to be sent, or being retried after a technical failure. */
        PENDING,

        /** Claimed while sending its slot. */
        FIRING,

        /** Claimed while finishing parking after exhausting its attempts. */
        PARKING,

        /** Its last slot is sent, and settled by its target. */
        FIRED,

        /** Cancelled or rescheduled by its owner, its owner deleted, or expired. */
        CANCELLED,

        /** Failed technically past its attempts and parked. */
        PARKED,
    }

    override fun toString(): String =
        "ScheduledTimer(id=$id, key=$key, version=$version, rule=$rule, dueAt=$dueAt, slotDueAt=$slotDueAt, " +
            "target=$target, commandType=$commandType, slot=$slot, skipped=$skipped, status=$status, " +
            "attempts=$attempts, outcome=$outcome, requestId=$requestId, headers=$headers, operator=$operator, " +
            "scope=$scope)"
}

internal fun Timer.toScheduledTimer(): ScheduledTimer = ScheduledTimer(
    id = id,
    key = key,
    version = version,
    rule = rule,
    dueAt = dueAt,
    slotDueAt = slotDueAt,
    target = target,
    commandType = commandType,
    slot = slot,
    skipped = skipped,
    status = when (status) {
        TimerStatus.PENDING -> ScheduledTimer.Status.PENDING
        TimerStatus.FIRING -> ScheduledTimer.Status.FIRING
        TimerStatus.PARKING -> ScheduledTimer.Status.PARKING
        TimerStatus.FIRED -> ScheduledTimer.Status.FIRED
        TimerStatus.CANCELLED -> ScheduledTimer.Status.CANCELLED
        TimerStatus.PARKED -> ScheduledTimer.Status.PARKED
    },
    attempts = attempts,
    outcome = outcome,
    requestId = requestId,
    headers = headers,
    operator = operator,
    scope = scope,
)
