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

import kotlinx.coroutines.async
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
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The wait a published record carries, end to end (#7808), beside [CrossContextWaitTest]: the sales context publishes
 * its orders, a saga of its own confirms each order placed, and a projection of the stock context reads the orders.
 *
 * - A chain through both has the root command's record go out without its wait, which goes on in the sales context,
 *   and the confirmation's record with it, which the stock's projection answers from the topic.
 * - A wait past its deadline when the sink reaches its entry goes out with no record.
 * - The sales node reads no contract of the stock to decide: whatever its copy of the stock's contract says of the
 *   projection, the wait goes out and is answered.
 * - The sink reads a wait's deadline by the node's clock, not the system's.
 */
class PublishedWaitTest {
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(ORDERS, PARTITIONS) }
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

    /** The stock's Manifest with its projection [board]. */
    private fun stockManifestWith(board: SubscriptionManifest): Manifest = stockManifest().let { manifest ->
        manifest.copyWith(contexts = manifest.contexts.map { it.copyWith(subscriptions = listOf(board)) })
    }

    /** The stock Manifest: a projection of the published orders. */
    private val stockManifest: Manifest = stockManifestWith(
        SubscriptionManifest(
            name = BOARD,
            kind = SubscriptionKind.PROJECTION,
            source = SubscriptionSource(SALES, listOf("order")),
            function = FunctionManifest(FunctionKind.PROJECT, STOCK, "Board", "onOrder"),
        ),
    )

    /** What a copy of the stock's contract the sales service was built with may say of the stock's projection. */
    enum class StockCopy {
        /** An older copy, in which the projection read another context. */
        READS_ANOTHER_CONTEXT,

        /** An older copy, in which the name was an `@OnCommitted` handler. */
        ON_COMMITTED,

        /**
         * The current contract as the build writes it for a handler of a peer's events by type that names no
         * aggregate: a source with no context, which only the stock's own merged Manifest fills in.
         */
        BY_EVENT_TYPE,
    }

    private fun stockContract(copy: StockCopy): Manifest = stockManifestWith(
        when (copy) {
            StockCopy.READS_ANOTHER_CONTEXT -> SubscriptionManifest(
                name = BOARD,
                kind = SubscriptionKind.PROJECTION,
                source = SubscriptionSource(STOCK, listOf("item")),
                function = FunctionManifest(FunctionKind.PROJECT, STOCK, "Board", "onOrder"),
            )

            StockCopy.ON_COMMITTED -> SubscriptionManifest(
                name = BOARD,
                kind = SubscriptionKind.SAGA,
                source = SubscriptionSource(),
                function = FunctionManifest(FunctionKind.SAGA, STOCK, "Board", "onOrder"),
                committed = listOf("sales.order.PlaceOrder"),
            )

            StockCopy.BY_EVENT_TYPE -> SubscriptionManifest(
                name = BOARD,
                kind = SubscriptionKind.PROJECTION,
                source = SubscriptionSource(
                    events = listOf("OrderPlaced"),
                    eventSchemas = listOf(Manifest.schemaRef(OrderPlaced::class.java.name)),
                ),
                function = FunctionManifest(FunctionKind.PROJECT, STOCK, "Board", "onOrder"),
            )
        },
    )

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

    /**
     * A sales node over [backends], holding [stockContract] as its copy of the stock's contract, publishing its orders
     * unless [publishing] is false, its time [clock]'s.
     */
    private fun salesNode(
        backends: InMemoryBackends = InMemoryBackends(PARTITIONS),
        stockContract: Manifest = stockManifest,
        publishing: Boolean = true,
        clock: Clock = Clock.systemUTC(),
    ): ServiceNode {
        val sinks = PublishedSinks.topics(salesManifest, topics, UNMASKED, PARTITIONS, PREFIX).factory
        val saga = SubscriptionBindings(mapOf(SALES to listOf(confirmer)))
        return ServiceNode(
            SALES_SERVICE,
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel()),
            salesManifest,
            backends,
            channel,
            remoteSignals = signals,
            options = fastNodeOptions(),
            subscriptions = if (publishing) saga + sinks else saga,
            contracts = ContractDirectory(salesManifest, listOf(peer(stockContract))),
            topics = SourceTopics(topics, PREFIX, topics),
            clock = clock,
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
    }

    /** The stock node, reading the order stream. */
    private suspend fun stockStarted() {
        stockNode().also {
            it.start()
            it.topicSubscriptions.getValue(ORDERS).awaitStarted()
        }
    }

    /** The results of placing the order [id] on [sales], waiting for [chain] at most [timeout]. */
    private suspend fun ServiceNode.place(id: String, chain: List<Hop>, timeout: Duration = 10.seconds) =
        context(SALES).let { context ->
            val command =
                Command("place-$id", "place-$id", ORDER.ref(TENANT, id), PlaceOrder(2), wait = WaitPlan(chain, timeout))
            context.coordinator.stream(context.models.first(), command).toList()
        }

    /** The records of the order [id] on the sales context's published topic. */
    private fun records(id: String): List<StateEventRecord> =
        topics.messages(ORDERS).map { EnvelopeCodec.stateEventOf(it.value) }.filter { it.ref.id == id }

    /** The record of the order [id]'s placing, once the sink published it. */
    private suspend fun placed(id: String): StateEventRecord {
        eventually { records(id).any { it.version == 1 } }
        return records(id).single { it.version == 1 }
    }

    @Test
    fun `a record should carry the wait only where the stream's reader answers its next hop`(): Unit = runBlocking {
        stockStarted()
        val sales = salesNode().also { it.start() }
        val chain = listOf(Hop.handled(CONFIRMER, SALES), Hop.handled(BOARD, STOCK))
        val results = sales.place("o-1", chain)
        results.map { it.hop }.assert().containsExactlyElementsOf(chain)
        results.all { it.status == CommandResult.Status.SUCCEEDED }.assert().isTrue()
        results.last().function.context.assert().isEqualTo(STOCK)
        val (root, confirmed) = records("o-1").sortedBy { it.version }
        // The root command's record: its wait goes on at the sales saga, which reads the log, not the topic.
        root.version.assert().isEqualTo(1)
        root.transport?.wait.assert().isNull()
        // The confirmation the saga derived: its wait goes on at the stock's projection, a reader of the topic.
        confirmed.version.assert().isEqualTo(2)
        val wait = confirmed.transport!!.wait!!
        wait.remaining.assert().containsExactly(Hop.handled(BOARD, STOCK))
        wait.origin.node.assert().isEqualTo("sales-1")
        wait.origin.service.assert().isEqualTo(SALES_SERVICE)
        // #7856: neither published topic records nor stored log rows carry the origin's internal host:port address.
        topics.messages(ORDERS).forEach { message ->
            val raw = message.value.decodeToString()
            raw.assert().doesNotContain("sales-1.internal", ":9090", "\"address\"")
        }
        val storedTransports = sales.context(SALES).log.readEntries(ORDER.ref(TENANT, "o-1")).toList()
            .mapNotNull { it.transport?.decodeToString() }
        storedTransports.assert().isNotEmpty()
        storedTransports.forEach { raw ->
            raw.assert().doesNotContain("sales-1.internal", ":9090", "\"address\"")
        }
        val confirmedRaw = topics.messages(ORDERS)
            .map { me.ahoo.wow.spi.json.WowJson.mapper.readTree(it.value) }
            .single { it["payload"]["ref"]["id"].asString() == "o-1" && it["payload"]["version"].asInt() == 2 }
        val originJson = confirmedRaw["transport"]["wait"]["origin"]
        originJson.properties().map { it.key }.assert().containsExactly("node", "service")
        originJson["node"].asString().assert().isEqualTo("sales-1")
        originJson["service"].asString().assert().isEqualTo(SALES_SERVICE)
        boarded.filter { it.ref.id == "o-1" }.assert().isNotEmpty()
    }

    @Test
    fun `the sink should read a wait's deadline by the node's clock`(): Unit = runBlocking {
        // The node's clock is a day behind the system's: by the system's, every wait it starts is past its deadline.
        val behind = Clock.offset(Clock.systemUTC(), java.time.Duration.ofDays(-1))
        val sales = salesNode(clock = behind).also { it.start() }
        val waiting = async { sales.place("o-4", listOf(Hop.handled(BOARD, STOCK))) }
        val wait = placed("o-4").transport!!.wait!!
        wait.remaining.assert().containsExactly(Hop.handled(BOARD, STOCK))
        wait.expiredAt(System.currentTimeMillis()).assert().isTrue()
        wait.expiredAt(behind.millis()).assert().isFalse()
        waiting.cancel()
    }

    @Test
    fun `a record whose wait is past its deadline when the sink reaches it should carry none`(): Unit = runBlocking {
        val backends = InMemoryBackends(PARTITIONS)
        // No stock node reads the orders, and no sink publishes them yet: the wait times out.
        val history = salesNode(backends, publishing = false).also { it.start() }
        val result = history.place("o-2", listOf(Hop.handled(BOARD, STOCK)), timeout = 1.seconds).last()
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        history.stop()
        nodes -= history
        channel.unbind(history.address)
        // A node that publishes them starts from the log's beginning, past the wait's deadline.
        salesNode(backends).start()
        placed("o-2").transport?.wait.assert().isNull()
    }

    @ParameterizedTest
    @EnumSource(StockCopy::class)
    fun `a wait through another context's subscription should be answered whatever the copy of its contract says`(
        copy: StockCopy,
    ): Unit = runBlocking {
        stockStarted()
        val sales = salesNode(stockContract = stockContract(copy)).also { it.start() }
        val result = sales.place("o-3", listOf(Hop.handled(BOARD, STOCK))).last()
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.hop.assert().isEqualTo(Hop.handled(BOARD, STOCK))
        placed("o-3").transport!!.wait!!.remaining.assert().containsExactly(Hop.handled(BOARD, STOCK))
    }

    private companion object {
        const val PARTITIONS = 4
        const val ORDERS = PREFIX + "wow.sales.order.state"
        const val CONFIRMER = "Confirmer.onOrderPlaced"
        const val BOARD = "Board.onOrder"
    }
}
