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

package me.ahoo.wow.runtime.node

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.runtime.access.AccessSnapshots
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.spi.log.EventStreamRecord

/**
 * The access walk's snapshots, rebuilt by the context's snapshot maintenance: one aggregate's as a page of one, a walk's
 * page as one page of the maintenance's rebuilds ([SnapshotMaintenance.page]).
 */
internal class MaintainedSnapshots(private val maintenance: SnapshotMaintenance) : AccessSnapshots {
    override suspend fun rewrite(ref: AggregateRef, streams: List<EventStreamRecord>, state: CachedState) =
        maintenance.rebuild(ref, streams, state)

    override suspend fun page(type: AggregateType, walk: suspend (AccessSnapshots) -> Unit) =
        maintenance.page(type) { rebuild ->
            walk(AccessSnapshots { ref, streams, state -> rebuild(ref, streams, state) })
        }
}
