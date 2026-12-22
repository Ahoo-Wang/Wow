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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.runtime.subscription.StreamHandling
import me.ahoo.wow.runtime.timer.ManualTimerClaim
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes

/**
 * Whether a manual run of a job instance waits for the ticks before it (#9014). A run that does not send a due
 * slot's own tick calls the job's handlers in-process, beside nothing but its own node's gate, while each subscription
 * bound to the job handles the instance's ticks on the node that owns its partition, under that node's gate. So such a
 * run goes ahead only once every subscription bound to the job has handled the instance's last committed stream. A run
 * that took the claim of the instance's tick timer holds it, renewed, through the check and the run, so no tick is sent
 * after the check; a run that found no timer to claim (parked, fired, cancelled, or not written yet) has no such hold.
 */
internal object PriorTicks {
    /**
     * The answer of a manual run of [job] on [instanceRef] that waits, its state read as [latest], under [claim]: for
     * the tick of the claimed slot still perhaps on its way ([onItsWay]), or for the ticks before it ([waitReason]);
     * null when it goes ahead.
     */
    @Suppress("LongParameterList")
    suspend fun waiting(
        context: ContextNode,
        bindings: List<ProcessorBinding<*>>,
        job: ScheduleJob,
        instanceRef: AggregateRef,
        latest: CachedState?,
        claim: ManualTimerClaim.Held?,
    ): InstanceOutcome? {
        if (onItsWay(claim)) {
            return InstanceOutcome(TriggerStatus.IN_PROGRESS, reason = resendingReason(job, instanceRef))
        }
        val ticks = (latest?.state as? JobState)?.ticks ?: 0L
        val reason = waitReason(context, bindings, job, instanceRef, latest?.version ?: 0, ticks) ?: return null
        return InstanceOutcome(TriggerStatus.IN_PROGRESS, reason = reason)
    }

    /**
     * Why the manual run of [job] on [instanceRef] waits, or null when every one of [bindings] has handled the
     * instance's last stream: the one at [known], the version its state was read at with [ticks] ticks, or a later one
     * committed since. A subscription handles an aggregate's streams in order, so past the last stream it is past every
     * tick. An instance never ticked, by its state or by a stream since (its job enabled, say), has given no handler
     * anything to run: nothing more is read.
     * Otherwise reads, for each handler, the stream's position, its ledger and its progress: the worker's watermark on
     * the node that runs the partition, else the saved checkpoint.
     */
    @Suppress("LongParameterList")
    suspend fun waitReason(
        context: ContextNode,
        bindings: List<ProcessorBinding<*>>,
        job: ScheduleJob,
        instanceRef: AggregateRef,
        known: Int,
        ticks: Long,
    ): String? {
        val group = context.logGroups.first { instanceRef.type in it.types }
        var hasTick = ticks > 0L
        var version = known
        group.log.read(instanceRef, known + 1).collect { stream ->
            if (stream.commandType == ScheduleJobs.TICK_JOB) {
                hasTick = true
            }
            version = stream.version
        }
        if (!hasTick) {
            return null
        }
        val progress = group.subscriptions.progressOf
        for (binding in bindings) {
            when (progress.handlingOf(binding.name, instanceRef, version)) {
                StreamHandling.HANDLED -> Unit
                StreamHandling.PARKED -> return parkedReason(job, binding, instanceRef)
                StreamHandling.PENDING -> return pendingReason(job, binding, instanceRef)
                StreamHandling.UNKNOWN -> return unknownReason(job, binding, instanceRef)
            }
        }
        return null
    }

    /**
     * Whether the claimed slot's own tick may still be on its way: a send of it failed, or ended with its outcome
     * unknown (an append whose result is lost, a forward with no reply in time), and the timer, put back at the same
     * slot, records it ([Timer.attempts], or an [Timer.outcome] that is no settled one): the loop sends that slot again
     * under its own id, and a late commit of the earlier send runs the handlers through the subscriptions.
     */
    fun onItsWay(claim: ManualTimerClaim.Held?): Boolean {
        val loaded = claim?.loaded ?: return false
        return loaded.attempts > 0 || loaded.outcome.let { it != null && it !in SETTLED }
    }

    private val SETTLED = setOf(
        TimerOutcomes.COMMITTED,
        TimerOutcomes.DUPLICATE,
        TimerOutcomes.UNCHANGED,
        TimerOutcomes.REJECTED,
        TimerOutcomes.SENT,
        TimerOutcomes.EXPIRED,
        TimerOutcomes.SKIPPED,
    )

    /** Why a manual run waits when the claimed slot's own tick may still be on its way. */
    fun resendingReason(job: ScheduleJob, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}' is being run: a send of the tick of its current slot failed " +
            "or ended with its outcome unknown, so that tick may still commit, and the owner of its partition sends " +
            "the slot again under its own id once it is due. Nothing was run. Run the job again once the slot's tick has committed " +
            "(the tick timer moved on to the next slot) or the timer is parked; fire-timer on the instance's tick " +
            "timer sends the slot again now."

    private fun pendingReason(job: ScheduleJob, binding: ProcessorBinding<*>, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}' is being run: handler '${binding.name}' has not handled the " +
            "instance's last tick yet (it is running or retrying it, or has not come to it). Nothing was run, so the " +
            "two do not run the same work at once; run the job again once it has."

    private fun parkedReason(job: ScheduleJob, binding: ProcessorBinding<*>, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}' is parked under handler '${binding.name}', which has not " +
            "handled its last tick. Nothing was run. Retry or skip the instance's parked entry of subscription " +
            "'${binding.name}' under /wow/ops/parked, then run the job again."

    private fun unknownReason(job: ScheduleJob, binding: ProcessorBinding<*>, instanceRef: AggregateRef): String =
        "Job '${job.name}' instance '${instanceRef.id}': this node cannot tell whether handler '${binding.name}' " +
            "has handled the instance's last tick. Nothing was run."
}
