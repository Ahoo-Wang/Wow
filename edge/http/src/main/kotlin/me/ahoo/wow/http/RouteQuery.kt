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

import kotlinx.coroutines.reactor.mono
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import org.springframework.web.reactive.function.server.HandlerFilterFunction
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.util.pattern.PathPattern

/**
 * Which query parameters each public route reads, by the path pattern it is served at (#7528), for the one filter of
 * the public port ([PublicRequests]) to refuse the rest. A route this table does not name reads none: one added later
 * refuses every query parameter until it says which it reads, rather than dropping them.
 *
 * Filled as the routes are built, before the port serves any request, and only read after.
 */
internal class RouteParameters {
    private val rules = HashMap<String, Rule>()

    /** The route at [pattern] checks its query parameters itself: a command, a state read or trace, a service route. */
    fun own(pattern: String) {
        rules[pattern] = Rule.OWN
    }

    /** The route at [pattern] is the read side's and reads no query parameter: a query, a descriptor, a dataset's. */
    fun read(pattern: String) {
        rules[pattern] = Rule.READ
    }

    /** [pattern] is no route of its own, but the answer of every path no route takes: nothing of it is read. */
    fun noRoute(pattern: String) {
        rules[pattern] = Rule.NO_ROUTE
    }

    /** The rule of the route [request] was routed to, by the pattern the router matched. */
    fun ruleOf(request: ServerRequest): Rule {
        val pattern = request.attribute(RouterFunctions.MATCHING_PATTERN_ATTRIBUTE).orElse(null) as? PathPattern
        return pattern?.let { rules[it.patternString] } ?: Rule.NONE
    }

    enum class Rule {
        /** It checks its query parameters itself. */
        OWN,

        /** The read side's: it reads none, a parameter refused as `wow.query.invalid`. */
        READ,

        /** It reads none, a parameter refused as `wow.request.malformed`: a document, and any route not named. */
        NONE,

        /** No route: it answers 404 whatever the request carries. */
        NO_ROUTE,
    }
}

/**
 * What a route refuses of a request outside its body that it does not read (#7528): a `Wow-Scope` whose syntax does
 * not parse, on any route, read or not, `wow.request.malformed` as each route that reads it refuses it; and a query
 * parameter of a route that reads none, named in the detail and a violation, as [code] says.
 */
internal class RouteQuery(private val statuses: ErrorStatuses) {
    /**
     * The problem of [request]'s `Wow-Scope` when it does not parse, its lines one dictionary: its syntax only, the
     * query routes' including cross-tenant reads; whether a route takes several tenants stays the route's to say.
     */
    fun scopeRefusal(request: ServerRequest): Problem? {
        val lines = request.headers().header(WowHeaders.SCOPE).takeIf { it.isNotEmpty() } ?: return null
        return try {
            ScopeHeader.parseQuery(lines.joinToString(", ") { it.trim() })
            null
        } catch (invalid: IllegalArgumentException) {
            // ScopeHeader names what does not parse in every refusal of its own.
            statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, invalid.message!!)
        }
    }

    /** The problem of [request]'s first query parameter, refused as [code], when it carries one. */
    fun parameterRefusal(request: ServerRequest, code: String): Problem? {
        val name = request.queryParams().keys.firstOrNull() ?: return null
        val detail = "'$name' is a query parameter, which this route does not take: it reads none."
        return statuses.problemOf(code, detail).copyWith(violations = listOf(Violation(name, code, detail)))
    }

    /**
     * The filter of a router whose routes read no query parameter and no `Wow-Scope`, the operator's: either, when it
     * does not parse or is there at all, is `wow.request.malformed`.
     */
    fun noneRead(): HandlerFilterFunction<ServerResponse, ServerResponse> =
        HandlerFilterFunction { request: ServerRequest, next: HandlerFunction<ServerResponse> ->
            val refusal = scopeRefusal(request) ?: parameterRefusal(request, FrameworkCodes.REQUEST_MALFORMED)
            refusal?.let { problem -> mono { problem.respond() } } ?: next.handle(request)
        }
}
