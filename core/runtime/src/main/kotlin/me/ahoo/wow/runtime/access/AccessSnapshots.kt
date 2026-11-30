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

package me.ahoo.wow.runtime.access

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.spi.log.EventStreamRecord

/**
 * Rewrites the snapshot of an aggregate from its whole log ([EventStreamRecord]s from version 1), already replayed as
 * its state: the access walk's share of the snapshots, which carry the attributes of the state they hold.
 */
@InternalWowApi
fun interface AccessSnapshots {
    suspend fun rewrite(ref: AggregateRef, streams: List<EventStreamRecord>, state: CachedState)

    /**
     * Runs [walk], a page of the walk over [type]'s aggregates, with the snapshots it rewrites through: one page of
     * the stores' rebuilds, which read the tables' claims for the page, not for each aggregate. These by default.
     */
    suspend fun page(type: AggregateType, walk: suspend (AccessSnapshots) -> Unit) = walk(this)

    @InternalWowApi
    companion object {
        /** No snapshots to rewrite. */
        val NONE: AccessSnapshots = AccessSnapshots { _, _, _ -> }
    }
}
