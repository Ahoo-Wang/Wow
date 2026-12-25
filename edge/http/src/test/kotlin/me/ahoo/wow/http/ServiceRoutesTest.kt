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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.route.ServiceRouteHandling
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.BigInteger
import java.util.UUID
import kotlin.reflect.typeOf
import ch.qos.logback.classic.Level as LogLevel

/**
 * Decision D359: a context's service routes are mounted from the Manifest, each call admitted as a query's (the
 * caller authenticated, another scope only for a caller that acts across scopes, the authorizers asked) before its
 * handler runs, its answer JSON or `204`, a refusal the problem of its code and a parameter that does not read
 * `400 wow.route.malformed` naming it.
 */
class ServiceRoutesTest {
    data class Note(val text: String)

    data class Offer(val price: BigDecimal, val anything: Any? = null)

    enum class Level { LOW, HIGH }

    /** The commands a relaying handler sends; it is only named here. */
    private val client = object : CommandClient {
        override fun of(caller: Caller): CommandClient = this
        override suspend fun send(request: CommandRequest<*>): CommandResult = error("not sent")
        override suspend fun wait(request: CommandRequest<*>): CommandResult = error("not sent")
        override fun stream(request: CommandRequest<*>): Flow<CommandResult> = error("not sent")
        override fun toString(): String = "the node's commands"
    }

    /** The callers (and targets, when named) a reading handler runs its queries as. */
    private val readers = mutableListOf<Pair<Caller, TargetScope?>>()
    private val queryApi = object : QueryApi {
        override fun of(caller: Caller): Queries = mockk<Queries>(relaxed = true).also { readers += caller to null }
        override fun of(caller: Caller, target: TargetScope): Queries =
            mockk<Queries>(relaxed = true).also { readers += caller to target }
    }

    private val manifest: Manifest = cartManifest().let { manifest ->
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(
                context.copyWith(
                    errors = context.errors + ErrorManifest(CLOSED, 409, "The day is closed."),
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "summary",
                            route = RouteManifest("GET", "/$CONTEXT/summaries/{day}"),
                            parameters = listOf(
                                RouteParameterManifest(
                                    "day",
                                    RouteParameterManifest.Location.PATH,
                                    mapOf("type" to "string")
                                ),
                                RouteParameterManifest(
                                    "limit",
                                    RouteParameterManifest.Location.QUERY,
                                    mapOf("type" to "integer"),
                                    required = true,
                                ),
                            ),
                            response = Manifest.refSchema("Summary"),
                            errors = listOf(CLOSED),
                        ),
                        // The query parameters its handler reads, as the compiler declares a route's (#7053).
                        ServiceRouteManifest(
                            name = "kinds",
                            route = RouteManifest("GET", "/$CONTEXT/kinds/{n}"),
                            parameters = mapOf("d" to "number", "b" to "boolean", "level" to "string").map {
                                val query = RouteParameterManifest.Location.QUERY
                                RouteParameterManifest(it.key, query, mapOf("type" to it.value))
                            },
                        ),
                        ServiceRouteManifest(name = "relay", route = RouteManifest("POST", "/$CONTEXT/relay")),
                        ServiceRouteManifest(name = "read", route = RouteManifest("GET", "/$CONTEXT/read")),
                        ServiceRouteManifest(name = "peer", route = RouteManifest("POST", "/$CONTEXT/peer/{answer}")),
                        ServiceRouteManifest(
                            name = "addNote",
                            route = RouteManifest("POST", "/$CONTEXT/notes"),
                            request = Manifest.refSchema("Note"),
                        ),
                        ServiceRouteManifest(
                            name = "offer",
                            route = RouteManifest("POST", "/$CONTEXT/offers"),
                            request = Manifest.refSchema("Offer"),
                        ),
                    ),
                ),
            ),
        )
    }

    /** What the compiler generates for the two routes, by hand. */
    private val notes = mutableListOf<String>()
    private val offers = mutableListOf<Offer>()
    private val handlers = listOf(
        handler("summary") { call, request ->
            val day = request.path("day", String::class)
            val limit = request.query("limit", Int::class)
                ?: throw MalformedRouteRequestException("limit", "The query parameter limit is required.")
            when (day) {
                // A refusal's extensions named like a member, or as Wow keeps, are not written (#7052, D484 N7).
                "closed" -> throw RouteRefusal(
                    CLOSED,
                    "The day is closed.",
                    mapOf("day" to day, "violations" to "none", "requestId" to "r-1"),
                )
                "odd" -> throw RouteRefusal("shop.summary.odd", "Not listed.")
                else -> mapOf(
                    "day" to day,
                    "limit" to limit,
                    "tenant" to call.tenantId,
                    "owner" to call.scope.ownerId,
                    "requestId" to call.requestId,
                )
            }
        },
        handler("kinds") { _, request ->
            mapOf(
                "n" to request.path("n", Long::class),
                "d" to request.query("d", Double::class),
                "b" to request.query("b", Boolean::class),
                "level" to request.query("level", Level::class),
            )
        },
        handler("relay") { call, _ -> call.commands.of(call.caller).toString() },
        handler("read") { call, _ -> call.queries.let { "read" } },
        handler("peer") { _, request ->
            when (request.path("answer", String::class)) {
                "gone" -> throw WowProblemException("crm.member.gone", 410, RetryAdvice.NONE, null, "Gone.")
                else -> throw RouteRefusal(FrameworkCodes.COMMAND_UNHANDLED, "Not offered.")
            }
        },
        handler("addNote") { _, request ->
            notes += request.body<Note>(typeOf<Note>()).text
            Unit
        },
        handler("offer") { _, request ->
            offers += request.body<Offer>(typeOf<Offer>())
            Unit
        },
    )

    private fun handler(name: String, handle: suspend (RouteCall, RouteRequest) -> Any?) = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any? = handle(call, request)
    }

    private val denyBob = ServiceRouteAuthorizer { caller, action: RouteAction ->
        if (caller.subject == "bob") {
            Authorization.Denied.of(
                "Bob may not read ${action.path}."
            )
        } else {
            Authorization.Allowed
        }
    }

    private val node = HttpNode(
        manifest = manifest,
        serviceRoutes = ServiceRoutes(handlers, listOf(denyBob), client, queryApi),
    )

    @Test
    fun `a route's body announced past the codecs' limit is refused from its Content-Length, the same 413 problem`() {
        // #7001: announced with Expect: 100-continue and not sent, answered 413 in place of 100 Continue.
        val read = node.post("/$CONTEXT/notes", """{"text":"${"a".repeat(300 * 1024)}"}""")
        read.status.assert().isEqualTo(413)
        val announced = servingOnNetty(node.routes) { announce(it, "/$CONTEXT/notes") }
        announced.statusLine.assert().startsWith("HTTP/1.1 413")
        HttpJson.mapper.readTree(announced.body).assert().isEqualTo(read.body)
    }

    @Test
    fun `a route answers its handler's JSON, as the caller in its tenant and scope`() {
        val answer = node.get("/$CONTEXT/summaries/mon?limit=3")
        answer.status.assert().isEqualTo(200)
        answer.body!!["day"].asString().assert().isEqualTo("mon")
        answer.body["limit"].asInt().assert().isEqualTo(3)
        answer.body["tenant"].asString().assert().isEqualTo(TENANT)
        answer.body["owner"].asString().assert().isEqualTo("alice")
    }

    @Test
    fun `a parameter or a body that does not read is malformed, naming it`() {
        val missing = node.get("/$CONTEXT/summaries/mon")
        missing.status.assert().isEqualTo(400)
        missing.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
        missing.body["violations"][0]["path"].asString().assert().isEqualTo("limit")
        val notANumber = node.get("/$CONTEXT/summaries/mon?limit=many")
        notANumber.body!!["violations"][0]["path"].asString().assert().isEqualTo("limit")
        val badBody = node.post("/$CONTEXT/notes", """{"text":""")
        badBody.status.assert().isEqualTo(400)
        badBody.body!!["violations"][0]["path"].asString().assert().isEqualTo("body")
    }

    @Test
    fun `a refusal is the problem of its code, 422 when the context lists none`() {
        val closed = node.get("/$CONTEXT/summaries/closed?limit=1")
        closed.status.assert().isEqualTo(409)
        closed.body!!["code"].asString().assert().isEqualTo(CLOSED)
        closed.body["day"].asString().assert().isEqualTo("closed")
        closed.body.has("violations").assert().isFalse()
        closed.body.has("requestId").assert().isFalse()
        val odd = node.get("/$CONTEXT/summaries/odd?limit=1")
        odd.status.assert().isEqualTo(422)
        odd.body!!["code"].asString().assert().isEqualTo("shop.summary.odd")
    }

    /**
     * #7053: a query parameter the route does not declare, a typo of one it does among them, and a declared one given
     * twice are refused, naming it, before the handler runs: the handler reads the first value of a name it asks
     * for and none of another, so either would be dropped.
     */
    @Test
    fun `a query parameter the route does not declare, or one given twice, is malformed, naming it`() {
        listOf(
            "/$CONTEXT/summaries/mon?limit=1&limt=2" to "limt",
            "/$CONTEXT/summaries/mon?limit=1&limit=2" to "limit",
            "/$CONTEXT/read?_=1700000000" to "_",
        ).forEach { (path, parameter) ->
            val refused = node.get(path)
            refused.status.assert().describedAs(path).isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
            refused.body["violations"][0]["path"].asString().assert().isEqualTo(parameter)
        }
        node.get("/$CONTEXT/read?_=1").body!!["detail"].asString().assert()
            .isEqualTo("'_' is no query parameter of this route; it takes none.")
        node.get("/$CONTEXT/summaries/mon?limt=2").body!!["detail"].asString().assert()
            .isEqualTo("'limt' is no query parameter of this route; it takes 'limit'.")
    }

    @Test
    fun `a route's body is JSON, read as a command's is, and its answer one the caller accepts`() {
        // #6818: a service route took any content type and read its body leniently.
        val plain = node.client.post().uri("/$CONTEXT/notes").header("X-User", "alice")
            .header("Content-Type", "text/plain")
            .bodyValue("""{"text":"hello"}""")
            .answer()
        plain.status.assert().isEqualTo(415)
        // D485 ⑪: a body with no Content-Type at all is no way past it.
        val untyped = node.client.post().uri("/$CONTEXT/notes").header("X-User", "alice")
            .bodyValue("""{"text":"hello"}""".toByteArray())
            .answer()
        untyped.status.assert().isEqualTo(415)
        untyped.body!!["detail"].asString().assert().contains("A route's body", "none was given")
        // A property given twice, or one the route's request does not have, is refused, naming it.
        val twice = node.post("/$CONTEXT/notes", """{"text":"a","text":"b"}""")
        twice.status.assert().isEqualTo(400)
        twice.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
        twice.body["detail"].asString().assert().contains("text", "more than once")
        val unknown = node.post("/$CONTEXT/notes", """{"text":"a","tags":[]}""")
        unknown.status.assert().isEqualTo(400)
        unknown.body!!["detail"].asString().assert().contains("tags")
        // A body of another kind than the route's request, at its root, is named as the body.
        val array = node.post("/$CONTEXT/notes", "[]")
        array.status.assert().isEqualTo(400)
        array.body!!["detail"].asString().assert().contains("the body")
        // An answer the caller does not accept is 406, as on a command's route.
        val html = node.client.post().uri("/$CONTEXT/notes").header("X-User", "alice")
            .header("Content-Type", "application/json").header("Accept", "text/html")
            .bodyValue("""{"text":"hello"}""")
            .answer()
        html.status.assert().isEqualTo(406)
        notes.assert().isEmpty()
    }

    @Test
    fun `a route with a body takes it and answers no content for Unit`() {
        node.post("/$CONTEXT/notes", """{"text":"hello"}""").status.assert().isEqualTo(204)
        notes.assert().containsExactly("hello")
    }

    @Test
    fun `a call is admitted before its handler runs`() {
        node.get("/$CONTEXT/summaries/mon?limit=1", user = null).status.assert().isEqualTo(401)
        node.get("/$CONTEXT/summaries/mon?limit=1", user = "bob").body!!["code"].asString().assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        node.get("/$CONTEXT/summaries/mon?limit=1", headers = mapOf(WowHeaders.SCOPE to "owner=\"bob\""))
            .status.assert().isEqualTo(403)
        node.get("/$CONTEXT/summaries/mon?limit=1", headers = mapOf(WowHeaders.CALL to "x")).status.assert()
            .isEqualTo(403)
    }

    @Test
    fun `a Wow-Scope that does not parse should be a malformed request, not the route's`() {
        val refused = node.get("/$CONTEXT/summaries/mon?limit=1", headers = mapOf(WowHeaders.SCOPE to "owner"))
        refused.status.assert().isEqualTo(400)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
    }

    @Test
    fun `a route without a handler, or a handler of no route, stops the node`() {
        assertThrows<IllegalStateException> {
            HttpNode(
                manifest = manifest,
                serviceRoutes = ServiceRoutes(handlers.take(1))
            )
        }
            .message.assert().contains("service route $CONTEXT.addNote has no handler")
        assertThrows<IllegalStateException> { HttpNode(serviceRoutes = ServiceRoutes(handlers)) }
            .message.assert().contains("the handler of $CONTEXT.summary is no route of the Manifest")
    }

    @Test
    fun `each scalar a parameter may be reads as its type`() {
        val answer = node.get("/$CONTEXT/kinds/42?d=1.5&b=true&level=HIGH")
        answer.status.assert().isEqualTo(200)
        answer.body!!["n"].asLong().assert().isEqualTo(42L)
        answer.body["d"].asDouble().assert().isEqualTo(1.5)
        answer.body["b"].asBoolean().assert().isTrue()
        answer.body["level"].asString().assert().isEqualTo("HIGH")
        // What a parameter may be, in the words of its schema: no class of the server's is named.
        mapOf(
            "42?level=MIDDLE" to ("level" to "one of LOW, HIGH"),
            "x" to ("n" to "a whole number of its range"),
            "42?d=x" to ("d" to "a number"),
            "42?b=x" to ("b" to "true or false"),
        ).forEach { (request, expected) ->
            val (parameter, what) = expected
            val violation = node.get("/$CONTEXT/kinds/$request").body!!["violations"][0]
            violation["path"].asString().assert().isEqualTo(parameter)
            violation["message"].asString().assert().endsWith(", which is not $what.")
        }
    }

    @Test
    fun `a number parameter is a number as JSON writes it`() {
        node.get("/$CONTEXT/kinds/-7?d=-1.5e3").body!!["d"].asDouble().assert().isEqualTo(-1500.0)
        // No NaN, Infinity, sign, leading zero, space or digit of another script (#6501).
        listOf("NaN", "Infinity", "-Infinity", "%201.5", "1.5%20", "%2B1", "01", "1.", ".5", "%D9%A1").forEach { d ->
            node.get("/$CONTEXT/kinds/42?d=$d").body!!["violations"][0]["path"].asString().assert().isEqualTo("d")
        }
        listOf("%2B42", "042", "4.0", "4e1", "%D9%A1").forEach { n ->
            node.get("/$CONTEXT/kinds/$n").body!!["violations"][0]["path"].asString().assert().isEqualTo("n")
        }
    }

    @Test
    fun `a caller that acts across scopes calls in the scope it names, and relays as itself`() {
        val answer = node.get(
            "/$CONTEXT/summaries/mon?limit=1",
            headers = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"other\", owner=\"bob\""),
        )
        answer.body!!["tenant"].asString().assert().isEqualTo("other")
        answer.body["owner"].asString().assert().isEqualTo("bob")
        node.post("/$CONTEXT/relay", null).body.toString().assert().contains("the node's commands")
        // Without a command client, a handler that sends one fails.
        HttpNode(manifest = manifest, serviceRoutes = ServiceRoutes(handlers)).post("/$CONTEXT/relay", null)
            .status.assert().isEqualTo(500)
    }

    @Test
    fun `a caller that may not act across scopes is refused another scope in admission's sentence (#7630)`() {
        val elsewhere = mapOf(WowHeaders.SCOPE to "tenant=\"other\", owner=\"bob\"")
        // Whether its handler reads or sends, a route's call acts there: the command route's refusal, not a query's.
        listOf(node.get("/$CONTEXT/read", headers = elsewhere), node.post("/$CONTEXT/relay", null, headers = elsewhere))
            .forEach { refused ->
                refused.status.assert().isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.body["detail"].asString().assert().isEqualTo("The caller may not act in another scope.")
            }
        readers.assert().isEmpty()
    }

    @Test
    fun `a handler should read as the caller it acts for, in the scope it names`() {
        node.get(
            "/$CONTEXT/read",
            headers = mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"other\", owner=\"bob\""),
        ).status.assert().isEqualTo(200)
        val (reader, target) = readers.single()
        reader.tenantId.assert().isEqualTo(TENANT)
        target.assert().isEqualTo(TargetScope.of("other", Scope("bob")))
        // Without a query API, a handler that reads fails.
        HttpNode(manifest = manifest, serviceRoutes = ServiceRoutes(handlers, commands = client)).get("/$CONTEXT/read")
            .status.assert().isEqualTo(500)
    }

    @Test
    fun `another service's answer passes through, and a framework code takes the framework's status`() {
        val gone = node.post("/$CONTEXT/peer/gone", null)
        gone.status.assert().isEqualTo(410)
        gone.body!!["code"].asString().assert().isEqualTo("crm.member.gone")
        gone.body["detail"].asString().assert().isEqualTo("Gone.")
        val unhandled = node.post("/$CONTEXT/peer/other", null)
        unhandled.status.assert().isEqualTo(400)
        unhandled.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `a route with two handlers stops the node`() {
        assertThrows<IllegalStateException> {
            HttpNode(manifest = manifest, serviceRoutes = ServiceRoutes(handlers + handlers.first()))
        }.message.assert().contains("service route $CONTEXT.summary has two handlers")
    }

    /**
     * A service route reads `RouteCall.requestId` from `Wow-Request-Id` or configured `requestIdHeaders`, refuses a
     * blank, `wow:`-prefixed or over-long id as `wow.request.malformed`, and generates a time-ordered UUIDv7 when
     * omitted (#7790).
     */
    @Test
    fun `a service route should read configured request-id headers, refuse invalid ids, and generate UUIDv7`() {
        val withCustomHeader = HttpNode(
            manifest = manifest,
            options = WowHttpOptions(requestIdHeaders = listOf(WowHeaders.REQUEST_ID, "X-Request-Id")),
            serviceRoutes = ServiceRoutes(handlers, listOf(denyBob), client, queryApi),
        )
        // Without any request-id header: generated id is a time-ordered UUIDv7.
        val generated = withCustomHeader.get("/$CONTEXT/summaries/mon?limit=1")
        generated.status.assert().isEqualTo(200)
        UUID.fromString(generated.body!!["requestId"].asString()).version().assert().isEqualTo(7)

        // Configured fallback header X-Request-Id is read; Wow-Request-Id takes precedence over it.
        val fromFallback = withCustomHeader.get(
            "/$CONTEXT/summaries/mon?limit=1",
            headers = mapOf("X-Request-Id" to "req-from-proxy"),
        )
        fromFallback.status.assert().isEqualTo(200)
        fromFallback.body!!["requestId"].asString().assert().isEqualTo("req-from-proxy")

        val fromWowHeader = withCustomHeader.get(
            "/$CONTEXT/summaries/mon?limit=1",
            headers = mapOf(WowHeaders.REQUEST_ID to "req-wow", "X-Request-Id" to "req-from-proxy"),
        )
        fromWowHeader.status.assert().isEqualTo(200)
        fromWowHeader.body!!["requestId"].asString().assert().isEqualTo("req-wow")

        // A blank fallback header is ignored and falls back to a generated UUIDv7, matching command routes.
        val blankFallback = withCustomHeader.get(
            "/$CONTEXT/summaries/mon?limit=1",
            headers = mapOf("X-Request-Id" to "   "),
        )
        blankFallback.status.assert().isEqualTo(200)
        UUID.fromString(blankFallback.body!!["requestId"].asString()).version().assert().isEqualTo(7)

        // Blank, wow:-prefixed, and over-long Wow-Request-Id / X-Request-Id are refused with 400 wow.request.malformed.
        val tooLong = "x".repeat(AggregateIds.MAX_LENGTH + 1)
        listOf(
            mapOf(WowHeaders.REQUEST_ID to "   ") to "not blank",
            mapOf(WowHeaders.REQUEST_ID to "wow:derived") to "never starts with wow:",
            mapOf(WowHeaders.REQUEST_ID to tooLong) to "at most ${AggregateIds.MAX_LENGTH} characters",
            mapOf("X-Request-Id" to tooLong) to "at most ${AggregateIds.MAX_LENGTH} characters",
        ).forEach { (headers, expectedDetail) ->
            val refused = withCustomHeader.get("/$CONTEXT/summaries/mon?limit=1", headers = headers)
            refused.status.assert().isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            refused.body["detail"].asString().assert().contains(expectedDetail)
        }
    }

    @Test
    fun `undeclared refusal warnings should deduplicate per context, route, and code`() {
        val code = "shared.summary.odd"
        val billingRoute = ServiceRouteManifest(
            name = "summary",
            route = RouteManifest("GET", "/billing/summaries/{day}"),
        )
        val multiContext = manifest.copyWith(
            contexts = manifest.contexts + ContextManifest(name = "billing", routes = listOf(billingRoute)),
        )
        val multiHandlers = listOf(
            object : ServiceRouteHandler {
                override val context: String = CONTEXT
                override val name: String = "summary"
                override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
                    throw RouteRefusal(code, "Not listed in shop.")
            },
            object : ServiceRouteHandler {
                override val context: String = "billing"
                override val name: String = "summary"
                override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
                    throw RouteRefusal(code, "Not listed in billing.")
            },
        )
        val multiNode = HttpNode(
            manifest = multiContext,
            serviceRoutes = ServiceRoutes(multiHandlers + handlers.filterNot { it.name == "summary" }),
        )
        val logger = LoggerFactory.getLogger(ServiceRouteHandling::class.java) as Logger
        val warnings = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(warnings)
        try {
            multiNode.get("/$CONTEXT/summaries/odd?limit=1").status.assert().isEqualTo(422)
            multiNode.get("/$CONTEXT/summaries/odd?limit=1").status.assert().isEqualTo(422)
            multiNode.get("/billing/summaries/odd").status.assert().isEqualTo(422)
            multiNode.get("/billing/summaries/odd").status.assert().isEqualTo(422)
            warnings.list.filter { it.level == LogLevel.WARN && code in it.formattedMessage }
                .map { it.formattedMessage }
                .assert()
                .containsExactly(
                    "Service route $CONTEXT.summary refused with $code, which it does not list in its errors: " +
                        "declare it in @ServiceRoute(errors).",
                    "Service route billing.summary refused with $code, which it does not list in its errors: " +
                        "declare it in @ServiceRoute(errors).",
                )
        } finally {
            logger.detachAppender(warnings)
        }
    }

    @Test
    fun `a route body past 1000 digits should be refused without parsing it on the error path`() {
        val digits1001 = "1" + "0".repeat(1000)
        val refused = node.post("/$CONTEXT/notes", """{"unknown":1,"text":$digits1001}""")
        refused.status.assert().isEqualTo(400)
        val body = checkNotNull(refused.body)
        body["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
        body["detail"].asString().assert().isEqualTo("The body does not read as the route's request")
    }

    @Test
    fun `a decimal's exponent in a route body should count as the digits it stands for`() {
        node.post("/$CONTEXT/offers", """{"price":1e3,"anything":1e999}""").status.assert().isEqualTo(204)
        offers.single().assert().isEqualTo(Offer(BigDecimal("1000"), BigInteger.TEN.pow(999)))
        val refusedOffers = listOf(
            """"price":1e1000""",
            """"price":1,"anything":[1e1000]""",
            """"price":1e2147483647""",
            """"price":1e2147483648""",
            """"price":1,"anything":[1e2147483648]""",
        )
        for (offer in refusedOffers) {
            val body = "{$offer}"
            val refused = node.post("/$CONTEXT/offers", body)
            refused.status.assert().describedAs(body).isEqualTo(400)
            val problem = checkNotNull(refused.body)
            problem["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
            problem["violations"].toList().map { it["path"].asString() to it["code"].asString() }.assert()
                .containsExactly("body" to FrameworkCodes.ROUTE_MALFORMED)
            problem["detail"].asString().assert().isEqualTo("The body does not read as the route's request")
        }
        offers.assert().hasSize(1)
    }

    private companion object {
        const val CLOSED = "shop.summary.closed"
    }
}
