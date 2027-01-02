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
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.RouteQuery
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat

/**
 * One page of the feed: the publications of [channel], the [cursor] to poll from next, whether the answer is
 * [incremental], the page's [datasets], and [next], the opaque cursor token to pass as `after` for the following page
 * (`null` on the final page). It is written as the client's
 * [PublicationFeed][me.ahoo.wow.analytics.catalog.client.PublicationFeed], which a subscribing node reads it as. It is
 * a class of the catalog's own because the client's is internal to Wow: the route's generated binding opts in to
 * nothing, so it cannot call a function that answers one.
 */
@OptIn(InternalWowApi::class)
data class PublicationFeed(
    val channel: String = DatasetDistribution.STABLE_CHANNEL,
    val cursor: Long = 0L,
    val incremental: Boolean = false,
    val datasets: List<Publication> = emptyList(),
    val next: String? = null,
)

/**
 * The incremental publication feed the query nodes poll, a service route of the context:
 * `GET /analytics-catalog/publications`.
 *
 * - [CatalogRouteAuthorizer] keeps it to [AnalyticsCatalogRoles.READERS] of the `(platform)` tenant, because a
 *   publication carries its storage binding across the control-plane → query-node boundary. The feed reads dataset
 *   snapshots in bounded keyset pages (`limit` in `1..100`, `after` from the previous page's `next`), ordered by the
 *   snapshots' immutable key so concurrent writes never skip an existing dataset.
 * - A request with neither `limit` nor `after` is answered whole when at most [MAX_LIMIT] datasets match the read, and
 *   refused with `400` on `limit` otherwise, so a caller that ignores `next` never mistakes page 1 for the whole feed.
 * - It takes the datasets that match `app`, `contexts` or `tags` (any of them; every dataset when none is given), each
 *   in the version `appOverrides` > `channels[channel]` > `channels[stable]` > `current` (when `channels` is empty)
 *   names. Without `since` it answers those. With it, it answers what changed since, and a dataset that is retired, no
 *   longer matches or has no version on the channel is a `RETIRED` withdrawal, which carries the dataset's name alone
 *   (no table, schema, or policy).
 * - An incremental answer starts [DatasetPublicationWatcher.CLOCK_MARGIN] before `since`, as the node's own watcher
 *   reads: a change's time is its event's, and one of an earlier time may become readable after the cursor moved on. So
 *   the last changes are answered again, and a subscriber applies a publication it has already as no change.
 * - While the datasets' snapshots are known to be rebuilding or behind, every page of a full answer is refused as
 *   `wow.storage.unavailable`: it could leave out a dataset that is there. The incremental one goes on.
 * - The feed `cursor` is fixed on page 1 before reading the page and carried in `next` across pages, capped to
 *   [clock] on every page, so changes written during multi-page pagination are picked up by the next incremental poll.
 * - The edge answers it as any read: `Cache-Control: private, no-cache`, with no `ETag`.
 */
@OptIn(InternalWowApi::class)
class DatasetPublicationsRoute(private val queries: () -> NodeQueryApi, private val clock: Clock) {
    constructor(queries: () -> NodeQueryApi) : this(queries, Clock.systemUTC())

    /**
     * One page of the datasets published to query nodes on [channel] (`stable` by default; a letter, then letters,
     * digits, `_` or `-`) that match [app], or one of the comma-separated non-blank [contexts] or [tags]; every dataset
     * when none of the three is given. With [since] (`0` or more, the `cursor` of an earlier answer), only what changed
     * since, a dataset to stop serving as a `RETIRED` withdrawal. Pass [limit] (`1..100`, counting datasets read) and
     * [after] (the previous page's `next` token) to paginate; omitting both is answered whole when at most 100 dataset
     * snapshots are read (before target filtering) and refused otherwise.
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
        @RouteQuery limit: Int?,
        @RouteQuery after: String?,
    ): PublicationFeed = loadFeed(
        FeedQuery(
            app = appOf(app),
            contexts = namesOf("contexts", contexts),
            tags = namesOf("tags", tags),
            channel = channelOf(channel),
            since = cursorOf(since),
            limit = limitOf(limit),
            after = afterOf(after),
        ),
    )

    private suspend fun loadFeed(query: FeedQuery): PublicationFeed {
        val incremental = query.since != null
        val token = query.after?.let { PageToken.parse(it, query) }
        val now = clock.millis()
        val api = queries()
        // Fixed at page 1 before reading the store, and never past this node's clock on any page.
        val cursor = minOf(
            token?.cursor ?: maxOf(query.since ?: 0L, DatasetSnapshots.newest(api)),
            now,
        )
        val read = readPage(api, query.since, query.limit ?: MAX_LIMIT, token)
        // A subscriber takes a dataset the full feed leaves out for gone.
        if (!incremental) read.requireComplete()
        if (read.next != null && query.limit == null && query.after == null) {
            throw MalformedRouteRequestException(
                "limit",
                "The publication feed reads more than $MAX_LIMIT dataset snapshots; " +
                    "specify limit (1..$MAX_LIMIT) to paginate.",
            )
        }
        val publications = publicationsOf(read.rows, query, incremental)
        val next = read.next?.let { storeCursor ->
            PageToken(cursor, query.tokenChecksum(cursor, storeCursor), storeCursor).encode()
        }
        return PublicationFeed(
            channel = query.channel,
            cursor = cursor,
            incremental = incremental,
            datasets = publications,
            next = next,
        )
    }

    private suspend fun readPage(
        api: NodeQueryApi,
        since: Long?,
        pageSize: Int,
        token: PageToken?,
    ): DatasetSnapshots = try {
        DatasetSnapshots.page(api, since, pageSize, token?.storeCursor)
    } catch (invalid: WowProblemException) {
        if (token != null && invalid.code == FrameworkCodes.QUERY_INVALID) {
            throw MalformedRouteRequestException("after", "after is not a valid cursor for the publication feed.")
        }
        throw invalid
    }

    private fun publicationsOf(
        rows: List<Snapshot<DatasetState>>,
        query: FeedQuery,
        incremental: Boolean,
    ): List<Publication> = rows.asSequence()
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

    private data class FeedQuery(
        val app: String?,
        val contexts: Set<String>,
        val tags: Set<String>,
        val channel: String,
        val since: Long?,
        val limit: Int?,
        val after: String?,
    ) {
        /**
         * 16-hex-digit SHA-256 binding a continuation token's [cursor] and [storeCursor] to the request's selection
         * and incremental mode so altered cursors or store positions spliced from another walk are refused.
         */
        fun tokenChecksum(cursor: Long, storeCursor: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun putInt(value: Int) = digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value).array())
            fun putLong(value: Long) = digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(value).array())
            fun putString(value: String) {
                val bytes = value.toByteArray(StandardCharsets.UTF_8)
                putInt(bytes.size)
                digest.update(bytes)
            }
            fun putOptionalString(value: String?) {
                digest.update(if (value == null) 0 else 1)
                if (value != null) putString(value)
            }
            fun putSortedSet(values: Set<String>) {
                val sorted = values.sorted()
                putInt(sorted.size)
                sorted.forEach(::putString)
            }
            putString(channel)
            putOptionalString(app)
            putSortedSet(contexts)
            putSortedSet(tags)
            digest.update(if (since == null) 0 else 1)
            if (since != null) putLong(since)
            putLong(cursor)
            putString(storeCursor)
            return HexFormat.of().formatHex(digest.digest(), 0, DIGEST_BYTES)
        }
    }

    private data class PageToken(
        val cursor: Long,
        val checksum: String,
        val storeCursor: String,
    ) {
        fun encode(): String = "$TOKEN_VERSION.$cursor.$checksum.$storeCursor"

        companion object {
            private const val TOKEN_VERSION = "1"
            private val PATTERN = Regex("""1\.(\d{1,19})\.([0-9a-f]{16})\.([A-Za-z0-9_-]+)""")

            fun parse(raw: String, query: FeedQuery): PageToken {
                val match = PATTERN.matchEntire(raw)
                val cursor = match?.groupValues?.get(1)?.toLongOrNull()
                if (match == null || cursor == null) {
                    throw MalformedRouteRequestException(
                        "after",
                        "after is not a valid cursor for the publication feed.",
                    )
                }
                val checksum = match.groupValues[2]
                val storeCursor = match.groupValues[3]
                val expected = query.tokenChecksum(cursor, storeCursor)
                if (
                    !MessageDigest.isEqual(
                        checksum.toByteArray(StandardCharsets.US_ASCII),
                        expected.toByteArray(StandardCharsets.US_ASCII),
                    )
                ) {
                    throw MalformedRouteRequestException(
                        "after",
                        "after does not match this publication feed request.",
                    )
                }
                return PageToken(cursor, checksum, storeCursor)
            }
        }
    }

    private companion object {
        const val MAX_LIMIT: Int = 100
        const val MAX_AFTER_LENGTH: Int = 2_048
        private const val DIGEST_BYTES: Int = 8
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

        fun limitOf(value: Int?): Int? {
            if (value != null && value !in 1..MAX_LIMIT) {
                throw MalformedRouteRequestException("limit", "limit must be between 1 and $MAX_LIMIT.")
            }
            return value
        }

        fun afterOf(value: String?): String? {
            if (value == null) return null
            if (value.isBlank() || value.length > MAX_AFTER_LENGTH) {
                throw MalformedRouteRequestException(
                    "after",
                    "after must be a non-blank cursor token of at most $MAX_AFTER_LENGTH characters.",
                )
            }
            return value
        }
    }
}
