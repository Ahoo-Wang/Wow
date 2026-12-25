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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetFeed
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.caller.PublicCallers
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.spi.json.WowJson
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter

/**
 * Incremental HTTP publication feed (`GET /analytics-catalog/publications`):
 *
 * - Authenticated by [callers] and restricted to [AnalyticsCatalogRoles.READERS] in the `(platform)` tenant
 *   (because descriptors carry physical storage bindings across the control-plane → query-node boundary).
 * - Filters by OR-matched `app`, `contexts`, and `tags`, resolves per-dataset version via `appOverrides` >
 *   `channels[channel]` > `channels[stable]` > `current` (when `channels` is empty), and supports incremental `since`
 *   cursor filtering: active matching datasets on full fetch; on incremental fetch (`since` set), retired datasets and
 *   datasets that no longer match or have no version on the channel emit a `RETIRED` withdrawal tombstone carrying
 *   the dataset name alone (no table, schema, or policy).
 * - An incremental answer starts [DatasetPublicationWatcher.CLOCK_MARGIN] before `since`, as the node's own watcher
 *   reads: a change's time is its event's, and one of an earlier time may become readable after the cursor moved on. So
 *   the last changes are answered again, and a subscriber applies a descriptor it has already as no change.
 * - Responds with `Cache-Control: private, no-cache`.
 */
class DatasetPublicationsRoute(
    private val queries: () -> NodeQueryApi,
    private val callers: PublicCallers,
) {
    /** Mounts `GET /analytics-catalog/publications`. */
    fun router(): RouterFunction<ServerResponse> = coRouter {
        GET(PATH, ::handle)
    }

    internal suspend fun handle(request: ServerRequest): ServerResponse {
        val caller = callers.callerOf(request)
        authorize(caller)?.let { return it }

        val query = parseQuery(request) ?: return problem(
            FrameworkCodes.REQUEST_MALFORMED,
            "Invalid query parameters: 'channel' must match [A-Za-z][A-Za-z0-9_-]* and 'since' must be a non-negative integer.",
        )

        val feed = loadFeed(query)
        val bytes = WowJson.mapper.writeValueAsBytes(feed)
        return ServerResponse.ok()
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

        val incremental = query.since != null
        val descriptors = rows.asSequence()
            .filter { it.state.status != DatasetStatus.DRAFT }
            .mapNotNull { row ->
                val state = row.state
                val descriptor = state.takeIf {
                    it.status != DatasetStatus.RETIRED &&
                        it.distribution.targets.matches(
                            app = query.app,
                            contexts = query.contexts,
                            tags = query.tags,
                        )
                }?.let {
                    PublishedDatasetDescriptors.fromState(
                        state = it,
                        channel = query.channel,
                        app = query.app,
                        updatedAt = row.lastEventTime,
                    )
                }
                descriptor ?: if (incremental) {
                    PublishedDatasetDescriptors.withdrawal(
                        state = state,
                        channel = query.channel,
                        updatedAt = row.lastEventTime,
                    )
                } else {
                    null
                }
            }
            .sortedBy { it.name }
            .toList()

        val maxEventTime = rows.maxOfOrNull { it.lastEventTime } ?: 0L
        val cursor = maxOf(query.since ?: 0L, maxEventTime)
        return PublishedDatasetFeed(
            channel = query.channel,
            cursor = cursor,
            incremental = incremental,
            datasets = descriptors,
        )
    }

    private suspend fun authorize(caller: Caller): ServerResponse? {
        if (caller.roles.none { it in AnalyticsCatalogRoles.READERS }) {
            return problem(
                FrameworkCodes.AUTH_FORBIDDEN,
                "${caller.subject ?: "Caller"} reads no publication: it needs one of ${AnalyticsCatalogRoles.READERS}.",
            )
        }
        return null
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

    private suspend fun problem(code: String, detail: String): ServerResponse {
        val error = FrameworkErrors.BY_CODE.getValue(code)
        return Problem.of(error.status, FrameworkErrors.TITLES.getValue(code), detail, code).respond()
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
        const val CACHE_CONTROL: String = "private, no-cache"
        private val CHANNEL_NAME = Regex("[A-Za-z][A-Za-z0-9_-]*")
    }
}
