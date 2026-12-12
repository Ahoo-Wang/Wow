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

package me.ahoo.wow.runtime.node

import java.time.Instant

/** What one job instance's manual run came to ([ScheduleOps.runJob]): a status, its commands, why. */
internal class InstanceOutcome(
    val status: TriggerStatus,
    val commands: List<TriggeredCommand> = emptyList(),
    val filteredOut: Int = 0,
    val reason: String? = null,
) {
    /**
     * This outcome of a run that found its claim lost at its end: failed for [reason], its commands executed, and the
     * run's own failure, if it had one other than the loss, named after it.
     */
    fun lost(reason: String): InstanceOutcome = InstanceOutcome(
        TriggerStatus.FAILED,
        commands,
        filteredOut,
        this.reason?.takeIf { status == TriggerStatus.FAILED && it != reason }?.let { "$reason The run had failed: $it" }
            ?: reason,
    )
}

/**
 * The answer of a manual run of the job [job] from its instances' [outcomes]: disabled when every instance is, failed
 * when one failed or one command did, in progress when none ran and one was running, no work when no command was
 * derived, executed otherwise.
 */
internal fun jobTriggerResultOf(
    context: String,
    job: String,
    effectiveTenant: String,
    effectiveInstant: Instant,
    outcomes: List<InstanceOutcome>,
): JobTriggerResult {
    val commands = outcomes.flatMap { it.commands }
    val filteredOut = outcomes.sumOf { it.filteredOut }
    fun result(
        status: TriggerStatus,
        resultCommands: List<TriggeredCommand> = emptyList(),
        resultFiltered: Int = 0,
        reason: String? = null,
    ) = JobTriggerResult(
        status = status,
        context = context,
        job = job,
        tenantId = effectiveTenant,
        now = effectiveInstant,
        commands = resultCommands,
        filteredOut = resultFiltered,
        reason = reason,
    )

    if (outcomes.all { it.status == TriggerStatus.DISABLED }) {
        return result(TriggerStatus.DISABLED, reason = "Job '$job' is disabled for tenant '$effectiveTenant'.")
    }
    val failedCommand = commands.firstOrNull { it.status == CommandOutcomeStatus.FAILED }
    val failureReason = outcomes.firstOrNull { it.status == TriggerStatus.FAILED }?.reason
    if (failureReason != null || failedCommand != null) {
        return result(
            TriggerStatus.FAILED,
            commands,
            filteredOut,
            failureReason ?: failedCommand?.error?.message ?: "One or more derived commands failed.",
        )
    }
    val inProgressReason = outcomes.firstOrNull { it.status == TriggerStatus.IN_PROGRESS }?.reason
    val executedAny = outcomes.any { it.status == TriggerStatus.EXECUTED || it.status == TriggerStatus.NO_WORK }
    if (inProgressReason != null && !executedAny) {
        return result(TriggerStatus.IN_PROGRESS, commands, filteredOut, inProgressReason)
    }
    if (commands.isEmpty()) {
        val reason = if (filteredOut > 0) {
            "Job '$job' derived $filteredOut command(s), none matching the requested filter."
        } else {
            "Job '$job' derived no commands."
        }
        return result(TriggerStatus.NO_WORK, resultFiltered = filteredOut, reason = reason)
    }
    return result(TriggerStatus.EXECUTED, commands, filteredOut)
}
