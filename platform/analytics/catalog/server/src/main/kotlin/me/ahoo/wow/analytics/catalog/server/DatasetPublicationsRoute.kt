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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.client.Publication
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.RouteQuery
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import java.time.Clock

/**
 * One answer of the feed: the publications of [channel], the [cursor] to poll from next, and whether the answer is
 * [incremental]. It is written as the client's [PublicationFeed][me.ahoo.wow.analytics.catalog.client.PublicationFeed],
 * which a subscribing node reads it as. It is a class of the catalog's own because the client's is internal to Wow:
 * the route's generated binding opts in to nothing, so it cannot call a function that answers one.
 */
@OptIn(InternalWowApi::class)
data class PublicationFeed(
    val channel: String = DatasetDistribution.STABLE_CHANNEL,
    val cursor: Long = 0L,
    val incremental: Boolean = false,
    val datasets: List<Publication> = emptyList(),
)

/**
 * The incremental publication feed the query nodes poll, a service route of the context:
 * `GET /analytics-catalog/publications`.
 *
 * - [CatalogRouteAuthorizer] keeps it to [AnalyticsCatalogRoles.READERS] of the `(platform)` tenant, because a
 *   publication carries its storage binding across the control-plane → query-node boundary. The feed itself reads the
 *   datasets as trusted code does, unbounded.
 * - It takes the datasets that match `app`, `contexts` or `tags` (any of them; every dataset when none is given), each
 *   in the version `appOverrides` > `channels[channel]` > `channels[stable]` > `current` (when `channels` is empty)
 *   names. Without `since` it answers those. With it, it answers what changed since, and a dataset that is retired, no
 *   longer matches or has no version on the channel is a `RETIRED` withdrawal, which carries the dataset's name alone
 *   (no table, schema, or policy).
 * - An incremental answer starts [DatasetPublicationWatcher.CLOCK_MARGIN] before `since`, as the node's own watcher
 *   reads: a change's time is its event's, and one of an earlier time may become readable after the cursor moved on. So
 *   the last changes are answered again, and a subscriber applies a publication it has already as no change.
 * - While the datasets' snapshots are known to be rebuilding or behind, the full answer is refused as
 *   `wow.storage.unavailable`: it could leave out a dataset that is there. The incremental one goes on.
 * - The cursor is at most the time of [clock], so a change dated ahead of it hides no later one.
 * - The edge answers it as any read: `Cache-Control: private, no-cache`, with no `ETag`.
 */
@OptIn(InternalWowApi::class)
class DatasetPublicationsRoute(private val queries: () -> NodeQueryApi, private val clock: Clock) {
    constructor(queries: () -> NodeQueryApi) : this(queries, Clock.systemUTC())

    /**
     * The datasets published to query nodes on [channel] (`stable` by default; a letter, then letters, digits, `_` or
     * `-`) that match [app], or one of the comma-separated non-blank [contexts] or [tags]; every dataset when none of
     * the three is given. With [since] (`0` or more, the `cursor` of an earlier answer), only what changed since, a
     * dataset to stop serving as a `RETIRED` withdrawal.
     */
    @Suppress("UnusedParameter") // The route's call: its caller is authorized before, nothing of it decides the answer.
    @ServiceRoute(method = RouteMethod.GET, path = "publications")
    suspend fun publications(
        call: RouteCall,
        @RouteQuery app: String?,
        @RouteQuery contexts: String?,
        @RouteQuery tags: String?,
        @RouteQuery channel: String?,
        @RouteQuery since: Long?,
    ): PublicationFeed = loadFeed(
        FeedQuery(
            app = appOf(app),
            contexts = namesOf("contexts", contexts),
            tags = namesOf("tags", tags),
            channel = channelOf(channel),
            since = cursorOf(since),
        ),
    )

    private suspend fun loadFeed(query: FeedQuery): PublicationFeed {
        val incremental = query.since != null
        val read = DatasetSnapshots.read(queries(), query.since)
        // A subscriber takes a dataset the full feed leaves out for gone.
        if (!incremental) read.requireComplete()
        val rows = read.rows
        val publications = rows.asSequence()
            .filter { it.state.status != DatasetStatus.DRAFT }
            .mapNotNull { row ->
                val state = row.state
                val publication = state.takeIf {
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
                publication ?: if (incremental) {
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
        // Never past this node's clock: a change dated ahead would hide every one until that time from the next polls.
        val cursor = minOf(maxOf(query.since ?: 0L, maxEventTime), clock.millis())
        return PublicationFeed(
            channel = query.channel,
            cursor = cursor,
            incremental = incremental,
            datasets = publications,
        )
    }

    private data class FeedQuery(
        val app: String?,
        val contexts: Set<String>,
        val tags: Set<String>,
        val channel: String,
        val since: Long?,
    )

    private companion object {
        val CHANNEL_NAME = Regex("[A-Za-z][A-Za-z0-9_-]*")

        fun appOf(value: String?): String? {
            if (value == null) return null
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                throw MalformedRouteRequestException("app", "app must not be blank.")
            }
            return trimmed
        }

        /** The non-blank names a comma-separated query parameter lists, none when it is left out. */
        fun namesOf(parameter: String, value: String?): Set<String> {
            if (value == null) return emptySet()
            val names = value.split(',').map { it.trim() }
            if (names.any { it.isEmpty() }) {
                throw MalformedRouteRequestException(
                    parameter,
                    "$parameter must be a comma-separated list of non-blank names.",
                )
            }
            return names.toSet()
        }

        fun channelOf(value: String?): String {
            if (value == null) return DatasetDistribution.STABLE_CHANNEL
            val channel = value.trim()
            if (!CHANNEL_NAME.matches(channel)) {
                throw MalformedRouteRequestException("channel", "channel must match ${CHANNEL_NAME.pattern}.")
            }
            return channel
        }

        fun cursorOf(value: Long?): Long? {
            if (value != null && value < 0L) {
                throw MalformedRouteRequestException("since", "since must be a cursor of the feed, 0 or more.")
            }
            return value
        }
    }
}
