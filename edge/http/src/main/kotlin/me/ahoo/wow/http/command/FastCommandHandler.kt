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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.SecurityHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.AnonymousCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.RoutingHintSlot
import org.springframework.http.MediaType
import reactor.core.publisher.Mono
import reactor.core.publisher.MonoSink
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders
import io.netty.handler.codec.http.HttpMethod as NettyHttpMethod

/**
 * Direct Reactor Netty handler for standard public JSON command routes: bypasses Spring WebFlux's
 * `ReactorServerHttpRequest` (`URI.create`), `DefaultServerWebExchange`, `WebFilterChain`, `RouterFunctionMapping`,
 * `DefaultServerRequest`, `DataBuffer` wrap/release, and `ServerResponse` pipeline while sharing header screening,
 * caller verification, scope/version admission, security headers, and command assembly with WebFlux through
 * [PublicCommandAdmission].
 *
 * Non-command routes, SSE (`Accept: text/event-stream`), query/matrix/percent-encoded paths, malformed/forbidden
 * `Wow-*` headers, unsupported `Accept`/`Content-Type`, and disallowed operational commands return `false` from
 * [matches] so Reactor Netty falls through to the standard WebFlux `ReactorHttpHandlerAdapter`.
 */
@InternalWowApi
class FastCommandHandler(
    manifest: Manifest,
    private val gateway: CommandGateway,
    private val callerResolver: CallerResolver = CallerResolver.ANONYMOUS,
    options: WowHttpOptions = WowHttpOptions(),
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
    private val admission = PublicCommandAdmission(gateway, statuses, requestHeaders, options)
    private val routes = CompiledCommandRoutes.compile(manifest)
    private val routeHint: Boolean = options.routeHint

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

    /**
     * Fast-reject predicate invoked by `HttpServerRoutes`. Caches the matched [CommandTarget] and aggregate id in a
     * thread-local [MatchedSlot] so the immediately following [handle] call performs zero double-matching.
     */
    fun matches(request: HttpServerRequest): Boolean {
        val match = matchRequest(request) ?: return false
        matchedSlot.get().set(request, match.target, match.aggregateId)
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
            val rematched = matchRequest(request) ?: return fallback(request, response)
            target = rematched.target
            aggregateId = rematched.aggregateId
        }

        val headers = request.requestHeaders()
        val syncCaller = effectiveDirectCaller
        return if (syncCaller != null) {
            handleDirectCaller(request, response, target, aggregateId, headers, syncCaller)
        } else {
            handleCustomCaller(request, response, target, aggregateId, headers)
        }
    }

    private fun matchRequest(request: HttpServerRequest): RouteMatch? {
        val isPost = when (request.method()) {
            NettyHttpMethod.POST -> true
            NettyHttpMethod.DELETE -> false
            else -> return null
        }
        val match = routes.match(request.uri(), isPost) ?: return null
        if (match.target.operational && !gateway.decidesOperational) return null
        if (!admission.screenFastPath(request.requestHeaders(), isPost, match.target.operational)) return null
        return match
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handleDirectCaller(
        request: HttpServerRequest,
        response: HttpServerResponse,
        target: CommandTarget,
        aggregateId: String?,
        headers: NettyHttpHeaders,
        syncCaller: (NettyHttpHeaders) -> Caller?,
    ): Mono<Void> {
        val headerView = NettyHeaderView(headers)
        val admitted = try {
            admission.admitDirect(syncCaller(headers), headerView, target, aggregateId, maxInMemorySize)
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
                            headerView = headerView,
                            target = target,
                            aggregateId = aggregateId,
                            admitted = admitted,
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
        headerView: HeaderView,
        target: CommandTarget,
        aggregateId: String?,
        admitted: AdmittedCommandHeaders,
        bodyBytes: ByteArray,
        cancelled: AtomicBoolean,
        activeJob: AtomicReference<Job?>,
    ) {
        val command: ServerCommandRequest
        val extraContext: CoroutineContext
        try {
            command = admission.buildDirectCommand(
                target = target,
                aggregateId = aggregateId,
                admitted = admitted,
                headers = headerView,
                remoteAddress = request.remoteAddress(),
                bodyBytes = bodyBytes,
            )
            extraContext = contextContributor(headers)
        } catch (failure: Exception) {
            sink.success(problemResponse(problems.problemOf(failure)))
            return
        }

        val hintSlot = if (routeHint) RoutingHintSlot() else null
        val launchContext = if (hintSlot == null) extraContext else extraContext + hintSlot
        val job = scope.launch(launchContext, start = CoroutineStart.UNDISPATCHED) {
            try {
                sink.success(resultResponse(gateway.execute(command), admitted.hasIfMatch, hintSlot?.value))
            } catch (cancel: CancellationException) {
                if (!cancelled.get()) sink.error(cancel)
            } catch (failure: Exception) {
                sink.success(problemResponse(problems.problemOf(failure)))
            } catch (error: Throwable) {
                sink.error(error)
            }
        }
        activeJob.set(job)
        if (cancelled.get()) activeJob.getAndSet(null)?.cancel()
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handleCustomCaller(
        request: HttpServerRequest,
        response: HttpServerResponse,
        target: CommandTarget,
        aggregateId: String?,
        headers: NettyHttpHeaders,
    ): Mono<Void> = Mono.create<ExecutionOutcome> { sink ->
        val cancelled = AtomicBoolean(false)
        val extraContext = contextContributor(headers)
        val hintSlot = if (routeHint) RoutingHintSlot() else null
        val launchContext = if (hintSlot == null) extraContext else extraContext + hintSlot
        val job = scope.launch(launchContext, start = CoroutineStart.UNDISPATCHED) {
            try {
                val adapter = NettyServerRequestAdapter(request, target.idVariable, aggregateId)
                val caller = try {
                    callerResolver.resolve(adapter)
                } catch (_: ExchangeRequiredException) {
                    onExchangeRequired()
                    sink.success(DelegateToFallback)
                    return@launch
                }
                val headerView = NettyHeaderView(headers)
                val admitted = admission.admitDirect(caller, headerView, target, aggregateId, maxInMemorySize)
                val bodyBytes = awaitBoundedBody(request, maxInMemorySize)
                val command = admission.buildDirectCommand(
                    target = target,
                    aggregateId = aggregateId,
                    admitted = admitted,
                    headers = headerView,
                    remoteAddress = request.remoteAddress(),
                    bodyBytes = bodyBytes,
                )
                sink.success(resultResponse(gateway.execute(command), admitted.hasIfMatch, hintSlot?.value))
            } catch (cancel: CancellationException) {
                if (!cancelled.get()) sink.error(cancel)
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

    private fun resultResponse(result: CommandResult, ifMatch: Boolean, routeHint: String? = null): PreparedResponse {
        if (result.status != CommandResult.Status.SUCCEEDED) {
            val unavailableHint = if (this.routeHint && CommandHandler.isNodeUnavailable(result)) {
                RoutingHintSlot.UNAVAILABLE_VALUE
            } else {
                null
            }
            return problemResponse(statuses.problemOf(result, ifMatch), unavailableHint)
        }
        val accepted = result.hop.stage == Stage.ACCEPTED
        val status = if (accepted) HttpResponseStatus.ACCEPTED else HttpResponseStatus.OK
        return PreparedResponse(
            status = status,
            contentType = APPLICATION_JSON,
            bytes = null,
            result = result,
            retryAfterSeconds = null,
            routeHint = if (accepted) null else routeHint,
        )
    }

    private fun problemResponse(problem: Problem, routeHint: String? = null): PreparedResponse = PreparedResponse(
        status = HttpResponseStatus.valueOf(problem.status),
        contentType = APPLICATION_PROBLEM_JSON,
        bytes = problem.body(),
        result = null,
        retryAfterSeconds = problem.retryAfterHeader,
        routeHint = routeHint,
    )

    private fun sendProblem(response: HttpServerResponse, problem: Problem): Mono<Void> =
        sendPrepared(response, problemResponse(problem))

    private fun sendPrepared(response: HttpServerResponse, prepared: PreparedResponse): Mono<Void> {
        val result = prepared.result
            ?: return sendBuffer(response, prepared, Unpooled.wrappedBuffer(checkNotNull(prepared.bytes)))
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
        if (prepared.routeHint != null) {
            headers.set(WOW_ROUTE_HINT, prepared.routeHint)
        }
        SecurityHeaders.setDefaults(headers)
        response.sendObject(buf).then()
    } catch (error: Throwable) {
        if (buf.refCnt() > 0) buf.release()
        throw error
    }

    private sealed interface ExecutionOutcome

    private data object DelegateToFallback : ExecutionOutcome

    private class PreparedResponse(
        val status: HttpResponseStatus,
        val contentType: AsciiString,
        val bytes: ByteArray?,
        val result: CommandResult?,
        val retryAfterSeconds: Long?,
        val routeHint: String? = null,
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

    internal companion object {
        /** Spring WebFlux's default `ByteArrayDecoder.maxInMemorySize` (256 KiB). */
        internal const val DEFAULT_MAX_IN_MEMORY_SIZE: Int = 256 * 1024

        private const val INITIAL_RESPONSE_CAPACITY = 256
        private val APPLICATION_JSON = AsciiString.cached(MediaType.APPLICATION_JSON_VALUE)
        private val APPLICATION_PROBLEM_JSON = AsciiString.cached(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
        private val WOW_ROUTE_HINT = AsciiString.cached(RoutingHintSlot.HEADER)
    }
}
