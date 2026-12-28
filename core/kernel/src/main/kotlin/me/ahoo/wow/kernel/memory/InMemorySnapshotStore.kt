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
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotRetraction
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.snapshot.StoredHead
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

        val head: StoredHead
            get() = StoredHead(snapshot.version, snapshot.stateRevision, snapshot.epoch, staleVersion)

        fun record(): SnapshotRecord = snapshot.copyWith(staleVersion = staleVersion)

        /**
         * [written] in place of this one: a stale mark above its version stays, else an incomplete one is marked at its
         * own version, and a complete one is not marked.
         */
        fun replacedBy(written: SnapshotRecord): Stored {
            val clean = written.copyWith(staleVersion = null)
            return Stored(clean, SnapshotSaveDecision.staleAfterWrite(staleVersion, clean))
        }
    }

    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
        val clean = snapshot.copyWith(staleVersion = null)
        var outcome: SnapshotSaveOutcome = SnapshotSaveOutcome.Refused
        snapshots.compute(clean.ref) { _, stored ->
            val decision = SnapshotSaveDecision.decide(stored?.head, clean)
            outcome = decision.outcome
            when (decision) {
                is SnapshotSaveDecision.Write -> Stored(clean, decision.staleVersion)
                is SnapshotSaveDecision.MarkStale -> checkNotNull(stored).copy(staleVersion = decision.staleVersion)
                is SnapshotSaveDecision.Keep -> stored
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

    override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
        if (!SnapshotRetraction.admits(ref, before, snapshot) || tables[ref.type]?.removed == true) {
            return false
        }
        var retracted = false
        snapshots.computeIfPresent(ref) { _, stored ->
            if (stored.tag == before) {
                retracted = true
                // Null deletes the row.
                snapshot?.let { Stored(it.copyWith(staleVersion = null), it.version) }
            } else {
                stored
            }
        }
        return retracted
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

    override suspend fun newest(type: AggregateType): SnapshotNewest {
        if (tables[type]?.removed == true) {
            return SnapshotNewest.None
        }
        val found = snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type }
            .maxWithOrNull(NEWEST_ORDER)
            ?: return SnapshotNewest.None
        return SnapshotNewest.Found(found.record())
    }

    override suspend fun outdated(type: AggregateType, fingerprint: String): Boolean {
        require(fingerprint.isNotBlank() && SnapshotRecord.WITHOUT !in fingerprint) {
            "A schema fingerprint is non-blank and carries no '${SnapshotRecord.WITHOUT}' suffix."
        }
        if (tables[type]?.removed == true) {
            return false
        }
        return snapshots.values.any { stored ->
            stored.snapshot.ref.type == type &&
                stored.snapshot.schemaFingerprint.substringBefore(SnapshotRecord.WITHOUT) != fingerprint
        }
    }

    override suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef?,
        limit: Int,
    ): List<AggregateRef> {
        require(limit >= 1) { "A page holds at least one ref." }
        if (tables[type]?.removed == true) {
            return emptyList()
        }
        return snapshots.values.asSequence()
            .filter { it.snapshot.ref.type == type && it.snapshot.lastEventTime > commitTime }
            .map { it.snapshot.ref }
            .filter { after == null || KEY_ORDER.compare(it, after) > 0 }
            .sortedWith(KEY_ORDER)
            .take(limit)
            .toList()
    }

    private companion object {
        /** By tenant, then aggregate id, each by code point, as a database's binary collation orders them. */
        val KEY_ORDER: Comparator<AggregateRef> = Comparator { left, right ->
            compareCodePoints(left.tenantId, right.tenantId).takeIf { it != 0 } ?: compareCodePoints(left.id, right.id)
        }

        val NEWEST_ORDER: Comparator<Stored> = compareBy<Stored>(
            { it.snapshot.lastEventTime },
            { it.snapshot.version },
        ).thenComparator { left, right -> KEY_ORDER.compare(left.snapshot.ref, right.snapshot.ref) }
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
