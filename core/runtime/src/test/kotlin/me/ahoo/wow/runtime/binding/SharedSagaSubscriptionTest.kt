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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.SagaMemberBinding
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionHandlerManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.DerivingPark
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end runtime verification of `@OnEvent(subscription = "…")` shared ordered saga subscriptions (#7453):
 * ordered dispatch, peer command ordering, identity preservation, receipts, hops, `DerivingPark`, and takeover.
 */
class SharedSagaSubscriptionTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val runtimes = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
        runtimes.forEach { it.stop() }
    }

    private data class OrderState(var id: String = "", var sku: String = "")
    private data class PlaceOrder(val sku: String)
    private data class CancelOrder(val sku: String)
    private data class PlaceAndCancel(val sku: String)
    private data class AddNote(val text: String)
    private data class OrderPlaced(val sku: String)
    private data class OrderCancelled(val sku: String)
    private data class OrderNoted(val text: String)

    private data class StockState(var sku: String = "", var steps: List<String> = emptyList())
    private data class ReserveStock(val orderId: String)
    private data class ReleaseStock(val orderId: String)
    private data class StockReserved(val orderId: String)
    private data class StockReleased(val orderId: String)
    private data class CheckLimit(val orderId: String)

    private val sales = "sales"
    private val inventory = "inventory"
    private val orderType = AggregateType(sales, "order")
    private val stockType = AggregateType(inventory, "stock")
    private val localStockType = AggregateType(sales, "stock")

    private fun orderModel() = aggregate<OrderState>(orderType.context, orderType.name) {
        initial { ref -> OrderState(ref.id) }
        decide<PlaceOrder>(Creation.REQUIRED) { _, cmd -> Decision.events(OrderPlaced(cmd.sku)) }
        decide<CancelOrder> { _, cmd -> Decision.events(OrderCancelled(cmd.sku)) }
        decide<PlaceAndCancel>(Creation.REQUIRED) { _, cmd ->
            Decision.events(OrderPlaced(cmd.sku), OrderCancelled(cmd.sku))
        }
        decide<AddNote> { _, cmd -> Decision.events(OrderNoted(cmd.text)) }
        evolve<OrderPlaced> { sku = it.sku }
        evolve<OrderCancelled> { }
        evolve<OrderNoted> { }
    }

    private fun stockModel(type: AggregateType, decided: MutableList<String>, rejectReleaseIfMissing: Boolean = false) =
        aggregate<StockState>(type.context, type.name) {
            initial { ref -> StockState(ref.id) }
            decide<ReserveStock>(Creation.ALLOWED) { _, cmd ->
                decided += "reserve:${cmd.orderId}"
                Decision.events(StockReserved(cmd.orderId))
            }
            decide<ReleaseStock>(Creation.ALLOWED) { state, cmd ->
                if (rejectReleaseIfMissing && "reserve:${cmd.orderId}" !in state.steps) {
                    Decision.reject("stock.no_reservation", "no reservation for ${cmd.orderId}")
                } else {
                    decided += "release:${cmd.orderId}"
                    Decision.events(StockReleased(cmd.orderId))
                }
            }
            evolve<StockReserved> { steps = steps + "reserve:${it.orderId}" }
            evolve<StockReleased> { steps = steps + "release:${it.orderId}" }
        }

    private fun orderAggregateManifest(context: String) = AggregateManifest(
        name = "order",
        state = StateManifest(Manifest.schemaRef(OrderState::class.java.name)),
        commands = listOf(
            CommandManifest(
                "PlaceOrder",
                schema = Manifest.schemaRef(PlaceOrder::class.java.name),
                creation = Creation.REQUIRED,
            ),
            CommandManifest("CancelOrder", schema = Manifest.schemaRef(CancelOrder::class.java.name)),
            CommandManifest(
                "PlaceAndCancel",
                schema = Manifest.schemaRef(PlaceAndCancel::class.java.name),
                creation = Creation.REQUIRED,
            ),
            CommandManifest("AddNote", schema = Manifest.schemaRef(AddNote::class.java.name)),
        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(context, "order", it) },
        events = listOf(
            EventManifest("OrderPlaced", schema = Manifest.schemaRef(OrderPlaced::class.java.name)),
            EventManifest("OrderCancelled", schema = Manifest.schemaRef(OrderCancelled::class.java.name)),
            EventManifest("OrderNoted", schema = Manifest.schemaRef(OrderNoted::class.java.name)),
        ),
    )

    private fun stockAggregateManifest(context: String, includeCheckLimit: Boolean = false) = AggregateManifest(
        name = "stock",
        state = StateManifest(Manifest.schemaRef(StockState::class.java.name)),
        commands = listOfNotNull(
            CommandManifest(
                "ReserveStock",
                schema = Manifest.schemaRef(ReserveStock::class.java.name),
                creation = Creation.ALLOWED,
            ),
            CommandManifest(
                "ReleaseStock",
                schema = Manifest.schemaRef(ReleaseStock::class.java.name),
                creation = Creation.ALLOWED,
            ),
            CommandManifest(
                "CheckLimit",
                schema = Manifest.schemaRef(CheckLimit::class.java.name),
                creation = Creation.ALLOWED,
            ).takeIf { includeCheckLimit },
        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(context, "stock", it) },
        events = listOf(
            EventManifest("StockReserved", schema = Manifest.schemaRef(StockReserved::class.java.name)),
            EventManifest("StockReleased", schema = Manifest.schemaRef(StockReleased::class.java.name)),
        ),
    )

    private fun defsOf(vararg types: Class<*>): Map<String, Map<String, Any>> =
        types.associate { it.name to mapOf("type" to "object", "x-wow-class" to it.name) }

    private fun sharedManifest(
        context: String,
        targetContext: String,
        includeLocalStock: Boolean = true,
    ): Manifest {
        val aggregates = listOfNotNull(
            orderAggregateManifest(context),
            stockAggregateManifest(context).takeIf { includeLocalStock },
        )
        val reserveName = "$targetContext.stock.ReserveStock"
        val releaseName = "$targetContext.stock.ReleaseStock"
        val shared = SubscriptionManifest(
            name = "OrderSaga.stock",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(context, listOf("order"), listOf("OrderCancelled", "OrderPlaced")),
            function = FunctionManifest(FunctionKind.SAGA, context, "OrderSaga", "stock"),
            derives = listOf(releaseName, reserveName),
            handlers = listOf(
                SubscriptionHandlerManifest(
                    "OrderSaga.onOrderPlaced",
                    listOf("OrderPlaced"),
                    derives = listOf(reserveName)
                ),
                SubscriptionHandlerManifest(
                    "OrderSaga.onOrderCancelled",
                    listOf("OrderCancelled"),
                    derives = listOf(releaseName)
                ),
            ),
        )
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    name = context,
                    aggregates = aggregates,
                    subscriptions = listOf(shared),
                    published = listOf(PublishedManifest("order", PublishedManifest.defaultTopic(context, "order"))),
                ),
            ),
            defs = defsOf(
                OrderState::class.java,
                StockState::class.java,
                PlaceOrder::class.java,
                CancelOrder::class.java,
                PlaceAndCancel::class.java,
                AddNote::class.java,
                OrderPlaced::class.java,
                OrderCancelled::class.java,
                OrderNoted::class.java,
                ReserveStock::class.java,
                ReleaseStock::class.java,
                StockReserved::class.java,
                StockReleased::class.java,
            ),
        )
    }

    private fun inventoryManifest(includeCheckLimit: Boolean = false): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = inventory,
                aggregates = listOf(stockAggregateManifest(inventory, includeCheckLimit = includeCheckLimit)),
            ),
        ),
        defs = defsOf(
            StockState::class.java,
            ReserveStock::class.java,
            ReleaseStock::class.java,
            CheckLimit::class.java,
            StockReserved::class.java,
            StockReleased::class.java,
        ),
    )

    private class LocalSharedFixture(
        val node: ServiceNode,
        val backends: InMemoryBackends,
        val decided: CopyOnWriteArrayList<String>,
        val committedReceipts: CopyOnWriteArrayList<CommandReceipt.Committed<*>>,
        val rejectedReceipts: CopyOnWriteArrayList<CommandReceipt.Rejected<*>>,
        val attempts: AtomicInteger,
    )

    private suspend fun startLocalSharedFixture(): LocalSharedFixture {
        val decided = CopyOnWriteArrayList<String>()
        val committedReceipts = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
        val rejectedReceipts = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()
        val attempts = AtomicInteger()
        val shared = localSharedBinding(committedReceipts, rejectedReceipts, attempts)
        val manifest = sharedManifest(sales, sales, includeLocalStock = true)
        val contracts = ContractDirectory(
            manifest,
            listOf(ManifestFragment("inv", inventoryManifest(includeCheckLimit = true))),
        )
        contracts.subscriptionOf(sales, "OrderSaga.stock")!!.name.assert().isEqualTo("OrderSaga.stock")
        contracts.subscriptionOf(sales, "OrderSaga.onOrderPlaced")!!.name.assert().isEqualTo("OrderSaga.stock")
        contracts.kindOf(sales, "OrderSaga.onOrderCancelled").assert().isEqualTo(FunctionKind.SAGA)
        contracts.covers("OrderSaga.onOrderPlaced", orderType).assert().isTrue()
        contracts.derivedContextsOf(sales, "OrderSaga.onOrderPlaced").assert().containsExactly(sales)

        val backends = InMemoryBackends(partitions = 2)
        val node = ServiceNode(
            "sales-svc",
            "sales-1",
            "sales-1.internal:9090",
            listOf(orderModel(), stockModel(localStockType, decided, rejectReleaseIfMissing = true)),
            manifest,
            backends,
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(mapOf(sales to listOf(shared))),
            contracts = contracts,
            caller = rejectingLimitCaller(),
        ).also { nodes += it }
        node.start()
        return LocalSharedFixture(node, backends, decided, committedReceipts, rejectedReceipts, attempts)
    }

    private fun localSharedMembers(attempts: AtomicInteger): List<SagaMemberBinding<OrderState, *>> = listOf(
        SagaMemberBinding.of<OrderState, OrderPlaced>(
            "OrderSaga",
            "onOrderPlaced",
            OrderPlaced::class.java,
            derives = listOf(ReserveStock::class.java),
            calls = listOf(CheckLimit::class.java),
        ) { typed, ctx ->
            if (typed.event.sku == "call-reject") {
                ctx.call(CommandRequest.to(stockType.ref(typed.ref.tenantId, "sku-call"), CheckLimit(typed.ref.id)))
            }
            val ref = localStockType.ref(typed.ref.tenantId, typed.event.sku)
            listOf(CommandRequest.to(ref, ReserveStock(typed.ref.id)))
        },
        SagaMemberBinding.of<OrderState, OrderCancelled>(
            "OrderSaga",
            "onOrderCancelled",
            OrderCancelled::class.java,
            derives = listOf(ReleaseStock::class.java),
        ) { typed, _ ->
            if (typed.ref.id == "retry-me" && attempts.incrementAndGet() == 1) {
                error("transient failure in second member")
            }
            val ref = localStockType.ref(typed.ref.tenantId, typed.event.sku)
            listOf(CommandRequest.to(ref, ReleaseStock(typed.ref.id)))
        },
    )

    private fun localSharedBinding(
        committedReceipts: CopyOnWriteArrayList<CommandReceipt.Committed<*>>,
        rejectedReceipts: CopyOnWriteArrayList<CommandReceipt.Rejected<*>>,
        attempts: AtomicInteger,
    ): ProcessorBinding<OrderState> = ProcessorBinding.sharedSaga(
        processor = "OrderSaga",
        subscription = "stock",
        stateType = OrderState::class.java,
        members = localSharedMembers(attempts),
        startFrom = StartFrom.BEGINNING,
        rejections = listOf(
            RejectionBinding.of<ReleaseStock>(
                "OrderSaga",
                "onReleaseRejected",
                ReleaseStock::class.java,
            ) { rejected, _ ->
                rejectedReceipts += rejected
                emptyList()
            },
            RejectionBinding.of<CheckLimit>(
                "OrderSaga",
                "onLimitRejected",
                CheckLimit::class.java,
            ) { rejected, _ ->
                rejectedReceipts += rejected
                emptyList()
            },
        ),
        commits = listOf(
            CommittedBinding.of<ReserveStock>("OrderSaga", "onReserved", ReserveStock::class.java) { committed, _ ->
                committedReceipts += committed
                emptyList()
            },
        ),
        retry = HandlerRetry(maxAttempts = 2),
        context = sales,
    )

    private fun rejectingLimitCaller(): CommandCaller = object : CommandCaller {
        override fun reaches(context: String): Boolean = context == inventory
        override suspend fun call(call: OutgoingCall): CommandResult = CommandResult(
            commandId = call.command.id,
            requestId = call.command.requestId,
            correlationId = "corr",
            ref = call.command.ref,
            hop = Hop.committed(inventory),
            function = FunctionInfo(FunctionKind.COMMAND, inventory, "stock", "CheckLimit"),
            status = CommandResult.Status.REJECTED,
            error = ErrorInfo("inventory.stock.limit", "over"),
            signalTime = 1L,
        )
    }

    private fun orderRequest(id: String, command: String, json: String, wait: WaitPlan): ServerCommandRequest =
        ServerCommandRequest(
            context = sales,
            aggregate = "order",
            command = command,
            body = CommandBody.of(json),
            caller = Caller("t-1"),
            aggregateId = id,
            wait = wait,
        )

    @Test
    fun `shared saga should dispatch in order, filter union events, preserve member identities, and answer hops`(): Unit =
        runBlocking {
            val fixture = startLocalSharedFixture()
            val combinedWait = WaitPlan.of(Hop.handled("OrderSaga.onOrderPlaced", sales), Hop.committed(sales))
            val combinedResult = fixture.node.gateway.execute(
                orderRequest("o-1", "PlaceAndCancel", """{"sku":"sku-1"}""", combinedWait),
            )
            combinedResult.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            fixture.decided.assert().containsExactly("reserve:o-1", "release:o-1")

            fixture.committedReceipts.assert().hasSize(1)
            val receipt = fixture.committedReceipts.single()
            receipt.executionId.assert().isEqualTo(
                ExecutionId(sales, "OrderSaga.onOrderPlaced", orderType.ref("t-1", "o-1"), 1),
            )
            receipt.commandId.assert().isEqualTo(
                ExecutionSagaContext.derivedId(
                    receipt.executionId,
                    localStockType.ref("t-1", "sku-1"),
                    ReserveStock::class.java,
                    eventIndex = 0,
                ),
            )

            val notedResult = fixture.node.gateway.execute(
                orderRequest(
                    "o-1",
                    "AddNote",
                    """{"text":"hello"}""",
                    WaitPlan.of(Hop.handled("OrderSaga.stock", sales))
                ),
            )
            notedResult.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            fixture.decided.assert().containsExactly("reserve:o-1", "release:o-1")

            val salesRuntime = fixture.node.context(sales).logGroups.single().subscriptions
            val stream = fixture.backends.opened.getValue(
                sales
            ).log.read(orderType.ref("t-1", "o-1"), fromVersion = 1).first()
            salesRuntime.hasHandled("OrderSaga.stock", stream).assert().isTrue()
            salesRuntime.hasHandled("OrderSaga.onOrderPlaced", stream).assert().isTrue()
            salesRuntime.hasHandled("OrderSaga.onOrderCancelled", stream).assert().isTrue()
            salesRuntime.hasHandled("OrderSaga.unknown", stream).assert().isFalse()
        }

    @Test
    fun `shared saga should retry under one budget and route member derived and call rejections`(): Unit =
        runBlocking {
            val fixture = startLocalSharedFixture()
            val retryResult = fixture.node.gateway.execute(
                orderRequest(
                    "retry-me",
                    "PlaceAndCancel",
                    """{"sku":"sku-2"}""",
                    WaitPlan.of(Hop.handled("OrderSaga.onOrderCancelled", sales), Hop.committed(sales)),
                ),
            )
            retryResult.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            fixture.attempts.get().assert().isEqualTo(2)
            fixture.decided.assert().contains("reserve:retry-me", "release:retry-me")

            fixture.node.gateway.execute(
                orderRequest(
                    "o-rej",
                    "PlaceOrder",
                    """{"sku":"sku-other"}""",
                    WaitPlan.of(Hop.handled("OrderSaga.stock", sales))
                ),
            )
            fixture.node.gateway.execute(
                orderRequest(
                    "o-rej",
                    "CancelOrder",
                    """{"sku":"sku-missing"}""",
                    WaitPlan.of(Hop.handled("OrderSaga.onOrderCancelled", sales)),
                ),
            )
            eventually(3.seconds) {
                fixture.rejectedReceipts.any { it.executionId.subscription == "OrderSaga.onOrderCancelled" }
            }

            fixture.node.gateway.execute(
                orderRequest(
                    "o-call",
                    "PlaceOrder",
                    """{"sku":"call-reject"}""",
                    WaitPlan.of(Hop.handled("OrderSaga.stock", sales))
                ),
            )
            eventually(3.seconds) {
                fixture.rejectedReceipts.any {
                    it.executionId.subscription == "OrderSaga.onOrderPlaced" && it.error.code == "inventory.stock.limit"
                }
            }
        }

    private fun peerSharedBinding(): ProcessorBinding<OrderState> = ProcessorBinding.sharedSaga(
        processor = "OrderSaga",
        subscription = "stock",
        stateType = OrderState::class.java,
        members = listOf(
            SagaMemberBinding.of<OrderState, OrderPlaced>(
                "OrderSaga",
                "onOrderPlaced",
                OrderPlaced::class.java,
                derives = listOf(ReserveStock::class.java),
            ) { typed, _ ->
                listOf(
                    CommandRequest.to(stockType.ref(typed.ref.tenantId, typed.event.sku), ReserveStock(typed.ref.id)),
                )
            },
            SagaMemberBinding.of<OrderState, OrderCancelled>(
                "OrderSaga",
                "onOrderCancelled",
                OrderCancelled::class.java,
                derives = listOf(ReleaseStock::class.java),
            ) { typed, _ ->
                listOf(
                    CommandRequest.to(stockType.ref(typed.ref.tenantId, typed.event.sku), ReleaseStock(typed.ref.id)),
                )
            },
        ),
        startFrom = StartFrom.BEGINNING,
        context = sales,
    )

    private fun salesPeerNode(
        id: String,
        salesBackends: InMemoryBackends,
        salesManifest: Manifest,
        salesContracts: ContractDirectory,
        topics: InMemoryTopics,
        bindings: SubscriptionBindings = SubscriptionBindings.NONE,
    ): ServiceNode = ServiceNode(
        "sales-svc",
        id,
        "$id.internal:9090",
        listOf(orderModel()),
        salesManifest,
        salesBackends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = bindings,
        contracts = salesContracts,
        topics = SourceTopics(topics, "wow.", topics, intake = true),
    )

    @Test
    fun `two members sending to a peer context should be decided there in commit order even after a backlog`(): Unit =
        runBlocking {
            val topics = InMemoryTopics(partitions = 2)
            val peerDecided = CopyOnWriteArrayList<String>()
            val salesBackends = InMemoryBackends(partitions = 2)
            val salesManifest = sharedManifest(sales, inventory, includeLocalStock = false)
            val invManifest = inventoryManifest()
            val salesContracts = ContractDirectory(salesManifest, listOf(ManifestFragment("inv", invManifest)))

            val inventoryNode = ServiceNode(
                "inventory-svc",
                "inv-1",
                "inv-1.internal:9090",
                listOf(stockModel(stockType, peerDecided, rejectReleaseIfMissing = true)),
                invManifest,
                InMemoryBackends(partitions = 2),
                LoopbackClusterChannel(),
                options = fastNodeOptions(),
                contracts = ContractDirectory.of(invManifest),
                topics = SourceTopics(topics, "wow.", topics, intake = true),
            ).also { nodes += it }
            inventoryNode.start()

            val seed = salesPeerNode("sales-seed", salesBackends, salesManifest, salesContracts, topics)
            seed.start()
            seed.gateway.execute(
                orderRequest("o-backlog", "PlaceOrder", """{"sku":"sku-9"}""", WaitPlan.of(Hop.committed(sales))),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            seed.gateway.execute(
                orderRequest("o-backlog", "CancelOrder", """{"sku":"sku-9"}""", WaitPlan.of(Hop.committed(sales))),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            seed.stop()

            val salesNode = salesPeerNode(
                "sales-1",
                salesBackends,
                salesManifest,
                salesContracts,
                topics,
                SubscriptionBindings(mapOf(sales to listOf(peerSharedBinding()))),
            ).also { nodes += it }
            salesNode.start()

            eventually(5.seconds) { peerDecided.size == 2 }
            peerDecided.assert().containsExactly("reserve:o-backlog", "release:o-backlog")
        }

    @Test
    fun `DerivingPark should park unhandled cross-context rejection for a member under its shared subscription`(): Unit =
        runBlocking {
            val salesBackends = InMemoryBackends(partitions = 2)
            val salesManifest = sharedManifest(sales, inventory, includeLocalStock = false)
            val invManifest = inventoryManifest()
            val salesContracts = ContractDirectory(salesManifest, listOf(ManifestFragment("inv", invManifest)))
            val node = salesPeerNode(
                "sales-1",
                salesBackends,
                salesManifest,
                salesContracts,
                InMemoryTopics(partitions = 2),
                SubscriptionBindings(mapOf(sales to listOf(peerSharedBinding()))),
            ).also { nodes += it }
            node.start()

            val derivingPark = DerivingPark(
                node.context(sales),
                ParkedRetryOptions(),
                RuntimeFailures.DEFAULT,
                TestClock(10_000L),
                ParkedNotifier.NONE,
            )
            val orderRef = orderType.ref("t-1", "o-park")
            val rejected = CommandReceipt.Rejected<Any>(
                commandId = "cmd-1",
                commandType = "inventory.stock.ReleaseStock",
                ref = stockType.ref("t-1", "sku-1"),
                error = ErrorInfo("stock.no_reservation", "missing"),
                causation = Causation("corr", "o-park@2"),
                executionId = ExecutionId(sales, "OrderSaga.onOrderCancelled", orderRef, 2),
            )
            val failure = me.ahoo.wow.runtime.command.UnhandledReceiptRejectionException(sales, rejected)
            derivingPark.park(rejected, failure).assert().isTrue()

            val sharedId = SubscriptionId(sales, "OrderSaga.stock")
            val memberId = SubscriptionId(sales, "OrderSaga.onOrderCancelled")
            val ledger = salesBackends.opened.getValue(sales).ledger
            ledger.parked(sharedId, orderRef).assert().isNotNull()
            ledger.parked(sharedId, orderRef)!!.fromVersion.assert().isEqualTo(2)
            ledger.parked(memberId, orderRef).assert().isNull()
        }

    @Test
    fun `SubscriptionBindings should reject duplicate member name across handlers`() {
        val shared = ProcessorBinding.sharedSaga(
            processor = "OrderSaga",
            subscription = "stock",
            stateType = OrderState::class.java,
            members = listOf(
                SagaMemberBinding.of<OrderState, OrderPlaced>(
                    "OrderSaga",
                    "onPlaced",
                    OrderPlaced::class.java
                ) { _, _ -> emptyList() },
                SagaMemberBinding.of<OrderState, OrderCancelled>(
                    "OrderSaga",
                    "onCancelled",
                    OrderCancelled::class.java
                ) { _, _ -> emptyList() },
            ),
        )
        val duplicate = ProcessorBinding.saga<OrderState>(
            "OrderSaga",
            "onPlaced",
            OrderState::class.java
        ) { _, _ -> emptyList() }
        assertThrownBy<IllegalArgumentException> {
            SubscriptionBindings(mapOf(sales to listOf(shared, duplicate)))
        }.message().contains("OrderSaga.onPlaced")
    }
}
