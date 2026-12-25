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

package me.ahoo.wow.spring.boot.http

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.call.RouteCommandNames
import me.ahoo.wow.spi.call.requestIdOf
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spring.boot.node.RoutesScope
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.openapi.WowOpenApiSecurity
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.stream.Stream

/** Verifies [NodePublicPort.wowRouterFunction] wires [me.ahoo.wow.runtime.node.NodeRouteCommandNames] with peer contracts (#11094). */
class NodePublicPortRouteCommandNamesTest {
    private data class CartState(val id: String)
    private data class LocalCheckout(val note: String)
    private data class ReservePeerStock(val sku: String)

    private val localCartModel = aggregate<CartState>("shop", "cart") {
        initial { CartState(it.id) }
        decide<LocalCheckout> { _, _ -> Decision.NoOp }
        alias<LocalCheckout>("shop.cart.CloseCart")
    }

    private fun <T : Any> providerOf(value: T? = null): ObjectProvider<T> = object : ObjectProvider<T> {
        override fun getObject(vararg args: Any?): T = checkNotNull(value)
        override fun getIfAvailable(): T? = value
        override fun getIfUnique(): T? = value
        override fun getObject(): T = checkNotNull(value)
        override fun orderedStream(): Stream<T> = if (value == null) Stream.empty() else Stream.of(value)
    }

    private fun <T : Any> emptyProvider(): ObjectProvider<T> = providerOf()

    private fun <T : Any> singleProvider(value: T): ObjectProvider<T> = providerOf(value)

    private fun localManifest() = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "reservePeer",
                        route = RouteManifest("POST", "/shop/reserve-peer/{id}"),
                    ),
                ),
            ),
        ),
    )

    private fun peerManifest() = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "inventory",
                aggregates = listOf(
                    AggregateManifest(
                        name = "stock",
                        state = StateManifest(Manifest.schemaRef("StockState")),
                        commands = listOf(
                            CommandManifest(
                                name = "ReservePeerStock",
                                schema = Manifest.schemaRef("ReservePeerStock"),
                                aliases = listOf("OldReserveStock"),
                            ),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "StockState" to mapOf("type" to "object"),
            "ReservePeerStock" to mapOf("type" to "object", "x-wow-class" to ReservePeerStock::class.java.name),
        ),
    )

    private fun recordingClient(derivedIds: MutableList<String?>) = object : CommandClient {
        override fun of(caller: Caller): CommandClient = this
        override suspend fun send(request: CommandRequest<*>): CommandResult = record(request)
        override suspend fun wait(request: CommandRequest<*>): CommandResult = record(request)
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow { emit(record(request)) }
        private suspend fun record(request: CommandRequest<*>): CommandResult {
            derivedIds += currentCoroutineContext().requestIdOf(request)
            return mockk(relaxed = true)
        }
    }

    private fun routeProvider() = object : ModelProvider {
        override val context: String = "shop"
        override val binding: Int = ModelProvider.BINDING
        override val fragment: String = "META-INF/wow/fragments/shop.json"
        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
        override fun routes(dependencies: Dependencies): List<ServiceRouteHandler> = listOf(
            object : ServiceRouteHandler {
                override val context: String = "shop"
                override val name: String = "reservePeer"
                override suspend fun handle(call: RouteCall, request: RouteRequest): Any {
                    val id = request.path("id", String::class)
                    call.commands.wait(LocalCheckout(id), id)
                    call.commands.wait(ReservePeerStock(id), id)
                    return mapOf("ok" to true)
                }
            },
        )
    }

    private fun expectedRouteId(request: CommandRequest<*>, stableName: String): String =
        RouteCallRequests.requestIdOf(
            "shop.reservePeer",
            "t1",
            "alice",
            null,
            "r-peer-1",
            request,
            0,
            RouteCommandNames { _, _ -> stableName },
        )

    @Test
    fun `wowRouterFunction resolves local model and peer contract aliases for service-route request ids`() {
        val local = localManifest()
        val contracts = ContractDirectory(local, listOf(ManifestFragment("peer", peerManifest())))
        val gateway: CommandGateway = mockk {
            every { decidesOperational } returns true
            every { tenants } returns TenantPolicy.CALLERS
        }
        val node: ServiceNode = mockk {
            every { this@mockk.gateway } returns gateway
            every { registry } returns ModelRegistry(listOf(localCartModel))
            every { this@mockk.contracts } returns contracts
        }
        val derivedIds = CopyOnWriteArrayList<String?>()
        val routesScope = RoutesScope()
        try {
            val router = NodePublicPort().wowRouterFunction(
                manifest = local,
                node = node,
                reads = StateReads.NONE,
                callers = CallerResolver { Caller.of(tenantId = "t1", subject = "alice") },
                options = WowHttpOptions(),
                queries = emptyProvider<HttpQueries>(),
                masks = PayloadMasks(local),
                routes = routesScope,
                models = WowModels(listOf(routeProvider()), emptyList()),
                dependencies = Dependencies.NONE,
                routeAuthorizers = emptyProvider<ServiceRouteAuthorizer>(),
                commands = singleProvider(recordingClient(derivedIds)),
                queryApi = emptyProvider<NodeQueryApi>(),
                mappers = emptyProvider<ProblemMapper>(),
                security = WowOpenApiSecurity(emptyMap()),
            )
            WebTestClient.bindToRouterFunction(router).build()
                .post().uri("/shop/reserve-peer/sku-1")
                .contentType(MediaType.APPLICATION_JSON)
                .header(WowHeaders.REQUEST_ID, "r-peer-1")
                .exchange()
                .expectStatus().isOk

            val expectedLocal = expectedRouteId(
                CommandRequest.of(LocalCheckout("sku-1"), "sku-1"),
                "shop.cart.CloseCart",
            )
            val expectedPeer = expectedRouteId(
                CommandRequest.of(ReservePeerStock("sku-1"), "sku-1"),
                "inventory.stock.OldReserveStock",
            )
            derivedIds.assert().containsExactly(expectedLocal, expectedPeer)
        } finally {
            routesScope.stop()
        }
    }
}
