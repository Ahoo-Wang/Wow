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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * A query route's HTTP method in the Manifest is matched case-insensitively across OpenAPI, public routes and
 * peer-read routes so the OpenAPI document never promises an operation the port does not serve (#7930).
 */
class QueryRouteMethodTest {
    private fun manifestWithSnapshotRoutes(routes: List<RouteManifest>): Manifest = queryManifest().let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        aggregate.copyWith(
                            queries = aggregate.queries.map { query ->
                                if (query.model != QueryRoutes.SNAPSHOT) {
                                    query
                                } else {
                                    query.copyWith(routes = routes)
                                }
                            },
                        )
                    },
                )
            },
        )
    }

    @Test
    fun `a query route stated in lowercase get should be documented and served as GET describe`() {
        val manifest = manifestWithSnapshotRoutes(
            listOf(
                RouteManifest("POST", "/shop/cart/snapshot/query"),
                RouteManifest("get", "/shop/cart/snapshot/query"),
            ),
        )
        val node = QueryNode(manifest = manifest)
        val document = node.http.get(WowPaths.OPENAPI).body!!
        val pathItem = document["paths"]["/shop/cart/snapshot/query"]
        pathItem.propertyNames().assert().contains("post", "get")
        // Lowercase "get" is documented as the descriptor (no requestBody), matching GET on the port.
        pathItem["get"]["operationId"].asString().assert().endsWith(".describe")
        pathItem["get"].has("requestBody").assert().isFalse()

        node.save("c-1")
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""").status.assert().isEqualTo(200)
        node.describe().status.assert().isEqualTo(200)

        // Peer-read routes also mount lowercase "get" as GET describe.
        val peerRoutes = WebTestClient.bindToRouterFunction(
            peerReadRoutes(
                node.http.manifest,
                node.http.gateway,
                DeclaredServices.resolver(TENANT),
                node.http.httpQueries,
                node.http.reads,
            ),
        ).build()
        val call = CallHeaders.format(CallContext.of("c", TENANT, Scope("alice"), Causation("c", "c")))
        peerRoutes.get().uri("/shop/cart/snapshot/query")
            .headers {
                it.set(WowHeaders.SERVICE, "basket-service")
                it.set(WowHeaders.CALL, call)
            }
            .answer().status.assert().isEqualTo(200)
    }

    @Test
    fun `a query route stated with another HTTP method should be served by that method`() {
        val manifest = manifestWithSnapshotRoutes(
            listOf(
                RouteManifest("Put", "/shop/cart/snapshot/custom-query"),
                RouteManifest("GET", "/shop/cart/snapshot/query"),
            ),
        )
        val node = QueryNode(manifest = manifest)
        val document = node.http.get(WowPaths.OPENAPI).body!!
        document["paths"]["/shop/cart/snapshot/custom-query"].propertyNames().assert().contains("put")
        node.save("c-1")
        val client = WebTestClient.bindToRouterFunction(node.http.routes).build()
        client.put().uri("/shop/cart/snapshot/custom-query")
            .header("X-User", "alice")
            .header("Content-Type", "application/json")
            .bodyValue("""{"kind":"list","filter":{"op":"match-all"}}""")
            .answer().status.assert().isEqualTo(200)
    }
}
