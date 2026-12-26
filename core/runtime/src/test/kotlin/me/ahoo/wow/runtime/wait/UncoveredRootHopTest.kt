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

package me.ahoo.wow.runtime.wait

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CartState
import me.ahoo.wow.runtime.binding.ORDER
import me.ahoo.wow.runtime.binding.OrderState
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Decision D515 (#8761): a root `HANDLED` hop naming a log subscription of the command's context whose aggregate filter
 * excludes the command's aggregate is refused at admission (`wow.wait.invalid`) on both the owning node and a peer's
 * [ContractDirectory], while covered, wildcard, built-in and post-saga hops remain admitted.
 */
class UncoveredRootHopTest {
    private val backends = InMemoryBackends(partitions = 4)
    private val cartBoardSeen = CopyOnWriteArrayList<String>()
    private val orderBoardSeen = CopyOnWriteArrayList<String>()
    private val allBoardSeen = CopyOnWriteArrayList<String>()

    private val cartBoard = ProcessorBinding.project("CartBoard", "onCart", CartState::class.java) { event, _ ->
        cartBoardSeen += event.ref.id
    }
    private val orderBoard = ProcessorBinding.project("OrderBoard", "onOrder", OrderState::class.java) { event, _ ->
        orderBoardSeen += event.ref.id
    }
    private val allBoard = ProcessorBinding.project<Any?>("AllBoard", "onAny", null) { event, _ ->
        allBoardSeen += "${event.ref.type.name}:${event.ref.id}"
    }
    private val orderSaga = ProcessorBinding.saga(
        "OrderSaga",
        "onOrder",
        OrderState::class.java,
        derives = listOf(AddItems::class.java),
    ) { event, _ ->
        listOf(CommandRequest.of(AddItems(listOf("apple")), "cart-${event.ref.id}"))
    }

    private val manifest: Manifest = shopManifest().let { base ->
        val subscriptions = listOf(
            subscription(CART_BOARD, SubscriptionKind.PROJECTION, SubscriptionSource(aggregates = listOf("cart"))),
            subscription(ORDER_BOARD, SubscriptionKind.PROJECTION, SubscriptionSource(aggregates = listOf("order"))),
            subscription(ALL_BOARD, SubscriptionKind.PROJECTION, SubscriptionSource(aggregates = emptyList())),
            subscription(
                ORDER_SAGA,
                SubscriptionKind.SAGA,
                SubscriptionSource(aggregates = listOf("order")),
                derives = listOf("shop.cart.AddItems"),
            ),
        )
        base.copyWith(contexts = base.contexts.map { it.copyWith(subscriptions = subscriptions) })
    }

    private val node = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), cartModel()),
        manifest,
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(cartBoard, orderBoard, allBoard, orderSaga))),
    )

    @AfterEach
    fun stop(): Unit = runBlocking { node.stop() }

    private suspend fun placeOrder(id: String, wait: WaitPlan): CommandResult =
        node.gateway.execute(
            ServerCommandRequest(
                context = SHOP,
                aggregate = "order",
                command = "Place",
                body = CommandBody.of("""{"items":["apple"]}"""),
                caller = Caller(TENANT, Scope.NONE),
                aggregateId = id,
                wait = wait,
            ),
        )

    @Test
    fun `root handled hop naming an uncovered log subscription is refused on node while covered, wildcard and post-saga hops succeed`():
        Unit = runBlocking {
        node.start()
        withTimeout(5.seconds) {
            // Uncovered log subscription (CartBoard reads cart only) -> refused at admission, nothing committed.
            listOf(
                WaitPlan.of(Hop.handled(CART_BOARD, SHOP)),
                WaitPlan.of(Hop.committed(SHOP), Hop.handled(CART_BOARD, SHOP)),
            ).forEachIndexed { index, plan ->
                val id = "o-refused-$index"
                val refused = placeOrder(id, plan)
                refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                refused.error!!.code.assert().isEqualTo(ResultCodes.WAIT_INVALID)
                refused.error!!.message.assert().contains("does not handle commits of $ORDER")
                backends.opened.getValue(SHOP).log.read(ORDER.ref(TENANT, id)).toList().assert().isEmpty()
            }

            // Covered log subscription (OrderBoard reads order) -> admitted and handled.
            val covered = placeOrder("o-covered", WaitPlan.of(Hop.handled(ORDER_BOARD, SHOP)))
            covered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            covered.hop.assert().isEqualTo(Hop.handled(ORDER_BOARD, SHOP))
            orderBoardSeen.assert().contains("o-covered")

            // Wildcard log subscription (AllBoard reads all aggregates) -> admitted and handled.
            val wildcard = placeOrder("o-wild", WaitPlan.of(Hop.handled(ALL_BOARD, SHOP)))
            wildcard.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            wildcard.hop.assert().isEqualTo(Hop.handled(ALL_BOARD, SHOP))
            allBoardSeen.assert().contains("order:o-wild")

            // Built-in subscriptions (snapshot and reservation) remain admitted for the context's aggregates.
            val snapshot = placeOrder("o-snap", WaitPlan.of(Hop.snapshot(SHOP)))
            snapshot.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            snapshot.hop.assert().isEqualTo(Hop.snapshot(SHOP))
            val reservation = placeOrder("o-res", WaitPlan.of(Hop.handled(SystemSubscriptions.RESERVATION, SHOP)))
            reservation.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            reservation.hop.assert().isEqualTo(Hop.handled(SystemSubscriptions.RESERVATION, SHOP))

            // Post-saga hop naming CartBoard is admitted because OrderSaga derives AddItems to cart.
            val chained = placeOrder(
                "o-saga",
                WaitPlan.of(Hop.handled(ORDER_SAGA, SHOP), Hop.handled(CART_BOARD, SHOP)),
            )
            chained.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            chained.hop.assert().isEqualTo(Hop.handled(CART_BOARD, SHOP))
            cartBoardSeen.assert().contains("cart-o-saga")
        }
    }

    @Test
    fun `peer ContractDirectory enforces the same root covers rule without refusing cross-context or post-saga hops`() {
        val peer = ContractDirectory.of(manifest).over(SubscriptionDirectory.NONE, "")
        fun refusal(plan: WaitPlan, type: AggregateType = ORDER): String? =
            (WaitChain.of(plan, type, peer, MAX_HOPS) as? WaitChain.Invalid)?.reason

        // Uncovered same-context root hop is refused at peer too.
        refusal(WaitPlan.of(Hop.handled(CART_BOARD, SHOP))).assert().isNotNull()
        refusal(WaitPlan.of(Hop.committed(SHOP), Hop.handled(CART_BOARD, SHOP))).assert().isNotNull()

        // Covered, wildcard and snapshot root hops are accepted.
        refusal(WaitPlan.of(Hop.handled(ORDER_BOARD, SHOP))).assert().isNull()
        refusal(WaitPlan.of(Hop.handled(ALL_BOARD, SHOP))).assert().isNull()
        refusal(WaitPlan.of(Hop.snapshot(SHOP))).assert().isNull()

        // Post-saga hop naming CartBoard is accepted.
        refusal(WaitPlan.of(Hop.handled(ORDER_SAGA, SHOP), Hop.handled(CART_BOARD, SHOP))).assert().isNull()

        // Cross-context root hop (different context than the command's) is not rejected by same-context covers.
        refusal(WaitPlan.of(Hop.handled(CART_BOARD, SHOP)), AggregateType("billing", "invoice")).assert().isNull()
    }

    private companion object {
        const val MAX_HOPS = 4
        const val CART_BOARD = "CartBoard.onCart"
        const val ORDER_BOARD = "OrderBoard.onOrder"
        const val ALL_BOARD = "AllBoard.onAny"
        const val ORDER_SAGA = "OrderSaga.onOrder"

        fun subscription(
            name: String,
            kind: SubscriptionKind,
            source: SubscriptionSource,
            derives: List<String>? = null,
        ): SubscriptionManifest = SubscriptionManifest(
            name = name,
            kind = kind,
            source = source,
            function = FunctionManifest(
                if (kind == SubscriptionKind.SAGA) FunctionKind.SAGA else FunctionKind.PROJECT,
                SHOP,
                name.substringBefore('.'),
                name.substringAfter('.'),
            ),
            derives = derives,
        )
    }
}
