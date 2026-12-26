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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.sink.UNMASKED
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A wait admitted at the node whose own sourced subscription answers its last hop, end to end (#7857): the stock
 * context reserves an item, its saga places an order of the same id in the sales context, which publishes its orders,
 * and the stock's projection of the published orders answers the wait from the topic, on the node that admitted it.
 * The node knows the projection from its own Manifest, as the sales node knows it from the stock's contract.
 */
class OwnSourcedWaitTest {
    private val topics = InMemoryTopics(PARTITIONS).also {
        it.create(ORDERS, PARTITIONS)
        it.create(SALES_COMMANDS, PARTITIONS)
    }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val boarded = CopyOnWriteArrayList<String>()
    private val items = StockItems().apply { broken = false }

    /** The stock context's view of a published order. */
    data class OrderView(val quantity: Int)

    /** Every node's signals to another node go straight to that node's waits. */
    private val signals = SignalSender { origin: Origin, signal: WaitSignal, _ ->
        nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    /** The sales Manifest: it publishes its orders. */
    private val salesManifest: Manifest = salesManifest().let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                val orders = PublishedManifest("order", PublishedManifest.defaultTopic(SALES, "order"))
                it.copyWith(published = listOf(orders))
            },
        )
    }

    /** The stock Manifest: a saga placing an order for each reservation, and a projection of the published orders. */
    private val stockManifest: Manifest = stockManifest().let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                it.copyWith(
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = REORDER,
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource(STOCK, listOf("item")),
                            function = FunctionManifest(FunctionKind.SAGA, STOCK, "Reorder", "onReserved"),
                            derives = listOf(Manifest.schemaRef(PlaceOrder::class.java.name)),
                        ),
                        SubscriptionManifest(
                            name = BOARD,
                            kind = SubscriptionKind.PROJECTION,
                            source = SubscriptionSource(SALES, listOf("order")),
                            function = FunctionManifest(FunctionKind.PROJECT, STOCK, "Board", "onOrder"),
                        ),
                    ),
                )
            },
        )
    }

    private val reorder = ProcessorBinding.saga(
        "Reorder",
        "onReserved",
        ItemState::class.java,
        derives = listOf(PlaceOrder::class.java),
    ) { event, _ ->
        event.events.filterIsInstance<Reserved>().map {
            CommandRequest.to(ORDER.ref(event.ref.tenantId, event.ref.id), PlaceOrder(it.quantity))
        }
    }

    private val board = ProcessorBinding.project<OrderView>(
        "Board",
        "onOrder",
        OrderView::class.java,
        startFrom = StartFrom.BEGINNING,
        aggregates = listOf("sales.order"),
    ) { event, _ -> boarded += event.ref.id }

    private fun stockNode(): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        listOf(items.model),
        stockManifest,
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(STOCK to listOf(reorder, board))),
        contracts = ContractDirectory(stockManifest, listOf(peer(salesManifest))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private fun salesNode(): ServiceNode = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(orderModel()),
        salesManifest,
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        subscriptions = PublishedSinks.topics(salesManifest, topics, UNMASKED, PARTITIONS, PREFIX).factory,
        contracts = ContractDirectory(salesManifest, listOf(peer(stockManifest))),
        topics = SourceTopics(topics, PREFIX, topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    @Test
    fun `a wait the node's own sourced subscription ends should be admitted there and answered from the topic`(): Unit =
        runBlocking {
            salesNode().start()
            val stock = stockNode().also {
                it.start()
                it.topicSubscriptions.getValue(ORDERS).awaitStarted()
            }
            val chain = listOf(Hop.handled(REORDER, STOCK), Hop.handled(BOARD, STOCK))
            val request = ServerCommandRequest.of(
                Reserve(2),
                ITEM.ref(TENANT, "i-1"),
                caller = Caller(TENANT, Scope("clerk"), subject = "clerk"),
                wait = WaitPlan(chain, 10.seconds),
            )
            val results = stock.gateway.send(request).toList()
            results.map { it.status to it.hop }.assert().isEqualTo(chain.map { CommandResult.Status.SUCCEEDED to it })
            results.last().function.context.assert().isEqualTo(STOCK)
            boarded.assert().contains("i-1")
        }

    @Test
    fun `the command's own hop naming the node's own sourced subscription should stay refused`(): Unit = runBlocking {
        salesNode().start()
        val stock = stockNode().also { it.start() }
        val request = ServerCommandRequest.of(
            Reserve(1),
            ITEM.ref(TENANT, "i-2"),
            caller = Caller(TENANT, Scope("clerk"), subject = "clerk"),
            wait = WaitPlan.of(Hop.handled(BOARD, STOCK)).within(10.seconds),
        )
        // The projection reads the sales orders, never the stock's own commits: refused, and the command not run.
        val result = stock.gateway.execute(request)
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
        result.error!!.message.assert().isEqualTo("Hop handled(stock/Board.onOrder) names an unknown subscription.")
        items.decided.assert().isEmpty()
    }

    @Test
    fun `a peer's command naming the node's own sourced subscription should stay refused for its topic`(): Unit =
        runBlocking {
            salesNode().start()
            val stock = stockNode().also { it.start() }
            val request = ServerCommandRequest.of(
                PlaceOrder(1),
                ORDER.ref(TENANT, "o-1"),
                caller = Caller(TENANT, Scope("clerk"), subject = "clerk"),
                wait = WaitPlan.of(Hop.handled(BOARD, STOCK)).within(10.seconds),
            )
            // A peer's command goes through its command topic, which answers at its COMMITTED at the latest.
            val result = stock.gateway.execute(request)
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
            result.error!!.message.assert().contains("command topic")
        }

    private companion object {
        const val PARTITIONS = 4
        const val ORDERS = PREFIX + "wow.sales.order.state"
        const val SALES_COMMANDS = PREFIX + "wow.sales.commands"
        const val REORDER = "Reorder.onReserved"
        const val BOARD = "Board.onOrder"
    }
}
