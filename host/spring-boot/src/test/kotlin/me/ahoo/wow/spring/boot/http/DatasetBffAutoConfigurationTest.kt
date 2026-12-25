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
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.WowHttpOptions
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
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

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
                observedAuth.assert().contains("Bearer bff-user||")

                client.get().uri("/custom/datasets/ordering/wow/dataset/shop/orders/query?id=o-9")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer bff-user")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .isEqualTo("""{"proxiedPath":"/wow/dataset/shop/orders/query","query":"id=o-9"}""")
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
                    // Its `retry` is what tells a service's code from a gateway's own (#10541).
                    val body = """{"status":401,"code":"up.expired","detail":"Expired.","retry":"none"}""".toByteArray()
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

    /**
     * [use] of upstreams on one server, each at `/<its name>/wow/dataset`: `live` lists one dataset, `down` answers 500,
     * `unreadable` lists that dataset beside an entry without a name, and `slow` answers once [use] returned.
     */
    private fun upstreams(use: (base: String) -> Unit) {
        val released = CountDownLatch(1)
        val entry = """{"name":"shop.orders","context":"shop","dataset":"orders","path":"/wow/dataset/shop/orders/query"}"""
        val answers = mapOf(
            "live" to """{"datasets":[$entry]}""",
            "down" to "",
            "unreadable" to """{"datasets":[$entry,{"context":"shop","dataset":"x","path":"/p"}]}""",
            "incomplete" to """{"datasets":[$entry],"missing":["catalog"]}""",
            "slow" to """{"datasets":[]}""",
        )
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        answers.forEach { (name, body) ->
            server.createContext("/$name/wow/dataset") { exchange ->
                exchange.use {
                    if (name == "slow") released.await()
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(if (name == "down") 500 else 200, body.length.toLong())
                    it.responseBody.write(body.toByteArray())
                }
            }
        }
        server.start()
        try {
            use("http://127.0.0.1:${server.address.port}")
        } finally {
            released.countDown()
            server.stop(0)
            executor.close()
        }
    }

    /** The listing is incomplete, or none, on this host as on the edge's own routes, whose tests hold each case. */
    @Test
    fun `an upstream that fails should be named in the listing, which is 503 when none lists (#10374)`() {
        fun listing(base: String, vararg names: String, ifNoneMatch: String = "*"): EntityExchangeResult<ByteArray> {
            lateinit var result: EntityExchangeResult<ByteArray>
            runner.withPropertyValues(
                "wow.bff.datasets.timeout=500ms",
                *names.map { "wow.bff.datasets.upstreams.$it=$base/$it" }.toTypedArray(),
            ).run { context ->
                @Suppress("UNCHECKED_CAST")
                val routes = context.getBean(
                    DatasetBffAutoConfiguration.BFF_ROUTES_BEAN,
                    RouterFunction::class.java,
                ) as RouterFunction<ServerResponse>
                result = WebTestClient.bindToRouterFunction(routes).build()
                    .mutate().responseTimeout(Duration.ofSeconds(20)).build()
                    .get().uri("/wow/dataset").header(HttpHeaders.IF_NONE_MATCH, ifNoneMatch)
                    .exchange().expectBody().returnResult()
            }
            return result
        }
        upstreams { base ->
            // Every upstream lists: a tag, and a 304 of it.
            listing(base, "live", ifNoneMatch = "\"stale\"").let { whole ->
                whole.status.value().assert().isEqualTo(200)
                val tag = checkNotNull(whole.responseHeaders.eTag)
                listing(base, "live", ifNoneMatch = tag).status.value().assert().isEqualTo(304)
            }
            // Some fail beside one that lists.
            listing(base, "down", "live", "unreadable", "incomplete", "slow").let { incomplete ->
                incomplete.status.value().assert().isEqualTo(200)
                incomplete.responseHeaders.eTag.assert().isNull()
                val body = WowJson.mapper.readTree(incomplete.responseBody!!)
                body["datasets"].toList().map { it["path"].asString() }.assert()
                    .containsExactly("/api/datasets/live/wow/dataset/shop/orders/query")
                body["missing"].toList().map { it.asString() }.assert()
                    .containsExactly("down", "unreadable", "incomplete", "slow")
            }
            // None lists, one or all of several.
            listOf("down", "unreadable", "incomplete", "slow", "down,unreadable").forEach { names ->
                val answer = listing(base, *names.split(',').toTypedArray())
                answer.status.value().assert().describedAs(names).isEqualTo(503)
                WowJson.mapper.readTree(answer.responseBody!!)["code"].asString()
                    .assert().describedAs(names).isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
            }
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

    @Test
    fun `directory fetch and proxy should strip Connection-nominated and Proxy- headers via RelayHeaders`() {
        val observed = CopyOnWriteArrayList<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/wow/dataset") { exchange ->
                exchange.use {
                    observed += mapOf(
                        "auth" to it.requestHeaders.getFirst(HttpHeaders.AUTHORIZATION).orEmpty(),
                        "trace" to it.requestHeaders.getFirst("X-Trace").orEmpty(),
                        "hop" to it.requestHeaders.getFirst("X-Custom-Hop").orEmpty(),
                        "proxy" to it.requestHeaders.getFirst("Proxy-Connection").orEmpty(),
                    )
                    val body = """{"datasets":[]}""".toByteArray()
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(200, body.size.toLong())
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
                val client = WebTestClient.bindToRouterFunction(routes).build()
                listOf("/wow/dataset", "/api/datasets/ordering/wow/dataset/shop/orders/query").forEach { path ->
                    client.get().uri(path)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer u-1")
                        .header("X-Trace", "t-1")
                        .header(HttpHeaders.CONNECTION, "X-Custom-Hop, Keep-Alive")
                        .header("X-Custom-Hop", "must-strip")
                        .header("Proxy-Connection", "keep-alive")
                        .exchange()
                        .expectStatus().isOk
                }
            }
            observed.assert().containsExactly(
                mapOf("auth" to "Bearer u-1", "trace" to "t-1", "hop" to "", "proxy" to ""),
                mapOf("auth" to "Bearer u-1", "trace" to "t-1", "hop" to "", "proxy" to ""),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `auto-configuration should apply configured ErrorStatuses from wow-http properties and WowHttpOptions bean`() {
        // 1. Standalone BFF host (no WowHttpOptions bean): binds wow.http.errors.* from Environment.
        runner.withPropertyValues(
            "wow.bff.datasets.upstreams.ordering=http://127.0.0.1:8080",
            "wow.http.errors.[${FrameworkCodes.AUTH_FORBIDDEN}].status=451",
            "wow.http.errors.[${FrameworkCodes.QUERY_DATASET_NOT_FOUND}].status=410",
        ).run { context ->
            @Suppress("UNCHECKED_CAST")
            val routes = context.getBean(
                DatasetBffAutoConfiguration.BFF_ROUTES_BEAN,
                RouterFunction::class.java,
            ) as RouterFunction<ServerResponse>
            val client = WebTestClient.bindToRouterFunction(routes).build()

            // InternalPortHeaders refusal honors configured override for wow.auth.forbidden.
            val forbiddenBody = client.get().uri("/wow/dataset")
                .header(WowHeaders.CALL, "forged")
                .exchange()
                .expectStatus().isEqualTo(451)
                .expectBody(String::class.java).returnResult().responseBody!!
            WowJson.mapper.readTree(forbiddenBody).let { problem ->
                problem["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                problem["title"].asString().assert().isEqualTo("Forbidden")
            }

            // Unknown upstream refusal honors configured override for wow.query.dataset-not-found.
            client.get().uri("/api/datasets/unknown/wow/dataset/shop/orders/query")
                .exchange()
                .expectStatus().isEqualTo(410)
        }

        // 2. Full host with WowHttpOptions bean: uses the bean's errorStatuses.
        runner.withBean(
            WowHttpOptions::class.java,
            { WowHttpOptions(errorStatuses = mapOf(FrameworkCodes.AUTH_FORBIDDEN to 418)) },
        ).withPropertyValues(
            "wow.bff.datasets.upstreams.ordering=http://127.0.0.1:8080",
        ).run { context ->
            @Suppress("UNCHECKED_CAST")
            val routes = context.getBean(
                DatasetBffAutoConfiguration.BFF_ROUTES_BEAN,
                RouterFunction::class.java,
            ) as RouterFunction<ServerResponse>
            WebTestClient.bindToRouterFunction(routes).build()
                .get().uri("/wow/dataset")
                .header(WowHeaders.SERVICE, "spoofed-svc")
                .exchange()
                .expectStatus().isEqualTo(418)
        }
    }
}
