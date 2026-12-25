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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A command built in a node, with a decimal of negative scale, is decided as one read from a request (#10418): by the
 * in-process client, by a saga and over HTTP, a product given the price it has changes nothing.
 */
class NegativeScaleCommandTest {
    data class SetPrice(val price: BigDecimal)
    data class PriceSet(val price: BigDecimal)

    class Product {
        var price: BigDecimal = BigDecimal.ZERO
    }

    private val backends = InMemoryBackends(partitions = 4)
    private val decided = CopyOnWriteArrayList<BigDecimal>()

    private val product = aggregate<Product>(SHOP, "product") {
        initial { Product() }
        decide<SetPrice>(Creation.ALLOWED) { state, body ->
            decided += body.price
            if (body.price == state.price) Decision.NoOp else Decision.events(PriceSet(body.price))
        }
        evolve<PriceSet> { price = it.price }
    }

    /** Sets the product's price to the one item of each order placed. */
    private val saga = ProcessorBinding.saga(
        "Pricing",
        "onOrderPlaced",
        OrderState::class.java,
        derives = listOf(SetPrice::class.java),
    ) { event, _ ->
        event.events.filterIsInstance<Placed>().map {
            CommandRequest.to(PRODUCT.ref(event.ref.tenantId, P1), SetPrice(BigDecimal(it.items.single())))
        }
    }

    private val node = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), product),
        Manifest(
            service = ServiceInfo(SHOP_SERVICE),
            contexts = listOf(
                ContextManifest(
                    SHOP,
                    aggregates = listOf(
                        aggregateManifest("order", listOf("Place" to Creation.REQUIRED), listOf("Placed")),
                        aggregateManifest("product", listOf("SetPrice" to Creation.ALLOWED), listOf("PriceSet")),
                    ),
                ),
            ),
        ),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SHOP to listOf(saga))),
    )

    @AfterEach
    fun stop(): Unit = runBlocking { node.stop() }

    private fun request(aggregate: String, command: String, body: String, id: String, wait: WaitPlan) =
        ServerCommandRequest(
            context = SHOP,
            aggregate = aggregate,
            command = command,
            body = CommandBody.of(body),
            caller = Caller(TENANT),
            aggregateId = id,
            wait = wait,
        )

    /** Places an order whose saga sets the product's price to [price]: the answer of the command it sent. */
    private suspend fun priced(order: String, price: String): CommandResult {
        val chain = WaitPlan.of(Hop.committed(), Hop.handled(saga.name), Hop.committed())
        return node.gateway.send(request("order", "Place", """{"items":["$price"]}""", order, chain)).toList().last()
    }

    @Test
    fun `the price a product has, sent again as a decimal of negative scale, should change nothing`(): Unit =
        runBlocking {
            node.start()
            val client = InProcessCommandClient(node.gateway).of(Caller(TENANT))
            suspend fun set(price: String) =
                client.wait(CommandRequest.of(SetPrice(BigDecimal(price)), P1, wait = WaitPlan.COMMITTED)).version
            set("1E+3").assert().isEqualTo(1)
            set("1E+3").assert().isEqualTo(1)
            node.gateway.execute(request("product", "SetPrice", """{"price":1e3}""", P1, WaitPlan.COMMITTED))
                .version.assert().isEqualTo(1)
            priced("o-1", "1E+3").status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            decided.toList().assert().isEqualTo(List(4) { BigDecimal("1000") })
            backends.opened.getValue(SHOP).log.read(PRODUCT.ref(TENANT, P1)).toList().assert().hasSize(1)

            priced("o-2", "2E+3").version.assert().isEqualTo(2)
            set("2E+3").assert().isEqualTo(2)
            decided.takeLast(2).assert().isEqualTo(List(2) { BigDecimal("2000") })
        }

    private companion object {
        val PRODUCT = AggregateType(SHOP, "product")
        const val P1 = "p-1"
    }
}
