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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/** Unit tests for [HttpCatalogFeedClient] and [HostDatasetCatalogOptions] lifecycle and validation. */
class HostCatalogClientTest {
    @Test
    fun `http catalog feed client closes its owned HttpClient and subscriber closes shared client on stop`() {
        val options = HostDatasetCatalogOptions(endpoint = "http://127.0.0.1:1")
        HttpCatalogFeedClient(options).use { feedClient ->
            feedClient.buildUri(null).toString().assert()
                .isEqualTo("http://127.0.0.1:1/analytics-catalog/publications?channel=stable")
        }
        val subscriber = HostDatasetCatalogSubscriber(
            QueryDatasets(),
            options.copy(sseEnabled = true),
        )
        subscriber.close()
        subscriber.isRunning.assert().isFalse()
    }

    @Test
    fun `http catalog feed client sends headers, handles 200, 304, and non-200 status codes`() {
        runBlocking {
            val seenHeader = AtomicReference<String>()
            val server = startFeedServer(seenHeader)
            try {
                val options = HostDatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}",
                    app = "eshop",
                    contexts = listOf("shop"),
                    tags = listOf("retail"),
                    headers = mapOf("X-Feed-Token" to "secret"),
                )
                HttpCatalogFeedClient(options).use { feedClient ->
                    val updated = feedClient.fetch(since = null, ifNoneMatch = null) as CatalogFeedResult.Updated
                    updated.etag.assert().isEqualTo("\"v1\"")
                    seenHeader.get().assert().isEqualTo("secret")
                    feedClient.fetch(since = 1L, ifNoneMatch = "\"v1\"")
                        .assert().isEqualTo(CatalogFeedResult.NotModified)
                    assertThrows<IOException> { feedClient.fetch(since = 99L, ifNoneMatch = null) }
                }
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `catalog options validation rejects blank endpoint and non-positive intervals`() {
        val blankEndpoint = QueryProperties.Dataset().apply { catalog.endpoint = "  " }
        assertThrows<WowConfigurationException> { HostDatasetCatalogOptions.from(blankEndpoint) }

        val zeroPoll = QueryProperties.Dataset().apply {
            catalog.endpoint = "http://catalog.local"
            catalog.pollInterval = Duration.ZERO
        }
        assertThrows<WowConfigurationException> { HostDatasetCatalogOptions.from(zeroPoll) }

        val zeroTimeout = QueryProperties.Dataset().apply {
            catalog.endpoint = "http://catalog.local"
            catalog.requestTimeout = Duration.ZERO
        }
        assertThrows<WowConfigurationException> { HostDatasetCatalogOptions.from(zeroTimeout) }
    }

    @Test
    fun `catalog feed and SSE error messages redact endpoint userinfo and query parameters (#9809)`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/analytics-catalog/publications") { exchange ->
                when (exchange.requestURI.path) {
                    "/analytics-catalog/publications/events" -> {
                        if (exchange.requestHeaders.getFirst("X-Mode") == "end") {
                            exchange.responseHeaders.add("Content-Type", "text/event-stream")
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.close()
                        } else {
                            exchange.sendResponseHeaders(503, -1)
                        }
                    }
                    else -> {
                        if (exchange.requestHeaders.getFirst("X-Mode") == "slow") {
                            Thread.sleep(300)
                        }
                        exchange.sendResponseHeaders(500, -1)
                    }
                }
                exchange.close()
            }
            start()
        }
        try {
            val port = server.address.port
            val base = "http://127.0.0.1:$port/analytics-catalog/publications"
            val baseOptions = HostDatasetCatalogOptions(
                endpoint = "http://user:s3cret@127.0.0.1:$port",
                channel = "secret-channel",
                requestTimeout = Duration.ofMillis(100),
            )
            HttpCatalogFeedClient(baseOptions).use { client ->
                val error = assertThrows<IOException> { client.fetch(since = null, ifNoneMatch = null) }
                error.message.assert().contains(base)
                error.message.assert().doesNotContain("s3cret", "user:", "secret-channel")
            }
            HttpCatalogFeedClient(baseOptions.copy(headers = mapOf("X-Mode" to "slow"))).use { client ->
                val timeout = assertThrows<IOException> { client.fetch(since = null, ifNoneMatch = null) }
                timeout.message.assert().contains(base)
                timeout.message.assert().doesNotContain("s3cret", "user:", "secret-channel")
            }
            HttpCatalogEventStream(baseOptions).use { stream ->
                val error = assertThrows<IOException> { stream.open().collect() }
                error.message.assert().contains("$base/events")
                error.message.assert().doesNotContain("s3cret", "user:", "secret-channel")
            }
            HttpCatalogEventStream(baseOptions.copy(headers = mapOf("X-Mode" to "end"))).use { stream ->
                val ended = assertThrows<IOException> { stream.open().collect() }
                ended.message.assert().contains("$base/events")
                ended.message.assert().doesNotContain("s3cret", "user:", "secret-channel")
            }
        } finally {
            server.stop(0)
        }
    }

    private fun startFeedServer(seenHeader: AtomicReference<String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/analytics-catalog/publications") { exchange ->
                seenHeader.set(exchange.requestHeaders.getFirst("X-Feed-Token"))
                val query = exchange.requestURI.rawQuery.orEmpty()
                when {
                    query.contains("since=99") -> exchange.sendResponseHeaders(500, -1)
                    exchange.requestHeaders.getFirst("If-None-Match") == "\"v1\"" -> {
                        exchange.sendResponseHeaders(304, -1)
                    }
                    else -> {
                        val bytes = """{"channel":"stable","cursor":1,"incremental":false,"datasets":[]}""".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.responseHeaders.add("ETag", "\"v1\"")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                }
                exchange.close()
            }
            start()
        }
}
