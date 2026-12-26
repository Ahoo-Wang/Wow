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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.command.StockItems
import me.ahoo.wow.runtime.command.peer
import me.ahoo.wow.runtime.command.stockManifest
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A lagging saga cancelling a schedule on an aggregate deleted meanwhile (#7508): both same-context and cross-context
 * cancels succeed without parking the saga, a schedule kept on a deleted aggregate has its timer cancelled, and a
 * missing target still rejects and parks a saga without an `@OnRejected` handler.
 */
class SagaCancelDeletedScheduleTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val seq = AtomicInteger()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    data class DeleteWithCleanup(val key: String = "cleanup")
    data class FollowUp(val note: String = "")
    data class FollowedUp(val note: String)

    private fun orderModelWithCleanup(): AggregateModel<OrderState> = aggregate<OrderState>(SHOP, "order") {
        initial { OrderState() }
        decide<PlaceOrder>(Creation.REQUIRED) { _, body ->
            schedule(PAY_TIMEOUT, ScheduleRule.after(body.payWithinMillis.milliseconds), CancelOrder("unpaid"))
            Decision.events(OrderPlaced(body.payWithinMillis))
        }
        decide<PayOrder> { _, _ -> Decision.events(OrderPaid()) }
        decide<CancelOrder>(onDeleted = true) { _, body -> Decision.events(OrderCancelled(body.reason)) }
        decide<DeleteWithCleanup> { _, body ->
            schedule(body.key, ScheduleRule.after(60.seconds), CancelOrder("cleanup"))
            Decision.events(AggregateDeleted())
        }
        decide<FollowUp> { _, body -> Decision.events(FollowedUp(body.note)) }
        evolve<OrderPlaced> { status = "PLACED" }
        evolve<OrderPaid> { status = "PAID" }
        evolve<OrderCancelled> { status = "CANCELLED" }
        evolve<FollowedUp> { }
    }

    private fun cleanupManifest(): Manifest {
        val commands = listOf(
            PlaceOrder::class.java to Creation.REQUIRED,
            PayOrder::class.java to Creation.NONE,
            CancelOrder::class.java to Creation.NONE,
            DeleteWithCleanup::class.java to Creation.NONE,
            FollowUp::class.java to Creation.NONE,
        )
        val events = listOf(
            OrderPlaced::class.java,
            OrderPaid::class.java,
            OrderCancelled::class.java,
            FollowedUp::class.java,
        )
        return Manifest(
            service = ServiceInfo(SHOP_SERVICE),
            contexts = listOf(
                ContextManifest(
                    SHOP,
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest(Manifest.schemaRef("$SHOP.order")),
                            commands = commands.map { (command, creation) ->
                                CommandManifest(
                                    command.simpleName,
                                    schema = Manifest.schemaRef("$SHOP.order.${command.simpleName}"),
                                    creation = creation,
                                )
                            } + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(SHOP, "order", it) },
                            events = events.map {
                                EventManifest(
                                    it.simpleName,
                                    schema = Manifest.schemaRef("$SHOP.order.${it.simpleName}")
                                )
                            },
                        ),
                    ),
                ),
            ),
            defs = buildMap {
                put("$SHOP.order", mapOf("type" to "object", CLASS_KEYWORD to OrderState::class.java.name))
                commands.forEach { (c, _) ->
                    put(
                        "$SHOP.order.${c.simpleName}",
                        mapOf("type" to "object", CLASS_KEYWORD to c.name)
                    )
                }
                events.forEach { e ->
                    put(
                        "$SHOP.order.${e.simpleName}",
                        mapOf("type" to "object", CLASS_KEYWORD to e.name)
                    )
                }
            },
        )
    }

    private fun shopNode(
        backends: TimedBackends,
        model: AggregateModel<OrderState> = orderModel(),
        manifest: Manifest = shopManifest(),
        subscriptions: SubscriptionFactory = SubscriptionFactory.NONE,
        topics: SourceTopics? = null,
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        "shop-1",
        "shop-1.internal:9090",
        listOf(model),
        manifest,
        backends,
        channel,
        options = fastNodeOptions().copyWith(
            timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 1.seconds, claimTtl = 300.milliseconds),
        ),
        subscriptions = subscriptions,
        contracts = ContractDirectory(manifest, listOf(peer(stockManifest()))),
        topics = topics,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun ServiceNode.send(id: String, body: Any): CommandResult {
        val context = context(SHOP)
        val n = seq.incrementAndGet()
        return context.coordinator.execute(
            context.models.first(),
            Command("c-$n", "r-$n", order(id), body, wait = WaitPlan.COMMITTED),
        )
    }

    private suspend fun ServiceNode.checkpoint(subscription: String, ref: AggregateRef): Long {
        val context = context(SHOP)
        val partition = Partitioner.partitionOf(ref, context.backends.log.partitions)
        return context.backends.checkpoints.loadCheckpoint(CheckpointGroup.of(context.group), subscription, partition)?.position ?: 0L
    }

    @Test
    fun `a lagging same-context saga cancelling a schedule after the target is deleted does not park`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val saga = ProcessorBinding.saga<OrderState>(
                "OrderSaga",
                "onOrderPaid",
                OrderState::class.java,
            ) { event, context ->
                if (event.events.any { it is OrderPaid }) {
                    entered.complete(Unit)
                    release.await()
                    context.cancelSchedule(PAY_TIMEOUT, event.ref)
                }
                emptyList()
            }
            val backends = TimedBackends()
            val node = shopNode(backends, subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga)))).also {
                it.start()
            }

            node.send("o-1", PlaceOrder(payWithinMillis = 60_000)).status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            node.send("o-1", PayOrder(cancelTimeout = false)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            // Hold the saga before it cancels, then delete the aggregate meanwhile.
            entered.await()
            node.send("o-1", DeleteAggregate()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            release.complete(Unit)

            // Wait for the saga subscription's checkpoint to advance past the DeleteAggregate commit (3 streams).
            val head = node.context(SHOP).backends.log.head(
                Partitioner.partitionOf(order("o-1"), node.context(SHOP).backends.log.partitions),
            )!!
            eventually { node.checkpoint("OrderSaga.onOrderPaid", order("o-1")) >= head }

            val subId = SubscriptionId(SHOP, "OrderSaga.onOrderPaid")
            backends.backends(SHOP).ledger.parked(subId, order("o-1")).assert().isNull()
        }

    @Test
    fun `a saga cancelling a schedule kept on a deleted aggregate cancels its timer without parking`(): Unit =
        runBlocking {
            val target = order("deleted-target")
            val saga = ProcessorBinding.saga<OrderState>(
                "CleanupSaga",
                "onFollowUp",
                OrderState::class.java,
            ) { event, context ->
                if (event.events.any { it is FollowedUp }) {
                    context.cancelSchedule("cleanup", target)
                }
                emptyList()
            }
            val backends = TimedBackends()
            val node = shopNode(
                backends,
                model = orderModelWithCleanup(),
                manifest = cleanupManifest(),
                subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
            ).also { it.start() }

            node.send("deleted-target", PlaceOrder(payWithinMillis = 60_000))
            node.send("deleted-target", DeleteWithCleanup("cleanup"))
            eventually { backends.backends(SHOP).timers!!.find(target, "cleanup")?.status == TimerStatus.PENDING }

            // Another order commits FollowUp, triggering the saga to cancel the deleted target's cleanup schedule.
            node.send("trigger", PlaceOrder(payWithinMillis = 60_000))
            node.send("trigger", FollowUp("stop-cleanup"))

            eventually { backends.backends(SHOP).timers!!.find(target, "cleanup")?.status == TimerStatus.CANCELLED }
            val subId = SubscriptionId(SHOP, "CleanupSaga.onFollowUp")
            backends.backends(SHOP).ledger.parked(subId, order("trigger")).assert().isNull()
        }

    private fun stockNode(topics: InMemoryTopics, stock: StockItems): ServiceNode = ServiceNode(
        "stock-service",
        "stock-1",
        "stock-1.internal:9090",
        listOf(stock.model),
        stockManifest(),
        InMemoryBackends(STOCK_PARTITIONS),
        channel,
        options = fastNodeOptions(),
        contracts = ContractDirectory(stockManifest()),
        topics = SourceTopics(topics, PREFIX, topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    @Test
    fun `a lagging cross-context saga cancelling a schedule after the peer target is deleted does not park`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(2).also {
                it.create(STOCK_COMMANDS, STOCK_PARTITIONS)
                it.create(SHOP_RECEIPTS, SHOP_PARTITIONS)
            }
            val stock = StockItems()
            val stockNode = stockNode(topics, stock).also { it.start() }

            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val targetItem = ITEM.ref(TENANT, "o-1")
            val saga = ProcessorBinding.saga<OrderState>(
                "CrossSaga",
                "onOrderPaid",
                OrderState::class.java,
                schedules = listOf(Reserve::class.java),
            ) { event, context ->
                if (event.events.any { it is OrderPaid }) {
                    entered.complete(Unit)
                    release.await()
                    context.cancelSchedule("hold", targetItem)
                }
                emptyList()
            }
            val shopBackends = TimedBackends()
            val shopNode = shopNode(
                shopBackends,
                subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
                topics = SourceTopics(topics, PREFIX, topics),
            ).also { it.start() }

            val stockCtx = stockNode.context("stock")
            stockCtx.coordinator.execute(
                stock.model,
                Command("s-1", "sr-1", targetItem, Reserve(1), wait = WaitPlan.COMMITTED),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            shopNode.send("o-1", PlaceOrder(payWithinMillis = 60_000))
            shopNode.send("o-1", PayOrder(cancelTimeout = false))
            entered.await()

            stockCtx.coordinator.execute(
                stock.model,
                Command("s-2", "sr-2", targetItem, DeleteAggregate(), wait = WaitPlan.COMMITTED),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            release.complete(Unit)

            val stockPartition = Partitioner.partitionOf(targetItem, STOCK_PARTITIONS)
            eventually {
                val intake = CheckpointGroup.of(intakeGroup(stockCtx.group.service, stockCtx.group.name))
                (stockCtx.backends.checkpoints.loadCheckpoint(intake, "wow.commands", stockPartition)?.position ?: 0L) >= 1L
            }

            topics.messages(SHOP_RECEIPTS).assert().isEmpty()
            val receiptsSub = SubscriptionId(SHOP, "wow.receipts.$SHOP")
            shopBackends.backends(SHOP).ledger.parked(receiptsSub, order("o-1")).assert().isNull()
            shopBackends.backends(SHOP).ledger.parked(SubscriptionId(SHOP, "CrossSaga.onOrderPaid"), order("o-1"))
                .assert().isNull()
        }

    @Test
    fun `a saga cancelling a schedule on a missing target is still rejected and parks without a handler`(): Unit =
        runBlocking {
            val saga = ProcessorBinding.saga<OrderState>(
                "MissingSaga",
                "onOrderPaid",
                OrderState::class.java,
            ) { event, context ->
                if (event.events.any { it is OrderPaid }) {
                    context.cancelSchedule(PAY_TIMEOUT, order("never-created"))
                }
                emptyList()
            }
            val backends = TimedBackends()
            val node = shopNode(backends, subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga)))).also {
                it.start()
            }

            node.send("o-1", PlaceOrder(payWithinMillis = 60_000))
            node.send("o-1", PayOrder(cancelTimeout = false))

            val subId = SubscriptionId(SHOP, "MissingSaga.onOrderPaid")
            eventually { backends.backends(SHOP).ledger.parked(subId, order("o-1")) != null }
            val parked = backends.backends(SHOP).ledger.parked(subId, order("o-1"))!!
            parked.reason.assert().contains(FrameworkCodes.AGGREGATE_NOT_FOUND)
                .contains("never-created")
        }

    private companion object {
        const val PREFIX = "test."
        const val STOCK_PARTITIONS = 4

        /** The partitions of the shop's log, [TimedBackends]' default. */
        const val SHOP_PARTITIONS = 4
        const val STOCK_COMMANDS = PREFIX + "wow.stock.commands"
        const val SHOP_RECEIPTS = PREFIX + "wow.shop.receipts"
    }
}
