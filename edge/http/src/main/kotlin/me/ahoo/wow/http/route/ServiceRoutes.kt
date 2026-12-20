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

package me.ahoo.wow.http.route

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.jsonBytesResponse
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import me.ahoo.wow.kernel.route.RouteCallCommands
import me.ahoo.wow.kernel.route.RouteCallQueries
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.id.GlobalIdGenerator
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.buildAndAwait
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.javaType

/**
 * The service routes a node serves: the [handlers] the modules' model providers bind, the
 * [authorizers] every call passes, and the [commands] a handler sends and the [queries] it runs as its caller.
 */
@InternalWowApi
class ServiceRoutes(
    val handlers: List<ServiceRouteHandler> = emptyList(),
    val authorizers: List<ServiceRouteAuthorizer> = emptyList(),
    val commands: CommandClient? = null,
    val queries: QueryApi? = null,
) {
    /**
     * The handler of each of [manifest]'s service routes, by context and name; an [IllegalStateException] naming every
     * route without a handler and every handler without a route, so a node whose Manifest and bindings disagree does
     * not start.
     */
    fun bind(manifest: Manifest): Map<Pair<String, String>, ServiceRouteHandler> {
        val byName = handlers.associateBy { it.context to it.name }
        val listed = manifest.contexts.flatMap { context -> context.routes.map { context.name to it.name } }
        val unbound = listed.filter { it !in byName }
        val unlisted = byName.keys.filter { it !in listed.toSet() }
        check(unbound.isEmpty() && unlisted.isEmpty() && byName.size == handlers.size) {
            buildList {
                unbound.forEach { add("service route ${it.first}.${it.second} has no handler") }
                unlisted.forEach { add("the handler of ${it.first}.${it.second} is no route of the Manifest") }
                handlers.groupBy { it.context to it.name }.filterValues { it.size > 1 }.keys
                    .forEach { add("service route ${it.first}.${it.second} has two handlers") }
            }.joinToString("; ", postfix = ".")
        }
        return byName
    }

    @InternalWowApi
    companion object {
        @JvmField
        val NONE: ServiceRoutes = ServiceRoutes()

        private const val LITERAL = 0
        private const val PARTIAL = 1
        private const val VARIABLE_RANK = 2
        private const val WILDCARD = 3
        private const val END = 4
        private const val CATCH_ALL = 5

        /** A path segment that is a plain template variable alone: `{id}` (matches `ManifestMerger.VARIABLE`). */
        private val VARIABLE = Regex("\\{[A-Za-z_][A-Za-z0-9_]*}")

        /** A multi-segment catch-all segment: `**` or `{*rest}`. */
        private val CATCH_ALL_SEGMENT = Regex("\\*\\*|\\{\\*[^}]+}")

        /** Characters the edge reads as a pattern in a path segment. */
        private val PATTERN = setOf('{', '*', '?')

        private val SPECIFICITY: Comparator<ServiceRouteManifest> = Comparator { first, second ->
            comparePaths(first.route.path, second.route.path)
        }

        /**
         * [routes] in the order the edge mounts them: more specific templates first, segment by segment from left to
         * right, so of two overlapping routes of one context and method the more specific one answers whatever the
         * routes are named or which fragment declared them (#7627). Each segment ranks: literal < partial or regex
         * pattern < plain `{variable}` < single-segment `*` < path end < multi-segment catch-all (`**`, `{*rest}`).
         * Ties keep the input's order.
         */
        internal fun order(routes: List<ServiceRouteManifest>): List<ServiceRouteManifest> =
            routes.sortedWith(SPECIFICITY)

        internal fun comparePaths(first: String, second: String): Int {
            val left = segments(first)
            val right = segments(second)
            val length = maxOf(left.size, right.size)
            for (index in 0 until length) {
                val diff = rank(left.getOrNull(index)) - rank(right.getOrNull(index))
                if (diff != 0) return diff
            }
            return 0
        }

        private fun segments(path: String): List<String> =
            path.trim('/').let { if (it.isEmpty()) emptyList() else it.split('/') }

        private fun rank(segment: String?): Int = when {
            segment == null -> END
            CATCH_ALL_SEGMENT.matches(segment) -> CATCH_ALL
            segment == "*" -> WILDCARD
            VARIABLE.matches(segment) -> VARIABLE_RANK
            segment.any { it in PATTERN } -> PARTIAL
            else -> LITERAL
        }
    }
}

/**
 * Answers a call of a service route: the caller authenticated, refused if it carries `Wow-Call` (the public port's
 * rule) or names another scope it may not act in, then asked of the authorizers ([ServiceRouteAuthorizer.allOf]),
 * then the route's handler called with the parameters read from the request. Its answer is written as JSON, `Unit` as
 * `204 No Content`; a [RouteRefusal] is the problem of its code, `422` unless the context's (or the framework's)
 * table says otherwise, and a domain code the route does not list is logged once; a parameter that does not read is
 * `400 wow.route.malformed`, its violation naming the parameter. Any other failure of the handler is the route's
 * caller's to answer ([me.ahoo.wow.http.problem.FailureProblems], in the route's context): a [WowProblemException],
 * another service's answer the handler relays, passes through with its status, code and result, and a failure of the
 * application's own is answered by its mappers.
 */
internal class ServiceRouteHandling(
    private val routes: ServiceRoutes,
    private val authenticator: Authenticator,
    private val headers: RequestHeaders,
    private val statuses: ErrorStatuses,
    private val targets: QueryTargets,
    private val options: WowHttpOptions = WowHttpOptions(),
    private val ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7,
) {
    private val authorizer = ServiceRouteAuthorizer.allOf(routes.authorizers)
    private val undeclared = ConcurrentHashMap.newKeySet<Triple<String, String, String>>()

    suspend fun handle(
        request: ServerRequest,
        context: ContextManifest,
        route: ServiceRouteManifest,
        handler: ServiceRouteHandler,
    ): ServerResponse {
        val caller = authenticator.authenticate(request)
        refuseCall(request)
        // A target of the caller's own tenant and scope is none, unless the service reserves it (#7498): the call, its
        // reads and its commands name none.
        val target = targets.targetOf(caller, headers.target(request))
        val acting = admit(request, context, route, caller, target)
        // As a command's: an Accept it cannot answer is 406, a body it takes is JSON or 415 (#6818), and a POST takes
        // its type with no body too, which a cross-site page cannot send without a preflight (#7331).
        Negotiation.checkAcceptable(request, alsoEventStream = false)
        val post = request.method() == HttpMethod.POST
        if (route.request != null || post) {
            Negotiation.checkJsonBody(
                request,
                if (route.request != null) "A route's body" else "A POST to a service route",
                typeRequired = post,
            )
        }
        val requestId = requestIdOf(request)
        val body = if (route.request != null) request.awaitBytesOrNull() else null
        val call = Call(
            caller = caller,
            acting = acting,
            target = target,
            requestId = requestId,
            requests = RouteCallRequests("${context.name}.${route.name}", caller, target, requestId),
            client = routes.commands,
            queryApi = routes.queries,
        )
        val answer = answer(context, route) {
            checkQuery(request, route)
            handler.handle(call, Parameters(request, body))
        }
        if (answer == null || answer == Unit) return ServerResponse.noContent().buildAndAwait()
        return jsonBytesResponse(HttpStatus.OK, HttpJson.write(answer))
    }

    /**
     * [caller] as it acts on [route]: in the [target] scope it may name, allowed by the authorizers; a problem refusing
     * it otherwise.
     */
    private suspend fun admit(
        request: ServerRequest,
        context: ContextManifest,
        route: ServiceRouteManifest,
        caller: Caller,
        target: TargetScope?,
    ): Caller {
        val acting = try {
            targets.acting(caller, target)
        } catch (refused: QueryTargetException) {
            throw problem(FrameworkCodes.AUTH_FORBIDDEN, refused.message)
        }
        val action = RouteAction(
            context.name,
            route.name,
            route.route.method,
            request.path(),
            acting.tenantId,
            acting.scope,
        )
        val decision = authorizer.authorize(caller, action)
        if (decision is Authorization.Denied) {
            throw ProblemException(statuses.problemOf(decision.code, decision.message, context.name))
        }
        return acting
    }

    /**
     * Refuses a query parameter [route] does not declare, and a declared one given twice, of which no value would be
     * the one read (#7053), as a state read does: the handler reads the first value of a name it asks for, and none of
     * another, so either would be dropped.
     */
    private fun checkQuery(request: ServerRequest, route: ServiceRouteManifest) {
        val declared = route.parameters.filter { it.location == RouteParameterManifest.Location.QUERY }
            .map { it.name }
        request.queryParams().forEach { (name, values) ->
            if (name !in declared) {
                val takes = declared.joinToString { "'$it'" }.ifEmpty { "none" }
                throw MalformedRouteRequestException(
                    name,
                    "'$name' is no query parameter of this route; it takes $takes.",
                )
            }
            if (values.size > 1) {
                throw MalformedRouteRequestException(name, "'$name' is given ${values.size} times; it is given once.")
            }
        }
    }

    /** A service's call (`Wow-Call`) is taken on the internal port alone. */
    private fun refuseCall(request: ServerRequest) {
        if (request.headers().firstHeader(WowHeaders.CALL) != null) {
            throw problem(FrameworkCodes.AUTH_FORBIDDEN, "A service's call (Wow-Call) is not taken on the public port.")
        }
    }

    /**
     * Reads [request]'s id from `Wow-Request-Id` or the configured [requestIdHeaders], validating it as command
     * admission does (never blank, never over-long, never under the framework's `wow:` prefix), or generates a new
     * time-ordered UUIDv7 (#7790).
     */
    private fun requestIdOf(request: ServerRequest): String {
        val id = headers.requestId(request, options.requestIdHeaders) ?: return ids.next()
        val invalid = when {
            id.isBlank() -> "A request id, when given, is not blank."
            DerivedIds.isFrameworkRequestId(id) ->
                "A request id never starts with ${DerivedIds.PREFIX}: the framework gives those to its own commands."
            else -> AggregateIds.oversized("request id", id)
        }
        if (invalid != null) {
            throw problem(FrameworkCodes.REQUEST_MALFORMED, invalid)
        }
        return id
    }

    /** What [handle] answers, its refusal and its malformed parameter turned into their problems. */
    private suspend fun answer(
        context: ContextManifest,
        route: ServiceRouteManifest,
        handle: suspend () -> Any?
    ): Any? =
        try {
            handle()
        } catch (malformed: MalformedRouteRequestException) {
            val detail = malformed.message ?: "The request does not read."
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.ROUTE_MALFORMED, detail).copyWith(
                    violations = listOf(Violation(malformed.parameter, FrameworkCodes.ROUTE_MALFORMED, detail)),
                ),
            )
        } catch (refusal: RouteRefusal) {
            val framework = refusal.code.startsWith(FrameworkCodes.PREFIX)
            val key = Triple(context.name, route.name, refusal.code)
            if (!framework && refusal.code !in route.errors && undeclared.add(key)) {
                logger.warn {
                    "Service route ${context.name}.${route.name} refused with ${refusal.code}, which it does not " +
                        "list in its errors: declare it in @ServiceRoute(errors)."
                }
            }
            throw ProblemException(
                statuses.problemOf(
                    refusal.code,
                    refusal.message,
                    context.name
                ).copyWith(
                    extensions = statuses.domainExtensions(
                        refusal.extensions,
                        refusal.code,
                        ErrorStatuses.KEPT_NOWHERE,
                    ),
                ),
            )
        }

    private fun problem(code: String, detail: String) = ProblemException(statuses.problemOf(code, detail))

    /**
     * A call as its handler sees it: the authenticated [caller], and beside it the tenant and scope the call acts in,
     * [acting]'s. Its reads run as [acting], the caller in that tenant and scope, in the [target] its `Wow-Scope`
     * named ([RouteCallQueries]): each read of a type held to the read side's rule of a target, as a query route's is
     * (a type whose tenant is fixed refuses a target naming another). Its commands are sent as [caller] in
     * the [target] its `Wow-Scope` named ([RouteCallCommands]): admission records the caller as their operator, in its
     * own tenant, acting elsewhere, and asks the caller itself whether it may act there (#7526). A command with no
     * request id of its own takes the call's next of [requests], derived from [requestId] (#8973).
     */
    private class Call(
        override val caller: Caller,
        private val acting: Caller,
        private val target: TargetScope?,
        override val requestId: String,
        private val requests: RouteCallRequests,
        private val client: CommandClient?,
        private val queryApi: QueryApi?,
    ) : RouteCall {
        override val tenantId: String get() = acting.tenantId

        override val scope: Scope get() = acting.scope

        override val commands: CommandClient
            get() = RouteCallCommands.of(
                checkNotNull(client) { "This node gives its service routes no command client." },
                caller,
                target,
                requests,
            )

        override val queries: Queries
            get() = RouteCallQueries.of(
                checkNotNull(queryApi) { "This node gives its service routes no query API." },
                caller,
                acting,
                target,
            )
    }

    /** The request's parameters, read as their route's function asks. */
    private class Parameters(private val request: ServerRequest, private val body: ByteArray?) : RouteRequest {
        override fun <T : Any> path(name: String, type: KClass<T>): T =
            read(name, "path variable", request.pathVariable(name), type)

        override fun <T : Any> query(name: String, type: KClass<T>): T? =
            request.queryParam(name).orElse(null)?.let { read(name, "query parameter", it, type) }

        @OptIn(ExperimentalStdlibApi::class)
        override fun <T> body(type: KType): T {
            val bytes = body?.takeIf { it.isNotEmpty() }
                ?: throw MalformedRouteRequestException(BODY, "The route takes a body, and the request has none.")
            val javaType = HttpJson.mapper.typeFactory.constructType(type.javaType)
            // Read as a command's body is (reference/json-values.md): a property given twice, or one its type does not
            // have, is refused, where the node's lenient reader keeps the last and ignores the other.
            val value: T = try {
                STRICT.forType(javaType).readValue(bytes)
            } catch (failure: tools.jackson.core.JacksonException) {
                val why = FAILURES.duplicateIn(bytes)
                    ?: treeOf(bytes)?.let { FAILURES.of(it, javaType.rawClass, failure) }
                val where = why?.let { ": ${it.path.ifEmpty { "the body" }}: ${it.message}" }.orEmpty()
                val detail = "The body does not read as the route's request$where"
                throw MalformedRouteRequestException(BODY, detail, failure)
            }
            nullIn(value, type, "The body")?.let { where ->
                throw MalformedRouteRequestException(BODY, "$where is null, which the route's request does not allow.")
            }
            return value
        }

        /**
         * Where [value] holds a null its Kotlin [type] allows none at, as a message names it: the value itself, or an
         * element of a collection or an array, or a map's value, at any depth. The Java type the body is read as has
         * no nullability, so Jackson reads such a null as it is; a null property of a class it reads refuses itself.
         */
        private fun nullIn(value: Any?, type: KType, where: String): String? {
            if (value == null) return where.takeUnless { type.isMarkedNullable }
            val element = type.arguments.lastOrNull()?.type ?: return null
            return when (value) {
                is Collection<*> -> elementIn(value.asIterable(), element, where)
                is Array<*> -> elementIn(value.asIterable(), element, where)
                is Map<*, *> -> value.entries.firstNotNullOfOrNull { (key, item) ->
                    nullIn(item, element, "$where's $key")
                }
                else -> null
            }
        }

        private fun elementIn(elements: Iterable<Any?>, type: KType, where: String): String? =
            elements.withIndex().firstNotNullOfOrNull { (index, item) -> nullIn(item, type, "$where's element $index") }

        /**
         * [value] as a [type] of the route's schema: a number as JSON writes one, ASCII digits with no `+`, leading
         * zero or white space, and no `NaN` or `Infinity`; a whole number without a fraction or an exponent.
         */
        @Suppress("UNCHECKED_CAST")
        private fun <T : Any> read(name: String, what: String, value: String, type: KClass<T>): T {
            val read: Any? = when (type) {
                String::class -> value
                Int::class -> value.takeIf(INTEGER::matches)?.toIntOrNull()
                Long::class -> value.takeIf(INTEGER::matches)?.toLongOrNull()
                Double::class -> value.takeIf(NUMBER::matches)?.toDoubleOrNull()
                Boolean::class -> value.toBooleanStrictOrNull()
                else -> type.java.enumConstants?.firstOrNull { (it as Enum<*>).name == value }
            }
            return read as T? ?: throw MalformedRouteRequestException(
                name,
                "The $what $name is '$value', which is not ${readAs(type)}.",
            )
        }

        /** What a parameter of [type] may be, in the words of its schema: never the name of a class of the server's. */
        private fun readAs(type: KClass<*>): String = when (type) {
            Int::class, Long::class -> "a whole number of its range"
            Double::class -> "a number"
            Boolean::class -> "true or false"
            else -> "one of ${type.java.enumConstants.orEmpty().joinToString { (it as Enum<*>).name }}"
        }
    }

    private companion object {
        const val BODY = "body"

        /** Why a body does not read, by its property's path and in Wow's words. */
        val FAILURES = HttpJson.failures

        /** The reader of a route's body: duplicates and unknown properties refused, as a command's. */
        val STRICT: ObjectReader = FAILURES.requestReader.with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

        /** [bytes] as a tree under the request reader's limits, or null when they are not valid request JSON. */
        fun treeOf(bytes: ByteArray): JsonNode? = FAILURES.readRequestTree(bytes)

        /** A whole number as JSON writes it. */
        val INTEGER = Regex("-?(0|[1-9][0-9]*)")

        /** A number as JSON writes it (RFC 8259 §6). */
        val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        val logger = KotlinLogging.logger {}
    }
}
