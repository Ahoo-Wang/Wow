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

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetFeed
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.spi.json.WowJson
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter

/**
 * Incremental HTTP publication feed (`GET /analytics-catalog/publications`):
 *
 * - Authenticated by [callerResolver] and restricted to [AnalyticsCatalogRoles.READERS] in the `(platform)` tenant
 *   (because descriptors carry physical storage bindings across the control-plane → query-node boundary).
 * - Filters by OR-matched `app`, `contexts`, and `tags`, resolves per-dataset version via `appOverrides` >
 *   `channels[channel]` > `channels[stable]` > `current` (when `channels` is empty), and supports incremental `since`
 *   cursor filtering (returning `RETIRED` tombstones when `since` is set, active datasets only on full fetch).
 * - An incremental answer starts [DatasetPublicationWatcher.CLOCK_MARGIN] before `since`, as the node's own watcher
 *   reads: a change's time is its event's, and one of an earlier time may become readable after the cursor moved on. So
 *   the last changes are answered again; the same answer has the same `ETag`, and a subscriber applies a descriptor it
 *   has already as no change.
 * - Responds with `ETag` and `Cache-Control: private, no-cache`, answering `304 Not Modified` when `If-None-Match`
 *   matches (weak comparison per RFC 9110 §13.1.2).
 */
class DatasetPublicationsRoute(
    private val queries: () -> NodeQueryApi,
    private val callerResolver: CallerResolver,
    private val events: DatasetPublicationEvents = DatasetPublicationEvents(),
) {
    /** Mounts `GET /analytics-catalog/publications` and `GET /analytics-catalog/publications/events` (SSE). */
    fun router(): RouterFunction<ServerResponse> = coRouter {
        GET(PATH, ::handle)
        GET(EVENTS_PATH, ::handleEvents)
    }

    internal suspend fun handleEvents(request: ServerRequest): ServerResponse {
        val caller = callerResolver.resolve(request)
            ?: return problem(
                HttpStatus.UNAUTHORIZED,
                FrameworkCodes.AUTH_UNAUTHENTICATED,
                "Authentication is required to subscribe to analytics catalog publication events.",
            )
        authorize(caller)?.let { return it }

        val query = parseEventQuery(request) ?: return problem(
            HttpStatus.BAD_REQUEST,
            FrameworkCodes.REQUEST_MALFORMED,
            "Invalid query parameters: 'channel' must be '*' or match [A-Za-z][A-Za-z0-9_-]*.",
        )

        val stream = events.subscribe(
            channel = query.channel,
            app = query.app,
            contexts = query.contexts,
            tags = query.tags,
        )
        return ServerResponse.ok()
            .contentType(MediaType.TEXT_EVENT_STREAM)
            .header(HttpHeaders.CACHE_CONTROL, SSE_CACHE_CONTROL)
            .header(ACCEL_BUFFERING_HEADER, "no")
            .bodyAndAwait(stream)
    }

    internal suspend fun handle(request: ServerRequest): ServerResponse {
        val caller = callerResolver.resolve(request)
            ?: return problem(
                HttpStatus.UNAUTHORIZED,
                FrameworkCodes.AUTH_UNAUTHENTICATED,
                "Authentication is required to read analytics catalog publications.",
            )
        authorize(caller)?.let { return it }

        val query = parseQuery(request) ?: return problem(
            HttpStatus.BAD_REQUEST,
            FrameworkCodes.REQUEST_MALFORMED,
            "Invalid query parameters: 'channel' must match [A-Za-z][A-Za-z0-9_-]* and 'since' must be a non-negative integer.",
        )

        val feed = loadFeed(query)
        val bytes = WowJson.mapper.writeValueAsBytes(feed)
        val etag = "\"${feed.cursor}-${PublishedDatasetDescriptors.digestOf(bytes)}\""

        if (matchesIfNoneMatch(request.headers().header(HttpHeaders.IF_NONE_MATCH), etag)) {
            return ServerResponse.status(HttpStatus.NOT_MODIFIED)
                .eTag(etag)
                .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
                .buildAndAwait()
        }
        return ServerResponse.ok()
            .eTag(etag)
            .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValueAndAwait(bytes)
    }

    internal suspend fun loadFeed(query: FeedQuery): PublishedDatasetFeed {
        val rows = queries().trusted().unbounded().snapshots<DatasetState>().list(
            listQuery {
                query.since?.let { since ->
                    filter { "lastEventTime" gte since - DatasetPublicationWatcher.CLOCK_MARGIN.toMillis() }
                }
                sort { "lastEventTime".asc() }
            },
        ).toList()

        val descriptors = rows.asSequence()
            .filter { row ->
                val status = row.state.status
                status != DatasetStatus.DRAFT && (query.since != null || status != DatasetStatus.RETIRED)
            }
            .filter { row ->
                row.state.distribution.targets.matches(
                    app = query.app,
                    contexts = query.contexts,
                    tags = query.tags,
                )
            }
            .mapNotNull { row ->
                PublishedDatasetDescriptors.fromState(
                    state = row.state,
                    channel = query.channel,
                    app = query.app,
                    updatedAt = row.lastEventTime,
                )
            }
            .sortedBy { it.name }
            .toList()

        val maxEventTime = rows.maxOfOrNull { it.lastEventTime } ?: 0L
        val cursor = maxOf(query.since ?: 0L, maxEventTime)
        return PublishedDatasetFeed(
            channel = query.channel,
            cursor = cursor,
            incremental = query.since != null,
            datasets = descriptors,
        )
    }

    private suspend fun authorize(caller: Caller): ServerResponse? {
        if (caller.service) {
            return problem(
                HttpStatus.FORBIDDEN,
                FrameworkCodes.AUTH_FORBIDDEN,
                "Service identity is not accepted on the public publications feed.",
            )
        }
        val platformRole = caller.roles.firstOrNull { it in AnalyticsCatalogRoles.READERS }
        if (platformRole != null && caller.tenantId != AnalyticsCatalogContext.TENANT_ID) {
            return problem(
                HttpStatus.FORBIDDEN,
                FrameworkCodes.AUTH_FORBIDDEN,
                "${caller.subject ?: "Caller"} holds $platformRole, a platform role, outside ${AnalyticsCatalogContext.TENANT_ID}.",
            )
        }
        if (platformRole == null) {
            return problem(
                HttpStatus.FORBIDDEN,
                FrameworkCodes.AUTH_FORBIDDEN,
                "${caller.subject ?: "Caller"} reads no publication: it needs one of ${AnalyticsCatalogRoles.READERS}.",
            )
        }
        return null
    }

    private fun parseEventQuery(request: ServerRequest): FeedQuery? {
        val params = request.queryParams()
        val app = params.getFirst("app")?.trim()?.takeIf { it.isNotEmpty() }
        val contexts = parseCsvSet(params["contexts"])
        val tags = parseCsvSet(params["tags"])
        val channel = params.getFirst("channel")?.trim()?.takeIf { it.isNotEmpty() }
            ?: DatasetDistribution.STABLE_CHANNEL
        if (channel != DatasetPublicationEvents.ALL_CHANNELS && !CHANNEL_NAME.matches(channel)) return null
        return FeedQuery(app = app, contexts = contexts, tags = tags, channel = channel, since = null)
    }

    private fun parseQuery(request: ServerRequest): FeedQuery? {
        val params = request.queryParams()
        val app = params.getFirst("app")?.trim()?.takeIf { it.isNotEmpty() }
        val contexts = parseCsvSet(params["contexts"])
        val tags = parseCsvSet(params["tags"])
        val channel = params.getFirst("channel")?.trim()?.takeIf { it.isNotEmpty() }
            ?: DatasetDistribution.STABLE_CHANNEL
        if (!CHANNEL_NAME.matches(channel)) return null
        val sinceRaw = params.getFirst("since")?.trim()?.takeIf { it.isNotEmpty() }
        val since = if (sinceRaw == null) {
            null
        } else {
            val parsed = sinceRaw.toLongOrNull() ?: return null
            if (parsed < 0L) return null
            parsed
        }
        return FeedQuery(app = app, contexts = contexts, tags = tags, channel = channel, since = since)
    }

    private fun parseCsvSet(values: List<String>?): Set<String> =
        values.orEmpty()
            .flatMap { it.split(',') }
            .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .toSet()

    private suspend fun problem(status: HttpStatus, code: String, detail: String): ServerResponse {
        val body = linkedMapOf<String, Any>(
            "type" to "about:blank",
            "title" to status.reasonPhrase,
            "status" to status.value(),
            "code" to code,
            "detail" to detail,
            "retry" to "none",
        )
        return ServerResponse.status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .bodyValueAndAwait(WowJson.mapper.writeValueAsBytes(body))
    }

    internal data class FeedQuery(
        val app: String?,
        val contexts: Set<String>,
        val tags: Set<String>,
        val channel: String,
        val since: Long?,
    )

    companion object {
        const val PATH: String = "/analytics-catalog/publications"
        const val EVENTS_PATH: String = "/analytics-catalog/publications/events"
        const val CACHE_CONTROL: String = "private, no-cache"
        const val SSE_CACHE_CONTROL: String = "no-cache"
        private const val ACCEL_BUFFERING_HEADER: String = "X-Accel-Buffering"
        private val CHANNEL_NAME = Regex("[A-Za-z][A-Za-z0-9_-]*")

        /** RFC 9110 §13.1.2 weak entity-tag comparison for `If-None-Match` headers. */
        internal fun matchesIfNoneMatch(headers: List<String>, etag: String): Boolean =
            headers.any { header ->
                val trimmed = header.trim()
                if (trimmed == "*") return@any true
                trimmed.split(',').any { candidate ->
                    val token = candidate.trim().removePrefix("W/")
                    token == etag
                }
            }
    }
}
