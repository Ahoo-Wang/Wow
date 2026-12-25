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

import io.github.oshai.kotlinlogging.KotlinLogging
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.HttpResponseStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.cluster.UnknownFormatException
import me.ahoo.wow.runtime.health.NodeFatals
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import tools.jackson.core.JacksonException
import java.io.ByteArrayOutputStream

/**
 * Direct Reactor Netty handler for `POST /wow/internal/forward`: bypasses Spring WebFlux's `RouterFunction` /
 * `ServerWebExchange` / `DataBuffer` stack and the extra `scope.asyncRecorded { ... }.await()` hop while keeping identical
 * `Wow-Service` authorization, `maxMessageSize` / `Content-Length` refusals, detached execution in [scope], and
 * zero-secret malformed logging (#8115).
 */
@InternalWowApi
class FastForwardHandler(
    private val forward: ClusterChannelHandler,
    private val scope: CoroutineScope,
    private val service: String? = null,
) {
    /** Whether [request] is a forward command that this handler serves directly. */
    fun matches(request: HttpServerRequest): Boolean =
        request.method() == HttpMethod.POST && request.fullPath() == InternalHttp.FORWARD_PATH

    /** Serves a matched `POST /wow/internal/forward` directly on Reactor Netty. */
    fun handle(request: HttpServerRequest, response: HttpServerResponse, maxMessageSize: Int): Mono<Void> {
        refusalProblem(request)?.let { return sendProblem(response, it) }
        val declaredLength = request.requestHeaders().get(HttpHeaderNames.CONTENT_LENGTH)?.toLongOrNull()
        if (declaredLength != null && declaredLength > maxMessageSize) {
            logger.warn {
                "A forward on ${InternalHttp.FORWARD_PATH} is larger than the internal port takes: " +
                    "$declaredLength > $maxMessageSize"
            }
            return sendJson(response, REFUSED_TOO_LARGE)
        }
        return readBoundedBody(request, maxMessageSize)
            .flatMap { bytes -> dispatch(response, bytes) }
            .onErrorResume(BodyTooLargeException::class.java) { tooLarge ->
                logger.warn {
                    "A forward on ${InternalHttp.FORWARD_PATH} is larger than the internal port takes: " +
                        tooLarge.message
                }
                sendJson(response, REFUSED_TOO_LARGE)
            }
    }

    private fun refusalProblem(request: HttpServerRequest): Problem? {
        val expected = service ?: return null
        val named = request.requestHeaders().get(WowHeaders.SERVICE)?.trim()?.takeIf(DeclaredServices::isName)
        if (named == null) {
            logger.debug { "A request on ${InternalHttp.FORWARD_PATH} names no service." }
            return Problem(
                HttpStatus.UNAUTHORIZED.value(),
                HttpStatus.UNAUTHORIZED.reasonPhrase,
                "The internal port takes this request from a service that names itself (${WowHeaders.SERVICE}).",
                FrameworkCodes.AUTH_UNAUTHENTICATED,
            )
        }
        if (named == expected) {
            return null
        }
        val detail = "Only the nodes of service $expected use ${InternalHttp.FORWARD_PATH}; the request names " +
            "service $named."
        logger.warn { "Refused a request on ${InternalHttp.FORWARD_PATH}: $detail" }
        return Problem(
            HttpStatus.FORBIDDEN.value(),
            HttpStatus.FORBIDDEN.reasonPhrase,
            detail,
            FrameworkCodes.AUTH_FORBIDDEN,
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun dispatch(response: HttpServerResponse, bytes: ByteArray): Mono<Void> {
        if (bytes.isEmpty()) {
            return sendJson(response, REFUSED_MALFORMED)
        }
        val command = try {
            ClusterCodec.decodeCommand(bytes)
        } catch (malformed: JacksonException) {
            logger.debug {
                "Malformed body on ${InternalHttp.FORWARD_PATH}: ${FailureReasons.DEFAULT.reasonOf(malformed)}"
            }
            return sendJson(response, REFUSED_MALFORMED)
        } catch (_: NullPointerException) {
            logger.debug { "A null body on ${InternalHttp.FORWARD_PATH}." }
            return sendJson(response, REFUSED_MALFORMED)
        } catch (unknown: UnknownFormatException) {
            logger.warn { "Refused a forward on ${InternalHttp.FORWARD_PATH}: ${unknown.message}" }
            return sendJson(response, REFUSED_UNKNOWN_FORMAT)
        }
        return executeDetached(command).flatMap { replyBytes -> sendJson(response, replyBytes) }
    }

    private fun executeDetached(command: ForwardCommand): Mono<ByteArray> = Mono.create { sink ->
        scope.launch {
            try {
                val reply = forward.forward(command)
                sink.success(ClusterCodec.encode(reply))
            } catch (cancelled: CancellationException) {
                sink.error(cancelled)
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                try {
                    NodeFatals.recordIfFatal(coroutineContext, failure)
                } finally {
                    sink.error(failure)
                }
            }
        }
    }

    private fun readBoundedBody(request: HttpServerRequest, maxMessageSize: Int): Mono<ByteArray> {
        var single: ByteArray? = null
        var stream: ByteArrayOutputStream? = null
        var total = 0L
        return request.receive()
            .handle<ByteBuf> { buf, sink ->
                val readable = buf.readableBytes()
                if (readable == 0) {
                    return@handle
                }
                total += readable
                if (total > maxMessageSize) {
                    sink.error(BodyTooLargeException(maxMessageSize))
                    return@handle
                }
                val chunk = ByteArray(readable)
                buf.getBytes(buf.readerIndex(), chunk)
                val first = single
                if (first == null && stream == null) {
                    single = chunk
                } else {
                    val out = stream ?: ByteArrayOutputStream(
                        (first!!.size + readable).coerceAtLeast(INITIAL_MULTI_CHUNK_CAPACITY),
                    ).also {
                        it.write(first)
                        single = null
                        stream = it
                    }
                    out.write(chunk)
                }
            }
            .then(Mono.fromSupplier { stream?.toByteArray() ?: single ?: EMPTY_BYTES })
    }

    private fun sendJson(response: HttpServerResponse, bytes: ByteArray): Mono<Void> =
        response.status(HttpResponseStatus.OK)
            .header(HttpHeaderNames.CONTENT_TYPE, InternalHttp.JSON)
            .header(HttpHeaderNames.CONTENT_LENGTH, bytes.size.toString())
            .send(Mono.fromSupplier { Unpooled.wrappedBuffer(bytes) })
            .then()

    private fun sendProblem(response: HttpServerResponse, problem: Problem): Mono<Void> {
        val bytes = problem.body()
        return response.status(HttpResponseStatus.valueOf(problem.status))
            .header(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            .header(HttpHeaderNames.CONTENT_LENGTH, bytes.size.toString())
            .send(Mono.fromSupplier { Unpooled.wrappedBuffer(bytes) })
            .then()
    }

    private class BodyTooLargeException(limit: Int) : RuntimeException("Exceeded limit on max bytes to buffer : $limit")

    private companion object {
        const val INITIAL_MULTI_CHUNK_CAPACITY = 256
        val EMPTY_BYTES = ByteArray(0)
        val REFUSED_MALFORMED: ByteArray = ClusterCodec.encode(ForwardReply.refused(Refusal.MALFORMED))
        val REFUSED_TOO_LARGE: ByteArray = ClusterCodec.encode(ForwardReply.refused(Refusal.TOO_LARGE))
        val REFUSED_UNKNOWN_FORMAT: ByteArray = ClusterCodec.encode(ForwardReply.refused(Refusal.UNKNOWN_FORMAT))
        val logger = KotlinLogging.logger("me.ahoo.wow.http.internal")
    }
}
