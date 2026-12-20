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

package me.ahoo.wow.http.command

import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufOutputStream
import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.util.AsciiString
import io.netty.util.concurrent.FastThreadLocal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.SecurityHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.AnonymousCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.serviceRefused
import me.ahoo.wow.http.ops.refuseConfinedJobCommand
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.reactivestreams.Subscription
import org.springframework.core.ParameterizedTypeReference
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRange
import org.springframework.http.MediaType
import org.springframework.http.codec.HttpMessageReader
import org.springframework.http.codec.multipart.Part
import org.springframework.http.server.RequestPath
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.util.CollectionUtils
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.WebDataBinder
import org.springframework.web.reactive.accept.ApiVersionStrategy
import org.springframework.web.reactive.function.BodyExtractor
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebSession
import org.springframework.web.util.UriBuilder
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.CoreSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.MonoSink
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import reactor.util.context.Context
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.Charset
import java.security.Principal
import java.util.Locale
import java.util.Optional
import java.util.OptionalLong
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders
import io.netty.handler.codec.http.HttpMethod as NettyHttpMethod

/**
 * Thrown by [NettyServerRequestAdapter] when a custom [CallerResolver] accesses a WebFlux exchange-backed feature
 * (`exchange()`, `session()`, `principal()`, body/form/multipart readers). Caught by [FastCommandHandler] before the
 * request body is read so the host can latch the fast path off and delegate cleanly to WebFlux.
 */
@InternalWowApi
class ExchangeRequiredException : RuntimeException("WebFlux ServerWebExchange is required.", null, false, false)

/**
 * Direct Reactor Netty handler for standard public JSON command routes: bypasses Spring WebFlux's
 * `ReactorServerHttpRequest` (`URI.create`), `DefaultServerWebExchange`, `WebFilterChain`, `RouterFunctionMapping`,
 * `DefaultServerRequest`, `DataBuffer` wrap/release, and `ServerResponse` pipeline while preserving 100% semantic parity
 * with `wowRoutes` + [CommandHandler] + [PublicRequests] + [SecurityHeaders].
 *
 * Non-command routes, SSE (`Accept: text/event-stream`), query/matrix/percent-encoded paths, malformed/forbidden `Wow-*`
 * headers, unsupported `Accept`/`Content-Type`, and disallowed operational commands return `false` from [matches] in
 * ~15-30 ns so Reactor Netty falls through to the standard WebFlux `ReactorHttpHandlerAdapter`.
 */
@InternalWowApi
class FastCommandHandler(
    manifest: Manifest,
    private val gateway: CommandGateway,
    private val callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    private val options: WowHttpOptions = WowHttpOptions(),
    private val scope: CoroutineScope,
    mappers: List<ProblemMapper> = emptyList(),
    private val maxInMemorySize: Int = DEFAULT_MAX_IN_MEMORY_SIZE,
    directCaller: ((NettyHttpHeaders) -> Caller?)? = null,
    private val contextContributor: (NettyHttpHeaders) -> CoroutineContext = { EmptyCoroutineContext },
    private val onExchangeRequired: () -> Unit = {},
    private val fallback: (HttpServerRequest, HttpServerResponse) -> Mono<Void> = { _, _ ->
        Mono.error(IllegalStateException("No WebFlux fallback configured for FastCommandHandler."))
    },
) {
    private val statuses = ErrorStatuses(manifest, options.errorStatuses)
    private val problems = FailureProblems.of(manifest, statuses, mappers)
    private val requestHeaders = RequestHeaders(statuses, publicPort = true, clientFacts = options.clientFacts)
    private val spaceHeaderAscii = AsciiString.cached(options.spaceHeader)

    private val postRoutes: Map<String, Map<String, AggregateBucket>>
    private val deleteRoutes: Map<String, Map<String, AggregateBucket>>
    private val knownWowIndex: Map<CharSequence, Int>

    private val effectiveDirectCaller: ((NettyHttpHeaders) -> Caller?)? = when {
        directCaller != null -> directCaller
        callerResolver === CallerResolver.ANONYMOUS -> {
            val anonymous = callerResolver as AnonymousCallerResolver
            {
                anonymous.warnOnce()
                Caller.ANONYMOUS
            }
        }
        else -> null
    }

    private val matchedSlot = object : FastThreadLocal<MatchedSlot>() {
        override fun initialValue(): MatchedSlot = MatchedSlot()
    }

    init {
        val compiled = compileCommandRoutes(manifest)
        postRoutes = compiled.post
        deleteRoutes = compiled.delete
        knownWowIndex = buildKnownWowIndex(options)
    }

    /**
     * Fast-reject predicate invoked by `HttpServerRoutes`. Caches the matched [CommandTarget] and aggregate id in a
     * thread-local [MatchedSlot] so the immediately following [handle] call performs zero double-matching.
     */
    fun matches(request: HttpServerRequest): Boolean {
        val method = request.method()
        val isPost = when (method) {
            NettyHttpMethod.POST -> true
            NettyHttpMethod.DELETE -> false
            else -> return false
        }
        val match = matchUri(request.uri(), if (isPost) postRoutes else deleteRoutes) ?: return false
        val target = match.target
        if (target.operational && !gateway.decidesOperational) {
            return false
        }
        if (!screenHeaders(request.requestHeaders(), isPost, target.operational)) {
            return false
        }
        matchedSlot.get().set(request, target, match.aggregateId)
        return true
    }

    /** Executes a matched public command request directly on Reactor Netty. */
    fun handle(request: HttpServerRequest, response: HttpServerResponse): Mono<Void> {
        val slot = matchedSlot.get()
        val target: CommandTarget
        val aggregateId: String?
        if (slot.request === request && slot.target != null) {
            target = slot.target!!
            aggregateId = slot.aggregateId
            slot.clear()
        } else {
            slot.clear()
            val rematched = rematch(request) ?: return fallback(request, response)
            target = rematched.target
            aggregateId = rematched.aggregateId
        }

        val headers = request.requestHeaders()
        val scopeLines = joinedHeader(headers, WOW_SCOPE_ASCII)
        val syncCaller = effectiveDirectCaller
        return if (syncCaller != null) {
            handleDirectCaller(request, response, target, aggregateId, headers, scopeLines, syncCaller)
        } else {
            handleCustomCaller(request, response, target, aggregateId, headers, scopeLines)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handleDirectCaller(
        request: HttpServerRequest,
        response: HttpServerResponse,
        target: CommandTarget,
        aggregateId: String?,
        headers: NettyHttpHeaders,
        scopeLines: String?,
        syncCaller: (NettyHttpHeaders) -> Caller?,
    ): Mono<Void> {
        val verifiedCaller: Caller
        val parsedScope: ScopeHeader.QueryTarget?
        val expectedVersion: Int?
        val hasIfMatch: Boolean
        try {
            verifiedCaller = verifyCaller(headers, syncCaller(headers))
            parsedScope = parseScope(scopeLines)
            statuses.refuseConfinedJobCommand(gateway, target, target.id ?: aggregateId, verifiedCaller)
            val ifMatchLines = joinedHeader(headers, IF_MATCH_ASCII)
            hasIfMatch = ifMatchLines != null
            expectedVersion = requestHeaders.expectedVersion(ifMatchLines, target.context, target.creates)
            checkContentLength(headers)
        } catch (failure: Exception) {
            return sendProblem(response, problems.problemOf(failure))
        }

        return Mono.create<PreparedResponse> { sink ->
            val cancelled = AtomicBoolean(false)
            val activeJob = AtomicReference<Job?>(null)
            val subscriber = ByteBufBodySubscriber(
                maxInMemorySize = maxInMemorySize,
                onBytes = { bodyBytes ->
                    if (!cancelled.get()) {
                        dispatchCommand(
                            sink = sink,
                            request = request,
                            headers = headers,
                            target = target,
                            aggregateId = aggregateId,
                            caller = verifiedCaller,
                            scopeLines = scopeLines,
                            parsedScope = parsedScope,
                            expectedVersion = expectedVersion,
                            hasIfMatch = hasIfMatch,
                            bodyBytes = bodyBytes,
                            cancelled = cancelled,
                            activeJob = activeJob,
                        )
                    }
                },
                onFailure = { error ->
                    if (!cancelled.get()) {
                        sink.success(problemResponse(problems.problemOf(error)))
                    }
                },
            )
            sink.onCancel {
                cancelled.set(true)
                subscriber.cancel()
                activeJob.getAndSet(null)?.cancel()
            }
            request.receive().subscribe(subscriber)
        }.flatMap { prepared -> sendPrepared(response, prepared) }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun dispatchCommand(
        sink: MonoSink<PreparedResponse>,
        request: HttpServerRequest,
        headers: NettyHttpHeaders,
        target: CommandTarget,
        aggregateId: String?,
        caller: Caller,
        scopeLines: String?,
        parsedScope: ScopeHeader.QueryTarget?,
        expectedVersion: Int?,
        hasIfMatch: Boolean,
        bodyBytes: ByteArray,
        cancelled: AtomicBoolean,
        activeJob: AtomicReference<Job?>,
    ) {
        val command: ServerCommandRequest
        val extraContext: CoroutineContext
        try {
            command = buildCommand(
                request = request,
                headers = headers,
                target = target,
                aggregateId = aggregateId,
                caller = caller,
                scopeLines = scopeLines,
                parsedScope = parsedScope,
                expectedVersion = expectedVersion,
                bodyBytes = bodyBytes,
            )
            extraContext = contextContributor(headers)
        } catch (failure: Exception) {
            sink.success(problemResponse(problems.problemOf(failure)))
            return
        }

        val job = scope.launch(extraContext, start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = gateway.execute(command)
                sink.success(resultResponse(result, hasIfMatch))
            } catch (cancel: CancellationException) {
                if (!cancelled.get()) {
                    sink.error(cancel)
                }
            } catch (failure: Exception) {
                sink.success(problemResponse(problems.problemOf(failure)))
            } catch (error: Throwable) {
                sink.error(error)
            }
        }
        activeJob.set(job)
        if (cancelled.get()) {
            activeJob.getAndSet(null)?.cancel()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handleCustomCaller(
        request: HttpServerRequest,
        response: HttpServerResponse,
        target: CommandTarget,
        aggregateId: String?,
        headers: NettyHttpHeaders,
        scopeLines: String?,
    ): Mono<Void> = Mono.create<ExecutionOutcome> { sink ->
        val cancelled = AtomicBoolean(false)
        val extraContext = contextContributor(headers)
        val job = scope.launch(extraContext, start = CoroutineStart.UNDISPATCHED) {
            try {
                val adapter = NettyServerRequestAdapter(request, target.idVariable, aggregateId)
                val caller = try {
                    callerResolver.resolve(adapter)
                } catch (_: ExchangeRequiredException) {
                    onExchangeRequired()
                    sink.success(DelegateToFallback)
                    return@launch
                }
                val verifiedCaller = verifyCaller(headers, caller)
                val parsedScope = parseScope(scopeLines)
                statuses.refuseConfinedJobCommand(gateway, target, target.id ?: aggregateId, verifiedCaller)
                val ifMatchLines = joinedHeader(headers, IF_MATCH_ASCII)
                val expectedVersion = requestHeaders.expectedVersion(ifMatchLines, target.context, target.creates)
                checkContentLength(headers)
                val bodyBytes = awaitBoundedBody(request, maxInMemorySize)
                val command = buildCommand(
                    request = request,
                    headers = headers,
                    target = target,
                    aggregateId = aggregateId,
                    caller = verifiedCaller,
                    scopeLines = scopeLines,
                    parsedScope = parsedScope,
                    expectedVersion = expectedVersion,
                    bodyBytes = bodyBytes,
                )
                val result = gateway.execute(command)
                sink.success(resultResponse(result, ifMatchLines != null))
            } catch (cancel: CancellationException) {
                if (!cancelled.get()) {
                    sink.error(cancel)
                }
            } catch (failure: Exception) {
                sink.success(problemResponse(problems.problemOf(failure)))
            } catch (error: Throwable) {
                sink.error(error)
            }
        }
        sink.onCancel {
            cancelled.set(true)
            job.cancel()
        }
    }.flatMap { outcome ->
        if (outcome === DelegateToFallback) {
            fallback(request, response)
        } else {
            sendPrepared(response, outcome as PreparedResponse)
        }
    }

    private fun buildCommand(
        request: HttpServerRequest,
        headers: NettyHttpHeaders,
        target: CommandTarget,
        aggregateId: String?,
        caller: Caller,
        scopeLines: String?,
        parsedScope: ScopeHeader.QueryTarget?,
        expectedVersion: Int?,
        bodyBytes: ByteArray,
    ): ServerCommandRequest {
        val targetScope = when {
            parsedScope == null -> null
            parsedScope.crossTenant == null -> parsedScope.targetScope
            else -> requestHeaders.targetFromLines(scopeLines)
        }
        val requestId = requestHeaders.requestId(options.requestIdHeaders) { headers.get(it)?.trim() }
        val facts = requestHeaders.facts(options.requestFacts, request.remoteAddress()) { headers.get(it)?.trim() }
        val wait = requestHeaders.wait(
            headers.get(WOW_WAIT_ASCII),
            headers.get(WOW_WAIT_TIMEOUT_ASCII),
            gateway.defaultWaitTimeout(target.context),
        )
        return ServerCommandRequest(
            context = target.context,
            aggregate = target.aggregate,
            command = target.command,
            body = CommandBody.Bytes(if (bodyBytes.isEmpty()) EMPTY_BODY else bodyBytes),
            caller = caller,
            aggregateId = target.id ?: aggregateId,
            targetScope = targetScope,
            requestId = requestId,
            expectedVersion = expectedVersion,
            headers = facts,
            wait = wait,
            trace = traceOf(headers),
            call = null,
            frameworkRequestId = false,
        )
    }

    private fun verifyCaller(headers: NettyHttpHeaders, caller: Caller?): Caller {
        if (caller == null) {
            throw ProblemException(
                statuses.problemOf(
                    FrameworkCodes.AUTH_UNAUTHENTICATED,
                    "The request carries no credentials accepted here.",
                ),
            )
        }
        val forbidden = when {
            caller.service -> serviceRefused(caller)
            else -> Caller.reservedSubjectRefusal(caller)
                ?: options.platformRoles.refusalOf(caller)
                ?: spaceRefusal(headers, caller)
        }
        if (forbidden != null) {
            throw ProblemException(statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, forbidden))
        }
        return caller
    }

    /**
     * What the request's `Wow-Scope` [lines] name; one that does not parse is refused as the public port's filter
     * refuses it, and as there once the caller is known, so that without credentials no path is told from another.
     */
    private fun parseScope(lines: String?): ScopeHeader.QueryTarget? = try {
        lines?.let(ScopeHeader::parseQuery)
    } catch (invalid: IllegalArgumentException) {
        throw ProblemException(statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, invalid.message!!))
    }

    private fun spaceRefusal(headers: NettyHttpHeaders, caller: Caller): String? {
        val space = headers.get(spaceHeaderAscii)?.trim() ?: return null
        return if (space != caller.scope.spaceId) "The caller does not act in space '$space'." else null
    }

    private fun checkContentLength(headers: NettyHttpHeaders) {
        if (maxInMemorySize < 0) return
        val raw = headers.get(HttpHeaderNames.CONTENT_LENGTH) ?: return
        val declared = raw.trim().toLongOrNull() ?: return
        if (declared > maxInMemorySize) {
            throw DataBufferLimitException("Exceeded limit on max bytes to buffer : $maxInMemorySize")
        }
    }

    private fun resultResponse(result: CommandResult, ifMatch: Boolean): PreparedResponse {
        if (result.status != CommandResult.Status.SUCCEEDED) {
            return problemResponse(statuses.problemOf(result, ifMatch))
        }
        val status = if (result.hop.stage == Stage.ACCEPTED) HttpResponseStatus.ACCEPTED else HttpResponseStatus.OK
        return PreparedResponse(status, APPLICATION_JSON, bytes = null, result = result, retryAfterSeconds = null)
    }

    private fun problemResponse(problem: Problem): PreparedResponse = PreparedResponse(
        status = HttpResponseStatus.valueOf(problem.status),
        contentType = APPLICATION_PROBLEM_JSON,
        bytes = problem.body(),
        result = null,
        retryAfterSeconds = problem.retryAfterHeader,
    )

    private fun sendProblem(response: HttpServerResponse, problem: Problem): Mono<Void> =
        sendPrepared(response, problemResponse(problem))

    private fun sendPrepared(response: HttpServerResponse, prepared: PreparedResponse): Mono<Void> {
        val result = prepared.result ?: return sendBuffer(response, prepared, Unpooled.wrappedBuffer(checkNotNull(prepared.bytes)))
        return Mono.defer { sendResult(response, prepared, result) }
    }

    @Suppress("TooGenericExceptionCaught") // Unserializable result payloads degrade to a Problem response.
    private fun sendResult(
        response: HttpServerResponse,
        prepared: PreparedResponse,
        result: CommandResult,
    ): Mono<Void> {
        val buf = response.alloc()?.buffer(INITIAL_RESPONSE_CAPACITY) ?: Unpooled.buffer(INITIAL_RESPONSE_CAPACITY)
        try {
            HttpJson.writeCommandResult(result, ByteBufOutputStream(buf))
        } catch (failure: Exception) {
            if (buf.refCnt() > 0) buf.release()
            return sendProblem(response, problems.problemOf(failure))
        } catch (error: Throwable) {
            if (buf.refCnt() > 0) buf.release()
            throw error
        }
        return sendBuffer(response, prepared, buf)
    }

    @Suppress("TooGenericExceptionCaught") // Release pooled buffer if sendObject throws synchronously.
    private fun sendBuffer(response: HttpServerResponse, prepared: PreparedResponse, buf: ByteBuf): Mono<Void> = try {
        response.status(prepared.status)
        val headers = response.responseHeaders()
        headers.set(HttpHeaderNames.CONTENT_TYPE, prepared.contentType)
        headers.setInt(HttpHeaderNames.CONTENT_LENGTH, buf.readableBytes())
        if (prepared.retryAfterSeconds != null) {
            headers.set(HttpHeaderNames.RETRY_AFTER, prepared.retryAfterSeconds.toString())
        }
        applySecurityHeaders(headers)
        response.sendObject(buf).then()
    } catch (error: Throwable) {
        if (buf.refCnt() > 0) buf.release()
        throw error
    }

    private fun rematch(request: HttpServerRequest): RouteMatch? {
        val method = request.method()
        val isPost = when (method) {
            NettyHttpMethod.POST -> true
            NettyHttpMethod.DELETE -> false
            else -> return null
        }
        val match = matchUri(request.uri(), if (isPost) postRoutes else deleteRoutes) ?: return null
        if (match.target.operational && !gateway.decidesOperational) return null
        if (!screenHeaders(request.requestHeaders(), isPost, match.target.operational)) return null
        return match
    }

    private fun screenHeaders(headers: NettyHttpHeaders, isPost: Boolean, operational: Boolean): Boolean {
        var seenWowMask = 0L
        var acceptCount = 0
        var contentTypeCount = 0
        var hasBodyOnDelete = false
        val iterator = headers.iteratorCharSequence()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val name = entry.key
            val value = entry.value
            when {
                startsWithWowPrefix(name) -> {
                    seenWowMask = checkWowHeader(headers, name, seenWowMask)
                    if (seenWowMask == REJECTED_MASK) return false
                }
                AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.ACCEPT) -> {
                    if (!isSingleAllowed(acceptCount++, value, Negotiation::isPlainJsonOrAny)) return false
                }
                AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.CONTENT_TYPE) -> {
                    if (!isSingleAllowed(contentTypeCount++, value, Negotiation::isFastJsonContentType)) return false
                }
                !isPost && announcesBodyOnDelete(name, value) -> hasBodyOnDelete = true
                isOperationalIfMatch(operational, name) -> return false
            }
        }
        return contentTypeCount > 0 || (!isPost && !hasBodyOnDelete)
    }

    private inline fun isSingleAllowed(
        previousCount: Int,
        value: CharSequence,
        predicate: (CharSequence) -> Boolean,
    ): Boolean = previousCount == 0 && predicate(value)

    private fun isOperationalIfMatch(operational: Boolean, name: CharSequence): Boolean =
        operational && AsciiString.contentEqualsIgnoreCase(name, IF_MATCH_ASCII)

    private fun announcesBodyOnDelete(name: CharSequence, value: CharSequence): Boolean = when {
        AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.CONTENT_LENGTH) -> isPositiveOrInvalidLength(value)
        AsciiString.contentEqualsIgnoreCase(name, HttpHeaderNames.TRANSFER_ENCODING) -> true
        else -> false
    }

    private fun checkWowHeader(headers: NettyHttpHeaders, name: CharSequence, seenMask: Long): Long {
        val idx = knownWowIndex[name] ?: return REJECTED_MASK
        if (idx < 0) return seenMask
        if (idx < Long.SIZE_BITS - 1) {
            val bit = 1L shl idx
            return if ((seenMask and bit) != 0L) REJECTED_MASK else seenMask or bit
        }
        return if (headers.getAll(name).size > 1) REJECTED_MASK else seenMask
    }

    private sealed interface ExecutionOutcome

    private data object DelegateToFallback : ExecutionOutcome

    private class PreparedResponse(
        val status: HttpResponseStatus,
        val contentType: AsciiString,
        val bytes: ByteArray?,
        val result: CommandResult?,
        val retryAfterSeconds: Long?,
    ) : ExecutionOutcome

    private class MatchedSlot {
        var request: HttpServerRequest? = null
        var target: CommandTarget? = null
        var aggregateId: String? = null

        fun set(request: HttpServerRequest, target: CommandTarget, aggregateId: String?) {
            this.request = request
            this.target = target
            this.aggregateId = aggregateId
        }

        fun clear() {
            request = null
            target = null
            aggregateId = null
        }
    }

    private class RouteMatch(
        val target: CommandTarget,
        val aggregateId: String?,
    )

    private class AggregateBucket(
        var twoSegTarget: CommandTarget? = null,
        var threeSegById: CommandTarget? = null,
        var threeSegStatic: HashMap<String, CommandTarget>? = null,
        var fourSegById: HashMap<String, CommandTarget>? = null,
    )

    private class CompiledRoutes(
        val post: Map<String, Map<String, AggregateBucket>>,
        val delete: Map<String, Map<String, AggregateBucket>>,
    )

    internal companion object {
        /** Spring WebFlux's default `ByteArrayDecoder.maxInMemorySize` (256 KiB). */
        internal const val DEFAULT_MAX_IN_MEMORY_SIZE: Int = 256 * 1024

        private const val SCOPE_HEADER_INDEX = -1
        private const val REJECTED_MASK = -1L
        private const val INITIAL_MULTI_CHUNK_CAPACITY = 256
        private const val INITIAL_RESPONSE_CAPACITY = 256
        private const val TRACESTATE = "tracestate"
        private const val BAGGAGE = "baggage"

        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_BODY = "{}".toByteArray()

        private val APPLICATION_JSON = AsciiString.cached(MediaType.APPLICATION_JSON_VALUE)
        private val APPLICATION_PROBLEM_JSON = AsciiString.cached(MediaType.APPLICATION_PROBLEM_JSON_VALUE)

        private val WOW_SCOPE_ASCII = AsciiString.cached(WowHeaders.SCOPE)
        private val WOW_WAIT_ASCII = AsciiString.cached(WowHeaders.WAIT)
        private val WOW_WAIT_TIMEOUT_ASCII = AsciiString.cached(WowHeaders.WAIT_TIMEOUT)
        private val IF_MATCH_ASCII = AsciiString.cached(WowHeaders.IF_MATCH)
        private val TRACEPARENT_ASCII = AsciiString.cached(CommandHandler.TRACEPARENT)
        private val TRACESTATE_ASCII = AsciiString.cached(TRACESTATE)
        private val BAGGAGE_ASCII = AsciiString.cached(BAGGAGE)

        private val X_CONTENT_TYPE_OPTIONS = AsciiString.cached(SecurityHeaders.CONTENT_TYPE_OPTIONS)
        private val NOSNIFF = AsciiString.cached(SecurityHeaders.CONTENT_TYPE_OPTIONS_VALUE)
        private val X_FRAME_OPTIONS = AsciiString.cached(SecurityHeaders.FRAME_OPTIONS)
        private val DENY = AsciiString.cached(SecurityHeaders.FRAME_OPTIONS_VALUE)
        private val REFERRER_POLICY = AsciiString.cached(SecurityHeaders.REFERRER_POLICY)
        private val NO_REFERRER = AsciiString.cached(SecurityHeaders.REFERRER_POLICY_VALUE)
        private val CONTENT_SECURITY_POLICY = AsciiString.cached(SecurityHeaders.CONTENT_SECURITY_POLICY)
        private val DEFAULT_CSP = AsciiString.cached(SecurityHeaders.CONTENT_SECURITY_POLICY_VALUE)

        private val PLAIN_VARIABLE = Regex("\\{[A-Za-z_][A-Za-z0-9_]*}")

        private val CANCELLED_SUBSCRIPTION = object : Subscription {
            override fun request(n: Long) = Unit
            override fun cancel() = Unit
        }

        private fun applySecurityHeaders(headers: NettyHttpHeaders) {
            headers.set(X_CONTENT_TYPE_OPTIONS, NOSNIFF)
            headers.set(X_FRAME_OPTIONS, DENY)
            headers.set(REFERRER_POLICY, NO_REFERRER)
            headers.set(CONTENT_SECURITY_POLICY, DEFAULT_CSP)
        }

        private fun joinedHeader(headers: NettyHttpHeaders, name: AsciiString): String? {
            if (!headers.contains(name)) return null
            return RequestHeaders.joinLines(headers.getAll(name))
        }

        private fun traceOf(headers: NettyHttpHeaders): Map<String, String> {
            val parent = headers.get(TRACEPARENT_ASCII) ?: return emptyMap()
            val state = headers.get(TRACESTATE_ASCII)
            val baggage = headers.get(BAGGAGE_ASCII)
            if (state == null && baggage == null) {
                return mapOf(CommandHandler.TRACEPARENT to parent)
            }
            return buildMap(3) {
                put(CommandHandler.TRACEPARENT, parent)
                if (state != null) put(TRACESTATE, state)
                if (baggage != null) put(BAGGAGE, baggage)
            }
        }

        private fun startsWithWowPrefix(name: CharSequence): Boolean {
            if (name.length < PublicRequests.PREFIX.length) return false
            val c0 = name[0]
            val c1 = name[1]
            val c2 = name[2]
            return (c0 == 'W' || c0 == 'w') &&
                (c1 == 'O' || c1 == 'o') &&
                (c2 == 'W' || c2 == 'w') &&
                name[3] == '-'
        }

        private fun isPositiveOrInvalidLength(raw: CharSequence): Boolean {
            val value = raw.toString().trim().toLongOrNull() ?: return true
            return value != 0L
        }

        private fun buildKnownWowIndex(options: WowHttpOptions): Map<CharSequence, Int> {
            val known = PublicRequests.knownHeaders(options.requestFacts + options.requestIdHeaders)
            val map = TreeMap<CharSequence, Int>(CHAR_SEQUENCE_CASE_INSENSITIVE)
            var nextBit = 0
            for (header in known) {
                if (!header.startsWith(PublicRequests.PREFIX, ignoreCase = true)) continue
                if (!PublicRequests.isAllowedPublicWowHeader(header, known, options.spaceHeader)) continue
                if (header.equals(WowHeaders.SCOPE, ignoreCase = true)) {
                    map[header] = SCOPE_HEADER_INDEX
                } else {
                    map[header] = nextBit++
                }
            }
            return map
        }

        private val CHAR_SEQUENCE_CASE_INSENSITIVE = Comparator<CharSequence> { a, b ->
            val min = minOf(a.length, b.length)
            for (i in 0 until min) {
                val diff = a[i].lowercaseChar().code - b[i].lowercaseChar().code
                if (diff != 0) return@Comparator diff
            }
            a.length - b.length
        }

        private fun isDisallowedUriChar(ch: Char): Boolean = when (ch) {
            '?', ';', '%', '#' -> true
            else -> false
        }

        private fun matchUri(
            uri: String,
            table: Map<String, Map<String, AggregateBucket>>,
        ): RouteMatch? {
            val len = uri.length
            if (len < 4 || uri[0] != '/' || uri[len - 1] == '/') return null

            var slash1 = -1
            var slash2 = -1
            var slash3 = -1
            var slashCount = 0

            for (i in 1 until len) {
                val ch = uri[i]
                if (isDisallowedUriChar(ch)) return null
                if (ch != '/') continue
                if (uri[i - 1] == '/') return null
                when (slashCount++) {
                    0 -> slash1 = i
                    1 -> slash2 = i
                    2 -> slash3 = i
                    else -> return null
                }
            }
            if (slashCount == 0) return null
            return lookupBucket(uri, table, slashCount, slash1, slash2, slash3)
        }

        private fun lookupBucket(
            uri: String,
            table: Map<String, Map<String, AggregateBucket>>,
            slashCount: Int,
            slash1: Int,
            slash2: Int,
            slash3: Int,
        ): RouteMatch? {
            val len = uri.length
            val seg1End = if (slashCount == 1) len else slash2
            val aggMap = table[uri.substring(1, slash1)] ?: return null
            val bucket = aggMap[uri.substring(slash1 + 1, seg1End)] ?: return null

            return when (slashCount) {
                1 -> bucket.twoSegTarget?.let { RouteMatch(it, null) }
                2 -> {
                    val seg2 = uri.substring(slash2 + 1, len)
                    bucket.threeSegStatic?.get(seg2)?.let { RouteMatch(it, null) }
                        ?: bucket.threeSegById?.let { RouteMatch(it, seg2) }
                }
                3 -> {
                    val target = bucket.fourSegById?.get(uri.substring(slash3 + 1, len)) ?: return null
                    RouteMatch(target, uri.substring(slash2 + 1, slash3))
                }
                else -> null
            }
        }

        private fun compileCommandRoutes(manifest: Manifest): CompiledRoutes {
            val post = HashMap<String, HashMap<String, AggregateBucket>>()
            val delete = HashMap<String, HashMap<String, AggregateBucket>>()

            for (context in manifest.contexts) {
                for (aggregate in context.aggregates) {
                    for (command in aggregate.commands) {
                        if (command.internal) continue
                        for (route in command.routes) {
                            val idVariable = CommandRoutes.idVariable(route.path)
                            val target = if (command.system) {
                                systemTarget(context.name, aggregate.name, command.name, idVariable)
                            } else {
                                CommandTarget(
                                    context = context.name,
                                    aggregate = aggregate.name,
                                    command = command.name,
                                    idVariable = idVariable,
                                    creates = command.creation == Creation.REQUIRED,
                                    internal = false,
                                )
                            }
                            registerRoute(route.method, route.path, target, post, delete)
                        }
                    }
                }
            }
            for (context in manifest.contexts) {
                for (command in context.commands) {
                    for (route in command.routes) {
                        val idVariable = CommandRoutes.idVariable(route.path)
                        val target = systemTarget(context.name, null, command.name, idVariable)
                        registerRoute(route.method, route.path, target, post, delete)
                    }
                }
            }
            return CompiledRoutes(post, delete)
        }

        private fun registerRoute(
            method: String,
            path: String,
            target: CommandTarget,
            post: HashMap<String, HashMap<String, AggregateBucket>>,
            delete: HashMap<String, HashMap<String, AggregateBucket>>,
        ) {
            val table = when (method.uppercase(Locale.ROOT)) {
                CommandRoutes.POST -> post
                CommandRoutes.DELETE -> delete
                else -> return
            }
            if (!path.startsWith('/')) return
            val segments = path.substring(1).split('/')
            if (segments.size !in 2..4 || segments.any { it.isEmpty() }) return
            val seg0 = segments[0]
            val seg1 = segments[1]
            if (!isLiteralSegment(seg0) || !isLiteralSegment(seg1)) return

            val bucket = table
                .computeIfAbsent(seg0) { HashMap() }
                .computeIfAbsent(seg1) { AggregateBucket() }
            putRouteInBucket(bucket, segments, target)
        }

        private fun putRouteInBucket(bucket: AggregateBucket, segments: List<String>, target: CommandTarget) {
            when (segments.size) {
                2 -> if (target.idVariable == null && bucket.twoSegTarget == null) {
                    bucket.twoSegTarget = target
                }
                3 -> putThreeSegmentRoute(bucket, segments[2], target)
                4 -> putFourSegmentRoute(bucket, segments[2], segments[3], target)
            }
        }

        private fun putThreeSegmentRoute(bucket: AggregateBucket, seg2: String, target: CommandTarget) {
            when {
                isLiteralSegment(seg2) && target.idVariable == null -> {
                    val map = bucket.threeSegStatic ?: HashMap<String, CommandTarget>().also {
                        bucket.threeSegStatic = it
                    }
                    map.putIfAbsent(seg2, target)
                }
                isIdVariableSegment(seg2, target.idVariable) && bucket.threeSegById == null -> {
                    bucket.threeSegById = target
                }
            }
        }

        private fun putFourSegmentRoute(
            bucket: AggregateBucket,
            seg2: String,
            seg3: String,
            target: CommandTarget,
        ) {
            if (isIdVariableSegment(seg2, target.idVariable) && isLiteralSegment(seg3)) {
                val map = bucket.fourSegById ?: HashMap<String, CommandTarget>().also {
                    bucket.fourSegById = it
                }
                map.putIfAbsent(seg3, target)
            }
        }

        private fun isLiteralSegment(segment: String): Boolean =
            '{' !in segment && '}' !in segment && '*' !in segment && ':' !in segment

        private fun isIdVariableSegment(segment: String, idVariable: String?): Boolean =
            idVariable != null && PLAIN_VARIABLE.matches(segment) && segment == "{$idVariable}"

        private fun systemTarget(
            context: String,
            aggregate: String?,
            name: String,
            idVariable: String?,
        ): CommandTarget = when {
            name == SnapshotRebuilds.REBUILD_SNAPSHOT -> CommandTarget(
                context = context,
                aggregate = SnapshotRebuilds.AGGREGATE,
                command = name,
                idVariable = null,
                id = checkNotNull(aggregate),
            )
            name in ScheduleJobs.COMMANDS -> CommandTarget(
                context = context,
                aggregate = ScheduleJobs.AGGREGATE,
                command = name,
                idVariable = idVariable,
            )
            else -> CommandTarget(
                context = context,
                aggregate = checkNotNull(aggregate) { "The system command $name has no aggregate." },
                command = name,
                idVariable = idVariable,
            )
        }

        private suspend fun awaitBoundedBody(request: HttpServerRequest, maxInMemorySize: Int): ByteArray =
            suspendCancellableCoroutine { continuation ->
                val subscriber = ByteBufBodySubscriber(
                    maxInMemorySize = maxInMemorySize,
                    onBytes = { bytes -> continuation.resume(bytes) },
                    onFailure = { error -> continuation.resumeWithException(error) },
                )
                continuation.invokeOnCancellation { subscriber.cancel() }
                request.receive().subscribe(subscriber)
            }

        /**
         * Direct [CoreSubscriber] on Reactor Netty's [HttpServerRequest.receive]: copies single-chunk payloads
         * directly into a `ByteArray` without `DataBuffer` wrapping or `Flux.handle`/`Mono.then` operators while
         * enforcing [maxInMemorySize]. Does not release incoming [ByteBuf]s because Reactor Netty's `FluxReceive`
         * releases each buffer after `onNext` returns.
         */
        private class ByteBufBodySubscriber(
            private val maxInMemorySize: Int,
            private val onBytes: (ByteArray) -> Unit,
            private val onFailure: (Throwable) -> Unit,
        ) : CoreSubscriber<ByteBuf> {
            private val subscription = AtomicReference<Subscription?>()
            private var single: ByteArray? = null
            private var stream: ByteArrayOutputStream? = null
            private var total = 0L
            private var done = false

            override fun currentContext(): Context = Context.empty()

            override fun onSubscribe(s: Subscription) {
                if (subscription.compareAndSet(null, s)) {
                    s.request(Long.MAX_VALUE)
                } else {
                    s.cancel()
                }
            }

            override fun onNext(buf: ByteBuf) {
                if (done) return
                val readable = buf.readableBytes()
                if (readable == 0) return
                total += readable
                if (maxInMemorySize >= 0 && total > maxInMemorySize) {
                    done = true
                    cancel()
                    onFailure(DataBufferLimitException("Exceeded limit on max bytes to buffer : $maxInMemorySize"))
                    return
                }
                val first = single
                val existingStream = stream
                if (first == null && existingStream == null) {
                    val chunk = ByteArray(readable)
                    buf.getBytes(buf.readerIndex(), chunk)
                    single = chunk
                } else {
                    val out = existingStream ?: ByteArrayOutputStream(
                        (first!!.size + readable).coerceAtLeast(INITIAL_MULTI_CHUNK_CAPACITY),
                    ).also {
                        it.write(first)
                        single = null
                        stream = it
                    }
                    buf.getBytes(buf.readerIndex(), out, readable)
                }
            }

            override fun onError(t: Throwable) {
                if (done) return
                done = true
                onFailure(t)
            }

            override fun onComplete() {
                if (done) return
                done = true
                onBytes(stream?.toByteArray() ?: single ?: EMPTY_BYTES)
            }

            fun cancel() {
                val current = subscription.getAndSet(CANCELLED_SUBSCRIPTION)
                if (current != null && current !== CANCELLED_SUBSCRIPTION) {
                    current.cancel()
                }
            }
        }
    }
}

/**
 * Lightweight [ServerRequest] adapter over a Reactor Netty [HttpServerRequest] for custom [CallerResolver]s on the
 * fast command ingress path. Supports headers, method, URI/path, path variables, cookies, and remote/local addresses
 * with lazy allocations; any call requiring a WebFlux [ServerWebExchange] throws [ExchangeRequiredException].
 */
internal class NettyServerRequestAdapter(
    private val request: HttpServerRequest,
    private val idVariable: String?,
    private val aggregateId: String?,
) : ServerRequest {
    private var cachedHeaders: ServerRequest.Headers? = null
    private var cachedUri: URI? = null
    private var cachedCookies: MultiValueMap<String, HttpCookie>? = null
    private var cachedAttributes: MutableMap<String, Any>? = null
    private var cachedPathVariables: Map<String, String>? = null

    override fun method(): HttpMethod = HttpMethod.valueOf(request.method().name())

    override fun path(): String = request.uri()

    override fun uri(): URI = cachedUri ?: buildUri().also { cachedUri = it }

    override fun uriBuilder(): UriBuilder = UriComponentsBuilder.fromUri(uri())

    override fun requestPath(): RequestPath = RequestPath.parse(request.uri(), "")

    override fun headers(): ServerRequest.Headers = cachedHeaders ?: NettyHeadersAdapter(request.requestHeaders())
        .also { cachedHeaders = it }

    override fun cookies(): MultiValueMap<String, HttpCookie> = cachedCookies ?: buildCookies().also {
        cachedCookies = it
    }

    override fun remoteAddress(): Optional<InetSocketAddress> = Optional.ofNullable(request.remoteAddress())

    override fun localAddress(): Optional<InetSocketAddress> = Optional.ofNullable(request.hostAddress())

    override fun attributes(): MutableMap<String, Any> = cachedAttributes ?: LinkedHashMap<String, Any>()
        .also { cachedAttributes = it }

    override fun queryParams(): MultiValueMap<String, String> = EMPTY_QUERY_PARAMS

    override fun pathVariables(): Map<String, String> = cachedPathVariables ?: (
        if (idVariable != null && aggregateId != null) {
            mapOf(idVariable to aggregateId)
        } else {
            emptyMap()
        }
        ).also { cachedPathVariables = it }

    override fun apiVersionStrategy(): ApiVersionStrategy? = null

    override fun messageReaders(): List<HttpMessageReader<*>> = throw ExchangeRequiredException()

    override fun <T : Any> body(extractor: BodyExtractor<T, in ServerHttpRequest>): T =
        throw ExchangeRequiredException()

    override fun <T : Any> body(
        extractor: BodyExtractor<T, in ServerHttpRequest>,
        hints: Map<String, Any>,
    ): T = throw ExchangeRequiredException()

    override fun <T : Any> bodyToMono(elementClass: Class<out T>): Mono<T> = throw ExchangeRequiredException()

    override fun <T : Any> bodyToMono(typeReference: ParameterizedTypeReference<T>): Mono<T> =
        throw ExchangeRequiredException()

    override fun <T : Any> bodyToFlux(elementClass: Class<out T>): Flux<T> = throw ExchangeRequiredException()

    override fun <T : Any> bodyToFlux(typeReference: ParameterizedTypeReference<T>): Flux<T> =
        throw ExchangeRequiredException()

    override fun <T : Any> bind(bindType: Class<T>, dataBinderCustomizer: Consumer<WebDataBinder>): Mono<T> =
        throw ExchangeRequiredException()

    override fun session(): Mono<WebSession> = throw ExchangeRequiredException()

    override fun principal(): Mono<out Principal> = throw ExchangeRequiredException()

    override fun formData(): Mono<MultiValueMap<String, String>> = throw ExchangeRequiredException()

    override fun multipartData(): Mono<MultiValueMap<String, Part>> = throw ExchangeRequiredException()

    override fun exchange(): ServerWebExchange = throw ExchangeRequiredException()

    private fun buildUri(): URI {
        val host = request.requestHeaders().get(HttpHeaderNames.HOST)
        val scheme = request.scheme()
        return if (!host.isNullOrBlank()) {
            URI.create("$scheme://$host${request.uri()}")
        } else {
            URI.create(request.uri())
        }
    }

    private fun buildCookies(): MultiValueMap<String, HttpCookie> {
        val nettyCookies = request.cookies()
        if (nettyCookies.isEmpty()) return EMPTY_COOKIES
        val map = LinkedMultiValueMap<String, HttpCookie>(nettyCookies.size)
        for ((name, set) in nettyCookies) {
            val cookieName = name.toString()
            for (cookie in set) {
                map.add(cookieName, HttpCookie(cookieName, cookie.value()))
            }
        }
        return CollectionUtils.unmodifiableMultiValueMap(map)
    }

    private class NettyHeadersAdapter(
        private val headers: NettyHttpHeaders,
    ) : ServerRequest.Headers {
        private var springHeaders: HttpHeaders? = null

        override fun firstHeader(headerName: String): String? = headers.get(headerName)

        override fun header(headerName: String): List<String> = headers.getAll(headerName)

        override fun asHttpHeaders(): HttpHeaders = springHeaders ?: HttpHeaders().apply {
            val iterator = headers.iteratorAsString()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                add(entry.key, entry.value)
            }
        }.let(HttpHeaders::readOnlyHttpHeaders).also { springHeaders = it }

        override fun accept(): List<MediaType> = asHttpHeaders().accept

        override fun acceptCharset(): List<Charset> = asHttpHeaders().acceptCharset

        override fun acceptLanguage(): List<Locale.LanguageRange> = asHttpHeaders().acceptLanguage

        override fun contentLength(): OptionalLong {
            val len = asHttpHeaders().contentLength
            return if (len >= 0) OptionalLong.of(len) else OptionalLong.empty()
        }

        override fun contentType(): Optional<MediaType> = Optional.ofNullable(asHttpHeaders().contentType)

        override fun host(): InetSocketAddress? = asHttpHeaders().host

        override fun range(): List<HttpRange> = asHttpHeaders().range
    }

    private companion object {
        val EMPTY_QUERY_PARAMS: MultiValueMap<String, String> =
            CollectionUtils.unmodifiableMultiValueMap(LinkedMultiValueMap())
        val EMPTY_COOKIES: MultiValueMap<String, HttpCookie> =
            CollectionUtils.unmodifiableMultiValueMap(LinkedMultiValueMap())
    }
}
