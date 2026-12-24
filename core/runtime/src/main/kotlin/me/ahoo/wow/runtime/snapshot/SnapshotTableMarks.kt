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
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * The marks that set a table of [store] rebuilding for the snapshots a snapshot subscription leaves to a rebuild: the
 * store marked them stale as it wrote or refused them, and a rebuild looks for them only while their table is marked.
 * Two of its writes leave one: a snapshot refused for a higher state revision, and an incomplete one
 * ([SnapshotRecord.incomplete]), which a node that knows the missing fields rewrites.
 *
 * A mark is made before the entry's checkpoint passes: before its save ends ([after]), and, for an entry whose snapshot
 * the store holds already, before the subscription passes it ([passing]). So a node that ends between a write and
 * its mark leaves the entry to the next owner, which finds the snapshot stored and marks the table for it.
 */
internal class SnapshotTableMarks(private val store: SnapshotStore) {
    /** Marks the table of [stored], a snapshot [store] holds, rebuilding when it is incomplete. */
    suspend fun passing(stored: SnapshotRecord) {
        if (stored.incomplete) {
            store.rebuilds?.markFor(stored.ref.type) { true }
        }
    }

    /**
     * Marks the tables of what [writes] left to a rebuild, as their [outcomes] tell, and answers the outcomes: a table
     * that could not be read or marked fails its type's writes that were refused or are incomplete, so their entries
     * are taken again, and no others.
     *
     * Of a table at a higher state revision than a refused snapshot's, the store marked the stored one stale (#8938).
     * Otherwise a version at least as high refused it, which is read: a table is marked for one that is incomplete,
     * whichever node wrote it and whatever the refused one is, and not for a complete one.
     */
    @Suppress("TooGenericExceptionCaught") // Any store failure reading or marking a table fails the writes it concerns.
    suspend fun after(
        writes: List<SnapshotWrites.Write>,
        outcomes: List<SnapshotSaveOutcome>,
    ): List<SnapshotSaveOutcome> {
        val rebuilds = store.rebuilds ?: return outcomes
        if (writes.indices.none { concerns(writes[it].snapshot, outcomes[it]) }) return outcomes
        val concerned = writes.indices.filter { concerns(writes[it].snapshot, outcomes[it]) }
        val failures = HashMap<AggregateType, Throwable>()
        concerned.groupBy { writes[it].snapshot.ref.type }.forEach { (type, indexes) ->
            val (refused, written) = indexes.partition { outcomes[it] === SnapshotSaveOutcome.Refused }
            try {
                rebuilds.markFor(type, refused.minOfOrNull { writes[it].snapshot.stateRevision }) {
                    written.isNotEmpty() ||
                        store.loadAll(refused.map { writes[it].snapshot.ref }).values.any { it.incomplete }
                }
            } catch (failure: Throwable) {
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

    /** Whether the write of [snapshot] that ended as [outcome] may have left a snapshot to a rebuild. */
    private fun concerns(snapshot: SnapshotRecord, outcome: SnapshotSaveOutcome): Boolean =
        outcome === SnapshotSaveOutcome.Refused || outcome === SnapshotSaveOutcome.Written && snapshot.incomplete

    /**
     * Marks [type]'s table rebuilding when it is claimed at a higher state revision than [refused], or when
     * [holdsIncomplete] answers that the store holds an incomplete snapshot of it. That is asked, and marked, only of
     * a table that is not rebuilding: the snapshot was stored before the table is read here, so a rebuild that marks the
     * table rebuilt later still finds it, in its scan after that mark ([SnapshotRebuildLoop]). A removed table holds
     * nothing to rebuild, and one no node claimed yet has no record to mark.
     */
    private suspend fun SnapshotRebuildStore.markFor(
        type: AggregateType,
        refused: Int? = null,
        holdsIncomplete: suspend () -> Boolean,
    ) {
        val table = table(type)?.takeUnless { it.removed } ?: return
        val refusedByNewer = refused != null && refused < table.revision
        if (refusedByNewer || !table.rebuilding && holdsIncomplete()) {
            mark(type, table.revision, rebuilding = true)
        }
    }
}
