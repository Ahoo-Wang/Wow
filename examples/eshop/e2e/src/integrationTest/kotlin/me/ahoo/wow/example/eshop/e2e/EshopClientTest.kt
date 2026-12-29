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

package me.ahoo.wow.example.eshop.e2e

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.stream
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.example.eshop.basket.server.BasketServer
import me.ahoo.wow.example.eshop.ordering.api.order.EshopOrderingContract
import me.ahoo.wow.example.eshop.ordering.api.order.OrderItem
import me.ahoo.wow.example.eshop.ordering.api.order.OrderStateView
import me.ahoo.wow.example.eshop.ordering.api.order.SubmitOrder
import me.ahoo.wow.example.eshop.ordering.server.OrderingServer
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.test.server.WowHttp
import me.ahoo.wow.test.server.assertRejected
import me.ahoo.wow.test.server.eventually
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.net.URI
import java.util.function.Supplier

/**
 * The typed clients of a peer (decisions D257, D259): the basket service calls and reads the ordering service through
 * `wow-client`, by the ordering's generated contract (`EshopOrderingContract`), with no path written. Its
 * [CommandClient] and [QueryApi] beans route the ordering context, which `wow.peers` lists, over HTTP:
 *
 * - **Service mode**: on the ordering's internal port, as the basket service (`Wow-Service`), asserting the buyer as the
 *   root context: the order is the buyer's, and the buyer's reads see it;
 * - **User mode**: on the ordering's public routes, forwarding the buyer's own credential (`Wow-User` and `Wow-Owner` here), which the
 *   ordering authenticates as its edge does.
 *
 * A read needs no `wow.peers` entry: the contract names the peer, and discovery finds its nodes.
 *
 * The services run in this JVM on the memory backend, as [EshopSyncCallTest]'s do.
 */
class EshopClientTest {
    private val alice = Caller.of(scope = Scope("alice"), subject = "alice")
    private val items = listOf(OrderItem("mug", BigDecimal("8.50"), 2))

    @Test
    fun `the basket should submit and read the buyer's order on the ordering's internal port`(): Unit = runBlocking {
        start(OrderingServer::class.java, "ordering").use { ordering ->
            val basket = start(
                BasketServer::class.java,
                "basket",
                "--wow.peers.eshop-ordering.url=http://127.0.0.1:${ordering.internalPort}",
            )
            basket.use {
                // region send
                val ref = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "client-alice-1")
                val submitted = basket.bean<CommandClient>().of(alice).wait(SubmitOrder(items), "client-alice-1")
                submitted.ref.assert().isEqualTo(ref)
                // endregion

                // The same request id again is the same order (decision D191).
                // region read
                // The ordering api's generated view of the order's state: the read finds the aggregate from it.
                val orders = basket.bean<QueryApi>().of(alice).snapshots<OrderStateView>()
                val state = checkNotNull(orders.state("client-alice-1"))
                state.scope.ownerId.assert().isEqualTo("alice")
                state.state.items.single().productId.assert().isEqualTo("mug")
                state.state.totalAmount.assert().isEqualByComparingTo("17.00")
                // The ordering on the memory backend serves its snapshot queries too: alice lists her one order. The submission
                // was answered at its commit, so the list holds the order once its snapshot is written: the test polls for it.
                eventually("alice's order listed") { orders.list(ListQuery.of(MatchAllFilter)).toList().size == 1 }
                // A projection leaves out fields the view requires: it reads the rows as JSON.
                val statuses = listQuery { projection { include(EshopOrderingContract.Order.STATE__STATUS) } }
                val projected = orders.dynamic<ObjectNode>().list(statuses).toList().single()["state"]
                projected.propertyNames().asSequence().toList().assert().containsExactly("status")
                // Bob, another buyer, sees none of it.
                val bob = Caller.of(scope = Scope("bob"), subject = "bob")
                basket.bean<QueryApi>().of(bob).snapshots<OrderStateView>().state("client-alice-1").assert().isNull()
                // endregion

                // region rejected
                // An order of no items breaks SubmitOrder's constraints: the ordering refuses it at admission, typed.
                val rejected = assertRejected {
                    basket.bean<CommandClient>().of(alice).wait(SubmitOrder(emptyList()), "client-alice-2")
                }
                rejected.code.assert().isEqualTo("wow.command.invalid")
                rejected.violations.single().path.assert().isEqualTo("items")
                // endregion
            }
        }
    }

    @Test
    fun `the basket should call the ordering's public routes with the buyer's forwarded credential`(): Unit =
        runBlocking {
            start(OrderingServer::class.java, "ordering").use { ordering ->
                val basket = start(
                    BasketServer::class.java,
                    "basket",
                    "--wow.peers.eshop-ordering.public-url=http://127.0.0.1:${ordering.port}",
                    // The checkout saga's synchronous call, which the node checks it reaches (decision D259).
                    "--wow.peers.eshop-ordering.url=http://127.0.0.1:${ordering.internalPort}",
                    "--wow.peers.eshop-ordering.mode=user",
                    "--wow.peer.forwarded-headers=Wow-User,Wow-Owner",
                )
                basket.use {
                    withContext(ForwardedHeaders(mapOf("Wow-User" to "bob", "Wow-Owner" to "bob"))) {
                        val results = basket.bean<CommandClient>().stream(SubmitOrder(items), "client-bob-1").toList()
                        results.last().status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                        val state = checkNotNull(
                            basket.bean<QueryApi>().of(Caller.ANONYMOUS)
                                .snapshots<OrderStateView>().state("client-bob-1")
                        )
                        state.scope.ownerId.assert().isEqualTo("bob")
                    }
                    // With another buyer's credential, the ordering does not show the buyer's order.
                    withContext(ForwardedHeaders(mapOf("Wow-User" to "alice", "Wow-Owner" to "alice"))) {
                        basket.bean<QueryApi>().of(Caller.ANONYMOUS)
                            .snapshots<OrderStateView>().state("client-bob-1").assert().isNull()
                    }
                }
            }
        }

    @Test
    fun `the basket should read an order with no wow peers entry through peer discovery`(): Unit = runBlocking {
        start(OrderingServer::class.java, "ordering").use { ordering ->
            ordering.bean<CommandClient>().of(alice).wait(SubmitOrder(items), "client-alice-unlisted")
            val orderingInternal = URI.create("http://127.0.0.1:${ordering.internalPort}")
            val discovery = object : PeerDiscovery {
                override val type: String = "test-discovery"

                override fun open(config: PeerDiscoveryConfig): PeerTargets = object : PeerTargets {
                    override suspend fun targetsOf(service: String, context: String): List<URI> =
                        if (service == "eshop-ordering-service") listOf(orderingInternal) else emptyList()
                }
            }
            val basket = Service(
                SpringApplicationBuilder(BasketServer::class.java)
                    .profiles("test")
                    .initializers(
                        ApplicationContextInitializer<GenericApplicationContext> { ctx ->
                            ctx.registerBean("testPeerDiscovery", PeerDiscovery::class.java, Supplier { discovery })
                        },
                    )
                    .run(
                        "--spring.main.banner-mode=off",
                        "--spring.application.name=eshop-basket-service",
                        "--server.address=127.0.0.1",
                        "--server.port=0",
                        "--wow.internal.host=127.0.0.1",
                        "--wow.internal.port=0",
                        "--wow.contexts.include=eshop-basket",
                        "--wow.dev-profiles=test",
                        "--wow.peer.discovery=test-discovery",
                        cosIdOf("basket").let { (key, value) -> "--$key=$value" },
                    ),
            )
            basket.use {
                val state = checkNotNull(
                    basket.bean<QueryApi>().of(alice).snapshots<OrderStateView>().state("client-alice-unlisted")
                )
                state.scope.ownerId.assert().isEqualTo("alice")
                state.state.items.single().productId.assert().isEqualTo("mug")
                val bob = Caller.of(scope = Scope("bob"), subject = "bob")
                basket.bean<QueryApi>().of(bob).snapshots<OrderStateView>().state("client-alice-unlisted")
                    .assert().isNull()
                // The same read behind the basket's own route, on its public port.
                WowHttp(URI.create("http://127.0.0.1:${basket.port}")).use { http ->
                    val order = "/eshop-basket/orders/client-alice-unlisted"
                    val read = http.get(order, caller = alice)
                    read.status.assert().describedAs(read.text).isEqualTo(OK)
                    checkNotNull(read.body)["items"].single()["productId"].asString().assert().isEqualTo("mug")
                    http.get(order, caller = bob).status.assert().isEqualTo(NOT_FOUND)
                }
            }
        }
    }

    private class Service(val context: ConfigurableApplicationContext) : AutoCloseable {
        val port: Int = context.environment.getRequiredProperty("local.server.port", Int::class.java)
        val internalPort: Int = context.getBean(InternalPort::class.java).boundPort

        inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

        override fun close() {
            context.close()
        }
    }

    private companion object {
        const val OK = 200
        const val NOT_FOUND = 404

        fun start(application: Class<*>, context: String, vararg arguments: String): Service = Service(
            SpringApplicationBuilder(application).profiles("dev").run(
                *arguments,
                "--spring.main.banner-mode=off",
                "--spring.application.name=eshop-$context-service",
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--wow.internal.host=127.0.0.1",
                "--wow.internal.port=0",
                "--wow.contexts.include=eshop-$context",
                cosIdOf(context).let { (key, value) -> "--$key=$value" },
            ),
        )
    }
}
