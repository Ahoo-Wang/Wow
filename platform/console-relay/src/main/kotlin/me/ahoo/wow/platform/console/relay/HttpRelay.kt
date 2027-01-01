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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.platform.console.relay

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.spi.Fatals
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ResponseEntity
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.ServerWebExchange
import reactor.core.CoreSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.channel.AbortedException
import tools.jackson.core.JacksonException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.URI
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Timeout strategy for [HttpRelay]: either one total deadline across head and body, or per-head and per-read. */
sealed interface RelayTimeout {
    val duration: Duration

    /** Single deadline bounding both response head and full streamed body. */
    data class Total(override val duration: Duration) : RelayTimeout

    /** Bounds response head arrival and each read interval on the streamed body separately. */
    data class PerRead(override val duration: Duration) : RelayTimeout
}

/** Internal hook allowing discard callbacks (including security-header wrappers) to cancel an unwritten upstream body. */
internal interface DiscardableResponse : ServerResponse {
    fun discardBody()
}

/**
 * Reactor-native HTTP streaming relay shared by the console view-store relay and the Insights dataset BFF:
 * - Streams `POST`/`PUT`/`PATCH` request bodies without buffering; sends a declared `DELETE` body bounded to
 *   [MAX_DELETE_BODY_BYTES] (256 KiB, answering `413` above) and bounded by the relay timeout and [stopped] signal so
 *   a stalled `DELETE` client cannot hold memory indefinitely and Reactor Netty never buffers an unbounded `DELETE`
 *   body, while omitting the body on empty `DELETE` requests so they do not become chunked.
 * - Streams upstream responses via `retrieve().toEntityFlux(DataBuffer)` with `doOnDiscard` cleanup on both
 *   `DataBuffer`, `ResponseEntity`, and `ServerResponse` (cancelling the upstream body whenever a response is dropped
 *   before `writeTo` or `writeTo` ends before subscribing to the body).
 * - Aborts open streams with an error when [stopped] completes during shutdown, rather than truncating cleanly.
 * - Tells an unknown outcome from a failure ([mapFailure]). A write that may have reached the upstream and was not
 *   answered (a timeout, a lost connection, a shutdown) may have been carried out: one that carried a `Wow-Request-Id`
 *   is answered `503 wow.command.unknown`, which the same request id settles, whatever its path; one without it a
 *   `502` that says no retry is safe. Only a write proven unsent is a failure: no connection was made, it was closed
 *   before the send, or the relay was still reading the request's `DELETE` body. A `GET`, `HEAD` or `OPTIONS`, and a
 *   `POST` of a query route without a request id, leave nothing behind and always fail as [mapFailure] says.
 * - Sends a `GET` or `HEAD` whose connection was reset again, once, within the same deadline: a pooled connection the
 *   upstream closed while idle fails so. It sends no other request twice ([RelayHttpClients] retries none itself).
 * - Propagates fatal JVM errors ([Fatals.fatalIn]) untouched and never logs raw throwable messages.
 */
class HttpRelay(
    private val webClient: WebClient,
    private val timeout: RelayTimeout,
    private val forwardsHeader: (String) -> Boolean,
    private val mapFailure: (targetLabel: String, failure: Throwable) -> Mono<ServerResponse>,
    private val stopped: Mono<Void> = Mono.never(),
) {
    /** Forwards [request] to [targetUri], using [targetLabel] in warning logs and failure responses. */
    fun forward(request: ServerRequest, targetUri: URI, targetLabel: String): Mono<ServerResponse> {
        val method = request.method()
        val forwarded = HttpHeaders()
        RelayHeaders.copyRequest(request.headers().asHttpHeaders(), forwarded, forwardsHeader)
        val relayed = Relayed(method, targetLabel, effectOf(method, forwarded, targetUri), newDeadline())
        val requestSpec = webClient.method(method)
            .uri(targetUri)
            .headers { target -> target.addAll(forwarded) }
        return when (method) {
            HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH ->
                send(requestSpec.body(BodyInserters.fromDataBuffers(request.exchange().request.body)), relayed)

            HttpMethod.DELETE -> forwardDelete(request, requestSpec, relayed)

            else -> send(requestSpec, relayed)
        }
    }

    private fun forwardDelete(
        request: ServerRequest,
        requestSpec: WebClient.RequestBodySpec,
        relayed: Relayed,
    ): Mono<ServerResponse> {
        val headers = request.headers().asHttpHeaders()
        if (!declaresBody(headers)) {
            return send(requestSpec, relayed)
        }
        if (headers.contentLength > MAX_DELETE_BODY_BYTES) {
            return tooLargeDeleteBody()
        }
        val joinMono: Mono<ByteArray> = DataBufferUtils.join(request.exchange().request.body, MAX_DELETE_BODY_BYTES)
            .map(::readAndRelease)
            .let { relayed.deadline.boundHead(it) }
        val shutdownSignal: Mono<ByteArray> =
            stopped.then(Mono.defer { Mono.error(IOException("The relay stopped.")) })
        // A failure to read the body is answered before the request is sent: it is never an unknown outcome. What fails
        // once it is sent is answered by `send`, past this handler.
        return Mono.firstWithSignal(joinMono, shutdownSignal)
            .defaultIfEmpty(EMPTY_BYTES)
            .map { bytes -> send(if (bytes.isNotEmpty()) requestSpec.bodyValue(bytes) else requestSpec, relayed) }
            .onErrorResume { failure ->
                val fatal = Fatals.fatalIn(failure)
                if (fatal != null) {
                    Mono.error(fatal)
                } else if (failure is DataBufferLimitException) {
                    Mono.just(tooLargeDeleteBody())
                } else {
                    logFailure(relayed, failure)
                    Mono.just(mapFailure(relayed.targetLabel, failure))
                }
            }
            .flatMap { answer -> answer }
    }

    private fun readAndRelease(buffer: DataBuffer): ByteArray {
        val bytes = ByteArray(buffer.readableByteCount())
        try {
            buffer.read(bytes)
        } finally {
            DataBufferUtils.release(buffer)
        }
        return bytes
    }

    private fun tooLargeDeleteBody(): Mono<ServerResponse> = RelayProblems.respondStatus(
        HttpStatus.valueOf(HTTP_CONTENT_TOO_LARGE),
        "DELETE request body exceeds maximum size of $MAX_DELETE_BODY_BYTES bytes.",
    )

    private fun send(spec: WebClient.RequestHeadersSpec<*>, relayed: Relayed): Mono<ServerResponse> {
        val sent: Mono<ResponseEntity<Flux<DataBuffer>>> = spec.retrieve()
            .onStatus({ true }) { Mono.empty() }
            .toEntityFlux(DataBuffer::class.java)
        val answered = if (relayed.method in RESENT_METHODS) resentOnReset(sent) else sent
        val headMono = relayed.deadline.boundHead(answered)
        val shutdownSignal: Mono<ResponseEntity<Flux<DataBuffer>>> =
            stopped.then(Mono.defer { Mono.error(IOException("The relay stopped.")) })
        return Mono.firstWithSignal(headMono, shutdownSignal)
            .doOnDiscard(ResponseEntity::class.java, ::cancelDiscardedEntity)
            .flatMap { upstream -> toServerResponse(relayed, upstream) }
            .doOnDiscard(ServerResponse::class.java) { (it as? DiscardableResponse)?.discardBody() }
            .onErrorResume { failure ->
                val fatal = Fatals.fatalIn(failure)
                if (fatal != null) {
                    Mono.error(fatal)
                } else {
                    logFailure(relayed, failure)
                    answerFailure(relayed, failure)
                }
            }
    }

    /** [sent], and sent once more when its connection was reset: what the second one meets is the end. */
    private fun resentOnReset(
        sent: Mono<ResponseEntity<Flux<DataBuffer>>>,
    ): Mono<ResponseEntity<Flux<DataBuffer>>> = sent.onErrorResume { failure ->
        val fatal = Fatals.fatalIn(failure)
        if (fatal != null) {
            Mono.error(fatal)
        } else if (isConnectionReset(failure) && !isUnsent(failure)) {
            sent
        } else {
            Mono.error(failure)
        }
    }

    /**
     * Answers the [failure] of a request handed to the client: unless it left nothing behind, or was never sent
     * ([isUnsent]), its outcome is unknown, and the answer says what a retry may do about it. The answer never names
     * the request id.
     */
    private fun answerFailure(relayed: Relayed, failure: Throwable): Mono<ServerResponse> = when {
        relayed.effect == Effect.NONE || isUnsent(failure) -> mapFailure(relayed.targetLabel, failure)
        relayed.effect == Effect.COMMAND ->
            RelayProblems.respondCode(FrameworkCodes.COMMAND_UNKNOWN, UNKNOWN_COMMAND_DETAIL)
        else -> RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, UNKNOWN_WRITE_DETAIL)
    }

    private fun logFailure(relayed: Relayed, failure: Throwable) {
        logger.warn { "HTTP relay failed for ${relayed.method} ${relayed.targetLabel}: ${reasonOf(failure)}." }
    }

    private fun toServerResponse(
        relayed: Relayed,
        upstream: ResponseEntity<Flux<DataBuffer>>,
    ): Mono<ServerResponse> {
        val method = relayed.method
        val targetLabel = relayed.targetLabel
        val deadline = relayed.deadline
        val status = upstream.statusCode
        val builder = ServerResponse.status(status)
            .headers { target -> RelayHeaders.copyResponse(upstream.headers, target) }
        val rawBody = upstream.body
        if (rawBody == null || hasNoResponseBody(method, status)) {
            val drain = rawBody
                ?.doOnNext(DataBufferUtils::release)
                ?.doOnDiscard(DataBuffer::class.java, DataBufferUtils::release)
                ?.then()
                ?.let { deadline.boundHead(it) }
                ?: Mono.empty()
            return drain.then(builder.build())
        }
        val started = AtomicBoolean(false)
        val shutdownError: Mono<Void> = stopped.then(Mono.defer { Mono.error(IOException("The relay stopped.")) })
        val guardedBody = deadline.boundBody(rawBody)
            .takeUntilOther(shutdownError)
            .doOnSubscribe { started.set(true) }
            .doOnError { failure ->
                if (Fatals.fatalIn(failure) == null) {
                    logger.warn { "HTTP relay stream failed for $method $targetLabel: ${reasonOf(failure)}." }
                }
            }
            .doOnDiscard(DataBuffer::class.java, DataBufferUtils::release)
        return builder.body(BodyInserters.fromDataBuffers(guardedBody))
            .map { response -> UnstartedBodyResponse(response, rawBody, started) }
    }

    private fun newDeadline(): Deadline = when (timeout) {
        is RelayTimeout.Total -> TotalDeadline(timeout.duration)
        is RelayTimeout.PerRead -> PerReadDeadline(timeout.duration)
    }

    private fun declaresBody(headers: HttpHeaders): Boolean =
        headers.contentLength > 0 || !headers.getFirst(HttpHeaders.TRANSFER_ENCODING).isNullOrBlank()

    private fun hasNoResponseBody(method: HttpMethod, status: HttpStatusCode): Boolean =
        method == HttpMethod.HEAD ||
            status.isSameCodeAs(HttpStatus.NO_CONTENT) ||
            status.isSameCodeAs(HttpStatus.NOT_MODIFIED)

    /** One request as the relay sends it: its [effect], decided before it is sent, and the [deadline] it is under. */
    private class Relayed(
        val method: HttpMethod,
        val targetLabel: String,
        val effect: Effect,
        val deadline: Deadline,
    )

    /** What a request that reached the upstream and was not answered may have left behind there. */
    private enum class Effect {
        /** Nothing: a read. */
        NONE,

        /** A command's commit, which sending it again with the request id it carried settles. */
        COMMAND,

        /** A write that carried no request id, so no retry tells what came of it. */
        WRITE,
    }

    private interface Deadline {
        fun <T : Any> boundHead(mono: Mono<T>): Mono<T>
        fun boundBody(flux: Flux<DataBuffer>): Flux<DataBuffer>
    }

    private class TotalDeadline(duration: Duration) : Deadline {
        private val deadlineNanos: Long = System.nanoTime() + duration.toNanos()

        private fun remaining(): Mono<Long> {
            val leftNanos = deadlineNanos - System.nanoTime()
            return if (leftNanos <= 0L) {
                Mono.error(TimeoutException("The upstream service timed out."))
            } else {
                Mono.delay(Duration.ofNanos(leftNanos))
            }
        }

        override fun <T : Any> boundHead(mono: Mono<T>): Mono<T> = mono.timeout(Mono.defer(::remaining))

        override fun boundBody(flux: Flux<DataBuffer>): Flux<DataBuffer> =
            flux.timeout(Mono.defer(::remaining)) { Mono.defer(::remaining) }
    }

    private class PerReadDeadline(private val duration: Duration) : Deadline {
        override fun <T : Any> boundHead(mono: Mono<T>): Mono<T> = mono.timeout(duration)

        override fun boundBody(flux: Flux<DataBuffer>): Flux<DataBuffer> = flux.timeout(duration)
    }

    companion object {
        /** Maximum bytes buffered for a `DELETE` request declaring a body (256 KiB). */
        const val MAX_DELETE_BODY_BYTES: Int = 256 * 1024

        private const val HTTP_CONTENT_TOO_LARGE = 413
        private const val MAX_CAUSE_DEPTH = 16
        private const val UNKNOWN_COMMAND_DETAIL =
            "The upstream service did not answer, so whether the command committed is unknown: " +
                "send it again with the same request id."
        private const val UNKNOWN_WRITE_DETAIL =
            "The upstream service did not answer, so the outcome of this write is unknown. It carried no " +
                "${WowHeaders.REQUEST_ID}, so no retry is safe: check what it was to change before sending it again."
        private val EMPTY_BYTES: ByteArray = ByteArray(0)
        private val logger = KotlinLogging.logger {}

        /** The methods that only read, by RFC 9110. */
        private val READ_METHODS: Set<HttpMethod> = setOf(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS)

        /** The methods sent again once when their connection was reset. */
        private val RESENT_METHODS: Set<HttpMethod> = setOf(HttpMethod.GET, HttpMethod.HEAD)

        private val RESET_MESSAGES: List<String> = listOf("Connection reset", "Broken pipe")

        /** The whole message of Reactor Netty's [AbortedException.beforeSend]. */
        private const val CLOSED_BEFORE_SEND = "Connection has been closed BEFORE send operation"

        /**
         * What a request of [method] to [target] may leave behind. The request id among its [forwarded] headers decides
         * before the path does: a command may be named `query`, and its route then ends as a query's.
         */
        private fun effectOf(method: HttpMethod, forwarded: HttpHeaders, target: URI): Effect = when {
            method in READ_METHODS -> Effect.NONE
            !forwarded.getFirst(WowHeaders.REQUEST_ID).isNullOrBlank() -> Effect.COMMAND
            method == HttpMethod.POST && isQueryRoute(target) -> Effect.NONE
            else -> Effect.WRITE
        }

        private fun isQueryRoute(target: URI): Boolean =
            target.rawPath.orEmpty().split('/').lastOrNull { it.isNotEmpty() } == QueryRoutes.SEGMENT

        /**
         * Whether [failure] proves that the request was never sent: no connection was made (refused, no route, an
         * unknown host, or Netty's connect timeout, a [ConnectException] too), or it was closed before the send. Any
         * other failure proves nothing.
         */
        private fun isUnsent(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any { cause ->
                cause is ConnectException || cause is NoRouteToHostException || cause is UnknownHostException ||
                    isClosedBeforeSend(cause)
            }

        /**
         * Whether [cause] is Reactor Netty's [AbortedException.beforeSend], known by its message alone, the whole of
         * it: any other may come of a request sent in part.
         */
        private fun isClosedBeforeSend(cause: Throwable): Boolean =
            cause is AbortedException && cause.message == CLOSED_BEFORE_SEND

        /** Whether [failure] is a connection the upstream reset or broke, as the socket or Reactor Netty says it. */
        private fun isConnectionReset(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any { cause ->
                (cause is IOException || cause is AbortedException) && saysReset(cause)
            }

        /** The JDK's transport says "Connection reset" alone, which Reactor Netty's own check leaves out. */
        private fun saysReset(failure: Throwable): Boolean =
            RESET_MESSAGES.any { failure.message.orEmpty().contains(it, ignoreCase = true) }

        /** Whether [failure] or any cause within [MAX_CAUSE_DEPTH] is a timeout exception. */
        fun isTimeout(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any { cause ->
                cause is TimeoutException || isNettyTimeout(cause.javaClass)
            }

        private fun isNettyTimeout(type: Class<*>): Boolean =
            generateSequence<Class<*>>(type) { it.superclass }.any {
                it.name == "io.netty.handler.timeout.TimeoutException"
            }

        /** Redacted failure reason (class, HTTP status, or JSON line/column) quoting nothing from upstream bodies. */
        fun reasonOf(failure: Throwable): String {
            val json = generateSequence(failure) { it.cause }
                .take(MAX_CAUSE_DEPTH)
                .filterIsInstance<JacksonException>()
                .firstOrNull()
            return when {
                json != null -> "${json.javaClass.name}${whereOf(json)}"
                failure is WebClientResponseException -> "HTTP ${failure.statusCode.value()}"
                else -> failure.javaClass.name
            }
        }

        private fun whereOf(json: JacksonException): String =
            json.location?.takeIf { it.lineNr > 0 }?.let { " (line ${it.lineNr}, column ${it.columnNr})" }.orEmpty()

        @Suppress("UNCHECKED_CAST")
        internal fun cancelDiscardedEntity(entity: ResponseEntity<*>) {
            val body = entity.body as? Flux<DataBuffer> ?: return
            cancelBody(body)
        }

        internal fun cancelBody(body: Flux<DataBuffer>) {
            body.subscribe(CancelSubscriber)
        }
    }
}

private object CancelSubscriber : CoreSubscriber<DataBuffer> {
    override fun onSubscribe(s: Subscription) = s.cancel()

    override fun onNext(t: DataBuffer) {
        DataBufferUtils.release(t)
    }

    override fun onError(t: Throwable) {
        Fatals.fatalIn(t)?.let { throw it }
    }

    override fun onComplete() = Unit
}

/**
 * Ensures an upstream response body is subscribed and cancelled if the response is discarded before `writeTo`, or if
 * `writeTo` terminates before subscribing to the body, releasing any buffers and stopping the upstream read.
 */
private class UnstartedBodyResponse(
    private val delegate: ServerResponse,
    private val upstreamBody: Flux<DataBuffer>,
    private val started: AtomicBoolean,
) : ServerResponse by delegate, DiscardableResponse {
    override fun discardBody() {
        if (started.compareAndSet(false, true)) {
            HttpRelay.cancelBody(upstreamBody)
        }
    }

    override fun writeTo(exchange: ServerWebExchange, context: ServerResponse.Context): Mono<Void> =
        Mono.usingWhen(
            Mono.just(upstreamBody),
            { delegate.writeTo(exchange, context) },
            { Mono.fromRunnable<Void>(::discardBody) },
            { _, _ -> Mono.fromRunnable<Void>(::discardBody) },
            { Mono.fromRunnable<Void>(::discardBody) },
        )
}
