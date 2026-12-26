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

package me.ahoo.wow.runtime.snapshot

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds

/** Dispatches a single-aggregate rebuild request through [SnapshotMaintenance.rebuildSubscription] for tests. */
internal suspend fun SnapshotMaintenance.rebuildForTest(ref: AggregateRef) {
    val stream = EventStreamRecord(
        ref = AggregateType(ref.type.context, SnapshotRebuilds.AGGREGATE).ref(ref.tenantId, ref.type.name),
        version = 1,
        commandId = "c-rebuild-${ref.id}",
        requestId = "r-rebuild-${ref.id}",
        commandType = "${ref.type.context}.${SnapshotRebuilds.AGGREGATE}.RebuildSnapshot",
        commitTime = 0L,
        events = listOf(
            EventRecord(SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED, 1, """{"ids":["${ref.id}"]}"""),
        ),
        scope = Scope.NONE,
    )
    rebuildSubscription.handle(SubscribedEntry(stream, null, emptyList()))
}
