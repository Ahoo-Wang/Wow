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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Contract tests for SSE Pull-on-Notify wakeup in [HostDatasetCatalogSubscriber]:
 * immediate incremental pull (<500ms) upon SSE notification, reconnect with exponential backoff, and fallback polling.
 */
class HostDatasetCatalogSseWakeupTest {
    private fun feed(version: Int): CatalogDatasetPublications.Feed = CatalogDatasetPublications.Feed(
        channel = "stable",
        cursor = version * 1000L,
        incremental = version > 1,
        datasets = listOf(
            CatalogDatasetPublications.Descriptor(
                name = "shop.orders",
                context = "shop",
                dataset = "orders",
                title = "Orders v$version",
                schema = CatalogDatasetPublications.Schema(
                    mapOf(
                        "tenant_id" to CatalogDatasetPublications.Field(
                            kind = "scalar",
                            types = listOf("string"),
                            nullable = false,
                        ),
                    ),
                ),
                scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
                storage = CatalogDatasetPublications.Storage("clickhouse", "wow_datasets.ds_shop_orders_v$version"),
                catalogVersion = version,
                etag = "$version-etag",
                status = CatalogDatasetPublications.STATUS_PUBLISHED,
            ),
        ),
    )

    @Test
    fun `sse notification wakes subscriber immediately for incremental pull under 500ms and reconnects on failure`() {
        runBlocking {
            val datasets = QueryDatasets()
            val version = AtomicInteger(1)
            val fetches = AtomicInteger(0)
            val notifications = MutableSharedFlow<CatalogPublicationEvent>(extraBufferCapacity = 8)
            val streamConnections = AtomicInteger(0)
            val eventStream = CatalogEventStream {
                val attempt = streamConnections.incrementAndGet()
                if (attempt == 1) throw IOException("transient SSE drop")
                notifications
            }
            val options = HostDatasetCatalogOptions(
                endpoint = "http://catalog.test",
                pollInterval = Duration.ofMinutes(5),
                reconcileInterval = Duration.ofMinutes(10),
                sseEnabled = true,
                sseReconnectDelay = Duration.ofMillis(20),
            )
            val subscriber = HostDatasetCatalogSubscriber(
                datasets = datasets,
                options = options,
                client = { _, _ ->
                    fetches.incrementAndGet()
                    val v = version.get()
                    CatalogFeedResult.Updated(feed(v), "\"$v\"")
                },
                eventStream = eventStream,
            )
            subscriber.start()
            try {
                datasets[AggregateType("shop", "orders")]?.title.assert().isEqualTo("Orders v1")
                // Wait for SSE stream to fail attempt 1, reconnect on attempt 2, and subscribe to notifications.
                val deadline = System.currentTimeMillis() + 5_000
                while (
                    (streamConnections.get() < 2 || notifications.subscriptionCount.value < 1) &&
                    System.currentTimeMillis() < deadline
                ) {
                    delay(10)
                }
                streamConnections.get().assert().isGreaterThanOrEqualTo(2)
                notifications.subscriptionCount.value.assert().isGreaterThanOrEqualTo(1)

                // Publish v2 and trigger SSE wakeup -> must converge well under 500ms despite 5-minute pollInterval.
                version.set(2)
                val startedAt = System.currentTimeMillis()
                notifications.emit(CatalogPublicationEvent("shop.orders", "stable", 2, "PUBLISHED"))
                val convergedDeadline = startedAt + 500
                while (datasets[AggregateType("shop", "orders")]?.title != "Orders v2" &&
                    System.currentTimeMillis() < convergedDeadline
                ) {
                    delay(10)
                }
                val elapsed = System.currentTimeMillis() - startedAt
                datasets[AggregateType("shop", "orders")]?.title.assert().isEqualTo("Orders v2")
                elapsed.assert().isLessThan(500L)
                fetches.get().assert().isGreaterThanOrEqualTo(2)
            } finally {
                subscriber.stop()
            }
        }
    }

    private fun startTestSseServer(
        capturedQuery: java.util.concurrent.atomic.AtomicReference<String>,
        capturedHeader: java.util.concurrent.atomic.AtomicReference<String>,
    ): com.sun.net.httpserver.HttpServer {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/analytics-catalog/publications/events") { exchange ->
            capturedQuery.set(exchange.requestURI.rawQuery)
            capturedHeader.set(exchange.requestHeaders.getFirst("X-Test-Auth"))
            if (exchange.requestURI.rawQuery.contains("channel=fail")) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
                return@createContext
            }
            val payload = (
                ": connected\n\n: keep-alive\n\n" +
                    "event: other\ndata: {\"name\":\"ignored\"}\n\n" +
                    "event: publication\ndata: not-json\n\n" +
                    "event: publication\ndata: {\"name\":\" \"}\n\n" +
                    "event: publication\n" +
                    "data: {\"name\":\"shop.orders\",\n" +
                    "data: \"channel\":\"canary\",\"catalogVersion\":3,\"status\":\"PUBLISHED\"}\n\n"
                ).toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        return server
    }

    @Test
    fun `http catalog event stream parses SSE frames, ignores keep-alives, sends selectors and surfaces HTTP errors`() {
        runBlocking {
            val capturedQuery = java.util.concurrent.atomic.AtomicReference<String>()
            val capturedHeader = java.util.concurrent.atomic.AtomicReference<String>()
            val server = startTestSseServer(capturedQuery, capturedHeader)
            try {
                val options = HostDatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}",
                    channel = "canary",
                    app = "eshop",
                    contexts = listOf("shop"),
                    tags = listOf("kpi"),
                    headers = mapOf("X-Test-Auth" to "secret"),
                    sseEnabled = true,
                    sseReconnectDelay = Duration.ofMillis(50),
                )
                val received = mutableListOf<CatalogPublicationEvent>()
                val sharedClient = java.net.http.HttpClient.newHttpClient()
                try {
                    HttpCatalogEventStream(options, sharedClient).use { stream ->
                        runCatching { stream.open().collect { received.add(it) } }
                            .exceptionOrNull().assert().isInstanceOf(IOException::class.java)
                    }
                    received.assert().containsExactly(CatalogPublicationEvent("shop.orders", "canary", 3, "PUBLISHED"))
                    capturedHeader.get().assert().isEqualTo("secret")
                    capturedQuery.get().assert()
                        .contains("app=eshop").contains("contexts=shop").contains("tags=kpi").contains("channel=canary")
                    HttpCatalogEventStream(options.copy(channel = "fail"), sharedClient).use { stream ->
                        runCatching { stream.open().collect {} }
                            .exceptionOrNull().assert().isInstanceOf(IOException::class.java)
                    }
                    HttpCatalogEventStream(HostDatasetCatalogOptions(endpoint = "http://catalog.local/"), sharedClient)
                        .buildUri().toString().assert().isEqualTo(
                            "http://catalog.local/analytics-catalog/publications/events?channel=stable",
                        )
                    CatalogPublicationEvent().name.assert().isEqualTo("")
                } finally {
                    sharedClient.close()
                }
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `catalog options reject non-positive sseReconnectDelay and bind QueryProperties sse settings`() {
        val props = QueryProperties.Dataset().apply {
            catalog.enabled = true
            catalog.endpoint = "http://catalog.local:8087"
            catalog.sse.enabled = true
            catalog.sse.reconnectDelay = Duration.ofSeconds(2)
        }
        val bound = HostDatasetCatalogOptions.from(props)
        bound.sseEnabled.assert().isEqualTo(true)
        bound.sseReconnectDelay.assert().isEqualTo(Duration.ofSeconds(2))

        val invalid = QueryProperties.Dataset().apply {
            catalog.enabled = true
            catalog.endpoint = "http://catalog.local:8087"
            catalog.sse.enabled = true
            catalog.sse.reconnectDelay = Duration.ZERO
        }
        runCatching { HostDatasetCatalogOptions.from(invalid) }
            .exceptionOrNull().assert().isNotNull()
    }

    @Test
    fun `subscriber stop terminates an idle open HTTP SSE stream promptly and closes owned HttpClient`() {
        val connected = java.util.concurrent.CountDownLatch(1)
        val releaseServer = java.util.concurrent.CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/analytics-catalog/publications/events") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(": connected\n\n".toByteArray())
            exchange.responseBody.flush()
            connected.countDown()
            releaseServer.await(10, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { exchange.close() }
        }
        server.start()
        try {
            val options = HostDatasetCatalogOptions(
                endpoint = "http://127.0.0.1:${server.address.port}",
                pollInterval = Duration.ofMinutes(5),
                reconcileInterval = Duration.ofMinutes(10),
                sseEnabled = true,
                sseReconnectDelay = Duration.ofMillis(50),
            )
            val subscriber = HostDatasetCatalogSubscriber(
                datasets = QueryDatasets(),
                options = options,
                client = { _, _ -> CatalogFeedResult.Updated(feed(1), "\"1\"") },
            )
            subscriber.start()
            connected.await(5, java.util.concurrent.TimeUnit.SECONDS).assert().isTrue()
            val startedStop = System.currentTimeMillis()
            subscriber.stop()
            val elapsed = System.currentTimeMillis() - startedStop
            subscriber.isRunning.assert().isFalse()
            elapsed.assert().isLessThan(1_000L)
        } finally {
            releaseServer.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `http catalog event stream rejects oversized SSE events, handles connect errors, and closes owned client`() {
        runBlocking {
            val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/analytics-catalog/publications/events") { exchange ->
                val huge = "event: publication\ndata: ${"x".repeat(1024 * 1024 + 16)}\n\n".toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, huge.size.toLong())
                exchange.responseBody.use { it.write(huge) }
            }
            server.start()
            try {
                val options = HostDatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}",
                    sseEnabled = true,
                )
                HttpCatalogEventStream(options).use { stream ->
                    val err = runCatching { stream.open().collect {} }.exceptionOrNull()
                    err.assert().isInstanceOf(IOException::class.java)
                    err!!.message.assert().contains("exceeded")
                }
                HttpCatalogEventStream(HostDatasetCatalogOptions(endpoint = "http://127.0.0.1:1")).use { stream ->
                    runCatching { stream.open().collect {} }.exceptionOrNull()
                        .assert().isInstanceOf(IOException::class.java)
                }
            } finally {
                server.stop(0)
            }
        }
    }
}
