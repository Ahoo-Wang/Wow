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

package me.ahoo.wow.spring.boot

import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.awaitBody
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * #6591: what each failure Spring WebFlux raises on the application's own routes is answered with, row by row: a
 * request that cannot be read is `wow.request.malformed` naming what does not read; one that fails its constraints is
 * `wow.request.invalid` listing what it broke, in a command's shape; a status with nothing more to say
 * (no route, a method, a media type) stays the problem of its status alone (`about:blank`), on purpose, with the
 * headers its status calls for.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostRouteProblemsTest {
    private val host = startHost(sources = listOf(HostTestApp::class.java, ProblemRoutesApp::class.java))

    @AfterAll
    fun close() = host.close()

    class Answered(val status: Int, val contentType: String?, val headers: HttpHeaders, val body: JsonNode)

    private fun answer(spec: WebTestClient.RequestHeadersSpec<*>): Answered {
        val result = spec.exchange().expectBody(String::class.java).returnResult()
        return Answered(
            result.status.value(),
            result.responseHeaders.contentType?.toString(),
            result.responseHeaders,
            json.readTree(result.responseBody.orEmpty()),
        )
    }

    private fun get(path: String): Answered = answer(host.client.get().uri(path))

    private fun postJson(path: String, body: String): Answered =
        answer(host.client.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body))

    private fun Answered.assertStatusAlone(status: Int, detail: String?) {
        this.status.assert().isEqualTo(status)
        contentType.assert().isEqualTo("application/problem+json")
        body["type"].asString().assert().isEqualTo("about:blank")
        body.has("code").assert().isFalse()
        body["title"].asString().assert().isEqualTo(HttpStatus.valueOf(status).reasonPhrase)
        if (detail == null) {
            body.has("detail").assert().isFalse()
        } else {
            body["detail"].asString().assert().isEqualTo(detail)
        }
    }

    private fun Answered.assertInvalid(vararg violations: Pair<Pair<String, String>, String>) {
        status.assert().isEqualTo(400)
        contentType.assert().isEqualTo("application/problem+json")
        body["type"].asString().assert().isEqualTo("urn:wow:error:${FrameworkCodes.REQUEST_INVALID}")
        body["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_INVALID)
        body["title"].asString().assert().isEqualTo("Invalid request")
        body["detail"].asString().assert()
            .isEqualTo("The request failed validation; the violations list what it broke.")
        body["retry"].asString().assert().isEqualTo("none")
        val listed = body["violations"].values().map { violation ->
            (violation["path"].asString() to violation["code"].asString()) to violation["message"].asString()
        }
        listed.assert().containsExactly(*violations)
    }

    private fun Answered.assertMalformed(path: String, detail: String) {
        status.assert().isEqualTo(400)
        contentType.assert().isEqualTo("application/problem+json")
        body["type"].asString().assert().isEqualTo("urn:wow:error:${FrameworkCodes.REQUEST_MALFORMED}")
        body["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        body["title"].asString().assert().isEqualTo("Malformed request")
        body["detail"].asString().assert().isEqualTo(detail)
        body["retry"].asString().assert().isEqualTo("none")
        body["violations"].size().assert().isEqualTo(1)
        body["violations"][0]["path"].asString().assert().isEqualTo(path)
        body["violations"][0]["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        body["violations"][0]["message"].asString().assert().isEqualTo(detail)
    }

    @Test
    fun `no route is 404 of its status alone, its detail naming the method and path and not the host`() {
        val answer = get("/nowhere?x=1")
        answer.assertStatusAlone(404, "No route GET /nowhere.")
        answer.body.toString().assert().doesNotContain("127.0.0.1")
    }

    @Test
    fun `no route under a context is Wow's own 404 of its status alone`() {
        get("/bank/nowhere/x").assertStatusAlone(404, "No route GET /bank/nowhere/x.")
    }

    @Test
    fun `a RestController route under a context path should not be shadowed by Wow's 404 fallback`() {
        val ok = get("/bank/custom")
        ok.status.assert().isEqualTo(200)
        ok.body["ok"].asBoolean().assert().isTrue()

        val wrongMethod = answer(host.client.delete().uri("/bank/custom"))
        wrongMethod.assertStatusAlone(405, "Request method 'DELETE' is not supported.")
        wrongMethod.headers.allow.map { it.name() }.assert().containsExactly("GET")
    }

    @Test
    fun `a method the route does not serve is 405 of its status alone, with Allow`() {
        val answer = answer(host.client.delete().uri("/app/taken"))
        answer.assertStatusAlone(405, "Request method 'DELETE' is not supported.")
        answer.headers.allow.map { it.name() }.assert().containsExactly("GET")
    }

    @Test
    fun `a body of a media type the route does not take is 415 of its status alone, with Accept`() {
        val answer = answer(
            host.client.post().uri("/app/items").contentType(MediaType.TEXT_PLAIN).bodyValue("x"),
        )
        answer.assertStatusAlone(415, "Content type 'text/plain' not supported")
        answer.headers.accept.assert().containsExactly(MediaType.APPLICATION_JSON)
    }

    @Test
    fun `an Accept the route does not answer is 406 of its status alone`() {
        answer(host.client.get().uri("/app/count?n=1").accept(MediaType.APPLICATION_XML))
            .assertStatusAlone(406, "Could not find acceptable representation")
    }

    @Test
    fun `a body that cannot be read is wow-request-malformed naming the body, on annotated and functional routes`() {
        postJson("/app/items", """{"name":""").assertMalformed("body", "Failed to read HTTP message")
        postJson("/app/fn/items", """{"name":""").assertMalformed("body", "Failed to read HTTP message")
    }

    @Test
    fun `a body with a Jackson member error names that member path without leaking values or class names (#8049)`() {
        val nested = """{"orderItems":[{"deliveryTime":{"deliveryCycle":{"start":1}}}]}"""
        listOf("/app/orders", "/app/fn/orders").forEach { path ->
            val answer = postJson(path, nested)
            answer.assertMalformed("orderItems[0].deliveryTime.deliveryCycle.end", "Failed to read HTTP message")
            answer.body.toString().assert().doesNotContain("ProblemOrder", "ProblemDeliveryCycle")
        }
        val wrongScalar = postJson("/app/items", """{"name":"apple","quantity":"not-a-number"}""")
        wrongScalar.assertMalformed("quantity", "Failed to read HTTP message")
        wrongScalar.body.toString().assert().doesNotContain("not-a-number", "ProblemItem")

        val rootArray = postJson("/app/items/batch", """[{"name":"apple","quantity":"bad-qty"}]""")
        rootArray.assertMalformed("[0].quantity", "Failed to read HTTP message")
        rootArray.body.toString().assert().doesNotContain("bad-qty", "ProblemItem")
    }

    /**
     * #7053: a command route takes no query parameter, so one (a client's typo, or a parameter a proxy appends to the
     * URL) is refused naming it on the real server, and the command does not run; before, it was dropped and the
     * command ran.
     */
    @Test
    fun `a command with a query parameter is wow-request-malformed naming it`() {
        postJson("/bank/account/open-account?x=1", """{"owner":"gina"}""").assertMalformed(
            "x",
            "'x' is a query parameter, which no command route takes: a command reads its body and its headers alone.",
        )
    }

    @Test
    fun `a missing parameter is wow-request-malformed naming it`() {
        get("/app/count").assertMalformed("n", "Required query parameter 'n' is not present.")
    }

    @Test
    fun `a parameter of the wrong type is wow-request-malformed naming it`() {
        get("/app/count?n=many").assertMalformed("n", "Type mismatch.")
    }

    @Test
    fun `a body that fails its @Valid constraints is wow-request-invalid listing each field's violation`() {
        postJson("/app/items", """{"name":" ","quantity":0}""").assertInvalid(
            "name" to "not-blank" to "must not be blank",
            "quantity" to "min" to "must be greater than or equal to 1",
        )
    }

    @Test
    fun `a parameter that fails its method's constraints is wow-request-invalid naming it`() {
        get("/app/limit?limit=0").assertInvalid("limit" to "min" to "must be greater than or equal to 1")
    }

    @Test
    fun `a service's ConstraintViolationException is a 500 that says nothing of it`() {
        get("/app/service?n=0").assertStatusAlone(500, "The request failed with an unexpected error.")
    }

    @Test
    fun `the application's own ResponseStatusException is the problem of its status and reason alone`() {
        get("/app/taken").assertStatusAlone(409, "Taken.")
        get("/app/gone").assertStatusAlone(404, null)
    }

    private companion object {
        val json: JsonMapper = JsonMapper.builder().build()
    }
}

/** A body the application's routes read, with its constraints. */
data class ProblemItem(@field:NotBlank val name: String, @field:Min(1) val quantity: Int)

data class ProblemDeliveryCycle(val start: Int, val end: Int)

data class ProblemDeliveryTime(val deliveryCycle: ProblemDeliveryCycle)

data class ProblemOrderItem(val deliveryTime: ProblemDeliveryTime)

data class ProblemOrder(val orderItems: List<ProblemOrderItem>)

/** A service whose method checks its arguments (`@Validated`): a violation is its own contract's. */
@Validated
open class ProblemLimits {
    open fun take(@Min(1) n: Int): Int = n
}

/** The application's annotated routes, beside Wow's. */
@RestController
class ProblemController(private val limits: ProblemLimits) {
    @GetMapping("/app/count", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun count(@RequestParam n: Int): Map<String, Int> = mapOf("n" to n)

    @PostMapping("/app/items", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun items(@Valid @RequestBody item: ProblemItem): ProblemItem = item

    @PostMapping("/app/orders", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun orders(@RequestBody order: ProblemOrder): ProblemOrder = order

    @PostMapping("/app/items/batch", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun batch(@RequestBody items: List<ProblemItem>): List<ProblemItem> = items

    @GetMapping("/app/limit")
    fun limit(@RequestParam @Min(1) limit: Int): Int = limit

    @GetMapping("/app/service")
    fun service(@RequestParam n: Int): Int = limits.take(n)

    @GetMapping("/app/taken")
    fun taken(): String = throw ResponseStatusException(HttpStatus.CONFLICT, "Taken.")

    @GetMapping("/app/gone")
    fun gone(): String = throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @GetMapping("/bank/custom", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun bankCustom(): Map<String, Boolean> = mapOf("ok" to true)
}

/** The application's routes: annotated, and one functional route that reads its body. */
@Configuration(proxyBeanMethods = false)
class ProblemRoutesApp {
    @Bean
    fun problemLimits(): ProblemLimits = ProblemLimits()

    @Bean
    fun problemController(limits: ProblemLimits): ProblemController = ProblemController(limits)

    @Bean
    fun problemFunctionalRoutes(): RouterFunction<ServerResponse> = coRouter {
        POST("/app/fn/items") { request -> ServerResponse.ok().bodyValueAndAwait(request.awaitBody<ProblemItem>()) }
        POST("/app/fn/orders") { request -> ServerResponse.ok().bodyValueAndAwait(request.awaitBody<ProblemOrder>()) }
    }
}
