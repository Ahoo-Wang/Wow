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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.platform.console.relay.HttpRelay
import me.ahoo.wow.platform.console.relay.RelayGuard
import me.ahoo.wow.platform.console.relay.RelayHeaders
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.platform.console.relay.RelayPaths
import me.ahoo.wow.platform.console.relay.RelayProblems
import me.ahoo.wow.platform.console.relay.RelayTimeout
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.springframework.context.SmartLifecycle
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.server.reactive.AbstractServerHttpRequest
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.result.view.ViewResolver
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.adapter.DefaultServerWebExchange
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver
import org.springframework.web.server.session.DefaultWebSessionManager
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies [RelayLifecycle] phase and shutdown stream abortion, [HttpRelay] DELETE body handling (no chunked empty
 * DELETE; declared DELETE bodies forwarded within the 256 KiB limit), response header preservation (`Content-Length`,
 * `Wow-Request-Id`), and [RelayGuard] deterministic precedence.
 */
class RelayLifecycleAndStreamingTest {
    @Test
    fun `RelayLifecycle phase stops after Spring Boot web server and aborts open streams with error`() {
        val lifecycle = RelayLifecycle()
        (lifecycle.phase < SmartLifecycle.DEFAULT_PHASE - 2048).assert().isTrue()
        lifecycle.isRunning.assert().isFalse()
        lifecycle.start()
        lifecycle.isRunning.assert().isTrue()

        val chunkSink = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
        val upstreamCancelled = AtomicBoolean(false)
        val firstChunk = DefaultDataBufferFactory.sharedInstance.wrap("data: 1\n\n".toByteArray())
        chunkSink.tryEmitNext(firstChunk)

        val webClient = WebClient.builder()
            .exchangeFunction {
                Mono.just(
                    ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(chunkSink.asFlux().doOnCancel { upstreamCancelled.set(true) })
                        .build(),
                )
            }
            .build()

        val relay = HttpRelay(
            webClient = webClient,
            timeout = RelayTimeout.PerRead(Duration.ofSeconds(10)),
            forwardsHeader = { true },
            mapFailure = { _, _ -> RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, "failed") },
            stopped = lifecycle.stopped,
        )
        val req = stubRequest("/stream")
        val response = relay.forward(req, URI.create("http://upstream.test/stream"), "test")
            .block(Duration.ofSeconds(5))!!

        val failure = AtomicReference<Throwable>()
        val completedCleanly = AtomicBoolean(false)
        val terminated = CountDownLatch(1)
        val exchange = stubExchange("/stream", HttpHeaders.EMPTY)
        val disposable = response.writeTo(exchange, WRITE_CONTEXT)
            .doOnSuccess { completedCleanly.set(true) }
            .doOnError { failure.set(it) }
            .doFinally { terminated.countDown() }
            .subscribe()

        try {
            lifecycle.stop()
            lifecycle.isRunning.assert().isFalse()
            terminated.await(5, TimeUnit.SECONDS).assert().isTrue()
            completedCleanly.get().assert().isFalse()
            failure.get().assert().isInstanceOf(IOException::class.java)
            upstreamCancelled.get().assert().isTrue()
        } finally {
            disposable.dispose()
        }
    }

    @Test
    fun `empty DELETE is not chunked while DELETE with declared body within limit is forwarded and responses keep Content-Length`() {
        val seenTransferEncoding = AtomicReference<String?>()
        val seenBody = AtomicReference<String>()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            exchange.use {
                seenTransferEncoding.set(it.requestHeaders.getFirst(HttpHeaders.TRANSFER_ENCODING))
                seenBody.set(it.requestBody.readAllBytes().decodeToString())
                val reply = """{"deleted":true}""".toByteArray()
                it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                it.responseHeaders.add("Wow-Request-Id", "req-del-1")
                it.sendResponseHeaders(200, reply.size.toLong())
                it.responseBody.write(reply)
            }
        }
        upstream.start()
        try {
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { server ->
                val client = HttpClient.newHttpClient()

                val emptyDel = client.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-1"))
                        .DELETE()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                emptyDel.statusCode().assert().isEqualTo(200)
                seenTransferEncoding.get().assert().isNull()
                seenBody.get().assert().isEmpty()
                emptyDel.headers().firstValue("wow-request-id").orElse(null).assert().isEqualTo("req-del-1")
                emptyDel.headers().firstValue("content-length").orElse(null)
                    .assert().isEqualTo("""{"deleted":true}""".length.toString())

                val bodyDel = client.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-2"))
                        .method("DELETE", HttpRequest.BodyPublishers.ofString("""{"reason":"cleanup"}"""))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                bodyDel.statusCode().assert().isEqualTo(200)
                seenBody.get().assert().isEqualTo("""{"reason":"cleanup"}""")
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun `RelayGuard enforces internal over unknown header precedence and refuses Connection-nominated Wow headers`() {
        val guard = RelayGuard("Invalid test path.")
        val okHandler = { _: ServerRequest -> ServerResponse.ok().build() }

        val req1 = stubRequest("/view-store/v-1", "Wow-Unknown" to "x", "wow-call" to "y")
        guard.filter(req1, okHandler).block()!!.statusCode().value().assert().isEqualTo(403)

        val req2 = stubRequest("/view-store/v-1", HttpHeaders.CONNECTION to "wow-wiat", "Wow-Wiat" to "x")
        guard.filter(req2, okHandler).block()!!.statusCode().value().assert().isEqualTo(400)

        val req3 = stubRequest("/view-store/v-1", HttpHeaders.CONNECTION to "wow-service", "wow-service" to "svc")
        guard.filter(req3, okHandler).block()!!.statusCode().value().assert().isEqualTo(403)

        // Default RelayGuard constructor, wrapped headers() view, and idempotent wrapping.
        val wrapped = RelayGuard().filter(stubRequest("/view-store/v-1"), okHandler).block()!!
        wrapped.headers().getFirst("X-Content-Type-Options").assert().isEqualTo("nosniff")
        wrapped.headers().getFirst("X-Frame-Options").assert().isEqualTo("DENY")
        RelayGuard.wrapSecurityHeaders(wrapped).assert().isSameAs(wrapped)

        // RelayHeaders default stripSet and RelayPaths edge cases.
        RelayHeaders.isHopByHop("Connection", emptySet()).assert().isTrue()
        RelayHeaders.isHopByHop("Proxy-Custom", emptySet()).assert().isTrue()
        RelayHeaders.isHopByHop("X-Kept", emptySet()).assert().isFalse()
        RelayPaths.isUnsafe(null).assert().isTrue()
        RelayPaths.isUnsafe("").assert().isTrue()
        RelayPaths.isUnsafe("relative").assert().isTrue()
        listOf("%2", "%zz", "%2z", "a\\b", "a;b").forEach { RelayPaths.isUnsafeSegment(it).assert().isTrue() }
        RelayPaths.target(URI.create("http://h:8080/sub"), "/view-store", "q=1")
            .assert().isEqualTo(URI.create("http://h:8080/sub/view-store?q=1"))
        RelayPaths.target(URI.create("http://h:8080/sub"), "/view-store/%2e%2e/x", null).assert().isNull()

        // ViewStoreRelay direct invalid path refusal.
        val badDirect = ViewStoreRelay("http://view-store.internal:8086", WebClient.create())
            .forward(stubRequest("/other/path"))
            .block(Duration.ofSeconds(5))!!
        badDirect.statusCode().value().assert().isEqualTo(400)
    }

    private fun stubRequest(path: String, vararg headers: Pair<String, String>): ServerRequest {
        val httpHeaders = HttpHeaders().apply { headers.forEach { (k, v) -> add(k, v) } }
        return ServerRequest.create(stubExchange(path, httpHeaders), HandlerStrategies.withDefaults().messageReaders())
    }

    private fun stubExchange(path: String, headers: HttpHeaders): ServerWebExchange = DefaultServerWebExchange(
        object : AbstractServerHttpRequest(HttpMethod.GET, URI.create("http://localhost$path"), null, headers) {
            override fun getBody() = Flux.empty<DataBuffer>()
            override fun initCookies() = LinkedMultiValueMap<String, HttpCookie>()
            override fun initSslInfo() = null
            override fun <T : Any> getNativeRequest(): T = throw UnsupportedOperationException()
        },
        object : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
            override fun <T : Any> getNativeResponse(): T = throw UnsupportedOperationException()
            override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> =
                Flux.from(body).then()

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

    private companion object {
        val WRITE_CONTEXT = object : ServerResponse.Context {
            override fun messageWriters() = HandlerStrategies.withDefaults().messageWriters()
            override fun viewResolvers(): List<ViewResolver> = emptyList()
        }
    }
}
