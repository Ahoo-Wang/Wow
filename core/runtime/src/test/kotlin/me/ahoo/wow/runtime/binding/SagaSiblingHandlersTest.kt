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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.eachEvent
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

/**
 * Two handlers of one saga read the same aggregate: each is a subscription of its own, with its own checkpoint, so
 * nothing orders them, for one aggregate either. The handler of a later commit sends its command to the target while
 * its sibling still handles the commit before it, and the target decides the later command first. One handler of both
 * events, through their sealed supertype, keeps the order: its subscription takes the later commit only once the
 * earlier one's command is done.
 */
class SagaSiblingHandlersTest {
    private val backends = InMemoryBackends(partitions = 4)

    /** The id of every removal the cart decided. */
    private val decided = CopyOnWriteArrayList<String>()
    private val entered = CompletableDeferred<Unit>()
    private val gate = CompletableDeferred<Unit>()
    private val placedHandled = CompletableDeferred<Unit>()

    /** Adds the order's items to the owner's cart, once [gate] opens: a handler still busy with its commit. */
    private val onOrderPlaced = ProcessorBinding.saga(
        "CartSaga",
        "onOrderPlaced",
        OrderState::class.java,
        derives = listOf(AddItems::class.java),
        eventType = OrderPlaced::class.java,
    ) { event, _ ->
        entered.complete(Unit)
        gate.await()
        val cart = CART.ref(event.ref.tenantId, event.scope.ownerId!!)
        event.events.filterIsInstance<OrderPlaced>().map { CommandRequest.to(cart, AddItems(it.items)) }
            .also { placedHandled.complete(Unit) }
    }

    /** Takes a withdrawn order's items out of the owner's cart; an item the cart does not hold changes nothing. */
    private val onOrderWithdrawn = ProcessorBinding.saga(
        "CartSaga",
        "onOrderWithdrawn",
        OrderState::class.java,
        derives = listOf(RemoveItems::class.java),
        eventType = OrderWithdrawn::class.java,
    ) { event, _ ->
        val cart = CART.ref(event.ref.tenantId, event.scope.ownerId!!)
        listOf(CommandRequest.to(cart, RemoveItems(event.state!!.items)))
    }

    /**
     * Both steps in one handler of each [OrderEvent], as the generated binding of a `StateTypedEvent<OrderState,
     * OrderEvent>` handler calls it ([eachEvent]); it waits for [gate] inside the placement's commit.
     */
    private val onOrder = ProcessorBinding.saga(
        "CartSaga",
        "onOrder",
        OrderState::class.java,
        derives = listOf(AddItems::class.java, RemoveItems::class.java),
        eventType = OrderEvent::class.java,
    ) { event, context ->
        val cart = CART.ref(event.ref.tenantId, event.scope.ownerId!!)
        eachEvent(event, OrderEvent::class.java, context) { typed, _ ->
            when (val step = typed.event) {
                is OrderPlaced -> {
                    entered.complete(Unit)
                    gate.await()
                    CommandRequest.to(cart, AddItems(step.items))
                }

                is OrderWithdrawn -> CommandRequest.to(cart, RemoveItems(event.state!!.items))
            }
        }
    }

    /** Sees the withdrawal from a subscription of its own: the shared tail has handed version 2 to every one. */
    private val withdrawalSeen = CompletableDeferred<Unit>()
    private val probe = ProcessorBinding.project(
        "Probe",
        "onOrderWithdrawn",
        OrderState::class.java,
        eventType = OrderWithdrawn::class.java,
    ) { _, _ -> withdrawalSeen.complete(Unit) }

    private var node: ServiceNode? = null

    @AfterEach
    fun stop(): Unit = runBlocking {
        gate.complete(Unit)
        node?.stop() ?: Unit
    }

    @Test
    fun `a later commit's handler should reach the target while its sibling still handles the earlier commit`(): Unit =
        runBlocking {
            val node = start(onOrderPlaced, onOrderWithdrawn)
            node.execute("order", "PlaceOrder", """{"items":["pear"]}""", "o-1")
            entered.await()
            node.execute("order", "WithdrawOrder", """{"reason":"changed my mind"}""", "o-1")

            // The withdrawal's handler took version 2 and the cart decided its removal, a no-op since the cart holds
            // no pear yet, while the placement's handler is still inside version 1.
            eventually { decided.size == 1 }
            placedHandled.isCompleted.assert().isFalse()
            cartEvents().assert().containsExactly("""ItemsAdded {"items":["apple"]}""")

            gate.complete(Unit)
            eventually { cartEvents().size == 2 }
            // The pear of a withdrawn order stays in the cart: the removal came first, the addition after it.
            cartEvents().assert().containsExactly(
                """ItemsAdded {"items":["apple"]}""",
                """ItemsAdded {"items":["pear"]}""",
            )
        }

    @Test
    fun `one handler of both events should reach the target with the later commit only after the earlier one`(): Unit =
        runBlocking {
            val node = start(onOrder, probe)
            node.execute("order", "PlaceOrder", """{"items":["pear"]}""", "o-1")
            entered.await()
            // Version 2 commits while the handler is still inside version 1, and reaches the subscriptions.
            node.execute("order", "WithdrawOrder", """{"reason":"changed my mind"}""", "o-1")
            withdrawalSeen.await()
            // Nothing a correct runtime does marks version 2 as queued behind version 1, so the test waits a bounded
            // time for what a runtime that lost the order would do by then: handle version 2 and have the cart decide
            // its removal. The removal is decided only after the gate opens.
            withTimeoutOrNull(500.milliseconds) { eventually { decided.isNotEmpty() } }
            decided.assert().isEmpty()

            gate.complete(Unit)
            // The removal finds the pear, so it came after the addition; handled first, it would have changed nothing,
            // and the cart would hold the pear, as with two handlers above.
            eventually { cartEvents().size == 3 }
            cartEvents().assert().containsExactly(
                """ItemsAdded {"items":["apple"]}""",
                """ItemsAdded {"items":["pear"]}""",
                """ItemsRemoved {"items":["pear"]}""",
            )
            decided.assert().hasSize(1)
        }

    /** A node of the order and the cart whose saga is [handlers], started, with bob's cart holding an apple. */
    private suspend fun start(vararg handlers: ProcessorBinding<*>): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), cartModel(decided)),
        manifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to handlers.toList())),
    ).also {
        node = it
        it.start()
        it.execute("cart", "AddItems", """{"items":["apple"]}""", "bob")
    }

    /** Each event of bob's cart, as its name and payload, in the cart's version order. */
    private suspend fun cartEvents(): List<String> =
        backends.opened.getValue(SHOP).log.read(CART.ref(TENANT, "bob")).toList().flatMap { stream ->
            stream.events.map { event -> "${event.name.substringAfterLast('.')} ${event.payload}" }
        }

    private suspend fun ServiceNode.execute(aggregate: String, command: String, body: String, id: String) {
        val request = ServerCommandRequest(
            context = SHOP,
            aggregate = aggregate,
            command = command,
            body = CommandBody.of(body),
            caller = Caller(TENANT, Scope(ownerId = "bob")),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        )
        gateway.execute(request).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    /** Places an order of [items]; it creates the order. */
    data class PlaceOrder(val items: List<String>)

    /** Withdraws a placed order. */
    data class WithdrawOrder(val reason: String)

    /** The order's events, the type one handler of both takes. */
    sealed interface OrderEvent

    data class OrderPlaced(val items: List<String>) : OrderEvent

    data class OrderWithdrawn(val reason: String) : OrderEvent

    /** An order placed, then withdrawn. */
    private fun orderModel(): AggregateModel<OrderState> = aggregate<OrderState>(SHOP, "order") {
        initial { OrderState() }
        decide<PlaceOrder>(Creation.REQUIRED) { _, body -> Decision.events(OrderPlaced(body.items)) }
        decide<WithdrawOrder> { _, body -> Decision.events(OrderWithdrawn(body.reason)) }
        evolve<OrderPlaced> { items = it.items }
        evolve<OrderWithdrawn> { }
    }

    /** [shopManifest] with this order's commands and events. */
    private fun manifest(): Manifest = Manifest(
        service = ServiceInfo(SHOP_SERVICE),
        contexts = listOf(
            ContextManifest(
                SHOP,
                aggregates = listOf(
                    aggregateManifest(
                        "order",
                        listOf("PlaceOrder" to Creation.REQUIRED, "WithdrawOrder" to Creation.NONE),
                        listOf("OrderPlaced", "OrderWithdrawn"),
                    ),
                    aggregateManifest(
                        "cart",
                        listOf("AddItems" to Creation.ALLOWED, "RemoveItems" to Creation.NONE),
                        listOf("ItemsAdded", "ItemsRemoved"),
                    ),
                ),
            ),
        ),
    )
}
