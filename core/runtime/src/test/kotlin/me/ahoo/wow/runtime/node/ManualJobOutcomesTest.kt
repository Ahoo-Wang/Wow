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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A manual run's answer: due-slot tick dispatch, mixed sharded runs (#9026, #8995), and runs where some instances were
 * held as being run elsewhere (#9014), failed, disabled, or kept from running by a store that was out (#10353).
 */
class ManualJobOutcomesTest {
    /**
     * The answer of a run of as many instances as [outcomes], or of these and [notRun] more that a store, which failed
     * with [unavailable], kept from running: `pair~0`, `pair~1` and so on.
     */
    private fun answerOf(vararg outcomes: InstanceOutcome, notRun: Int = 0, unavailable: String? = null) =
        jobTriggerResultOf(
            "shop",
            "pair",
            "(0)",
            Instant.EPOCH,
            InstanceRuns(
                List(outcomes.size + notRun) { ScheduleJobModel.refOf("shop", "pair~$it") },
                outcomes.toList(),
                unavailable,
            ),
        )

    /** Its reason is meant for a run of it alone: whoever follows it after a run of all sends the others' work again. */
    private val held = InstanceOutcome(
        TriggerStatus.IN_PROGRESS,
        reason = "Shard 3 is being run. Nothing was run. Run the job again once it has.",
    )
    private val disabled = InstanceOutcome(TriggerStatus.DISABLED, reason = "Job 'pair' is disabled.")

    @Test
    fun `a due-slot dispatched run answers dispatched with its tick command and no reason when all instances dispatched`() {
        val tick = TriggeredCommand("t#1", ScheduleJobs.TICK_JOB, JOB_REF, CommandOutcomeStatus.COMMITTED, version = 2)
        val answer = answerOf(InstanceOutcome(TriggerStatus.DISPATCHED, listOf(tick)))
        answer.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        answer.commands.assert().containsExactly(tick)
        answer.reason.assert().isNull()
    }

    @Test
    fun `a sharded run mixing due-slot dispatch, in-process execution, and held instances reports all counts`() {
        val tick = TriggeredCommand("t#1", ScheduleJobs.TICK_JOB, JOB_REF, CommandOutcomeStatus.COMMITTED, version = 2)
        val derived = TriggeredCommand("c1", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)
        val answer = answerOf(
            InstanceOutcome(TriggerStatus.DISPATCHED, listOf(tick)),
            InstanceOutcome(TriggerStatus.EXECUTED, listOf(derived)),
            held,
        )
        answer.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        answer.commands.assert().containsExactly(tick, derived)
        answer.reason.assert().isEqualTo(
            "1 of 3 instances of job 'pair' dispatched their due slot tick to subscriptions and 1 ran in-process. " +
                "1 of 3 instances of job 'pair' (pair~2) $HELD $ALONE",
        )

        val dispatchedAndNoWork = answerOf(
            InstanceOutcome(TriggerStatus.DISPATCHED, listOf(tick)),
            InstanceOutcome(TriggerStatus.NO_WORK),
        )
        dispatchedAndNoWork.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        dispatchedAndNoWork.reason.assert().isEqualTo(
            "1 of 2 instances of job 'pair' dispatched their due slot tick to subscriptions and 1 ran in-process.",
        )
    }

    @Test
    fun `a dispatched run with held instances reports how many were held`() {
        val tick = TriggeredCommand("t#1", ScheduleJobs.TICK_JOB, JOB_REF, CommandOutcomeStatus.COMMITTED, version = 2)
        val answer = answerOf(InstanceOutcome(TriggerStatus.DISPATCHED, listOf(tick)), held)
        answer.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        answer.commands.assert().containsExactly(tick)
        answer.reason.assert().isEqualTo("1 of 2 instances of job 'pair' (pair~1) $HELD $ALONE")
    }

    @Test
    fun `a tick that made no change answers no-work preserving its TickJob command and reason`() {
        val unchanged = TriggeredCommand("t#1", ScheduleJobs.TICK_JOB, JOB_REF, CommandOutcomeStatus.UNCHANGED)
        val outcome = InstanceOutcome(
            status = TriggerStatus.NO_WORK,
            commands = listOf(unchanged),
            reason = "Job 'pair' tick for slot 1 made no change.",
        )
        val answer = answerOf(outcome)
        answer.status.assert().isEqualTo(TriggerStatus.NO_WORK)
        answer.commands.assert().containsExactly(unchanged)
        answer.reason.assert().isEqualTo("Job 'pair' tick for slot 1 made no change.")
    }

    @Test
    fun `lostTick reason explains that the tick shares the slot request id for deduplication`() {
        val job = ScheduleJob("pair", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val reason = ManualRunReasons.lostTick(job, JOB_REF)
        reason.assert().contains("lost the claim of its tick timer")
        reason.assert().contains("deduplicates")
    }

    @Test
    fun `a run whose other instances ran says how many were held, and why`() {
        val command = TriggeredCommand("c1", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)

        val answer = answerOf(InstanceOutcome(TriggerStatus.EXECUTED, listOf(command)), held)

        answer.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        answer.commands.assert().containsExactly(command)
        answer.reason.assert().isEqualTo("1 of 2 instances of job 'pair' (pair~1) $HELD $ALONE")
    }

    @Test
    fun `a run whose other instances derived nothing says how many were held before it`() {
        val answer = answerOf(InstanceOutcome(TriggerStatus.NO_WORK), held)

        answer.status.assert().isEqualTo(TriggerStatus.NO_WORK)
        answer.reason.assert().isEqualTo(
            "1 of 2 instances of job 'pair' (pair~1) $HELD $ALONE Job 'pair' derived no commands.",
        )
    }

    @Test
    fun `a run that held none gives no such count`() {
        answerOf(InstanceOutcome(TriggerStatus.NO_WORK)).reason.assert().isEqualTo("Job 'pair' derived no commands.")
        val command = TriggeredCommand("c1", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)
        answerOf(InstanceOutcome(TriggerStatus.EXECUTED, listOf(command))).reason.assert().isNull()
    }

    private fun failed(reason: String?, vararg commands: TriggeredCommand) =
        InstanceOutcome(TriggerStatus.FAILED, commands.toList(), reason = reason)

    @Test
    fun `a failed run says how many instances failed and which, which were not run, and every command sent`() {
        val sent = TriggeredCommand("c1", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)
        val broken = TriggeredCommand(
            "c2",
            "shop.stock.ReceiveStock",
            REF,
            CommandOutcomeStatus.FAILED,
            error = ErrorInfo("shop.broke", "It broke."),
        )
        val ran = InstanceOutcome(TriggerStatus.EXECUTED, listOf(sent))
        val down = "The log is unavailable."
        listOf(
            // The job's only instance: its own reason, as it is.
            answerOf(failed("No history")) to "No history",
            answerOf(ran, failed("No history"), failed("Other", sent), InstanceOutcome(TriggerStatus.NO_WORK)) to
                "2 of 4 instances of job 'pair' (pair~1, pair~2) failed, the first with: No history.",
            answerOf(failed("No history."), held, ran, held) to
                "1 of 4 instances of job 'pair' (pair~0) failed, the first with: No history. " +
                "2 of 4 instances of job 'pair' (pair~1, pair~3) $HELD $ALONE",
            answerOf(ran, failed(null, sent, broken), disabled) to
                "1 of 3 instances of job 'pair' (pair~1) failed, the first with: It broke. " +
                "1 of 3 instances of job 'pair' (pair~2) are disabled.",
            answerOf(*Array(12) { failed("No history") }) to
                "12 of 12 instances of job 'pair' (pair~0, pair~1, pair~2, pair~3, pair~4, pair~5, pair~6, " +
                "pair~7, pair~8, pair~9 and 2 more) failed, the first with: No history.",
            answerOf(ran, notRun = 2, unavailable = down) to
                "2 of 3 instances of job 'pair' (pair~1, pair~2) were not run, a store being unavailable: $down $ALONE",
            answerOf(ran, held, held, notRun = 1, unavailable = down) to
                "2 of 4 instances of job 'pair' (pair~1, pair~2) $HELD " +
                "1 of 4 instances of job 'pair' (pair~3) were not run, a store being unavailable: $down $ALONE",
        ).forEach { (answer, reason) ->
            answer.reason.assert().isEqualTo(reason)
            answer.status.assert().describedAs(reason).isEqualTo(TriggerStatus.FAILED)
        }
        answerOf(ran, failed("Other", sent), notRun = 1, unavailable = down).commands.assert()
            .containsExactly(sent, sent)
    }

    @Test
    fun `a store that is out is thrown after instances held or disabled alone, and told once one has run`() = runBlocking {
        val job = ScheduleJob("pair", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val targets = List(3) { ScheduleJobModel.refOf("shop", "pair~$it") to it }

        // The job's three instances, the store out at the one after [before].
        suspend fun run(before: List<InstanceOutcome>) =
            runInstances(job, targets, RuntimeFailures.DEFAULT) { _, partition ->
                before.getOrNull(partition!!) ?: throw StorageUnavailableException("The log is unavailable.")
            }
        listOf(emptyList(), listOf(held), listOf(disabled), listOf(held, disabled)).forEach { before ->
            assertThrows<StorageUnavailableException>("${before.map { it.status }}") {
                runBlocking { run(before) }
            }
        }
        listOf(TriggerStatus.NO_WORK, TriggerStatus.EXECUTED, TriggerStatus.DISPATCHED, TriggerStatus.FAILED).forEach {
            val runs = run(listOf(held, InstanceOutcome(it)))
            runs.outcomes.map { outcome -> outcome.status }.assert().containsExactly(TriggerStatus.IN_PROGRESS, it)
            runs.unavailable.assert().describedAs("$it").isNotNull()
        }
    }

    @Test
    fun `ownOutcome captures local timeouts and non-fatal Errors while rethrowing fatals and caller cancellation (#10514)`() =
        runBlocking {
            val job = ScheduleJob("pair", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
            val targets = List(3) { ScheduleJobModel.refOf("shop", "pair~$it") to it }
            val ran = TriggeredCommand("c0", "shop.stock.ReceiveStock", REF, CommandOutcomeStatus.COMMITTED)

            val runs = runInstances(job, targets, RuntimeFailures.DEFAULT) { _, partition ->
                when (partition) {
                    0 -> InstanceOutcome(TriggerStatus.EXECUTED, listOf(ran))
                    1 -> withTimeout(10.milliseconds) {
                        delay(5.seconds)
                        InstanceOutcome(TriggerStatus.NO_WORK)
                    }

                    else -> throw NotImplementedError("unimplemented shard")
                }
            }
            runs.outcomes.map { it.status }.assert().containsExactly(
                TriggerStatus.EXECUTED,
                TriggerStatus.FAILED,
                TriggerStatus.FAILED,
            )
            runs.outcomes[1].reason.assert().contains(TimeoutCancellationException::class.java.name)
            runs.outcomes[2].reason.assert().contains(NotImplementedError::class.java.name)

            assertThrows<OutOfMemoryError> {
                runBlocking {
                    ownOutcome(job, JOB_REF, RuntimeFailures.DEFAULT) { throw OutOfMemoryError("fatal") }
                }
            }
            var returned = false
            val cancelled = runCatching {
                runBlocking {
                    ownOutcome(job, JOB_REF, RuntimeFailures.DEFAULT) {
                        coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                        throw CancellationException("caller cancelled")
                    }
                    returned = true
                }
            }.exceptionOrNull()
            cancelled.assert().isInstanceOf(CancellationException::class.java)
            returned.assert().isFalse()
            Unit
        }

    private companion object {
        const val HELD = "were not run, held by another run or an earlier tick, which may be doing their work and " +
            "which each names when it is run alone."
        const val ALONE = "Run what is still missing alone, by `partition`: a run of the whole job runs the others " +
            "again."
        val REF = AggregateType("shop", "stock").ref("(0)", "s-1")
        val JOB_REF = ScheduleJobModel.refOf("shop", "pair")
    }
}
