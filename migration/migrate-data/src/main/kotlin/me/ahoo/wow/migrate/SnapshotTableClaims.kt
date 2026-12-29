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
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.ImportCutover

/**
 * Snapshot table claim-epoch resolution and rebuild marking for [SnapshotWriter] (#11482).
 *
 * Aligns migrated snapshots with the V10 snapshot rebuild control plane (`SnapshotStore.rebuilds`) so V10 nodes of the
 * same model do not rewrite every migrated snapshot at cut-over, while:
 * - never forging another model's claim epoch;
 * - refusing a table recorded as removed instead of silently skipping every write;
 * - claiming an absent table only when the log holds nothing past its [ImportCutover];
 * - bumping the claim epoch when the classpath/manifest fingerprint changed since an earlier snapshot run so V10
 *   re-derives earlier snapshots;
 * - marking tables rebuilding whenever a page leaves pending or mismatched-epoch rows.
 */
internal object SnapshotTableClaims {
    /** How often a snapshot table's record is read again when a node changed it meanwhile, as the nodes do. */
    private const val MAX_CAS_ATTEMPTS = 64

    /** Per-run claim state tracked across aggregates of a single [SnapshotWriter] invocation. */
    class RunClaims {
        val reclaimed: MutableSet<AggregateType> = HashSet()
        val newlyClaimed: MutableSet<AggregateType> = HashSet()
        val hadPriorCheckpoint: MutableMap<AggregateType, Boolean> = HashMap()
    }

    /** Context for resolving a V10 aggregate type's snapshot claim epoch during a `snapshot` run. */
    class ClaimInput(
        val store: SnapshotStore,
        val log: EventLog,
        val model: AggregateModel<*>,
        val plan: MigrationPlan,
        val recorded: ImportCheckpoints,
        val fingerprint: String?,
        val claims: RunClaims = RunClaims(),
        val checkpointStore: (suspend () -> CheckpointStore)? = null,
        val report: (String) -> Unit = {},
    )

    /**
     * Resolves the claim epoch for [ClaimInput.model] in [ClaimInput.store]:
     * - if the classpath/manifest fingerprint changed since an earlier run of any aggregate mapped to the same type,
     *   bumps the existing matching table's epoch via `table.claimed(...)` so unchanged rows from the earlier model
     *   become pending;
     * - otherwise returns the matching table's epoch, claims a new table at epoch 1 on the first snapshot run when
     *   [ClaimInput.log] holds nothing committed past [ImportCutover], or returns `0` when claimed by another model
     *   or unclaimed later.
     *
     * Refuses with [MigrationException] when the table is recorded as removed.
     */
    suspend fun resolveEpoch(input: ClaimInput): Int {
        val type = input.model.type
        val sameType = input.plan.aggregates.keys.filter { input.plan.of(it).target == type }
        val hadPrior = input.claims.hadPriorCheckpoint.getOrPut(type) {
            sameType.any { input.recorded.snapshotsOf(it)?.let { cp -> cp.written > 0L || cp.skipped > 0L } == true }
        }
        val reclaim = input.fingerprint != null && type !in input.claims.reclaimed &&
            sameType.any { input.recorded.snapshotsOf(it)?.fingerprint?.let { fp -> fp != input.fingerprint } == true }
        if (reclaim) {
            return reclaim(input.store, input.model).also { epoch ->
                input.claims.reclaimed += type
                if (epoch > 0) {
                    input.report(
                        "$type: model classpath, manifest, or tool changed since the last snapshot run; raised " +
                            "claim epoch to $epoch so V10 rewrites earlier snapshots.",
                    )
                }
            }
        }
        val first = sameType.none { input.recorded.snapshotsOf(it) != null }
        val canClaim = first && onlyImported(input.log, type.context, input.checkpointStore)
        return epochOf(input.store, input.model, canClaim, hadPrior, input.claims.newlyClaimed)
    }

    private suspend fun epochOf(
        store: SnapshotStore,
        model: AggregateModel<*>,
        claims: Boolean,
        hadPrior: Boolean,
        newlyClaimed: MutableSet<AggregateType>,
    ): Int {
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
                requireNotRemoved(type, table)
                val own = table.revision == first.revision && table.accessSchema == first.accessSchema
                return if (own) table.epoch else 0
            }
            if (!claims) {
                return 0
            }
            rebuilds.prepare(type)
            if (rebuilds.replace(type, null, first)) {
                if (!hadPrior) {
                    newlyClaimed += type
                }
                return first.epoch
            }
        }
        throw StorageBusyException(
            "The snapshot table of $type kept changing for $MAX_CAS_ATTEMPTS attempts to claim it: run snapshot again.",
        )
    }

    /**
     * Bumps [model]'s matching table claim epoch by 1 with `rebuilding = true` after a model/manifest fingerprint
     * change so previously written snapshots at the older epoch are re-derived by V10; returns `0` when no table
     * exists or another model owns the claim.
     */
    private suspend fun reclaim(store: SnapshotStore, model: AggregateModel<*>): Int {
        val type = model.type
        val schema = AccessSchema.of(model)
        val rebuilds = store.rebuilds
        repeat(MAX_CAS_ATTEMPTS) {
            val table = rebuilds.table(type) ?: return 0
            requireNotRemoved(type, table)
            if (table.revision != model.stateRevision || table.accessSchema != schema) {
                return 0
            }
            val next = table.claimed(table.revision, table.accessSchema)
            if (rebuilds.replace(type, table, next)) {
                return next.epoch
            }
        }
        throw StorageBusyException(
            "The snapshot table of $type kept changing for $MAX_CAS_ATTEMPTS attempts to claim it: run snapshot again.",
        )
    }

    /**
     * Whether [log] holds no stream committed past [ImportCutover] for [context]. When [checkpointStore] is null (in
     * unit tests without a target checkpoint store), assumes only imported history is present.
     */
    private suspend fun onlyImported(
        log: EventLog,
        context: String,
        checkpointStore: (suspend () -> CheckpointStore)?,
    ): Boolean {
        val store = checkpointStore?.invoke() ?: return true
        val heads = log.heads()
        if (heads.isEmpty()) return true
        val cutovers = store.list(CheckpointGroup.of(ImportCutover.groupOf(context)))
            .filter { it.subscription == ImportCutover.SUBSCRIPTION }
            .associate { it.partition to it.position }
        if (cutovers.isEmpty()) return false
        return heads.all { (partition, head) -> head <= (cutovers[partition] ?: -1L) }
    }

    /**
     * Marks the table of [type] in [store] rebuilding when a page just written may have left a snapshot in it that a
     * rebuild is to rewrite: any pending row, or any row when the table is claimed at another epoch than
     * [snapshotEpoch]. Refuses with [MigrationException] if the table was recorded removed.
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
            val table = rebuilds.table(type) ?: return
            requireNotRemoved(type, table)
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

    /**
     * Whether [store] holds a snapshot of [model]'s type that a rebuild is to write again: one marked stale, as an
     * incomplete one is, whichever run wrote it, or one of another claim epoch than the table's.
     *
     * Short-circuits in O(1) without scanning `rebuilds.pending` (and without touching absent collections/tables under
     * `ddl: validate`) when:
     * - no table record exists and no earlier snapshot checkpoint recorded any written or skipped snapshot;
     * - the table is already sealed (`!rebuilding`);
     * - this run itself newly created the epoch-1 claim with no prior written/skipped checkpoint and zero rebuild
     *   marks (`marks == 0`).
     *
     * Otherwise invokes `rebuilds.pending(..., limit = 1)` (at `epoch = 1` when `table == null` with prior written or
     * skipped snapshots, catching pre-claim epoch-0 rows; or at `table.epoch` when rebuilding, catching standby-claimed
     * epoch-1 tables over earlier epoch-0 rows, marked tables, and reclaimed epochs). Note that when no row is pending,
     * `PendingSnapshots.scan` steps through the table in `STEP`-sized batches (`O(N)`).
     */
    suspend fun hasPending(store: SnapshotStore, model: AggregateModel<*>, claims: RunClaims): Boolean = hasPending(
        store,
        model,
        hasPriorCheckpoint = claims.hadPriorCheckpoint[model.type] == true,
        newlyClaimed = model.type in claims.newlyClaimed,
    )

    suspend fun hasPending(
        store: SnapshotStore,
        model: AggregateModel<*>,
        hasPriorCheckpoint: Boolean = false,
        newlyClaimed: Boolean = false,
    ): Boolean {
        val type = model.type
        val rebuilds = store.rebuilds
        val table = rebuilds.table(type)
        if (table == null) {
            return hasPriorCheckpoint && rebuilds.pending(type, epoch = 1, limit = 1).isNotEmpty()
        }
        if (!table.rebuilding) return false
        val cleanFirstClaim = newlyClaimed &&
            !hasPriorCheckpoint &&
            table.epoch == 1 &&
            table.marks == 0L &&
            table.revision == model.stateRevision &&
            table.accessSchema == AccessSchema.of(model)
        if (cleanFirstClaim) return false
        return rebuilds.pending(type, epoch = table.epoch, limit = 1).isNotEmpty()
    }

    private fun requireNotRemoved(type: AggregateType, table: SnapshotTable) {
        if (table.removed) {
            throw MigrationException(
                "The snapshot table of $type is recorded as removed (generation ${table.generation}): the store " +
                    "refuses every write to it, and V10 refuses snapshot queries until wow.aggregates.[$type]" +
                    ".snapshot.generation is raised above ${table.generation}.",
            )
        }
    }
}
