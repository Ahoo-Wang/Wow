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
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpRequest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ClientPoolTest {
    @Test
    fun `buildClient defaults to 1 HttpClient and supports pooling N independent clients sharing the executor`() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val single = buildClient(Options.parse(emptyList()), executor)
            single.clients.size.assert().isEqualTo(1)
            (single.pick() === single.http).assert().isTrue()
            (single.pick() === single.http).assert().isTrue()

            val pooled = buildClient(Options.parse(listOf("--http-clients=4")), executor)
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
        val executor = Executors.newFixedThreadPool(4)
        try {
            val client = buildClient(Options.parse(listOf("--http-clients=3")), executor)
            val uri = URI.create("http://127.0.0.1:${server.address.port}/ping")
            val futures = List(12) {
                client.send(HttpRequest.newBuilder(uri).GET().build())
            }
            CompletableFuture.allOf(*futures.toTypedArray()).join()
            futures.all { it.join().statusCode() == 200 && it.join().body() == "ok" }.assert().isTrue()
            hits.get().assert().isEqualTo(12)
        } finally {
            executor.shutdownNow()
            server.stop(0)
        }
    }
}
