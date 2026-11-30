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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap

/**
 * The in-place rebuild of a context's snapshot tables, a run of a table at a time ([run]), which [SnapshotMaintenance]
 * starts for each table claimed at this node's revision and rebuilding; [node] holds the table's rebuild lease in
 * [leases], each run as [options] says, a snapshot it cannot rewrite parked as [skips] says, each replayed by
 * [recordOf] (null when the log holds no stream of it).
 */
internal class SnapshotRebuildLoop(
    private val node: String,
    private val leases: LeaseStore,
    private val options: SnapshotOptions,
    private val skips: MaintenanceSkips?,
    private val recordOf: suspend (AggregateModel<*>, AggregateRef) -> SnapshotRecord?,
) {
    /** Where each table's rebuild stopped, by store and aggregate type. */
    private val cursors = ConcurrentHashMap<Pair<String, AggregateType>, RebuildCursor>()

    /**
     * Rewrites a run's pages of the pending snapshots of [type] in [store], under the table's rebuild lease, from where
     * the last run stopped while this node has held the lease since: the snapshots before it are rewritten, so each run
     * reads on instead of scanning them again. A lease taken again may follow another node's rewrites, so the scan then
     * starts from the first. After each page the run goes on only while its renewal still answers the lease and the
     * table is still claimed at [revision]: else another node may rebuild it now, maybe at a revision whose snapshots
     * this node's model would rewrite back, since a rewrite writes whatever the stored revision. A table claimed at
     * another revision is marked rebuilding at the revision it is claimed at as the run stops, nothing marked per
     * snapshot: the page's rewrites, of this node's revision, are pending for that one by their revision, and its
     * rebuild then scans again even if it marked the table rebuilt meanwhile. A mark that matches nothing, the table
     * claimed again since, is left: that claim marked it rebuilding at its own revision.
     * At the end of the table the scan starts over, for the snapshots marked stale behind it meanwhile; the table is
     * rebuilt once a scan from the first finds none, or parks every one it finds (those left are the ones that cannot
     * be rewritten: see [SnapshotMaintenance]), unless it was claimed at another revision meanwhile. A table whose
     * record, read after a page or before that mark, says it was removed under it stops the run, which marks nothing:
     * a removed table's [SnapshotRebuildStore.pending] lists none, and it is never marked rebuilt. The run holds
     * [lease], the table's rebuild lease, rewrites through [snapshots], the store's rebuild control plane, replays with
     * [model], and hands [recorded] the record it marked rebuilt, or the one it found removed.
     */
    suspend fun run(
        store: String,
        type: AggregateType,
        revision: Int,
        lease: String,
        snapshots: SnapshotRebuildStore,
        model: AggregateModel<*>,
        recorded: (SnapshotTable) -> Unit,
    ) {
        val key = store to type
        val held = leases.acquire(lease, 0, node, options.leaseTtl)
        if (held == null) {
            cursors.remove(key)
            return
        }
        val cursor = cursors[key]?.takeIf { it.epoch == held.epoch }
        var after = cursor?.after
        // Whether the scan under way, from the first, parked every snapshot it found: then only those are left.
        var parkedOnly = cursor?.parkedOnly ?: true
        repeat(options.rebuildMaxPages) {
            val pending = snapshots.pending(type, revision, after, options.rebuildPageSize)
            if (pending.isEmpty()) {
                if (after == null || parkedOnly) {
                    cursors.remove(key)
                    finish(store, type, revision, lease, snapshots, recorded)
                    return
                }
                after = null
                parkedOnly = true
                return@repeat
            }
            pending.forEach { ref ->
                if (!parkedInstead(snapshots, store, model, ref)) {
                    parkedOnly = false
                }
            }
            after = pending.last()
            if (stopsAfterPage(store, type, revision, lease, snapshots, recorded)) {
                cursors.remove(key)
                return
            }
        }
        cursors[key] = RebuildCursor(held.epoch, after, parkedOnly)
    }

    /**
     * Ends a run of [type] in [store] whose scan found nothing left to rewrite: marks the table rebuilt at [revision]
     * and hands the record to [recorded], unless the record read first says it was removed ([removed]); releases
     * [lease]. A mark that matches nothing, the table claimed at another revision meanwhile, is left to the next run.
     */
    private suspend fun finish(
        store: String,
        type: AggregateType,
        revision: Int,
        lease: String,
        snapshots: SnapshotRebuildStore,
        recorded: (SnapshotTable) -> Unit,
    ) {
        snapshots.table(type)?.takeIf { it.removed }?.let {
            removed(store, type, lease, it, recorded)
            return
        }
        val marked = snapshots.mark(type, revision, rebuilding = false)
        leases.release(lease, 0, node)
        when {
            // Claimed at another revision meanwhile: the next run acts on that claim.
            marked == null ->
                logger.info { "The table of $type in $store was claimed at another revision than $revision." }

            // Found removed between the read and the mark: not rebuilt, whatever the mark set.
            marked.removed -> recorded(marked)

            else -> {
                recorded(marked)
                logger.info { "The snapshots of $type in $store are rebuilt at state revision $revision." }
            }
        }
    }

    /**
     * Whether the run of [type] in [store] stops after a page, releasing [lease]: its renewal no longer answers the
     * lease, or the table is claimed at another revision than [revision], which it then marks rebuilding at the
     * revision claimed (see [run]), or its record says it was removed ([removed]).
     */
    private suspend fun stopsAfterPage(
        store: String,
        type: AggregateType,
        revision: Int,
        lease: String,
        snapshots: SnapshotRebuildStore,
        recorded: (SnapshotTable) -> Unit,
    ): Boolean {
        val renewed = leases.renew(lease, listOf(0), node, options.leaseTtl).isNotEmpty()
        val claimed = snapshots.table(type)
        if (claimed?.removed == true) {
            removed(store, type, lease, claimed, recorded)
            return true
        }
        if (renewed && claimed?.revision == revision) {
            return false
        }
        // Its own, the node of the claimed revision may take it at once; another node's stays.
        leases.release(lease, 0, node)
        if (claimed != null && claimed.revision != revision) {
            // This page's rewrites are of this node's revision, pending for the claimed one: its rebuild scans
            // again, though it may have marked the table rebuilt meanwhile.
            snapshots.mark(type, claimed.revision, rebuilding = true)
        }
        logger.info { "The rebuild of $type in $store stops: its lease was lost, or its table claimed at another revision." }
        return true
    }

    /**
     * Stops the run of [type] in [store], whose [table] record says it was removed under it, marking nothing: releases
     * [lease] and hands the record to [recorded].
     */
    private suspend fun removed(
        store: String,
        type: AggregateType,
        lease: String,
        table: SnapshotTable,
        recorded: (SnapshotTable) -> Unit,
    ) {
        leases.release(lease, 0, node)
        recorded(table)
        logger.info { "The rebuild of $type in $store stops: its table was removed under its record." }
    }

    /**
     * Rewrites the snapshot of [ref] in [store] from the log, skipped as [skips] says; whether it is parked instead: its
     * history does not replay, its read or rewrite failed in a way no retry changes, or its log holds no stream of it.
     * False when it was rewritten, or left pending unparked: no stream of it, and no ledger takes it.
     */
    private suspend fun parkedInstead(
        snapshots: SnapshotRebuildStore,
        store: String,
        model: AggregateModel<*>,
        ref: AggregateRef,
    ): Boolean {
        var absent = false
        val work: suspend () -> Unit = {
            val record = recordOf(model, ref)
            if (record == null) {
                absent = true
            } else {
                snapshots.rewrite(record)
            }
        }
        val done = skips?.attempt(ref, work) ?: run {
            work()
            true
        }
        if (!done) {
            return true
        }
        if (absent && skips?.absent(ref) != true) {
            logger.warn { "The log holds no stream of $ref: its snapshot in $store is left as it is." }
            return false
        }
        return absent
    }

    /**
     * Where a rebuild of a table stopped: under the rebuild lease of [epoch], after the snapshot [after] (null to start
     * from the first), and whether the scan under way parked every snapshot it found ([parkedOnly]). The epoch alone
     * keys it: a node rebuilds at its own revision for its life.
     */
    private class RebuildCursor(val epoch: Long, val after: AggregateRef?, val parkedOnly: Boolean)

    private companion object {
        /** The maintenance's own: these lines moved from it, and an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}
