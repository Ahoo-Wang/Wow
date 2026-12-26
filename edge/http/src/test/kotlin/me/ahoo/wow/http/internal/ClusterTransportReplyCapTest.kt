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
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import reactor.core.Exceptions
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.http.HttpProtocol
import reactor.netty.http.server.HttpServer
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the fixed 16 MiB reply cap, malformed Content-Length handling, connection reuse, and fatal JVM error
 * propagation on [ReactorNettyClusterTransport] and [HttpClusterChannel].
 */
class ClusterTransportReplyCapTest {
    @Test
    fun `default cap constant is fixed at 16 MiB and non-positive caps are rejected`() {
        HttpClusterChannel.MAX_REPLY_BYTES.assert().isEqualTo(16 * 1024 * 1024)
        ClusterTransport.MAX_REPLY_BYTES.assert().isEqualTo(16 * 1024 * 1024)
        assertThrownBy<IllegalArgumentException> {
            ReactorNettyClusterTransport(2.seconds, 30.seconds, maxReplyBytes = 0)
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
    fun `exact cap boundary succeeds and cap plus one byte fails as unknown on pooled transport`(): Unit = runBlocking {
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
            val transport =
                ReactorNettyClusterTransport(2.seconds, 30.seconds, maxConnections = 2, maxReplyBytes = exactCap)
            channelOf(transport).use { channel ->
                sendOver.set(false)
                channel.forward(address, forwardCommand("c-exact"))
                    .result!!.commandId.assert().isEqualTo("c-exact")

                sendOver.set(true)
                failsWith<ClusterChannelException> {
                    channel.forward(address, forwardCommand("c-over"))
                }.let { failure ->
                    failure.unsent.assert().isFalse()
                    failure.message.assert().contains("$exactCap-byte limit")
                }

                failsWith<ClusterChannelException> {
                    channel.notifyParked(address, notification)
                }.unsent.assert().isFalse()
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
                    repeat(badLengths.size) {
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
                serverJob.await()
            }
        }

    @Test
    fun `fatal VirtualMachineErrors escape unwrapped while StackOverflowError is not treated as fatal`(): Unit =
        runBlocking {
            val direct = OutOfMemoryError("direct-oom")
            Fatals.fatalIn(direct).assert().isSameAs(direct)
            val wrappedCompletion = CompletionException(OutOfMemoryError("completion-oom"))
            Fatals.fatalIn(wrappedCompletion)!!.message.assert().isEqualTo("completion-oom")
            val wrappedReactive = Exceptions.propagate(java.io.IOException(OutOfMemoryError("reactive-oom")))
            Fatals.fatalIn(wrappedReactive)!!.message.assert().isEqualTo("reactive-oom")
            val suppressed = java.io.IOException("outer").apply {
                addSuppressed(OutOfMemoryError("suppressed-oom"))
            }
            Fatals.fatalIn(suppressed)!!.message.assert().isEqualTo("suppressed-oom")
            Fatals.fatalIn(StackOverflowError("non-fatal-soe")).assert().isNull()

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
        }

    @Test
    fun `readBoundedBytes handles empty chunks cleanly`() {
        val read = reactor.netty.ByteBufFlux.fromInbound(
            Flux.just(Unpooled.EMPTY_BUFFER, Unpooled.wrappedBuffer("ok".toByteArray())),
        ).readBoundedBytes(8, ::ReplyTooLargeException).block()!!
        String(read).assert().isEqualTo("ok")
    }

    @Test
    fun `non-fatal CompletionException maps to unknown ClusterChannelException`(): Unit =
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
        }

    @Test
    fun `async connect propagates wrapped and direct VirtualMachineErrors unwrapped`(): Unit = runBlocking {
        fun failingTransport(failure: Throwable): ClusterTransport = object : ClusterTransport {
            override fun open(endpoints: PeerEndpoints, connectTimeout: Duration): CompletableFuture<*> =
                CompletableFuture.failedFuture<Unit>(failure)

            override suspend fun post(
                action: String,
                address: String,
                endpoints: PeerEndpoints,
                path: String,
                body: ByteArray,
                deadline: Long,
                grace: Duration,
                service: String?,
                clock: () -> Long,
                onDisconnect: (String) -> Unit,
                release: () -> Unit,
            ): RawHttpResponse = throw UnsupportedOperationException()
        }

        val ioWrapped = failingTransport(java.io.IOException(OutOfMemoryError("async-io-oom")))
        assertThrownBy<OutOfMemoryError> {
            runBlocking { channelOf(ioWrapped).connect("127.0.0.1:19090") }
        }.message().isEqualTo("async-io-oom")

        val directOom = failingTransport(OutOfMemoryError("async-direct-oom"))
        assertThrownBy<OutOfMemoryError> {
            runBlocking { channelOf(directOom).connect("127.0.0.1:19090") }
        }.message().isEqualTo("async-direct-oom")
    }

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
