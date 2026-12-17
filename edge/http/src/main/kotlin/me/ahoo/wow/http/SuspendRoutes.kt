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

package me.ahoo.wow.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.reactor.ReactorContext
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.ServerWebExchange
import reactor.core.Disposable
import reactor.core.publisher.Mono
import reactor.core.publisher.MonoSink
import reactor.util.context.ContextView
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * Builds a WebFlux [RouterFunction] whose suspending handlers run without `kotlinx-coroutines-reactor`'s
 * `MonoCoroutine.dispose` cancellation storm.
 *
 * `kotlinx.coroutines.reactor.mono` registers its coroutine with `MonoSink.onDispose`, which Reactor invokes on normal
 * completion as well as cancellation; `MonoCoroutine.dispose()` then calls `Job.cancel(null)`, allocating a full
 * `JobCancellationException` with stack trace on every single HTTP request. Registering only with [MonoSink.onCancel]
 * cancels the request coroutine strictly on downstream cancellation (client disconnect) while completing normally with
 * zero exceptions, preserving [CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] and [ReactorContext] propagation.
 */
internal fun wowRouter(routes: WowRouterDsl.() -> Unit): RouterFunction<ServerResponse> =
    WowRouterDsl().apply(routes).build()

internal class WowRouterDsl(
    private val builder: RouterFunctions.Builder = RouterFunctions.route(),
) {
    fun get(pattern: String, handler: suspend (ServerRequest) -> ServerResponse) {
        builder.GET(pattern, suspendHandler(handler))
    }

    fun post(pattern: String, handler: suspend (ServerRequest) -> ServerResponse) {
        builder.POST(pattern, suspendHandler(handler))
    }

    fun route(method: HttpMethod, pattern: String, handler: suspend (ServerRequest) -> ServerResponse) {
        builder.route(RequestPredicates.method(method).and(RequestPredicates.path(pattern)), suspendHandler(handler))
    }

    fun route(predicate: RequestPredicate, handler: suspend (ServerRequest) -> ServerResponse) {
        builder.route(predicate, suspendHandler(handler))
    }

    fun path(pattern: String, handler: suspend (ServerRequest) -> ServerResponse) {
        builder.route(RequestPredicates.path(pattern), suspendHandler(handler))
    }

    fun add(routerFunction: RouterFunction<ServerResponse>) {
        builder.add(routerFunction)
    }

    fun build(): RouterFunction<ServerResponse> = builder.build()
}

internal fun suspendHandler(
    handler: suspend (ServerRequest) -> ServerResponse,
): HandlerFunction<ServerResponse> = HandlerFunction { request ->
    suspendMono(request, handler)
}

/**
 * Bridges a suspending [ServerRequest] handler to a Reactor [Mono], cancelling its coroutine only when the downstream
 * subscriber actually cancels ([MonoSink.onCancel]) instead of on every normal completion.
 */
internal fun <T : Any> suspendMono(
    request: ServerRequest,
    block: suspend (ServerRequest) -> T,
): Mono<T> = Mono.create { sink ->
    val baseContext = baseContextOf(request.attributes()[CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] as? CoroutineContext)
    val job = Job(baseContext[Job])
    val context = buildCoroutineContext(baseContext, sink.currentContext(), job)
    val completion = MonoContinuation(context, sink, job)
    sink.onCancel(completion)
    if (!completion.cancelled) {
        block.startCoroutine(request, completion)
    }
}

/**
 * Bridges a suspending [ServerWebExchange] lookup to a Reactor [Mono] that emits the non-null result or completes empty
 * on `null`, cancelling its coroutine only when the downstream subscriber cancels ([MonoSink.onCancel]).
 */
internal fun <T : Any> suspendMonoOrEmpty(
    exchange: ServerWebExchange,
    block: suspend (ServerWebExchange) -> T?,
): Mono<T> = Mono.create { sink ->
    val baseContext = baseContextOf(exchange.attributes[CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] as? CoroutineContext)
    val job = Job(baseContext[Job])
    val context = buildCoroutineContext(baseContext, sink.currentContext(), job)
    val completion = MonoContinuation(context, sink, job)
    sink.onCancel(completion)
    if (!completion.cancelled) {
        block.startCoroutine(exchange, completion)
    }
}

private fun baseContextOf(attrContext: CoroutineContext?): CoroutineContext = when {
    attrContext == null -> Dispatchers.Unconfined
    attrContext[ContinuationInterceptor] == null -> Dispatchers.Unconfined + attrContext
    else -> attrContext
}

private fun buildCoroutineContext(
    baseContext: CoroutineContext,
    reactorContext: ContextView,
    job: CompletableJob,
): CoroutineContext {
    val withReactor = if (reactorContext.isEmpty) {
        baseContext
    } else {
        val existing = baseContext[ReactorContext]
        val merged = if (existing == null) {
            ReactorContext(reactorContext)
        } else {
            ReactorContext(existing.context.putAll(reactorContext))
        }
        baseContext + merged
    }
    return withReactor + job
}

private class MonoContinuation<T : Any>(
    override val context: CoroutineContext,
    private val sink: MonoSink<T>,
    private val job: CompletableJob,
) : Continuation<T?>, Disposable {
    @Volatile
    var cancelled: Boolean = false
        private set

    override fun resumeWith(result: Result<T?>) {
        job.complete()
        if (result.isSuccess) {
            val value = result.getOrThrow()
            if (value == null) {
                sink.success()
            } else {
                sink.success(value)
            }
            return
        }
        val cause = result.exceptionOrNull()!!
        if (cancelled && cause is CancellationException) {
            return
        }
        sink.error(cause)
    }

    override fun dispose() {
        cancelled = true
        if (!job.isCompleted) {
            job.cancel()
        }
    }

    override fun isDisposed(): Boolean = cancelled
}
