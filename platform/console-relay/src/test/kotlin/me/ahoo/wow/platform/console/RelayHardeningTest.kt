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

package me.ahoo.wow.platform.console

import com.sun.net.httpserver.HttpServer
import io.netty.buffer.UnpooledByteBufAllocator
import me.ahoo.test.asserts.assert
import me.ahoo.wow.platform.console.relay.HttpRelay
import me.ahoo.wow.platform.console.relay.RelayGuard
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.platform.console.relay.RelayProblems
import me.ahoo.wow.platform.console.relay.RelayTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.reactivestreams.Publisher
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.server.reactive.AbstractServerHttpRequest
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.adapter.DefaultServerWebExchange
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver
import org.springframework.web.server.session.DefaultWebSessionManager
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream

/**
 * Hardening tests for [HttpRelay], [RelayLifecycle], [RelayHttpClients], and [RelayGuard]:
 * - Bounded DELETE body enforcement (413 for Content-Length > 256 KiB and chunked > 256 KiB, upstream untouched).
 * - Discarded `ResponseEntity` and discarded `ServerResponse` (wrapped by `RelayGuard`) cancel/release upstream bodies.
 * - Restartable [RelayLifecycle] (`stop() -> start() -> relay`) and unstoppable [RelayLifecycle.NONE].
 * - [RelayHttpClients]: no redirect following (302 relayed, target uncalled), raw gzip pass-through with real
 *   [ReactorResourceFactory], and sub-ms connectTimeout clamping.
 * - Duplicate `Wow-*` header refusal (except `Wow-Scope`).
 */
class RelayHardeningTest {
    @Test
    fun `over-limit DELETE returns 413 for fixed-length and real chunked bodies and leaves server healthy`() {
        val upstreamHits = AtomicInteger(0)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            upstreamHits.incrementAndGet()
            exchange.use {
                it.requestBody.readAllBytes()
                it.sendResponseHeaders(200, -1)
            }
        }
        upstream.start()
        try {
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { server ->
                val over = ByteArray(HttpRelay.MAX_DELETE_BODY_BYTES + 1) { 'x'.code.toByte() }
                val httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                val fixedRes = httpClient.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-1"))
                        .method("DELETE", HttpRequest.BodyPublishers.ofByteArray(over))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                fixedRes.statusCode().assert().isEqualTo(413)
                fixedRes.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("")
                    .assert().contains(MediaType.APPLICATION_PROBLEM_JSON_VALUE)

                val realChunkedRes = httpClient.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-chunked"))
                        .method("DELETE", HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(over) })
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                realChunkedRes.statusCode().assert().isEqualTo(413)
                realChunkedRes.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("")
                    .assert().contains(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                upstreamHits.get().assert().isZero()

                val followUp = httpClient.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-ok")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                followUp.statusCode().assert().isEqualTo(200)
                upstreamHits.get().assert().isEqualTo(1)
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun `DELETE body join releases Netty buffers exactly once on over-limit and timeout`() {
        val factory = NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT)
        val noUpstream = WebClient.builder()
            .exchangeFunction { Mono.just(ClientResponse.create(HttpStatus.OK).build()) }
            .build()

        val over1 = factory.allocateBuffer(150 * 1024).apply { write(ByteArray(150 * 1024)) }
        val over2 = factory.allocateBuffer(150 * 1024).apply { write(ByteArray(150 * 1024)) }
        over1.nativeBuffer.retain()
        over2.nativeBuffer.retain()
        try {
            val relay = HttpRelay(
                webClient = noUpstream,
                timeout = RelayTimeout.Total(Duration.ofSeconds(5)),
                forwardsHeader = { true },
                mapFailure = { _, _ -> RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, "fail") },
            )
            val req = stubRequest(
                HttpMethod.DELETE,
                "/view-store/view/over-ref",
                HttpHeaders().apply { set(HttpHeaders.TRANSFER_ENCODING, "chunked") },
                Flux.just<DataBuffer>(over1, over2),
            )
            relay.forward(req, URI.create("http://up.test/over"), "over").block(Duration.ofSeconds(2))!!
                .statusCode().value().assert().isEqualTo(413)
            over1.nativeBuffer.refCnt().assert().isEqualTo(1)
            over2.nativeBuffer.refCnt().assert().isEqualTo(1)
        } finally {
            over1.nativeBuffer.release()
            over2.nativeBuffer.release()
        }

        val timedOut = factory.allocateBuffer(16).apply { write("partial".toByteArray()) }
        timedOut.nativeBuffer.retain()
        try {
            val relay = HttpRelay(
                webClient = noUpstream,
                timeout = RelayTimeout.Total(Duration.ofMillis(120)),
                forwardsHeader = { true },
                mapFailure = { _, _ -> RelayProblems.respondStatus(HttpStatus.GATEWAY_TIMEOUT, "timeout") },
            )
            val req = stubRequest(
                HttpMethod.DELETE,
                "/view-store/view/timeout-ref",
                HttpHeaders().apply { set(HttpHeaders.TRANSFER_ENCODING, "chunked") },
                Flux.concat(Mono.just<DataBuffer>(timedOut), Flux.never()),
            )
            relay.forward(req, URI.create("http://up.test/timeout"), "timeout").block(Duration.ofSeconds(2))!!
                .statusCode().value().assert().isEqualTo(504)
            timedOut.nativeBuffer.refCnt().assert().isEqualTo(1)
        } finally {
            timedOut.nativeBuffer.release()
        }
    }

    @Test
    fun `DELETE body join releases Netty buffer exactly once on lifecycle stop`() {
        val factory = NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT)
        val noUpstream = WebClient.builder()
            .exchangeFunction { Mono.just(ClientResponse.create(HttpStatus.OK).build()) }
            .build()
        val stopping = factory.allocateBuffer(16).apply { write("partial".toByteArray()) }
        stopping.nativeBuffer.retain()
        val lifecycle = RelayLifecycle().apply { start() }
        val emitted = CountDownLatch(1)
        val done = CountDownLatch(1)
        val result = AtomicReference<ServerResponse>()
        val relay = HttpRelay(
            webClient = noUpstream,
            timeout = RelayTimeout.PerRead(Duration.ofSeconds(10)),
            forwardsHeader = { true },
            mapFailure = { _, _ -> RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, "stopped") },
            stopped = lifecycle.stopped,
        )
        val req = stubRequest(
            HttpMethod.DELETE,
            "/view-store/view/stop-ref",
            HttpHeaders().apply { set(HttpHeaders.TRANSFER_ENCODING, "chunked") },
            Flux.concat(Mono.just<DataBuffer>(stopping).doOnNext { emitted.countDown() }, Flux.never()),
        )
        val disposable = relay.forward(req, URI.create("http://up.test/stop"), "stop")
            .doOnNext(result::set)
            .doFinally { done.countDown() }
            .subscribe()
        try {
            emitted.await(2, TimeUnit.SECONDS).assert().isTrue()
            lifecycle.stop()
            done.await(2, TimeUnit.SECONDS).assert().isTrue()
            result.get()!!.statusCode().value().assert().isEqualTo(502)
            stopping.nativeBuffer.refCnt().assert().isEqualTo(1)
        } finally {
            disposable.dispose()
            stopping.nativeBuffer.release()
        }
    }

    @Test
    fun `stalled DELETE body times out within relay deadline, releases chunk, and does not call upstream`() {
        val upstreamHits = AtomicInteger(0)
        val seenFailure = AtomicReference<Throwable>()
        val webClient = WebClient.builder()
            .exchangeFunction {
                upstreamHits.incrementAndGet()
                Mono.just(ClientResponse.create(HttpStatus.OK).build())
            }
            .build()
        val relay = HttpRelay(
            webClient = webClient,
            timeout = RelayTimeout.Total(Duration.ofMillis(150)),
            forwardsHeader = { true },
            mapFailure = { _, failure ->
                seenFailure.set(failure)
                val status = if (HttpRelay.isTimeout(failure)) HttpStatus.GATEWAY_TIMEOUT else HttpStatus.BAD_GATEWAY
                RelayProblems.respondStatus(status, "failed")
            },
        )
        val chunk = NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT)
            .allocateBuffer(16)
            .apply { write("partial".toByteArray()) }
        chunk.nativeBuffer.refCnt().assert().isEqualTo(1)
        val stalledBody = Flux.concat(Mono.just<DataBuffer>(chunk), Flux.never())
        val req = stubRequest(
            HttpMethod.DELETE,
            "/view-store/view/stalled",
            HttpHeaders().apply { set(HttpHeaders.TRANSFER_ENCODING, "chunked") },
            stalledBody,
        )

        val response = relay.forward(req, URI.create("http://up.test/view-store/view/stalled"), "stalled")
            .block(Duration.ofSeconds(2))!!
        response.statusCode().value().assert().isEqualTo(504)
        HttpRelay.isTimeout(seenFailure.get()!!).assert().isTrue()
        chunk.nativeBuffer.refCnt().assert().isZero()
        upstreamHits.get().assert().isZero()
    }

    @Test
    fun `RelayLifecycle stop during DELETE body join aborts promptly, releases chunk, and does not call upstream`() {
        val upstreamHits = AtomicInteger(0)
        val seenFailure = AtomicReference<Throwable>()
        val lifecycle = RelayLifecycle().apply { start() }
        val webClient = WebClient.builder()
            .exchangeFunction {
                upstreamHits.incrementAndGet()
                Mono.just(ClientResponse.create(HttpStatus.OK).build())
            }
            .build()
        val relay = HttpRelay(
            webClient = webClient,
            timeout = RelayTimeout.PerRead(Duration.ofSeconds(10)),
            forwardsHeader = { true },
            mapFailure = { _, failure ->
                seenFailure.set(failure)
                RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, "stopped")
            },
            stopped = lifecycle.stopped,
        )
        val emitted = CountDownLatch(1)
        val chunk = NettyDataBufferFactory(UnpooledByteBufAllocator.DEFAULT)
            .allocateBuffer(16)
            .apply { write("partial".toByteArray()) }
        chunk.nativeBuffer.refCnt().assert().isEqualTo(1)
        val stalledBody = Flux.concat(
            Mono.just<DataBuffer>(chunk).doOnNext { emitted.countDown() },
            Flux.never(),
        )
        val req = stubRequest(
            HttpMethod.DELETE,
            "/view-store/view/stopping",
            HttpHeaders().apply { set(HttpHeaders.TRANSFER_ENCODING, "chunked") },
            stalledBody,
        )

        val result = AtomicReference<ServerResponse>()
        val done = CountDownLatch(1)
        val disposable = relay.forward(req, URI.create("http://up.test/view-store/view/stopping"), "stopping")
            .doOnNext(result::set)
            .doFinally { done.countDown() }
            .subscribe()
        try {
            emitted.await(2, TimeUnit.SECONDS).assert().isTrue()
            lifecycle.stop()
            done.await(2, TimeUnit.SECONDS).assert().isTrue()
            result.get()!!.statusCode().value().assert().isEqualTo(502)
            seenFailure.get().assert().isInstanceOf(IOException::class.java)
            chunk.nativeBuffer.refCnt().assert().isZero()
            upstreamHits.get().assert().isZero()
        } finally {
            disposable.dispose()
        }
    }

    @Test
    fun `discarded ResponseEntity and discarded ServerResponse cancel upstream Flux`() {
        val entityCancelled = AtomicBoolean(false)
        val entityBody = Flux.never<DataBuffer>().doOnCancel { entityCancelled.set(true) }
        HttpRelay.cancelDiscardedEntity(ResponseEntity.ok(entityBody))
        entityCancelled.get().assert().isTrue()

        val responseCancelled = AtomicBoolean(false)
        val stream = Flux.never<DataBuffer>().doOnCancel { responseCancelled.set(true) }
        val webClient = WebClient.builder()
            .exchangeFunction {
                Mono.just(
                    ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(stream)
                        .build(),
                )
            }
            .build()
        val relay = HttpRelay(
            webClient = webClient,
            timeout = RelayTimeout.PerRead(Duration.ofSeconds(5)),
            forwardsHeader = { true },
            mapFailure = { _, _ -> RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, "fail") },
        )
        val req = stubRequest(HttpMethod.GET, "/view-store/stream", HttpHeaders.EMPTY)
        val guard = RelayGuard()
        guard.filter(req) {
            relay.forward(it, URI.create("http://up.test/s"), "s")
                .map(RelayGuard::wrapSecurityHeaders)
                .filter { false }
        }.block(Duration.ofSeconds(5))
        responseCancelled.get().assert().isTrue()
    }

    @Test
    fun `RelayLifecycle is restartable after stop and RelayLifecycle NONE is unstoppable`() {
        RelayLifecycle.NONE.stop()
        RelayLifecycle.NONE.isRunning.assert().isFalse()
        assertThrows<IllegalStateException> { RelayLifecycle.NONE.stopped.block(Duration.ofMillis(50)) }

        val lifecycle = RelayLifecycle()
        lifecycle.start()
        lifecycle.stop()
        lifecycle.start()
        lifecycle.isRunning.assert().isTrue()

        val webClient = WebClient.builder()
            .exchangeFunction { Mono.just(ClientResponse.create(HttpStatus.OK).body("ok").build()) }
            .build()
        val relay = HttpRelay(
            webClient = webClient,
            timeout = RelayTimeout.PerRead(Duration.ofSeconds(5)),
            forwardsHeader = { true },
            mapFailure = { _, _ -> RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, "fail") },
            stopped = lifecycle.stopped,
        )
        val req = stubRequest(HttpMethod.GET, "/view-store/ok", HttpHeaders.EMPTY)
        relay.forward(req, URI.create("http://up.test/ok"), "ok").block(Duration.ofSeconds(5))!!
            .statusCode().value().assert().isEqualTo(200)
    }

    @Test
    fun `RelayHttpClients preserves raw gzip bytes and Content-Length with a real ReactorResourceFactory`() {
        val rawText = """{"compressed":true,"payload":"${"z".repeat(500)}"}"""
        val gzipped = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(rawText.toByteArray()) }
        }.toByteArray()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/view-store/gzip") { ex ->
                ex.use {
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.responseHeaders.add(HttpHeaders.CONTENT_ENCODING, "gzip")
                    it.sendResponseHeaders(200, gzipped.size.toLong())
                    it.responseBody.write(gzipped)
                }
            }
            start()
        }
        val factory = ReactorResourceFactory().apply {
            isUseGlobalResources = false
            afterPropertiesSet()
        }
        try {
            val client = RelayHttpClients.webClient(
                connectTimeout = Duration.ofSeconds(5),
                responseTimeout = Duration.ofSeconds(5),
                resourceFactory = factory,
            )
            val entity = client.get()
                .uri("http://127.0.0.1:${upstream.address.port}/view-store/gzip")
                .header(HttpHeaders.ACCEPT_ENCODING, "gzip")
                .retrieve()
                .toEntity(ByteArray::class.java)
                .block(Duration.ofSeconds(5))!!
            entity.headers.getFirst(HttpHeaders.CONTENT_ENCODING).assert().isEqualTo("gzip")
            entity.headers.contentLength.assert().isEqualTo(gzipped.size.toLong())
            entity.body!!.contentEquals(gzipped).assert().isTrue()
        } finally {
            factory.destroy()
            upstream.stop(0)
        }
    }

    @Test
    fun `RelayHttpClients rejects non-positive connectTimeout and clamps sub-millisecond and oversized durations`() {
        assertThrows<IllegalArgumentException> {
            RelayHttpClients.connectTimeoutMillis(Duration.ZERO)
        }
        assertThrows<IllegalArgumentException> {
            RelayHttpClients.connectTimeoutMillis(Duration.ofMillis(-1))
        }
        assertThrows<IllegalArgumentException> {
            RelayHttpClients.connector(connectTimeout = Duration.ZERO)
        }
        RelayHttpClients.connectTimeoutMillis(Duration.ofNanos(500)).assert().isEqualTo(1)
        RelayHttpClients.connectTimeoutMillis(Duration.ofMillis(1)).assert().isEqualTo(1)
        RelayHttpClients.connectTimeoutMillis(Duration.ofSeconds(5)).assert().isEqualTo(5_000)
        RelayHttpClients.connectTimeoutMillis(Duration.ofMillis(Int.MAX_VALUE.toLong() + 1L))
            .assert().isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun `view-store relay returns 302 verbatim without following Location to another server`() {
        val secondHits = AtomicInteger(0)
        val second = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                secondHits.incrementAndGet()
                ex.use { it.sendResponseHeaders(200, -1) }
            }
            start()
        }
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/view-store/redirect") { ex ->
                ex.use {
                    it.responseHeaders.add(HttpHeaders.LOCATION, "http://127.0.0.1:${second.address.port}/target")
                    it.sendResponseHeaders(302, -1)
                }
            }
            start()
        }
        try {
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { server ->
                val httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                val res = httpClient.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/redirect")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                res.statusCode().assert().isEqualTo(302)
                secondHits.get().assert().isZero()
            }
        } finally {
            upstream.stop(0)
            second.stop(0)
        }
    }

    @Test
    fun `RelayGuard rejects duplicate non-scope Wow headers and allows duplicate Wow-Scope`() {
        val guard = RelayGuard()
        val ok = { _: ServerRequest -> ServerResponse.ok().build() }

        val dupReqId = stubRequest(
            HttpMethod.GET,
            "/view-store/v-1",
            HttpHeaders().apply {
                add("Wow-Request-Id", "r-1")
                add("Wow-Request-Id", "r-2")
            },
        )
        guard.filter(dupReqId, ok).block()!!.statusCode().value().assert().isEqualTo(400)

        val dupScope = stubRequest(
            HttpMethod.GET,
            "/view-store/v-1",
            HttpHeaders().apply {
                add("Wow-Scope", "a=1")
                add("Wow-Scope", "b=2")
            },
        )
        guard.filter(dupScope, ok).block()!!.statusCode().value().assert().isEqualTo(200)
    }

    @Test
    fun `RelayHeaders copyRequest strips Forwarded and all X-Forwarded-* headers while preserving allowed headers`() {
        val source = HttpHeaders().apply {
            add("Forwarded", "for=198.51.100.1;proto=https")
            add("X-Forwarded-For", "198.51.100.1")
            add("X-Forwarded-Host", "spoofed.example")
            add("X-Forwarded-Proto", "https")
            add("X-Forwarded-Port", "8443")
            add("X-Forwarded-Prefix", "/spoof")
            add("x-forwarded-custom", "spoofed")
            add("X-Trace", "keep-me")
        }
        val target = HttpHeaders()
        me.ahoo.wow.platform.console.relay.RelayHeaders.copyRequest(source, target) { true }
        target.getFirst("X-Trace").assert().isEqualTo("keep-me")
        listOf(
            "Forwarded",
            "X-Forwarded-For",
            "X-Forwarded-Host",
            "X-Forwarded-Proto",
            "X-Forwarded-Port",
            "X-Forwarded-Prefix",
            "x-forwarded-custom",
        ).forEach { name ->
            target.getFirst(name).assert().describedAs(name).isNull()
        }
    }

    private fun stubRequest(
        method: HttpMethod,
        path: String,
        headers: HttpHeaders,
        body: Flux<DataBuffer> = Flux.empty(),
    ): ServerRequest {
        val exchange = DefaultServerWebExchange(
            object : AbstractServerHttpRequest(method, URI.create("http://localhost$path"), null, headers) {
                override fun getBody() = body
                override fun initCookies() = LinkedMultiValueMap<String, HttpCookie>()
                override fun initSslInfo() = null
                override fun <T : Any> getNativeRequest(): T = throw UnsupportedOperationException()
            },
            object : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
                override fun <T : Any> getNativeResponse(): T = throw UnsupportedOperationException()
                override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = Flux.from(body).then()
                override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
                    Flux.from(body).concatMap { Flux.from(it) }.then()

                override fun applyStatusCode() = Unit
                override fun applyHeaders() = Unit
                override fun applyCookies() = Unit
            },
            DefaultWebSessionManager(),
            ServerCodecConfigurer.create(),
            AcceptHeaderLocaleContextResolver(),
        )
        return ServerRequest.create(exchange, HandlerStrategies.withDefaults().messageReaders())
    }
}
