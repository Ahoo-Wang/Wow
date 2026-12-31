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

package me.ahoo.wow.benchmark.load

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.Authenticator
import java.net.CookieHandler
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession

class ClientPoolTest {
    private class RecordingHttpClient(
        private val asyncExecutor: Executor,
        private val onSend: (HttpRequest) -> Unit,
    ) : HttpClient() {
        private val response = object : HttpResponse<String> {
            override fun statusCode(): Int = TransferApi.OK
            override fun request(): HttpRequest = throw UnsupportedOperationException()
            override fun previousResponse(): Optional<HttpResponse<String>> = Optional.empty()
            override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
            override fun body(): String = """{"status":"succeeded","version":1}"""
            override fun sslSession(): Optional<SSLSession> = Optional.empty()
            override fun uri(): URI = URI.create("http://127.0.0.1:8080")
            override fun version(): Version = Version.HTTP_1_1
        }

        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
        override fun connectTimeout(): Optional<Duration> = Optional.empty()
        override fun followRedirects(): Redirect = Redirect.NEVER
        override fun proxy(): Optional<ProxySelector> = Optional.empty()
        override fun sslContext(): SSLContext = SSLContext.getDefault()
        override fun sslParameters(): SSLParameters = SSLParameters()
        override fun authenticator(): Optional<Authenticator> = Optional.empty()
        override fun version(): Version = Version.HTTP_1_1
        override fun executor(): Optional<Executor> = Optional.empty()
        override fun <T : Any?> send(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): HttpResponse<T> = throw UnsupportedOperationException()

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> = CompletableFuture.supplyAsync(
            {
                onSend(request)
                response as HttpResponse<T>
            },
            asyncExecutor,
        )

        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
    }

    @Test
    fun `buildClientExecutor creates a work-stealing ForkJoinPool and validates client-threads`() {
        val defaultExec = buildClientExecutor(Options.parse(emptyList()))
        try {
            (defaultExec is ForkJoinPool).assert().isTrue()
            (defaultExec as ForkJoinPool).parallelism.assert().isEqualTo(Runtime.getRuntime().availableProcessors())
            defaultExec.asyncMode.assert().isTrue()
        } finally {
            defaultExec.shutdownNow()
        }

        val customExec = buildClientExecutor(Options.parse(listOf("--client-threads=16")))
        try {
            (customExec is ForkJoinPool).assert().isTrue()
            (customExec as ForkJoinPool).parallelism.assert().isEqualTo(16)
        } finally {
            customExec.shutdownNow()
        }

        assertThrows<IllegalArgumentException> {
            buildClientExecutor(Options.parse(listOf("--client-threads=0")))
        }
        assertThrows<IllegalArgumentException> {
            buildClientExecutor(Options.parse(listOf("--client-threads=-4")))
        }
    }

    @Test
    fun `buildClient defaults to 1 HttpClient and supports pooling N independent clients sharing the executor`() {
        val executor = buildClientExecutor(Options.parse(listOf("--client-threads=4")))
        try {
            buildClient(Options.parse(emptyList()), executor).use { single ->
                single.clients.size.assert().isEqualTo(1)
                (single.pick() === single.clients[0]).assert().isTrue()
                (single.pick() === single.clients[0]).assert().isTrue()
                (single.pinned(0) === single).assert().isTrue()
                (single.pinned(99) === single).assert().isTrue()
            }

            buildClient(Options.parse(listOf("--http-clients=4")), executor).use { pooled ->
                pooled.clients.size.assert().isEqualTo(4)
                // Every pooled client is an independent HttpClient instance (own SelectorManager thread).
                pooled.clients.map { System.identityHashCode(it) }.toSet().size.assert().isEqualTo(4)
                // All pooled clients share the configured executor.
                pooled.clients.all { it.executor().orElse(null) === executor }.assert().isTrue()

                // Round-robin dispatch cycles cleanly through all 4 clients.
                val picked = List(10) { pooled.pick() }
                for (i in picked.indices) {
                    (picked[i] === pooled.clients[i % 4]).assert().isTrue()
                }

                // Pinned views map deterministically to slot index % size without allocating new clients.
                for (i in 0 until 10) {
                    val view = pooled.pinned(i)
                    view.clients.size.assert().isEqualTo(1)
                    (view.clients[0] === pooled.clients[i % 4]).assert().isTrue()
                    (view === pooled.pinned(i + 4)).assert().isTrue()
                }
                (pooled.pinned(-1L).clients[0] === pooled.clients[3]).assert().isTrue()
            }

            // High client counts (24 and 32) have no artificial upper cap and close cleanly.
            buildClient(Options.parse(listOf("--http-clients=24")), executor).use { c24 ->
                c24.clients.size.assert().isEqualTo(24)
            }
            buildClient(Options.parse(listOf("--http-clients=32")), executor).use { c32 ->
                c32.clients.size.assert().isEqualTo(32)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `buildClient and Client reject zero or empty HttpClient pools`() {
        val executor = Executors.newFixedThreadPool(1)
        try {
            assertThrows<IllegalArgumentException> {
                buildClient(Options.parse(listOf("--http-clients=0")), executor)
            }
            assertThrows<IllegalArgumentException> {
                buildClient(Options.parse(listOf("--http-clients=-2")), executor)
            }
            assertThrows<IllegalArgumentException> { Client(emptyList()) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `pooled Client sends concurrent requests round-robin to a loopback HTTP server`() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ping") { exchange ->
            hits.incrementAndGet()
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val executor = buildClientExecutor(Options.parse(listOf("--client-threads=4")))
        try {
            buildClient(Options.parse(listOf("--http-clients=3")), executor).use { client ->
                val uri = URI.create("http://127.0.0.1:${server.address.port}/ping")
                val futures = List(12) {
                    client.send(HttpRequest.newBuilder(uri).GET().build())
                }
                CompletableFuture.allOf(*futures.toTypedArray()).join()
                futures.all { it.join().statusCode() == 200 && it.join().body() == "ok" }.assert().isTrue()
                hits.get().assert().isEqualTo(12)
            }
        } finally {
            executor.shutdownNow()
            server.stop(0)
        }
    }

    @Test
    fun `ClosedLoop pins workers across pooled clients while preserving partition-aware routing`() {
        val targets = listOf(
            URI.create("http://node-1:18080"),
            URI.create("http://node-2:18080"),
            URI.create("http://node-3:18080"),
        )
        val router = PartitionRouter(listOf("node-1", "node-2", "node-3"), partitions = 64)
        val asyncExec = Executors.newWorkStealingPool(2)
        try {
            val hits = List(6) { AtomicInteger() }
            val misrouted = AtomicInteger()
            val client = Client(
                List(6) { slot ->
                    RecordingHttpClient(asyncExec) { req ->
                        hits[slot].incrementAndGet()
                        val account = req.uri().path.split('/')[3]
                        val expectedHost = targets[router.ownerIndex(account)].host
                        if (req.uri().host != expectedHost) misrouted.incrementAndGet()
                    }
                },
            )
            val steps = ClosedLoop(
                client = client,
                mix = Mix.of(Scenario.E1),
                keysOf = { worker -> KeyChooser(KeyChooser.UNIFORM, accounts = 1_000, seed = 100L + worker) },
                targets = targets,
                startConcurrency = 6,
                maxConcurrency = 6,
                warmUpSeconds = 0,
                stepSeconds = 1,
                router = router,
            ).run()
            steps.size.assert().isEqualTo(1)
            steps.first().ok.assert().isGreaterThan(0L)
            misrouted.get().assert().isEqualTo(0)
            hits.all { it.get() > 0 }.assert().isTrue()
        } finally {
            asyncExec.shutdownNow()
        }
    }

    @Test
    fun `OpenLoop distributes ops across pooled clients while preserving partition-aware routing`() {
        val targets = listOf(
            URI.create("http://node-1:18080"),
            URI.create("http://node-2:18080"),
            URI.create("http://node-3:18080"),
        )
        val router = PartitionRouter(listOf("node-1", "node-2", "node-3"), partitions = 64)
        val asyncExec = Executors.newWorkStealingPool(2)
        try {
            val hits = List(6) { AtomicInteger() }
            val hosts = ConcurrentHashMap.newKeySet<String>()
            val misrouted = AtomicInteger()
            val client = Client(
                List(6) { slot ->
                    RecordingHttpClient(asyncExec) { req ->
                        hits[slot].incrementAndGet()
                        hosts += req.uri().host
                        val account = req.uri().path.split('/')[3]
                        val expectedHost = targets[router.ownerIndex(account)].host
                        if (req.uri().host != expectedHost) misrouted.incrementAndGet()
                    }
                },
            )
            val measured = OpenLoop(
                client = client,
                mix = Mix.of(Scenario.E1),
                keys = KeyChooser(KeyChooser.UNIFORM, accounts = 1_000, seed = 2026L),
                targets = targets,
                rate = 600.0,
                warmUpSeconds = 0,
                measureSeconds = 1,
                router = router,
                pacers = 2,
            ).run()
            measured.scheduled.get().assert().isEqualTo(600L)
            measured.errors.assert().isEmpty()
            misrouted.get().assert().isEqualTo(0)
            hosts.size.assert().isEqualTo(3)
            // Exact even split: 600 ops across 6 clients via op % 6 -> 100 ops per client.
            hits.map { it.get() }.assert().containsExactly(100, 100, 100, 100, 100, 100)
        } finally {
            asyncExec.shutdownNow()
        }
    }
}
