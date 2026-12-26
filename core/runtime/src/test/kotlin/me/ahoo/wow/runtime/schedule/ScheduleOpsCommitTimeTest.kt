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

package me.ahoo.wow.runtime.schedule

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end regression tests for #11369: `run-job` and `fire-timer` with a simulated future or past `now` propagate
 * `now` to `DecideScope.now` while keeping physical `EventStreamRecord.commitTime` on the node's real wall clock so
 * subsequent real-clock commands never break `SnapshotRecord` (`firstEventTime <= lastEventTime`).
 */
class ScheduleOpsCommitTimeTest {
    data class OpenReport(val title: String)
    data class ApproveReport(val note: String)
    data class ReportOpened(val title: String, val decidedAt: Long)
    data class ReportApproved(val note: String, val decidedAt: Long)
    class ReportState {
        var title: String = ""
        var createdAt: Long = 0
        var approvedNote: String? = null
        var approvedAt: Long? = null
    }

    data class ArmTrigger(val reportId: String)
    data class TriggerArmed(val reportId: String)
    class TriggerState {
        var reportId: String = ""
    }

    private val reportType = AggregateType(CONTEXT, "report")
    private val triggerType = AggregateType(CONTEXT, "trigger")
    private val reportModel: AggregateModel<ReportState> = aggregate(CONTEXT, "report") {
        initial { ReportState() }
        lifecycle()
        decide<OpenReport>(Creation.REQUIRED) { _, body -> Decision.events(ReportOpened(body.title, now)) }
        decide<ApproveReport> { _, body -> Decision.events(ReportApproved(body.note, now)) }
        evolve<ReportOpened> {
            title = it.title
            createdAt = it.decidedAt
        }
        evolve<ReportApproved> {
            approvedNote = it.note
            approvedAt = it.decidedAt
        }
    }
    private val triggerModel: AggregateModel<TriggerState> = aggregate(CONTEXT, "trigger") {
        initial { TriggerState() }
        lifecycle()
        decide<ArmTrigger>(Creation.REQUIRED) { _, body ->
            val target = reportType.ref(command.ref.tenantId, body.reportId)
            schedule(CREATE_REPORT_KEY, ScheduleRule.after(30.minutes), OpenReport("from-timer"), target)
            Decision.events(TriggerArmed(body.reportId))
        }
        evolve<TriggerArmed> { reportId = it.reportId }
    }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun manifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "report",
                        state = StateManifest(Manifest.schemaRef("ReportState")),
                        commands = listOf(
                            CommandManifest(
                                "OpenReport",
                                schema = Manifest.schemaRef("OpenReport"),
                                creation = Creation.REQUIRED,
                            ),
                            CommandManifest("ApproveReport", schema = Manifest.schemaRef("ApproveReport")),
                        ),
                        events = listOf(
                            EventManifest("ReportOpened", schema = Manifest.schemaRef("ReportOpened")),
                            EventManifest("ReportApproved", schema = Manifest.schemaRef("ReportApproved")),
                        ),
                    ),
                    AggregateManifest(
                        name = "trigger",
                        state = StateManifest(Manifest.schemaRef("TriggerState")),
                        commands = listOf(
                            CommandManifest(
                                "ArmTrigger",
                                schema = Manifest.schemaRef("ArmTrigger"),
                                creation = Creation.REQUIRED,
                            ),
                        ),
                        events = listOf(
                            EventManifest("TriggerArmed", schema = Manifest.schemaRef("TriggerArmed")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "ReportState" to mapOf("type" to "object", "x-wow-class" to ReportState::class.java.name),
            "OpenReport" to mapOf("type" to "object", "x-wow-class" to OpenReport::class.java.name),
            "ApproveReport" to mapOf("type" to "object", "x-wow-class" to ApproveReport::class.java.name),
            "ReportOpened" to mapOf("type" to "object", "x-wow-class" to ReportOpened::class.java.name),
            "ReportApproved" to mapOf("type" to "object", "x-wow-class" to ReportApproved::class.java.name),
            "TriggerState" to mapOf("type" to "object", "x-wow-class" to TriggerState::class.java.name),
            "ArmTrigger" to mapOf("type" to "object", "x-wow-class" to ArmTrigger::class.java.name),
            "TriggerArmed" to mapOf("type" to "object", "x-wow-class" to TriggerArmed::class.java.name),
        ),
    )

    private fun node(
        backends: TimedBackends,
        clock: Clock,
        handlers: List<ProcessorBinding<*>> = emptyList(),
    ): ServiceNode = ServiceNode(
        SERVICE,
        "n1",
        "n1.internal:9090",
        listOf(reportModel, triggerModel),
        manifest(),
        backends,
        channel,
        clock = clock,
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
        ),
        subscriptions = SubscriptionBindings(mapOf(CONTEXT to handlers)),
        contracts = ContractDirectory(manifest()),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun ServiceNode.send(ref: AggregateRef, body: Any) {
        val ctx = context(CONTEXT)
        val model = ctx.models.first { it.type == ref.type }
        val id = "${ref.id}-${body.javaClass.simpleName}-${System.nanoTime()}"
        val result = ctx.coordinator.execute(
            model,
            Command(id, id, ref, body, operator = Operator("admin", ref.tenantId), wait = WaitPlan.COMMITTED),
        )
        result.error.assert().isNull()
    }

    @Test
    fun `runJob with future now creating an aggregate should let SnapshotSubscription advance on next real-clock command`(): Unit =
        runBlocking {
            val realNow = Instant.parse("2026-10-01T00:00:00Z")
            val futureNow = realNow.plusMillis(8.days.inWholeMilliseconds)
            val reportRef = reportType.ref(Caller.DEFAULT_TENANT, "rpt-future-job")
            val job = ScheduleJob("patrol", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Patrol",
                "patrol",
                job,
                derives = listOf(OpenReport::class.java),
            ) { _, _ ->
                listOf(OpenReport("overdue-check").toCommandRequest(reportRef))
            }
            val backends = TimedBackends()
            val n = node(backends, Clock.fixed(realNow, ZoneOffset.UTC), listOf(handler))
            n.start()
            eventually {
                n.context(CONTEXT).backends.timers!!.find(
                    ScheduleJobModel.refOf(CONTEXT, "patrol"),
                    ScheduleJobs.TICK_KEY,
                ) != null
            }

            // 1. Manual runJob with future now creates v1 of reportRef.
            val triggered = n.schedules.runJob(RunJobRequest(CONTEXT, "patrol", now = futureNow))
            triggered.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            triggered.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)

            // 2. Follow-up real-clock command commits v2 immediately at realNow.
            n.send(reportRef, ApproveReport("ok"))

            // 3. SnapshotSubscription must advance cleanly to v2 with firstEventTime <= lastEventTime.
            val snapshots = n.context(CONTEXT).backends.primarySnapshots!!
            eventually { snapshots.load(reportRef)?.version == 2 }
            val snap = snapshots.load(reportRef)!!
            snap.firstEventTime.assert().isEqualTo(realNow.toEpochMilli())
            snap.lastEventTime.assert().isEqualTo(realNow.toEpochMilli())
            n.context(CONTEXT).backends.ledger.list(SubscriptionId(CONTEXT, SystemSubscriptions.SNAPSHOT))
                .assert().isEmpty()

            // Domain state still observed futureNow during v1 creation and realNow during v2 approval.
            val state = n.context(CONTEXT).kernel.stateAt(reportModel, reportRef, realNow)!!.state as ReportState
            state.createdAt.assert().isEqualTo(futureNow.toEpochMilli())
            state.approvedAt.assert().isEqualTo(realNow.toEpochMilli())
            state.approvedNote.assert().isEqualTo("ok")
        }

    @Test
    fun `fireTimer with future now creating a target aggregate should let SnapshotSubscription advance on next real-clock command`(): Unit =
        runBlocking {
            val realNow = Instant.parse("2026-10-01T00:00:00Z")
            val futureNow = realNow.plusMillis(8.days.inWholeMilliseconds)
            val triggerRef = triggerType.ref("t1", "trig-1")
            val reportRef = reportType.ref("t1", "rpt-future-timer")
            val backends = TimedBackends()
            val n = node(backends, Clock.fixed(realNow, ZoneOffset.UTC))
            n.start()

            n.send(triggerRef, ArmTrigger(reportRef.id))
            eventually {
                n.context(CONTEXT).backends.timers!!.find(triggerRef, CREATE_REPORT_KEY)?.status == TimerStatus.PENDING
            }

            // 1. Manual fireTimer with future now creates v1 of reportRef.
            val fired = n.schedules.fireTimer(FireTimerRequest(triggerRef, CREATE_REPORT_KEY, now = futureNow))
            fired.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            fired.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)

            // 2. Follow-up real-clock command commits v2 at realNow.
            n.send(reportRef, ApproveReport("after-timer"))

            // 3. SnapshotSubscription advances cleanly to v2 without IllegalArgumentException.
            val snapshots = n.context(CONTEXT).backends.primarySnapshots!!
            eventually { snapshots.load(reportRef)?.version == 2 }
            val snap = snapshots.load(reportRef)!!
            snap.firstEventTime.assert().isEqualTo(realNow.toEpochMilli())
            snap.lastEventTime.assert().isEqualTo(realNow.toEpochMilli())
            n.context(CONTEXT).backends.ledger.list(SubscriptionId(CONTEXT, SystemSubscriptions.SNAPSHOT))
                .assert().isEmpty()

            val state = n.context(CONTEXT).kernel.stateAt(reportModel, reportRef, realNow)!!.state as ReportState
            state.createdAt.assert().isEqualTo(futureNow.toEpochMilli())
            state.approvedAt.assert().isEqualTo(realNow.toEpochMilli())
        }

    @Test
    fun `runJob with past historical now on an existing aggregate should keep snapshot commit times monotonic`(): Unit =
        runBlocking {
            val realNow = Instant.parse("2026-10-15T00:00:00Z")
            val historicalNow = Instant.parse("2026-10-10T00:00:00Z")
            val reportRef = reportType.ref(Caller.DEFAULT_TENANT, "rpt-backfill")
            val job = ScheduleJob("backfill", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Backfill",
                "backfill",
                job,
                derives = listOf(ApproveReport::class.java),
            ) { _, _ ->
                listOf(ApproveReport("backfilled").toCommandRequest(reportRef))
            }
            val backends = TimedBackends()
            val n = node(backends, Clock.fixed(realNow, ZoneOffset.UTC), listOf(handler))
            n.start()
            eventually {
                n.context(CONTEXT).backends.timers!!.find(
                    ScheduleJobModel.refOf(CONTEXT, "backfill"),
                    ScheduleJobs.TICK_KEY,
                ) != null
            }

            // 1. Existing aggregate created at realNow (firstEventTime = Oct 15).
            n.send(reportRef, OpenReport("existing"))
            val snapshots = n.context(CONTEXT).backends.primarySnapshots!!
            eventually { snapshots.load(reportRef)?.version == 1 }

            // 2. Historical backfill runJob with now = Oct 10 (< firstEventTime) updates reportRef to v2.
            val triggered = n.schedules.runJob(RunJobRequest(CONTEXT, "backfill", now = historicalNow))
            triggered.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            triggered.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)

            // 3. SnapshotSubscription advances cleanly to v2 with firstEventTime <= lastEventTime.
            eventually { snapshots.load(reportRef)?.version == 2 }
            val snap = snapshots.load(reportRef)!!
            snap.firstEventTime.assert().isEqualTo(realNow.toEpochMilli())
            snap.lastEventTime.assert().isEqualTo(realNow.toEpochMilli())
            n.context(CONTEXT).backends.ledger.list(SubscriptionId(CONTEXT, SystemSubscriptions.SNAPSHOT))
                .assert().isEmpty()

            val state = n.context(CONTEXT).kernel.stateAt(reportModel, reportRef, realNow)!!.state as ReportState
            state.approvedAt.assert().isEqualTo(historicalNow.toEpochMilli())
        }

    private companion object {
        const val CONTEXT = "ops"
        const val SERVICE = "ops-commit-time"
        const val CREATE_REPORT_KEY = "create-report"
    }
}
