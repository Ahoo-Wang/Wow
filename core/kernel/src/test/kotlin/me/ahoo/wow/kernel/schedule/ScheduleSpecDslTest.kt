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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.TickOrigin
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.contextOf
import me.ahoo.wow.test.scheduleSpec
import me.ahoo.wow.test.scheduleSpecTests
import me.ahoo.wow.test.stateEvent
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.time.Instant
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** The test DSL of `@OnSchedule` handlers (decision D198): enabling job instances and moving time across slots. */
class ScheduleSpecDslTest {
    data class IssueInvoices(val tenantId: String, val slot: Long, val skipped: Long = 0)
    data class Sweep(val partition: Int?, val slot: Long)
    data class Charge(val limit: Int)
    class Account(val limit: Int)

    private val account = AggregateType("billing", "account")
    private val invoice = ScheduleJob("invoice", ScheduleRule.Cron("0 0 0 1 * *"), JobScope.TENANT)
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 0 * * * *"), JobScope.SHARDED)
    private val nightly = ScheduleJob("nightly", ScheduleRule.Cron("0 0 3 * * *"))

    private val handlers = listOf(
        ProcessorBinding.schedule(
            "BillingSaga",
            "onInvoice",
            invoice,
            context = "billing",
            derives = listOf(IssueInvoices::class.java),
        ) { tick, context ->
            listOf(
                CommandRequest.to(
                    account.ref(tick.tenantId, "all"),
                    IssueInvoices(tick.tenantId, tick.slot, tick.skipped),
                )
            )
        },
        ProcessorBinding.schedule(
            "BillingSaga",
            "onSweep",
            sweep,
            context = "billing",
            derives = listOf(Sweep::class.java),
        ) { tick, context ->
            listOf(CommandRequest.to(account.ref(tick.tenantId, "sweep"), Sweep(tick.partition, tick.slot)))
        },
        ProcessorBinding.schedule("BillingSaga", "onNightly", nightly, context = "billing") { _, _ -> emptyList() },
    )

    @Test
    fun `each tenant's instance runs in its own time zone`() {
        scheduleSpec(handlers) {
            enable("invoice", tenantId = "acme", rule = JobRule(timeZone = "Asia/Shanghai"))
            enable("invoice", tenantId = "globex")
            // February 1st in Shanghai begins at 16:00 UTC on January 31st, eight hours before it does in UTC.
            advanceTime(30.days + 16.hours) {
                expectHandledBy("onInvoice")
                expectCommands(IssueInvoices("acme", 1))
            }
            advanceTime(8.hours) { expectCommands(IssueInvoices("globex", 1)) }
            ticks.map { it.tenantId }.assert().containsExactly("acme", "globex")
            ticks.first().due.assert().isEqualTo(Instant.parse("2026-01-31T16:00:00Z").toEpochMilli())
            now.assert().isEqualTo(Instant.parse("2026-02-01T00:00:00Z"))
        }
    }

    @Test
    fun `slots missed in one step are coalesced into the latest`() {
        scheduleSpec(handlers) {
            enable("invoice", tenantId = "acme")
            advanceTime(31.days) { expectCommands(IssueInvoices("acme", 1)) }
            advanceTime(120.days) { expectCommands(IssueInvoices("acme", 5, skipped = 3)) }
            instanceOf("invoice", "acme")?.ticks.assert().isEqualTo(2L)
            instanceOf("invoice", "other").assert().isNull()
            assertThrownBy<AssertionError> { advanceTime(1.days) { expectNoCommand() } }
                .hasMessageContaining("No slot")
            advanceTime(1.days)
        }
    }

    @Test
    fun `a sharded job ticks each partition's instance once per slot`() {
        scheduleSpec(handlers, partitions = 2) {
            enable("sweep")
            advanceTime(1.hours) {
                expectHandledBy("onSweep")
                expectCommands(Sweep(0, 1), Sweep(1, 1))
            }
            ticks.map { it.partition }.assert().containsExactly(0, 1)
            ticks.map { it.tenantId }.distinct().assert().containsExactly(Caller.DEFAULT_TENANT)
            instanceOf("sweep", partition = 0)?.enabled.assert().isEqualTo(true)
            instanceOf("sweep", partition = 1)?.enabled.assert().isEqualTo(true)
            reschedule("sweep", rule = JobRule("0 */30 * * * *"))
            advanceTime(30.minutes) { expectCommands(Sweep(0, 1), Sweep(1, 1)) }
            disable("sweep")
            instanceOf("sweep", partition = 0)?.enabled.assert().isEqualTo(false)
            instanceOf("sweep", partition = 1)?.enabled.assert().isEqualTo(false)
            advanceTime(2.hours)
            ticks.size.assert().isEqualTo(4)
            assertThrownBy<IllegalArgumentException> { enable("nightly", partition = 0) }
        }
    }

    @Test
    fun `a rescheduled instance runs by its new rule, a disabled one not at all`() {
        scheduleSpec(handlers) {
            enable("invoice", tenantId = "acme")
            reschedule("invoice", tenantId = "acme", rule = JobRule("0 0 0 * * *"))
            advanceTime(1.days) { expectCommands(IssueInvoices("acme", 1)) }
            disable("invoice", tenantId = "acme")
            advanceTime(40.days)
            ticks.size.assert().isEqualTo(1)
            assertThrownBy<AssertionError> { reschedule("invoice", tenantId = "acme") }
                .hasMessageContaining("refused")
            // A job instance created after the start runs from the specification's current time.
            enable("nightly")
            advanceTime(1.days) { expectHandledBy("onNightly") }
        }
    }

    @Test
    fun `a tick handed over directly reaches its job's handlers`() {
        scheduleSpec(handlers) {
            whenTick(ScheduleTick("acme", "invoice", slot = 3, due = 42, skipped = 1)) {
                expectCommands(IssueInvoices("acme", 3, 1))
                expectDeterministic()
            }
            whenTick(ScheduleTick(Caller.DEFAULT_TENANT, "sweep", slot = 1, due = 42, partition = 0)) {
                expectCommands(Sweep(0, 1))
            }
            ticks.size.assert().isEqualTo(2)
            assertThrownBy<IllegalArgumentException> { whenTick(ScheduleTick("acme", "unknown", 1, due = 42)) {} }
            assertThrownBy<IllegalArgumentException> { enable("unknown") }
        }
    }

    @Test
    fun `a job's context should be the one its generated binding names`() {
        val unbound = ProcessorBinding.schedule("BillingSaga", "onInvoice", invoice) { _, _ -> emptyList() }
        assertThrownBy<IllegalArgumentException> { scheduleSpec(listOf(unbound)) {} }
            .hasMessageContaining("name no bounded context")
        val elsewhere = ProcessorBinding.schedule("BillingSaga", "onNightly", nightly, context = "audit") { _, _ ->
            emptyList()
        }
        assertThrownBy<IllegalArgumentException> { scheduleSpec(listOf(handlers.first(), elsewhere)) {} }
            .hasMessageContaining("several contexts: [billing, audit]")
    }

    @Test
    fun `a job's handling should be retried and parked by its job's own retry`() {
        val failing = ProcessorBinding.schedule(
            "BillingSaga",
            "onInvoice",
            invoice,
            retry = HandlerRetry(maxAttempts = 2),
            context = "billing",
        ) { _, _ -> error("The ledger is busy.") }
        scheduleSpec(listOf(failing)) {
            enable("invoice", tenantId = "acme")
            advanceTime(31.days) {
                expectRetried()
                expectParked(attempt = 2)
            }
        }
    }

    @Test
    fun `a job's commands should be rejected in place or in a fork, and its reads served`() {
        val reading = ProcessorBinding.schedule(
            "BillingSaga",
            "onInvoice",
            invoice,
            context = "billing",
            derives = listOf(Charge::class.java),
        ) { tick, context ->
            val limit = context.queries.snapshots<Account>().state("all")!!.state.limit
            listOf(CommandRequest.to(account.ref(tick.tenantId, "all"), Charge(limit)))
        }
        scheduleSpec(listOf(reading)) {
            givenQueries(queries(limit = 300))
            enable("invoice", tenantId = "acme")
            advanceTime(31.days) {
                expectCommands(Charge(300))
                val charge = commands.single()
                fork("closed") { whenRejected(charge, "closed") { expectParked() } }
                whenRejected(charge, "frozen") { expectParked() }
            }
        }
    }

    @TestFactory
    fun `a schedule specification as a tree of tests`() = scheduleSpecTests(handlers) {
        enable("invoice", tenantId = "acme")
        advanceTime(31.days) { expectCommandTypes(IssueInvoices::class) }
        whenTick(ScheduleTick("acme", "invoice", 2, due = 42)) { expectCommandCount(1) }
    }

    private fun queries(limit: Int): NodeQueryApi {
        val accounts = mockk<TenantSnapshotQueries<Account>> {
            coEvery { state(any<String>()) } answers {
                Snapshot.of(account.ref("acme", firstArg()), 1, Scope.NONE, emptyMap(), false, null, 0, 0, Account(limit))
            }
        }
        val tenant = mockk<Queries> { every { snapshots(Account::class.java) } returns accounts }
        // A job's command is the server's own, so what it reads as reaches the whole tenant (Command.recordedCaller).
        return mockk { every { of(Caller.of(tenantId = "acme", tenantLevel = true)) } returns tenant }
    }

    @Test
    fun `a schedule specification needs job handlers`() {
        val saga = ProcessorBinding.saga<Any>("Other", "onEvent", null) { _, _ -> emptyList() }
        assertThrownBy<IllegalArgumentException> { scheduleSpec(listOf(saga)) {} }
    }

    @Test
    fun `a job handler is a saga handler of the job aggregate, handed its instances' ticks`(): Unit = runBlocking {
        val handler = handlers.first()
        handler.job.assert().isEqualTo(invoice)
        handler.kind.assert().isEqualTo(FunctionKind.SAGA)
        handler.stateType.assert().isEqualTo(JobState::class.java)
        handler.nullableState.assert().isFalse()
        // Its subscription reads its job's instances alone (ScheduleJobModel.instanceIds): each tick is its job's.
        val ref = ScheduleJobModel.refOf("billing", "invoice", "acme")
        val own = stateEvent(ref, JobState().apply { job = "invoice" }, JobTicked("t", 1, 0, 0))
        handler.invoke(
            own,
            contextOf(FunctionKind.SAGA, own.ref.type.context, handler.name, own, codec = EventCodec()),
        ).assert().hasSize(1)
    }

    @Test
    fun `a schedule specification's time stands still until it is moved`() {
        scheduleSpec(handlers) {
            now.assert().isEqualTo(Instant.parse("2026-01-01T00:00:00Z"))
            advanceTime(5.minutes)
            now.assert().isEqualTo(Instant.parse("2026-01-01T00:05:00Z"))
        }
    }

    @Test
    fun `schedule binding derives TickOrigin from headers or manual timer suffix`(): Unit = runBlocking {
        val seen = mutableListOf<ScheduleTick>()
        val binding = ProcessorBinding.schedule("Billing", "onInvoice", invoice) { tick, _ ->
            seen += tick
            emptyList()
        }
        val ref = ScheduleJobModel.refOf("billing", "invoice", "acme")
        val state = JobState().apply { job = "invoice" }
        val ticked = JobTicked("t", 1, 100L, 0)
        fun withOrigin(origin: String) =
            stateEvent(ref, state, ticked, headers = mapOf(ScheduleJobs.TICK_ORIGIN to origin))
        val base = stateEvent(ref, state, ticked)

        val codec = EventCodec()
        // Default: LIVE
        binding.invoke(base, contextOf(FunctionKind.SAGA, "billing", binding.name, base, codec = codec))
        // Explicit REPLAYED header
        val replayed = withOrigin(TickOrigin.REPLAYED.name)
        binding.invoke(replayed, contextOf(FunctionKind.SAGA, "billing", binding.name, replayed, codec = codec))
        // Explicit MANUAL header
        val manual = withOrigin(TickOrigin.MANUAL.name)
        binding.invoke(manual, contextOf(FunctionKind.SAGA, "billing", binding.name, manual, codec = codec))
        // Fallback: @manual timer suffix without header
        val manualSuffix = stateEvent(ref, state, JobTicked("$ref#tick@manual", 2, 200L, 0))
        binding.invoke(manualSuffix, contextOf(FunctionKind.SAGA, "billing", binding.name, manualSuffix, codec = codec))
        // Unknown header falls back to LIVE
        val unknown = withOrigin("UNKNOWN")
        binding.invoke(unknown, contextOf(FunctionKind.SAGA, "billing", binding.name, unknown, codec = codec))

        seen.map { it.origin }.assert().containsExactly(
            TickOrigin.LIVE,
            TickOrigin.REPLAYED,
            TickOrigin.MANUAL,
            TickOrigin.MANUAL,
            TickOrigin.LIVE,
        )
    }
}
