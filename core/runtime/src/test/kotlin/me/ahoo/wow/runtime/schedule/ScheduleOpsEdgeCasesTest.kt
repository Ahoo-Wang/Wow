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

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.JobTriggerResult
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ScheduleOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.UnknownScheduleTargetException
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.OrderState
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.PAYMENT_GRACE_PERIOD
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.PlaceOrder
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.ReceiveStock
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.SHOP_SERVICE
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.StockState
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.billingContracts
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.manifest
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.orderType
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockModel
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.stockType
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Behavioral edge-case tests for [ScheduleOps], [ContextTimerFirer], [DerivedCommands.executeDetailed],
 * [CommandIntake], and [SubscriptionBindings.scheduleHandlers].
 */
class ScheduleOpsEdgeCasesTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun startableNode(
        name: String,
        backends: BackendFactory,
        handlers: List<ProcessorBinding<*>> = emptyList(),
        schedules: Map<String, JobOptions> = emptyMap(),
        clock: Clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
        topics: SourceTopics? = null,
        contracts: ContractDirectory = ContractDirectory(manifest()),
        caller: CommandCaller? = null,
        stockIds: AggregateIdSource = AggregateIdSource.ASSIGNED,
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(), stockModel(stockIds)),
        manifest(stockIds),
        backends,
        channel,
        clock = clock,
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
            schedules = schedules,
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
        contracts = contracts,
        topics = topics,
        caller = caller,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    @Test
    fun `node without timer store or snapshot store should reject fireTimer and run jobs cleanly`(): Unit =
        runBlocking {
            val job = ScheduleJob("no-timer-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val reactHandler = ProcessorBinding.react<OrderState>(
                "OrderReactor",
                "onEvent",
                OrderState::class.java
            ) { _, _ -> }
            val jobHandler = ProcessorBinding.schedule(
                "Jobs",
                "noTimerJob",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, _ ->
                listOf(ReceiveStock(3).toCommandRequest(stockType.ref(tick.tenantId, "s-notimer")))
            }

            // SubscriptionBindings.scheduleHandlers keeps only job handlers and skips non-job handlers.
            val bindings = SubscriptionBindings(mapOf(SHOP to listOf(reactHandler, jobHandler)))
            bindings.scheduleHandlers(SHOP).map { it.job!!.name }.assert().containsExactly("no-timer-job")

            val noTimerBackends = ContextBackends(
                log = InMemoryEventLog(partitions = 2),
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = null,
                timers = null,
            )
            val n = startableNode(
                "n-notimer",
                BackendFactory { noTimerBackends },
                handlers = listOf(reactHandler),
            )
            n.start()

            assertThrownBy(UnknownScheduleTargetException::class.java) {
                runBlocking {
                    n.schedules.fireTimer(
                        FireTimerRequest(orderType.ref("t1", "o-1"), PAYMENT_GRACE_PERIOD),
                    )
                }
            }

            // Direct ScheduleOps with default classification runs cleanly without a timer or snapshot store and skips non-job bindings.
            val directOps = ScheduleOps(
                contexts = { mapOf(SHOP to n.context(SHOP)) },
                handlers = { listOf(reactHandler, jobHandler) },
                jobOptions = mapOf("no-timer-job" to JobOptions(enabled = true)),
                clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
            )
            directOps.jobScopeOf(SHOP, "no-timer-job").assert().isEqualTo(JobScope.SYSTEM)
            directOps.jobScopeOf(SHOP, "absent").assert().isNull()
            val res = directOps.runJob(RunJobRequest(SHOP, "no-timer-job"))
            res.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            res.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)

            val defaultResult = JobTriggerResult(TriggerStatus.NO_WORK, SHOP, "no-timer-job", "t1", BASE_NOW)
            defaultResult.commands.assert().isEmpty()
            defaultResult.filteredOut.assert().isEqualTo(0)
            defaultResult.reason.assert().isNull()
        }

    @Test
    fun `runJob should tolerate snapshot load errors and release locks on cancellation`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val slowJob = ScheduleJob("cancellable", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val ran = AtomicInteger()
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "cancellable",
            slowJob,
            derives = listOf(ReceiveStock::class.java),
        ) { tick, _ ->
            if (ran.incrementAndGet() == 1) {
                entered.complete(Unit)
                hold.await()
            }
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "after-cancel")))
        }
        val throwingSnapshots = object : SnapshotStore by InMemorySnapshotStore() {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                throw IllegalStateException("snapshot read unavailable")
        }
        val timed = TimedBackends(partitions = 2)
        val backends = BackendFactory { context ->
            val base = timed.backends(context)
            ContextBackends(
                log = base.log,
                checkpoints = base.checkpoints,
                leases = base.leases,
                ledger = base.ledger,
                snapshots = SnapshotTargets.single(throwingSnapshots),
                timers = base.timers,
            )
        }
        val n = startableNode("n-cancel", backends, handlers = listOf(handler))
        n.start()
        val instanceRef = ScheduleJobModel.refOf(SHOP, "cancellable")
        eventually { n.context(SHOP).backends.timers!!.find(instanceRef, ScheduleJobs.TICK_KEY) != null }

        val job = launch { n.schedules.runJob(RunJobRequest(SHOP, "cancellable")) }
        entered.await()
        job.cancelAndJoin()

        val afterCancel = n.schedules.runJob(RunJobRequest(SHOP, "cancellable"))
        afterCancel.status.assert().isEqualTo(TriggerStatus.EXECUTED)
    }

    @Test
    fun `sharded runJob should execute available partitions when another is in progress and reject negative partition`(): Unit =
        runBlocking {
            val shardedJob = ScheduleJob("sharded", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "sharded",
                shardedJob,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, _ ->
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "p-${tick.partition}")))
            }
            val n = startableNode("n-shard", TimedBackends(partitions = 2), handlers = listOf(handler))
            n.start()
            val shard0Ref = ScheduleJobModel.shardRef(SHOP, "sharded", 0, 2)
            eventually { n.context(SHOP).backends.timers!!.find(shard0Ref, ScheduleJobs.TICK_KEY) != null }
            val shard0Timer = n.context(SHOP).backends.timers!!.find(shard0Ref, ScheduleJobs.TICK_KEY)!!
            n.context(SHOP).backends.timers!!.settle(
                listOf(
                    TimerChange(
                        shard0Timer,
                        shard0Timer.copyWith(status = TimerStatus.FIRING, dueAt = BASE_NOW.toEpochMilli() + 60_000),
                    ),
                ),
            ).single().assert().isTrue()

            val partialSharded = n.schedules.runJob(RunJobRequest(SHOP, "sharded"))
            partialSharded.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            partialSharded.commands.map { it.ref.id }.assert().containsExactly("p-1")

            assertThrownBy(IllegalArgumentException::class.java) {
                runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "sharded", partition = -1)) }
            }
            Unit
        }

    private fun rejectedResult(id: String, ref: AggregateRef, code: String, message: String): CommandResult =
        CommandResult(
            commandId = id,
            requestId = id,
            correlationId = id,
            ref = ref,
            hop = Hop.committed(ref.type.context),
            function = FunctionInfo(FunctionKind.COMMAND, ref.type.context, ref.type.name, "ReceiveStock"),
            status = CommandResult.Status.REJECTED,
            error = ErrorInfo(code, message),
            signalTime = BASE_NOW.toEpochMilli(),
        )

    @Test
    fun `runJob should handle synchronous CommandRejectedException via call and direct throw`(): Unit = runBlocking {
        val rejectedReceipts = AtomicInteger()
        val remoteType = AggregateType("billing", "invoice")
        val callJob = ScheduleJob("call-reject", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val directJob = ScheduleJob("direct-reject", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handlers = listOf(
            ProcessorBinding.schedule(
                "Jobs",
                "callReject",
                callJob,
                calls = listOf(ReceiveStock::class.java),
                rejections = listOf(
                    RejectionBinding.of("Jobs", "onRejected", ReceiveStock::class.java) { _, _ ->
                        rejectedReceipts.incrementAndGet()
                        emptyList()
                    },
                ),
            ) { tick, ctx ->
                ctx.call(ReceiveStock(-1).toCommandRequest(remoteType.ref(tick.tenantId, "inv-bad")))
                emptyList()
            },
            ProcessorBinding.schedule("Jobs", "directReject", directJob) { tick, _ ->
                throw CommandRejectedException(
                    rejectedResult("c-rej", stockType.ref(tick.tenantId, "direct"), "stock.denied", "Direct rejection"),
                )
            },
        )
        val rejectingCaller = CommandCaller { call ->
            rejectedResult(call.command.id, call.command.ref, "billing.denied", "Invoice rejected by billing.")
        }
        val n = startableNode(
            "n-reject",
            TimedBackends(),
            handlers = handlers,
            contracts = billingContracts(),
            caller = rejectingCaller,
        )
        n.start()

        val callRes = n.schedules.runJob(RunJobRequest(SHOP, "call-reject"))
        callRes.status.assert().isEqualTo(TriggerStatus.FAILED)
        callRes.reason.assert().isEqualTo("Invoice rejected by billing.")
        rejectedReceipts.get().assert().isEqualTo(1)

        val directRes = n.schedules.runJob(RunJobRequest(SHOP, "direct-reject"))
        directRes.status.assert().isEqualTo(TriggerStatus.FAILED)
        directRes.reason.assert().isEqualTo("Direct rejection")
    }

    private suspend fun makeTickDue(
        node: ServiceNode,
        ref: AggregateRef,
        dueAt: Long,
    ) {
        val timers = node.context(SHOP).backends.timers!!
        eventually { timers.find(ref, ScheduleJobs.TICK_KEY) != null }
        val timer = timers.find(ref, ScheduleJobs.TICK_KEY)!!
        timers.settle(
            listOf(
                TimerChange(
                    timer,
                    timer.copyWith(
                        status = TimerStatus.PENDING,
                        slot = 1,
                        slotDueAt = dueAt,
                        dueAt = dueAt + 60_000,
                    ),
                ),
            ),
        ).single().assert().isTrue()
    }

    @Test
    fun `runJob should skip advancing SYSTEM job due timer when scoped to a tenant`(): Unit = runBlocking {
        val sysJob = ScheduleJob("sys-due", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "sysDue",
            sysJob,
            derives = listOf(ReceiveStock::class.java),
        ) { tick, _ ->
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "sys-item")))
        }
        val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
        val n = startableNode("n-advance-sys", TimedBackends(), handlers = listOf(handler), clock = clock)
        n.start()
        val dueAt = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        val sysRef = ScheduleJobModel.refOf(SHOP, "sys-due")
        makeTickDue(n, sysRef, dueAt)

        n.schedules.runJob(
            RunJobRequest(SHOP, "sys-due", tenantId = "t1"),
        ).status.assert().isEqualTo(TriggerStatus.EXECUTED)
        n.context(SHOP).backends.timers!!.find(sysRef, ScheduleJobs.TICK_KEY)!!.slot.assert().isEqualTo(1L)
    }

    @Test
    fun `runJob should advance TENANT job due timer when triggered for its enabled tenant`(): Unit = runBlocking {
        val tenantJob = ScheduleJob("tenant-due", ScheduleRule.Cron("0 0 6 * * *"), JobScope.TENANT)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "tenantDue",
            tenantJob,
            derives = listOf(ReceiveStock::class.java),
        ) { tick, _ ->
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "tenant-item")))
        }
        val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
        val n = startableNode("n-advance-tenant", TimedBackends(), handlers = listOf(handler), clock = clock)
        n.start()
        val dueAt = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        val tenantRef = ScheduleJobModel.refOf(SHOP, "tenant-due", "t1")
        val enableModel = n.context(SHOP).models.first { it.type == tenantRef.type }
        n.context(SHOP).coordinator.execute(
            enableModel,
            Command(
                "en-1",
                "en-1",
                tenantRef,
                EnableJob("tenant-due"),
                operator = Operator("admin", "t1"),
                wait = WaitPlan.COMMITTED,
            ),
        )
        makeTickDue(n, tenantRef, dueAt)

        val dispatched = n.schedules.runJob(
            RunJobRequest(SHOP, "tenant-due", tenantId = "t1"),
        )
        dispatched.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        dispatched.commands.single().commandType.assert().isEqualTo(ScheduleJobs.TICK_JOB)
        n.context(SHOP).backends.timers!!.find(tenantRef, ScheduleJobs.TICK_KEY)!!.slot.assert().isEqualTo(2L)
    }

    @Test
    fun `runJob with aggregateIds filter alone should filter unassigned local and remote commands`(): Unit =
        runBlocking {
            val remoteType = AggregateType("billing", "invoice")
            val filterJob = ScheduleJob("filter-edge", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "filterEdge",
                filterJob,
                derives = listOf(ReceiveStock::class.java),
            ) { _, _ ->
                listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref("t1", "mug")),
                    ReceiveStock(2).toCommandRequest(stockType.unassigned("t1")),
                    ReceiveStock(3).toCommandRequest(remoteType.ref("t1", "mug")),
                    ReceiveStock(4).toCommandRequest(remoteType.ref("t1", "other")),
                )
            }
            val inMemoryTopics = InMemoryTopics()
            val n = startableNode(
                "n-filter",
                TimedBackends(),
                handlers = listOf(handler),
                topics = SourceTopics(inMemoryTopics, producer = inMemoryTopics),
                contracts = billingContracts(),
            )
            n.start()
            val filtered = n.schedules.runJob(RunJobRequest(SHOP, "filter-edge", aggregateIds = setOf("mug")))
            filtered.status.assert().isEqualTo(TriggerStatus.EXECUTED)
            filtered.filteredOut.assert().isEqualTo(2)
            filtered.commands.map { it.ref.type.context to it.ref.id }.assert().containsExactly(
                SHOP to "mug",
                "billing" to "mug",
            )
        }

    @Test
    fun `runJob limited to an owner's id should keep the commands that leave it to their scope (#10653)`(): Unit =
        runBlocking {
            val remoteType = AggregateType("billing", "invoice")
            val job = ScheduleJob("filter-owner", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)

            // A tick has no owner: the handler names each command's.
            fun of(type: AggregateType, owner: String) = ReceiveStock(1).toCommandRequest(type.unassigned("t1")) {
                targetScope(TargetScope("t1", Scope(owner)))
                requestId(owner)
            }
            val handler = ProcessorBinding.schedule(
                "Jobs",
                "filterOwner",
                job,
                derives = listOf(ReceiveStock::class.java),
            ) { _, _ -> listOf(stockType, remoteType).flatMap { listOf(of(it, "alice"), of(it, "bob")) } }
            val inMemoryTopics = InMemoryTopics()
            val n = startableNode(
                "n-filter-owner",
                TimedBackends(),
                handlers = listOf(handler),
                topics = SourceTopics(inMemoryTopics, producer = inMemoryTopics),
                contracts = billingContracts(AggregateIdSource.OWNER),
                stockIds = AggregateIdSource.OWNER,
            )
            n.start()

            val limited = n.schedules.runJob(RunJobRequest(SHOP, "filter-owner", aggregateIds = setOf("alice")))

            limited.filteredOut.assert().isEqualTo(2)
            limited.commands.map { it.ref to it.status }.assert().containsExactly(
                stockType.ref("t1", "alice") to CommandOutcomeStatus.COMMITTED,
                remoteType.ref("t1", "alice") to CommandOutcomeStatus.SENT,
            )
        }

    @Test
    fun `fireTimer on already-due timer without custom now should preserve slot due time`(): Unit = runBlocking {
        val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
        val n = startableNode("n-due-timer", TimedBackends(), clock = clock)
        n.start()
        val ctx = n.context(SHOP)
        val timers = ctx.backends.timers!!

        val orderRef = orderType.ref("t1", "o-due")
        val orderModel = ctx.models.first { it.type == orderType }
        ctx.coordinator.execute(
            orderModel,
            Command(
                "p-1",
                "p-1",
                orderRef,
                PlaceOrder(50),
                operator = Operator("admin", "t1"),
                wait = WaitPlan.COMMITTED,
            ),
        )
        eventually { timers.find(orderRef, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }
        val existing = timers.find(orderRef, PAYMENT_GRACE_PERIOD)!!
        timers.settle(
            listOf(
                TimerChange(
                    existing,
                    existing.copyWith(slotDueAt = clock.millis() - 5_000, dueAt = clock.millis() + 60_000),
                ),
            ),
        ).single().assert().isTrue()

        val firedDue = n.schedules.fireTimer(FireTimerRequest(orderRef, PAYMENT_GRACE_PERIOD))
        firedDue.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        firedDue.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
    }

    @Test
    fun `ContextTimerFirer should report busy backpressure and errorless unknown failures`(): Unit = runBlocking {
        val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
        val n = startableNode("n-timer-firer", TimedBackends(), clock = clock)
        n.start()
        val ctx = n.context(SHOP)
        val orderRef = orderType.ref("t1", "o-busy")

        val mockCoordinator = mockk<WaitCoordinator>()
        val firer = ContextTimerFirer(ctx.models, mockCoordinator, ctx.admission)
        val sampleTimer = Timer(
            id = "t-busy",
            owner = orderRef,
            key = PAYMENT_GRACE_PERIOD,
            version = 1,
            partition = 0,
            rule = ScheduleRule.At(clock.millis()),
            dueAt = clock.millis(),
            target = orderRef,
            commandType = "shop.order.CancelOrder",
            body = """{"reason":"timeout"}""",
            sourceRequestId = "req-t-busy",
            sourceAppendId = "append-1",
        )

        val busyResult = CommandResult(
            commandId = sampleTimer.requestId,
            requestId = sampleTimer.requestId,
            correlationId = sampleTimer.requestId,
            ref = orderRef,
            hop = Hop.committed(SHOP),
            function = FunctionInfo(FunctionKind.COMMAND, SHOP, "order", "CancelOrder"),
            status = CommandResult.Status.FAILED,
            error = ErrorInfo(ResultCodes.BUSY, "Node overloaded"),
            signalTime = clock.millis(),
        )
        coEvery { mockCoordinator.forward(any(), any(), any()) } returns Settlement(busyResult)

        val detailedBusy = firer.fireDetailed(sampleTimer, null, clock.millis())
        detailedBusy.failed.assert().isInstanceOf(CommandBusyException::class.java)
        detailedBusy.command.status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
        detailedBusy.command.error!!.code.assert().isEqualTo(ResultCodes.BUSY)
        assertThrownBy(CommandBusyException::class.java) {
            runBlocking { firer.fire(sampleTimer) }
        }

        val unknownResult = CommandResult(
            commandId = sampleTimer.requestId,
            requestId = sampleTimer.requestId,
            correlationId = sampleTimer.requestId,
            ref = orderRef,
            hop = Hop.committed(SHOP),
            function = FunctionInfo(FunctionKind.COMMAND, SHOP, "order", "CancelOrder"),
            status = CommandResult.Status.UNKNOWN,
            error = null,
            signalTime = clock.millis(),
        )
        coEvery { mockCoordinator.forward(any(), any(), any()) } returns Settlement(unknownResult)

        val detailedUnknown = firer.fireDetailed(sampleTimer, null, clock.millis())
        detailedUnknown.failed.assert().isNotNull()
        detailedUnknown.command.status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
        detailedUnknown.command.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
    }

    @Test
    fun `DerivedCommands executeDetailed should handle defaults, duplicates, unassigned refs, and preserved decidedAt`(): Unit =
        runBlocking {
            val n = startableNode("n-derived-local", TimedBackends())
            n.start()
            val ctx = n.context(SHOP)
            val customNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
            val explicitNow = Instant.parse("2026-10-25T12:00:00Z").toEpochMilli()
            val derived = DerivedCommands(ctx.models, ctx.coordinator, admission = ctx.admission, decidedAt = customNow)

            val dupRef = stockType.ref("t1", "dup-item")
            val explicitRef = stockType.ref("t1", "explicit-now")
            val dupCmd = Command("c-dup", "req-dup", dupRef, ReceiveStock(5))
            val first = derived.executeDetailed(
                listOf(
                    dupCmd,
                    Command("c-unassigned", "req-unassigned", stockType.unassigned("t1"), ReceiveStock(2)),
                    Command("c-explicit", "req-explicit", explicitRef, ReceiveStock(3), decidedAt = explicitNow),
                ),
                acting = "t1",
            )
            first.commands.map { it.status }.assert().containsExactly(
                CommandOutcomeStatus.COMMITTED,
                CommandOutcomeStatus.COMMITTED,
                CommandOutcomeStatus.COMMITTED,
            )
            derived.executeDetailed(listOf(dupCmd), acting = "t1")
                .commands.single().status.assert().isEqualTo(CommandOutcomeStatus.DUPLICATE)

            val stockModel = ctx.models.first { it.type == stockType }
            val explicitState = ctx.kernel.stateAt(
                stockModel,
                explicitRef,
                Instant.ofEpochMilli(Long.MAX_VALUE),
            )!!.state as StockState
            explicitState.lastReceivedAt.assert().isEqualTo(explicitNow)
        }

    @Test
    fun `DerivedCommands executeDetailed should handle unknown remote types, messageless send errors, and errorless failures`(): Unit =
        runBlocking {
            val n = startableNode("n-derived-err", TimedBackends())
            n.start()
            val ctx = n.context(SHOP)
            val customNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
            val failingProducer = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>) {
                    throw IllegalStateException()
                }
            }
            val sender = CommandSender(
                billingContracts(),
                SourceTopics(InMemoryTopics(), producer = failingProducer),
            )
            val derived = DerivedCommands(ctx.models, ctx.coordinator, sender = sender, admission = ctx.admission)

            val unknownRemote = Command(
                "c-unk",
                "req-unk",
                AggregateType("other", "widget").ref("t1", "w-1"),
                ReceiveStock(1),
            )
            val unkRes = derived.executeDetailed(listOf(unknownRemote), acting = "t1")
            unkRes.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
            unkRes.commands.single().commandType.assert().isEqualTo("other.widget.ReceiveStock")
            unkRes.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)

            val knownRemote = Command(
                "c-rem",
                "req-rem",
                AggregateType("billing", "invoice").ref("t1", "inv-1"),
                ReceiveStock(1),
            )
            val remRes = derived.executeDetailed(listOf(knownRemote), acting = "t1")
            remRes.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
            remRes.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            remRes.commands.single().error!!.message.assert().contains("unknown")

            // A node without a command transport fails before any send: wow.command.failed (#10562).
            val noTransport = DerivedCommands(ctx.models, ctx.coordinator, sender = null, admission = ctx.admission)
                .executeDetailed(listOf(knownRemote), acting = "t1")
            noTransport.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
            noTransport.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_FAILED)

            val mockCoordinator = mockk<WaitCoordinator>()
            val errlessRef = stockType.ref("t1", "errless")
            coEvery { mockCoordinator.forward(any(), any(), any()) } returns Settlement(
                CommandResult(
                    commandId = "c-errless",
                    requestId = "req-errless",
                    correlationId = "req-errless",
                    ref = errlessRef,
                    hop = Hop.committed(SHOP),
                    function = FunctionInfo(FunctionKind.COMMAND, SHOP, "stock", "ReceiveStock"),
                    status = CommandResult.Status.UNKNOWN,
                    error = null,
                    signalTime = customNow,
                ),
            )
            val errless = DerivedCommands(ctx.models, mockCoordinator, admission = ctx.admission)
                .executeDetailed(
                    listOf(Command("c-errless", "req-errless", errlessRef, ReceiveStock(1))),
                    acting = "t1"
                )
            errless.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
            errless.commands.single().error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        }

    @Test
    fun `CommandIntake awaitDue should not delay when internal scheduled command carries decidedAt before due`(): Unit =
        runBlocking {
            val n = startableNode("n-intake", TimedBackends())
            n.start()
            val ctx = n.context(SHOP)
            val inMemoryTopics = InMemoryTopics()
            val intake = CommandIntake(
                SHOP,
                ctx.models,
                ctx.coordinator,
                SourceTopics(inMemoryTopics, producer = inMemoryTopics),
                ctx.admission,
                clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
            )
            val due = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()
            val ref = stockType.ref(Caller.DEFAULT_TENANT, "early-derived")
            val wire = CommandWire.of(
                type = "shop.stock.ReceiveStock",
                id = "c-early",
                requestId = "r-early",
                ref = ref,
                body = ClusterCodec.mapper.valueToTree(ReceiveStock(5)),
                headers = ScheduleContext("t#k@1", "k", 1, due).headers(),
                relayed = false,
                decidedAt = due - 10_000,
            )
            assertThrownBy(WowProblemException::class.java) {
                runBlocking { intake.execute(wire, null) }
            }.hasMessageContaining(FrameworkCodes.SCHEDULE_NOT_DUE)
            Unit
        }
}
