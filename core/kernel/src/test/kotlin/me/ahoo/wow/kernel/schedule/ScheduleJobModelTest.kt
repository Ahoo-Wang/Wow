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

package me.ahoo.wow.kernel.schedule

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobDisabled
import me.ahoo.wow.api.schedule.JobEnabled
import me.ahoo.wow.api.schedule.JobRescheduled
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** The built-in job aggregate (decision D198): enabling, rescheduling, disabling and ticking a job's instance. */
class ScheduleJobModelTest {
    private val monthly = ScheduleRule.Cron("0 0 0 1 * *")
    private val nightly = ScheduleJob("nightly", ScheduleRule.Cron("0 0 3 * * *"))
    private val invoice = ScheduleJob("invoice", monthly, JobScope.TENANT)
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
    private val model = ScheduleJobModel.model("billing", listOf(nightly, invoice, sweep))

    /** The host's own job commands, as it brings its jobs in line, and an operator's. */
    private val host = Operator.system(ScheduleJobs.COMPONENT)
    private val alice = Operator.of("alice", Caller.DEFAULT_TENANT)

    @Test
    fun `the id of a manual run is its job instance's, any other id its own`() {
        ScheduleJobModel.jobOf(ScheduleJobModel.manualRunId("nightly", "r-1")).assert().isEqualTo("nightly")
        ScheduleJobModel.jobOf(ScheduleJobModel.manualRunId("sweep~0~1", "r-1")).assert().isEqualTo("sweep~0~1")
        listOf("nightly", "sweep~0~1").forEach { ScheduleJobModel.jobOf(it).assert().isEqualTo(it) }
    }

    @Test
    fun `a job is named plainly, by a rule that runs`() {
        assertThrownBy<IllegalArgumentException> { ScheduleJob("night ly", monthly) }
        assertThrownBy<IllegalArgumentException> { ScheduleJob("x", ScheduleRule.Cron("nonsense")) }
        assertThrownBy<IllegalArgumentException> {
            ScheduleJobModel.model(
                "billing",
                listOf(nightly, nightly.copyWith())
            )
        }
        model.type.assert().isEqualTo(ScheduleJobs.typeOf("billing"))
    }

    @Test
    fun `enabling a SYSTEM job creates its instance and schedules its tick`() {
        aggregateSpec(model, id = "nightly", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("nightly")) {
                expectEvents(JobEnabled("nightly", nightly.rule))
                expectScheduled(ScheduleJobs.TICK_KEY, TickJob(), nightly.rule)
                expectState {
                    job.assert().isEqualTo("nightly")
                    enabled.assert().isTrue()
                    override.assert().isNull()
                }
            }
            whenCommand(EnableJob("nightly")) { expectUnchanged() }
        }
    }

    @Test
    fun `a job instance ticks slot after slot, and a monthly one coalesces the months it missed`() {
        aggregateSpec(model, id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice")) { expectEventTypes(JobEnabled::class) }
            // 2026-01-01: the first slot is February's.
            advanceTime(31.days) {
                expectEvent(JobTicked::class) {
                    slot.assert().isEqualTo(1L)
                    skipped.assert().isEqualTo(0L)
                    due.assert().isEqualTo(Instant.parse("2026-02-01T00:00:00Z").toEpochMilli())
                }
            }
            advanceTime(28.days) { expectEvent(JobTicked::class) { slot.assert().isEqualTo(2L) } }
            // April and May are missed: June runs, the two before it skipped.
            advanceTime(92.days) {
                expectEvent(JobTicked::class) {
                    slot.assert().isEqualTo(5L)
                    skipped.assert().isEqualTo(2L)
                    due.assert().isEqualTo(Instant.parse("2026-06-01T00:00:00Z").toEpochMilli())
                }
                expectState {
                    ticks.assert().isEqualTo(3L)
                    skipped.assert().isEqualTo(2L)
                    slot.assert().isEqualTo(5L)
                }
            }
            expectNothingDue(1.days)
        }
    }

    @Test
    fun `a catching-up job runs each slot it missed`() {
        val everySlot = ScheduleRule.Cron(monthly.expression, misfire = Misfire.CATCH_UP)
        val catchUp = ScheduleJob("invoice", everySlot, JobScope.TENANT)
        aggregateSpec(ScheduleJobModel.model("billing", listOf(catchUp)), id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice")) { expectEventTypes(JobEnabled::class) }
            advanceTime(91.days) {
                expectEvent(JobTicked::class) {
                    slot.assert().isEqualTo(3L)
                    skipped.assert().isEqualTo(0L)
                }
                expectState { ticks.assert().isEqualTo(3L) }
            }
        }
    }

    @Test
    fun `a tenant overrides the time zone and keeps the default expression`() {
        val shanghai = JobRule(timeZone = "Asia/Shanghai")
        aggregateSpec(model, id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice", shanghai)) {
                val inShanghai = ScheduleRule.Cron(monthly.expression, timeZone = "Asia/Shanghai")
                expectEvents(JobEnabled("invoice", inShanghai, shanghai))
            }
            // Midnight of February 1st in Shanghai is 16:00 UTC on January 31st.
            advanceTime(30.days + 16.hours) {
                expectEvent(JobTicked::class) {
                    due.assert().isEqualTo(Instant.parse("2026-01-31T16:00:00Z").toEpochMilli())
                }
            }
            // Enabled again without a rule, it keeps its own; rescheduled without one, it follows the default.
            whenCommand(EnableJob("invoice")) { expectUnchanged() }
            whenCommand(RescheduleJob()) {
                expectEvents(JobRescheduled(monthly))
                expectScheduled(ScheduleJobs.TICK_KEY, TickJob(), monthly)
            }
            whenCommand(RescheduleJob()) { expectUnchanged() }
            whenCommand(RescheduleJob(JobRule("0 0 0 15 * *"))) {
                expectEvents(JobRescheduled(ScheduleRule.Cron("0 0 0 15 * *"), JobRule("0 0 0 15 * *")))
            }
            whenCommand(RescheduleJob(JobRule("nonsense"))) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
    }

    @Test
    fun `disabling cancels the tick, and enabling again schedules it anew`() {
        aggregateSpec(model, id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice")) { expectEventTypes(JobEnabled::class) }
            // A tenant's disable is an operator's: held.
            whenCommand(DisableJob()) {
                expectEvents(JobDisabled(held = true))
                expectScheduleCancelled(ScheduleJobs.TICK_KEY)
                expectState { enabled.assert().isFalse() }
            }
            whenCommand(DisableJob()) { expectUnchanged() }
            expectNothingDue(60.days)
            whenCommand(RescheduleJob()) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
            whenCommand(EnableJob("invoice")) { expectEventTypes(JobEnabled::class) }
            advanceTime(31.days) { expectEventTypes(JobTicked::class) }
        }
    }

    @Test
    fun `an operator's disable is held, the host's enable leaving it so, until an operator enables it`() {
        aggregateSpec(model, id = "nightly", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("nightly"), operator = host) { expectEventTypes(JobEnabled::class) }
            whenCommand(DisableJob(), operator = alice) {
                expectEvents(JobDisabled(held = true))
                expectScheduleCancelled(ScheduleJobs.TICK_KEY)
                expectState {
                    enabled.assert().isFalse()
                    held.assert().isTrue()
                }
            }
            // The host's bringing-in-line, a node's start: neither its enable nor its disable changes it.
            whenCommand(EnableJob("nightly"), operator = host) { expectUnchanged() }
            whenCommand(DisableJob(), operator = host) {
                expectUnchanged()
                expectState { held.assert().isTrue() }
            }
            whenCommand(DisableJob(), operator = alice) { expectUnchanged() }
            whenCommand(EnableJob("nightly"), operator = alice) {
                expectEventTypes(JobEnabled::class)
                expectState {
                    enabled.assert().isTrue()
                    held.assert().isFalse()
                }
            }
        }
    }

    @Test
    fun `the host's disable is not held, its enable enabling again, and an operator's disable over it is held`() {
        aggregateSpec(model, id = "nightly", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("nightly"), operator = host) { expectEventTypes(JobEnabled::class) }
            // `wow.schedules.nightly.enabled: false`, then true again.
            whenCommand(DisableJob(), operator = host) {
                expectEvents(JobDisabled())
                expectScheduleCancelled(ScheduleJobs.TICK_KEY)
                expectState { held.assert().isFalse() }
            }
            whenCommand(EnableJob("nightly"), operator = host) {
                expectEventTypes(JobEnabled::class)
                expectState { enabled.assert().isTrue() }
            }
            // Disabled by the configuration, then by an operator: the operator's is recorded, and holds.
            whenCommand(DisableJob(), operator = host) { expectEvents(JobDisabled()) }
            whenCommand(DisableJob(), operator = alice) {
                expectEvents(JobDisabled(held = true))
                expectState { held.assert().isTrue() }
            }
            whenCommand(EnableJob("nightly"), operator = host) { expectUnchanged() }
        }
    }

    @Test
    fun `a JobDisabled stored before it said whether it is held reads as the host's`() {
        val codec = EventCodec()
        val stored = codec.encode(model, JobDisabled())
        codec.decode(model, EventRecord(stored.name, stored.revision, "{}")).assert().isEqualTo(JobDisabled())
        codec.encode(model, JobDisabled(held = true)).body.assert().isEqualTo("""{"held":true}""")
    }

    @Test
    fun `an enable that does not fit the job or its instance is rejected`() {
        aggregateSpec(model, id = "nightly", tenantId = "acme") {
            // A SYSTEM job's instance is in the default tenant.
            whenCommand(EnableJob("nightly")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
        aggregateSpec(model, id = "other", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("unknown")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
            whenCommand(EnableJob("nightly")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
            whenCommand(EnableJob("sweep")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
        aggregateSpec(model, id = "sweep~-1~0", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("sweep")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
        aggregateSpec(model, id = "sweep~0~x", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("sweep")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
        aggregateSpec(model, id = "sweep~0~0~1", tenantId = Caller.DEFAULT_TENANT) {
            whenCommand(EnableJob("sweep")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
        aggregateSpec(model, id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice", JobRule(timeZone = "Mars/Olympus"))) {
                expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID)
            }
            whenCommand(EnableJob("invoice")) { expectEventTypes(JobEnabled::class) }
            whenCommand(EnableJob("nightly")) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
        }
    }

    @Test
    fun `a rule a command carries that never runs is refused, and one the instance stored goes on as it was`() {
        val never = JobRule(cron = "0 0 0 30 2 *")
        aggregateSpec(model, id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice", never)) {
                expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) {
                    message.assert().isEqualTo(
                        "Job invoice cannot run by $never: \"0 0 0 30 2 *\" in UTC names no time that ever comes.",
                    )
                }
            }
            whenCommand(EnableJob("invoice", JobRule(cron = "0 0 0 31 4 *"))) {
                expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID)
            }
            whenCommand(EnableJob("invoice", JobRule(cron = "0 0 0 29 2 *"))) { expectEventTypes(JobEnabled::class) }
            whenCommand(RescheduleJob(never)) {
                expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) {
                    message.assert().contains("names no time that ever comes")
                }
            }
            // An unreadable rule's refusal says why too.
            whenCommand(RescheduleJob(JobRule(timeZone = "Mars/Olympus"))) {
                expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) {
                    message.assert().contains("cannot run by").contains("\"Mars/Olympus\" is not a time zone")
                }
            }
        }
        // An override that never runs, stored before this check: every start's EnableJob, which carries no rule, is a
        // no-op, as it was. A job's default that never runs is no refusal either: the start warns about it.
        aggregateSpec(model, id = "nightly", tenantId = Caller.DEFAULT_TENANT) {
            given(JobEnabled("nightly", never.over(nightly.rule), never))
            whenCommand(EnableJob("nightly")) { expectUnchanged() }
        }
        ScheduleJob("off", ScheduleRule.Cron("0 0 0 30 2 *")).rule.expression.assert().isEqualTo("0 0 0 30 2 *")
    }

    @Test
    fun `a sharded job has an instance per partition, in that partition`() {
        val refs = (0 until 4).map { ScheduleJobModel.shardRef("billing", "sweep", it, 4) }
        refs.map { Partitioner.partitionOf(it, 4) }.assert().containsExactly(0, 1, 2, 3)
        refs.forEach { it.id.assert().startsWith("sweep~") }
        // Its subscription reads these instances alone; another job's, its one instance in each tenant.
        ScheduleJobModel.instanceIds("billing", sweep, 4).assert().containsExactlyElementsOf(refs.map { it.id })
        ScheduleJobModel.instanceIds("billing", invoice, 4).assert().containsExactly("invoice")
        ScheduleJobModel.instanceIds("billing", nightly, 4).assert().containsExactly("nightly")
        assertThrownBy<IllegalArgumentException> { ScheduleJobModel.shardRef("billing", "sweep", 4, 4) }
        val ref = refs[1]
        aggregateSpec(model, id = ref.id, tenantId = ref.tenantId) {
            whenCommand(EnableJob("sweep")) {
                expectEvents(JobEnabled("sweep", sweep.rule, partition = 1))
                expectState { partition.assert().isEqualTo(1) }
            }
            // Every five minutes from 00:05: at 05:00 the sixtieth slot runs, the 59 before it coalesced.
            advanceTime(5.hours) {
                expectEvent(JobTicked::class) {
                    slot.assert().isEqualTo(60L)
                    skipped.assert().isEqualTo(59L)
                }
            }
        }
        ScheduleJobModel.refOf("billing", "nightly").tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
    }

    @Test
    fun `a tick only of the instance's schedule, newer than the last, ticks`() {
        aggregateSpec(model, id = "invoice", tenantId = "acme") {
            whenCommand(EnableJob("invoice")) { expectEventTypes(JobEnabled::class) }
            whenCommand(TickJob()) { expectRejected(FrameworkCodes.SCHEDULE_JOB_INVALID) }
            val timer = "${ScheduleJobModel.refOf("billing", "invoice", "acme")}#tick@1"
            whenCommand(TickJob(), headers = ScheduleContext(timer, "tick", 2, 7).headers()) {
                expectEvents(JobTicked(timer, 2, 7, 0))
            }
            // The same slot again, or an older one: nothing.
            whenCommand(TickJob(), headers = ScheduleContext(timer, "tick", 2, 7).headers()) { expectUnchanged() }
            whenCommand(TickJob(), headers = ScheduleContext(timer, "tick", 1, 5).headers()) { expectUnchanged() }
            // A timer of an earlier version: stale; of a later one, a reschedule's: ticks.
            whenCommand(TickJob(), headers = ScheduleContext("$timer-x@0", "tick", 9, 9).headers()) {
                expectUnchanged()
            }
            val later = "${ScheduleJobModel.refOf("billing", "invoice", "acme")}#tick@5"
            whenCommand(TickJob(), headers = ScheduleContext(later, "tick", 1, 9, 0).headers()) {
                expectEvents(JobTicked(later, 1, 9, 0))
            }
            whenCommand(DisableJob()) { expectEventTypes(JobDisabled::class) }
            whenCommand(TickJob(), headers = ScheduleContext(later, "tick", 2, 10).headers()) { expectUnchanged() }
        }
    }

    @Test
    fun `an instance that follows the default follows its change from its next tick`(): Unit = runBlocking {
        val codec = EventCodec()
        val kernel = Kernel(InMemoryEventLog(partitions = 1), codec, clock = { 1_000 })
        val ref = ScheduleJobModel.refOf("billing", "invoice", "acme")
        val shanghai = JobRule(timeZone = "Asia/Shanghai")
        kernel.execute(model, Command("c-1", "r-1", ref, EnableJob("invoice", shanghai)))
        val timer = "$ref#tick@1"
        val tick = Command("c-2", "r-2", ref, TickJob(), headers = ScheduleContext(timer, "tick", 1, 900).headers())
        // The node's default is now on the 15th: the instance keeps its own time zone over it.
        val changed = ScheduleJob("invoice", ScheduleRule.Cron("0 0 0 15 * *"), JobScope.TENANT)
        val outcome = kernel.execute(ScheduleJobModel.model("billing", listOf(changed)), tick)
        val committed = outcome as CommandOutcome.Committed
        val rule = ScheduleRule.Cron("0 0 0 15 * *", "Asia/Shanghai")
        committed.stream.events.map { codec.decode(model, it) }.assert().containsExactly(
            JobTicked(timer, 1, 900, 0),
            JobRescheduled(rule, shanghai),
            ScheduleSet(ScheduleJobs.TICK_KEY, rule, ref, ScheduleJobs.TICK_JOB, commandOf()),
        )
        // A node without a non-sharded job commits nothing and fails with UnknownScheduleJobException (#10420).
        val next = Command("c-3", "r-3", ref, TickJob(), headers = ScheduleContext(timer, "tick", 2, 950).headers())
        assertThrownBy<UnknownScheduleJobException> {
            runBlocking { kernel.execute(ScheduleJobModel.model("billing", emptyList()), next) }
        }.isInstanceOfSatisfying(UnknownScheduleJobException::class.java) {
            it.ref.assert().isEqualTo(ref)
            it.job.assert().isEqualTo("invoice")
        }
        // Nothing was committed on the failed tick, so the instance stays enabled.
        val streamsAfterFailed = kernel.execute(
            ScheduleJobModel.model("billing", listOf(changed)),
            Command("c-4", "r-4", ref, TickJob(), headers = ScheduleContext(timer, "tick", 2, 950).headers()),
        ) as CommandOutcome.Committed
        streamsAfterFailed.stream.events.map { codec.decode(model, it) }.assert()
            .containsExactly(JobTicked(timer, 2, 950, 0))
        // A node without a SHARDED job still cleans it up at its next tick, since the next owner enables it.
        val shardRef = ScheduleJobModel.shardRef("billing", "sweep", 0, 1)
        kernel.execute(model, Command("c-5", "r-5", shardRef, EnableJob("sweep")))
        val shardTimer = "$shardRef#tick@1"
        val shardTick = Command(
            "c-6",
            "r-6",
            shardRef,
            TickJob(),
            headers = ScheduleContext(shardTimer, "tick", 1, 960).headers(),
        )
        val emptyModel = ScheduleJobModel.model("billing", emptyList())
        val disabled = kernel.execute(emptyModel, shardTick) as CommandOutcome.Committed
        disabled.stream.events.map { codec.decode(model, it) }.assert()
            .containsExactly(JobDisabled(), ScheduleCancelled(ScheduleJobs.TICK_KEY))
    }

    @Test
    fun `a timer rebuilt from the log past MAX_SKIPPED still advances slot and commits JobTicked`() {
        val minutely = ScheduleRule.Cron("0 * * * * *")
        val job = ScheduleJob("heartbeat", minutely)
        val heartbeatModel = ScheduleJobModel.model("billing", listOf(job))
        val ref = ScheduleJobModel.refOf("billing", "heartbeat")
        val setAt = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val scheduleSet = ScheduleSet.of(ScheduleJobs.TICK_KEY, minutely, ref, ScheduleJobs.TICK_JOB, commandOf())
        val originalStream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = ScheduleJobs.ENABLE_JOB,
            commitTime = setAt,
            events = listOf(EventRecord(ScheduleJobs.JOB_ENABLED, 1, "{}")),
            scope = Scope.NONE,
        )
        val rebuilt = ScheduleSlots.timerOf(originalStream, scheduleSet, partitions = 1)
        val priorSlot = 200_000L
        val priorDue = setAt + priorSlot * 60_000L
        val rebuildNow = priorDue + 60_000L + 500L
        val caught = ScheduleSlots.caughtUp(rebuilt, rebuildNow)
        caught.slot.assert().isGreaterThan(priorSlot)
        caught.skipped.assert().isEqualTo(JobTicked.MAX_SKIPPED)

        aggregateSpec(
            heartbeatModel,
            id = "heartbeat",
            tenantId = Caller.DEFAULT_TENANT,
            start = Instant.ofEpochMilli(rebuildNow),
        ) {
            given(JobEnabled("heartbeat", minutely), JobTicked(rebuilt.id, priorSlot, priorDue, 0L))
            whenCommand(TickJob(), headers = caught.context.headers()) {
                expectEvents(JobTicked(rebuilt.id, caught.slot, caught.slotDueAt, JobTicked.MAX_SKIPPED))
                expectState {
                    slot.assert().isEqualTo(caught.slot)
                    skipped.assert().isEqualTo(JobTicked.MAX_SKIPPED)
                }
            }
        }
    }

    @Test
    fun `a gapped cron timer rebuilt past MAX_SKIPPED still advances past already-run slots`() {
        // Every second of business hours on weekdays: first 100,000 slots span a weekend so average spacing is wider
        // than the long-run average; the 1-second upper bound still guarantees the rebuilt slot strictly exceeds the
        // exact 4,158,000 slots run between Thu 2026-01-01 20:00Z and Wed 2026-07-01 12:00Z.
        val businessHours = ScheduleRule.Cron("* * 9-17 * * MON-FRI")
        val job = ScheduleJob("business", businessHours)
        val businessModel = ScheduleJobModel.model("billing", listOf(job))
        val ref = ScheduleJobModel.refOf("billing", "business")
        val setAt = Instant.parse("2026-01-01T20:00:00Z").toEpochMilli()
        val scheduleSet = ScheduleSet.of(ScheduleJobs.TICK_KEY, businessHours, ref, ScheduleJobs.TICK_JOB, commandOf())
        val originalStream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = ScheduleJobs.ENABLE_JOB,
            commitTime = setAt,
            events = listOf(EventRecord(ScheduleJobs.JOB_ENABLED, 1, "{}")),
            scope = Scope.NONE,
        )
        val rebuilt = ScheduleSlots.timerOf(originalStream, scheduleSet, partitions = 1)
        val priorSlot = 4_158_000L
        val priorDue = Instant.parse("2026-07-01T11:59:59Z").toEpochMilli()
        val rebuildNow = Instant.parse("2026-07-01T12:00:00Z").toEpochMilli()
        val caught = ScheduleSlots.caughtUp(rebuilt, rebuildNow)
        caught.slot.assert().isGreaterThan(priorSlot)
        caught.slotDueAt.assert().isEqualTo(rebuildNow)
        caught.skipped.assert().isEqualTo(JobTicked.MAX_SKIPPED)

        aggregateSpec(
            businessModel,
            id = "business",
            tenantId = Caller.DEFAULT_TENANT,
            start = Instant.ofEpochMilli(rebuildNow),
        ) {
            given(JobEnabled("business", businessHours), JobTicked(rebuilt.id, priorSlot, priorDue, 0L))
            whenCommand(TickJob(), headers = caught.context.headers()) {
                expectEvents(JobTicked(rebuilt.id, caught.slot, caught.slotDueAt, JobTicked.MAX_SKIPPED))
            }
        }
    }
}

private fun commandOf(vararg fields: Pair<String, String>): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply { fields.forEach { (name, value) -> put(name, value) } }
