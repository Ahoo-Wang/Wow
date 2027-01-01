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
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.spi.StorageUnavailableException

/**
 * One read of the datasets' snapshots, their [rows] by the time of their last change: what the publication feed and the
 * node's own watcher both follow. A dataset [rows] leave out is gone only when they are [complete].
 */
internal class DatasetSnapshots private constructor(
    val rows: List<Snapshot<DatasetState>>,
    private val freshness: ReadFreshness,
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
                    since?.let { newest ->
                        filter { "lastEventTime" gte newest - DatasetPublicationWatcher.CLOCK_MARGIN.toMillis() }
                    }
                    sort { "lastEventTime".asc() }
                },
            ).toList()
            return DatasetSnapshots(rows, freshness)
        }
    }
}
