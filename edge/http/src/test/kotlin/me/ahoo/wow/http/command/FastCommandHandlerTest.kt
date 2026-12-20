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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.DefaultHttpHeaders
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.cookie.DefaultCookie
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.HttpNode
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.SecurityHeaders
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.announce
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.http.json
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.wait.HeldDeadlines
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.BodyExtractors
import org.springframework.web.reactive.function.server.RouterFunctions
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.ByteBufFlux
import reactor.netty.DisposableServer
import reactor.netty.NettyOutbound
import reactor.netty.http.server.HttpServer
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import reactor.test.StepVerifier
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders

class FastCommandHandlerTest {
    @Test
    fun `POST create, existing by id, empty body, and DELETE routes execute on fast path with full parity`() {
        startFastHarness().use { harness ->
            val created = harness.post("/shop/cart/open-cart", """{"note":"hello"}""")
            created.status.assert().isEqualTo(200)
            created.contentType.assert().isEqualTo(MediaType.APPLICATION_JSON_VALUE)
            assertSecurityHeaders(created)
            val id = created.body!!["ref"]["id"].asString()
            created.body["status"].asString().assert().isEqualTo("succeeded")
            created.body["results"]["opened"].asString().assert().isEqualTo("hello")

            val added = harness.post(
                "/shop/cart/$id/add-item",
                """{"sku":"book","quantity":2}""",
                contentType = "application/json; charset=utf-8",
                accept = "*/*",
            )
            added.status.assert().isEqualTo(200)
            added.body!!["version"].asInt().assert().isEqualTo(2)
            assertSecurityHeaders(added)

            val checkedOut = harness.post(
                "/shop/cart/$id/checkout",
                body = null,
                contentType = "application/json;charset=utf-8",
                accept = "application/json",
            )
            checkedOut.status.assert().isEqualTo(200)
            assertSecurityHeaders(checkedOut)

            val deleted = harness.delete("/shop/cart/$id")
            deleted.status.assert().isEqualTo(200)
            assertSecurityHeaders(deleted)
            harness.fastHits.get().assert().isEqualTo(4)
            harness.webFluxHits.get().assert().isEqualTo(0)

            val state = harness.client.get().uri("/shop/cart/$id/state").header("X-User", "alice").answer()
            state.status.assert().isEqualTo(200)
            state.body!!["deleted"].asBoolean().assert().isTrue()
            harness.fastHits.get().assert().isEqualTo(4)
            harness.webFluxHits.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `2-segment owner-id DELETE and schedule job routes execute on fast path`() {
        val node = ownerProfileNode()
        startFastHarness(node = node).use { harness ->
            val created = harness.post("/shop/profile/create-profile", "{}")
            created.status.assert().isEqualTo(200)
            created.body!!["ref"]["id"].asString().assert().isEqualTo("alice")

            harness.delete("/shop/profile").status.assert().isEqualTo(200)
            harness.post("/shop/schedule/cleanup/wow.schedule.enable-job", """{"job":"cleanup"}""")
                .status.assert().isEqualTo(200)
            harness.fastHits.get().assert().isEqualTo(3)
            harness.webFluxHits.get().assert().isEqualTo(0)
        }
    }

    @Test
    fun `202 Accepted, 404 missing aggregate, 409 Conflict, and 422 rejection match wowRoutes`() {
        val webFlux = HttpNode()
        startFastHarness().use { harness ->
            val accepted = harness.post(
                "/shop/cart/c-acc/open-cart",
                """{"note":"async"}""",
                headers = mapOf(WowHeaders.WAIT to "accepted"),
            )
            accepted.status.assert().isEqualTo(202)
            accepted.body!!["hop"]["stage"].asString().assert().isEqualTo("accepted")
            assertSecurityHeaders(accepted)

            assertProblemParity(
                harness.post("/shop/cart/missing/checkout", "{}"),
                webFluxPost(webFlux, "/shop/cart/missing/checkout", "{}"),
            )

            harness.post("/shop/cart/c-1/open-cart", """{"note":"x"}""").status.assert().isEqualTo(200)
            webFluxPost(webFlux, "/shop/cart/c-1/open-cart", """{"note":"x"}""").status.assert().isEqualTo(200)

            val conflict = harness.post("/shop/cart/c-1/checkout", "{}")
            assertProblemParity(conflict, webFluxPost(webFlux, "/shop/cart/c-1/checkout", "{}"))
            conflict.status.assert().isEqualTo(409)

            val closed = harness.post("/shop/cart/c-1/checkout", """{"note":"closed"}""")
            assertProblemParity(closed, webFluxPost(webFlux, "/shop/cart/c-1/checkout", """{"note":"closed"}"""))
            closed.status.assert().isEqualTo(422)
            harness.webFluxHits.get().assert().isEqualTo(0)
        }
    }

    @Test
    fun `If-Match 400 malformed, 412 mismatch, wildcard, and multi-line matching match wowRoutes`() {
        val webFlux = HttpNode()
        startFastHarness().use { harness ->
            harness.post("/shop/cart/c-1/open-cart", """{"note":"x"}""").status.assert().isEqualTo(200)
            webFluxPost(webFlux, "/shop/cart/c-1/open-cart", """{"note":"x"}""").status.assert().isEqualTo(200)

            val starCreate = harness.post(
                "/shop/cart/c-2/open-cart",
                "{}",
                headers = mapOf(WowHeaders.IF_MATCH to "*"),
            )
            assertProblemParity(
                starCreate,
                webFluxPost(webFlux, "/shop/cart/c-2/open-cart", "{}", mapOf(WowHeaders.IF_MATCH to "*")),
            )
            starCreate.status.assert().isEqualTo(412)

            val mismatch = harness.post(
                "/shop/cart/c-1/add-item",
                """{"sku":"a"}""",
                headers = mapOf(WowHeaders.IF_MATCH to "\"99\""),
            )
            assertProblemParity(
                mismatch,
                webFluxPost(
                    webFlux,
                    "/shop/cart/c-1/add-item",
                    """{"sku":"a"}""",
                    mapOf(WowHeaders.IF_MATCH to "\"99\"")
                ),
            )
            mismatch.status.assert().isEqualTo(412)

            val malformed = harness.post(
                "/shop/cart/c-1/add-item",
                """{"sku":"a"}""",
                headers = mapOf(WowHeaders.IF_MATCH to "not-an-etag"),
            )
            assertProblemParity(
                malformed,
                webFluxPost(
                    webFlux,
                    "/shop/cart/c-1/add-item",
                    """{"sku":"a"}""",
                    mapOf(WowHeaders.IF_MATCH to "not-an-etag")
                ),
            )
            malformed.status.assert().isEqualTo(400)

            harness.post("/shop/cart/c-1/add-item", """{"sku":"a"}""", headers = mapOf(WowHeaders.IF_MATCH to "\"1\""))
                .status.assert().isEqualTo(200)
            harness.post("/shop/cart/c-1/add-item", """{"sku":"b"}""", headers = mapOf(WowHeaders.IF_MATCH to "*"))
                .status.assert().isEqualTo(200)
            harness.client.post().uri("/shop/cart/c-1/add-item")
                .header("X-User", "alice")
                .header(WowHeaders.IF_MATCH, "\"3\"")
                .header(WowHeaders.IF_MATCH, "\"3\"")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"sku":"c"}""").answer().status.assert().isEqualTo(200)
            harness.webFluxHits.get().assert().isEqualTo(0)
        }
    }

    @Test
    fun `Wow-Scope precedence and Authenticator 401 and 403 refusals match wowRoutes`() {
        val options = WowHttpOptions(platformRoles = PlatformRoles.of("platform-admin"))
        val callerHolder = AtomicReference<Caller?>(null)
        val resolver = CallerResolver { callerHolder.get() }
        val node = HttpNode(callers = resolver, options = options)
        val webFlux = HttpNode(callers = resolver, options = options)

        startFastHarness(
            node = node,
            callerResolver = resolver,
            options = options,
            directCaller = { callerHolder.get() }
        )
            .use { harness ->
                // Invalid Wow-Scope syntax is told once the caller is known: 401 when unauthenticated
                assertParityWithHeaders(harness, webFlux, mapOf(WowHeaders.SCOPE to "not-valid!!!"), 401)
                // Multi-tenant Wow-Scope is 401 when unauthenticated
                assertParityWithHeaders(harness, webFlux, mapOf(WowHeaders.SCOPE to """tenant=("t1" "t2")"""), 401)
                // 403 service identity, reserved subject, platform role, space mismatch
                callerHolder.set(Caller(subject = "service:orders", service = true))
                assertParityWithHeaders(harness, webFlux, emptyMap(), 403)
                callerHolder.set(Caller.of(tenantId = TENANT, subject = "service:spoof"))
                assertParityWithHeaders(harness, webFlux, emptyMap(), 403)
                callerHolder.set(Caller.of(tenantId = TENANT, subject = "bob", roles = listOf("platform-admin")))
                assertParityWithHeaders(harness, webFlux, emptyMap(), 403)
                callerHolder.set(
                    Caller.of(tenantId = TENANT, scope = Scope(ownerId = "alice", spaceId = "s1"), subject = "alice")
                )
                assertParityWithHeaders(harness, webFlux, mapOf(WowHeaders.SPACE to "s2"), 403)
                // Wow-Scope after auth, one that does not parse or is multi-tenant -> 400; invalid Wow-Wait -> 400 wow.wait.invalid
                assertParityWithHeaders(harness, webFlux, mapOf(WowHeaders.SCOPE to """tenant=("t1" "t2")"""), 400)
                assertParityWithHeaders(harness, webFlux, mapOf(WowHeaders.SCOPE to "not-valid!!!"), 400)
                val badWait = assertParityWithHeaders(harness, webFlux, mapOf(WowHeaders.WAIT to "not-a-stage"), 400)
                badWait.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.WAIT_INVALID)
                harness.webFluxHits.get().assert().isEqualTo(0)
            }
    }

    @Test
    fun `requestId, facts truncation, W3C trace, multi-line Wow-Scope, and contextContributor propagate cleanly`() {
        val capturedContext = AtomicReference<String?>()
        val options = WowHttpOptions(
            requestFacts = setOf("X-Channel", "X-Long"),
            requestIdHeaders = listOf(WowHeaders.REQUEST_ID, "X-Request-Id"),
        )
        val caller = Caller.of(tenantId = TENANT, scope = Scope(ownerId = "alice", spaceId = "s1"), subject = "alice")
        val resolver = CallerResolver { caller }
        val authorizer = CommandAuthorizer { _, _ ->
            capturedContext.set(currentCoroutineContext()[TraceElement]?.token)
            Authorization.Allowed
        }
        val node = HttpNode(callers = resolver, options = options, authorizer = authorizer)

        startFastHarness(
            node = node,
            callerResolver = resolver,
            options = options,
            directCaller = { caller },
            contextContributor = { h -> h.get("X-Trace-Token")?.let(::TraceElement) ?: EmptyCoroutineContext },
        ).use { harness ->
            val traceParent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            val ok = harness.client.post().uri("/shop/cart/c-full/open-cart")
                .contentType(MediaType.APPLICATION_JSON)
                .header(WowHeaders.SPACE, "s1")
                .header(WowHeaders.SCOPE, """tenant="$TENANT"""")
                .header(WowHeaders.SCOPE, """owner="alice", space="s1"""")
                .header("X-Request-Id", "req-fallback-1")
                .header("X-Channel", "mobile")
                .header("X-Long", "x".repeat(600))
                .header("User-Agent", "wow-fast-test/1.0")
                .header("traceparent", traceParent)
                .header("tracestate", "vendor=1")
                .header("baggage", "env=test")
                .header("X-Trace-Token", "ctx-propagated")
                .bodyValue("""{"note":"full"}""")
                .answer()
            ok.status.assert().isEqualTo(200)
            capturedContext.get().assert().isEqualTo("ctx-propagated")
            val decided = node.commands.last()
            decided.requestId.assert().isEqualTo("req-fallback-1")
            decided.headers["X-Channel"].assert().isEqualTo("mobile")
            decided.headers["X-Long"]!!.length.assert().isEqualTo(RequestHeaders.MAX_FACT_LENGTH)
            decided.headers[RequestFacts.USER_AGENT].assert().isEqualTo("wow-fast-test/1.0")
            decided.headers[RequestFacts.REMOTE_IP].assert().isNotNull()

            val primaryHeaders = mapOf(
                WowHeaders.REQUEST_ID to "req-primary-2",
                "X-Request-Id" to "req-ignored",
                "traceparent" to traceParent,
                WowHeaders.WAIT_TIMEOUT to "2s",
            )
            harness.post("/shop/cart/c-full/add-item", """{"sku":"pen"}""", user = null, headers = primaryHeaders)
                .status.assert().isEqualTo(200)
            node.commands.last().requestId.assert().isEqualTo("req-primary-2")
            harness.webFluxHits.get().assert().isEqualTo(0)
        }
    }

    @Test
    fun `413 Content Too Large enforces Content-Length before reading body and bounds chunked multi-chunk bodies`() {
        startFastHarness(maxInMemorySize = 64).use { harness ->
            val announced = announce(harness.port, "/shop/cart/c-big/open-cart", length = 256)
            announced.statusLine.assert().contains("413")
            val announcedJson = json.readTree(announced.body)
            announcedJson["status"].asInt().assert().isEqualTo(413)
            announcedJson["detail"].asString().assert().isEqualTo("The request body is larger than this server takes.")

            val smallChunked = sendChunkedPost(
                harness.port,
                "/shop/cart/c-chunk/open-cart",
                listOf("""{"no""", """te":"ch""", """unked"}"""),
            )
            smallChunked.first.assert().contains("200")
            json.readTree(smallChunked.second)["results"]["opened"].asString().assert().isEqualTo("chunked")

            val bigChunked = sendChunkedPost(
                harness.port,
                "/shop/cart/c-big2/open-cart",
                listOf("""{"note":"""" + "a".repeat(40), "b".repeat(40) + """"}"""),
            )
            bigChunked.first.assert().contains("413")
            json.readTree(bigChunked.second)["status"].asInt().assert().isEqualTo(413)
            harness.fastHits.get().assert().isEqualTo(3)
            harness.webFluxHits.get().assert().isEqualTo(0)
        }
    }

    @Test
    fun `429 busy, 500 unexpected, custom ProblemMapper, 503 storage unavailable, and 504 timeout match wowRoutes`() {
        val customMapper = ProblemMapper { ex ->
            if (ex is IllegalStateException && ex.message == "custom-boom") {
                WowProblemException("shop.teapot", 418, RetryAdvice.NONE, null, "I am a teapot")
            } else {
                null
            }
        }
        startFastHarness(
            node = HttpNode(mappers = listOf(customMapper)),
            mappers = listOf(customMapper)
        ).use { harness ->
            harness.post("/shop/cart/c-err/open-cart", """{"note":"ok"}""").status.assert().isEqualTo(200)
            val boom = harness.post("/shop/cart/c-err/checkout", """{"note":"throw"}""")
            boom.status.assert().isEqualTo(500)
            boom.body!!["detail"].asString().assert().doesNotContain("secret")
            assertSecurityHeaders(boom)
        }
        startFastHarness(node = HttpNode().apply { unavailable = true }).use { harness ->
            val unavailable = harness.post("/shop/cart/c-unavail/open-cart", """{"note":"x"}""")
            unavailable.status.assert().isEqualTo(503)
            unavailable.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            unavailable.headers.getFirst("Retry-After").assert().isNotNull()
        }
        val limit = InFlightLimit(1).apply { tryAcquire().assert().isTrue() }
        startFastHarness(node = HttpNode(inFlight = limit)).use { harness ->
            val busy = harness.post("/shop/cart/c-busy/open-cart", """{"note":"x"}""")
            busy.status.assert().isEqualTo(429)
            busy.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_BUSY)
            busy.headers.getFirst("Retry-After").assert().isNotNull()
        }
        val deadlines = HeldDeadlines()
        val timeoutNode = HttpNode(deadlines = deadlines)
        val appended = CompletableDeferred<Unit>().also { timeoutNode.appended = it }
        startFastHarness(node = timeoutNode).use { harness ->
            val future = CompletableFuture.supplyAsync {
                harness.post(
                    "/shop/cart/c-to/add-item",
                    """{"sku":"a"}""",
                    headers = mapOf(WowHeaders.WAIT to "handled(shop/audit)")
                )
            }
            timeoutNode.passDeadlinesAfter(appended)
            val timedOut = future.get()
            timedOut.status.assert().isEqualTo(504)
            timedOut.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            timedOut.headers.getFirst("Retry-After").assert().isNotNull()
        }
        val mappedCaller = CallerResolver { throw IllegalStateException("custom-boom") }
        startFastHarness(
            node = HttpNode(callers = mappedCaller, mappers = listOf(customMapper)),
            callerResolver = mappedCaller,
            mappers = listOf(customMapper),
        ).use { harness ->
            val teapot = harness.post("/shop/cart/c-tea/open-cart", "{}")
            teapot.status.assert().isEqualTo(418)
            teapot.body!!["code"].asString().assert().isEqualTo("shop.teapot")
        }
    }

    @Test
    fun `fast-reject guard falls back to WebFlux for query, matrix, percent, SSE, 406, and 415`() {
        startFastHarness().use { harness ->
            harness.post("/shop/cart/c-1/open-cart?extra=1", "{}").status.assert().isEqualTo(400)
            harness.post("/shop/cart/c-1;x=1/open-cart", "{}").status.assert().isEqualTo(400)
            val pct = harness.client.post()
                .uri(URI.create("http://127.0.0.1:${harness.port}/shop/cart/c%201/open-cart"))
                .header("X-User", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"note":"pct"}""")
                .answer()
            pct.status.assert().isEqualTo(200)
            pct.body!!["ref"]["id"].asString().assert().isEqualTo("c 1")

            val sse = harness.client.post().uri("/shop/cart/c-sse/open-cart")
                .header("X-User", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue("""{"note":"sse"}""")
                .exchange()
                .expectStatus().isOk
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .expectBody(String::class.java).returnResult().responseBody!!
            sse.assert().contains("event:end")

            harness.post("/shop/cart/c-1/open-cart", "{}", accept = "text/plain").status.assert().isEqualTo(406)
            harness.post("/shop/cart/c-1/open-cart", "{}", contentType = null).status.assert().isEqualTo(415)
            harness.post("/shop/cart/c-1/open-cart", "{}", contentType = "text/plain").status.assert().isEqualTo(415)
            harness.post("/shop/cart/c-plus/open-cart", """{"note":"p"}""", contentType = "application/vnd.wow+json")
                .status.assert().isEqualTo(200)
            sendRawRequest(
                harness.port,
                "DELETE /shop/cart/c-plus HTTP/1.1\r\nHost: 127.0.0.1\r\nX-User: alice\r\nContent-Length: 2\r\n\r\n{}",
            ).first.assert().contains("415")
            sendRawRequest(
                harness.port,
                "POST //shop/cart/open-cart HTTP/1.1\r\nHost: 127.0.0.1\r\nX-User: alice\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
            ).first.assert().contains("404")
            harness.post("/shop/cart/open-cart/", "{}").status.assert().isEqualTo(404)
            harness.fastHits.get().assert().isEqualTo(0)
            harness.webFluxHits.get().assert().isEqualTo(11)
        }
    }

    @Test
    fun `fast-reject guard falls back to WebFlux for forbidden or unknown Wow headers and operational refusals`() {
        val options = WowHttpOptions(spaceHeader = "X-Custom-Space")
        startFastHarness(node = HttpNode(options = options), options = options).use { harness ->
            harness.post("/shop/cart/c-1/open-cart", "{}", headers = mapOf(WowHeaders.CALL to "x"))
                .status.assert().isEqualTo(403)
            harness.post("/shop/cart/c-1/open-cart", "{}", headers = mapOf(WowHeaders.REVEAL to "true"))
                .status.assert().isEqualTo(403)
            harness.post("/shop/cart/c-1/open-cart", "{}", headers = mapOf(WowHeaders.SERVICE to "svc"))
                .status.assert().isEqualTo(403)
            harness.post("/shop/cart/c-1/open-cart", "{}", headers = mapOf("Wow-Wiat" to "committed"))
                .status.assert().isEqualTo(400)
            harness.client.post().uri("/shop/cart/c-1/open-cart")
                .header("X-User", "alice")
                .header(WowHeaders.REQUEST_ID, "r1")
                .header(WowHeaders.REQUEST_ID, "r2")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").answer().status.assert().isEqualTo(400)
            harness.post("/shop/cart/c-1/open-cart", "{}", headers = mapOf(WowHeaders.SPACE to "s1"))
                .status.assert().isEqualTo(400)
            harness.post("/shop/cart/wow.snapshot.rebuild-snapshot", "{}").status.assert().isEqualTo(403)
            harness.fastHits.get().assert().isEqualTo(0)
            harness.webFluxHits.get().assert().isEqualTo(7)
        }

        val opAuthorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
        startFastHarness(node = HttpNode(authorizer = opAuthorizer)).use { harness ->
            harness.post(
                "/shop/cart/wow.snapshot.rebuild-snapshot",
                "{}",
                headers = mapOf(WowHeaders.IF_MATCH to "\"1\""),
            ).status.assert().isEqualTo(400)
            harness.fastHits.get().assert().isEqualTo(0)
            harness.webFluxHits.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `a job that runs for every tenant is refused to a confined caller as on the WebFlux path`() {
        val cron = ScheduleRule.Cron("0 0 9 * * *")
        val jobs = listOf(ScheduleJob("sweep", cron, JobScope.SYSTEM), ScheduleJob("report", cron, JobScope.TENANT))
        fun node() = HttpNode(
            authorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed },
            jobs = jobs,
        )
        val webFlux = node()
        val confined = mapOf("X-Tenant" to Caller.DEFAULT_TENANT, "X-Tenant-Level" to "true")
        startFastHarness(node = node()).use { harness ->
            listOf(
                Triple("sweep", confined, 403),
                Triple("report", confined, 200),
                Triple("sweep", confined + ("X-Admin" to "true"), 200),
                Triple("sweep", mapOf("X-Tenant-Level" to "true", WowHeaders.SCOPE to "tenant=\"(0)\""), 403),
            ).forEach { (job, headers, status) ->
                val path = "/shop/schedule/$job/wow.schedule.enable-job"
                val fast = harness.post(path, """{"job":"$job"}""", headers = headers)
                fast.status.assert().withFailMessage { "$job $headers: ${fast.body}" }.isEqualTo(status)
                val reference = webFluxPost(webFlux, path, """{"job":"$job"}""", headers)
                if (status == 403) assertProblemParity(fast, reference) else reference.status.assert().isEqualTo(status)
            }
            harness.fastHits.get().assert().isEqualTo(4)
            harness.webFluxHits.get().assert().isEqualTo(0)
        }
    }

    @Test
    fun `CallerResolver ANONYMOUS runs directly without adapter allocation`() {
        startFastHarness(node = HttpNode(callers = CallerResolver.ANONYMOUS), callerResolver = CallerResolver.ANONYMOUS)
            .use { harness ->
                harness.post("/shop/cart/c-anon/open-cart", """{"note":"anon"}""", user = null)
                    .status.assert().isEqualTo(200)
                harness.fastHits.get().assert().isEqualTo(1)
                harness.webFluxHits.get().assert().isEqualTo(0)
            }
    }

    @Test
    fun `custom CallerResolver receives NettyServerRequestAdapter and latches off cleanly on ExchangeRequiredException`() {
        val observed = AtomicReference<String?>()
        val requireExchange = AtomicBoolean(false)
        val latchCount = AtomicInteger()
        val customResolver = CallerResolver { request ->
            if (requireExchange.get()) {
                observed.set("exchange:${request.exchange().request.path.value()}")
            } else {
                request.attributes()["k"] = "v"
                observed.set(
                    listOf(
                        request.method().name(),
                        request.pathVariable("id"),
                        request.cookies().getFirst("sid")?.value,
                        request.uri().path,
                        request.requestPath().value(),
                        request.queryParams().isEmpty(),
                        request.remoteAddress().isPresent,
                        request.localAddress().isPresent,
                        request.headers().contentType().orElse(null),
                        request.headers().contentLength().asLong > 0,
                        request.headers().host() != null,
                        request.attribute("k").orElse(null),
                    ).joinToString("|"),
                )
            }
            Caller.of(tenantId = TENANT, scope = Scope(ownerId = "alice"), subject = "alice")
        }
        startFastHarness(
            node = HttpNode(callers = customResolver),
            callerResolver = customResolver,
            onExchangeRequired = { latchCount.incrementAndGet() },
        ).use { harness ->
            val first = harness.client.post().uri("/shop/cart/c-custom/open-cart")
                .contentType(MediaType.APPLICATION_JSON)
                .cookie("sid", "abc123")
                .bodyValue("""{"note":"adapter"}""")
                .answer()
            first.status.assert().isEqualTo(200)
            first.body!!["results"]["opened"].asString().assert().isEqualTo("adapter")
            observed.get()!!.assert().startsWith(
                "POST|c-custom|abc123|/shop/cart/c-custom/open-cart|/shop/cart/c-custom/open-cart|true|true|true|application/json|true|true|v",
            )
            harness.fastHits.get().assert().isEqualTo(1)

            requireExchange.set(true)
            val latched = harness.post("/shop/cart/c-latched/open-cart", """{"note":"preserved-body"}""")
            latched.status.assert().isEqualTo(200)
            latched.body!!["results"]["opened"].asString().assert().isEqualTo("preserved-body")
            observed.get().assert().isEqualTo("exchange:/shop/cart/c-latched/open-cart")
            latchCount.get().assert().isEqualTo(1)
            harness.webFluxHits.get().assert().isEqualTo(1)

            harness.post("/shop/cart/c-after/open-cart", """{"note":"after"}""").status.assert().isEqualTo(200)
            harness.fastHits.get().assert().isEqualTo(2)
            harness.webFluxHits.get().assert().isEqualTo(2)
        }
    }

    @Test
    fun `NettyServerRequestAdapter throws ExchangeRequiredException for all exchange-backed methods`() {
        val headers = DefaultHttpHeaders().apply {
            set(HttpHeaderNames.HOST, "example.com:8080")
            set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            set(HttpHeaderNames.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
            set(HttpHeaderNames.ACCEPT_CHARSET, "utf-8")
            set(HttpHeaderNames.ACCEPT_LANGUAGE, "en-US")
            set(HttpHeaderNames.RANGE, "bytes=0-10")
        }
        val fakeReq = fakeHttpServerRequest(
            method = HttpMethod.POST,
            uri = "/shop/cart/c-1/open-cart",
            headers = headers,
            cookies = mapOf("a" to setOf(DefaultCookie("a", "1"))),
        )
        val adapter = NettyServerRequestAdapter(fakeReq, "id", "c-1")
        adapter.method().name().assert().isEqualTo("POST")
        adapter.path().assert().isEqualTo("/shop/cart/c-1/open-cart")
        adapter.uri().toString().assert().isEqualTo("http://example.com:8080/shop/cart/c-1/open-cart")
        adapter.uriBuilder().build().path.assert().isEqualTo("/shop/cart/c-1/open-cart")
        adapter.apiVersionStrategy().assert().isNull()
        adapter.headers().accept().assert().hasSize(1)
        adapter.headers().acceptCharset().assert().hasSize(1)
        adapter.headers().acceptLanguage().assert().hasSize(1)
        adapter.headers().range().assert().hasSize(1)
        adapter.headers().contentLength().isEmpty.assert().isTrue()
        adapter.headers().header(HttpHeaderNames.ACCEPT.toString()).assert().hasSize(1)
        adapter.cookies().getFirst("a")!!.value.assert().isEqualTo("1")

        val bareReq = fakeHttpServerRequest(HttpMethod.DELETE, "/shop/profile", DefaultHttpHeaders())
        val bareAdapter = NettyServerRequestAdapter(bareReq, null, null)
        bareAdapter.uri().toString().assert().isEqualTo("/shop/profile")
        bareAdapter.pathVariables().assert().isEmpty()
        bareAdapter.cookies().assert().isEmpty()

        assertExchangeRequired(adapter)
    }

    private fun assertExchangeRequired(adapter: NettyServerRequestAdapter) {
        val exchangeCalls: List<() -> Any?> = listOf(
            { adapter.exchange() },
            { adapter.session() },
            { adapter.principal() },
            { adapter.formData() },
            { adapter.multipartData() },
            { adapter.messageReaders() },
            { adapter.body(BodyExtractors.toMono(String::class.java)) },
            { adapter.body(BodyExtractors.toMono(String::class.java), emptyMap()) },
            { adapter.bodyToMono(String::class.java) },
            { adapter.bodyToMono(object : ParameterizedTypeReference<String>() {}) },
            { adapter.bodyToFlux(String::class.java) },
            { adapter.bodyToFlux(object : ParameterizedTypeReference<String>() {}) },
            { adapter.bind(String::class.java) {} },
        )
        for (call in exchangeCalls) {
            var caught = false
            try {
                call()
            } catch (_: ExchangeRequiredException) {
                caught = true
            }
            caught.assert().isTrue()
        }
    }

    @Test
    fun `direct handle call without prior matches rematches or delegates to fallback, and client cancel cancels command`() {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val slowAuthorizer = CommandAuthorizer { _, _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val slowNode = HttpNode(callers = CallerResolver.ANONYMOUS, authorizer = slowAuthorizer)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fallbackCalled = AtomicBoolean(false)
        val fast = FastCommandHandler(
            manifest = slowNode.manifest,
            gateway = slowNode.gateway,
            callerResolver = CallerResolver.ANONYMOUS,
            scope = scope,
            fallback = { _, _ ->
                fallbackCalled.set(true)
                Mono.empty()
            },
        )
        try {
            val nonMatch = fakeHttpServerRequest(HttpMethod.GET, "/shop/cart/c-1/state", DefaultHttpHeaders())
            val dummyRes = fakeHttpServerResponse()
            fast.handle(nonMatch, dummyRes).block()
            fallbackCalled.get().assert().isTrue()

            val headers = DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            val matchReq = fakeHttpServerRequest(
                HttpMethod.POST,
                "/shop/cart/c-cancel/open-cart",
                headers,
                body = ByteBufFlux.fromInbound(Flux.just(Unpooled.wrappedBuffer("{}".toByteArray()))),
            )
            val disposable = fast.handle(matchReq, dummyRes).subscribe()
            runBlocking {
                withTimeout(3_000.milliseconds) {
                    started.await()
                    disposable.dispose()
                    cancelled.await()
                }
            }
        } finally {
            scope.cancel()
        }
    }
}

private class TraceElement(val token: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TraceElement>
}

private class ProfileState {
    var created = false
}

private class CreateProfile
private class ProfileCreated

private class FastTestHarness(
    val node: HttpNode,
    val fast: FastCommandHandler,
    val fastHits: AtomicInteger,
    val webFluxHits: AtomicInteger,
    private val server: DisposableServer,
    private val scope: CoroutineScope,
) : AutoCloseable {
    val port: Int = server.port()
    val client: WebTestClient = WebTestClient.bindToServer()
        .baseUrl("http://127.0.0.1:$port")
        .responseTimeout(Duration.ofSeconds(10))
        .build()

    fun post(
        path: String,
        body: String? = "{}",
        user: String? = "alice",
        headers: Map<String, String> = emptyMap(),
        contentType: String? = MediaType.APPLICATION_JSON_VALUE,
        accept: String? = null,
    ): Answer = client.post().uri(path).headers { http ->
        user?.let { http.set("X-User", it) }
        contentType?.let { http.set("Content-Type", it) }
        accept?.let { http.set("Accept", it) }
        headers.forEach { (k, v) -> http.set(k, v) }
    }.let { spec -> if (body == null) spec else spec.bodyValue(body) }.answer()

    fun delete(
        path: String,
        user: String? = "alice",
        headers: Map<String, String> = emptyMap(),
        contentType: String? = null,
    ): Answer = client.delete().uri(path).headers { http ->
        user?.let { http.set("X-User", it) }
        contentType?.let { http.set("Content-Type", it) }
        headers.forEach { (k, v) -> http.set(k, v) }
    }.answer()

    override fun close() {
        server.disposeNow()
        scope.cancel()
    }
}

private fun startFastHarness(
    node: HttpNode = HttpNode(),
    callerResolver: CallerResolver = headerCallers,
    options: WowHttpOptions = WowHttpOptions(),
    mappers: List<ProblemMapper> = emptyList(),
    maxInMemorySize: Int = FastCommandHandler.DEFAULT_MAX_IN_MEMORY_SIZE,
    directCaller: ((NettyHttpHeaders) -> Caller?)? = null,
    contextContributor: (NettyHttpHeaders) -> CoroutineContext = { EmptyCoroutineContext },
    onExchangeRequired: () -> Unit = {},
): FastTestHarness {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val fastHits = AtomicInteger()
    val webFluxHits = AtomicInteger()
    val webFluxAdapter = ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(node.routes))
    val fallback: (HttpServerRequest, HttpServerResponse) -> Mono<Void> = { req, res ->
        webFluxHits.incrementAndGet()
        webFluxAdapter.apply(req, res)
    }
    val active = AtomicBoolean(true)
    val fast = FastCommandHandler(
        manifest = node.manifest,
        gateway = node.gateway,
        callerResolver = callerResolver,
        options = options,
        scope = scope,
        mappers = mappers,
        maxInMemorySize = maxInMemorySize,
        directCaller = directCaller,
        contextContributor = contextContributor,
        onExchangeRequired = {
            active.set(false)
            onExchangeRequired()
        },
        fallback = fallback,
    )
    val server = HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .route { routes ->
            routes.route(
                { req -> active.get() && fast.matches(req) },
                { req, res ->
                    fastHits.incrementAndGet()
                    fast.handle(req, res)
                },
            )
            routes.route({ true }, fallback)
        }
        .bindNow()
    return FastTestHarness(node, fast, fastHits, webFluxHits, server, scope)
}

private fun ownerProfileNode(): HttpNode {
    val commands = CopyOnWriteArrayList<Command<*>>()
    val profileModel = aggregate<ProfileState>(CONTEXT, "profile") {
        ownership(Ownership.OWNER)
        id(AggregateIdSource.OWNER)
        lifecycle(Lifecycle.COMMANDS.getValue(Lifecycle.DELETE_AGGREGATE))
        initial { ProfileState() }
        decide<CreateProfile>(Creation.REQUIRED) { _, _ ->
            commands += command
            Decision.events(ProfileCreated())
        }
        evolve<ProfileCreated> { created = true }
    }
    val manifest = Manifest(
        service = ServiceInfo("profile-service"),
        contexts = listOf(
            ContextManifest(
                name = CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "profile",
                        state = StateManifest(Manifest.schemaRef("ProfileState")),
                        ownership = Ownership.OWNER,
                        idSource = AggregateIdSource.OWNER,
                        commands = listOf(
                            CommandManifest(
                                name = "CreateProfile",
                                schema = Manifest.schemaRef("CreateProfile"),
                                creation = Creation.REQUIRED,
                                routes = listOf(CommandRoutes.unaddressed(CONTEXT, "profile", "CreateProfile")),
                            ),
                            SystemCommands.lifecycle(
                                CONTEXT,
                                "profile",
                                Lifecycle.DELETE_AGGREGATE,
                                owned = true,
                            ),
                        ),
                        events = listOf(EventManifest("ProfileCreated", schema = Manifest.schemaRef("ProfileCreated"))),
                    ),
                ),
            ),
        ),
        errors = FrameworkErrors.ALL,
        defs = mapOf(
            "ProfileState" to mapOf("type" to "object"),
            "ProfileCreated" to mapOf("type" to "object"),
        ),
    )
    return HttpNode(
        manifest = manifest,
        cart = { profileModel },
        authorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed },
        jobs = listOf(ScheduleJob("cleanup", ScheduleRule.Cron("0 0 9 * * *"), JobScope.TENANT)),
    )
}

private fun webFluxPost(
    node: HttpNode,
    path: String,
    body: String,
    headers: Map<String, String> = emptyMap(),
    user: String? = "alice",
): Answer = node.client.post().uri(path).headers { http ->
    user?.let { http.set("X-User", it) }
    headers.forEach { (k, v) -> http.set(k, v) }
}.contentType(MediaType.APPLICATION_JSON).bodyValue(body).answer()

private fun assertParityWithHeaders(
    harness: FastTestHarness,
    webFlux: HttpNode,
    headers: Map<String, String>,
    expectedStatus: Int,
): Answer {
    val fastAnswer = harness.post("/shop/cart/c-1/open-cart", "{}", user = null, headers = headers)
    val refAnswer = webFluxPost(webFlux, "/shop/cart/c-1/open-cart", "{}", headers, user = null)
    assertProblemParity(fastAnswer, refAnswer)
    fastAnswer.status.assert().isEqualTo(expectedStatus)
    return fastAnswer
}

private fun assertSecurityHeaders(answer: Answer) {
    answer.headers.getFirst(SecurityHeaders.CONTENT_TYPE_OPTIONS).assert()
        .isEqualTo(SecurityHeaders.CONTENT_TYPE_OPTIONS_VALUE)
    answer.headers.getFirst(SecurityHeaders.FRAME_OPTIONS).assert()
        .isEqualTo(SecurityHeaders.FRAME_OPTIONS_VALUE)
    answer.headers.getFirst(SecurityHeaders.REFERRER_POLICY).assert()
        .isEqualTo(SecurityHeaders.REFERRER_POLICY_VALUE)
    answer.headers.getFirst(SecurityHeaders.CONTENT_SECURITY_POLICY).assert()
        .isEqualTo(SecurityHeaders.CONTENT_SECURITY_POLICY_VALUE)
}

private fun assertProblemParity(fastAnswer: Answer, webFluxAnswer: Answer) {
    fastAnswer.status.assert().isEqualTo(webFluxAnswer.status)
    fastAnswer.contentType.assert().isEqualTo(webFluxAnswer.contentType)
    assertSecurityHeaders(fastAnswer)
    fastAnswer.body!!["type"].assert().isEqualTo(webFluxAnswer.body!!["type"])
    fastAnswer.body["title"].assert().isEqualTo(webFluxAnswer.body["title"])
    fastAnswer.body["status"].assert().isEqualTo(webFluxAnswer.body["status"])
    fastAnswer.body["code"].assert().isEqualTo(webFluxAnswer.body["code"])
    fastAnswer.body["detail"].assert().isEqualTo(webFluxAnswer.body["detail"])
    fastAnswer.body["retry"].assert().isEqualTo(webFluxAnswer.body["retry"])
    fastAnswer.headers.getFirst("Retry-After").assert().isEqualTo(webFluxAnswer.headers.getFirst("Retry-After"))
}

private fun sendChunkedPost(port: Int, path: String, chunks: List<String>): Pair<String, String> {
    val payload = buildString {
        append("POST $path HTTP/1.1\r\n")
        append("Host: 127.0.0.1\r\n")
        append("X-User: alice\r\n")
        append("Content-Type: application/json\r\n")
        append("Transfer-Encoding: chunked\r\n")
        append("Connection: close\r\n\r\n")
        for (chunk in chunks) {
            val bytes = chunk.toByteArray()
            append(bytes.size.toString(16)).append("\r\n")
            append(chunk).append("\r\n")
        }
        append("0\r\n\r\n")
    }
    return sendRawRequest(port, payload)
}

private fun sendRawRequest(port: Int, rawHttp: String): Pair<String, String> = Socket().use { socket ->
    socket.connect(InetSocketAddress("127.0.0.1", port), 1_000)
    socket.soTimeout = 5_000
    socket.getOutputStream().apply {
        write(rawHttp.toByteArray())
        flush()
    }
    val input = socket.getInputStream()
    val headBuf = ByteArrayOutputStream()
    while (!headBuf.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
        val b = input.read()
        check(b >= 0) { "Closed before headers completed." }
        headBuf.write(b)
    }
    val lines = headBuf.toString(Charsets.ISO_8859_1).trimEnd().split("\r\n")
    val contentLength = lines.drop(1)
        .firstOrNull { it.lowercase().startsWith("content-length:") }
        ?.substringAfter(':')?.trim()?.toInt() ?: 0
    val body = ByteArray(contentLength)
    var offset = 0
    while (offset < contentLength) {
        val n = input.read(body, offset, contentLength - offset)
        check(n >= 0) { "Closed inside response body." }
        offset += n
    }
    lines.first() to body.toString(Charsets.UTF_8)
}

private fun fakeHttpServerRequest(
    method: HttpMethod,
    uri: String,
    headers: NettyHttpHeaders,
    cookies: Map<CharSequence, Set<io.netty.handler.codec.http.cookie.Cookie>> = emptyMap(),
    body: ByteBufFlux = ByteBufFlux.fromInbound(Flux.empty<io.netty.buffer.ByteBuf>()),
): HttpServerRequest = Proxy.newProxyInstance(
    HttpServerRequest::class.java.classLoader,
    arrayOf(HttpServerRequest::class.java),
) { _, m, _ ->
    when (m.name) {
        "method" -> method
        "uri" -> uri
        "requestHeaders" -> headers
        "cookies" -> cookies
        "scheme" -> "http"
        "remoteAddress" -> InetSocketAddress("127.0.0.1", 54321)
        "hostAddress" -> InetSocketAddress("127.0.0.1", 8080)
        "receive" -> body
        else -> null
    }
} as HttpServerRequest

private fun fakeHttpServerResponse(): HttpServerResponse {
    val headers = DefaultHttpHeaders()
    lateinit var proxy: HttpServerResponse
    proxy = Proxy.newProxyInstance(
        HttpServerResponse::class.java.classLoader,
        arrayOf(HttpServerResponse::class.java),
    ) { _, m, _ ->
        when (m.name) {
            "status" -> proxy
            "responseHeaders" -> headers
            "sendObject" -> Proxy.newProxyInstance(
                NettyOutbound::class.java.classLoader,
                arrayOf(NettyOutbound::class.java),
            ) { _, outMethod, _ ->
                if (outMethod.name == "then") Mono.empty<Void>() else null
            }
            else -> null
        }
    } as HttpServerResponse
    return proxy
}

class FastCommandHandlerEdgeCasesTest {
    @Test
    fun `PublicRequests isAllowedPublicWowHeader classifies forbidden, custom space, unknown, and known headers`() {
        val known = PublicRequests.knownHeaders(listOf("X-Fact"))
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.CALL, known, WowHeaders.SPACE).assert().isFalse()
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.REVEAL, known, WowHeaders.SPACE).assert().isFalse()
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.SERVICE, known, WowHeaders.SPACE).assert().isFalse()
        PublicRequests.isAllowedPublicWowHeader("Wow-Unknown", known, WowHeaders.SPACE).assert().isFalse()
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.SPACE, known, "X-Space").assert().isFalse()
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.SPACE, known, WowHeaders.SPACE).assert().isTrue()
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.WAIT, known, WowHeaders.SPACE).assert().isTrue()
        PublicRequests.isAllowedPublicWowHeader(WowHeaders.SCOPE, known, WowHeaders.SPACE).assert().isTrue()
    }

    @Test
    fun `direct caller handles body errors, gateway Exception, CancellationException, and Error`() {
        val failure = AtomicReference<Throwable?>(null)
        val authorizer = CommandAuthorizer { _, _ ->
            failure.get()?.let { throw it }
            Authorization.Allowed
        }
        val node = HttpNode(callers = CallerResolver.ANONYMOUS, authorizer = authorizer)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fast = FastCommandHandler(manifest = node.manifest, gateway = node.gateway, scope = scope)
        try {
            val jsonHeaders = DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            val errBody = ByteBufFlux.fromInbound(
                Flux.error<io.netty.buffer.ByteBuf>(IllegalStateException("read-err"))
            )
            fast.handle(
                fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-e1/open-cart", jsonHeaders, body = errBody),
                fakeHttpServerResponse(),
            ).block()

            failure.set(IllegalStateException("boom-direct"))
            val okBody = ByteBufFlux.fromInbound(
                Flux.just(Unpooled.EMPTY_BUFFER, Unpooled.wrappedBuffer("{}".toByteArray()))
            )
            fast.handle(
                fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-e2/open-cart", jsonHeaders, body = okBody),
                fakeHttpServerResponse(),
            ).block()

            failure.set(kotlinx.coroutines.CancellationException("unsolicited-cancel"))
            val cancelBody = ByteBufFlux.fromInbound(Flux.just(Unpooled.wrappedBuffer("{}".toByteArray())))
            StepVerifier.create(
                fast.handle(
                    fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-e3/open-cart", jsonHeaders, body = cancelBody),
                    fakeHttpServerResponse()
                )
            ).expectError(kotlinx.coroutines.CancellationException::class.java).verify()

            failure.set(AssertionError("fatal-direct"))
            val fatalBody = ByteBufFlux.fromInbound(Flux.just(Unpooled.wrappedBuffer("{}".toByteArray())))
            StepVerifier.create(
                fast.handle(
                    fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-e4/open-cart", jsonHeaders, body = fatalBody),
                    fakeHttpServerResponse()
                )
            ).expectError(AssertionError::class.java).verify()

            StepVerifier.create(
                fast.handle(
                    fakeHttpServerRequest(HttpMethod.GET, "/shop/cart/c-1/state", DefaultHttpHeaders()),
                    fakeHttpServerResponse()
                )
            ).expectError(IllegalStateException::class.java).verify()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `custom caller handles CancellationException, Error, and client cancellation`() {
        val failure = AtomicReference<Throwable?>(kotlinx.coroutines.CancellationException("custom-cancel"))
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val customResolver = CallerResolver {
            failure.get()?.let { throw it }
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val node = HttpNode(callers = customResolver)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fast = FastCommandHandler(node.manifest, node.gateway, customResolver, scope = scope, maxInMemorySize = -1)
        try {
            val jsonHeaders = DefaultHttpHeaders()
                .set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .set(HttpHeaderNames.CONTENT_LENGTH, "not-a-long")
            val emptyFlux = ByteBufFlux.fromInbound(Flux.create<io.netty.buffer.ByteBuf> { _ -> })

            StepVerifier.create(
                fast.handle(
                    fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-u2/open-cart", jsonHeaders, body = emptyFlux),
                    fakeHttpServerResponse()
                )
            ).expectError(kotlinx.coroutines.CancellationException::class.java).verify()

            failure.set(AssertionError("custom-error"))
            StepVerifier.create(
                fast.handle(
                    fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-u3/open-cart", jsonHeaders, body = emptyFlux),
                    fakeHttpServerResponse()
                )
            ).expectError(AssertionError::class.java).verify()

            failure.set(null)
            val disp = fast.handle(
                fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/c-u4/open-cart", jsonHeaders),
                fakeHttpServerResponse()
            ).subscribe()
            runBlocking {
                withTimeout(3_000.milliseconds) {
                    started.await()
                    disp.dispose()
                    cancelled.await()
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `body subscriber handles 0-byte chunks, duplicate onSubscribe, and unlimited maxInMemorySize`() {
        val customResolver = CallerResolver { Caller.ANONYMOUS }
        val node = HttpNode(callers = customResolver)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fast = FastCommandHandler(node.manifest, node.gateway, customResolver, scope = scope, maxInMemorySize = -1)
        try {
            val jsonHeaders = DefaultHttpHeaders()
                .set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .set(HttpHeaderNames.CONTENT_LENGTH, "not-a-long")
            val s2Cancelled = AtomicBoolean(false)
            val multiFlux = org.reactivestreams.Publisher<io.netty.buffer.ByteBuf> { sub ->
                val s1 = object : org.reactivestreams.Subscription {
                    override fun request(n: Long) {
                        sub.onNext(Unpooled.EMPTY_BUFFER)
                        sub.onNext(Unpooled.wrappedBuffer("{".toByteArray()))
                        sub.onNext(Unpooled.wrappedBuffer("}".toByteArray()))
                        sub.onComplete()
                    }
                    override fun cancel() = Unit
                }
                val s2 = object : org.reactivestreams.Subscription {
                    override fun request(n: Long) = Unit
                    override fun cancel() { s2Cancelled.set(true) }
                }
                sub.onSubscribe(s1)
                sub.onSubscribe(s2)
            }
            val reqOk =
                fakeHttpServerRequest(
                    HttpMethod.POST,
                    "/shop/cart/c-u1/open-cart",
                    jsonHeaders,
                    body = ByteBufFlux.fromInbound(multiFlux)
                )
            fast.handle(reqOk, fakeHttpServerResponse()).block()
            s2Cancelled.get().assert().isTrue()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `route compiler skips unsupported routes and URI screening rejects malformed paths and DELETE bodies`() {
        val extraWowHeaders = (1..66).map { "Wow-Extra-$it" }
        val options = WowHttpOptions(requestIdHeaders = listOf(WowHeaders.REQUEST_ID) + extraWowHeaders)
        val patchedManifest = manifestWithEdgeRoutes()
        val opAuthorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
        val node = HttpNode(callers = CallerResolver.ANONYMOUS, options = options, authorizer = opAuthorizer)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fast =
            FastCommandHandler(
                patchedManifest,
                node.gateway,
                CallerResolver.ANONYMOUS,
                options,
                scope,
                fallback = { _, _ -> Mono.empty() }
            )
        try {
            val jsonHeaders = DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            listOf("/a", "shop/cart/open-cart", "/abcd", "/a/b/c/d/e", "/other/cart/open-cart", "/shop/other/open-cart", "/shop/cart/nope", "/shop/cart/c-1/nope", "/shop/cart/c-1/open-cart#frag")
                .forEach { uri ->
                    fast.matches(
                        fakeHttpServerRequest(HttpMethod.POST, uri, jsonHeaders)
                    ).assert().isFalse()
                }
            fast.matches(
                fakeHttpServerRequest(HttpMethod.DELETE, "/shop/cart", DefaultHttpHeaders())
            ).assert().isFalse()
            fast.matches(
                fakeHttpServerRequest(
                    HttpMethod.DELETE,
                    "/shop/cart/c-1",
                    DefaultHttpHeaders().set(HttpHeaderNames.TRANSFER_ENCODING, "chunked")
                )
            ).assert().isFalse()
            fast.matches(
                fakeHttpServerRequest(
                    HttpMethod.DELETE,
                    "/shop/cart/c-1",
                    DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_LENGTH, "0")
                )
            ).assert().isTrue()
            fast.matches(
                fakeHttpServerRequest(
                    HttpMethod.DELETE,
                    "/shop/cart/c-1",
                    DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_LENGTH, "abc")
                )
            ).assert().isFalse()

            val over64 = DefaultHttpHeaders()
                .set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .set("X", "1").set("WoX-a", "1").set("WowX", "1").set("wow-extra-65", "one")
            fast.matches(fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/open-cart", over64)).assert().isTrue()
            over64.add("wow-extra-65", "two")
            fast.matches(fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/open-cart", over64)).assert().isFalse()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `rematch handles DELETE, operational rebuild target id, trace variants, and adapter caches`() {
        val opAuthorizer = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
        val node = HttpNode(callers = CallerResolver.ANONYMOUS, authorizer = opAuthorizer)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fast =
            FastCommandHandler(
                node.manifest,
                node.gateway,
                CallerResolver.ANONYMOUS,
                scope = scope,
                fallback = { _, _ -> Mono.empty() }
            )
        try {
            val traceParent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
            val traceStateOnly = DefaultHttpHeaders()
                .set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .set("traceparent", traceParent).set("tracestate", "k=v")
            fast.handle(
                fakeHttpServerRequest(
                    HttpMethod.POST,
                    "/shop/cart/wow.snapshot.rebuild-snapshot",
                    traceStateOnly,
                    body = ByteBufFlux.fromInbound(Flux.just(Unpooled.wrappedBuffer("{}".toByteArray())))
                ),
                fakeHttpServerResponse(),
            ).block()
            val baggageOnly = DefaultHttpHeaders()
                .set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .set("traceparent", traceParent).set("baggage", "k=v")
            fast.handle(
                fakeHttpServerRequest(HttpMethod.DELETE, "/shop/cart/c-1", baggageOnly),
                fakeHttpServerResponse()
            ).block()
            fast.handle(
                fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/open-cart", DefaultHttpHeaders()),
                fakeHttpServerResponse()
            ).block()

            val adapter = NettyServerRequestAdapter(
                fakeHttpServerRequest(
                    HttpMethod.POST,
                    "/shop/cart/c-1/open-cart",
                    DefaultHttpHeaders(false).set(HttpHeaderNames.HOST, " ")
                ),
                "id",
                "c-1",
            )
            adapter.uri().toString().assert().isEqualTo("/shop/cart/c-1/open-cart")
            adapter.cookies().assert().isEmpty()
            adapter.cookies().assert().isEmpty()
            adapter.pathVariables()["id"].assert().isEqualTo("c-1")
            adapter.pathVariables()["id"].assert().isEqualTo("c-1")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `direct ByteBuf response releases buffer on serialization failure, fatal error, and sendObject failure`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val allocated = mutableListOf<io.netty.buffer.ByteBuf>()
            val trackingAlloc = object : io.netty.buffer.ByteBufAllocator by io.netty.buffer.UnpooledByteBufAllocator.DEFAULT {
                override fun buffer(initialCapacity: Int): io.netty.buffer.ByteBuf =
                    io.netty.buffer.UnpooledByteBufAllocator.DEFAULT.buffer(initialCapacity).also { allocated += it }
            }
            val nextResult = AtomicReference<me.ahoo.wow.api.result.CommandResult>()
            val gateway = mockk<me.ahoo.wow.runtime.admission.CommandGateway>(relaxed = true) {
                coEvery { execute(any()) } answers { nextResult.get() }
                every { defaultWaitTimeout(any()) } returns 5_000.milliseconds
            }
            val fast = FastCommandHandler(cartManifest(), gateway, scope = scope)
            val headers = DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)

            nextResult.set(okCommandResult(UnserializablePayload()))
            val (res1, statuses1) = trackingHttpResponse(trackingAlloc)
            fast.handle(fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/open-cart", headers), res1).block()
            statuses1.assert().containsExactly(500)
            allocated.all { it.refCnt() == 0 }.assert().isTrue()

            nextResult.set(okCommandResult(FatalPayload()))
            val (res2, _) = trackingHttpResponse(trackingAlloc)
            val fatalCaught = runCatching {
                fast.handle(fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/open-cart", headers), res2).block()
            }.exceptionOrNull()
            generateSequence(fatalCaught) { it.cause }.any { it is AssertionError }.assert().isTrue()
            allocated.all { it.refCnt() == 0 }.assert().isTrue()

            nextResult.set(okCommandResult("ok"))
            val (res3, _) = trackingHttpResponse(trackingAlloc, throwOnSend = IllegalStateException("send boom"))
            val sendCaught = runCatching {
                fast.handle(fakeHttpServerRequest(HttpMethod.POST, "/shop/cart/open-cart", headers), res3).block()
            }.exceptionOrNull()
            generateSequence(sendCaught) { it.cause }.any { it.message == "send boom" }.assert().isTrue()
            allocated.all { it.refCnt() == 0 }.assert().isTrue()
        } finally {
            scope.cancel()
        }
    }

    private class UnserializablePayload {
        @Suppress("unused")
        val boom: String get() = throw IllegalStateException("cannot serialize")
    }

    private class FatalPayload {
        @Suppress("unused")
        val boom: String get() = throw AssertionError("fatal serialize")
    }

    private fun okCommandResult(value: Any) = me.ahoo.wow.api.result.CommandResult(
        commandId = "cmd-1",
        requestId = "req-1",
        correlationId = "corr-1",
        ref = me.ahoo.wow.api.aggregate.AggregateType("shop", "cart").ref("t", "c-1"),
        hop = me.ahoo.wow.api.result.Hop.committed("shop"),
        function = me.ahoo.wow.api.result.FunctionInfo(
            me.ahoo.wow.api.result.FunctionKind.COMMAND,
            "shop",
            "cart",
            "OpenCart",
        ),
        status = me.ahoo.wow.api.result.CommandResult.Status.SUCCEEDED,
        signalTime = 0L,
        version = 1,
        results = mapOf("v" to value),
    )

    private fun trackingHttpResponse(
        alloc: io.netty.buffer.ByteBufAllocator,
        throwOnSend: Throwable? = null,
    ): Pair<HttpServerResponse, MutableList<Int>> {
        val headers = DefaultHttpHeaders()
        val statuses = mutableListOf<Int>()
        lateinit var proxy: HttpServerResponse
        proxy = Proxy.newProxyInstance(
            HttpServerResponse::class.java.classLoader,
            arrayOf(HttpServerResponse::class.java),
        ) { _, m, args ->
            when (m.name) {
                "alloc" -> alloc
                "status" -> {
                    statuses += (args[0] as io.netty.handler.codec.http.HttpResponseStatus).code()
                    proxy
                }
                "responseHeaders" -> headers
                "sendObject" -> {
                    if (throwOnSend != null) throw throwOnSend
                    (args[0] as? io.netty.buffer.ByteBuf)?.release()
                    Proxy.newProxyInstance(
                        NettyOutbound::class.java.classLoader,
                        arrayOf(NettyOutbound::class.java),
                    ) { _, outMethod, _ ->
                        if (outMethod.name == "then") Mono.empty<Void>() else null
                    }
                }
                else -> null
            }
        } as HttpServerResponse
        return proxy to statuses
    }
}

private fun manifestWithEdgeRoutes(): Manifest {
    val weirdRoutes = listOf(
        RouteManifest("PUT", "/shop/cart/put-cmd"),
        RouteManifest("POST", "no-leading-slash"),
        RouteManifest("POST", "/onlyone"),
        RouteManifest("POST", "/a/b/c/d/five"),
        RouteManifest("POST", "/{var0}/cart/cmd"),
        RouteManifest("POST", "/shop/{var1}/cmd"),
        RouteManifest("POST", "/shop/cart/{id:[0-9]+}/regex"),
        RouteManifest("POST", "/shop/cart/open-cart"),
        RouteManifest("DELETE", "/shop/cart/{id}"),
    )
    val baseManifest = cartManifest(internal = setOf("Checkout"))
    val ctx = baseManifest.contexts.first()
    val agg = ctx.aggregates.first()
    return Manifest(
        service = baseManifest.service,
        contexts = listOf(
            ContextManifest(
                name = ctx.name,
                aggregates = listOf(
                    AggregateManifest(
                        name = agg.name,
                        state = agg.state,
                        ownership = agg.ownership,
                        commands = agg.commands + CommandManifest(name = "Weird", schema = Manifest.schemaRef("OpenCart"), routes = weirdRoutes),
                        events = agg.events,
                    ),
                ),
                errors = ctx.errors,
            ),
        ),
        errors = baseManifest.errors,
        defs = baseManifest.defs,
    )
}
