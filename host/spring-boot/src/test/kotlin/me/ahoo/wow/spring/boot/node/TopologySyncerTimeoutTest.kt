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

package me.ahoo.wow.spring.boot.node

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Regression tests for #9296: bounding [TopologySyncer] response reads and cancelling abandoned exchanges. */
@OptIn(InternalWowApi::class)
class TopologySyncerTimeoutTest {
    private val manifest = Manifest(contexts = listOf(ContextManifest(name = "eshop-ordering")))

    @Test
    fun `an ops target that stalls its response body past timeout fails over to the next healthy target`() {
        val synced = CountDownLatch(1)
        val healthy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.requestBody.readBytes()
                val ok = """{"status":"COMMITTED"}""".toByteArray()
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.use { it.write(ok) }
                synced.countDown()
            }
            start()
        }
        val client = HttpClient.newHttpClient()
        try {
            StallingOpsTarget().use { stalling ->
                val healthyUri = URI.create("http://127.0.0.1:${healthy.address.port}")
                val syncer = TopologySyncer(
                    service = "eshop-ordering-service",
                    manifest = manifest,
                    enabled = true,
                    automatic = false,
                    resolveTargets = { listOf(stalling.uri, healthyUri) },
                    opsContext = "ops",
                    httpClient = client,
                    timeout = Duration.ofMillis(300),
                    initialBackoff = Duration.ofMillis(50),
                    maxBackoff = Duration.ofMillis(200),
                )
                syncer.start()
                try {
                    synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                } finally {
                    syncer.stop()
                }
                assertClientClosesPromptly(client)
            }
        } finally {
            healthy.stop(0)
            client.shutdownNow()
            client.close()
        }
    }

    @Test
    fun `stopping TopologySyncer while a response body stalls cancels the exchange so shared client close returns`() {
        val client = HttpClient.newHttpClient()
        try {
            StallingOpsTarget().use { stalling ->
                val syncer = TopologySyncer(
                    service = "eshop-ordering-service",
                    manifest = manifest,
                    enabled = true,
                    automatic = false,
                    resolveTargets = { listOf(stalling.uri) },
                    opsContext = "ops",
                    httpClient = client,
                    timeout = Duration.ofSeconds(30),
                    initialBackoff = Duration.ofMillis(50),
                    maxBackoff = Duration.ofMillis(200),
                )
                syncer.start()
                stalling.stalled.await(5, TimeUnit.SECONDS).assert().isTrue()
                syncer.stop()
                assertClientClosesPromptly(client)
            }
        } finally {
            client.shutdownNow()
            client.close()
        }
    }

    @Test
    fun `an oversized 4xx rejection response body is bounded and stops retrying cleanly`() {
        val hugeError = "z".repeat(64 * 1024).toByteArray()
        val attempts = AtomicInteger(0)
        val rejected = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.requestBody.readBytes()
                attempts.incrementAndGet()
                exchange.sendResponseHeaders(400, hugeError.size.toLong())
                runCatching { exchange.responseBody.use { it.write(hugeError) } }
                rejected.countDown()
            }
            start()
        }
        val client = HttpClient.newHttpClient()
        try {
            val syncer = TopologySyncer(
                service = "eshop-ordering-service",
                manifest = manifest,
                enabled = true,
                automatic = false,
                resolveTargets = { listOf(URI.create("http://127.0.0.1:${server.address.port}")) },
                opsContext = "ops",
                httpClient = client,
                timeout = Duration.ofSeconds(2),
                initialBackoff = Duration.ofMillis(30),
                maxBackoff = Duration.ofMillis(60),
            )
            syncer.start()
            try {
                rejected.await(5, TimeUnit.SECONDS).assert().isTrue()
                Thread.sleep(150)
                attempts.get().assert().isEqualTo(1)
            } finally {
                syncer.stop()
            }
            assertClientClosesPromptly(client)
        } finally {
            server.stop(0)
            client.shutdownNow()
            client.close()
        }
    }

    private fun assertClientClosesPromptly(client: HttpClient) {
        val closed = AtomicBoolean(false)
        val closer = thread(isDaemon = true, name = "topology-syncer-client-close") {
            client.close()
            closed.set(true)
        }
        closer.join(5_000)
        closed.get().assert().describedAs("HttpClient.close() returned within 5s").isTrue()
    }

    private class StallingOpsTarget : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val stalled = CountDownLatch(1)
        val uri: URI = URI.create("http://127.0.0.1:${server.localPort}")
        private val thread = thread(isDaemon = true, name = "stalling-ops-target") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets += socket
                runCatching {
                    val input = socket.getInputStream()
                    val buffer = ByteArray(8 * 1024)
                    var read = 0
                    while (read < buffer.size) {
                        val n = input.read(buffer, read, buffer.size - read)
                        if (n < 0 || String(buffer, 0, read + n, Charsets.US_ASCII).contains("\r\n\r\n")) break
                        read += n
                    }
                    socket.getOutputStream().apply {
                        write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 64\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        write('{'.code)
                        flush()
                    }
                    stalled.countDown()
                }
            }
        }

        override fun close() {
            sockets.forEach { runCatching { it.close() } }
            runCatching { server.close() }
            thread.join(5_000)
        }
    }
}
