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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Unit tests for [HttpCatalogFeedClient] and [DatasetCatalogOptions] lifecycle and validation. */
class CatalogFeedClientTest {
    @Test
    fun `http catalog feed client configures explicit NO_PROXY on its owned HttpClient`() {
        val options = DatasetCatalogOptions(endpoint = "http://catalog.internal:8080")
        HttpCatalogFeedClient(options).use { feedClient ->
            val field = HttpCatalogFeedClient::class.java.getDeclaredField("httpClient").apply { isAccessible = true }
            val httpClient = field.get(feedClient) as HttpClient
            val selector = httpClient.proxy().orElse(null)
            selector.assert().isNotNull()
            selector!!.select(java.net.URI.create("http://catalog.internal:8080/analytics-catalog/publications"))
                .assert().containsExactly(java.net.Proxy.NO_PROXY)
        }
    }

    @Test
    fun `http catalog feed client closes its owned HttpClient and subscriber closes client on stop`() {
        val options = DatasetCatalogOptions(endpoint = "http://127.0.0.1:1")
        HttpCatalogFeedClient(options).use {
            HttpCatalogFeedClient.buildUri(options, null).toString().assert()
                .isEqualTo("http://127.0.0.1:1/analytics-catalog/publications?channel=stable")
        }
        val subscriber = DatasetCatalogSubscriber(
            QueryDatasets(),
            options,
            launch = testCatalogLaunch,
        )
        subscriber.close()
        subscriber.isRunning.assert().isFalse()
    }

    @Test
    fun `http catalog feed client sends headers without If-None-Match and handles 200 and non-200 status codes`() {
        runBlocking {
            val seenHeader = AtomicReference<String>()
            val seenIfNoneMatch = AtomicReference<String?>()
            val server = startFeedServer(seenHeader, seenIfNoneMatch)
            try {
                val options = DatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}",
                    app = "eshop",
                    contexts = listOf("shop"),
                    tags = listOf("retail"),
                    headers = mapOf("X-Feed-Token" to "secret"),
                )
                HttpCatalogFeedClient(options).use { feedClient ->
                    val read = feedClient.fetch(since = null)
                    read.feed.cursor.assert().isEqualTo(1L)
                    seenHeader.get().assert().isEqualTo("secret")
                    seenIfNoneMatch.get().assert().isNull()
                    assertThrows<IOException> { feedClient.fetch(since = 99L) }
                }
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `catalog options validation rejects blank endpoint and non-positive intervals`() {
        val blankEndpoint = DatasetCatalogProperties().apply { catalog.endpoint = "  " }
        assertThrows<WowConfigurationException> { DatasetCatalogOptions.from(blankEndpoint) }

        val zeroPoll = DatasetCatalogProperties().apply {
            catalog.endpoint = "http://catalog.local"
            catalog.pollInterval = Duration.ZERO
        }
        assertThrows<WowConfigurationException> { DatasetCatalogOptions.from(zeroPoll) }

        val zeroTimeout = DatasetCatalogProperties().apply {
            catalog.endpoint = "http://catalog.local"
            catalog.requestTimeout = Duration.ZERO
        }
        assertThrows<WowConfigurationException> { DatasetCatalogOptions.from(zeroTimeout) }

        listOf("", "  ", "1st", "bad channel").forEach { invalid ->
            val badChannel = DatasetCatalogProperties().apply {
                catalog.endpoint = "http://catalog.local"
                catalog.channel = invalid
            }
            assertThrows<WowConfigurationException> { DatasetCatalogOptions.from(badChannel) }
                .key.assert().describedAs(invalid).isEqualTo("wow.query.dataset.catalog.channel")
        }

        val trimmedChannel = DatasetCatalogProperties().apply {
            catalog.endpoint = "http://catalog.local"
            catalog.channel = " canary-1 "
        }
        DatasetCatalogOptions.from(trimmedChannel).channel.assert().isEqualTo("canary-1")
    }

    @Test
    fun `a negative reconcile interval is refused naming the key, and zero makes every poll a full one`() {
        val properties = DatasetCatalogProperties().apply {
            catalog.endpoint = "http://catalog.local"
            catalog.reconcileInterval = Duration.ofSeconds(-1)
        }
        assertThrows<WowConfigurationException> { DatasetCatalogOptions.from(properties) }
            .key.assert().isEqualTo("wow.query.dataset.catalog.reconcile-interval")

        properties.catalog.reconcileInterval = Duration.ZERO
        DatasetCatalogOptions.from(properties).reconcileInterval.assert().isEqualTo(Duration.ZERO)
    }

    @Test
    fun `a feed larger than the cap fails the fetch instead of being held`(): Unit = runBlocking {
        val server = startFeedServer(AtomicReference(), AtomicReference())
        val httpClient = HttpClient.newHttpClient()
        try {
            val options = DatasetCatalogOptions(endpoint = "http://127.0.0.1:${server.address.port}")
            val feedClient = HttpCatalogFeedClient(options, httpClient, maxBytes = 16)
            assertThrows<IOException> { feedClient.fetch(since = null) }
                .message.assert().contains("16-byte limit")
        } finally {
            httpClient.shutdownNow()
            httpClient.close()
            server.stop(0)
        }
    }

    @Test
    fun `catalog feed errors redact endpoint userinfo and query parameters (#9809)`(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/analytics-catalog/publications") { exchange ->
                exchange.sendResponseHeaders(500, -1)
                exchange.close()
            }
            start()
        }
        try {
            val port = server.address.port
            val base = "http://127.0.0.1:$port/analytics-catalog/publications"
            val baseOptions = DatasetCatalogOptions(
                endpoint = "http://user:s3cret@127.0.0.1:$port",
                channel = "secret-channel",
                requestTimeout = Duration.ofMillis(100),
            )
            HttpCatalogFeedClient(baseOptions).use { client ->
                assertRedacted(base) { client.fetch(since = null) }
            }
            val hangingClient = mockk<HttpClient> {
                every {
                    sendAsync(any(), any<HttpResponse.BodyHandler<Any>>())
                } returns CompletableFuture()
            }
            HttpCatalogFeedClient(
                baseOptions.copy(requestTimeout = Duration.ofMillis(25)),
                hangingClient,
            ).use { client ->
                assertRedacted(base) { client.fetch(since = null) }
            }
        } finally {
            server.stop(0)
        }
    }

    private suspend fun assertRedacted(expectedBase: String, action: suspend () -> Any?) {
        val error = assertThrows<IOException> { action() }
        error.message.assert().contains(expectedBase)
        error.message.assert().doesNotContain("s3cret", "user:", "secret-channel")
    }

    private fun startFeedServer(
        seenHeader: AtomicReference<String>,
        seenIfNoneMatch: AtomicReference<String?>,
    ): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/analytics-catalog/publications") { exchange ->
            seenHeader.set(exchange.requestHeaders.getFirst("X-Feed-Token"))
            seenIfNoneMatch.set(exchange.requestHeaders.getFirst("If-None-Match"))
            val query = exchange.requestURI.rawQuery.orEmpty()
            if (query.contains("since=99")) {
                exchange.sendResponseHeaders(500, -1)
            } else {
                val bytes = """{"channel":"stable","cursor":1,"incremental":false,"datasets":[],"next":null}"""
                    .toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        }
        start()
    }

    @Test
    fun `stalled response body times out and closes client promptly`() {
        val headersSent = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = startStallingServer(headersSent, release)
        try {
            val client = HttpCatalogFeedClient(
                DatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}",
                    requestTimeout = Duration.ofMillis(200),
                ),
            )
            assertThrows<HttpTimeoutException> {
                runBlocking { client.fetch(since = null) }
            }
            val startNanos = System.nanoTime()
            client.close()
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos).assert().isLessThan(2_000L)
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `cancelling a stalled response body aborts the stream and closes client promptly`() {
        val headersSent = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = startStallingServer(headersSent, release)
        try {
            val client = HttpCatalogFeedClient(
                DatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:${server.address.port}",
                    requestTimeout = Duration.ofSeconds(10),
                ),
            )
            runBlocking {
                val job = launch(Dispatchers.IO) { client.fetch(since = null) }
                headersSent.await(5, TimeUnit.SECONDS).assert().isTrue()
                job.cancelAndJoin()
            }
            val startNanos = System.nanoTime()
            client.close()
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos).assert().isLessThan(2_000L)
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun `http catalog feed client builds paged URIs and refuses repeated or cyclic page tokens`() {
        val optionsBase = DatasetCatalogOptions(endpoint = "http://127.0.0.1:1")
        HttpCatalogFeedClient.buildUri(optionsBase, since = 10L, limit = 50, after = "1.10.abcd.tok").toString()
            .assert()
            .isEqualTo(
                "http://127.0.0.1:1/analytics-catalog/publications?channel=stable&since=10&limit=50&after=1.10.abcd.tok",
            )

        withCatalogHandler(
            respond = { 200 to feedJson(10L, datasetsJson = descriptorJson("orders", 1), next = "p1") },
        ) { port ->
            val datasets = QueryDatasets()
            val sub = DatasetCatalogSubscriber(
                datasets,
                DatasetCatalogOptions(endpoint = "http://127.0.0.1:$port"),
                launch = testCatalogLaunch,
            )
            assertThrows<IllegalStateException> { sub.sync() }.message.assert().contains("repeats a page")
            datasets.all.assert().isEmpty()
        }

        withCatalogHandler(
            respond = { req ->
                val next = when (queryParam(req.query, "after")) {
                    null -> "p1"
                    "p1" -> "p2"
                    else -> "p1"
                }
                200 to feedJson(10L, datasetsJson = descriptorJson("orders", 1), next = next)
            },
        ) { port ->
            val datasets = QueryDatasets()
            val sub = DatasetCatalogSubscriber(
                datasets,
                DatasetCatalogOptions(endpoint = "http://127.0.0.1:$port"),
                launch = testCatalogLaunch,
            )
            assertThrows<IllegalStateException> { sub.sync() }.message.assert().contains("repeats a page")
            datasets.all.assert().isEmpty()
        }
    }

    @Test
    fun `http catalog feed client refuses more than max pages and mid-pagination mode switches`() {
        val pageCounter = java.util.concurrent.atomic.AtomicInteger(0)
        withCatalogHandler(
            respond = {
                val n = pageCounter.incrementAndGet()
                200 to feedJson(10L, datasetsJson = "", next = "p$n")
            },
        ) { port ->
            val datasets = QueryDatasets()
            val sub = DatasetCatalogSubscriber(
                datasets,
                DatasetCatalogOptions(endpoint = "http://127.0.0.1:$port"),
                launch = testCatalogLaunch,
            )
            assertThrows<IllegalStateException> { sub.sync() }
                .message.assert().contains("${HttpCatalogFeedClient.MAX_PAGES} pages")
            pageCounter.get().assert().isEqualTo(HttpCatalogFeedClient.MAX_PAGES)
            datasets.all.assert().isEmpty()
        }

        withCatalogHandler(
            respond = { req ->
                if (queryParam(req.query, "after") == null) {
                    200 to feedJson(10L, incremental = true, datasetsJson = descriptorJson("orders", 1), next = "p2")
                } else {
                    200 to feedJson(10L, incremental = false, datasetsJson = descriptorJson("items", 1), next = null)
                }
            },
        ) { port ->
            HttpCatalogFeedClient(DatasetCatalogOptions(endpoint = "http://127.0.0.1:$port")).use { client ->
                assertThrows<IllegalStateException> { client.fetch(since = 5L) }
                    .message.assert().contains("switched between full and incremental")
            }
        }
    }

    private fun startStallingServer(headersSent: CountDownLatch, release: CountDownLatch): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/analytics-catalog/publications") { exchange ->
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("""{"channel":"stable",""".toByteArray())
                exchange.responseBody.flush()
                headersSent.countDown()
                release.await(10, TimeUnit.SECONDS)
                runCatching { exchange.close() }
            }
            start()
        }
}
