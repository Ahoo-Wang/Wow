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

import io.netty.channel.ConnectTimeoutException
import io.netty.handler.timeout.ReadTimeoutException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.platform.console.relay.HttpRelay
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.platform.console.relay.RelayProblems
import me.ahoo.wow.platform.console.relay.RelayTimeout
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.reactivestreams.Publisher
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
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.adapter.DefaultServerWebExchange
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver
import org.springframework.web.server.session.DefaultWebSessionManager
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.channel.AbortedException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Unknown-outcome and connection-reset retry semantics for [HttpRelay] and [RelayHttpClients]:
 * - Sent mutating requests that time out, disconnect, or abort on shutdown report an unknown outcome
 *   (`503 wow.command.unknown` with `Retry-After` when `Wow-Request-Id` was forwarded; `502` with "outcome unknown"
 *   detail and no retry advice otherwise).
 * - `Wow-Request-Id` takes precedence over path so a command named `query` still reports `wow.command.unknown`, while
 *   `POST .../query` without an ID falls through to read failure mapping.
 * - Proven-unsent failures (refused connection, unknown host, Reactor Netty closed-before-send `AbortedException`, and
 *   failures while reading a `DELETE` body) are never reported as unknown.
 * - [RelayHttpClients] disables Reactor Netty's automatic retry, so [HttpRelay] alone decides: it resends `GET`/`HEAD`
 *   once on a connection reset within the same deadline and never resends `POST`/`DELETE`.
 */
class RelayUnknownOutcomeTest {
    private val writes = listOf(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)

    /** What the relay last handed to [mapFailure]. */
    private val mapped = AtomicReference<Throwable?>()

    private val mapFailure = { _: String, failure: Throwable ->
        mapped.set(failure)
        RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, READ_FAILED)
    }

    /** An upstream that answers each request as [answer] says of its number, from 1, and counts them. */
    private class Upstream(private val answer: (Int) -> Mono<ClientResponse>) {
        val hits = AtomicInteger()
        val client: WebClient = WebClient.builder().exchangeFunction { answer(hits.incrementAndGet()) }.build()
    }

    private fun failing(failure: Throwable) = Upstream { Mono.error(failure) }

    private fun relayTo(
        upstream: Upstream,
        timeout: RelayTimeout = RelayTimeout.Total(Duration.ofSeconds(2)),
        stopped: Mono<Void> = Mono.never(),
        forwardsHeader: (String) -> Boolean = { true },
    ) = HttpRelay(upstream.client, timeout, forwardsHeader, mapFailure, stopped)

    private fun ok(body: String? = null): Mono<ClientResponse> {
        val response = ClientResponse.create(HttpStatus.OK)
        return Mono.just(
            if (body == null) {
                response.build()
            } else {
                response.header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(body).build()
            },
        )
    }

    /** As the web client hands on what its connector fails with: the cause, one level down. */
    private fun wrapped(failure: Throwable) =
        WebClientRequestException(failure, HttpMethod.POST, URI.create("http://upstream$VIEW"), HttpHeaders())

    private fun assertUnknownCommand(answer: CapturedResponse, label: String) {
        answer.status.assert().describedAs(label).isEqualTo(503)
        answer.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().describedAs(label).isEqualTo("1")
        answer.json["code"].asString().assert().describedAs(label).isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        answer.json["retry"].asString().assert().describedAs(label).isEqualTo("same-request")
        answer.body.assert().describedAs(label).doesNotContain(REQUEST_ID)
    }

    private fun assertUnknownWrite(answer: CapturedResponse, label: String) {
        answer.status.assert().describedAs(label).isEqualTo(502)
        answer.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().describedAs(label).isNull()
        answer.json["type"].asString().assert().describedAs(label).isEqualTo("about:blank")
        answer.json["detail"].asString().assert().describedAs(label).contains("unknown").contains("no retry is safe")
        answer.json.has("code").assert().describedAs(label).isFalse()
        // Said, not left out: a client takes a 5xx without the member for one the same request may get past.
        answer.json["retry"].asString().assert().describedAs(label).isEqualTo("none")
    }

    private fun assertReadFailed(answer: CapturedResponse, label: String) {
        answer.status.assert().describedAs(label).isEqualTo(502)
        answer.json["detail"].asString().assert().describedAs(label).isEqualTo(READ_FAILED)
    }

    @Test
    fun `a write that was sent and not answered is unknown, and is sent once, whatever ended it`() {
        val lost = listOf(
            IOException("Connection reset by peer"),
            IOException("Broken pipe"),
            AbortedException("Connection reset by peer"),
            IOException("Connection prematurely closed BEFORE response"),
            ReadTimeoutException.INSTANCE,
        )
        for (method in writes) {
            for (failure in lost + lost.map(::wrapped)) {
                val label = "$method, $failure"
                val withId = failing(failure)
                assertUnknownCommand(relayTo(withId).answer(method, requestId = REQUEST_ID), label)
                withId.hits.get().assert().describedAs(label).isEqualTo(1)

                val withoutId = failing(failure)
                assertUnknownWrite(relayTo(withoutId).answer(method), label)
                withoutId.hits.get().assert().describedAs(label).isEqualTo(1)
            }
        }
        mapped.get().assert().isNull()
    }

    @Test
    fun `a write the relay gave up after sending it, past its timeout or as it stopped, is unknown`() {
        for (method in writes) {
            val hanging = Upstream { Mono.never() }
            val timed = relayTo(hanging, RelayTimeout.Total(Duration.ofMillis(60)))
            assertUnknownCommand(timed.answer(method, requestId = REQUEST_ID), "$method timed out")
            assertUnknownWrite(timed.answer(method), "$method timed out")
            val perRead = relayTo(hanging, RelayTimeout.PerRead(Duration.ofMillis(60)))
            assertUnknownCommand(perRead.answer(method, requestId = REQUEST_ID), "$method timed out per read")

            val lifecycle = RelayLifecycle().apply { start() }
            val stopping = relayTo(hanging, stopped = lifecycle.stopped)
            lifecycle.stop()
            assertUnknownCommand(stopping.answer(method, requestId = REQUEST_ID), "$method stopped")
            assertUnknownWrite(stopping.answer(method), "$method stopped")
            hanging.hits.get().assert().describedAs("$method").isEqualTo(5)
        }
    }

    @Test
    fun `a DELETE whose declared body was read and sent is unknown too`() {
        val upstream = failing(IOException("Connection reset by peer"))
        val relay = relayTo(upstream)
        fun body(): Flux<DataBuffer> =
            Flux.just(DefaultDataBufferFactory.sharedInstance.wrap("""{"reason":"cleanup"}""".toByteArray()))
        assertUnknownCommand(
            relay.answer(HttpMethod.DELETE, requestId = REQUEST_ID, chunked = true, body = body()),
            "with an id",
        )
        assertUnknownWrite(relay.answer(HttpMethod.DELETE, chunked = true, body = body()), "without an id")
        upstream.hits.get().assert().isEqualTo(2)
    }

    @Test
    fun `request ID takes precedence over query path while POST query without ID maps as a read failure`() {
        val upstream = failing(IOException("Connection reset by peer"))
        val relay = relayTo(upstream)
        listOf("/view-store/agg/query", "/view-store/agg/query/").forEach { path ->
            assertUnknownCommand(relay.answer(HttpMethod.POST, path, REQUEST_ID), "a command at $path")
            listOf(null, " ").forEach { blank ->
                assertReadFailed(relay.answer(HttpMethod.POST, path, blank), "a query at $path, id [$blank]")
            }
        }
        upstream.hits.get().assert().describedAs("A POST is sent once, a query's too.").isEqualTo(6)
        // A query is a POST, at a route whose last segment alone says so.
        assertUnknownWrite(relay.answer(HttpMethod.PUT, "/view-store/agg/query"), "PUT")
        assertUnknownWrite(relay.answer(HttpMethod.POST, "/view-store/query/v-1"), "a segment before the last")
        // The id counts only when it reached the upstream.
        val dropping = relayTo(upstream) { !it.equals(WowHeaders.REQUEST_ID, ignoreCase = true) }
        assertUnknownWrite(dropping.answer(HttpMethod.POST, VIEW, REQUEST_ID), "an id that is not forwarded")
    }

    @Test
    fun `reset GET and HEAD are retried once and answer what the second attempt does`() {
        listOf("Connection reset by peer", "Connection reset", "Broken pipe").forEach { message ->
            listOf(IOException(message), wrapped(IOException(message))).forEach { failure ->
                val get = Upstream { if (it == 1) Mono.error(failure) else ok("""{"ok":true}""") }
                val answered = relayTo(get).answer(HttpMethod.GET)
                answered.status.assert().describedAs(message).isEqualTo(200)
                answered.body.assert().describedAs(message).isEqualTo("""{"ok":true}""")
                get.hits.get().assert().describedAs(message).isEqualTo(2)

                val head = Upstream { if (it == 1) Mono.error(failure) else ok() }
                relayTo(head).answer(HttpMethod.HEAD).status.assert().describedAs(message).isEqualTo(200)
                head.hits.get().assert().describedAs(message).isEqualTo(2)
            }
        }
    }

    @Test
    fun `a read fails as mapped when it is reset twice, and is not retried for any other failure or method`() {
        listOf(HttpMethod.GET, HttpMethod.HEAD).forEach { method ->
            val resetTwice = failing(IOException("Connection reset by peer"))
            // A request id makes no read a command.
            val answer = relayTo(resetTwice).answer(method, requestId = REQUEST_ID)
            answer.status.assert().describedAs("$method").isEqualTo(502)
            mapped.getAndSet(null).assert().describedAs("$method").isInstanceOf(IOException::class.java)
            resetTwice.hits.get().assert().describedAs("$method").isEqualTo(2)

            listOf(
                ConnectException("Connection refused"),
                ConnectException(),
                AbortedException.beforeSend(),
                IOException("Connection prematurely closed BEFORE response"),
                ReadTimeoutException.INSTANCE,
            ).forEach { failure ->
                val upstream = failing(failure)
                relayTo(upstream).answer(method).status.assert().describedAs("$method, $failure").isEqualTo(502)
                upstream.hits.get().assert().describedAs("$method, $failure").isEqualTo(1)
            }
        }
        val options = failing(IOException("Connection reset by peer"))
        assertReadFailed(relayTo(options).answer(HttpMethod.OPTIONS), "OPTIONS")
        options.hits.get().assert().isEqualTo(1)
    }

    @Test
    fun `a retried read stays within the deadline of the first attempt`() {
        val deadline = Duration.ofMillis(1_000)
        val upstream = Upstream { attempt ->
            // The reset comes late, and the second attempt never ends: a deadline of its own would end at 1.7 seconds.
            if (attempt == 1) {
                Mono.delay(Duration.ofMillis(700)).then(Mono.error(IOException("Connection reset by peer")))
            } else {
                Mono.never()
            }
        }
        val started = System.nanoTime()
        assertReadFailed(relayTo(upstream, RelayTimeout.Total(deadline)).answer(HttpMethod.GET), "GET")
        val took = Duration.ofNanos(System.nanoTime() - started)
        upstream.hits.get().assert().isEqualTo(2)
        HttpRelay.isTimeout(mapped.get()!!).assert().isTrue()
        took.assert().isLessThan(Duration.ofMillis(1_600))
    }

    @Test
    fun `a fatal JVM error behind a reset is thrown, not retried`() {
        val upstream = failing(IOException("Connection reset by peer", OutOfMemoryError("relay-oom")))
        assertThrows<OutOfMemoryError> { relayTo(upstream).answer(HttpMethod.GET) }
        upstream.hits.get().assert().isEqualTo(1)
    }

    @Test
    fun `proven unsent failures are not reported as unknown`() {
        val unsent = listOf(
            ConnectException("Connection refused"),
            NoRouteToHostException("No route to host"),
            UnknownHostException("upstream.invalid"),
            ConnectTimeoutException("connection timed out after 5000 ms"),
            AbortedException.beforeSend(),
        )
        for (failure in unsent + unsent.map(::wrapped)) {
            for (method in writes) {
                listOf(REQUEST_ID, null).forEach { requestId ->
                    val answer = relayTo(failing(failure)).answer(method, requestId = requestId)
                    assertReadFailed(answer, "$method, id $requestId, $failure")
                }
            }
        }
    }

    @Test
    fun `an abort that says reset is retried for a read alone, and only Reactor Netty's own words say it was unsent`() {
        val reset = AbortedException("Connection reset by peer")
        for (failure in listOf(reset, wrapped(reset))) {
            for (method in listOf(HttpMethod.GET, HttpMethod.HEAD)) {
                val upstream = Upstream { if (it == 1) Mono.error(failure) else ok() }
                relayTo(upstream).answer(method).status.assert().describedAs("$method, $failure").isEqualTo(200)
                upstream.hits.get().assert().describedAs("$method, $failure").isEqualTo(2)
            }
        }
        // It starts as the message of an abort before the send does, and says that a part was sent.
        val partial = AbortedException("Connection has been closed BEFORE send operation, after partial write")
        for (failure in listOf(reset, partial).flatMap { listOf(it, wrapped(it)) }) {
            for (method in listOf(HttpMethod.POST, HttpMethod.DELETE)) {
                val upstream = failing(failure)
                assertUnknownCommand(relayTo(upstream).answer(method, requestId = REQUEST_ID), "$method, $failure")
                assertUnknownWrite(relayTo(upstream).answer(method), "$method, $failure")
                upstream.hits.get().assert().describedAs("$method, $failure: each is sent once").isEqualTo(2)
            }
        }
        mapped.get().assert().isNull()
    }

    @Test
    fun `a DELETE whose body the relay could not read was never sent, and is not reported as unknown`() {
        val upstream = Upstream { ok() }
        val stalled = relayTo(upstream, RelayTimeout.Total(Duration.ofMillis(60)))
            .answer(HttpMethod.DELETE, requestId = REQUEST_ID, chunked = true, body = Flux.never())
        assertReadFailed(stalled, "stalled")
        HttpRelay.isTimeout(mapped.get()!!).assert().isTrue()

        val lifecycle = RelayLifecycle().apply { start() }
        val stopping = relayTo(upstream, stopped = lifecycle.stopped)
        lifecycle.stop()
        assertReadFailed(
            stopping.answer(HttpMethod.DELETE, requestId = REQUEST_ID, chunked = true, body = Flux.never()),
            "stopped",
        )
        assertReadFailed(
            relayTo(upstream).answer(
                HttpMethod.DELETE,
                requestId = REQUEST_ID,
                chunked = true,
                body = Flux.error(IOException("Connection reset by peer")),
            ),
            "the client's own connection reset",
        )
        upstream.hits.get().assert().isZero()
    }

    @Test
    fun `RelayHttpClients disables Reactor Netty automatic retry`() {
        val connector = RelayHttpClients.connector()
        val field = connector.javaClass.getDeclaredField("httpClient").apply { isAccessible = true }
        val httpClient = field.get(connector) as reactor.netty.http.client.HttpClient
        httpClient.configuration().isRetryDisabled.assert().isTrue()
    }

    /** Takes each request's head, then resets the first [resets] connections and answers the ones after them. */
    private class ResettingUpstream(private val resets: Int) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val taken = AtomicInteger()
        val base: URI = URI.create("http://127.0.0.1:${server.localPort}")
        private val serving = thread(isDaemon = true, name = "resetting-upstream") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching { serve(socket) }
            }
        }

        private fun serve(socket: Socket) = socket.use {
            val head = it.getInputStream().bufferedReader(Charsets.ISO_8859_1).lineSequence()
            head.takeWhile(String::isNotEmpty).count()
            if (taken.incrementAndGet() <= resets) {
                // Closed without a linger, the connection is reset.
                it.setSoLinger(true, 0)
            } else {
                val answer = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                it.getOutputStream().run {
                    write(answer.toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
            }
        }

        override fun close() {
            server.close()
            serving.join(5_000)
        }
    }

    @Test
    fun `a connection an upstream resets is retried for a GET and not for a POST, over the relay's own client`() {
        val relay = HttpRelay(
            webClient = RelayHttpClients.webClient(),
            timeout = RelayTimeout.Total(Duration.ofSeconds(5)),
            forwardsHeader = { true },
            mapFailure = mapFailure,
        )
        ResettingUpstream(resets = 1).use { upstream ->
            val answer = relay.answer(HttpMethod.GET, base = upstream.base)
            answer.status.assert().isEqualTo(200)
            answer.body.assert().isEqualTo("ok")
            upstream.taken.get().assert().isEqualTo(2)
        }
        ResettingUpstream(resets = 1).use { upstream ->
            assertUnknownCommand(relay.answer(HttpMethod.POST, requestId = REQUEST_ID, base = upstream.base), "POST")
            upstream.taken.get().assert().isEqualTo(1)
        }
    }

    private class CapturedResponse(
        val status: Int,
        val headers: HttpHeaders,
        val body: String,
    ) {
        val json by lazy { WowJson.mapper.readTree(body) }
    }

    /** What this relay answers a request of [method] to [path], sent on to the same path under [base]. */
    private fun HttpRelay.answer(
        method: HttpMethod,
        path: String = VIEW,
        requestId: String? = null,
        chunked: Boolean = false,
        body: Flux<DataBuffer> = Flux.empty(),
        base: URI = URI.create("http://upstream"),
    ): CapturedResponse {
        val headers = HttpHeaders().apply {
            requestId?.let { set(WowHeaders.REQUEST_ID, it) }
            if (chunked) set(HttpHeaders.TRANSFER_ENCODING, "chunked")
        }
        return runRelay(this, stubRequest(method, path, headers, body), base.resolve(path))
    }

    private fun runRelay(relay: HttpRelay, request: ServerRequest, targetUri: URI): CapturedResponse {
        val response = relay.forward(request, targetUri, targetUri.path).block(Duration.ofSeconds(10))!!
        val out = ByteArrayOutputStream()
        val capturedHeaders = HttpHeaders()
        val exchange = DefaultServerWebExchange(
            request.exchange().request,
            object : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
                override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> =
                    Flux.from(body).doOnNext { buf ->
                        val bytes = ByteArray(buf.readableByteCount())
                        buf.read(bytes)
                        out.write(bytes)
                    }.then()

                override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
                    Flux.from(body).concatMap { writeWithInternal(it) }.then()

                override fun applyStatusCode() = Unit
                override fun applyHeaders() {
                    capturedHeaders.putAll(headers)
                }

                override fun applyCookies() = Unit
                override fun <T : Any> getNativeResponse(): T = throw UnsupportedOperationException()
            },
            DefaultWebSessionManager(),
            ServerCodecConfigurer.create(),
            AcceptHeaderLocaleContextResolver(),
        )
        val context = object : ServerResponse.Context {
            override fun messageWriters() = HandlerStrategies.withDefaults().messageWriters()
            override fun viewResolvers() = emptyList<org.springframework.web.reactive.result.view.ViewResolver>()
        }
        response.writeTo(exchange, context).block(Duration.ofSeconds(5))
        return CapturedResponse(
            status = response.statusCode().value(),
            headers = HttpHeaders(response.headers()).apply { putAll(capturedHeaders) },
            body = out.toString(Charsets.UTF_8),
        )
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
                override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = Flux.from(body).then()
                override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
                    Flux.from(body).concatMap { Flux.from(it) }.then()

                override fun applyStatusCode() = Unit
                override fun applyHeaders() = Unit
                override fun applyCookies() = Unit
                override fun <T : Any> getNativeResponse(): T = throw UnsupportedOperationException()
            },
            DefaultWebSessionManager(),
            ServerCodecConfigurer.create(),
            AcceptHeaderLocaleContextResolver(),
        )
        return ServerRequest.create(exchange, HandlerStrategies.withDefaults().messageReaders())
    }

    private companion object {
        const val VIEW = "/view-store/view/v-1"
        const val REQUEST_ID = "req-secret-42"
        const val READ_FAILED = "upstream read failed"
    }
}
