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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The wait context a published record carries (#7808): it names the node the wait started on, with its internal
 * address, and every reader of the stream's topic reads it, so the transport sink publishes it only while a reader of
 * the stream may answer it. The wait is not past its deadline, and the hop its entry waits for next is a subscription
 * of another context that reads the stream, as the node's contracts declare it, or a hop the node cannot tell of:
 * naming no context, or one its contracts do not settle, since a contract is the copy the node was built with and may
 * be older than its context. A store's sink, the service's own, keeps the wait as the log's entry holds it.
 *
 * The stream is the shop's orders; the stock's contract declares which of its subscriptions read them. Each row runs
 * for a stream published with its state and without it.
 */
class SinkPublishedWaitTest {
    data class SetPrice(val amount: BigDecimal)

    data class Priced(val amount: BigDecimal)

    class PricedOrder {
        var amount: BigDecimal = BigDecimal.ZERO
    }

    private val type = AggregateType(SHOP, "order")
    private val model: AggregateModel<PricedOrder> = aggregate<PricedOrder>(SHOP, "order") {
        initial { PricedOrder() }
        decide<SetPrice>(Creation.ALLOWED) { _, body -> Decision.events(Priced(body.amount)) }
        evolve<Priced> { amount = it.amount }
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val kernel = Kernel(log, codec = codec)
    private val views = SharedStates(codec, mapOf(NAME to setOf(type)))
    private val executor = Executor(kernel, views = views)
    private val written = CopyOnWriteArrayList<StateEventRecord>()
    private val commands = AtomicInteger()
    private val clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC)

    private fun subscription(
        name: String,
        kind: SubscriptionKind,
        source: SubscriptionSource,
        committed: List<String>? = null,
    ) = SubscriptionManifest(
        name = name,
        kind = kind,
        source = source,
        function = FunctionManifest(
            if (kind == SubscriptionKind.SAGA) FunctionKind.SAGA else FunctionKind.PROJECT,
            STOCK,
            name.substringBefore('.'),
            name.substringAfter('.'),
        ),
        committed = committed,
    )

    /**
     * The stock's contract as the shop was built with it: two subscriptions that read the shop's orders, two that do
     * not (of the stock's own items, and a receipt handler), and one of another shop stream, which a newer version may
     * extend to the orders.
     */
    private val stock = ContextManifest(
        STOCK,
        subscriptions = listOf(
            subscription(BOARD, SubscriptionKind.PROJECTION, SubscriptionSource(SHOP, listOf("order"))),
            // A saga of every stream the shop publishes.
            subscription(PICKER, SubscriptionKind.SAGA, SubscriptionSource(SHOP)),
            subscription(SHELF, SubscriptionKind.PROJECTION, SubscriptionSource(STOCK, listOf("item"))),
            subscription(CARTS, SubscriptionKind.PROJECTION, SubscriptionSource(SHOP, listOf("cart"))),
            // An @OnCommitted handler, which the success receipts of the commands it answers signal on the receipts
            // topic, whatever source its processor names.
            subscription(
                PRICING,
                SubscriptionKind.SAGA,
                SubscriptionSource(SHOP, listOf("order")),
                committed = listOf("shop.order.SetPrice"),
            ),
        ),
    )

    /** The shop service's own Manifest. */
    private val own = Manifest(service = ServiceInfo("shop-service"), contexts = listOf(ContextManifest(SHOP)))

    /** The shop's own Manifest, and the stock's contract as its api jar carries it. */
    private val contracts = ContractDirectory(
        own,
        listOf(ManifestFragment("stock-api.jar!/META-INF/wow/contract.json", Manifest(contexts = listOf(stock)))),
    )

    private fun sink(
        includeState: Boolean,
        published: Boolean = true,
        contracts: ContractDirectory = this.contracts,
    ) = SinkSubscription(
        NAME,
        type,
        { written += it },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        includeState,
        masks = null,
        everyCommit = published,
        published = published,
        contracts = contracts,
        clock = clock,
    )

    /** The record [sink] writes of a commit whose log entry carries [transport]. */
    private suspend fun recordOf(sink: SinkSubscription, transport: Transport?): StateEventRecord {
        val id = commands.incrementAndGet()
        val command = Command("c-$id", "r-$id", type.ref("t", "o-1"), SetPrice(BigDecimal.ONE))
        val stream = (executor.execute(model, command) as CommandOutcome.Committed).stream
        val position = log.positionOf(stream.ref, stream.version)
        sink.subscription.handle(sink.subscription.decoder.decode(stream, position, transport))
        return written.last()
    }

    /** That [sink]'s record of an entry with [wait] carries it, with the trace and without. */
    private suspend fun carries(sink: SinkSubscription, wait: WaitContext) {
        recordOf(sink, Transport(wait, trace = TRACE)).transport.assert().isEqualTo(Transport(wait, trace = TRACE))
        recordOf(sink, Transport(wait)).transport.assert().isEqualTo(Transport(wait))
    }

    /** That [sink]'s record of an entry with [wait] carries none: the trace alone, or no transport. */
    private suspend fun carriesNone(sink: SinkSubscription, wait: WaitContext) {
        recordOf(sink, Transport(wait, trace = TRACE)).transport.assert().isEqualTo(Transport(trace = TRACE))
        recordOf(sink, Transport(wait)).transport.assert().isNull()
    }

    private fun waitOf(vararg remaining: Hop, origin: Origin = ORIGIN, deadline: Long = Long.MAX_VALUE) =
        WaitContext("w", origin, remaining.toList(), deadline)

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a command that waits for nothing beyond COMMITTED should carry no wait`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        recordOf(sink, null).transport.assert().isNull()
        recordOf(sink, Transport(trace = TRACE)).transport.assert().isEqualTo(Transport(trace = TRACE))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait whose chain goes on or ends in its own context should carry none`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        listOf(
            waitOf(Hop.handled("OrderView.onEvent", SHOP)),
            // A saga of the context whose commands carry the chain on into another one: they carry it, not the
            // record, even when the hop after the saga's is a subscription of another context that reads the stream.
            waitOf(Hop.handled("Fulfilment.onOrder", SHOP), Hop.committed(STOCK)),
            waitOf(Hop.handled("Fulfilment.onOrder", SHOP), Hop.handled(BOARD, STOCK)),
            // The hop's context decides, not the service of the node the wait started on.
            waitOf(Hop.handled("OrderView.onEvent", SHOP), origin = Origin(FRONT, "f-1", "10.0.0.9:9090")),
            // A wait with no hop left: the kernel stores none so, but nothing a reader answers is in it.
            waitOf(),
        ).forEach { carriesNone(sink, it) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait whose next hop reads the stream in another context should carry it`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        listOf(
            waitOf(Hop.handled(BOARD, STOCK)),
            waitOf(Hop.handled(PICKER, STOCK), Hop.committed(STOCK)),
            // Started on a node of the reader's own service: still the hop's context against the stream's.
            waitOf(Hop.handled(BOARD, STOCK), origin = Origin(STOCK, "s-1", "10.0.0.8:9090")),
            // At its deadline, not past it.
            waitOf(Hop.handled(BOARD, STOCK), deadline = NOW),
        ).forEach { carries(sink, it) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait whose next hop reads another context or receipts should carry none`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        listOf(
            // The stock's projection of its own items.
            waitOf(Hop.handled(SHELF, STOCK)),
            // An @OnCommitted handler: answered through the receipts topic, never the state topic.
            waitOf(Hop.handled(PRICING, STOCK), Hop.committed(SHOP)),
        ).forEach { carriesNone(sink, it) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait whose next hop the node cannot tell of should carry it`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        listOf(
            // A context the node has no contract of, which the plan check lets through where unknown contexts are
            // allowed, and a hop that names no context, which a reader takes as its own.
            waitOf(Hop.handled("Ledger.onOrder", "billing")),
            waitOf(Hop.handled("OrderView.onEvent")),
            // What the stock's contract, perhaps older than the stock, does not settle: a subscription it does not
            // declare, and one of the shop's carts, which a newer version may extend to the orders.
            waitOf(Hop.handled("Unknown.onOrder", STOCK)),
            waitOf(Hop.handled(CARTS, STOCK)),
        ).forEach { carries(sink, it) }
        // A node with no peer contract cannot tell of any other context's subscription.
        carries(sink(includeState, contracts = ContractDirectory(own)), waitOf(Hop.handled(SHELF, STOCK)))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait past its deadline should carry none`(includeState: Boolean): Unit = runBlocking {
        val sink = sink(includeState)
        listOf(
            waitOf(Hop.handled(BOARD, STOCK), deadline = NOW - 1),
            waitOf(Hop.handled("Ledger.onOrder", "billing"), deadline = NOW - 1),
            waitOf(Hop.handled("OrderView.onEvent"), deadline = 0),
        ).forEach { carriesNone(sink, it) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a store's sink should keep the wait whatever its next hop and deadline`(includeState: Boolean): Unit =
        runBlocking {
            val sink = sink(includeState, published = false)
            listOf(
                waitOf(Hop.handled("OrderView.onEvent", SHOP)),
                waitOf(Hop.handled(BOARD, STOCK)),
                waitOf(Hop.handled(SHELF, STOCK)),
                waitOf(Hop.handled(BOARD, STOCK), deadline = NOW - 1),
            ).forEach { carries(sink, it) }
        }

    private companion object {
        const val SHOP = "shop"
        const val STOCK = "stock"
        const val FRONT = "front"
        const val NAME = "wow.transport-sink.order"
        const val BOARD = "Board.onOrder"
        const val PICKER = "Picker.onOrder"
        const val SHELF = "Shelf.onItem"
        const val CARTS = "Carts.onCart"
        const val PRICING = "Pricing.onPriced"
        const val NOW = 1_700_000_000_000L
        val ORIGIN = Origin(SHOP, "n-1", "10.0.0.7:9090")
        val TRACE = mapOf("traceparent" to "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
    }
}
