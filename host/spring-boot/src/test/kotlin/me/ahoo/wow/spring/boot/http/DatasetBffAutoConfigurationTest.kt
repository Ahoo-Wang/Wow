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

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.isActive
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.bff.FederatedDatasetBffOptions
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.node.RoutesScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tests [DatasetBffAutoConfiguration] and [DatasetBffProperties]: opt-in activation when
 * `wow.bff.datasets.upstreams.*` is configured, user-mode `WowClient` directory aggregation forwarding caller
 * credentials, transparent proxy routing, and startup validation of invalid timeouts.
 */
class DatasetBffAutoConfigurationTest {
    private val runner = ReactiveWebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(DatasetBffAutoConfiguration::class.java))

    @Test
    fun `auto-configuration should stay inactive when no upstreams are configured`() {
        runner.run { context ->
            context.containsBean(DatasetBffAutoConfiguration.BFF_ROUTES_BEAN).assert().isFalse()
            context.containsBean(DatasetBffAutoConfiguration.BFF_CLIENT_BEAN).assert().isFalse()
        }
    }

    /** A request's CoSec-Identity goes to an upstream only when a CoSec gateway in front of this host wrote it. */
    @Test
    fun `the identity header should be relayed behind a gateway alone, by the directory and the proxy`() {
        val identities = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/wow/dataset") { exchange ->
                exchange.use {
                    identities += it.requestHeaders.getFirst("CoSec-Identity") ?: "none"
                    val body = """{"datasets":[]}""".toByteArray()
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            start()
        }
        try {
            mapOf(
                "cosec.pipeline.mode=gateway" to "id-1",
                "cosec.pipeline.caller=forwarded-identity" to "id-1",
                "cosec.pipeline.mode=enforce" to "none",
                "cosec.enabled=true" to "none",
                "cosec.enabled=false" to "none",
                // The operator's own statement, as a host without CoSec makes it.
                "wow.peer.forwarded-headers=Authorization, cosec-identity" to "id-1",
            ).forEach { (mode, expected) ->
                identities.clear()
                runner.withPropertyValues(
                    "wow.bff.datasets.upstreams.ordering=http://127.0.0.1:${server.address.port}",
                    mode,
                ).run { context ->
                    @Suppress("UNCHECKED_CAST")
                    val routes = context.getBean(
                        DatasetBffAutoConfiguration.BFF_ROUTES_BEAN,
                        RouterFunction::class.java,
                    ) as RouterFunction<ServerResponse>
                    val client = WebTestClient.bindToRouterFunction(routes).build()
                    listOf("/wow/dataset", "/api/datasets/ordering/wow/dataset/shop/orders/query").forEach { path ->
                        client.get().uri(path).header("CoSec-Identity", "id-1").exchange().expectStatus().isOk
                    }
                }
                identities.assert().describedAs(mode).containsExactly(expected, expected)
            }
        } finally {
            server.stop(0)
        }
    }

    private fun startUpstreamServer(observedAuth: CopyOnWriteArrayList<String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/wow/dataset") { exchange ->
                exchange.use {
                    observedAuth += listOf(
                        it.requestHeaders.getFirst(HttpHeaders.AUTHORIZATION).orEmpty(),
                        it.requestHeaders.getFirst(HttpHeaders.ACCEPT_ENCODING).orEmpty(),
                        it.requestHeaders.getFirst(HttpHeaders.EXPECT).orEmpty(),
                    ).joinToString("|")
                    val path = it.requestURI.rawPath
                    val responseBytes = if (path == "/wow/dataset") {
                        WowJson.mapper.writeValueAsBytes(
                            mapOf(
                                "datasets" to listOf(
                                    mapOf(
                                        "name" to "shop.orders",
                                        "context" to "shop",
                                        "dataset" to "orders",
                                        "title" to "Orders",
                                        "tags" to listOf("retail"),
                                        "path" to "/wow/dataset/shop/orders/query",
                                        "actionsPath" to "/wow/dataset/shop/orders/actions",
                                    ),
                                ),
                            ),
                        )
                    } else {
                        """{"proxiedPath":"$path","query":"${it.requestURI.rawQuery.orEmpty()}"}""".toByteArray()
                    }
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(200, responseBytes.size.toLong())
                    it.responseBody.write(responseBytes)
                }
            }
            start()
        }

    @Test
    fun `auto-configuration should wire WowClient directory aggregation and transparent proxy when upstreams configured`() {
        val observedAuth = CopyOnWriteArrayList<String>()
        val server = startUpstreamServer(observedAuth)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            runner.withBean(
                "otherWowClient",
                WowClient::class.java,
                { WowClient.service("host", EndpointResolver.NONE) },
            ).withPropertyValues(
                "wow.bff.datasets.prefix=/custom/datasets",
                "wow.bff.datasets.upstreams.ordering=$baseUrl",
                "wow.bff.datasets.timeout=15s",
                "wow.bff.datasets.connect-timeout=3s",
            ).run { context ->
                context.containsBean(DatasetBffAutoConfiguration.BFF_ROUTES_BEAN).assert().isTrue()
                context.containsBean(DatasetBffAutoConfiguration.BFF_CLIENT_BEAN).assert().isTrue()
                val options = context.getBean(FederatedDatasetBffOptions::class.java)
                options.prefix.assert().isEqualTo("/custom/datasets")
                options.upstreams.keys.assert().containsExactly("ordering")

                @Suppress("UNCHECKED_CAST")
                val routes = context.getBean(
                    DatasetBffAutoConfiguration.BFF_ROUTES_BEAN,
                    RouterFunction::class.java,
                ) as RouterFunction<ServerResponse>
                val client = WebTestClient.bindToRouterFunction(routes).build()

                val listBytes = client.get().uri("/wow/dataset?tag=retail")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer bff-user")
                    .header(HttpHeaders.ACCEPT_ENCODING, "gzip, deflate, br")
                    .header(HttpHeaders.EXPECT, "100-continue")
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange()
                    .expectStatus().isOk
                    .expectHeader().exists(HttpHeaders.ETAG)
                    .expectBody()
                    .returnResult()
                    .responseBody!!
                val entry = WowJson.mapper.readTree(listBytes)["datasets"][0]
                entry["path"].asString().assert()
                    .isEqualTo("/custom/datasets/ordering/wow/dataset/shop/orders/query")
                entry["actionsPath"].asString().assert()
                    .isEqualTo("/custom/datasets/ordering/wow/dataset/shop/orders/actions")
                observedAuth.assert().contains("Bearer bff-user||")

                client.get().uri("/custom/datasets/ordering/wow/dataset/shop/orders/actions/orderId/state?id=o-9")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer bff-user")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .isEqualTo("""{"proxiedPath":"/wow/dataset/shop/orders/actions/orderId/state","query":"id=o-9"}""")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `the WowClient fetcher's refusal should answer the upstream's problem, as the edge's fetcher does (#9800)`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/wow/dataset") { exchange ->
                exchange.use {
                    val body = """{"status":401,"title":"Unauthorized","code":"up.expired","detail":"Expired."}"""
                        .toByteArray()
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                    // Its challenges, every line, whatever the case of the header's name (#10061).
                    it.responseHeaders.add("www-authenticate", "Bearer realm=\"a\"")
                    it.responseHeaders.add("WWW-Authenticate", "Basic realm=\"b\", Digest realm=\"c\"")
                    it.sendResponseHeaders(401, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            start()
        }
        try {
            runner.withPropertyValues(
                "wow.bff.datasets.upstreams.ordering=http://127.0.0.1:${server.address.port}",
            ).run { context ->
                @Suppress("UNCHECKED_CAST")
                val routes = context.getBean(
                    DatasetBffAutoConfiguration.BFF_ROUTES_BEAN,
                    RouterFunction::class.java,
                ) as RouterFunction<ServerResponse>
                val body = WebTestClient.bindToRouterFunction(routes).build()
                    .get().uri("/wow/dataset")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer expired")
                    .exchange()
                    .expectStatus().isUnauthorized
                    .expectHeader().doesNotExist(HttpHeaders.ETAG)
                    .expectHeader().values(HttpHeaders.WWW_AUTHENTICATE) {
                        it.assert().containsExactly("Bearer realm=\"a\"", "Basic realm=\"b\", Digest realm=\"c\"")
                    }
                    .expectBody()
                    .returnResult()
                    .responseBody!!
                val problem = WowJson.mapper.readTree(body)
                problem["code"].asString().assert().isEqualTo("up.expired")
                problem["detail"].asString().assert().contains("Expired.")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `properties should reject non-positive timeouts`() {
        val zeroTimeout = DatasetBffProperties().apply {
            upstreams["ordering"] = URI.create("http://127.0.0.1:8080")
            timeout = Duration.ZERO
        }
        assertThrows<WowConfigurationException> { zeroTimeout.toOptions() }

        val negativeTimeout = DatasetBffProperties().apply {
            upstreams["ordering"] = URI.create("http://127.0.0.1:8080")
            timeout = Duration.ofSeconds(-1)
        }
        assertThrows<WowConfigurationException> { negativeTimeout.toOptions() }

        val zeroConnect = DatasetBffProperties().apply {
            upstreams["ordering"] = URI.create("http://127.0.0.1:8080")
            connectTimeout = Duration.ZERO
        }
        assertThrows<WowConfigurationException> { zeroConnect.toOptions() }

        val negativeConnect = DatasetBffProperties().apply {
            upstreams["ordering"] = URI.create("http://127.0.0.1:8080")
            connectTimeout = Duration.ofSeconds(-1)
        }
        assertThrows<WowConfigurationException> { negativeConnect.toOptions() }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `auto-configuration should bind BFF routes to a lifecycle-managed RoutesScope cancelled on shutdown`() {
        var captured: RoutesScope? = null
        runner.withPropertyValues(
            "wow.bff.datasets.upstreams.ordering=http://127.0.0.1:8080",
        ).run { context ->
            val routesScope = context.getBean(RoutesScope::class.java)
            routesScope.scope.isActive.assert().isTrue()
            captured = routesScope
        }
        checkNotNull(captured).scope.isActive.assert().isFalse()
    }
}
