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

package me.ahoo.wow.http.problem

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.DecoderResult
import io.netty.handler.codec.http.DefaultFullHttpRequest
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpResponse
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.LastHttpContent
import io.netty.handler.codec.http.TooLongHttpHeaderException
import io.netty.handler.codec.http.TooLongHttpLineException
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono
import reactor.netty.Connection
import reactor.netty.ConnectionObserver
import reactor.netty.NettyInbound
import reactor.netty.NettyOutbound
import reactor.netty.NettyPipeline
import reactor.netty.channel.ChannelOperations
import reactor.netty.http.server.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [ServerRefusals] rewrites the answer Reactor Netty's traffic handler writes to a request whose decoding failed, and
 * nothing else: here a stand-in traffic handler answers a failed request at once, as Reactor Netty does
 * (`HttpServerOperations.sendDecodingFailures`), and a route's answer is written apart from it.
 */
class ServerRefusalsTest {
    private val limits = ServerRefusals.Limits("4096 bytes (line key)", "8192 bytes (header key)")

    /** Answers a request whose decoding failed with Reactor Netty's empty refusal, there and then. */
    private class Refusing : ChannelInboundHandlerAdapter() {
        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            val request = msg as DefaultFullHttpRequest
            val cause = request.decoderResult().cause()
            request.release()
            if (cause == null) return
            val status = when (cause) {
                is TooLongHttpLineException -> HttpResponseStatus.REQUEST_URI_TOO_LONG
                is TooLongHttpHeaderException -> HttpResponseStatus.REQUEST_HEADER_FIELDS_TOO_LARGE
                else -> HttpResponseStatus.BAD_REQUEST
            }
            ctx.writeAndFlush(empty(status))
        }
    }

    private fun channel(): EmbeddedChannel = EmbeddedChannel(ServerRefusals(limits), Refusing())

    private fun failed(cause: Throwable?): DefaultFullHttpRequest =
        DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/", Unpooled.buffer(0)).apply {
            if (cause != null) setDecoderResult(DecoderResult.failure(cause))
        }

    private fun answerTo(cause: Throwable): FullHttpResponse {
        val channel = channel()
        channel.writeInbound(failed(cause))
        return channel.readOutbound<FullHttpResponse>()
    }

    @Test
    fun `a request line past the limit should be answered 414 with a problem naming the limit`() {
        val answer = answerTo(TooLongHttpLineException("too long"))
        answer.status().code().assert().isEqualTo(414)
        answer.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isEqualTo("application/problem+json")
        answer.headers()[HttpHeaderNames.CONNECTION].assert().isEqualTo("close")
        val body = answer.content().toString(Charsets.UTF_8)
        answer.headers().getInt(HttpHeaderNames.CONTENT_LENGTH).assert().isEqualTo(body.toByteArray().size)
        body.assert().isEqualTo(
            Problem.ofStatus(
                org.springframework.http.HttpStatus.URI_TOO_LONG,
                "The request line is longer than this server takes: 4096 bytes (line key).",
            ).body().toString(Charsets.UTF_8),
        )
        answer.release()
    }

    @Test
    fun `a header block past the limit should be answered 431, and any other failure 400`() {
        answerTo(TooLongHttpHeaderException("too large")).let {
            it.status().code().assert().isEqualTo(431)
            it.content().toString(Charsets.UTF_8).assert()
                .contains("The request's headers are larger than this server takes: 8192 bytes (header key).")
            it.release()
        }
        answerTo(IllegalArgumentException("Multiple Content-Length values found")).let {
            it.status().code().assert().isEqualTo(400)
            it.content().toString(Charsets.UTF_8).assert().contains("The request is not HTTP this server can read.")
                .doesNotContain("Content-Length")
            it.release()
        }
    }

    @Test
    fun `an answer written apart from a failed request's handling should never be rewritten, however it looks`() {
        val channel = channel()
        // A request decoded whole, then an empty 400 that closes, as a route could write it: left as it is.
        channel.writeInbound(failed(null))
        channel.writeOutbound(empty(HttpResponseStatus.BAD_REQUEST))
        channel.readOutbound<FullHttpResponse>().let {
            it.content().readableBytes().assert().isEqualTo(0)
            it.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isNull()
            it.release()
        }
        // After a refusal, the next answer is no refusal's.
        channel.writeInbound(failed(TooLongHttpLineException("too long")))
        channel.readOutbound<FullHttpResponse>().release()
        channel.writeOutbound(empty(HttpResponseStatus.REQUEST_URI_TOO_LONG))
        channel.readOutbound<FullHttpResponse>().let {
            it.content().readableBytes().assert().isEqualTo(0)
            it.release()
        }
        channel.finishAndReleaseAll()
    }

    @Test
    fun `only the full response of a refusal should be rewritten, what is written before it passed on`() {
        // A stand-in that writes some bytes ahead of its refusal: they go on as they are.
        val ahead = Unpooled.copiedBuffer("ahead", Charsets.UTF_8)
        val channel = EmbeddedChannel(
            ServerRefusals(limits),
            object : ChannelInboundHandlerAdapter() {
                override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                    (msg as DefaultFullHttpRequest).release()
                    ctx.write(ahead.retainedDuplicate())
                    ctx.writeAndFlush(empty(HttpResponseStatus.REQUEST_URI_TOO_LONG))
                }
            },
        )
        channel.writeInbound(failed(TooLongHttpLineException("too long")))
        channel.readOutbound<ByteBuf>().let {
            it.toString(Charsets.UTF_8).assert().isEqualTo("ahead")
            it.release()
        }
        channel.readOutbound<FullHttpResponse>().let {
            it.status().code().assert().isEqualTo(414)
            it.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isEqualTo("application/problem+json")
            it.release()
        }
        ahead.release()
        channel.finishAndReleaseAll()
    }

    @Test
    fun `it should be installed once, before the traffic handler, and nowhere without one`() {
        val http = EmbeddedChannel()
        http.pipeline().addLast(NettyPipeline.HttpTrafficHandler, Refusing())
        ServerRefusals.install(http, limits)
        ServerRefusals.install(http, limits)
        http.pipeline().names().filter { it == ServerRefusals.NAME }.assert().hasSize(1)
        http.pipeline().names().indexOf(ServerRefusals.NAME).assert()
            .isLessThan(http.pipeline().names().indexOf(NettyPipeline.HttpTrafficHandler))
        val other = EmbeddedChannel()
        ServerRefusals.install(other, limits)
        other.pipeline().get(ServerRefusals.NAME).assert().isNull()
    }

    @Test
    fun `a decoding failure swallowed when a previous keep-alive operation terminates still answers and closes (#8204)`() {
        listOf(
            TooLongHttpHeaderException("too large") to 431,
            TooLongHttpLineException("too long") to 414,
            RuntimeException(IllegalArgumentException("bad header")) to 400,
        ).forEach { (cause, expectedStatus) ->
            val channel = EmbeddedChannel()
            val raw = Connection.from(channel)
            channel.pipeline()
                .addLast(ServerRefusals.NAME, ServerRefusals(limits))
                .addLast(
                    NettyPipeline.HttpTrafficHandler,
                    object : ChannelInboundHandlerAdapter() {
                        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                            (msg as DefaultFullHttpRequest).release()
                            // Mimics Reactor Netty 1.3.7 HttpServerOperations.sendDecodingFailures when a completed
                            // previous HttpServerOperations is still attached: terminates/rebinds without writing.
                            raw.bind()
                        }
                    },
                )
            ChannelOperations<NettyInbound, NettyOutbound>(raw, ConnectionObserver.emptyListener()).bind()
            channel.writeInbound(failed(cause))
            val answer = channel.readOutbound<FullHttpResponse>()
            answer.assert().isNotNull()
            answer.status().code().assert().isEqualTo(expectedStatus)
            answer.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isEqualTo("application/problem+json")
            answer.headers()[HttpHeaderNames.CONNECTION].assert().isEqualTo("close")
            answer.headers().getInt(HttpHeaderNames.CONTENT_LENGTH).assert().isEqualTo(answer.content().readableBytes())
            answer.release()
            channel.isActive.assert().isFalse()
            channel.finishAndReleaseAll()
        }
    }

    @Test
    fun `a failed request buffered while an active operation is still bound writes no premature refusal (#8204)`() {
        val channel = EmbeddedChannel()
        channel.pipeline()
            .addLast(ServerRefusals.NAME, ServerRefusals(limits))
            .addLast(
                NettyPipeline.HttpTrafficHandler,
                object : ChannelInboundHandlerAdapter() {
                    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                        (msg as DefaultFullHttpRequest).release()
                        // Previous operation stays attached (pipelined request buffered).
                    }
                },
            )
        ChannelOperations<NettyInbound, NettyOutbound>(Connection.from(channel), ConnectionObserver.emptyListener())
            .bind()
        channel.writeInbound(failed(TooLongHttpHeaderException("too large")))
        channel.readOutbound<Any>().assert().isNull()
        channel.isActive.assert().isTrue()
        channel.finishAndReleaseAll()
    }

    @Test
    fun `a decoding failure swallowed when a previous keep-alive operation is already disposed still answers and closes`() {
        listOf(
            TooLongHttpHeaderException("too large") to 431,
            TooLongHttpLineException("too long") to 414,
            RuntimeException(IllegalArgumentException("bad header")) to 400,
        ).forEach { (cause, expectedStatus) ->
            val channel = EmbeddedChannel()
            val raw = Connection.from(channel)
            channel.pipeline()
                .addLast(ServerRefusals.NAME, ServerRefusals(limits))
                .addLast(
                    NettyPipeline.HttpTrafficHandler,
                    object : ChannelInboundHandlerAdapter() {
                        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                            (msg as DefaultFullHttpRequest).release()
                            // Reactor Netty 1.4.0: ops.onComplete() already set OUTBOUND_CLOSE to cancelledSubscription
                            // while awaiting the write future's operationComplete -> terminate(). Calling onComplete()
                            // inside sendDecodingFailures then returns immediately without writing or detaching ops.
                            ChannelOperations.get(ctx.channel())?.onComplete()
                        }
                    },
                )
            val previousOps = object : ChannelOperations<NettyInbound, NettyOutbound>(
                raw,
                ConnectionObserver.emptyListener(),
            ) {
                override fun onOutboundComplete() {
                    // Mimics HttpServerOperations waiting on writeAndFlush(...).addListener(this) before terminate().
                }
            }
            previousOps.bind()
            // Request 1 passed through and already wrote its response; ops.onComplete() ran so isDisposed is true,
            // while terminate() has not run yet (ops is still bound on the channel).
            channel.writeInbound(failed(null))
            channel.writeOutbound(DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK))
            channel.readOutbound<FullHttpResponse>().release()
            previousOps.onComplete()
            previousOps.isDisposed.assert().isTrue()
            ChannelOperations.get(channel).assert().isSameAs(previousOps)

            channel.writeInbound(failed(cause))
            val answer = channel.readOutbound<FullHttpResponse>()
            answer.assert().isNotNull()
            answer.status().code().assert().isEqualTo(expectedStatus)
            answer.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isEqualTo("application/problem+json")
            answer.headers()[HttpHeaderNames.CONNECTION].assert().isEqualTo("close")
            answer.headers().getInt(HttpHeaderNames.CONTENT_LENGTH).assert().isEqualTo(answer.content().readableBytes())
            answer.release()
            channel.isActive.assert().isFalse()
            channel.finishAndReleaseAll()
        }
    }

    @Test
    fun `a buffered decoding failure behind an in-flight request is rewritten to a problem once that request finishes`() {
        val channel = EmbeddedChannel()
        val raw = Connection.from(channel)
        channel.pipeline()
            .addLast(ServerRefusals.NAME, ServerRefusals(limits))
            .addLast(
                NettyPipeline.HttpTrafficHandler,
                object : ChannelInboundHandlerAdapter() {
                    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                        (msg as DefaultFullHttpRequest).release()
                    }
                },
            )
        val firstOps = ChannelOperations<NettyInbound, NettyOutbound>(raw, ConnectionObserver.emptyListener())
        firstOps.bind()
        // Request 1 is still in flight when a pipelined Request 2 fails decoding and is buffered by HttpTrafficHandler.
        channel.writeInbound(failed(null))
        channel.writeInbound(failed(TooLongHttpHeaderException("too large")))
        channel.readOutbound<Any>().assert().isNull()
        channel.isActive.assert().isTrue()

        // An interim 100 Continue does not finish Request 1.
        channel.writeOutbound(DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE))
        channel.readOutbound<FullHttpResponse>().let {
            it.status().code().assert().isEqualTo(100)
            it.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isNull()
            it.release()
        }

        // Request 1 finishes with its own 400 response: ServerRefusals must leave Request 1's response untouched.
        channel.writeOutbound(empty(HttpResponseStatus.BAD_REQUEST))
        channel.readOutbound<FullHttpResponse>().let {
            it.status().code().assert().isEqualTo(400)
            it.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isNull()
            it.release()
        }
        // While Request 1's operation is still bound (`inFlight == 0`), another response on it is still untouched.
        channel.writeOutbound(empty(HttpResponseStatus.BAD_REQUEST))
        channel.readOutbound<FullHttpResponse>().let {
            it.status().code().assert().isEqualTo(400)
            it.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isNull()
            it.release()
        }
        // Request 1 detaches, then HttpTrafficHandler.run() drains the buffered failed Request 2 and writes empty 431.
        raw.bind()
        channel.writeOutbound(empty(HttpResponseStatus.REQUEST_HEADER_FIELDS_TOO_LARGE))
        channel.readOutbound<FullHttpResponse>().let {
            it.status().code().assert().isEqualTo(431)
            it.headers()[HttpHeaderNames.CONTENT_TYPE].assert().isEqualTo("application/problem+json")
            it.content().toString(Charsets.UTF_8).assert()
                .contains("The request's headers are larger than this server takes: 8192 bytes (header key).")
            it.release()
        }
        // A trailing failed inbound object after a refusal has already been answered writes no second refusal.
        channel.writeInbound(failed(TooLongHttpHeaderException("trailing")))
        channel.readOutbound<Any>().assert().isNull()
        channel.finishAndReleaseAll()
    }

    @Test
    fun `swallowed failures handle fallback target, inactive channels, unbound drops, and non-response last content`() {
        // Fallback target when no handler is registered under NettyPipeline.HttpTrafficHandler.
        val noTrafficName = EmbeddedChannel()
        val raw = Connection.from(noTrafficName)
        noTrafficName.pipeline().addLast(
            ServerRefusals(limits),
            object : ChannelInboundHandlerAdapter() {
                override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                    (msg as DefaultFullHttpRequest).release()
                    raw.bind()
                }
            },
        )
        ChannelOperations<NettyInbound, NettyOutbound>(raw, ConnectionObserver.emptyListener()).bind()
        noTrafficName.writeInbound(failed(TooLongHttpHeaderException("too large")))
        noTrafficName.readOutbound<FullHttpResponse>().let {
            it.status().code().assert().isEqualTo(431)
            it.release()
        }
        noTrafficName.finishAndReleaseAll()

        // Non-HttpResponse LastHttpContent decrements inFlight; unbound drop writes no refusal; closed channel writes none.
        val plain = EmbeddedChannel()
        var closeOnFailure = false
        plain.pipeline().addLast(
            ServerRefusals.NAME,
            ServerRefusals(limits),
        ).addLast(
            NettyPipeline.HttpTrafficHandler,
            object : ChannelInboundHandlerAdapter() {
                override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                    (msg as DefaultFullHttpRequest).release()
                    if (closeOnFailure) {
                        ctx.close()
                    }
                }
            },
        )
        plain.writeInbound(failed(null))
        plain.writeOutbound(LastHttpContent.EMPTY_LAST_CONTENT)
        plain.readOutbound<LastHttpContent>().assert().isSameAs(LastHttpContent.EMPTY_LAST_CONTENT)
        plain.writeInbound(failed(TooLongHttpHeaderException("dropped without ops")))
        plain.readOutbound<Any>().assert().isNull()
        closeOnFailure = true
        plain.writeInbound(failed(TooLongHttpHeaderException("closed downstream")))
        plain.readOutbound<Any>().assert().isNull()
        plain.finishAndReleaseAll()
    }

    @Test
    fun `a real Reactor Netty server answers a keep-alive 431 even while the previous operation is still attached`() {
        val delayedFirstWrite = AtomicBoolean(false)
        val server = LingeringClose.of(ServerRefusals.of(HttpServer.create(), limits))
            .host("127.0.0.1")
            .port(0)
            .httpRequestDecoder { it.maxHeaderSize(16_384) }
            .doOnChannelInit { _, channel, _ ->
                // Delays completing the first response's ChannelPromise by 150 ms after flushing bytes to the socket,
                // deterministically holding the disposed HttpServerOperations attached when the keep-alive 431 arrives.
                channel.pipeline().addFirst(
                    "delayFirstWriteCompletion",
                    object : ChannelOutboundHandlerAdapter() {
                        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
                            if (delayedFirstWrite.compareAndSet(false, true)) {
                                val inner = ctx.newPromise()
                                inner.addListener { future ->
                                    ctx.executor().schedule(
                                        {
                                            if (future.isSuccess) {
                                                promise.trySuccess()
                                            } else {
                                                promise.tryFailure(future.cause())
                                            }
                                        },
                                        150,
                                        TimeUnit.MILLISECONDS,
                                    )
                                }
                                ctx.write(msg, inner)
                            } else {
                                ctx.write(msg, promise)
                            }
                        }
                    },
                )
            }
            .handle { _, response -> response.sendString(Mono.just("ok")) }
            .bindNow()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", server.port()), 1_000)
                socket.soTimeout = 3_000
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                // Request 1: 12 KB header, keep-alive -> 200 OK "ok"
                out.write("GET /ok HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pad: ${"a".repeat(12_000)}\r\n\r\n".toByteArray())
                out.flush()
                val first = readHttpResponse(input)
                first.assert().startsWith("HTTP/1.1 200").endsWith("ok")
                // Request 2 immediately on the same keep-alive socket while ops1 is still attached (disposed): 17 KB -> 431
                out.write("GET /past HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pad: ${"a".repeat(17_000)}\r\n\r\n".toByteArray())
                out.flush()
                val second = readHttpResponse(input)
                second.assert()
                    .startsWith("HTTP/1.1 431")
                    .contains("application/problem+json", "8192 bytes (header key)")
            }
        } finally {
            server.disposeNow()
        }
    }

    private fun readHttpResponse(input: java.io.InputStream): String {
        val head = ByteArrayOutputStream()
        while (!head.toString(Charsets.ISO_8859_1).contains("\r\n\r\n")) {
            val b = input.read()
            check(b >= 0) { "EOF before response headers: ${head.toString(Charsets.UTF_8)}" }
            head.write(b)
        }
        val headText = head.toString(Charsets.UTF_8)
        val length = headText.lineSequence()
            .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(body, offset, length - offset)
            check(n >= 0) { "EOF inside response body" }
            offset += n
        }
        return headText + body.toString(Charsets.UTF_8)
    }

    private companion object {
        /** Reactor Netty's refusal: an empty body that closes the connection. */
        fun empty(status: HttpResponseStatus): FullHttpResponse =
            DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.buffer(0)).apply {
                headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0).set(HttpHeaderNames.CONNECTION, "close")
            }
    }
}
