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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.dsl.QueryableDsl
import me.ahoo.wow.api.query.dsl.cursorQuery
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.query.dsl.singleQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.spi.StorageUnavailableException
import tools.jackson.databind.node.ObjectNode

/**
 * One read of the datasets' snapshots: what the publication feed (paged by immutable key) and the node's own watcher
 * (by the time of their last change) both follow. A dataset [rows] leave out is gone only when they are [complete].
 */
internal class DatasetSnapshots private constructor(
    val rows: List<Snapshot<DatasetState>>,
    private val freshness: ReadFreshness,
    val next: String? = null,
) {
    /**
     * Whether nothing is known to be missing. Snapshots that are rebuilding or behind may leave out a dataset that is
     * there; ones the node cannot tell the freshness of ([ReadFreshness.UNKNOWN]) are taken as they are.
     */
    val complete: Boolean get() = freshness != ReadFreshness.REBUILDING && freshness != ReadFreshness.BEHIND

    /** Refuses a read taken for every dataset that is not [complete], as a store that cannot answer yet. */
    fun requireComplete() {
        if (!complete) {
            throw StorageUnavailableException(
                "Dataset catalog snapshots are ${freshness.wire}; the full feed is unavailable until they caught up.",
            )
        }
    }

    companion object {
        private const val LAST_EVENT_TIME = "lastEventTime"

        /**
         * Reads the datasets changed since [since], or every one when it is null, as trusted code: a job that reads the
         * whole model, not a request, so without the in-process budget's list bound. It starts
         * [DatasetPublicationWatcher.CLOCK_MARGIN] before [since], as a change of an earlier time may become readable
         * later.
         */
        suspend fun read(queries: NodeQueryApi, since: Long?): DatasetSnapshots {
            var freshness = ReadFreshness.UNKNOWN
            val rows = queries.trusted().unbounded().observing { freshness = it }.snapshots<DatasetState>().list(
                listQuery {
                    changedSince(since)
                    sort { LAST_EVENT_TIME.asc() }
                },
            ).toList()
            return DatasetSnapshots(rows, freshness)
        }

        /**
         * Reads one keyset page of at most [pageSize] datasets changed since [since] (or all when [since] is null),
         * ordered by the snapshots' immutable key (tenant, aggregate id) so concurrent writes never skip an existing
         * dataset.
         */
        suspend fun page(
            queries: NodeQueryApi,
            since: Long?,
            pageSize: Int,
            after: String?,
        ): DatasetSnapshots {
            var freshness = ReadFreshness.UNKNOWN
            val page = queries.trusted().unbounded().observing { freshness = it }.snapshots<DatasetState>().cursor(
                cursorQuery {
                    changedSince(since)
                    size(pageSize)
                    cursor(after)
                },
            )
            return DatasetSnapshots(page.list, freshness, page.nextCursor)
        }

        /** The time of the newest dataset snapshot change, or `0` when there are no dataset snapshots. */
        suspend fun newest(queries: NodeQueryApi): Long = queries.trusted().unbounded()
            .snapshots<DatasetState>()
            .dynamic<ObjectNode>()
            .single(
                singleQuery {
                    projection { include(LAST_EVENT_TIME) }
                    sort { LAST_EVENT_TIME.desc() }
                },
            )
            ?.get(LAST_EVENT_TIME)
            ?.takeUnless { it.isNull }
            ?.asLong()
            ?: 0L

        private fun QueryableDsl<*>.changedSince(since: Long?) {
            since?.let { newest ->
                filter { LAST_EVENT_TIME gte newest - DatasetPublicationWatcher.CLOCK_MARGIN.toMillis() }
            }
        }
    }
}
