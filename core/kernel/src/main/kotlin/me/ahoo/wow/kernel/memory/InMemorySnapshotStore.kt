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
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import java.util.concurrent.ConcurrentHashMap

/**
 * A [SnapshotStore] in memory, for tests and samples. The version guard is one atomic compute per ref, and a table's
 * control record update one atomic compute per aggregate type.
 */
@InternalWowApi
class InMemorySnapshotStore : SnapshotStore, SnapshotRebuildStore {
    /** This store rewrites its snapshots in place: it is its own rebuild control plane. */
    override val rebuilds: SnapshotRebuildStore get() = this

    private val snapshots = ConcurrentHashMap<AggregateRef, Stored>()
    private val tables = ConcurrentHashMap<AggregateType, SnapshotTable>()

    /** A stored snapshot (with its own `staleVersion` cleared), and the version up to which it is marked stale. */
    private data class Stored(val snapshot: SnapshotRecord, val staleVersion: Int? = null) {
        val tag: SnapshotTag
            get() = SnapshotTag(snapshot.version, snapshot.epoch, snapshot.schemaFingerprint, staleVersion)

        fun record(): SnapshotRecord = snapshot.copyWith(staleVersion = staleVersion)

        /**
         * [written] in place of this one: a stale mark above its version stays, else an incomplete one is marked at its
         * own version, and a complete one is not marked.
         */
        fun replacedBy(written: SnapshotRecord): Stored {
            val clean = written.copyWith(staleVersion = null)
            return Stored(clean, staleVersion?.takeIf { it > clean.version } ?: staleOf(clean))
        }
    }

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
        val clean = snapshot.copyWith(staleVersion = null)
        var outcome: SnapshotSaveOutcome = SnapshotSaveOutcome.Refused
        snapshots.compute(clean.ref) { _, stored ->
            when {
                stored == null -> {
                    outcome = SnapshotSaveOutcome.Written
                    Stored(clean, staleOf(clean))
                }

                clean.version > stored.snapshot.version && clean.stateRevision >= stored.snapshot.stateRevision -> {
                    if (clean.epoch < stored.snapshot.epoch) {
                        outcome = SnapshotSaveOutcome.WrittenPending
                        Stored(clean, maxOf(stored.staleVersion ?: 0, clean.version))
                    } else {
                        outcome = SnapshotSaveOutcome.Written
                        stored.replacedBy(clean)
                    }
                }

                clean.version > stored.snapshot.version && clean.stateRevision < stored.snapshot.stateRevision -> {
                    outcome = SnapshotSaveOutcome.RefusedPending
                    stored.copy(staleVersion = maxOf(stored.staleVersion ?: 0, stored.snapshot.version, clean.version))
                }

                stored.staleVersion != null ||
                    (clean.epoch > 0 && stored.snapshot.epoch < clean.epoch) -> {
                    outcome = SnapshotSaveOutcome.RefusedPending
                    stored.copy(staleVersion = maxOf(stored.staleVersion ?: 0, stored.snapshot.version, clean.version))
                }

                else -> {
                    outcome = SnapshotSaveOutcome.Refused
                    stored
                }
            }
        }
        return outcome
    }

    override suspend fun load(ref: AggregateRef): SnapshotRecord? = snapshots[ref]?.record()

    override suspend fun prepare(type: AggregateType) = Unit

    override suspend fun table(type: AggregateType): SnapshotTable? = tables[type]

    override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
        var replaced = false
        tables.compute(type) { _, current ->
            if (current == before) {
                replaced = true
                after
            } else {
                current
            }
        }
        return replaced
    }

    override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
        if (snapshot.version < before.version || before.epoch > snapshot.epoch) {
            return false
        }
        var written = false
        snapshots.computeIfPresent(snapshot.ref) { _, stored ->
            if (stored.tag == before) {
                written = true
                stored.replacedBy(snapshot)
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
        epoch: Int,
        after: AggregateRef?,
        limit: Int,
    ): List<PendingSnapshot> {
        require(limit >= 1) { "A page holds at least one ref." }
        return snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type }
            .filter { it.snapshot.epoch != epoch || it.staleVersion != null }
            .filter { after == null || KEY_ORDER.compare(it.snapshot.ref, after) > 0 }
            .sortedWith { left, right -> KEY_ORDER.compare(left.snapshot.ref, right.snapshot.ref) }
            .take(limit)
            .map { PendingSnapshot(it.snapshot.ref, it.tag) }
            .toList()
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
