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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.RunJobRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.UnknownScheduleTargetException
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.BASE_NOW
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.OrderState
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.PAYMENT_GRACE_PERIOD
import me.ahoo.wow.runtime.schedule.ScheduleOpsFixtures.PayOrder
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
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TimedBackends
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end tests of [me.ahoo.wow.runtime.node.ScheduleOps] covering eShop-style aggregate timers
 * (`payment-grace-period`), `@OnSchedule` jobs (`receive-deliveries`), single-call `now` propagation into `tick.due`
 * and `DecideScope.now` (including across cluster nodes), tenant/aggregate filtering, mutual exclusion with regular
 * ticks / `TimerLoop`, and detailed synchronous reporting.
 */
class ScheduleOpsTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private fun node(
        name: String,
        backends: TimedBackends,
        handlers: List<ProcessorBinding<*>> = emptyList(),
        schedules: Map<String, JobOptions> = emptyMap(),
        clock: Clock = Clock.fixed(BASE_NOW, ZoneOffset.UTC),
        recurringOrder: Boolean = false,
        validators: List<CommandValidator> = emptyList(),
        topics: SourceTopics? = null,
        contracts: ContractDirectory = ContractDirectory(manifest()),
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(recurringOrder), stockModel()),
        manifest(),
        backends,
        channel,
        clock = clock,
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
            schedules = schedules,
        ),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers)),
        admission = AdmissionPlugins(validators = validators),
        contracts = contracts,
        topics = topics,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun ServiceNode.send(ref: AggregateRef, body: Any): CommandResult {
        val context = context(SHOP)
        val model = context.models.first { it.type == ref.type }
        val id = "${ref.id}-${body.javaClass.simpleName}-${System.nanoTime()}"
        return context.coordinator.execute(
            model,
            Command(id, id, ref, body, operator = Operator("admin", ref.tenantId), wait = WaitPlan.COMMITTED),
        )
    }

    private fun ServiceNode.timers() = context(SHOP).backends.timers!!

    private suspend fun ServiceNode.orderState(ref: AggregateRef): OrderState {
        val context = context(SHOP)

        @Suppress("UNCHECKED_CAST")
        val model = context.models.first { it.type == orderType } as AggregateModel<OrderState>
        return context.kernel.stateAt(model, ref, Instant.ofEpochMilli(Long.MAX_VALUE))!!.state as OrderState
    }

    private suspend fun ServiceNode.stockState(ref: AggregateRef): StockState? {
        val context = context(SHOP)

        @Suppress("UNCHECKED_CAST")
        val model = context.models.first { it.type == stockType } as AggregateModel<StockState>
        return context.kernel.stateAt(model, ref, Instant.ofEpochMilli(Long.MAX_VALUE))?.state as? StockState
    }

    @Test
    fun `fireTimer should cancel unpaid order immediately without waiting and prevent duplicate TimerLoop fire`(): Unit = runBlocking {
        val backends = TimedBackends()
        val n = node("n1", backends)
        n.start()
        val order = orderType.ref("t1", "o-unpaid")
        n.send(order, PlaceOrder(100))
        eventually { n.timers().find(order, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }

        val customNow = Instant.parse("2026-10-20T10:30:00Z")
        val result = n.schedules.fireTimer(FireTimerRequest(order, PAYMENT_GRACE_PERIOD, customNow))
        result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        result.timerStatus.assert().isEqualTo(TimerStatus.FIRED)
        result.now.assert().isEqualTo(customNow)
        result.commands.assert().hasSize(1)
        result.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.COMMITTED)
        result.commands.single().version.assert().isEqualTo(2)

        val state = n.orderState(order)
        state.status.assert().isEqualTo("CANCELLED")
        state.cancelledAt.assert().isEqualTo(customNow.toEpochMilli())
        state.cancelCount.assert().isEqualTo(1)

        // Firing a second time reports not-found (already fired) and changes nothing.
        val second = n.schedules.fireTimer(FireTimerRequest(order, PAYMENT_GRACE_PERIOD))
        second.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
        second.timerStatus.assert().isEqualTo(TimerStatus.FIRED)
        second.commands.assert().isEmpty()
        n.orderState(order).cancelCount.assert().isEqualTo(1)
    }

    @Test
    fun `fireTimer on already-paid order should return not-found with cancelled timer status`(): Unit = runBlocking {
        val backends = TimedBackends()
        val n = node("n1", backends)
        n.start()
        val order = orderType.ref("t1", "o-paid")
        n.send(order, PlaceOrder(100))
        eventually { n.timers().find(order, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }
        n.send(order, PayOrder())
        eventually { n.timers().find(order, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.CANCELLED }

        val result = n.schedules.fireTimer(FireTimerRequest(order, PAYMENT_GRACE_PERIOD))
        result.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
        result.timerStatus.assert().isEqualTo(TimerStatus.CANCELLED)
        result.reason.assert().isNotNull().contains("cancelled")
        result.commands.assert().isEmpty()
        n.orderState(order).status.assert().isEqualTo("PAID")

        // Unknown schedule key also reports not-found.
        val missing = n.schedules.fireTimer(FireTimerRequest(order, "unknown-key"))
        missing.status.assert().isEqualTo(TriggerStatus.NOT_FOUND)
        missing.timerStatus.assert().isNull()
    }

    @Test
    fun `fireTimer should handle recurring, parked, and actively firing timers safely`(): Unit = runBlocking {
        val backends = TimedBackends()
        val n = node("n1", backends, recurringOrder = true)
        n.start()

        // Recurring cron timer advances to next PENDING slot on manual fire.
        val recurring = orderType.ref("t1", "o-recurring")
        n.send(recurring, PlaceOrder(50))
        eventually { n.timers().find(recurring, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }
        val fired = n.schedules.fireTimer(FireTimerRequest(recurring, PAYMENT_GRACE_PERIOD))
        fired.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        fired.timerStatus.assert().isEqualTo(TimerStatus.PENDING)
        n.timers().find(recurring, PAYMENT_GRACE_PERIOD)!!.slot.assert().isEqualTo(2L)

        // Firing the next slot on the already-cancelled order reports REJECTED command outcome cleanly.
        val rejected = n.schedules.fireTimer(FireTimerRequest(recurring, PAYMENT_GRACE_PERIOD))
        rejected.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        rejected.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.REJECTED)
        rejected.commands.single().error!!.code.assert().isEqualTo("order.already-settled")

        // Parked timer reports PARKED without firing.
        val parkedOrder = orderType.ref("t1", "o-parked")
        n.send(parkedOrder, PlaceOrder(50))
        eventually { n.timers().find(parkedOrder, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }
        val loaded = n.timers().find(parkedOrder, PAYMENT_GRACE_PERIOD)!!
        n.timers().settle(listOf(TimerChange(loaded, loaded.copyWith(status = TimerStatus.PARKED, outcome = "boom"))))
        val parkedRes = n.schedules.fireTimer(FireTimerRequest(parkedOrder, PAYMENT_GRACE_PERIOD))
        parkedRes.status.assert().isEqualTo(TriggerStatus.PARKED)
        parkedRes.timerStatus.assert().isEqualTo(TimerStatus.PARKED)

        // Actively FIRING timer reports IN_PROGRESS without double-firing.
        val firingOrder = orderType.ref("t1", "o-firing")
        n.send(firingOrder, PlaceOrder(50))
        eventually { n.timers().find(firingOrder, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }
        val loadedFiring = n.timers().find(firingOrder, PAYMENT_GRACE_PERIOD)!!
        n.timers().settle(
            listOf(
                TimerChange(
                    loadedFiring,
                    loadedFiring.copyWith(status = TimerStatus.FIRING, dueAt = BASE_NOW.toEpochMilli() + 60_000)
                )
            ),
        )
        val inProgress = n.schedules.fireTimer(FireTimerRequest(firingOrder, PAYMENT_GRACE_PERIOD))
        inProgress.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
        inProgress.timerStatus.assert().isEqualTo(TimerStatus.FIRING)
    }

    private fun deliveryHandler(
        customNow: Instant,
        observedDates: CopyOnWriteArrayList<LocalDate>,
        committedReceipts: AtomicInteger,
        rejectedReceipts: AtomicInteger,
    ): ProcessorBinding<*> = ProcessorBinding.schedule(
        processor = "SupplierDeliverySaga",
        function = "onSchedule",
        job = ScheduleJob("receive-deliveries", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM),
        derives = listOf(ReceiveStock::class.java),
        commits = listOf(
            CommittedBinding.of("SupplierDeliverySaga", "onCommitted", ReceiveStock::class.java) { _, _ ->
                committedReceipts.incrementAndGet()
                emptyList()
            },
        ),
        rejections = listOf(
            RejectionBinding.of("SupplierDeliverySaga", "onRejected", ReceiveStock::class.java) { _, _ ->
                rejectedReceipts.incrementAndGet()
                emptyList()
            },
        ),
    ) { tick, _ ->
        val day = Instant.ofEpochMilli(tick.due).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)
        observedDates += day
        if (day == LocalDate.parse("2026-10-19")) {
            listOf(
                ReceiveStock(
                    40,
                    minEffectiveTime = customNow.toEpochMilli(),
                ).toCommandRequest(stockType.ref(tick.tenantId, "mug")),
                ReceiveStock(0).toCommandRequest(stockType.ref(tick.tenantId, "noop")),
                ReceiveStock(-1).toCommandRequest(stockType.ref(tick.tenantId, "bad")),
            )
        } else {
            emptyList()
        }
    }

    @Test
    fun `runJob should propagate custom now to tick due and aggregate DecideScope now while keeping real clock intact`(): Unit = runBlocking {
        val customNow = Instant.parse("2026-10-20T06:00:00Z")
        val observedDates = CopyOnWriteArrayList<LocalDate>()
        val committedReceipts = AtomicInteger()
        val rejectedReceipts = AtomicInteger()
        val handler = deliveryHandler(customNow, observedDates, committedReceipts, rejectedReceipts)

        val n = node("n1", TimedBackends(), handlers = listOf(handler))
        n.start()
        eventually {
            n.timers().find(ScheduleJobModel.refOf(SHOP, "receive-deliveries"), ScheduleJobs.TICK_KEY) != null
        }

        val result = n.schedules.runJob(RunJobRequest(SHOP, "receive-deliveries", now = customNow))
        result.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        result.now.assert().isEqualTo(customNow)
        result.filteredOut.assert().isEqualTo(0)
        observedDates.assert().containsExactly(LocalDate.parse("2026-10-19"))
        result.commands.map { it.ref.id to it.status }.assert().containsExactly(
            "mug" to CommandOutcomeStatus.COMMITTED,
            "noop" to CommandOutcomeStatus.UNCHANGED,
            "bad" to CommandOutcomeStatus.REJECTED,
        )
        result.commands.first { it.ref.id == "bad" }.error!!.code.assert().isEqualTo("stock.invalid-quantity")
        committedReceipts.get().assert().isEqualTo(2)
        rejectedReceipts.get().assert().isEqualTo(1)

        val mug = n.stockState(stockType.ref(Caller.DEFAULT_TENANT, "mug"))!!
        mug.quantity.assert().isEqualTo(40)
        mug.lastReceivedAt.assert().isEqualTo(customNow.toEpochMilli())

        // The node's own clock, which every other command is decided by.
        val beforeReal = n.clock.millis()
        n.send(stockType.ref(Caller.DEFAULT_TENANT, "real"), ReceiveStock(5))
        val realAt = n.stockState(stockType.ref(Caller.DEFAULT_TENANT, "real"))!!.lastReceivedAt!!
        realAt.assert().isNotEqualTo(customNow.toEpochMilli())
        (realAt >= beforeReal).assert().isTrue()

        val noWork = n.schedules.runJob(
            RunJobRequest(SHOP, "receive-deliveries", now = Instant.parse("2026-10-25T06:00:00Z")),
        )
        noWork.status.assert().isEqualTo(TriggerStatus.NO_WORK)
        noWork.commands.assert().isEmpty()
    }

    private fun scopeHandlers(): List<ProcessorBinding<*>> {
        val systemJob = ScheduleJob("sweep", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val tenantJob = ScheduleJob("tenant-report", ScheduleRule.Cron("0 0 6 * * *"), JobScope.TENANT)
        val shardedJob = ScheduleJob("sharded-sweep", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
        val disabledJob = ScheduleJob("off-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        return listOf(
            ProcessorBinding.schedule("Jobs", "sweep", systemJob, derives = listOf(ReceiveStock::class.java)) { _, _ ->
                listOf(
                    ReceiveStock(1).toCommandRequest(stockType.ref("t1", "mug")),
                    ReceiveStock(2).toCommandRequest(stockType.ref("t1", "cap")),
                    ReceiveStock(3).toCommandRequest(stockType.ref("t2", "mug")),
                )
            },
            ProcessorBinding.schedule(
                "Jobs",
                "tenantReport",
                tenantJob,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, _ ->
                listOf(ReceiveStock(10).toCommandRequest(stockType.ref(tick.tenantId, "item-${tick.tenantId}")))
            },
            ProcessorBinding.schedule(
                "Jobs",
                "shardedSweep",
                shardedJob,
                derives = listOf(ReceiveStock::class.java),
            ) { tick, _ ->
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "p-${tick.partition}")))
            },
            ProcessorBinding.schedule("Jobs", "offJob", disabledJob) { _, _ -> emptyList() },
        )
    }

    @Test
    fun `runJob should scope to tenantId and aggregateIds and respect disabled jobs`(): Unit = runBlocking {
        val n = node(
            "n1",
            TimedBackends(partitions = 4),
            handlers = scopeHandlers(),
            schedules = mapOf("off-job" to JobOptions(enabled = false)),
        )
        n.start()

        val scoped = n.schedules.runJob(RunJobRequest(SHOP, "sweep", tenantId = "t1", aggregateIds = setOf("mug")))
        scoped.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        scoped.filteredOut.assert().isEqualTo(2)
        scoped.commands.map { it.ref }.assert().containsExactly(stockType.ref("t1", "mug"))
        n.stockState(stockType.ref("t1", "cap")).assert().isNull()
        n.stockState(stockType.ref("t2", "mug")).assert().isNull()

        val filteredAll = n.schedules.runJob(
            RunJobRequest(SHOP, "sweep", tenantId = "t1", aggregateIds = setOf("absent")),
        )
        filteredAll.status.assert().isEqualTo(TriggerStatus.NO_WORK)
        filteredAll.filteredOut.assert().isEqualTo(3)
        filteredAll.reason.assert().isNotNull().contains("3")

        n.schedules.runJob(RunJobRequest(SHOP, "off-job")).status.assert().isEqualTo(TriggerStatus.DISABLED)

        n.schedules.runJob(
            RunJobRequest(SHOP, "tenant-report", tenantId = "t1"),
        ).status.assert().isEqualTo(TriggerStatus.DISABLED)
        n.send(ScheduleJobModel.refOf(SHOP, "tenant-report", "t1"), EnableJob("tenant-report"))
        val enabledTenant = n.schedules.runJob(RunJobRequest(SHOP, "tenant-report", tenantId = "t1"))
        enabledTenant.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        enabledTenant.commands.single().ref.assert().isEqualTo(stockType.ref("t1", "item-t1"))
        n.schedules.runJob(
            RunJobRequest(SHOP, "tenant-report", tenantId = "t2"),
        ).status.assert().isEqualTo(TriggerStatus.DISABLED)

        n.send(ScheduleJobModel.refOf(SHOP, "tenant-report", "t1"), DisableJob())
        n.schedules.runJob(
            RunJobRequest(SHOP, "tenant-report", tenantId = "t1"),
        ).status.assert().isEqualTo(TriggerStatus.DISABLED)
    }

    @Test
    fun `runJob should support sharded partitions and reject invalid targets`(): Unit = runBlocking {
        val n = node("n1", TimedBackends(partitions = 4), handlers = scopeHandlers())
        n.start()

        val onePart = n.schedules.runJob(RunJobRequest(SHOP, "sharded-sweep", partition = 2))
        onePart.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        onePart.commands.map { it.ref.id }.assert().containsExactly("p-2")

        val allParts = n.schedules.runJob(RunJobRequest(SHOP, "sharded-sweep"))
        allParts.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        allParts.commands.map { it.ref.id }.assert().containsExactly("p-0", "p-1", "p-2", "p-3")

        assertThrownBy(IllegalArgumentException::class.java) {
            runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "sweep", partition = 0)) }
        }
        assertThrownBy(IllegalArgumentException::class.java) {
            runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "sharded-sweep", partition = 4)) }
        }
        assertThrownBy(UnknownScheduleTargetException::class.java) {
            runBlocking { n.schedules.runJob(RunJobRequest("unknown", "sweep")) }
        }
        assertThrownBy(UnknownScheduleTargetException::class.java) {
            runBlocking { n.schedules.runJob(RunJobRequest(SHOP, "no-such-job")) }
        }
        assertThrownBy(UnknownScheduleTargetException::class.java) {
            runBlocking {
                n.schedules.fireTimer(FireTimerRequest(AggregateType("unknown", "order").ref("t1", "1"), "k"))
            }
        }
        assertThrownBy(UnknownScheduleTargetException::class.java) {
            runBlocking { n.schedules.fireTimer(FireTimerRequest(AggregateType(SHOP, "missing").ref("t1", "1"), "k")) }
        }
    }

    @Test
    fun `runJob should serialize against concurrent manual or regular execution and handle handler errors`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowJob = ScheduleJob("slow", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val brokenJob = ScheduleJob("broken", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handlers = listOf(
            ProcessorBinding.schedule("Jobs", "slow", slowJob, derives = listOf(ReceiveStock::class.java)) { tick, _ ->
                entered.complete(Unit)
                release.await()
                listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "slow-item")))
            },
            ProcessorBinding.schedule("Jobs", "broken", brokenJob) { _, _ ->
                error("feed unavailable")
            },
        )
        val backends = TimedBackends()
        val n = node("n1", backends, handlers = handlers)
        n.start()

        val first = async { n.schedules.runJob(RunJobRequest(SHOP, "slow")) }
        entered.await()
        val concurrent = n.schedules.runJob(RunJobRequest(SHOP, "slow"))
        concurrent.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
        release.complete(Unit)
        first.await().status.assert().isEqualTo(TriggerStatus.EXECUTED)

        val broken = n.schedules.runJob(RunJobRequest(SHOP, "broken"))
        broken.status.assert().isEqualTo(TriggerStatus.FAILED)
        broken.reason.assert().isNotNull()
    }

    @Test
    fun `multi-node cluster forwarding should preserve decidedAt on CommandWire and omit it when null`(): Unit = runBlocking {
        // Wire compatibility: null decidedAt is omitted from JSON; non-null is preserved.
        val ref = stockType.ref("t1", "s-1")
        val withoutNow = ClusterCodec.wire("shop.stock.ReceiveStock", Command("c1", "r1", ref, ReceiveStock(1)))
        String(ClusterCodec.mapper.writeValueAsBytes(withoutNow)).assert().doesNotContain("decidedAt")
        val customNow = Instant.parse("2026-10-20T06:00:00Z")
        val withNow = ClusterCodec.wire(
            "shop.stock.ReceiveStock",
            Command("c2", "r2", ref, ReceiveStock(1), decidedAt = customNow.toEpochMilli()),
        )
        val decoded = ClusterCodec.mapper.readValue(
            ClusterCodec.mapper.writeValueAsBytes(withNow),
            CommandWire::class.java
        )
        decoded.decidedAt.assert().isEqualTo(customNow.toEpochMilli())

        // Two-node cluster: trigger from node-a when target aggregate partition is owned by node-b.
        val backends = TimedBackends(partitions = 8)
        val job = ScheduleJob("cluster-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "clusterJob",
            job,
            derives = listOf(ReceiveStock::class.java)
        ) { tick, _ ->
            listOf(
                ReceiveStock(7, minEffectiveTime = customNow.toEpochMilli())
                    .toCommandRequest(stockType.ref(tick.tenantId, "remote-stock")),
            )
        }
        val nodeA = node("node-a", backends, handlers = listOf(handler))
        val nodeB = node("node-b", backends, handlers = listOf(handler))
        nodeA.start()
        nodeB.start()
        eventually {
            val aParts = nodeA.context(SHOP).ownership.owned
            val bParts = nodeB.context(SHOP).ownership.owned
            aParts.isNotEmpty() && bParts.isNotEmpty() && (aParts + bParts).size == 8
        }
        // Pick an order id whose partition is owned by node-b, and call fireTimer on node-a.
        val bParts = nodeB.context(SHOP).ownership.owned
        val remoteOrderId = (0..200).map { "ord-$it" }.first {
            Partitioner.partitionOf(orderType.ref("t1", it), 8) in bParts
        }
        val remoteOrder = orderType.ref("t1", remoteOrderId)
        nodeA.send(remoteOrder, PlaceOrder(99))
        eventually { nodeA.timers().find(remoteOrder, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }

        val timerRes = nodeA.schedules.fireTimer(FireTimerRequest(remoteOrder, PAYMENT_GRACE_PERIOD, customNow))
        timerRes.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        nodeB.orderState(remoteOrder).cancelledAt.assert().isEqualTo(customNow.toEpochMilli())

        // Pick a caller node that does NOT own remote-stock's partition and run the job there.
        val stockPartition = Partitioner.partitionOf(stockType.ref(Caller.DEFAULT_TENANT, "remote-stock"), 8)
        val callerNode = if (stockPartition in nodeA.context(SHOP).ownership.owned) nodeB else nodeA
        val jobRes = callerNode.schedules.runJob(RunJobRequest(SHOP, "cluster-job", now = customNow))
        jobRes.status.assert().isEqualTo(TriggerStatus.EXECUTED)
        callerNode.stockState(stockType.ref(Caller.DEFAULT_TENANT, "remote-stock"))!!.lastReceivedAt
            .assert().isEqualTo(customNow.toEpochMilli())
    }

    @Test
    fun `runJob should advance due tick timer to prevent duplicate TimerLoop fire and respect active tick claim`(): Unit = runBlocking {
        val job = ScheduleJob("due-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val runs = AtomicInteger()
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "dueJob",
            job,
            derives = listOf(ReceiveStock::class.java)
        ) { tick, _ ->
            runs.incrementAndGet()
            listOf(ReceiveStock(1).toCommandRequest(stockType.ref(tick.tenantId, "due-item")))
        }
        val backends = TimedBackends()
        // Clock is after a due slot: simulate an already-due PENDING tick timer.
        val clock = Clock.fixed(Instant.parse("2020-01-02T06:00:05Z"), ZoneOffset.UTC)
        val n = node("n1", backends, handlers = listOf(handler), clock = clock)
        n.start()
        val instanceRef = ScheduleJobModel.refOf(SHOP, "due-job")
        eventually { n.timers().find(instanceRef, ScheduleJobs.TICK_KEY) != null }
        val existing = n.timers().find(instanceRef, ScheduleJobs.TICK_KEY)!!
        val dueAt = Instant.parse("2020-01-02T06:00:00Z").toEpochMilli()
        n.timers().settle(
            listOf(
                TimerChange(
                    existing,
                    existing.copyWith(
                        status = TimerStatus.PENDING,
                        slot = 1,
                        slotDueAt = dueAt,
                        dueAt = dueAt + 60_000
                    ),
                ),
            ),
        ).single().assert().isTrue()

        // Full manual run without custom now commits the due slot's own tick and advances the tick timer to slot 2.
        val ran = n.schedules.runJob(RunJobRequest(SHOP, "due-job"))
        ran.status.assert().isEqualTo(TriggerStatus.DISPATCHED)
        ran.commands.single().commandType.assert().isEqualTo(ScheduleJobs.TICK_JOB)
        val after = n.timers().find(instanceRef, ScheduleJobs.TICK_KEY)!!
        after.status.assert().isEqualTo(TimerStatus.PENDING)
        after.slot.assert().isEqualTo(2L)
        (after.slotDueAt > dueAt).assert().isTrue()
        eventually { runs.get() == 1 }

        // When the tick timer is actively FIRING on another node, runJob reports IN_PROGRESS instead of duplicating.
        n.timers().settle(
            listOf(TimerChange(after, after.copyWith(status = TimerStatus.FIRING, dueAt = clock.millis() + 60_000))),
        )
        val busy = n.schedules.runJob(RunJobRequest(SHOP, "due-job"))
        busy.status.assert().isEqualTo(TriggerStatus.IN_PROGRESS)
    }

    @Test
    fun `runJob should report cross-context send failure when node has no command transport`(): Unit = runBlocking {
        val remoteType = AggregateType("billing", "invoice")
        val job = ScheduleJob("cross-ctx", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "crossCtx",
            job,
            derives = listOf(ReceiveStock::class.java)
        ) { tick, _ ->
            listOf(ReceiveStock(1).toCommandRequest(remoteType.ref(tick.tenantId, "inv-1")))
        }
        val backends = TimedBackends()
        val n = node("n1", backends, handlers = listOf(handler))
        n.start()
        val res = n.schedules.runJob(RunJobRequest(SHOP, "cross-ctx"))
        res.status.assert().isEqualTo(TriggerStatus.FAILED)
        res.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
        res.commands.single().error!!.message.assert().contains("no command transport")
    }

    @Test
    fun `runJob should report admission refusal, decide failure, and cross-context SENT cleanly`(): Unit = runBlocking {
        val remoteType = AggregateType("billing", "invoice")
        val job = ScheduleJob("mixed-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
        val handler = ProcessorBinding.schedule(
            "Jobs",
            "mixed",
            job,
            derives = listOf(ReceiveStock::class.java),
        ) { tick, _ ->
            listOf(
                ReceiveStock(10).toCommandRequest(stockType.ref(tick.tenantId, "invalid-stock")),
                ReceiveStock(-999).toCommandRequest(stockType.ref(tick.tenantId, "failing-stock")),
                ReceiveStock(5).toCommandRequest(remoteType.ref(tick.tenantId, "inv-1")),
            )
        }
        val validator = CommandValidator { command ->
            if (command.ref.id == "invalid-stock") {
                listOf(Violation("id", "invalid", "invalid-stock refused"))
            } else {
                emptyList()
            }
        }
        val inMemoryTopics = InMemoryTopics()
        val n = node(
            "n1",
            TimedBackends(),
            handlers = listOf(handler),
            validators = listOf(validator),
            topics = SourceTopics(inMemoryTopics, producer = inMemoryTopics),
            contracts = billingContracts(),
        )
        n.start()

        val result = n.schedules.runJob(RunJobRequest(SHOP, "mixed-job", now = Instant.parse("2026-10-20T06:00:00Z")))
        result.status.assert().isEqualTo(TriggerStatus.FAILED)
        result.commands.map { it.ref.id to it.status }.assert().containsExactly(
            "invalid-stock" to CommandOutcomeStatus.REJECTED,
            "failing-stock" to CommandOutcomeStatus.FAILED,
            "inv-1" to CommandOutcomeStatus.SENT,
        )
        result.commands.first { it.ref.id == "invalid-stock" }.error!!.violations.assert().hasSize(1)
        inMemoryTopics.messages("wow.billing.commands").assert().hasSize(1)

        SubscriptionFactory.NONE.scheduleHandlers(SHOP).assert().isEmpty()
        val combined = SubscriptionFactory.NONE + SubscriptionBindings(mapOf(SHOP to listOf(handler)))
        combined.scheduleHandlers(SHOP).map { it.job!!.name }.assert().containsExactly("mixed-job")
    }

    @Test
    fun `fireTimer should release claim back to PENDING when aggregate decide fails`(): Unit = runBlocking {
        val n = node("n1", TimedBackends())
        n.start()
        val order = orderType.ref("t1", "o-explode")
        n.send(order, PlaceOrder(100))
        eventually { n.timers().find(order, PAYMENT_GRACE_PERIOD)?.status == TimerStatus.PENDING }
        val loaded = n.timers().find(order, PAYMENT_GRACE_PERIOD)!!
        val exploding = loaded.copyWith(body = """{"reason":"explode"}""")
        n.timers().settle(listOf(TimerChange(loaded, loaded.copyWith(status = TimerStatus.CANCELLED))))
        n.timers().put(
            exploding.copyWith(id = "$order#${PAYMENT_GRACE_PERIOD}@99", version = 99, status = TimerStatus.PENDING),
        )
        val failed = n.schedules.fireTimer(FireTimerRequest(order, PAYMENT_GRACE_PERIOD))
        failed.status.assert().isEqualTo(TriggerStatus.FAILED)
        failed.commands.single().status.assert().isEqualTo(CommandOutcomeStatus.FAILED)
        n.timers().find(order, PAYMENT_GRACE_PERIOD)!!.status.assert().isEqualTo(TimerStatus.PENDING)
    }

    @Test
    fun `CommandIntake should strip decidedAt on relayed caller requests and honor it on internal derived commands`(): Unit = runBlocking {
        val backends = TimedBackends()
        val n = node("n1", backends)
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
        val customNow = Instant.parse("2026-10-20T06:00:00Z").toEpochMilli()

        // 1. Relayed caller request carrying decidedAt: stripped so DecideScope.now does NOT see customNow!
        val ref1 = stockType.ref(Caller.DEFAULT_TENANT, "relayed-1")
        val relayedWire = CommandWire.of(
            type = "shop.stock.ReceiveStock",
            id = "c-relayed",
            requestId = "r-relayed",
            ref = ref1,
            body = ClusterCodec.mapper.valueToTree(ReceiveStock(5)),
            relayed = true,
            decidedAt = customNow,
        )
        relayedWire.copyWith(decidedAt = customNow).toString().assert().contains("decidedAt=$customNow")
        intake.execute(relayedWire, null)
        n.stockState(ref1)!!.lastReceivedAt.assert().isNotEqualTo(customNow)

        // 2. Internal non-relayed scheduled command carrying decidedAt >= due: skips wait and decides at customNow!
        val ref2 = stockType.ref(Caller.DEFAULT_TENANT, "derived-1")
        val scheduleHeaders = ScheduleContext("t#k@1", "k", 1, customNow).headers()
        val derivedWire = CommandWire.of(
            type = "shop.stock.ReceiveStock",
            id = "c-derived",
            requestId = "r-derived",
            ref = ref2,
            body = ClusterCodec.mapper.valueToTree(ReceiveStock(5)),
            headers = scheduleHeaders,
            relayed = false,
            decidedAt = customNow,
        )
        intake.execute(derivedWire, null)
        n.stockState(ref2)!!.lastReceivedAt.assert().isEqualTo(customNow)
    }
}
