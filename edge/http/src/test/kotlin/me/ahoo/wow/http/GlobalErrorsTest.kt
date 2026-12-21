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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.http.problem.GlobalErrors
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.web.reactive.server.HttpHandlerConnector
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.awaitBody
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import kotlin.time.Duration.Companion.milliseconds

/** The application's own routes answer what fails on them as the framework routes' problem+json (review M-3, D259). */
class GlobalErrorsTest {
    private val ref = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")

    private fun result(code: String, status: CommandResult.Status) = CommandResult(
        commandId = "c",
        requestId = "r",
        correlationId = "c",
        ref = ref,
        hop = Hop.committed(CONTEXT),
        function = FunctionInfo(FunctionKind.COMMAND, CONTEXT, "cart", "Checkout"),
        status = status,
        error = ErrorInfo(code, "No."),
        signalTime = 1,
    )

    private val routes = coRouter {
        GET("/app/rejected") { throw CommandRejectedException(result(CART_EMPTY, CommandResult.Status.REJECTED)) }
        GET("/app/busy") {
            throw WowProblemException("wow.command.busy", 429, RetryAdvice.SAME_REQUEST, 1500.milliseconds, "Busy.")
        }
        GET("/app/failed") {
            throw WowProblemException(
                "wow.command.failed",
                500,
                RetryAdvice.NONE,
                null,
                "Failed.",
                result("wow.command.failed", CommandResult.Status.FAILED),
            )
        }
        GET("/app/plain") { throw WowProblemException("wow.node.closing", 503, RetryAdvice.NONE, null, "Closing.") }
        GET("/app/unavailable") { throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "secret upstream") }
        GET("/app/unknown") { throw ResponseStatusException(HttpStatusCode.valueOf(599), "odd") }
        GET("/app/large") { throw DataBufferLimitException("Exceeded limit on max bytes to buffer") }
        GET("/app/down") { throw StorageUnavailableException("The log is down.") }
        GET("/app/forbidden") { throw ResponseStatusException(HttpStatus.FORBIDDEN, "Not yours.") }
        GET("/app/broken") { throw IllegalStateException("secret jdbc:postgresql://db-internal:5432") }
        // Statuses Spring has no constant for: a relayed peer's, an application's own.
        GET("/app/calm") { throw WowProblemException("$CONTEXT.catalog.calm", 420, RetryAdvice.NONE, null, "Calm.") }
        GET("/app/gone") { throw WowProblemException("$CONTEXT.catalog.gone", 499, RetryAdvice.NONE, null, "Gone.") }
        GET("/app/origin") {
            throw WowProblemException("$CONTEXT.catalog.origin", 520, RetryAdvice.SAME_REQUEST, null, "Origin down.")
        }
        POST("/app/orders") { request ->
            ServerResponse.ok().bodyValueAndAwait(request.awaitBody<ErrorInfo>().code)
        }
        GET("/app/empty") { throw WowProblemException(CART_EMPTY, 409, RetryAdvice.NONE, null, "The cart is empty.") }
        GET("/app/unauthenticated") {
            throw WowProblemException("iam.auth.invalid-credentials", 401, RetryAdvice.NONE, null, "Invalid password.")
        }
        GET("/app/auth-forbidden") {
            throw WowProblemException("wow.auth.forbidden", 403, RetryAdvice.NONE, null, "Not allowed.")
        }
        GET("/app/relayed-unauthenticated") {
            throw WowProblemException(
                "wow.auth.unauthenticated",
                401,
                RetryAdvice.NONE,
                null,
                "Missing service credential.",
                result = null,
                cause = null,
                violations = emptyList(),
                relayed = true, challenges = emptyList(),
            )
        }
    }

    /** The routes served as a host serves them: its exception handlers sorted, this one first. */
    private val client = WebTestClient.bindToServer(
        HttpHandlerConnector(
            WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(routes))
                .exceptionHandler(GlobalErrors(cartManifest()))
                .build(),
        ),
    ).build()

    private fun get(path: String): Answer = client.get().uri(path).answer()

    @Test
    fun `a command's rejection should be its result, with the status of its code`() {
        val answer = get("/app/rejected")
        // Its status in the context's table, as the framework routes answer it.
        answer.status.assert().isEqualTo(409)
        answer.contentType.assert().isEqualTo("application/problem+json")
        answer.body!!["code"].asString().assert().isEqualTo(CART_EMPTY)
        answer.body!!["type"].asString().assert().isEqualTo("urn:wow:error:$CART_EMPTY")
        answer.body!!["result"]["ref"]["id"].asString().assert().isEqualTo("c-1")
    }

    @Test
    fun `a Wow problem should keep its code, status, result and Retry-After`() {
        val busy = get("/app/busy")
        busy.status.assert().isEqualTo(429)
        busy.body!!["code"].asString().assert().isEqualTo("wow.command.busy")
        busy.headers.getFirst("Retry-After").assert().isEqualTo("2")
        val failed = get("/app/failed")
        failed.status.assert().isEqualTo(500)
        failed.body!!["result"]["status"].asString().assert().isEqualTo("failed")
    }

    @Test
    fun `a media type a route does not read is named alone, not the type the body is read as`() {
        val refused = client.post().uri("/app/orders").header("Content-Type", "text/plain").bodyValue("x").answer()
        refused.status.assert().isEqualTo(415)
        refused.body!!["detail"].asString().assert().isEqualTo("Content type 'text/plain' not supported")
        refused.headers.getFirst("Accept").assert().contains("application/json")
    }

    @Test
    fun `a store that is down, an HTTP status and an unexpected failure should be the framework's problems`() {
        val down = get("/app/down")
        down.status.assert().isEqualTo(503)
        down.body!!["code"].asString().assert().isEqualTo("wow.storage.unavailable")
        down.headers.getFirst("Retry-After").assert().isEqualTo("1")
        val forbidden = get("/app/forbidden")
        forbidden.status.assert().isEqualTo(403)
        forbidden.body!!["type"].asString().assert().isEqualTo("about:blank")
        forbidden.body!!["detail"].asString().assert().isEqualTo("Not yours.")
        val missing = get("/app/none")
        missing.status.assert().isEqualTo(404)
        missing.contentType.assert().isEqualTo("application/problem+json")
        val broken = get("/app/broken")
        broken.status.assert().isEqualTo(500)
        broken.body.toString().assert().doesNotContain("jdbc")
    }

    @Test
    fun `a problem without a result or Retry-After, a 5xx status, an unknown one and a large body should map too`() {
        val plain = get("/app/plain")
        plain.status.assert().isEqualTo(503)
        plain.body!!["code"].asString().assert().isEqualTo("wow.node.closing")
        plain.headers.getFirst("Retry-After").assert().isNull()
        val unavailable = get("/app/unavailable")
        unavailable.status.assert().isEqualTo(503)
        unavailable.body!!.has("detail").assert().isFalse()
        get("/app/unknown").status.assert().isEqualTo(500)
        val large = get("/app/large")
        large.status.assert().isEqualTo(413)
        large.contentType.assert().isEqualTo("application/problem+json")
    }

    @Test
    fun `a problem should be answered with its own status, one Spring has no constant for included (#7528)`() {
        listOf("/app/calm" to 420, "/app/gone" to 499, "/app/origin" to 520).forEach { (path, status) ->
            val answer = get(path)
            answer.status.assert().describedAs(path).isEqualTo(status)
            answer.contentType.assert().describedAs(path).isEqualTo("application/problem+json")
            answer.body!!["status"].asInt().assert().describedAs(path).isEqualTo(status)
        }
        // A status the host configures for a code (wow.http.errors), as on the framework routes.
        val configured = WebTestClient.bindToServer(
            HttpHandlerConnector(
                WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(routes))
                    .exceptionHandler(
                        GlobalErrors(cartManifest(), WowHttpOptions(errorStatuses = mapOf(CART_EMPTY to 460))),
                    )
                    .build(),
            ),
        ).build()
        val rejected = configured.get().uri("/app/rejected").answer()
        rejected.status.assert().isEqualTo(460)
        rejected.body!!["code"].asString().assert().isEqualTo(CART_EMPTY)
    }

    @Test
    fun `a domain code's title should be its description on an application route too (#7528)`() {
        // Its context's table names it, though the route has no context to resolve it in.
        get("/app/empty").body!!["title"].asString().assert().isEqualTo("The cart has no item.")
    }

    @Test
    fun `a local 401 or 403 WowProblemException should answer with its own status while a relayed 401 answers 502`() {
        val unauthenticated = get("/app/unauthenticated")
        unauthenticated.status.assert().isEqualTo(401)
        unauthenticated.contentType.assert().isEqualTo("application/problem+json")
        unauthenticated.body!!["code"].asString().assert().isEqualTo("iam.auth.invalid-credentials")
        unauthenticated.body["detail"].asString().assert().isEqualTo("Invalid password.")

        val authForbidden = get("/app/auth-forbidden")
        authForbidden.status.assert().isEqualTo(403)
        authForbidden.contentType.assert().isEqualTo("application/problem+json")
        authForbidden.body!!["code"].asString().assert().isEqualTo("wow.auth.forbidden")
        authForbidden.body["detail"].asString().assert().isEqualTo("Not allowed.")

        val relayed = get("/app/relayed-unauthenticated")
        relayed.status.assert().isEqualTo(502)
        relayed.contentType.assert().isEqualTo("application/problem+json")
        relayed.body!!["detail"].asString().assert().isEqualTo("A downstream service refused the request.")
        relayed.body.toString().assert().doesNotContain("Missing service credential")
    }

    @Test
    fun `an application route's own failure should be answered as the application's mapper maps it`() {
        val upstream = ProblemMapper { failure ->
            (failure as? UnsupportedOperationException)?.let {
                WowProblemException("$CONTEXT.catalog.unreachable", 502, RetryAdvice.SAME_REQUEST, null, "No catalog.")
            }
        }
        val mapped = WebTestClient.bindToServer(
            HttpHandlerConnector(
                WebHttpHandlerBuilder.webHandler(
                    RouterFunctions.toWebHandler(
                        coRouter {
                            GET("/app/catalog") { throw UnsupportedOperationException("secret upstream") }
                            GET("/app/broken") { throw IllegalStateException("secret") }
                        },
                    ),
                ).exceptionHandler(GlobalErrors(cartManifest(), mappers = listOf(upstream))).build(),
            ),
        ).build()
        val catalog = mapped.get().uri("/app/catalog").answer()
        catalog.status.assert().isEqualTo(502)
        catalog.body!!["code"].asString().assert().isEqualTo("$CONTEXT.catalog.unreachable")
        catalog.body["detail"].asString().assert().isEqualTo("No catalog.")
        // A failure no mapper knows is the 500 that says nothing.
        val broken = mapped.get().uri("/app/broken").answer()
        broken.status.assert().isEqualTo(500)
        broken.body.toString().assert().doesNotContain("secret")
    }

    @Test
    fun `it should run before Spring Boot's error handler, and leave a committed response as it is`() {
        val errors = GlobalErrors(cartManifest())
        errors.order.assert().isLessThan(-1)
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/app"))
        exchange.response.setComplete().block()
        val failure = IllegalStateException("after the response")
        runCatching { errors.handle(exchange, failure).block() }.exceptionOrNull().assert().isSameAs(failure)
    }
}
