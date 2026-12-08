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

package me.ahoo.wow.http

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.client.Port
import me.ahoo.wow.client.RetryPolicy
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.client.WowClientOptions
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.call.OutgoingCall
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.URI
import kotlin.time.Duration.Companion.seconds

/**
 * #8558: a route this node does not know on the internal port is answered as unknown (`404 wow.route.not-found`,
 * retryable against another node, with no command result), never executed as a command.
 */
class InternalUnknownRoutesTest {
    private val services = DeclaredServices.resolver(TENANT)
    private val node = QueryNode()
    private val manifest = node.http.manifest

    private fun combinedRoutes() = peerReadRoutes(
        manifest,
        node.http.gateway,
        services,
        node.http.httpQueries,
        node.http.reads,
    ).and(callRoutes(manifest, node.http.gateway, services))

    private val serviceCaller = Caller(
        tenantId = TENANT,
        subject = Caller.SERVICE_SUBJECT_PREFIX + SERVICE,
        service = true,
    )

    private val ownCall = CallContext(
        "call-1",
        TENANT,
        Scope("alice"),
        Causation("root-1", "basket/acme/alice@2"),
        Operator.of(Caller.SERVICE_SUBJECT_PREFIX + SERVICE, TENANT),
    )

    private val callerRequest = CallContext(
        "call-2",
        TENANT,
        Scope("alice"),
        causation = null,
        operator = Operator.of("alice", TENANT),
        request = CallRequest(),
    )

    private fun Answer.assertUnknownRoute(method: String, path: String) {
        status.assert().isEqualTo(404)
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_NOT_FOUND)
        body["retry"].asString().assert().isEqualTo("same-request")
        body["detail"].asString().assert().isEqualTo("No route $method $path.")
        body["result"].assert().isNull()
        headers.getFirst("Retry-After").assert().isEqualTo("1")
    }

    @Test
    fun `a peer read of an unknown model on the internal port should answer route-not-found, never a command result`() {
        val routes = WebTestClient.bindToRouterFunction(combinedRoutes()).build()
        val queryBody = """{"kind":"list","filter":{"op":"match-all"}}"""
        val queryPaths = listOf("/shop/cart/summary/query", "/shop/wishlist/snapshot/query")

        for (root in listOf(ownCall, callerRequest)) {
            for (path in queryPaths) {
                routes.post().uri(path)
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header(WowHeaders.CALL, CallHeaders.format(root))
                    .header("Content-Type", "application/json")
                    .bodyValue(queryBody)
                    .answer()
                    .assertUnknownRoute("POST", path)

                routes.get().uri(path)
                    .header(WowHeaders.SERVICE, SERVICE)
                    .header(WowHeaders.CALL, CallHeaders.format(root))
                    .answer()
                    .assertUnknownRoute("GET", path)
            }
            val statePath = "/shop/wishlist/w-1/state"
            routes.get().uri(statePath)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, CallHeaders.format(root))
                .answer()
                .assertUnknownRoute("GET", statePath)
        }
        node.http.commands.assert().isEmpty()
    }

    @Test
    fun `callRoutes catch-all should exclude reserved segments and still enforce internal call authentication`() {
        val routes = WebTestClient.bindToRouterFunction(
            callRoutes(manifest, node.http.gateway, services),
        ).build()
        val reservedPaths = listOf(
            "/shop/cart/summary/query",
            "/shop/wishlist/snapshot/query",
            "/shop/cart/query",
            "/shop/cart/c-1/state",
            "/shop/cart/state",
            "/shop/cart/c-1/trace",
            "/shop/cart/trace",
            "/shop/cart/c-1/wow.lifecycle.future-action",
            "/shop/cart/wow.snapshot.future-action",
        )
        for (path in reservedPaths) {
            routes.post().uri(path)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, CallHeaders.format(ownCall))
                .header("Content-Type", "application/json")
                .bodyValue("{}")
                .answer()
                .assertUnknownRoute("POST", path)
        }
        // Unauthenticated or missing Wow-Call is still forbidden; malformed Wow-Call is still malformed.
        routes.post().uri("/shop/cart/summary/query")
            .header("X-User", "mallory")
            .header(WowHeaders.CALL, CallHeaders.format(ownCall))
            .header("Content-Type", "application/json")
            .bodyValue("{}")
            .answer()
            .body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        routes.post().uri("/shop/cart/summary/query")
            .header(WowHeaders.SERVICE, SERVICE)
            .header("Content-Type", "application/json")
            .bodyValue("{}")
            .answer()
            .body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        routes.post().uri("/shop/cart/summary/query")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, "!")
            .header("Content-Type", "application/json")
            .bodyValue("{}")
            .answer()
            .body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        node.http.commands.assert().isEmpty()
    }

    @Test
    fun `a service's own peer read of an unknown model should fail retryably, never as a command rejection`(): Unit =
        runBlocking {
            val server = InternalServer(combinedRoutes())
            try {
                val internalUrl = URI.create("http://${server.address}")
                val queries = WowClient.service(
                    SERVICE,
                    EndpointResolver.of(emptyMap(), mapOf(CONTEXT to internalUrl)),
                    WowClientOptions(retry = RetryPolicy.NONE),
                ).queries
                val readFailure = assertThrows<WowProblemException> {
                    runBlocking {
                        queries.of(serviceCaller)
                            .snapshots(AggregateType(CONTEXT, "wishlist"))
                            .list(ListQuery(MatchAllFilter))
                            .toList()
                    }
                }
                readFailure.status.assert().isEqualTo(404)
                readFailure.code.assert().isEqualTo(FrameworkCodes.ROUTE_NOT_FOUND)
                readFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
                readFailure.result.assert().isNull()
                node.http.commands.assert().isEmpty()
            } finally {
                server.close()
            }
        }

    @Test
    fun `a saga's call meeting an unknown reserved route should fail retryably and never return a rejection`(): Unit =
        runBlocking {
            val server = InternalServer(combinedRoutes())
            try {
                val futureSystem = "FutureAction"
                val contract = manifest.copyWith(
                    contexts = manifest.contexts.map { context ->
                        context.copyWith(
                            aggregates = context.aggregates.map { aggregate ->
                                aggregate.copyWith(
                                    commands = aggregate.commands + CommandManifest(
                                        futureSystem,
                                        schema = Manifest.schemaRef(futureSystem),
                                        creation = Creation.NONE,
                                        routes = CommandRoutes.of(
                                            CONTEXT,
                                            aggregate.name,
                                            "wow.lifecycle.FutureAction",
                                            Creation.NONE,
                                        ),
                                    ),
                                )
                            },
                        )
                    },
                )
                val commandCaller = HttpCommandCaller(
                    mapOf(CONTEXT to URI.create("http://${server.address}")),
                    SERVICE,
                    timeout = 5.seconds,
                    contracts = listOf(contract),
                )
                val outgoing = OutgoingCall(
                    "$CONTEXT.cart.$futureSystem",
                    Command(
                        "call-1",
                        "req-1",
                        cartType.ref(TENANT, "c-1"),
                        AddItem("mug"),
                        causation = Causation("root-1", "basket/acme/alice@2"),
                    ),
                )
                val callFailure = assertThrows<WowProblemException> {
                    runBlocking { commandCaller.call(outgoing) }
                }
                callFailure.status.assert().isEqualTo(404)
                callFailure.code.assert().isEqualTo(FrameworkCodes.ROUTE_NOT_FOUND)
                callFailure.retry.assert().isEqualTo(RetryAdvice.SAME_REQUEST)
                callFailure.result.assert().isNull()
                node.http.commands.assert().isEmpty()
            } finally {
                server.close()
            }
        }

    @Test
    fun `during a rolling update a peer read landing on an older node should fail over to a newer node immediately`(): Unit =
        runBlocking {
            // Older node: serves `shop` context, but lacks `cart`'s snapshot query route in its Manifest.
            val olderManifest = manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map { aggregate ->
                            aggregate.copyWith(queries = aggregate.queries.filterNot { it.model == "snapshot" })
                        },
                    )
                },
            )
            val olderRoutes = peerReadRoutes(
                olderManifest,
                node.http.gateway,
                services,
                node.http.httpQueries,
                node.http.reads,
            ).and(callRoutes(olderManifest, node.http.gateway, services))
            node.save("c-1", items = 3)

            val older = InternalServer(olderRoutes)
            val newer = InternalServer(combinedRoutes())
            try {
                val olderUri = URI.create("http://${older.address}")
                val newerUri = URI.create("http://${newer.address}")
                val endpoints = object : EndpointResolver {
                    override suspend fun resolve(context: String, port: Port): URI = olderUri
                    override suspend fun resolveAll(context: String, port: Port): List<URI> =
                        listOf(olderUri, newerUri)
                }
                // Even with RetryPolicy.NONE, failover moves immediately from older (404 wow.route.not-found) to newer.
                val queries = WowClient.service(
                    SERVICE,
                    endpoints,
                    WowClientOptions(retry = RetryPolicy.NONE),
                ).queries
                val rows = queries.of(serviceCaller)
                    .snapshots(cartType)
                    .list(ListQuery(MatchAllFilter))
                    .toList()
                rows.map { it.ref.id }.assert().containsExactly("c-1")
                node.http.commands.assert().isEmpty()
            } finally {
                older.close()
                newer.close()
            }
        }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
