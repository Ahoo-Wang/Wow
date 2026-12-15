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

package me.ahoo.wow.analytics.insights.server

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import javax.sql.DataSource

/**
 * End-to-end WebFlux contract tests for [AnalyticsInsightsServer]:
 * - Zero standalone domain database or Wow ServiceNode beans in the application context.
 * - Empty `GET /wow/dataset` fallback with `ETag`/`304`/`Cache-Control: private, no-cache` when no upstreams are set.
 * - Federated Dataset BFF aggregation + transparent proxy when `wow.bff.datasets.upstreams.*` is configured.
 * - Runtime `GET /console-config.json` and `/view-store/capabilities` relay via `:console-relay`.
 * - SPA `index.html` serving and fallback while keeping reserved API prefixes returning 404.
 */
class AnalyticsInsightsServerTest {
    private fun startServer(vararg properties: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(AnalyticsInsightsServer::class.java)
            .run(
                "--server.port=0",
                "--wow.cosec.mode=disabled",
                *properties.map { "--$it" }.toTypedArray(),
            )

    private fun webClient(context: ConfigurableApplicationContext): WebTestClient =
        WebTestClient.bindToApplicationContext(context).build()

    private fun startMockUpstream(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/wow/dataset") { exchange ->
                exchange.use {
                    val path = it.requestURI.rawPath
                    val bytes = if (path == "/wow/dataset") {
                        WowJson.mapper.writeValueAsBytes(
                            mapOf(
                                "datasets" to listOf(
                                    mapOf(
                                        "name" to "shop.orders",
                                        "context" to "shop",
                                        "dataset" to "orders",
                                        "title" to "Sales Overview",
                                        "description" to "Unified orders and customers",
                                        "tags" to listOf("sales"),
                                        "path" to "/wow/dataset/shop/orders/query",
                                        "actionsPath" to "/wow/dataset/shop/orders/actions",
                                    ),
                                ),
                            ),
                        )
                    } else {
                        """{"proxied":"$path"}""".toByteArray()
                    }
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            createContext("/view-store/capabilities") { exchange ->
                exchange.use {
                    val bytes = """{"available":true,"audiences":{"personal":true,"shared":true,"system":false}}"""
                        .toByteArray()
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            start()
        }

    @Test
    fun `server should start with zero database beans and serve empty dataset directory fallback with ETag`() {
        startServer().use { context ->
            context.getBeansOfType(DataSource::class.java).assert().isEmpty()
            context.getBeansOfType(ServiceNode::class.java).assert().isEmpty()
            context.getBeansOfType(HostBackends::class.java).assert().isEmpty()
            context.containsBean("wowQueryEngine").assert().isFalse()

            val client = webClient(context)
            val etag = client.get().uri("/wow/dataset")
                .exchange()
                .expectStatus().isOk
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                .expectBody(String::class.java)
                .value { body -> WowJson.mapper.readTree(body!!)["datasets"].size().assert().isEqualTo(0) }
                .returnResult()
                .responseHeaders.eTag
            etag.assert().isEqualTo(AnalyticsInsightsConfiguration.EMPTY_DIRECTORY_ETAG)

            client.get().uri("/wow/dataset")
                .header(HttpHeaders.IF_NONE_MATCH, etag!!)
                .exchange()
                .expectStatus().isNotModified

            client.get().uri("/wow/dataset")
                .header(HttpHeaders.IF_NONE_MATCH, "*")
                .exchange()
                .expectStatus().isNotModified

            client.get().uri("/console-config.json")
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .value { body ->
                    val json = WowJson.mapper.readTree(body!!)
                    json["viewStore"]["enabled"].asBoolean().assert().isFalse()
                    json["viewStore"]["basePath"].asString().assert().isEqualTo("")
                }
        }
    }

    @Test
    fun `server should serve SPA index fallback for HTML routes and 404 for API or asset paths`(
        @TempDir tempDir: Path,
        @TempDir emptyDir: Path,
    ) {
        val marker = "<!doctype html><title>Wow Insights</title>"
        Files.writeString(tempDir.resolve("index.html"), marker)
        val locationWithoutTrailingSlash = tempDir.toUri().toString().trimEnd('/')

        startServer(
            "spring.web.resources.static-locations=$locationWithoutTrailingSlash",
        ).use { context ->
            val client = webClient(context)
            client.get().uri("/")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .value { body -> body.assert().isEqualTo(marker) }

            client.get().uri("/explore")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .value { body -> body.assert().isEqualTo(marker) }

            client.get().uri("/explore")
                .accept(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isNotFound

            client.post().uri("/explore")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isNotFound

            client.get().uri("/api")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isNotFound

            client.get().uri("/api/unknown")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isNotFound

            client.get().uri("/missing.js")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isNotFound
        }

        startServer(
            "spring.web.resources.static-locations=${emptyDir.toUri()}",
        ).use { context ->
            webClient(context).get().uri("/explore")
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .expectStatus().isNotFound
        }
    }

    @Test
    fun `server should federate configured dataset upstreams and relay view-store capabilities`() {
        val upstream = startMockUpstream()
        try {
            val baseUrl = "http://127.0.0.1:${upstream.address.port}"
            startServer(
                "wow.bff.datasets.prefix=/api/datasets",
                "wow.bff.datasets.upstreams.catalog=$baseUrl",
                "wow.console.view-store.enabled=true",
                "wow.console.view-store.upstream-url=$baseUrl",
            ).use { context ->
                context.getBeansOfType(DataSource::class.java).assert().isEmpty()
                context.getBeansOfType(ServiceNode::class.java).assert().isEmpty()

                val client = webClient(context)
                client.get().uri("/wow/dataset")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .value { body ->
                        val entry = WowJson.mapper.readTree(body!!)["datasets"][0]
                        entry["name"].asString().assert().isEqualTo("shop.orders")
                        entry["path"].asString().assert()
                            .isEqualTo("/api/datasets/catalog/wow/dataset/shop/orders/query")
                        entry["actionsPath"].asString().assert()
                            .isEqualTo("/api/datasets/catalog/wow/dataset/shop/orders/actions")
                    }

                client.get().uri("/api/datasets/catalog/wow/dataset/shop/orders/query")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .value { body ->
                        WowJson.mapper.readTree(body!!)["proxied"].asString().assert()
                            .isEqualTo("/wow/dataset/shop/orders/query")
                    }

                client.get().uri("/console-config.json")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .value { body ->
                        val json = WowJson.mapper.readTree(body!!)
                        json["viewStore"]["enabled"].asBoolean().assert().isTrue()
                        json["viewStore"]["basePath"].asString().assert().isEqualTo("")
                    }

                client.get().uri("/view-store/capabilities")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .value { body ->
                        val json = WowJson.mapper.readTree(body!!)
                        json["available"].asBoolean().assert().isTrue()
                        json["audiences"]["shared"].asBoolean().assert().isTrue()
                    }
            }
        } finally {
            upstream.stop(0)
        }
    }
}
