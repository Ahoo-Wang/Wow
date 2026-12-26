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

package me.ahoo.wow.analytics.catalog.server

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.platform.console.ConsoleViewStoreRoutes
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.ReactorResourceFactory
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * Wiring of the shared `:console-relay` (`GET /console-config.json` and `/view-store/...`) on the analytics catalog
 * server, behind its dev and CoSec security chains. Full relay semantics live in `:console-relay` (#9102).
 */
class AnalyticsCatalogConsoleViewStoreTest {
    @Test
    fun `console-config should be unauthenticated with no-store and relay disabled by default in dev and cosec`() {
        startCatalog().use { catalog ->
            val config = catalog.server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
            config.header(HttpHeaders.CONTENT_TYPE).assert().contains(MediaType.APPLICATION_JSON_VALUE)
            config.header(HttpHeaders.CACHE_CONTROL).assert().contains("no-store")
            config.json["viewStore"]["enabled"].asBoolean().assert().isFalse()
            config.json["viewStore"]["basePath"].asString().assert().isEqualTo("")
            config.text.assert().doesNotContain("upstreamUrl")
            config.text.assert().doesNotContain("upstream-url")
            catalog.get("/view-store/views/v-1", Who.VIEWER).status.assert().isEqualTo(NOT_FOUND)
        }

        startCatalog(profiles = listOf("cosec")).use { catalog ->
            val config = catalog.server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
            config.header(HttpHeaders.CACHE_CONTROL).assert().contains("no-store")
            config.json["viewStore"]["enabled"].asBoolean().assert().isFalse()
            config.json["viewStore"]["basePath"].asString().assert().isEqualTo("")
        }
    }

    @Test
    fun `catalog server should wire the view-store relay through its router when enabled with an upstream-url`() {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            val reply = """{"ok":true}""".toByteArray()
            exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            exchange.sendResponseHeaders(OK, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
            exchange.close()
        }
        upstream.start()
        try {
            startCatalog(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.base-path" to "/catalog-gw/",
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { catalog ->
                val config = catalog.server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
                config.json["viewStore"]["enabled"].asBoolean().assert().isTrue()
                config.json["viewStore"]["basePath"].asString().assert().isEqualTo("/catalog-gw")
                config.text.assert().doesNotContain(upstream.address.port.toString())

                val relayed = catalog.get("/view-store/dataset_wording/snapshot/query", Who.VIEWER).assertOk()
                relayed.json["ok"].asBoolean().assert().isTrue()
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun `starting catalog server with an invalid upstream-url must not leak credentials in the startup exception chain`() {
        val secret = "s3cret-startup-pw"
        val token = "tok-startup-42"
        val failure = assertThrows<Exception> {
            startCatalog(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "https://admin:$secret@view-store:8086?token=$token",
            )
        }
        val chain = generateSequence<Throwable>(failure) { it.cause }
            .joinToString("\n") { it.message.orEmpty() }
        chain.assert()
            .describedAs(
                "analytics-catalog-server startup failure chain for invalid wow.console.view-store.upstream-url",
            )
            .doesNotContain(secret, token)
    }

    @Test
    fun `catalog view-store relay returns 302 unchanged without following redirects to another server`() {
        val secondHits = AtomicInteger(0)
        val second = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                secondHits.incrementAndGet()
                exchange.use { it.sendResponseHeaders(OK, -1) }
            }
            start()
        }
        val redirectLocation = "http://127.0.0.1:${second.address.port}/target"
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/view-store/redirect") { exchange ->
                exchange.use {
                    it.responseHeaders.add(HttpHeaders.LOCATION, redirectLocation)
                    it.sendResponseHeaders(FOUND, -1)
                }
            }
            start()
        }
        try {
            startCatalog(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { catalog ->
                catalog.context.getBean(RelayLifecycle::class.java).isRunning.assert().isTrue()
                val httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                val request = HttpRequest.newBuilder(URI.create("${catalog.server.http.base}/view-store/redirect"))
                    .apply { Who.VIEWER.headers.forEach { (k, v) -> header(k, v) } }
                    .GET()
                    .build()
                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
                response.statusCode().assert().isEqualTo(FOUND)
                response.headers().firstValue(HttpHeaders.LOCATION).orElse(null).assert().isEqualTo(redirectLocation)
                secondHits.get().assert().isZero()
            }
        } finally {
            upstream.stop(0)
            second.stop(0)
        }
    }

    @Test
    fun `catalog view-store relay passes gzip responses through transparently with a ReactorResourceFactory`() {
        val rawText = """{"compressed":true,"payload":"${"z".repeat(500)}"}"""
        val gzipped = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(rawText.toByteArray()) }
        }.toByteArray()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/view-store/gzip") { exchange ->
                exchange.use {
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.responseHeaders.add(HttpHeaders.CONTENT_ENCODING, "gzip")
                    it.sendResponseHeaders(OK, gzipped.size.toLong())
                    it.responseBody.write(gzipped)
                }
            }
            start()
        }
        try {
            startCatalog(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { catalog ->
                catalog.context.getBeanProvider(ReactorResourceFactory::class.java).ifAvailable.assert().isNotNull()
                val httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                val request = HttpRequest.newBuilder(URI.create("${catalog.server.http.base}/view-store/gzip"))
                    .apply { Who.VIEWER.headers.forEach { (k, v) -> header(k, v) } }
                    .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                    .GET()
                    .build()
                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray())
                response.statusCode().assert().isEqualTo(OK)
                response.headers().firstValue(HttpHeaders.CONTENT_ENCODING).orElse(null).assert().isEqualTo("gzip")
                response.headers().firstValueAsLong(HttpHeaders.CONTENT_LENGTH).asLong.assert()
                    .isEqualTo(gzipped.size.toLong())
                response.body().contentEquals(gzipped).assert().isTrue()
            }
        } finally {
            upstream.stop(0)
        }
    }

    private companion object {
        const val OK = 200
        const val FOUND = 302
        const val NOT_FOUND = 404
    }
}
