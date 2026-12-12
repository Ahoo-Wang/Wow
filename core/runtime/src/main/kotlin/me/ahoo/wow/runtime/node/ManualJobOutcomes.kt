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

import me.ahoo.wow.kernel.ProcessorBinding
import java.time.Instant

/**
 * What one job instance's manual run came to ([ScheduleOps.runJob]): a status, its commands, why, and whether the run
 * was [refused] (a full run of the due slot of a job of several handlers), nothing run.
 */
internal class InstanceOutcome(
    val status: TriggerStatus,
    val commands: List<TriggeredCommand> = emptyList(),
    val filteredOut: Int = 0,
    val reason: String? = null,
    val refused: Boolean = false,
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
 * The outcomes of the handlers of one job instance's manual run, in the order they ran ([add]), out of [handlers]
 * bound to the job.
 */
internal class HandlerRuns(private val handlers: Int) {
    private val runs = ArrayList<Pair<ProcessorBinding<*>, InstanceOutcome>>(handlers)

    fun add(binding: ProcessorBinding<*>, outcome: InstanceOutcome) {
        runs += binding to outcome
    }

    /** The commands of the handlers that ran, in the order they ran. */
    fun commands(): List<TriggeredCommand> = runs.flatMap { it.second.commands }

    fun filteredOut(): Int = runs.sumOf { it.second.filteredOut }

    /**
     * The instance's outcome: failed when a handler failed, naming each that did when the job has several, executed
     * when a handler executed a command, no work otherwise.
     */
    fun outcome(): InstanceOutcome {
        val failed = runs.filter { it.second.status == TriggerStatus.FAILED }
        val status = when {
            failed.isNotEmpty() -> TriggerStatus.FAILED
            runs.any { it.second.status == TriggerStatus.EXECUTED } -> TriggerStatus.EXECUTED
            else -> TriggerStatus.NO_WORK
        }
        val reason = when {
            failed.isEmpty() -> null
            handlers == 1 -> failed.single().second.reason
            else -> failed.joinToString(" ") { (binding, outcome) ->
                "Handler '${binding.name}' failed: ${outcome.reason ?: "no reason given."}"
            }
        }
        return InstanceOutcome(status, commands(), filteredOut(), reason)
    }
}

/**
 * How many of a run's several instances were refused and how many ran, before the first failure's reason: none of
 * the run's instances is named by that reason but the first that failed.
 */
private fun refusedCount(job: String, outcomes: List<InstanceOutcome>): String {
    val refused = outcomes.count { it.refused }
    if (refused == 0 || outcomes.size == 1) {
        return ""
    }
    val ran = outcomes.count {
        !it.refused && it.status != TriggerStatus.DISABLED && it.status != TriggerStatus.IN_PROGRESS
    }
    return "$refused of ${outcomes.size} instances of job '$job' were refused and $ran ran. "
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
        ?.let { refusedCount(job, outcomes) + it }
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
