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

package me.ahoo.wow.openapi

import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.type
import java.util.Locale
import me.ahoo.wow.openapi.WowHttpContract as Http

/**
 * The parameters and response headers the routes share, as `components.parameters` and `components.headers`: the Wow
 * request headers, the path variables and the query parameters of the state reads.
 */
internal object OpenApiParameters {
    /** A command route's aggregate id, bounded as admission bounds it (`AggregateIds.oversized`). */
    const val ID: String = "id"

    /** A state read's or a trace's aggregate id, which the read refuses only blank (`StateHandler`). */
    const val READ_ID: String = "readId"
    const val DATASET_CONTEXT: String = "context"
    const val DATASET: String = "dataset"

    /**
     * The headers every command route reads, in order, whether its path names the aggregate's id or not; `If-Match` with
     * [ifMatch], on every command but a built-in aggregate's.
     */
    fun commandHeaders(options: OpenApiOptions, ifMatch: Boolean = true): List<Map<String, Any?>> = listOfNotNull(
        ref(Http.REQUEST_ID_HEADER),
        ref(Http.WAIT_HEADER),
        ref(Http.WAIT_TIMEOUT_HEADER),
        ref(Http.SCOPE_HEADER),
        space(options).asParameter(),
        ref(Http.TRACEPARENT_HEADER),
        ref(Http.TRACESTATE_HEADER),
        ref(Http.BAGGAGE_HEADER),
        ref(Http.IF_MATCH_HEADER).takeIf { ifMatch },
    )

    fun ref(name: String): Map<String, Any?> = Json.ref(Json.PARAMETERS, name)

    /**
     * A header parameter the host configures: [key] is its name in `components.parameters`, or null when the header's
     * name is no component key (one of the token characters a key does not take, `~` or `!`, say), and the parameter
     * is written inline on each operation instead.
     */
    class HostParameter(val key: String?, val parameter: Map<String, Any?>) {
        /** Reference to `components.parameters/[key]`, or [parameter] inline when [key] is null. */
        fun asParameter(): Map<String, Any?> = key?.let(::ref) ?: parameter
    }

    /**
     * The host's own-space header parameter ([OpenApiOptions.spaceHeader]): `Wow-Space` by default, or an integration's
     * own space header such as `CoSec-Space-Id` in place of `Wow-Space`.
     */
    fun space(options: OpenApiOptions): HostParameter {
        val name = options.spaceHeader
        return HostParameter(
            key = name.takeIf { COMPONENT_KEY.matches(it) && it !in FIXED_KEYS },
            parameter = header(name, SPACE_DESCRIPTION),
        )
    }

    /**
     * The command headers the host adds, each a parameter of every command: the request id headers beside
     * `Wow-Request-Id` ([OpenApiOptions.requestIdHeaders]), then, with [facts], the request facts
     * ([OpenApiOptions.requestFacts]); a service route reads the request id headers alone.
     * Header names compare ignoring case, as HTTP compares them: a name a framework parameter or the host's space header
     * already has, or one an earlier header of the host has, is left to it, so no operation lists a header twice.
     */
    fun host(options: OpenApiOptions, facts: Boolean = true): List<HostParameter> {
        val framework = all(options)
        val taken = framework.values.mapNotNull { it as? Map<*, *> }.filter { it["in"] == "header" }
            .mapTo(mutableSetOf()) { it["name"].toString().lowercase(Locale.ROOT) }
        taken += options.spaceHeader.lowercase(Locale.ROOT)
        val named = options.requestIdHeaders.map { it to REQUEST_ID_DESCRIPTION } +
            options.requestFacts.takeIf { facts }.orEmpty().map { it to FACT_DESCRIPTION }
        return named.filter { (name, _) -> taken.add(name.lowercase(Locale.ROOT)) }.map { (name, description) ->
            HostParameter(name.takeIf { COMPONENT_KEY.matches(it) && it !in framework }, header(name, description))
        }
    }

    /** What a key of `components` may be (OpenAPI 3.1, Components Object). */
    private val COMPONENT_KEY = Regex("^[a-zA-Z0-9._-]+$")

    private val FIXED_KEYS: Set<String> = setOf(
        ID,
        READ_ID,
        DATASET_CONTEXT,
        DATASET,
        Http.REQUEST_ID_HEADER,
        Http.WAIT_HEADER,
        Http.WAIT_TIMEOUT_HEADER,
        Http.SCOPE_HEADER,
        Http.TRACEPARENT_HEADER,
        Http.TRACESTATE_HEADER,
        Http.BAGGAGE_HEADER,
        Http.IF_MATCH_HEADER,
        Http.IF_NONE_MATCH_HEADER,
        Http.LAST_EVENT_ID_HEADER,
        Http.VERSION_PARAMETER,
        Http.AT_PARAMETER,
        Http.MIN_VERSION_PARAMETER,
        Http.FROM_PARAMETER,
        Http.TO_PARAMETER,
        Http.LIMIT_PARAMETER,
        Http.TAG_PARAMETER,
    )

    private const val SPACE_DESCRIPTION: String = "The space, among the caller's own, to act in."

    private const val REQUEST_ID_DESCRIPTION: String = "The command's request id when `${Http.REQUEST_ID_HEADER}` " +
        "is absent, as an integration of the service reads it: a command sent again under the same one is the same " +
        "request."

    private const val FACT_DESCRIPTION: String = "Copied into the command as a request fact " +
        "(`wow.http.request-facts`), a long value cut, and written into its event stream."

    /** A command route's aggregate id path parameter (`{id}`), bounded as admission bounds it. */
    fun commandId(): Map<String, Any?> = path(
        ID,
        "The aggregate's id: at most ${AggregateIdLimits.MAX_LENGTH} characters (UTF-16 units), by the id rule.",
        obj("type" to "string", "minLength" to 1, "maxLength" to AggregateIdLimits.MAX_LENGTH),
    )

    fun all(options: OpenApiOptions): Map<String, Any?> {
        val space = space(options)
        val parameters = LinkedHashMap<String, Any?>()
        for ((key, value) in fixedAll()) {
            parameters[key] = value
            if (key == Http.SCOPE_HEADER) {
                space.key?.let { parameters[it] = space.parameter }
            }
        }
        return parameters
    }

    @Suppress("LongMethod") // One table of every parameter, one entry each.
    private fun fixedAll(): Map<String, Any?> = linkedMapOf(
        // The bounds each route's own check enforces (#7317): admission refuses a longer id, a read only a blank one.
        ID to commandId(),
        READ_ID to path(ID, "The aggregate's id; a blank one is refused.", obj("type" to "string", "minLength" to 1)),
        DATASET_CONTEXT to path(DATASET_CONTEXT, "The context the dataset belongs to."),
        DATASET to path(DATASET, "The dataset's name in its context."),
        Http.REQUEST_ID_HEADER to header(
            Http.REQUEST_ID_HEADER,
            "The caller's id of the request: a command keeps it as its request id, so a retry with the same one " +
                "is deduplicated; a service route's handler reads it as its call's.",
        ),
        Http.WAIT_HEADER to header(
            Http.WAIT_HEADER,
            "The wait plan: hops separated by `>`, each `accepted`, `committed`, `snapshot`, `queryable` (the " +
                "store the aggregate's snapshot queries read holds the commit) or `handled(subscription)`, with an " +
                "optional `(context)`, such as " +
                "`handled(order/payment-saga) > committed(inventory)`. Without it the command waits for its snapshot. " +
                "A plan longer than ${WaitHeader.MAX_LENGTH} characters, or of more hops than the node's " +
                "`wow.wait.max-hops` (16 by default, ${WaitHeader.MAX_HOPS} at most), is 400 `wow.wait.invalid`.",
            obj("type" to "string", "maxLength" to WaitHeader.MAX_LENGTH),
        ),
        Http.WAIT_TIMEOUT_HEADER to header(
            Http.WAIT_TIMEOUT_HEADER,
            "How long to wait: `500ms`, `10s`, `1m` or an ISO-8601 duration (`PT10S`).",
        ),
        Http.SCOPE_HEADER to header(
            Http.SCOPE_HEADER,
            "The scope to act in, for a caller allowed to act across scopes: an RFC 8941 dictionary. " +
                "On a query route, `tenant=*` or an inner list of tenants reads across tenants when " +
                "`wow.query.allow-cross-tenant` is on.",
        ),
        Http.TRACEPARENT_HEADER to header(
            Http.TRACEPARENT_HEADER,
            "The W3C trace context of the caller's span: the command's admission continues the trace.",
        ),
        Http.TRACESTATE_HEADER to header(Http.TRACESTATE_HEADER, "The W3C trace state that goes with `traceparent`."),
        Http.BAGGAGE_HEADER to header(Http.BAGGAGE_HEADER, "The W3C baggage that goes with `traceparent`."),
        Http.IF_MATCH_HEADER to header(
            Http.IF_MATCH_HEADER,
            "The version the aggregate is expected at, as an entity tag: `\"3\"`. A mismatch is 412.",
        ),
        Http.IF_NONE_MATCH_HEADER to header(
            Http.IF_NONE_MATCH_HEADER,
            "The entity tag the client holds: 304 when it is still the current one.",
        ),
        Http.LAST_EVENT_ID_HEADER to header(
            Http.LAST_EVENT_ID_HEADER,
            "Resumes a streamed `list` strictly after this position, the `id` of the last `row` event read: send the " +
                "same query body again. A position of another model or sort is `wow.query.invalid`.",
        ),
        Http.VERSION_PARAMETER to query(Http.VERSION_PARAMETER, minimum(1), "Reads the state at this version."),
        Http.AT_PARAMETER to query(
            Http.AT_PARAMETER,
            obj("type" to "string", "format" to "date-time"),
            "Reads the state after the last commit at or before this ISO-8601 instant.",
        ),
        Http.MIN_VERSION_PARAMETER to query(
            Http.MIN_VERSION_PARAMETER,
            minimum(1),
            "Reads the latest state at this version or later, a command result's version, so a client reads its " +
                "own writes; not with version or at.",
        ),
        Http.FROM_PARAMETER to query(Http.FROM_PARAMETER, minimum(1), "The first version of the trace; 1 by default."),
        Http.TO_PARAMETER to query(Http.TO_PARAMETER, minimum(1), "The last version of the trace; the last by default."),
        Http.LIMIT_PARAMETER to query(
            Http.LIMIT_PARAMETER,
            obj("type" to "integer", "minimum" to 1, "maximum" to Http.MAX_TRACE_LIMIT),
            "The most commits the trace holds; ${Http.DEFAULT_TRACE_LIMIT} by default.",
        ),
        Http.TAG_PARAMETER to query(
            Http.TAG_PARAMETER,
            obj("type" to "string", "minLength" to 1),
            "Optional tag filter: lists only datasets carrying this tag.",
        ),
    )

    fun headers(): Map<String, Any?> = linkedMapOf(
        Http.ETAG_HEADER to obj(
            "description" to "The entity tag of the representation, which If-None-Match names to be answered 304.",
            "schema" to type("string"),
        ),
        Http.CACHE_CONTROL_HEADER to obj(
            "description" to "`${Http.CACHE_CONTROL}` on every tagged answer, its 304 included: who may read it, and " +
                "what it reads, is the caller's, so a shared cache stores none of it, and a private one asks again " +
                "with If-None-Match each time.",
            "schema" to obj("type" to "string", "enum" to listOf(Http.CACHE_CONTROL)),
        ),
        Http.RETRY_AFTER_HEADER to obj(
            "description" to "The seconds after which the request may be retried.",
            "schema" to type("integer"),
        ),
        Http.FRESHNESS_HEADER to obj(
            "description" to "How fresh the data behind the query answer is: `current` (caught up within the 1-minute " +
                "lag window with no parked entries), `rebuilding` (rebuilding, backfilling, or cold-starting), " +
                "`behind` (lagging past 1 minute or holding a parked entry), or `unknown` (reading from a replica, an " +
                "outside table, a sink this node does not run, or no fresh sample yet).",
            "required" to true,
            "schema" to obj("type" to "string", "enum" to Http.FRESHNESS_VALUES),
        ),
    )

    /**
     * The `Wow-Freshness` of a service route's answer, written inline and optional: the shared one of [headers] is
     * required, as every query answer carries it, where a route's carries it only when its handler reports one.
     */
    fun routeFreshness(): Map<String, Any?> = obj(
        Http.FRESHNESS_HEADER to obj(
            "description" to "How fresh the data behind the route's answer is, the worst of what it read " +
                "(`current` < `unknown` < `rebuilding` < `behind`). Present when the route reports read freshness; " +
                "absent otherwise.",
            "schema" to obj("type" to "string", "enum" to Http.FRESHNESS_VALUES),
        ),
    )

    /** A whole number from [value], which the read parses as an `Int` (`StateHandler.number`): at most its maximum. */
    private fun minimum(value: Int): Map<String, Any?> =
        obj("type" to "integer", "format" to "int32", "minimum" to value, "maximum" to Int.MAX_VALUE)

    private fun path(name: String, description: String, schema: Map<String, Any?> = type("string")): Map<String, Any?> =
        obj(
            "name" to name,
            "in" to "path",
            "required" to true,
            "description" to description,
            "schema" to schema,
        )

    private fun header(
        name: String,
        description: String,
        schema: Map<String, Any?> = type("string"),
    ): Map<String, Any?> = obj("name" to name, "in" to "header", "description" to description, "schema" to schema)

    private fun query(name: String, schema: Map<String, Any?>, description: String): Map<String, Any?> =
        obj("name" to name, "in" to "query", "description" to description, "schema" to schema)
}
