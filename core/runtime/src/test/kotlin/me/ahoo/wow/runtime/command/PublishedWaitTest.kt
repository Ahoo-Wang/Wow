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
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.subscribe.StateEvent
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
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.sink.UNMASKED
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * The wait a published record carries, end to end (#7808), beside [CrossContextWaitTest]: the sales context publishes
 * its orders, a saga of its own confirms each order placed, and a projection of the stock context reads the orders.
 * A chain through both has the root command's record go out without its wait, which goes on in the sales context,
 * and the confirmation's record with it, which the stock's projection answers from the topic.
 */
class PublishedWaitTest {
    private val topics = InMemoryTopics(2).also { it.create(ORDERS, PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val boarded = CopyOnWriteArrayList<StateEvent<OrderView>>()

    /** The stock context's view of a published order. */
    data class OrderView(val quantity: Int, val cancelled: Boolean)

    /** Every node's signals to another node go straight to that node's waits. */
    private val signals = SignalSender { origin: Origin, signal: WaitSignal, _ ->
        nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
    }

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    /** The sales Manifest: it publishes its orders, and its saga confirms each order placed. */
    private val salesManifest: Manifest = salesManifest().let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                it.copyWith(
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = CONFIRMER,
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource(SALES, listOf("order")),
                            function = FunctionManifest(FunctionKind.SAGA, SALES, "Confirmer", "onOrderPlaced"),
                            derives = listOf(Manifest.schemaRef(ConfirmOrder::class.java.name)),
                        ),
                    ),
                    published = listOf(PublishedManifest("order", PublishedManifest.defaultTopic(SALES, "order"))),
                )
            },
        )
    }

    /** The stock Manifest: a projection of the published orders. */
    private val stockManifest: Manifest = stockManifest().let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map {
                it.copyWith(
                    subscriptions = listOf(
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

    private val board = ProcessorBinding.project<OrderView>(
        "Board",
        "onOrder",
        OrderView::class.java,
        startFrom = StartFrom.BEGINNING,
        aggregates = listOf("sales.order"),
    ) { event, _ -> boarded += event }

    /** Confirms each order placed: a command of the sales context itself. */
    private val confirmer = ProcessorBinding.saga(
        "Confirmer",
        "onOrderPlaced",
        OrderState::class.java,
        derives = listOf(ConfirmOrder::class.java),
    ) { event, _ ->
        event.events.filterIsInstance<OrderPlaced>().map {
            CommandRequest.to(ORDER.ref(event.ref.tenantId, event.ref.id), ConfirmOrder())
        }
    }

    private fun stockNode(): ServiceNode = ServiceNode(
        STOCK_SERVICE,
        "stock-1",
        "stock-1.internal:9090",
        listOf(StockItems().model),
        stockManifest,
        InMemoryBackends(PARTITIONS),
        channel,
        remoteSignals = signals,
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(STOCK to listOf(board))),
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
        subscriptions = SubscriptionBindings(mapOf(SALES to listOf(confirmer))) +
            PublishedSinks.topics(salesManifest, topics, UNMASKED, PARTITIONS, PREFIX).factory,
        contracts = ContractDirectory(salesManifest, listOf(peer(stockManifest))),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    /** The records of the order [id] on the sales context's published topic. */
    private fun records(id: String): List<StateEventRecord> =
        topics.messages(ORDERS).map { EnvelopeCodec.stateEventOf(it.value) }.filter { it.ref.id == id }

    @Test
    fun `a record should carry the wait only where the stream's reader answers its next hop`(): Unit = runBlocking {
        stockNode().also {
            it.start()
            it.topicSubscriptions.getValue(ORDERS).awaitStarted()
        }
        val sales = salesNode().also { it.start() }
        val context = sales.context(SALES)
        val chain = listOf(Hop.handled(CONFIRMER, SALES), Hop.handled(BOARD, STOCK))
        val order = ORDER.ref(TENANT, "o-1")
        val command = Command("place-o-1", "place-o-1", order, PlaceOrder(2), wait = WaitPlan(chain, 10.seconds))
        val results = context.coordinator.stream(context.models.first(), command).toList()
        results.map { it.hop }.assert().containsExactlyElementsOf(chain)
        results.all { it.status == CommandResult.Status.SUCCEEDED }.assert().isTrue()
        results.last().function.context.assert().isEqualTo(STOCK)
        val (placed, confirmed) = records("o-1").sortedBy { it.version }
        // The root command's record: its wait goes on at the sales saga, which reads the log, not the topic.
        placed.version.assert().isEqualTo(1)
        placed.transport?.wait.assert().isNull()
        // The confirmation the saga derived: its wait goes on at the stock's projection, a reader of the topic.
        confirmed.version.assert().isEqualTo(2)
        val wait = confirmed.transport!!.wait!!
        wait.remaining.assert().containsExactly(Hop.handled(BOARD, STOCK))
        wait.origin.node.assert().isEqualTo("sales-1")
        boarded.filter { it.ref.id == "o-1" }.assert().isNotEmpty()
    }

    private companion object {
        const val PARTITIONS = 4
        const val ORDERS = PREFIX + "wow.sales.order.state"
        const val CONFIRMER = "Confirmer.onOrderPlaced"
        const val BOARD = "Board.onOrder"
    }
}
