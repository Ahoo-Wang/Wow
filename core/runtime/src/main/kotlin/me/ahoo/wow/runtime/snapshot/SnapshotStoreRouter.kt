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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * The snapshots of a context whose aggregate types keep them on different stores: each
 * aggregate's snapshot is in the store [stores] names for its type, else in [default]. It is what the commands and the
 * state reads load one snapshot at a time from; the snapshot subscriptions and the maintenance hold each store itself.
 */
@InternalWowApi
class SnapshotStoreRouter(
    private val default: SnapshotStore,
    private val stores: Map<AggregateType, SnapshotStore>,
) : SnapshotStore {
    /** The store of [type]'s snapshots, behind its own routing. */
    private fun storeOf(type: AggregateType): SnapshotStore = stores[type] ?: default

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome =
        storeOf(snapshot.ref.type).save(snapshot)

    override suspend fun load(ref: AggregateRef): SnapshotRecord? = storeOf(ref.type).load(ref)

    /** Refused: a rebuild works on one store's tables, so whoever runs one holds the type's own store. */
    override val rebuilds: SnapshotRebuildStore
        get() = throw UnsupportedOperationException(
            "SnapshotStoreRouter does not route rebuilds; operate on each type's own SnapshotStore.",
        )

    @InternalWowApi
    companion object {
        /** [default] alone when no type keeps its snapshots elsewhere, else the router over them. */
        @JvmStatic
        fun of(default: SnapshotStore, stores: Map<AggregateType, SnapshotStore>): SnapshotStore {
            val elsewhere = stores.filterValues { it !== default }
            return if (elsewhere.isEmpty()) default else SnapshotStoreRouter(default, elsewhere)
        }
    }
}
