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

package me.ahoo.wow.http.internal

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.Authenticator
import java.net.CookieHandler
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BoundedHttpExchangeTest {
    @Test
    fun `sendBytes reads exact limit and rejects oversized responses without hanging close`(): Unit = runBlocking {
        val exactBody = "0123456789abcdef".toByteArray()
        val oversizedBody = ByteArray(128 * 1024) { 'a'.code.toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/exact") { exchange ->
                exchange.sendResponseHeaders(200, exactBody.size.toLong())
                exchange.responseBody.use { it.write(exactBody) }
            }
            createContext("/oversized") { exchange ->
                exchange.sendResponseHeaders(200, oversizedBody.size.toLong())
                runCatching { exchange.responseBody.use { it.write(oversizedBody) } }
            }
            start()
        }
        val client = HttpClient.newHttpClient()
        try {
            val exactReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/exact"))
                .GET().build()
            val ok = BoundedHttpExchange.sendBytes(client, exactReq, 5.seconds, exactBody.size) { "timeout" }
            ok.statusCode().assert().isEqualTo(200)
            ok.body().assert().isEqualTo(exactBody)

            val overReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/oversized"))
                .GET().build()
            assertThrownBy<IOException> {
                runBlocking { BoundedHttpExchange.sendBytes(client, overReq, 5.seconds, 1024) { "timeout" } }
            }.message().contains("1024-byte limit")

            assertClosesPromptly { client.close() }
        } finally {
            client.shutdownNow()
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `sendString truncates oversized responses and sendDiscarding caps discarded bytes without hanging close`(): Unit =
        runBlocking {
            val hugeBody = "x".repeat(128 * 1024).toByteArray()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/small") { exchange ->
                    val small = "hello".toByteArray()
                    exchange.sendResponseHeaders(200, small.size.toLong())
                    exchange.responseBody.use { it.write(small) }
                }
                createContext("/huge") { exchange ->
                    exchange.sendResponseHeaders(200, hugeBody.size.toLong())
                    runCatching { exchange.responseBody.use { it.write(hugeBody) } }
                }
                createContext("/truncated") { exchange ->
                    exchange.sendResponseHeaders(200, 1024)
                    exchange.responseBody.close()
                }
                start()
            }
            val client = HttpClient.newHttpClient()
            try {
                val smallReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/small"))
                    .GET().build()
                val smallText = BoundedHttpExchange.sendString(client, smallReq, 5.seconds, 64) { "timeout" }
                smallText.statusCode().assert().isEqualTo(200)
                smallText.body().assert().isEqualTo("hello")
                BoundedHttpExchange.sendDiscarding(client, smallReq, 5.seconds, 64) { "timeout" }
                    .statusCode().assert().isEqualTo(200)

                val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/huge"))
                    .GET().build()
                val text = BoundedHttpExchange.sendString(client, request, 5.seconds, 64) { "timeout" }
                text.statusCode().assert().isEqualTo(200)
                text.body().assert().isEqualTo("x".repeat(64))

                val discarded = BoundedHttpExchange.sendDiscarding(client, request, 5.seconds, 64) { "timeout" }
                discarded.statusCode().assert().isEqualTo(200)

                // A server that drops the connection mid-body surfaces the stream IOException cleanly via onError.
                val truncatedReq = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:${server.address.port}/truncated"),
                ).GET().build()
                assertThrownBy<IOException> {
                    runBlocking { BoundedHttpExchange.sendString(client, truncatedReq, 5.seconds, 64) { "timeout" } }
                }

                assertClosesPromptly { client.close() }
            } finally {
                client.shutdownNow()
                client.close()
                server.stop(0)
            }
        }

    @Test
    fun `stalled response bodies time out or cancel cleanly across all three handlers`(): Unit = runBlocking {
        StallingLoopback().use { server ->
            val request = HttpRequest.newBuilder(server.uri).GET().build()

            // Timeout on sendBytes, sendString, sendDiscarding each cancels the exchange so close() returns promptly.
            listOf<suspend (HttpClient) -> Unit>(
                { c -> BoundedHttpExchange.sendBytes(c, request, 150.milliseconds, 1024) { "bytes-timeout" } },
                { c -> BoundedHttpExchange.sendString(c, request, 150.milliseconds, 1024) { "string-timeout" } },
                { c -> BoundedHttpExchange.sendDiscarding(c, request, 150.milliseconds, 1024) { "discard-timeout" } },
            ).forEach { call ->
                val client = HttpClient.newHttpClient()
                try {
                    assertThrownBy<HttpTimeoutException> { runBlocking { call(client) } }
                    assertClosesPromptly { client.close() }
                } finally {
                    client.shutdownNow()
                    client.close()
                }
            }

            // Coroutine cancellation releases the stalled exchange immediately.
            val client = HttpClient.newHttpClient()
            try {
                server.resetStalled()
                val job = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    BoundedHttpExchange.sendBytes(client, request, 30.seconds, 1024) { "cancelled" }
                }
                server.awaitStalled()
                job.cancelAndJoin()
                job.isCancelled.assert().isTrue()
                assertClosesPromptly { client.close() }
            } finally {
                client.shutdownNow()
                client.close()
            }
        }
    }

    @Test
    fun `non-positive timeout and negative maxBytes fail immediately without starting an exchange`(): Unit =
        runBlocking {
            val started = AtomicInteger(0)
            val client = StubHttpClient { _, _ ->
                started.incrementAndGet()
                CompletableFuture()
            }
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:9090/test")).GET().build()

            assertThrownBy<HttpTimeoutException> {
                runBlocking { BoundedHttpExchange.sendBytes(client, request, 0.milliseconds, 64) { "zero-timeout" } }
            }.message().isEqualTo("zero-timeout")
            assertThrownBy<IllegalArgumentException> {
                runBlocking { BoundedHttpExchange.sendBytes(client, request, 1.seconds, -1) { "neg" } }
            }
            assertThrownBy<IllegalArgumentException> {
                runBlocking { BoundedHttpExchange.sendString(client, request, 1.seconds, -1) { "neg" } }
            }
            assertThrownBy<IllegalArgumentException> {
                runBlocking { BoundedHttpExchange.sendDiscarding(client, request, 1.seconds, -1) { "neg" } }
            }
            started.get().assert().isEqualTo(0)
        }

    @Test
    fun `replacing a subscriber cancels the previous one and late subscribers after abort cancel immediately`(): Unit =
        runBlocking {
            val firstSub = RecordingSubscription()
            val secondSub = RecordingSubscription()
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:9090/test")).GET().build()
            val replacingClient = StubHttpClient { req, handler ->
                val first = handler.apply(OK_RESPONSE_INFO)
                first.onSubscribe(firstSub)
                val second = handler.apply(OK_RESPONSE_INFO)
                firstSub.cancels.get().assert().isEqualTo(1)
                // Late chunks after cancel are ignored and re-cancel the subscription.
                first.onNext(listOf(ByteBuffer.wrap("stale".toByteArray())))
                firstSub.cancels.get().assert().isEqualTo(2)
                first.body.toCompletableFuture().isCancelled.assert().isTrue()

                second.onSubscribe(secondSub)
                // Empty buffers are skipped cleanly.
                second.onNext(listOf(ByteBuffer.allocate(0), ByteBuffer.wrap("ok".toByteArray())))
                second.onComplete()
                CompletableFuture.completedFuture(stubResponse(req, 200, second.body.toCompletableFuture().join()))
            }
            val result = BoundedHttpExchange.sendBytes(replacingClient, request, 5.seconds, 16) { "timeout" }
            String(result.body()).assert().isEqualTo("ok")
            secondSub.requests.get().assert().isEqualTo(2)
            secondSub.cancels.get().assert().isEqualTo(0)

            // Empty buffers are skipped cleanly by sendString and sendDiscarding as well.
            val emptyChunkClient = StubHttpClient { req, handler ->
                val sub = handler.apply(OK_RESPONSE_INFO)
                val recording = RecordingSubscription()
                sub.onSubscribe(recording)
                sub.onNext(listOf(ByteBuffer.allocate(0), ByteBuffer.wrap("hi".toByteArray())))
                sub.onComplete()
                CompletableFuture.completedFuture(stubResponse(req, 200, sub.body.toCompletableFuture().join()))
            }
            BoundedHttpExchange.sendString(emptyChunkClient, request, 5.seconds, 16) { "timeout" }
                .body().assert().isEqualTo("hi")
            BoundedHttpExchange.sendDiscarding(emptyChunkClient, request, 5.seconds, 16) { "timeout" }
                .statusCode().assert().isEqualTo(200)

            // Late handler invocation after timeout cancels immediately on onSubscribe.
            val captured = AtomicReference<HttpResponse.BodyHandler<*>>()
            val pending = CompletableFuture<HttpResponse<Any>>()
            val stallingClient = StubHttpClient { _, handler ->
                captured.set(handler)
                pending
            }
            assertThrownBy<HttpTimeoutException> {
                runBlocking { BoundedHttpExchange.sendDiscarding(stallingClient, request, 50.milliseconds, 16) { "t" } }
            }
            pending.isCancelled.assert().isTrue()

            val late = captured.get()!!.apply(OK_RESPONSE_INFO)
            late.onNext(listOf(ByteBuffer.wrap("late".toByteArray())))
            val lateSub = RecordingSubscription()
            late.onSubscribe(lateSub)
            lateSub.cancels.get().assert().isEqualTo(1)
            lateSub.requests.get().assert().isEqualTo(0)
            late.body.toCompletableFuture().isCancelled.assert().isTrue()
        }

    private fun assertClosesPromptly(close: () -> Unit) {
        val closed = AtomicBoolean(false)
        val closer = thread(isDaemon = true, name = "bounded-http-close-check") {
            close()
            closed.set(true)
        }
        closer.join(5_000)
        closed.get().assert().describedAs("HttpClient.close() returned within 5s").isTrue()
    }

    private class StallingLoopback : AutoCloseable {
        private val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val stalled = AtomicReference(CountDownLatch(1))
        val uri: URI = URI.create("http://127.0.0.1:${server.localPort}/stalled")
        private val thread = thread(isDaemon = true, name = "bounded-http-stalling") {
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
                            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 128\r\n\r\n"
                                .toByteArray(Charsets.US_ASCII),
                        )
                        write('x'.code)
                        flush()
                    }
                    stalled.get().countDown()
                }
            }
        }

        fun resetStalled() {
            stalled.set(CountDownLatch(1))
        }

        fun awaitStalled() {
            stalled.get().await(5, TimeUnit.SECONDS).assert().isTrue()
        }

        override fun close() {
            sockets.forEach { runCatching { it.close() } }
            runCatching { server.close() }
            thread.join(5_000)
        }
    }

    private class RecordingSubscription : Flow.Subscription {
        val requests = AtomicInteger(0)
        val cancels = AtomicInteger(0)

        override fun request(n: Long) {
            requests.incrementAndGet()
        }

        override fun cancel() {
            cancels.incrementAndGet()
        }
    }

    private class StubHttpClient(
        private val onSendAsync: (
            HttpRequest,
            HttpResponse.BodyHandler<*>,
        ) -> CompletableFuture<out HttpResponse<*>>,
    ) : HttpClient() {
        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()
        override fun connectTimeout(): Optional<java.time.Duration> = Optional.empty()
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
        ): CompletableFuture<HttpResponse<T>> =
            onSendAsync(request, responseBodyHandler) as CompletableFuture<HttpResponse<T>>

        override fun <T : Any?> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = throw UnsupportedOperationException()
    }

    private fun <T> stubResponse(request: HttpRequest, code: Int, body: T): HttpResponse<T> =
        object : HttpResponse<T> {
            override fun statusCode(): Int = code
            override fun request(): HttpRequest = request
            override fun previousResponse(): Optional<HttpResponse<T>> = Optional.empty()
            override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
            override fun body(): T = body
            override fun sslSession(): Optional<SSLSession> = Optional.empty()
            override fun uri(): URI = request.uri()
            override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
        }

    private companion object {
        val OK_RESPONSE_INFO: HttpResponse.ResponseInfo = object : HttpResponse.ResponseInfo {
            override fun statusCode(): Int = 200
            override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
            override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
        }
    }
}
