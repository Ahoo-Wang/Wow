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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * A manual run's answer: the refusal of a full run of the due slot of a job of several handlers says what a full run
 * leaves out (#8970); a run of several instances, some held as being run elsewhere, says so (#9014).
 */
class ManualJobOutcomesTest {
    private fun refusalOf(scope: JobScope): String {
        val job = ScheduleJob("pair", ScheduleRule.Cron("0 0 6 * * *"), scope)
        val bindings = listOf("first", "second").map { name ->
            ProcessorBinding.schedule("Jobs", name, job) { _, _ -> emptyList() }
        }
        val instance = ScheduleJobModel.refOf("shop", job.name, if (scope == JobScope.TENANT) "t1" else "(0)")
        return ManualRunReasons.refused("shop", job, bindings, instance)
    }

    @Test
    fun `for a TENANT job its tenantId selects the instance and is no filter`() {
        val reason = refusalOf(JobScope.TENANT)

        reason.assert().contains("no 'now' and no 'aggregateIds'")
        reason.assert().contains("the 'tenantId' of a TENANT job selects its instance, it filters nothing")
        reason.assert().contains("tenantId 't1'")
    }

    @Test
    fun `for a SYSTEM job its tenantId is a filter like aggregateIds`() {
        val reason = refusalOf(JobScope.SYSTEM)

        reason.assert().contains("no 'now', no 'tenantId' and no 'aggregateIds'")
        reason.assert().contains("context 'shop'")
    }

    private fun answerOf(vararg outcomes: InstanceOutcome) =
        jobTriggerResultOf("shop", "pair", "(0)", Instant.EPOCH, outcomes.toList())

    private val held = InstanceOutcome(TriggerStatus.IN_PROGRESS, reason = "Shard 3 is being run.")

    @Test
    fun `a run whose other instances ran says how many were held, and why`() {
        val command = TriggeredCommand("c1", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)

        val answer = answerOf(InstanceOutcome(TriggerStatus.EXECUTED, listOf(command)), held)

        answer.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        answer.commands.assert().containsExactly(command)
        answer.reason.assert().isEqualTo("1 of 2 instances of job 'pair' were not run: Shard 3 is being run.")
    }

    @Test
    fun `a run whose other instances derived nothing says how many were held before it`() {
        val answer = answerOf(InstanceOutcome(TriggerStatus.NO_WORK), held)

        answer.status.assert().isEqualTo(TriggerStatus.NO_WORK)
        answer.reason.assert().isEqualTo(
            "1 of 2 instances of job 'pair' were not run: Shard 3 is being run. Job 'pair' derived no commands.",
        )
    }

    @Test
    fun `a run that held none gives no such count`() {
        answerOf(InstanceOutcome(TriggerStatus.NO_WORK)).reason.assert().isEqualTo("Job 'pair' derived no commands.")
        val command = TriggeredCommand("c1", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)
        answerOf(InstanceOutcome(TriggerStatus.EXECUTED, listOf(command))).reason.assert().isNull()
    }

    private companion object {
        val REF = AggregateType("shop", "stock").ref("(0)", "s-1")
    }
}
