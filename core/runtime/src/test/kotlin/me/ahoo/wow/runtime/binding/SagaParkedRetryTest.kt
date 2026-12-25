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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A derived command that arrives before its prerequisite, rejected with a code the saga's `@OnRejected` handler does
 * not accept: the source aggregate parks under the handler's subscription, and its automatic retry hands the commit to
 * the handler again, which derives the same command. A rejection commits nothing, so the target decides it anew, and
 * once the prerequisite has committed it commits.
 */
class SagaParkedRetryTest {
    private val backends = InMemoryBackends(partitions = 4)

    /** The id of every removal the cart decided, in order. */
    private val decided = CopyOnWriteArrayList<String>()

    /** The cart, which rejects the removal of an item it does not hold yet: its prerequisite is the item's addition. */
    private val cart: AggregateModel<CartState> = aggregate<CartState>(SHOP, "cart") {
        initial { CartState() }
        decide<AddItems>(Creation.ALLOWED) { _, body -> Decision.events(ItemsAdded(body.items)) }
        decide<RemoveItems> { state, body ->
            decided += command.id
            if (body.items.all { it in state.items }) {
                Decision.events(ItemsRemoved(body.items))
            } else {
                Decision.reject(MISSING, "The cart does not hold ${body.items - state.items}.")
            }
        }
        evolve<ItemsAdded> { items = items + it.items }
        evolve<ItemsRemoved> { items = items - it.items.toSet() }
    }

    /** Accepts a removal from a cart that does not exist, and no other code. */
    private val onRemoveRejected = RejectionBinding.of(
        "CartSaga",
        "onRemoveRejected",
        RemoveItems::class.java,
    ) { rejected, _ ->
        rejected.accept(FrameworkCodes.AGGREGATE_NOT_FOUND)
        emptyList()
    }

    /** Takes a placed order's items out of the owner's cart. */
    private val onOrderPlaced = ProcessorBinding.saga(
        "CartSaga",
        "onOrderPlaced",
        OrderState::class.java,
        rejections = listOf(onRemoveRejected),
        derives = listOf(RemoveItems::class.java),
    ) { event, _ ->
        val owner = event.scope.ownerId!!
        event.events.filterIsInstance<Placed>().map {
            CommandRequest.to(CART.ref(event.ref.tenantId, owner), RemoveItems(it.items))
        }
    }

    private var node: ServiceNode? = null

    @AfterEach
    fun stop(): Unit = runBlocking {
        node?.stop() ?: Unit
    }

    @Test
    fun `a rejection the handler does not accept should park, and the automatic retry should commit it`(): Unit =
        runBlocking {
            // Parked entries are retried 20 ms after their failure, doubling, and scanned every 10 ms.
            val parked = ParkedRetryOptions(
                ParkedRetrySpec(initialBackoff = 20.milliseconds, claimTtl = Duration.ZERO),
                scanInterval = 10.milliseconds,
            )
            val node = ServiceNode(
                SHOP_SERVICE,
                "node-1",
                "node-1.internal:9090",
                listOf(orderModel(), cart),
                shopManifest(),
                backends,
                LoopbackClusterChannel(),
                options = fastNodeOptions().copyWith(subscription = testOptions().copyWith(parked = parked)),
                subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(onOrderPlaced))),
            ).also { node = it }
            node.start()
            node.execute("cart", "AddItems", listOf("apple"), "bob")

            node.execute("order", "Place", listOf("pear"), "o-1")
            val order = ORDER.ref(TENANT, "o-1")
            eventually { ledger.parked(SAGA, order) != null }
            ledger.parked(SAGA, order)!!.reason.assert().contains(
                "accepts ${FrameworkCodes.AGGREGATE_NOT_FOUND}",
                MISSING,
            )

            // The prerequisite commits; the next automatic retry derives the removal again, and it commits.
            node.execute("cart", "AddItems", listOf("pear"), "bob")
            eventually { cartEvents().size == 3 }
            cartEvents().assert().containsExactly(
                """ItemsAdded {"items":["apple"]}""",
                """ItemsAdded {"items":["pear"]}""",
                """ItemsRemoved {"items":["pear"]}""",
            )
            eventually { ledger.parked(SAGA, order) == null }
            // Each attempt was the same command, decided anew: the rejection committed nothing.
            decided.size.assert().isGreaterThanOrEqualTo(2)
            decided.distinct().assert().hasSize(1)
        }

    private val ledger get() = backends.opened.getValue(SHOP).ledger

    /** Each event of bob's cart, as its name and payload, in the cart's version order. */
    private suspend fun cartEvents(): List<String> =
        backends.opened.getValue(SHOP).log.read(CART.ref(TENANT, "bob")).toList().flatMap { stream ->
            stream.events.map { event ->
                "${event.name.substringAfterLast('.')} ${event.body}"
            }
        }

    private suspend fun ServiceNode.execute(aggregate: String, command: String, items: List<String>, id: String) {
        val request = ServerCommandRequest(
            context = SHOP,
            aggregate = aggregate,
            command = command,
            body = CommandBody.of("""{"items":[${items.joinToString { "\"$it\"" }}]}"""),
            caller = Caller(TENANT, Scope(ownerId = "bob")),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        )
        gateway.execute(request).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private companion object {
        const val MISSING = "cart.missing"
        val SAGA = SubscriptionId(SHOP, "CartSaga.onOrderPlaced")
    }
}
