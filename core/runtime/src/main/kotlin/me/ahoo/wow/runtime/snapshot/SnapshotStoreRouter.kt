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
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.ReadConsistency
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag

/**
 * The snapshots of a context whose aggregate types keep them on different stores: each
 * aggregate's snapshot is in the store [stores] names for its type, else in [default].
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

    /** Each store's snapshots with one call of its own [SnapshotStore.saveAll]; the outcomes in the order given. */
    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
        val outcomes = arrayOfNulls<SnapshotSaveOutcome>(snapshots.size)
        snapshots.indices.groupBy { storeOf(snapshots[it].ref.type) }.forEach { (store, indexes) ->
            store.saveAll(indexes.map(snapshots::get)).forEachIndexed { at, outcome -> outcomes[indexes[at]] = outcome }
        }
        return outcomes.map { checkNotNull(it) }
    }

    override suspend fun load(ref: AggregateRef): SnapshotRecord? = storeOf(ref.type).load(ref)

    override suspend fun load(ref: AggregateRef, consistency: ReadConsistency): SnapshotRecord? =
        storeOf(ref.type).load(ref, consistency)

    /** Each store's refs with one call of its own [SnapshotStore.loadAll]. */
    override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
        val found = LinkedHashMap<AggregateRef, SnapshotRecord>()
        LinkedHashSet(refs).groupBy { storeOf(it.type) }.forEach { (store, theirs) -> found += store.loadAll(theirs) }
        return found
    }

    /** Each store's refs with one call of its own [SnapshotStore.loadAll] under [consistency]. */
    override suspend fun loadAll(
        refs: Collection<AggregateRef>,
        consistency: ReadConsistency,
    ): Map<AggregateRef, SnapshotRecord> {
        val found = LinkedHashMap<AggregateRef, SnapshotRecord>()
        LinkedHashSet(refs).groupBy { storeOf(it.type) }
            .forEach { (store, theirs) -> found += store.loadAll(theirs, consistency) }
        return found
    }

    /** The rebuild control plane of each type's store. */
    override val rebuilds: SnapshotRebuildStore = Rebuilds()

    private inner class Rebuilds : SnapshotRebuildStore {
        private fun of(type: AggregateType): SnapshotRebuildStore = storeOf(type).rebuilds

        override suspend fun prepare(type: AggregateType) = of(type).prepare(type)

        override suspend fun table(type: AggregateType): SnapshotTable? = of(type).table(type)

        override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean =
            of(type).replace(type, before, after)

        override suspend fun pending(
            type: AggregateType,
            epoch: Int,
            after: AggregateRef?,
            limit: Int,
        ): List<PendingSnapshot> = of(type).pending(type, epoch, after, limit)

        override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
            of(snapshot.ref.type).rewrite(snapshot, before)

        override suspend fun markStale(ref: AggregateRef): Boolean = of(ref.type).markStale(ref)

        override suspend fun newest(type: AggregateType): SnapshotNewest = of(type).newest(type)
    }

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
