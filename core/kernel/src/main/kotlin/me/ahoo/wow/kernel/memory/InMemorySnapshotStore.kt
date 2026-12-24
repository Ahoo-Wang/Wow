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

package me.ahoo.wow.kernel.memory

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap

/**
 * A [SnapshotStore] in memory, for tests and samples. The version guard is one atomic compute per ref, and a table's
 * claim one atomic compute per aggregate type.
 */
@InternalWowApi
class InMemorySnapshotStore : SnapshotStore, SnapshotRebuildStore {
    /** This store rewrites its snapshots in place: it is its own rebuild control plane. */
    override val rebuilds: SnapshotRebuildStore get() = this

    private val snapshots = ConcurrentHashMap<AggregateRef, Stored>()
    private val tables = ConcurrentHashMap<AggregateType, SnapshotTable>()

    /** A stored snapshot, and the version up to which a rebuild has to rewrite it when it is marked stale. */
    private data class Stored(val snapshot: SnapshotRecord, val staleVersion: Int? = null) {
        /**
         * [written] in place of this one: a stale mark above its version stays, else an incomplete one is marked at its
         * own version, and a complete one is not marked.
         */
        fun replacedBy(written: SnapshotRecord) = Stored(
            written,
            staleVersion?.takeIf { it > written.version } ?: staleOf(written),
        )
    }

    override suspend fun save(snapshot: SnapshotRecord): Boolean {
        var written = false
        snapshots.compute(snapshot.ref) { _, stored ->
            when {
                stored == null -> Stored(snapshot, staleOf(snapshot)).also { written = true }
                snapshot.version <= stored.snapshot.version -> stored
                snapshot.stateRevision >= stored.snapshot.stateRevision ->
                    stored.replacedBy(snapshot).also { written = true }

                else -> stored.copy(staleVersion = maxOf(stored.staleVersion ?: 0, snapshot.version))
            }
        }
        return written
    }

    override suspend fun load(ref: AggregateRef): SnapshotRecord? = snapshots[ref]?.snapshot

    override suspend fun rewrite(snapshot: SnapshotRecord): Boolean {
        var written = false
        snapshots.compute(snapshot.ref) { _, stored ->
            if (stored == null || snapshot.version >= stored.snapshot.version) {
                written = true
                stored?.replacedBy(snapshot) ?: Stored(snapshot, staleOf(snapshot))
            } else {
                stored
            }
        }
        return written
    }

    override suspend fun markStale(ref: AggregateRef): Boolean {
        var marked = false
        snapshots.computeIfPresent(ref) { _, stored ->
            marked = true
            stored.copy(staleVersion = maxOf(stored.staleVersion ?: 0, stored.snapshot.version))
        }
        return marked
    }

    override suspend fun pending(
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(limit >= 1) { "A page holds at least one ref." }
        return snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type }
            .filter { it.snapshot.stateRevision != revision || it.staleVersion != null }
            .map { it.snapshot.ref }
            .filter { after == null || KEY_ORDER.compare(it, after) > 0 }
            .sortedWith(KEY_ORDER)
            .take(limit)
            .toList()
    }

    override suspend fun table(type: AggregateType): SnapshotTable? = tables[type]

    override suspend fun claim(type: AggregateType, revision: Int, fill: SnapshotFill, lower: Boolean): SnapshotTable =
        tables.compute(type) { _, table ->
            when {
                table == null -> SnapshotTable(revision, rebuilding = revision != 1, backfilled = false, fill = fill)
                revision > table.revision || revision < table.revision && lower ->
                    table.copyWith(revision = revision, rebuilding = true)

                else -> table
            }
        }!!

    override suspend fun mark(
        type: AggregateType,
        revision: Int,
        rebuilding: Boolean?,
        backfilled: Boolean?,
    ): SnapshotTable? = tables.computeIfPresent(type) { _, table ->
        if (table.revision != revision) {
            table
        } else {
            table.copyWith(rebuilding = rebuilding ?: table.rebuilding, backfilled = backfilled ?: table.backfilled)
        }
    }?.takeIf { it.revision == revision }

    override suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? =
        tables.computeIfPresent(type) { _, table ->
            if (table.revision == revision && table.generation == generation) {
                table.copyWith(
                    backfilled = true
                )
            } else {
                table
            }
        }?.takeIf { it.revision == revision && it.generation == generation }

    /** Resets [type]'s record at [generation] while it is lower; nothing to make, its snapshots being in memory. */
    override suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? =
        tables.computeIfPresent(type) { _, table ->
            if (table.generation >= generation) {
                table
            } else {
                table.copyWith(
                    backfilled = false,
                    fill = SnapshotFill.BACKFILL,
                    removed = false,
                    generation = generation
                )
            }
        }

    private companion object {
        /** By tenant, then aggregate id, each by code point, as a database's binary collation orders them. */
        val KEY_ORDER: Comparator<AggregateRef> = Comparator { left, right ->
            compareCodePoints(left.tenantId, right.tenantId).takeIf { it != 0 } ?: compareCodePoints(left.id, right.id)
        }

        /** The stale mark [snapshot] is written with: its own version when it is incomplete, else none. */
        fun staleOf(snapshot: SnapshotRecord): Int? = snapshot.version.takeIf { snapshot.incomplete }
    }
}

/** Compares [left] and [right] by Unicode code point, matching binary/UTF-8 store collation (#7893). */
internal fun compareCodePoints(left: String, right: String): Int {
    var i = 0
    var j = 0
    while (i < left.length && j < right.length) {
        val a = left.codePointAt(i)
        val b = right.codePointAt(j)
        if (a != b) {
            return a.compareTo(b)
        }
        i += Character.charCount(a)
        j += Character.charCount(b)
    }
    return (left.length - i).compareTo(right.length - j)
}
