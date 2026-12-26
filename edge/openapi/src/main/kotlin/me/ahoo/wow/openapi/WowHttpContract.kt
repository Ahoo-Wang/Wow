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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.api.wire.WowStreamEvents
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.PublicRoutes

/**
 * The names of the public port's routes, headers, and SSE events that the Manifest does not carry and the document
 * describes: derived from [PublicRoutes], [CommandRoutes], [WowHeaders], and [WowStreamEvents], and verified against
 * `wow-http` in `OpenApiRouteTest`.
 */
@InternalWowApi
object WowHttpContract {
    /** Serves the Manifest the routes were built from. */
    const val MANIFEST_PATH: String = PublicRoutes.MANIFEST

    /** Serves this document. */
    const val OPENAPI_PATH: String = PublicRoutes.OPENAPI

    /** The datasets the caller sees, and the root of each dataset's query route. */
    const val DATASETS_PATH: String = PublicRoutes.DATASETS

    /** The operator's routes over parked entries. */
    const val OPS_PARKED_PATH: String = PublicRoutes.OPS_PARKED

    /** The operator's read of the node's subscriptions. */
    const val OPS_SUBSCRIPTIONS_PATH: String = PublicRoutes.OPS_SUBSCRIPTIONS

    /** The operator's route for dropping unplanned query indexes. */
    const val OPS_QUERY_INDEXES_PATH: String = PublicRoutes.OPS_QUERY_INDEXES

    /** The operator's routes for immediately triggering scheduled jobs and timers. */
    const val OPS_SCHEDULES_PATH: String = PublicRoutes.OPS_SCHEDULES

    /** The last segment of a state read: `GET /{context}/{aggregate}/{id}/state`. */
    const val STATE_SEGMENT: String = CommandRoutes.STATE

    /** The segment after [STATE_SEGMENT] of a trace. */
    const val TRACE_SEGMENT: String = CommandRoutes.TRACE

    const val REQUEST_ID_HEADER: String = WowHeaders.REQUEST_ID
    const val WAIT_HEADER: String = WowHeaders.WAIT
    const val WAIT_TIMEOUT_HEADER: String = WowHeaders.WAIT_TIMEOUT
    const val SCOPE_HEADER: String = WowHeaders.SCOPE
    const val SPACE_HEADER: String = WowHeaders.SPACE
    const val IF_MATCH_HEADER: String = WowHeaders.IF_MATCH
    const val IF_NONE_MATCH_HEADER: String = WowHeaders.IF_NONE_MATCH
    const val ETAG_HEADER: String = WowHeaders.ETAG

    /** The `Cache-Control` of a tagged answer: `private, no-cache`. */
    const val CACHE_CONTROL_HEADER: String = "Cache-Control"

    /** The value of [CACHE_CONTROL_HEADER] on every tagged answer. */
    const val CACHE_CONTROL: String = "private, no-cache"
    const val RETRY_AFTER_HEADER: String = WowHeaders.RETRY_AFTER

    /**
     * On every query response (snapshots, events, datasets, descriptors, `304`, SSE, and `single` `404`), how fresh the
     * data behind the answer is: `current`, `rebuilding`, `behind`, or `unknown`.
     */
    const val FRESHNESS_HEADER: String = WowHeaders.FRESHNESS

    /** The wire values of [FRESHNESS_HEADER], in order. */
    val FRESHNESS_VALUES: List<String> = ReadFreshness.entries.map(WireNames::of)

    /** The position a streamed list resumes after: the `id` of the last `row` event read. */
    const val LAST_EVENT_ID_HEADER: String = WowHeaders.LAST_EVENT_ID

    /** The W3C trace context headers a command request carries its trace in. */
    const val TRACEPARENT_HEADER: String = "traceparent"
    const val TRACESTATE_HEADER: String = "tracestate"
    const val BAGGAGE_HEADER: String = "baggage"

    /** The query parameters of a state read and of a trace. */
    const val VERSION_PARAMETER: String = PublicRoutes.VERSION_PARAM
    const val AT_PARAMETER: String = PublicRoutes.AT_PARAM
    const val MIN_VERSION_PARAMETER: String = PublicRoutes.MIN_VERSION_PARAM
    const val FROM_PARAMETER: String = PublicRoutes.FROM_PARAM
    const val TO_PARAMETER: String = PublicRoutes.TO_PARAM
    const val LIMIT_PARAMETER: String = PublicRoutes.LIMIT_PARAM

    /** Optional tag filter query parameter of `GET /wow/dataset`. */
    const val TAG_PARAMETER: String = PublicRoutes.TAG_PARAM

    /** The most commits a trace holds, and how many it holds when the request names no `limit`. */
    const val MAX_TRACE_LIMIT: Int = 1000
    const val DEFAULT_TRACE_LIMIT: Int = 100

    /** The most parked entries a page of `POST /wow/ops/parked/list` holds (`ParkedOps.MAX_LIMIT`). */
    const val MAX_PARKED_LIST_LIMIT: Int = 1_000

    /** The `kind`s of a query body. */
    val QUERY_KINDS: List<String> = listOf("list", "paged", "cursor", "single", "count", "aggregate")

    /** The server-sent event of each record of a streamed list, and the one that ends a list that failed. */
    const val ROW_EVENT: String = WowStreamEvents.ROW
    const val ERROR_EVENT: String = WowStreamEvents.ERROR

    /**
     * The event that ends a resumable streamed list: `{"reason", "resumable"}`, the reason one of
     * [END_REASONS].
     */
    const val END_EVENT: String = WowStreamEvents.END

    /** Why a resumable stream ended: every reason but `complete` is resumable. */
    val END_REASONS: List<String> = WowStreamEvents.END_REASONS

    /** The stages a command's server-sent events are named after, lower case. */
    val STAGES: List<String> = Stage.entries.filter { it != Stage.UNKNOWN }.map(WireNames::of)
}
