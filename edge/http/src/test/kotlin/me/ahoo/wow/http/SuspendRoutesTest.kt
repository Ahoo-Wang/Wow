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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.CoWebFilter
import reactor.util.context.Context
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

class SuspendRoutesTest {
    @Test
    fun `normal completion should finish its coroutine job without cancelling it`() {
        val capturedJob = AtomicReference<Job>()
        val request = MockServerRequest.builder().method(HttpMethod.GET).uri(URI.create("/ok")).build()

        val result = suspendMono(request) {
            capturedJob.set(currentCoroutineContext()[Job])
            delay(1)
            "done"
        }.block()

        result.assert().isEqualTo("done")
        val job = capturedJob.get()
        job.assert().isNotNull()
        job.isCompleted.assert().isTrue()
        job.isCancelled.assert().isFalse()
    }

    @Test
    fun `downstream cancellation should cancel the suspended handler coroutine`() {
        val started = CompletableDeferred<Unit>()
        val caught = CompletableDeferred<Throwable>()
        val request = MockServerRequest.builder().method(HttpMethod.GET).uri(URI.create("/cancel")).build()

        val subscription = suspendMono(request) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                caught.complete(cancelled)
                throw cancelled
            }
        }.subscribe({}, {})

        runBlocking {
            withTimeout(5.seconds) { started.await() }
            subscription.dispose()
            withTimeout(5.seconds) { caught.await() }.assert().isInstanceOf(CancellationException::class.java)
        }
    }

    @Test
    fun `suspendMono should propagate ReactorContext and CoWebFilter coroutine context`() {
        val existingReactor = ReactorContext(Context.of("filterKey", "fromFilter", "shared", "old"))
        val filterContext = CoroutineName("web-filter") + existingReactor
        val request = MockServerRequest.builder()
            .method(HttpMethod.GET)
            .uri(URI.create("/ctx"))
            .attribute(CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE, filterContext)
            .build()

        val observed = suspendMono(request) {
            val ctx = currentCoroutineContext()
            val name = ctx[CoroutineName]?.name
            val reactor = ctx[ReactorContext]?.context
            Triple(name, reactor?.get<String>("filterKey"), reactor?.get<String>("shared"))
        }.contextWrite(Context.of("shared", "fromReactor", "reactorKey", "value")).block()

        observed.assert().isEqualTo(Triple("web-filter", "fromFilter", "fromReactor"))

        val plainRequest = MockServerRequest.builder().method(HttpMethod.GET).uri(URI.create("/ctx2")).build()
        val onlyReactor = suspendMono(plainRequest) {
            currentCoroutineContext()[ReactorContext]?.context?.get<String>("auth") ?: ""
        }.contextWrite(Context.of("auth", "cosec-principal")).block()
        onlyReactor.assert().isEqualTo("cosec-principal")
    }

    @Test
    fun `suspendMono should install and restore ThreadContextElement when filter context omits a dispatcher`() {
        val threadLocal = ThreadLocal<String>()
        val element = object : AbstractCoroutineContextElement(Key), ThreadContextElement<String?> {
            override fun updateThreadContext(context: CoroutineContext): String? {
                val previous = threadLocal.get()
                threadLocal.set("trace-42")
                return previous
            }

            override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
                if (oldState == null) threadLocal.remove() else threadLocal.set(oldState)
            }
        }
        val request = MockServerRequest.builder()
            .method(HttpMethod.GET)
            .uri(URI.create("/thread-ctx"))
            .attribute(CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE, element)
            .build()

        val observed = suspendMono(request) {
            val before = threadLocal.get()
            delay(1)
            val after = threadLocal.get()
            "$before:$after"
        }.block()

        observed.assert().isEqualTo("trace-42:trace-42")
        threadLocal.get().assert().isNull()
    }

    private object Key : CoroutineContext.Key<ThreadContextElement<String?>>

    @Test
    fun `suspendMono should propagate handler failures and unrequested cancellations`() {
        val request = MockServerRequest.builder().method(HttpMethod.GET).uri(URI.create("/err")).build()

        val runtimeError = runCatching {
            suspendMono<String>(request) { throw IllegalStateException("boom") }.block()
        }.exceptionOrNull()
        runtimeError.assert().isInstanceOf(IllegalStateException::class.java)

        val unrequestedCancel = runCatching {
            suspendMono<String>(request) { throw CancellationException("self-cancelled") }.block()
        }.exceptionOrNull()
        unrequestedCancel.assert().isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `wowRouter should serve get, post, route, path, and nested add routes`() {
        val nested = wowRouter {
            route(RequestPredicates.GET("/nested")) { jsonBytesResponse(HttpStatus.OK, """{"n":1}""".toByteArray()) }
        }
        val router = wowRouter {
            get("/get") { jsonBytesResponse(HttpStatus.OK, """{"m":"get"}""".toByteArray()) }
            post("/post") { jsonBytesResponse(HttpStatus.ACCEPTED, """{"m":"post"}""".toByteArray()) }
            route(HttpMethod.PUT, "/put") { jsonBytesResponse(HttpStatus.OK, """{"m":"put"}""".toByteArray()) }
            add(nested)
            path("/fallback/**") { jsonBytesResponse(HttpStatus.NOT_FOUND, """{"m":"fallback"}""".toByteArray()) }
        }

        val client = WebTestClient.bindToRouterFunction(router).build()
        client.get().uri("/get").exchange().expectStatus().isOk.expectBody(String::class.java)
            .isEqualTo("""{"m":"get"}""")
        client.post().uri("/post").exchange().expectStatus().isAccepted.expectBody(String::class.java)
            .isEqualTo("""{"m":"post"}""")
        client.put().uri("/put").exchange().expectStatus().isOk.expectBody(String::class.java)
            .isEqualTo("""{"m":"put"}""")
        client.get().uri("/nested").exchange().expectStatus().isOk.expectBody(String::class.java)
            .isEqualTo("""{"n":1}""")
        client.delete().uri("/fallback/any").exchange().expectStatus().isNotFound.expectBody(String::class.java)
            .isEqualTo("""{"m":"fallback"}""")

        // Verify ServerRequest backed by MockServerWebExchange works with suspendHandler too.
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/get").build())
        val serverRequest = ServerRequest.create(exchange, emptyList())
        router.route(serverRequest).block().assert().isNotNull()
    }
}
