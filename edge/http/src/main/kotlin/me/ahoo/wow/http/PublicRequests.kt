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

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import org.springframework.web.reactive.function.server.HandlerFilterFunction
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import java.util.TreeSet

/**
 * What the public port refuses of a request outside its body, so that nothing a client sends is read silently as
 * something else, or dropped. What is refused on every path alike comes before anything else, the last two, which the
 * route decides, once the caller is authenticated:
 *
 * - **An unknown `Wow-` header** (400 `wow.request.malformed`, naming it): the prefix is Wow's, so a typo (`Wow-Wiat`)
 *   would wait for the default, or act in the caller's own scope. Known are the request headers of [WowHeaders], the
 *   development identity headers of [DevelopmentHeaders] (read in a development profile alone, sent by any client
 *   with the development credential), and the headers the host lists ([listed]: its request facts and request id
 *   headers). A client that sends a header of a newer Wow is answered 400 by an older node: nodes are upgraded before
 *   the clients. The internal port keeps reading what a peer of the next minor version sends.
 * - **A Wow header given twice** (400 `wow.request.malformed`, naming it): a proxy that appends a line must not choose
 *   the value. `Wow-Scope` alone is a dictionary whose lines are read as one, joined by commas (RFC 8941), as
 *   `If-Match`'s are a list (RFC 9110 §5.3).
 * - **The internal port's headers**, `Wow-Call`, `Wow-Reveal` and `Wow-Service` (403 `wow.auth.forbidden`), whatever
 *   the request's credential: a service's call, its revealed read and the service a request names are taken on the
 *   internal port alone, on every route.
 * - **Matrix parameters** in the path (`/shop/cart/c-1;x=1/add-item`, 400 `wow.request.malformed`), as the internal
 *   port's call routes refuse them too ([MatrixParameters]).
 * - **A `Wow-Scope` that does not parse** (400 `wow.request.malformed`), on every route, whether it reads the header or
 *   not ([RouteQuery.scopeRefusal]). This one and the next depend on the route, so they are answered once the caller is
 *   authenticated: without credentials they would tell which paths have a route.
 * - **A query parameter the route does not read** (#7528), named in a violation: a route of the read side
 *   ([RouteParameters.read]) refuses it as `wow.query.invalid`, any other as `wow.request.malformed`; a route that reads
 *   some checks them itself ([RouteParameters.own]). A route the [parameters] table does not name reads none.
 *
 * Its cost per request is one pass over the request's header names, a case-insensitive comparison of four characters
 * each and, for each `Wow-` one, a case-insensitive lookup in a sorted set of a dozen names (no copy of the name), and
 * one pass over the characters of the path's segments, which the router has parsed already; then one lookup of the
 * route's pattern, a look at the query parameters Spring has parsed, and, for a request that carries `Wow-Scope`, a
 * parse of it, which the route that reads it parses again.
 */
internal class PublicRequests(
    private val statuses: ErrorStatuses,
    listed: Collection<String> = emptyList(),
    /** Which query parameters each route reads; every route reads none without it. */
    private val parameters: RouteParameters = RouteParameters(),
    /** The host's own-space header: when not `Wow-Space`, `Wow-Space` is refused instead of dropped. */
    private val spaceHeader: String = WowHeaders.SPACE,
) : HandlerFilterFunction<ServerResponse, ServerResponse> {
    private val known: Set<String> = knownHeaders(listed)
    private val matrix = MatrixParameters(statuses)
    private val query = RouteQuery(statuses)

    override fun filter(request: ServerRequest, next: HandlerFunction<ServerResponse>): Mono<ServerResponse> {
        val refusal = refusal(request)
        if (refusal == null) {
            outsideTheBody(request)?.let { request.attributes()[HELD] = it }
        }
        val response = refusal?.let { Mono.just(it.toResponse()) } ?: next.handle(request)
        val read = SecurityHeaders.isRead(request.method())
        return response.map(if (read) SecurityHeaders::wrapRead else SecurityHeaders::wrap)
    }

    /**
     * The problem [request] is refused with on any path, or null when it goes on to its route. It is the same whether
     * the path has a route or not, so it may be answered before the caller is known.
     */
    fun refusal(request: ServerRequest): Problem? {
        val headers = request.headers().asHttpHeaders()
        for (name in headers.headerNames()) {
            if (name.startsWith(PREFIX, ignoreCase = true)) {
                val lines = headers.get(name)?.size ?: 0
                header(name, lines)?.let { return it }
            }
        }
        return matrix.refusal(request)
    }

    /**
     * The problem of what [request] carries outside its body that its route does not read, or null. It depends on
     * the route, so it is held ([HELD]) for the route's [Authenticator][me.ahoo.wow.http.caller.Authenticator], which
     * answers it once the caller is known: without credentials a path that has a route and one that has none are
     * both answered 401.
     */
    private fun outsideTheBody(request: ServerRequest): Problem? {
        val rule = parameters.ruleOf(request)
        if (rule == RouteParameters.Rule.NO_ROUTE) return null
        return query.scopeRefusal(request) ?: when (rule) {
            RouteParameters.Rule.READ -> query.parameterRefusal(request, FrameworkCodes.QUERY_INVALID)
            RouteParameters.Rule.NONE -> query.parameterRefusal(request, FrameworkCodes.REQUEST_MALFORMED)
            else -> null
        }
    }

    /** The problem of the Wow header [name] given in [lines] lines, or null when it is read. */
    private fun header(name: String, lines: Int): Problem? = when {
        name in InternalPortHeaders -> InternalPortHeaders.refusal(name, statuses)

        name.equals(WowHeaders.SPACE, ignoreCase = true) && !spaceHeader.equals(WowHeaders.SPACE, ignoreCase = true) ->
            malformed("${WowHeaders.SPACE} is not read on this host: send $spaceHeader instead.")

        name !in known -> malformed(
            "$name is not a header of Wow's: the public port takes ${KNOWN.joinToString()} under the prefix $PREFIX.",
        )

        lines > 1 && !name.equals(WowHeaders.SCOPE, ignoreCase = true) ->
            malformed("$name is given $lines times; it is given once.")

        else -> null
    }

    private fun malformed(detail: String): Problem = statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, detail)

    companion object {
        /** The request attribute that holds the problem [outsideTheBody] found, until the caller is known. */
        private val HELD: String = "${PublicRequests::class.java.name}.held"

        /** The problem held for [request], which its route answers an authenticated caller with; null without one. */
        fun heldFor(request: ServerRequest): Problem? = request.attributes()[HELD] as? Problem

        /**
         * The filter of a router on the public port as the host's [options] configure it: the request facts and request
         * id headers it lists are known, and [parameters] says which query parameters each route reads (none, without
         * it). Every router of the public port, the operator's among them, is filtered by one.
         */
        fun of(
            statuses: ErrorStatuses,
            options: WowHttpOptions,
            parameters: RouteParameters = RouteParameters(),
        ): PublicRequests =
            PublicRequests(statuses, options.requestFacts + options.requestIdHeaders, parameters, options.spaceHeader)

        /** Builds the case-insensitive set of `Wow-*` headers accepted on the public port. */
        internal fun knownHeaders(listed: Collection<String>): Set<String> =
            (KNOWN + listed).toCollection(TreeSet(String.CASE_INSENSITIVE_ORDER))

        /**
         * Whether a single occurrence of a `Wow-*` header [name] is accepted on the public port for [known] and
         * [spaceHeader]; matches [header]'s refusal conditions without allocating a [Problem].
         */
        internal fun isAllowedPublicWowHeader(
            name: String,
            known: Set<String>,
            spaceHeader: String,
        ): Boolean = name !in InternalPortHeaders &&
            !(
                name.equals(WowHeaders.SPACE, ignoreCase = true) &&
                    !spaceHeader.equals(WowHeaders.SPACE, ignoreCase = true)
                ) &&
            name in known

        /** The prefix of Wow's headers, which no other header may take on the public port. */
        const val PREFIX: String = "Wow-"

        /** The `Wow-` headers the public port takes, whatever the host lists. */
        val KNOWN: List<String> = listOf(
            WowHeaders.REQUEST_ID,
            WowHeaders.WAIT,
            WowHeaders.WAIT_TIMEOUT,
            WowHeaders.SCOPE,
            WowHeaders.SPACE,
            DevelopmentHeaders.USER,
            DevelopmentHeaders.OWNER,
            DevelopmentHeaders.ROLES,
            DevelopmentHeaders.TENANT,
            DevelopmentHeaders.APP,
        )
    }
}
