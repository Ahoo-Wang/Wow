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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * The marks that bump [SnapshotTable.marks] and set a table rebuilding for snapshots a snapshot subscription leaves to
 * a rebuild:
 * - [SnapshotSaveOutcome.WrittenPending] (a lower-epoch write over a higher-epoch row);
 * - [SnapshotSaveOutcome.RefusedPending] (a refused write that left a stale or older-epoch row);
 * - a written incomplete snapshot ([SnapshotRecord.incomplete]);
 * - any written snapshot with an unclaimed epoch (`epoch == 0`).
 *
 * A mark is made before the entry's checkpoint passes: before its save ends ([after]), and, for an entry whose snapshot
 * the store holds already, before the subscription passes it ([passing]).
 */
internal class SnapshotTableMarks(private val store: SnapshotStore) {
    /**
     * Marks the table of [stored], a snapshot [store] already holds, rebuilding when [stored] is incomplete, carries a
     * stale mark, or has a claim epoch below the table's current claim epoch.
     */
    suspend fun passing(stored: SnapshotRecord, ownEpoch: Int = 0) {
        if (isCleanOwnRow(stored, ownEpoch)) {
            return
        }
        val rebuilds = store.rebuilds
        val table = rebuilds.table(stored.ref.type)?.takeUnless { it.removed } ?: return
        if (stored.incomplete || stored.staleVersion != null || stored.epoch < table.epoch) {
            markTable(rebuilds, stored.ref.type, table)
        }
    }

    private fun isCleanOwnRow(stored: SnapshotRecord, ownEpoch: Int): Boolean =
        !stored.incomplete && stored.staleVersion == null && ownEpoch > 0 && stored.epoch == ownEpoch

    /**
     * Marks the tables of what [writes] left to a rebuild, as their [outcomes] tell, and answers the outcomes: a table
     * that could not be read or marked fails its type's concerned writes so their entries are taken again, and no
     * others.
     */
    @Suppress("TooGenericExceptionCaught") // Any store failure reading or marking a table fails the writes it concerns.
    suspend fun after(
        writes: List<SnapshotWrites.Write>,
        outcomes: List<SnapshotSaveOutcome>,
    ): List<SnapshotSaveOutcome> {
        val concerned = writes.indices.filter { concerns(writes[it].snapshot, outcomes[it]) }
        if (concerned.isEmpty()) return outcomes
        val rebuilds = store.rebuilds
        val failures = HashMap<AggregateType, Throwable>()
        concerned.mapTo(LinkedHashSet()) { writes[it].snapshot.ref.type }.forEach { type ->
            try {
                markTable(rebuilds, type)
            } catch (failure: Throwable) {
                Fatals.fatalIn(failure)?.let { throw it }
                currentCoroutineContext().ensureActive()
                failures[type] = failure
            }
        }
        if (failures.isEmpty()) return outcomes
        return outcomes.mapIndexed { index, outcome ->
            val snapshot = writes[index].snapshot
            val failure = if (concerns(snapshot, outcome)) failures[snapshot.ref.type] else null
            if (failure != null) SnapshotSaveOutcome.Failed(failure) else outcome
        }
    }

    /** Whether the write of [snapshot] that ended as [outcome] left a row for a rebuild. */
    private fun concerns(snapshot: SnapshotRecord, outcome: SnapshotSaveOutcome): Boolean =
        outcome === SnapshotSaveOutcome.RefusedPending ||
            outcome === SnapshotSaveOutcome.WrittenPending ||
            snapshot.epoch == 0

    internal companion object {
        private const val MAX_CAS_ATTEMPTS = 64
        private const val RETRY_MIN_MILLIS = 1L
        private const val RETRY_MAX_MILLIS = 5L

        /**
         * Atomically bumps [SnapshotTable.marks] and sets `rebuilding = true` on [type]'s table record via
         * [SnapshotRebuildStore.replace] while [predicate] holds and the table is neither absent nor removed.
         */
        suspend fun markTable(
            rebuilds: SnapshotRebuildStore,
            type: AggregateType,
            initial: SnapshotTable? = null,
            predicate: (SnapshotTable) -> Boolean = { true },
        ): SnapshotTable? {
            var current = initial ?: rebuilds.table(type)
            repeat(MAX_CAS_ATTEMPTS) { attempt ->
                if (attempt > 0) {
                    delay(Random.nextLong(RETRY_MIN_MILLIS, RETRY_MAX_MILLIS))
                }
                val table = current?.takeUnless { it.removed } ?: return null
                if (!predicate(table)) return table
                val marked = table.marked()
                if (rebuilds.replace(type, table, marked)) {
                    return marked
                }
                current = rebuilds.table(type)
            }
            throw StorageBusyException(
                "Could not mark snapshot table of $type rebuilding after $MAX_CAS_ATTEMPTS attempts.",
            )
        }

        /**
         * Marks [type]'s table record backfilled at [generation] via whole-record CAS: what then stands; null when the
         * table is removed or renewed, or its record moved at every attempt.
         */
        suspend fun markBackfilled(
            rebuilds: SnapshotRebuildStore,
            type: AggregateType,
            generation: Int,
        ): SnapshotTable? {
            repeat(MAX_CAS_ATTEMPTS) {
                val current = rebuilds.table(type) ?: return null
                if (current.removed || current.generation != generation) return null
                if (current.backfilled) return current
                val filled = current.filled()
                if (rebuilds.replace(type, current, filled)) return filled
            }
            return null
        }
    }
}

/**
 * Keeps [table] as the record last seen of its store and aggregate type, [key], unless the one seen before carries a later
 * mark of the same claim: a round that read the record just before another part of this node marked it would else have the
 * queries told that nothing is rebuilt until the next round.
 */
internal fun ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>.see(
    key: Pair<String, AggregateType>,
    table: SnapshotTable,
) {
    merge(key, table) { seen, read ->
        val sameClaim = seen.epoch == read.epoch && seen.generation == read.generation
        if (sameClaim && seen.marks > read.marks && !read.removed) seen else read
    }
}
