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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable

/**
 * Snapshot table claim-epoch resolution and rebuild marking for [SnapshotWriter] (#11482).
 *
 * Aligns migrated snapshots with the V10 snapshot rebuild control plane (`SnapshotStore.rebuilds`) so V10 nodes of the
 * same model do not rewrite every migrated snapshot at cut-over, while never forging another model's claim epoch and
 * always marking tables rebuilding when a write leaves pending rows.
 */
internal object SnapshotTableClaims {
    /** How often a snapshot table's record is read again when a node changed it meanwhile, as the nodes do. */
    private const val MAX_CAS_ATTEMPTS = 64

    /**
     * The claim epoch the snapshots of [model] are written at: its table's in [store] when that is claimed for the
     * model's state revision and access schema, so a V10 node of the model has none to rewrite (#11482); `0`, as
     * unclaimed, when it is claimed for another model or was removed, never forging another model's epoch.
     *
     * The type's first run [claims] a table no node claimed yet, as the first node does (`SnapshotMaintenance`), left
     * to the store's snapshot subscription. A later run that finds none claims none: the store was made anew since, or
     * an earlier version of the tool wrote it, and what the run writes may be a small part of the type. The first node
     * then claims it, and tells by its subscription's checkpoints whether a backfill is to fill it.
     */
    suspend fun epochOf(store: SnapshotStore, model: AggregateModel<*>, claims: Boolean): Int {
        val type = model.type
        val rebuilds = store.rebuilds
        val first = SnapshotTable.of(
            revision = model.stateRevision,
            accessSchema = AccessSchema.of(model),
            epoch = 1,
            rebuilding = true,
            backfilled = false,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        repeat(MAX_CAS_ATTEMPTS) {
            val table = rebuilds.table(type)
            if (table != null) {
                val own = !table.removed && table.revision == first.revision && table.accessSchema == first.accessSchema
                return if (own) table.epoch else 0
            }
            if (!claims) {
                return 0
            }
            rebuilds.prepare(type)
            if (rebuilds.replace(type, null, first)) {
                return first.epoch
            }
        }
        throw StorageBusyException(
            "The snapshot table of $type kept changing for $MAX_CAS_ATTEMPTS attempts to claim it: run snapshot again.",
        )
    }

    /**
     * Marks the table of [type] in [store] rebuilding when a page just written may have left a snapshot in it that a
     * rebuild is to rewrite: [pending] (the store holds one as pending), or any when the table is claimed at another
     * epoch than [snapshotEpoch]. A table sealed before, or one whose rebuild already went past them, is then scanned
     * again. A table no node claimed yet is scanned once claimed, and one removed holds none.
     */
    suspend fun markPending(
        store: SnapshotStore,
        type: AggregateType,
        snapshotEpoch: Int,
        written: List<SnapshotWriter.Written?>,
    ) {
        if (written.all { it == null }) return
        val pending = written.any { it?.pending == true }
        val rebuilds = store.rebuilds
        repeat(MAX_CAS_ATTEMPTS) {
            val table = rebuilds.table(type)?.takeUnless { it.removed } ?: return
            if (!pending && table.epoch == snapshotEpoch) {
                return
            }
            if (rebuilds.replace(type, table, table.marked())) {
                return
            }
        }
        throw StorageBusyException(
            "The snapshot table of $type kept changing for $MAX_CAS_ATTEMPTS attempts to mark it rebuilding: run " +
                "snapshot again.",
        )
    }
}
