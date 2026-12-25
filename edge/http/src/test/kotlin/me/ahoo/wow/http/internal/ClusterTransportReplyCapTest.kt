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

import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpResponseStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.runtime.cluster.ClusterChannelException
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.ParkedNotification
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import reactor.core.Exceptions
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.http.HttpProtocol
import reactor.netty.http.server.HttpServer
import java.net.InetAddress
import java.net.ServerSocket
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the fixed 16 MiB reply cap, malformed Content-Length handling, connection reuse, and fatal JVM error
 * propagation on both [ReactorNettyClusterTransport] and [JdkClusterTransport].
 */
class ClusterTransportReplyCapTest {
    @Test
    fun `default cap constant is fixed at 16 MiB and non-positive caps are rejected`() {
        HttpClusterChannel.MAX_REPLY_BYTES.assert().isEqualTo(16 * 1024 * 1024)
        ClusterTransport.MAX_REPLY_BYTES.assert().isEqualTo(16 * 1024 * 1024)
        assertThrownBy<IllegalArgumentException> {
            ReactorNettyClusterTransport(2.seconds, 30.seconds, maxReplyBytes = 0)
        }
        assertThrownBy<IllegalArgumentException> {
            JdkClusterTransport(InternalHttp.client(), maxReplyBytes = 0)
        }
    }

    @Test
    fun `pooled Reactor Netty transport aborts oversized Content-Length 16 MiB reply as unknown and recovers pool`():
        Unit = runBlocking {
        val okReply = ClusterCodec.encode(ForwardReply(result = committed("c-after-cl")))
        val requestIndex = AtomicInteger()
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { rawServer ->
            val serverJob = async(Dispatchers.IO) {
                repeat(2) {
                    rawServer.accept().use { socket ->
                        socket.soTimeout = 5_000
                        socket.getInputStream().read(ByteArray(2048))
                        if (requestIndex.getAndIncrement() == 0) {
                            val headers = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${HttpClusterChannel.MAX_REPLY_BYTES + 1}\r\n\r\n"
                            socket.getOutputStream().write(headers.toByteArray(Charsets.US_ASCII))
                            socket.getOutputStream().flush()
                            runCatching { socket.getInputStream().read() }
                        } else {
                            val headers = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${okReply.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            socket.getOutputStream().write(headers.toByteArray(Charsets.US_ASCII))
                            socket.getOutputStream().write(okReply)
                            socket.getOutputStream().flush()
                        }
                    }
                }
            }
            val address = "127.0.0.1:${rawServer.localPort}"
            HttpClusterChannel.pooled(maxConnections = 1, streams = 1).use { channel ->
                val failure = failsWith<ClusterChannelException> {
                    channel.forward(address, forwardCommand("c-cl-netty"))
                }
                failure.unsent.assert().isFalse()
                failure.message.assert().contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")

                channel.forward(address, forwardCommand("c-after-cl"))
                    .result!!.commandId.assert().isEqualTo("c-after-cl")
            }
            serverJob.await()
        }
    }

    @Test
    fun `pooled Reactor Netty transport aborts chunked 16 MiB reply as unknown, recovers pool, and reuses keep-alive`():
        Unit = runBlocking {
        val oversized = AtomicBoolean(true)
        val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
        val totalChunks = (HttpClusterChannel.MAX_REPLY_BYTES / chunk.size) + 64
        val okReply = ClusterCodec.encode(ForwardReply(result = committed("c-after-netty")))
        val acceptedConnections = AtomicInteger()
        val server = HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .protocol(HttpProtocol.HTTP11)
            .doOnChannelInit { _, _, _ -> acceptedConnections.incrementAndGet() }
            .handle { req, res ->
                if (oversized.get()) {
                    res.status(HttpResponseStatus.OK)
                        .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                        .send(Flux.range(0, totalChunks).map { Unpooled.wrappedBuffer(chunk) })
                        .then()
                } else {
                    req.receive().then(
                        res.status(HttpResponseStatus.OK)
                            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                            .header(HttpHeaderNames.CONTENT_LENGTH, okReply.size.toString())
                            .send(Mono.fromSupplier { Unpooled.wrappedBuffer(okReply) })
                            .then(),
                    )
                }
            }
            .bindNow()
        try {
            val address = "127.0.0.1:${server.port()}"
            HttpClusterChannel.pooled(maxConnections = 1, streams = 1).use { channel ->
                val failure = failsWith<ClusterChannelException> {
                    channel.forward(address, forwardCommand("c-stream-netty"))
                }
                failure.unsent.assert().isFalse()
                failure.message.assert().contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")

                oversized.set(false)
                channel.forward(address, forwardCommand("c-after-netty"))
                    .result!!.commandId.assert().isEqualTo("c-after-netty")
                val beforeReuse = acceptedConnections.get()
                channel.forward(address, forwardCommand("c-reused"))
                    .result!!.commandId.assert().isEqualTo("c-after-netty")
                acceptedConnections.get().assert().isEqualTo(beforeReuse)
            }
        } finally {
            server.disposeNow()
        }
    }

    @Test
    fun `JDK HttpClient transport aborts oversized Content-Length and streamed 16 MiB replies on h2c and HTTP11`():
        Unit = runBlocking {
        val mode = AtomicInteger(0) // 0 = Content-Length > 16 MiB, 1 = streamed > 16 MiB, 2 = normal reply
        val chunk = ByteArray(64 * 1024) { 'b'.code.toByte() }
        val totalChunks = (HttpClusterChannel.MAX_REPLY_BYTES / chunk.size) + 64
        val okReply = ClusterCodec.encode(ForwardReply(result = committed("c-after-jdk")))
        val server = startJdkCapServer(mode, chunk, totalChunks, okReply)
        try {
            val address = "127.0.0.1:${server.port()}"
            val clients = listOf(
                "h2c" to InternalHttp.client(),
                "http11" to HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
            )
            for ((label, client) in clients) {
                val channel = HttpClusterChannel(client, streams = 1)
                channel.connect(address)

                mode.set(0)
                failsWith<ClusterChannelException> {
                    channel.forward(address, forwardCommand("c-cl-$label"))
                }.let { failure ->
                    failure.unsent.assert().describedAs("$label cl").isFalse()
                    failure.message.assert().describedAs("$label cl")
                        .contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")
                }

                mode.set(1)
                failsWith<ClusterChannelException> {
                    channel.forward(address, forwardCommand("c-stream-$label"))
                }.let { failure ->
                    failure.unsent.assert().describedAs("$label stream").isFalse()
                    failure.message.assert().describedAs("$label stream")
                        .contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")
                }

                mode.set(2)
                channel.forward(address, forwardCommand("c-after-$label"))
                    .result!!.commandId.assert().describedAs("$label recover").isEqualTo("c-after-jdk")
            }
        } finally {
            server.disposeNow()
        }
    }

    @Test
    fun `exact cap boundary succeeds and cap plus one byte fails as unknown on both transports`(): Unit = runBlocking {
        val replyBytes = ClusterCodec.encode(ForwardReply(result = committed("c-exact")))
        val exactCap = replyBytes.size
        val overByOne = replyBytes + ' '.code.toByte()
        val sendOver = AtomicBoolean(false)
        val server = startBoundaryServer(replyBytes, overByOne, sendOver)
        try {
            val address = "127.0.0.1:${server.port()}"
            val notification = ParkedNotification(
                subscription = SubscriptionId(TEST_CONTEXT, "OrderSaga.onOrderPlaced"),
                ref = ref("o-1"),
                partition = 0,
            )
            val transports = listOf(
                "netty" to ReactorNettyClusterTransport(2.seconds, 30.seconds, maxConnections = 2, maxReplyBytes = exactCap),
                "jdk" to JdkClusterTransport(InternalHttp.client(), maxReplyBytes = exactCap),
            )
            for ((name, transport) in transports) {
                channelOf(transport).use { channel ->
                    sendOver.set(false)
                    channel.forward(address, forwardCommand("c-exact"))
                        .result!!.commandId.assert().describedAs("$name exact").isEqualTo("c-exact")

                    sendOver.set(true)
                    failsWith<ClusterChannelException> {
                        channel.forward(address, forwardCommand("c-over"))
                    }.let { failure ->
                        failure.unsent.assert().describedAs("$name over").isFalse()
                        failure.message.assert().describedAs("$name over").contains("$exactCap-byte limit")
                    }

                    failsWith<ClusterChannelException> {
                        channel.notifyParked(address, notification)
                    }.unsent.assert().describedAs("$name parked over").isFalse()
                }
            }
        } finally {
            server.disposeNow()
        }
    }

    @Test
    fun `malformed, negative, and over-Long Content-Length headers fail as unknown ClusterChannelException`(): Unit =
        runBlocking {
            val badLengths = listOf("not-a-number", "-5", "99999999999999999999999999")
            val index = AtomicInteger()
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { rawServer ->
                val serverJob = async(Dispatchers.IO) {
                    repeat(badLengths.size * 2) {
                        rawServer.accept().use { socket ->
                            socket.soTimeout = 5_000
                            socket.getInputStream().read(ByteArray(2048))
                            val cl = badLengths[index.getAndIncrement() % badLengths.size]
                            val raw = "HTTP/1.1 200 OK\r\nContent-Length: $cl\r\nConnection: close\r\n\r\n{}"
                            socket.getOutputStream().write(raw.toByteArray(Charsets.US_ASCII))
                            socket.getOutputStream().flush()
                        }
                    }
                }
                val address = "127.0.0.1:${rawServer.localPort}"
                HttpClusterChannel.pooled(maxConnections = 1, streams = 1).use { netty ->
                    repeat(badLengths.size) {
                        failsWith<ClusterChannelException> {
                            netty.forward(address, forwardCommand("c-bad-cl-netty-$it"))
                        }.unsent.assert().isFalse()
                    }
                }
                val jdkHttp1 = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                val jdk = HttpClusterChannel(jdkHttp1, streams = 1)
                repeat(badLengths.size) {
                    failsWith<ClusterChannelException> {
                        jdk.forward(address, forwardCommand("c-bad-cl-jdk-$it"))
                    }.unsent.assert().isFalse()
                }
                serverJob.await()
            }
        }

    @Test
    fun `fatal VirtualMachineErrors escape unwrapped while StackOverflowError is not treated as fatal`(): Unit =
        runBlocking {
            val direct = OutOfMemoryError("direct-oom")
            assertThrownBy<OutOfMemoryError> { rethrowIfFatal(direct) }.isSameAs(direct)
            val wrappedCompletion = CompletionException(OutOfMemoryError("completion-oom"))
            assertThrownBy<OutOfMemoryError> { rethrowIfFatal(wrappedCompletion) }
                .message().isEqualTo("completion-oom")
            val wrappedReactive = Exceptions.propagate(java.io.IOException(OutOfMemoryError("reactive-oom")))
            assertThrownBy<OutOfMemoryError> { rethrowIfFatal(wrappedReactive) }
                .message().isEqualTo("reactive-oom")
            val suppressed = java.io.IOException("outer").apply {
                addSuppressed(OutOfMemoryError("suppressed-oom"))
            }
            assertThrownBy<OutOfMemoryError> { rethrowIfFatal(suppressed) }
                .message().isEqualTo("suppressed-oom")
            rethrowIfFatal(StackOverflowError("non-fatal-soe"))

            // ReactorNettyClusterTransport.post rethrows VirtualMachineError from clock/upstream unwrapped.
            val endpoints = PeerEndpoints("127.0.0.1:19090")
            ReactorNettyClusterTransport(2.seconds, 30.seconds, maxConnections = 1).use { netty ->
                assertThrownBy<OutOfMemoryError> {
                    runBlocking {
                        netty.post(
                            action = "Forwarding",
                            address = "127.0.0.1:19090",
                            endpoints = endpoints,
                            path = InternalHttp.FORWARD_PATH,
                            body = ByteArray(0),
                            deadline = Long.MAX_VALUE,
                            grace = 2.seconds,
                            service = null,
                            clock = { throw OutOfMemoryError("netty-post-oom") },
                            onDisconnect = {},
                            release = {},
                        )
                    }
                }.message().isEqualTo("netty-post-oom")
            }

            // JdkClusterTransport.open and post rethrow VirtualMachineError unwrapped.
            val failingJdk = throwingJdkClient(OutOfMemoryError("jdk-oom"))
            val jdk = JdkClusterTransport(failingJdk)
            assertThrownBy<OutOfMemoryError> { jdk.open(endpoints, 2.seconds) }
                .message().isEqualTo("jdk-oom")
            assertThrownBy<OutOfMemoryError> {
                runBlocking {
                    jdk.post(
                        action = "Forwarding",
                        address = "127.0.0.1:19090",
                        endpoints = endpoints,
                        path = InternalHttp.FORWARD_PATH,
                        body = ByteArray(0),
                        deadline = Long.MAX_VALUE,
                        grace = 2.seconds,
                        service = null,
                        clock = System::currentTimeMillis,
                        onDisconnect = {},
                        release = {},
                    )
                }
            }.message().isEqualTo("jdk-oom")
        }

    @Test
    fun `subscribers handle empty chunks and post-overflow callbacks cleanly`() {
        val read = reactor.netty.ByteBufFlux.fromInbound(
            Flux.just(Unpooled.EMPTY_BUFFER, Unpooled.wrappedBuffer("ok".toByteArray())),
        ).readBoundedBytes(8, ::ReplyTooLargeException).block()!!
        String(read).assert().isEqualTo("ok")

        val sub = object : Flow.Subscription {
            var cancelled = 0
            override fun request(n: Long) = Unit
            override fun cancel() {
                cancelled++
            }
        }
        val rejectOverflow = AtomicReference<ReplyTooLargeException?>()
        val rejecting = boundedReplyHandler(4, rejectOverflow).apply(responseInfo("10"))
        rejecting.onNext(listOf(ByteBuffer.wrap(byteArrayOf(1))))
        rejecting.onComplete()
        rejecting.onError(RuntimeException("ignored"))
        rejectOverflow.get().assert().isNotNull()

        val boundedOverflow = AtomicReference<ReplyTooLargeException?>()
        val bounded = boundedReplyHandler(2, boundedOverflow).apply(responseInfo(null))
        bounded.onSubscribe(sub)
        bounded.onNext(listOf(ByteBuffer.allocate(0), ByteBuffer.wrap(byteArrayOf(1, 2, 3))))
        bounded.onNext(listOf(ByteBuffer.wrap(byteArrayOf(4))))
        bounded.onComplete()
        bounded.onError(RuntimeException("ignored"))
        sub.cancelled.assert().isEqualTo(2)
        boundedOverflow.get().assert().isNotNull()
    }

    @Test
    fun `non-fatal CompletionException and RuntimeException map to unknown ClusterChannelException`(): Unit =
        runBlocking {
            val endpoints = PeerEndpoints("127.0.0.1:19090")
            ReactorNettyClusterTransport(2.seconds, 30.seconds, maxConnections = 1).use { netty ->
                failsWith<ClusterChannelException> {
                    netty.post(
                        action = "Forwarding",
                        address = "127.0.0.1:19090",
                        endpoints = endpoints,
                        path = InternalHttp.FORWARD_PATH,
                        body = ByteArray(0),
                        deadline = Long.MAX_VALUE,
                        grace = 2.seconds,
                        service = null,
                        clock = { throw CompletionException(IllegalStateException("wrapped")) },
                        onDisconnect = {},
                        release = {},
                    )
                }.unsent.assert().isFalse()
            }
            val jdk = JdkClusterTransport(throwingJdkClient(NumberFormatException("bad-cl")))
            failsWith<ClusterChannelException> {
                jdk.post(
                    action = "Forwarding",
                    address = "127.0.0.1:19090",
                    endpoints = endpoints,
                    path = InternalHttp.FORWARD_PATH,
                    body = ByteArray(0),
                    deadline = Long.MAX_VALUE,
                    grace = 2.seconds,
                    service = null,
                    clock = System::currentTimeMillis,
                    onDisconnect = {},
                    release = {},
                )
            }.unsent.assert().isFalse()
        }

    @Test
    fun `async connect propagates wrapped and direct VirtualMachineErrors unwrapped`(): Unit = runBlocking {
        val ioWrapped = failingAsyncJdkClient(java.io.IOException(OutOfMemoryError("async-io-oom")))
        assertThrownBy<OutOfMemoryError> {
            runBlocking { HttpClusterChannel(ioWrapped).connect("127.0.0.1:19090") }
        }.message().isEqualTo("async-io-oom")

        val directOom = failingAsyncJdkClient(OutOfMemoryError("async-direct-oom"))
        assertThrownBy<OutOfMemoryError> {
            runBlocking { HttpClusterChannel(directOom).connect("127.0.0.1:19090") }
        }.message().isEqualTo("async-direct-oom")
    }

    private fun failingAsyncJdkClient(failure: Throwable): HttpClient = object : HttpClient() {
        override fun cookieHandler() = java.util.Optional.empty<java.net.CookieHandler>()
        override fun connectTimeout() = java.util.Optional.empty<java.time.Duration>()
        override fun followRedirects() = Redirect.NEVER
        override fun proxy() = java.util.Optional.empty<java.net.ProxySelector>()
        override fun sslContext() = javax.net.ssl.SSLContext.getDefault()
        override fun sslParameters() = javax.net.ssl.SSLParameters()
        override fun authenticator() = java.util.Optional.empty<java.net.Authenticator>()
        override fun version() = Version.HTTP_2
        override fun executor() = java.util.Optional.empty<java.util.concurrent.Executor>()
        override fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> =
            throw failure

        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> = CompletableFuture.failedFuture(failure)

        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
            pushHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = CompletableFuture.failedFuture(failure)
    }

    private fun responseInfo(contentLength: String?): HttpResponse.ResponseInfo = object : HttpResponse.ResponseInfo {
        override fun statusCode(): Int = 200
        override fun headers(): HttpHeaders = HttpHeaders.of(
            contentLength?.let { mapOf("content-length" to listOf(it)) }.orEmpty(),
            { _, _ -> true },
        )

        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_2
    }

    private fun throwingJdkClient(error: Throwable): HttpClient = object : HttpClient() {
        override fun cookieHandler() = java.util.Optional.empty<java.net.CookieHandler>()
        override fun connectTimeout() = java.util.Optional.empty<java.time.Duration>()
        override fun followRedirects() = Redirect.NEVER
        override fun proxy() = java.util.Optional.empty<java.net.ProxySelector>()
        override fun sslContext() = javax.net.ssl.SSLContext.getDefault()
        override fun sslParameters() = javax.net.ssl.SSLParameters()
        override fun authenticator() = java.util.Optional.empty<java.net.Authenticator>()
        override fun version() = Version.HTTP_2
        override fun executor() = java.util.Optional.empty<java.util.concurrent.Executor>()
        override fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> = throw error
        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> = throw error

        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
            pushHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = throw error
    }

    private fun startJdkCapServer(mode: AtomicInteger, chunk: ByteArray, totalChunks: Int, okReply: ByteArray) =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .protocol(HttpProtocol.HTTP11, HttpProtocol.H2C)
            .httpRequestDecoder { it.h2cMaxContentLength(InternalHttp.MAX_UPGRADE_BODY) }
            .handle { req, res ->
                if (req.method().name() == "HEAD") {
                    res.status(HttpResponseStatus.OK).send().then()
                } else {
                    when (mode.get()) {
                        0 -> res.status(HttpResponseStatus.OK)
                            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                            .header(HttpHeaderNames.CONTENT_LENGTH, (HttpClusterChannel.MAX_REPLY_BYTES + 1).toString())
                            .sendHeaders()
                            .then(Mono.never())

                        1 -> res.status(HttpResponseStatus.OK)
                            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                            .send(Flux.range(0, totalChunks).map { Unpooled.wrappedBuffer(chunk) })
                            .then()

                        else -> res.status(HttpResponseStatus.OK)
                            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                            .header(HttpHeaderNames.CONTENT_LENGTH, okReply.size.toString())
                            .send(Mono.fromSupplier { Unpooled.wrappedBuffer(okReply) })
                            .then()
                    }
                }
            }
            .bindNow()

    private fun startBoundaryServer(
        replyBytes: ByteArray,
        overByOne: ByteArray,
        sendOver: AtomicBoolean,
    ) = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .protocol(HttpProtocol.HTTP11, HttpProtocol.H2C)
        .httpRequestDecoder { it.h2cMaxContentLength(InternalHttp.MAX_UPGRADE_BODY) }
        .handle { req, res ->
            val payload = if (sendOver.get()) overByOne else replyBytes
            if (req.uri() == InternalHttp.PARKED_PATH) {
                res.status(HttpResponseStatus.OK)
                    .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                    .send(Flux.just(Unpooled.wrappedBuffer(overByOne)))
                    .then()
            } else {
                val half = payload.size / 2
                res.status(HttpResponseStatus.OK)
                    .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                    .send(
                        Flux.just(
                            Unpooled.wrappedBuffer(payload, 0, half),
                            Unpooled.wrappedBuffer(payload, half, payload.size - half),
                        ),
                    )
                    .then()
            }
        }
        .bindNow()

    private fun channelOf(transport: ClusterTransport): HttpClusterChannel = HttpClusterChannel(
        transport = transport,
        clock = System::currentTimeMillis,
        connectTimeout = 2.seconds,
        service = null,
        streams = 2,
        answerGrace = 2.seconds,
        idleTimeout = 30.seconds,
        notifyTimeout = 3.seconds,
    )
}
