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
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.http.HttpProtocol
import reactor.netty.http.server.HttpServer
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the fixed 16 MiB reply cap on both [ReactorNettyClusterTransport] and [JdkClusterTransport]:
 * oversized replies (whether announced via `Content-Length` or streamed without one) abort cleanly without
 * unbounded buffering, fail with [ClusterChannelException] (`unsent == false`, unknown outcome), and leave the
 * transport healthy for subsequent forwards.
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
    fun `pooled Reactor Netty transport aborts oversized Content-Length 16 MiB reply as unknown`(): Unit = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { rawServer ->
            val accepted = async(Dispatchers.IO) {
                rawServer.accept().use { socket ->
                    socket.soTimeout = 5_000
                    socket.getInputStream().read(ByteArray(1024))
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${HttpClusterChannel.MAX_REPLY_BYTES + 1}\r\n\r\n"
                    socket.getOutputStream().write(headers.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().flush()
                    runCatching { socket.getInputStream().read() }
                }
            }
            HttpClusterChannel.pooled(maxConnections = 1, streams = 1).use { channel ->
                val failure = failsWith<ClusterChannelException> {
                    channel.forward("127.0.0.1:${rawServer.localPort}", forwardCommand("c-cl-netty"))
                }
                failure.unsent.assert().isFalse()
                failure.message.assert().contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")
            }
            accepted.await()
        }
    }

    @Test
    fun `pooled Reactor Netty transport aborts chunked 16 MiB reply as unknown and recovers pool`(): Unit =
        runBlocking {
            val oversized = AtomicBoolean(true)
            val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
            val totalChunks = (HttpClusterChannel.MAX_REPLY_BYTES / chunk.size) + 64
            val emitted = AtomicLong()
            val okReply = ClusterCodec.encode(ForwardReply(result = committed("c-after-netty")))
            val server = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.HTTP11)
                .handle { _, res ->
                    if (oversized.get()) {
                        res.status(HttpResponseStatus.OK)
                            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                            .send(
                                Flux.range(0, totalChunks).map {
                                    emitted.addAndGet(chunk.size.toLong())
                                    Unpooled.wrappedBuffer(chunk)
                                },
                            )
                            .then()
                    } else {
                        res.status(HttpResponseStatus.OK)
                            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
                            .header(HttpHeaderNames.CONTENT_LENGTH, okReply.size.toString())
                            .send(Mono.fromSupplier { Unpooled.wrappedBuffer(okReply) })
                            .then()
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
                    val recovered = channel.forward(address, forwardCommand("c-after-netty"))
                    recovered.result!!.commandId.assert().isEqualTo("c-after-netty")
                }
            } finally {
                server.disposeNow()
            }
        }

    @Test
    fun `JDK HttpClient transport aborts oversized Content-Length and streamed 16 MiB replies as unknown and recovers`():
        Unit = runBlocking {
        val mode = AtomicInteger(0) // 0 = Content-Length > 16 MiB, 1 = streamed > 16 MiB, 2 = normal reply
        val chunk = ByteArray(64 * 1024) { 'b'.code.toByte() }
        val totalChunks = (HttpClusterChannel.MAX_REPLY_BYTES / chunk.size) + 64
        val okReply = ClusterCodec.encode(ForwardReply(result = committed("c-after-jdk")))
        val server = HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .protocol(HttpProtocol.HTTP11, HttpProtocol.H2C)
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
        try {
            val address = "127.0.0.1:${server.port()}"
            val client = InternalHttp.client()
            val channel = HttpClusterChannel(client, streams = 1)
            channel.connect(address)

            // 1. Content-Length > 16 MiB aborts immediately without waiting for body bytes.
            val clFailure = failsWith<ClusterChannelException> {
                channel.forward(address, forwardCommand("c-cl-jdk"))
            }
            clFailure.unsent.assert().isFalse()
            clFailure.message.assert().contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")

            // 2. Streamed HTTP/2 DATA frames > 16 MiB abort cleanly with unsent == false.
            mode.set(1)
            val streamFailure = failsWith<ClusterChannelException> {
                channel.forward(address, forwardCommand("c-stream-jdk"))
            }
            streamFailure.unsent.assert().isFalse()
            streamFailure.message.assert().contains("${HttpClusterChannel.MAX_REPLY_BYTES}-byte limit")

            // 3. Stream permit and h2c connection recover cleanly for subsequent forwards.
            mode.set(2)
            val recovered = channel.forward(address, forwardCommand("c-after-jdk"))
            recovered.result!!.commandId.assert().isEqualTo("c-after-jdk")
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
