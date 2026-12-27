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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.TickOrigin
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.RejectionLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.StockState
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.billingContracts
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies Issue #11370: exposing `aggregateIds` on [ScheduleTick] for scoped manual `run-job` runs while preserving
 * default post-hoc target-id filtering for handlers that do not opt in, and allowing opted-in handlers
 * (`context.aggregateIdsHandled()`) to emit unassigned `@CreateAggregate`, deterministic-ID child `@CreateAggregate`,
 * and cross-context commands while always enforcing `tenantFilter`.
 */
class ScheduleOpsAggregateIdsTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val remoteInvoiceType = AggregateType("billing", "invoice")

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun node(
        name: String,
        handlers: List<ProcessorBinding<*>>,
        partitions: Int = 2,
        topics: InMemoryTopics? = null,
        contracts: ContractDirectory = billingContracts(),
        caller: CommandCaller? = null,
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(), stockModel()),
        manifest(),
        TimedBackends(partitions = partitions),
        channel,
        clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
        contracts = contracts,
        topics = topics?.let { SourceTopics(it, producer = it) },
        caller = caller,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun ServiceNode.enableTenantJob(job: String, tenantId: String) {
        val context = context(SHOP)
        val ref = ScheduleJobModel.refOf(SHOP, job, tenantId)
        val model = context.models.first { it.type == ref.type }
        val result = context.coordinator.execute(
            model,
            Command(
                "enable-$job-$tenantId",
                "enable-$job-$tenantId",
                ref,
                EnableJob.of(job),
                operator = Operator("admin", tenantId),
                wait = WaitPlan.COMMITTED,
            ),
        )
        result.error.assert().isNull()
    }

    @Test
    fun `default handler sees tick aggregateIds while post-hoc filter still drops unrelated targets and unassigned creations`(): Unit =
        runBlocking {
            val seenTicks = CopyOnWriteArrayList<ScheduleTick>()
            val job = ScheduleJob("default-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "defaultHandler",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, _ ->
                seenTicks += tick
                listOf(
                    // Matches requested id and tenant -> kept.
                    ReceiveStock(1).toCommandRequest(stockType.ref("t1", "a-1")),
                    // Unrelated target id -> dropped by post-hoc filter.
                    ReceiveStock(2).toCommandRequest(stockType.ref("t1", "child-a-1")),
                    // Unassigned @CreateAggregate -> dropped by post-hoc filter.
                    ReceiveStock(3).toCommandRequest(stockType.unassigned("t1")) { requestId("unassigned") },
                    // Cross-context command with different id -> dropped by post-hoc filter.
                    ReceiveStock(4).toCommandRequest(remoteInvoiceType.ref("t1", "inv-a-1")),
                    // Different tenant with matching id -> dropped by tenant filter.
                    ReceiveStock(5).toCommandRequest(stockType.ref("t2", "a-1")),
                )
            }
            val topics = InMemoryTopics()
            val n = node("n-default", listOf(handler), topics = topics)
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "default-job", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            seenTicks.assert().hasSize(1)
            seenTicks.single().origin.assert().isEqualTo(TickOrigin.MANUAL)
            seenTicks.single().aggregateIds.assert().containsExactly("a-1")

            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            result.filteredOut.assert().isEqualTo(4)
            result.commands.map { it.ref to it.status }.assert().containsExactly(
                stockType.ref("t1", "a-1") to CommandOutcomeStatus.COMMITTED,
            )
            topics.messages("wow.billing.commands").assert().isEmpty()
        }

    @Test
    fun `opted-in handler keeps unassigned creation, deterministic child creation, and cross-context commands while enforcing tenantFilter`(): Unit =
        runBlocking {
            val seenTicks = CopyOnWriteArrayList<ScheduleTick>()
            val job = ScheduleJob("derived-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "derivedHandler",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, context ->
                seenTicks += tick
                val sourceIds = tick.aggregateIds ?: setOf("a-1", "a-other")
                if (tick.aggregateIds != null) {
                    context.aggregateIdsHandled()
                }
                sourceIds.flatMap { sourceId ->
                    listOf(
                        // Unassigned @CreateAggregate for Aggregate B in allowed tenant -> MUST pass.
                        ReceiveStock(10).toCommandRequest(stockType.unassigned("t1")) {
                            requestId("auto-$sourceId")
                        },
                        // Deterministic-ID @CreateAggregate for Aggregate B in allowed tenant -> MUST pass.
                        ReceiveStock(20).toCommandRequest(stockType.ref("t1", "report-$sourceId")),
                        // Cross-context command in allowed tenant -> MUST pass.
                        ReceiveStock(30).toCommandRequest(remoteInvoiceType.ref("t1", "inv-$sourceId")),
                        // Wrong-tenant unassigned @CreateAggregate -> MUST STILL be dropped by tenantFilter.
                        ReceiveStock(40).toCommandRequest(stockType.unassigned("t2")) {
                            requestId("auto-t2-$sourceId")
                        },
                        // Wrong-tenant deterministic-ID command -> MUST STILL be dropped by tenantFilter.
                        ReceiveStock(50).toCommandRequest(stockType.ref("t2", "report-$sourceId")),
                        // Wrong-tenant cross-context command -> MUST STILL be dropped by tenantFilter.
                        ReceiveStock(60).toCommandRequest(remoteInvoiceType.ref("t2", "inv-$sourceId")),
                    )
                }
            }
            val topics = InMemoryTopics()
            val n = node("n-optin", listOf(handler), topics = topics)
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "derived-job", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            seenTicks.assert().hasSize(1)
            seenTicks.single().origin.assert().isEqualTo(TickOrigin.MANUAL)
            seenTicks.single().aggregateIds.assert().containsExactly("a-1")

            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            // All 3 wrong-tenant commands are filtered out; all 3 allowed-tenant derived commands execute.
            result.filteredOut.assert().isEqualTo(3)
            result.commands.assert().hasSize(3)
            result.commands.map { it.ref.tenantId }.assert().containsExactly("t1", "t1", "t1")
            result.commands[0].ref.type.assert().isEqualTo(stockType)
            result.commands[0].ref.isAssigned.assert().isTrue()
            result.commands[0].status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
            result.commands[1].ref.assert().isEqualTo(stockType.ref("t1", "report-a-1"))
            result.commands[1].status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
            result.commands[2].ref.assert().isEqualTo(remoteInvoiceType.ref("t1", "inv-a-1"))
            result.commands[2].status.assert().isEqualTo(CommandOutcomeStatus.SENT)
            topics.messages("wow.billing.commands").assert().hasSize(1)
        }

    @Test
    fun `multi-handler job isolates opt-in per handler so non-opted handler keeps post-hoc aggregateIds filter`(): Unit =
        runBlocking {
            val job = ScheduleJob("mixed-optin", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val optedIn = ProcessorBinding.schedule(
                "Jobs",
                "optedIn",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, context ->
                context.aggregateIdsHandled()
                val sourceId = tick.aggregateIds?.single() ?: "all"
                listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref("t1", "child-$sourceId")),
                    ReceiveStock(2).toCommandRequest(stockType.ref("t2", "child-$sourceId")),
                )
            }
            val defaultHandler = ProcessorBinding.schedule(
                "Jobs",
                "defaultOne",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { _, _ ->
                listOf(
                    ReceiveStock(3).toCommandRequest(stockType.ref("t1", "a-1")),
                    ReceiveStock(4).toCommandRequest(stockType.ref("t1", "unrelated")),
                    ReceiveStock(5).toCommandRequest(stockType.unassigned("t1")) { requestId("dropped") },
                )
            }
            val n = node("n-multi", listOf(optedIn, defaultHandler))
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "mixed-optin", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            // 1 wrong-tenant from optedIn + 2 unrelated/unassigned from defaultOne = 3 filtered out.
            result.filteredOut.assert().isEqualTo(3)
            result.commands.map { it.ref }.assert().containsExactly(
                stockType.ref("t1", "child-a-1"),
                stockType.ref("t1", "a-1"),
            )
        }

    @Test
    fun `TENANT and SHARDED jobs expose aggregateIds and enforce tenantFilter when opted in`(): Unit = runBlocking {
        val tenantJob = ScheduleJob("tenant-derived", ScheduleRule.Cron("0 0 6 * * *"), JobScope.TENANT)
        val shardedJob = ScheduleJob("sharded-derived", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val shardedTicks = CopyOnWriteArrayList<ScheduleTick>()
        val handlers = listOf(
            ProcessorBinding.schedule(
                "Jobs",
                "tenantDerived",
                tenantJob,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, context ->
                context.aggregateIdsHandled()
                val id = tick.aggregateIds!!.single()
                listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "child-$id")),
                    ReceiveStock(2).toCommandRequest(stockType.ref("t-other", "child-$id")),
                )
            },
            ProcessorBinding.schedule(
                "Jobs",
                "shardedDerived",
                shardedJob,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, context ->
                shardedTicks += tick
                context.aggregateIdsHandled()
                val id = tick.aggregateIds!!.single()
                listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref("t1", "p${tick.partition}-$id")),
                    ReceiveStock(2).toCommandRequest(stockType.ref("t2", "p${tick.partition}-$id")),
                )
            },
        )
        val n = node("n-scopes", handlers, partitions = 2)
        n.start()
        n.enableTenantJob("tenant-derived", "t1")

        val tenantRes = n.schedules.runJob(
            RunJobRequest(SHOP, "tenant-derived", tenantId = "t1", aggregateIds = setOf("acc-1")),
        )
        tenantRes.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        tenantRes.filteredOut.assert().isEqualTo(1)
        tenantRes.commands.map { it.ref }.assert().containsExactly(stockType.ref("t1", "child-acc-1"))

        val shardedRes = n.schedules.runJob(
            RunJobRequest(SHOP, "sharded-derived", tenantId = "t1", aggregateIds = setOf("acc-2"), partition = 1),
        )
        shardedRes.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        shardedRes.filteredOut.assert().isEqualTo(1)
        shardedRes.commands.map { it.ref }.assert().containsExactly(stockType.ref("t1", "p1-acc-2"))
        shardedTicks.single().partition.assert().isEqualTo(1)
        shardedTicks.single().aggregateIds.assert().containsExactly("acc-2")
    }

    @Test
    fun `unscoped runs have null aggregateIds, tricky ids round-trip losslessly, and invalid aggregateIds are rejected`(): Unit =
        runBlocking {
            val seenIds = CopyOnWriteArrayList<Set<String>?>()
            val job = ScheduleJob("edge-ids", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "edgeIds",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, context ->
                seenIds += tick.aggregateIds
                // Safe no-op when unscoped.
                context.aggregateIdsHandled()
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "ok")))
            }
            val n = node("n-edge-ids", listOf(handler))
            n.start()

            val unscoped = n.schedules.runJob(RunJobRequest(SHOP, "edge-ids"))
            unscoped.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            seenIds.last().assert().isNull()

            val tricky = linkedSetOf("a,b", "c:d", "line\nbreak")
            val scoped = n.schedules.runJob(RunJobRequest(SHOP, "edge-ids", aggregateIds = tricky))
            scoped.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            seenIds.last().assert().containsExactlyElementsOf(tricky)

            assertThrownBy<IllegalArgumentException> {
                runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "edge-ids", aggregateIds = emptySet())) }
            }
            assertThrownBy<IllegalArgumentException> {
                runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "edge-ids", aggregateIds = setOf("  "))) }
            }
        }

    @Test
    fun `blocking opted-in handler keeps derived commands across virtual thread boundary while enforcing tenantFilter`(): Unit =
        runBlocking {
            val job = ScheduleJob("blocking-derived", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "blockingDerived",
                job,
                blocking = true,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, context ->
                context.aggregateIdsHandled()
                val sourceId = tick.aggregateIds!!.single()
                listOf(
                    ReceiveStock(10).toCommandRequest(stockType.unassigned("t1")) { requestId("blk-$sourceId") },
                    ReceiveStock(20).toCommandRequest(stockType.ref("t2", "blk-victim-$sourceId")),
                )
            }
            val n = node("n-blocking", listOf(handler))
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "blocking-derived", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            result.filteredOut.assert().isEqualTo(1)
            result.commands.assert().hasSize(1)
            result.commands.single().ref.tenantId.assert().isEqualTo("t1")
            result.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
        }

    private suspend fun ServiceNode.stockState(tenantId: String, id: String): StockState? {
        val context = context(SHOP)

        @Suppress("UNCHECKED_CAST")
        val model = context.models.first { it.type == stockType } as AggregateModel<StockState>
        return context.kernel.stateAt(
            model,
            stockType.ref(tenantId, id),
            java.time.Instant.ofEpochMilli(Long.MAX_VALUE),
        )?.state as? StockState
    }

    @Test
    fun `opted-in handler receipt hooks enforce tenantFilter on @OnCommitted and @OnRejected derived commands`(): Unit =
        runBlocking {
            val job = ScheduleJob("hook-optin", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "hookOptIn",
                job,
                derives = listOf(ReceiveStock::class.java),
                commits = listOf(
                    CommittedBinding.of(
                        "Jobs",
                        "onCommitted",
                        ReceiveStock::class.java,
                        derives = listOf(ReceiveStock::class.java),
                    ) { _, _ ->
                        listOf(
                            ReceiveStock(5).toCommandRequest(stockType.ref("t1", "followup-ok")),
                            ReceiveStock(6).toCommandRequest(stockType.ref("t2", "followup-cross-tenant")),
                        )
                    },
                ),
                rejections = listOf(
                    RejectionBinding.of(
                        "Jobs",
                        "onRejected",
                        ReceiveStock::class.java,
                        derives = listOf(ReceiveStock::class.java),
                    ) { _, _ ->
                        listOf(
                            ReceiveStock(7).toCommandRequest(stockType.ref("t1", "comp-ok")),
                            ReceiveStock(8).toCommandRequest(stockType.ref("t2", "comp-cross-tenant")),
                        )
                    },
                ),
            ) { tick, context ->
                context.aggregateIdsHandled()
                val sourceId = tick.aggregateIds!!.single()
                listOf(
                    ReceiveStock(10).toCommandRequest(stockType.unassigned("t1")) { requestId("create-$sourceId") },
                    ReceiveStock(-1).toCommandRequest(stockType.ref("t1", "reject-$sourceId")),
                )
            }
            val n = node("n-hook-optin", listOf(handler))
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "hook-optin", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            // 1 dropped in @OnCommitted (t2) + 1 dropped in @OnRejected (t2) = 2.
            result.filteredOut.assert().isEqualTo(2)
            n.stockState("t1", "followup-ok")!!.quantity.assert().isEqualTo(5)
            n.stockState("t2", "followup-cross-tenant").assert().isNull()
            n.stockState("t1", "comp-ok")!!.quantity.assert().isEqualTo(7)
            n.stockState("t2", "comp-cross-tenant").assert().isNull()
        }

    @Test
    fun `default handler receipt hooks enforce both tenantFilter and aggregateIds post-hoc filter`(): Unit =
        runBlocking {
            val job = ScheduleJob("hook-default", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "hookDefault",
                job,
                derives = listOf(ReceiveStock::class.java),
                commits = listOf(
                    CommittedBinding.of(
                        "Jobs",
                        "onCommitted",
                        ReceiveStock::class.java,
                        derives = listOf(ReceiveStock::class.java),
                    ) { _, _ ->
                        listOf(
                            ReceiveStock(5).toCommandRequest(stockType.ref("t1", "a-1")),
                            ReceiveStock(6).toCommandRequest(stockType.ref("t1", "unrelated")),
                            ReceiveStock(7).toCommandRequest(stockType.ref("t2", "a-1")),
                        )
                    },
                ),
            ) { _, _ ->
                listOf(ReceiveStock(10).toCommandRequest(stockType.ref("t1", "a-1")))
            }
            val n = node("n-hook-default", listOf(handler))
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "hook-default", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            // Unrelated id (t1/unrelated) + wrong tenant (t2/a-1) dropped in @OnCommitted.
            result.filteredOut.assert().isEqualTo(2)
            n.stockState("t1", "a-1")!!.quantity.assert().isEqualTo(15)
            n.stockState("t1", "unrelated").assert().isNull()
            n.stockState("t2", "a-1").assert().isNull()
        }

    @Test
    fun `an @OnCommitted hook should send its cross-context commands, those of another tenant dropped`(): Unit =
        runBlocking {
            val job = ScheduleJob("hook-remote", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "hookRemote",
                job,
                derives = listOf(ReceiveStock::class.java),
                commits = listOf(
                    CommittedBinding.of(
                        "Jobs",
                        "onCommitted",
                        ReceiveStock::class.java,
                        derives = listOf(ReceiveStock::class.java),
                    ) { _, _ ->
                        listOf(
                            ReceiveStock(5).toCommandRequest(stockType.ref("t1", "followup-local")),
                            ReceiveStock(6).toCommandRequest(remoteInvoiceType.ref("t1", "inv-hook")),
                            ReceiveStock(7).toCommandRequest(remoteInvoiceType.ref("t2", "inv-dropped")),
                        )
                    },
                ),
            ) { tick, context ->
                context.aggregateIdsHandled()
                val sourceId = tick.aggregateIds!!.single()
                listOf(ReceiveStock(10).toCommandRequest(stockType.unassigned("t1")) { requestId("create-$sourceId") })
            }
            val topics = InMemoryTopics()
            val n = node("n-hook-remote", listOf(handler), topics = topics)
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "hook-remote", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            result.reason.assert().isNull()
            result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            result.filteredOut.assert().isEqualTo(1)
            result.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
            n.stockState("t1", "followup-local")!!.quantity.assert().isEqualTo(5)
            topics.messages("wow.billing.commands")
                .map { CommandMessages.commandOf(EnvelopeCodec.decode(it.value)).ref }
                .assert().containsExactly(remoteInvoiceType.ref("t1", "inv-hook"))
        }

    /** Billing's answer to every synchronous call: rejected. */
    private val rejectingBilling = CommandCaller { call ->
        val command = call.command
        val target = command.ref.type
        CommandResult(
            commandId = command.id,
            requestId = command.requestId,
            correlationId = command.id,
            ref = command.ref,
            hop = Hop.committed(target.context),
            function = FunctionInfo(FunctionKind.COMMAND, target.context, target.name, "ReceiveStock"),
            status = CommandResult.Status.REJECTED,
            error = ErrorInfo("billing.denied", "Invoice rejected by billing."),
            signalTime = BASE_NOW.toEpochMilli(),
        )
    }

    /** An opted-in handler of the job [name] that lets the rejection of its call through, to the hook [onRejected]. */
    private fun callingHandler(name: String, onRejected: () -> List<CommandRequest<*>>): ProcessorBinding<*> =
        ProcessorBinding.schedule(
            "Jobs",
            "calling",
            ScheduleJob(name, ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM),
            calls = listOf(ReceiveStock::class.java),
            rejections = listOf(
                RejectionBinding.of(
                    "Jobs",
                    "onRejected",
                    ReceiveStock::class.java,
                    derives = listOf(ReceiveStock::class.java),
                ) { _, _ -> onRejected() },
            ),
        ) { _, context ->
            context.aggregateIdsHandled()
            context.call(ReceiveStock(1).toCommandRequest(remoteInvoiceType.ref("t1", "inv-denied")))
            emptyList()
        }

    @Test
    fun `a failed @OnRejected hook of a rejected call should keep the filtered count and both reasons`(): Unit =
        runBlocking {
            val handler = callingHandler("call-hook-fails") {
                listOf(
                    ReceiveStock(8).toCommandRequest(stockType.ref("t2", "comp-cross-tenant")),
                    ReceiveStock(-1).toCommandRequest(stockType.ref("t1", "comp-rejected")),
                )
            }
            val n = node("n-call-hook-fails", listOf(handler), caller = rejectingBilling)
            n.start()

            val result = n.schedules.runJob(
                RunJobRequest(SHOP, "call-hook-fails", tenantId = "t1", aggregateIds = setOf("a-1")),
            )

            result.status.assert().isEqualTo(TriggerStatus.FAILED)
            result.filteredOut.assert().isEqualTo(1)
            result.reason!!.assert().startsWith("Invoice rejected by billing. @OnRejected hook for command ")
            result.reason!!.assert().contains("stock.invalid-quantity Quantity must be positive.")
            n.stockState("t2", "comp-cross-tenant").assert().isNull()
        }

    @Test
    fun `a fatal error in the @OnRejected hook of a rejected call should still end the run`(): Unit = runBlocking {
        val handler = callingHandler("call-hook-fatal") { throw OutOfMemoryError("heap") }
        val n = node("n-call-hook-fatal", listOf(handler), caller = rejectingBilling)
        n.start()

        assertThrownBy<OutOfMemoryError> {
            runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "call-hook-fatal")) }
        }
    }

    @Test
    fun `an @OnRejected hook whose commands were all dropped should not be logged as accepting`(): Unit = runBlocking {
        fun rejecting(name: String, vararg derived: CommandRequest<*>) = ProcessorBinding.schedule(
            "Jobs",
            name,
            ScheduleJob(name, ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM),
            derives = listOf(ReceiveStock::class.java),
            rejections = listOf(
                RejectionBinding.of(
                    "Jobs",
                    "${name}Rejected",
                    ReceiveStock::class.java,
                    derives = listOf(ReceiveStock::class.java),
                ) { _, _ -> derived.toList() },
            ),
        ) { _, _ -> listOf(ReceiveStock(-1).toCommandRequest(stockType.ref("t1", name))) }
        val dropping = rejecting("dropping", ReceiveStock(8).toCommandRequest(stockType.ref("t2", "comp-dropped")))
        val n = node("n-accepted-log", listOf(dropping, rejecting("accepting")))
        n.start()

        LoggedEvents.of(RejectionLog.ACCEPTED_CATEGORY).use { accepted ->
            val dropped = n.schedules.runJob(RunJobRequest(SHOP, "dropping", tenantId = "t1"))
            dropped.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            dropped.filteredOut.assert().isEqualTo(1)
            accepted.messages.filter { "Jobs.droppingRejected" in it }.assert().isEmpty()

            // The control: a hook that derives nothing is logged.
            n.schedules.runJob(RunJobRequest(SHOP, "accepting", tenantId = "t1"))
            accepted.messages.filter { "Jobs.acceptingRejected" in it }.assert().hasSize(1)
        }
    }
}
