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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * The in-place rebuild of a context's snapshot tables, a run of a table at a time ([run]), which [SnapshotMaintenance]
 * starts for each table claimed at this node's revision and rebuilding; [node] holds the table's rebuild lease in
 * [leases], each run as [options] says, a snapshot it cannot rewrite parked as [skips] says, each replayed by
 * [recordOf] (null when the log holds no stream of it).
 *
 * **An incomplete snapshot** ([SnapshotRecord.incomplete]): a node of a release before a field of an event, at the same
 * state revision, replays the event without the field, so it cannot complete a snapshot that one of the newer release
 * can. It writes its own, stale as it is written, only over one behind the log, of another state revision or, a release
 * still older having written it, that lacks more fields; never over another one of the version it replayed, which may
 * be the newer node's. It parks nothing and resolves nothing in the ledger, since nothing failed, and goes on with the
 * snapshots behind it. A scan that met one, written or left, never marks the table rebuilt: a run that did releases the
 * lease as it ends, for the newer node to take at its next round, and once the scan ends this node leaves the table
 * alone for a while, by [time] ([RebuildWaits]).
 */
internal class SnapshotRebuildLoop(
    private val node: String,
    private val leases: LeaseStore,
    private val options: SnapshotOptions,
    private val skips: MaintenanceSkips?,
    time: TimeSource,
    private val recordOf: suspend (AggregateModel<*>, AggregateRef) -> SnapshotRecord?,
) {
    /** Where each table's rebuild stopped, by store and aggregate type. */
    private val cursors = ConcurrentHashMap<Pair<String, AggregateType>, RebuildCursor>()

    /** The tables this node leaves alone for now, by store and aggregate type, for a node that can complete them. */
    private val waits = RebuildWaits<Pair<String, AggregateType>>(time)

    /** How often a run renews its lease while it waits for a page ([nextPage]): one that comes late does not lose it. */
    private val renewal = (options.leaseTtl / RENEWALS_PER_TTL).coerceAtLeast(1.milliseconds)

    /** Clears locally held rebuild cursors and waits once the node stops and releases its rebuild leases. */
    fun clear() {
        cursors.clear()
        waits.clear()
    }

    /**
     * Has the next run of [type]'s table in [store] start at once and from the first: its table was claimed at another
     * revision than this node's, whose nodes may have come and gone.
     */
    fun startOver(store: String, type: AggregateType) {
        val key = store to type
        cursors -= key
        waits.end(key)
    }

    /**
     * Rewrites a run's pages of the pending snapshots of [type] in [store], under the table's rebuild lease, from where
     * the last run stopped while this node has held the lease since: the snapshots before it are rewritten, so each run
     * reads on instead of scanning them again. A lease taken again may follow another node's rewrites, so the scan then
     * starts from the first. The run renews the lease while it waits for a page ([nextPage]), and stops when it is lost
     * then. After each page the run goes on only while its renewal still answers the lease and the table is still
     * claimed at [revision]: else another node may rebuild it now, maybe at a revision whose snapshots this node's
     * model would rewrite back, since a rewrite writes whatever the stored revision. A table claimed at another
     * revision is marked rebuilding at the revision it is claimed at as the run stops, nothing marked per snapshot: the
     * page's rewrites, of this node's revision, are pending for that one by their revision, and its rebuild then scans
     * again even if it marked the table rebuilt meanwhile. A mark that matches nothing, the table claimed again since,
     * is left: that claim marked it rebuilding at its own revision.
     * At the end of the table the scan starts over, for the snapshots marked stale behind it meanwhile; the table is
     * rebuilt once a scan from the first finds none, or parks every one it finds (those left are the ones that cannot
     * be rewritten: see [SnapshotMaintenance]), unless it was claimed at another revision meanwhile; once marked, a scan
     * from the first that finds one no ledger parks, written before the mark, marks it rebuilding again ([finish]),
     * and the run goes on. A table whose record, read after a page or before that mark, says it was removed under it
     * stops the run, which marks nothing: a removed table's [SnapshotRebuildStore.pending] lists none, and it is never
     * marked rebuilt. Of a scan that left incomplete snapshots (see the class), the run releases the lease as it ends,
     * however it does. The run holds [lease], the table's rebuild lease, reads and rewrites through [target], a store
     * with a rebuild control plane, replays with [model], and hands [recorded] the record it marked rebuilt, or the one
     * it found removed.
     */
    suspend fun run(
        store: String,
        type: AggregateType,
        revision: Int,
        lease: LeaseGroup,
        target: SnapshotStore,
        model: AggregateModel<*>,
        recorded: (SnapshotTable) -> Unit,
    ) {
        val key = store to type
        if (waits.waiting(key)) return
        val snapshots = checkNotNull(target.rebuilds) { "The snapshot store $store has no rebuild control plane." }
        val held = leases.acquire(lease, 0, node, options.leaseTtl)
        if (held == null) {
            cursors.remove(key)
            return
        }
        val scan = cursors[key]?.takeIf { it.resumesAt(held.epoch) } ?: RebuildCursor(held.epoch)
        // Kept from its start: a run that fails goes on, at the next, after the last snapshot it was done with.
        cursors[key] = scan
        try {
            repeat(options.rebuildMaxPages) {
                val pending = nextPage(snapshots, type, revision, scan.after, lease)
                if (pending == null) {
                    cursors.remove(key)
                    logger.info { "The rebuild of $type in $store stops: its lease was lost while it read the table." }
                    return
                }
                if (pending.isEmpty()) {
                    if (scan.incomplete > 0) {
                        cursors.remove(key)
                        leaveAlone(store, type, scan)
                        return
                    }
                    val nothingElse = scan.after == null || scan.parkedOnly
                    if (nothingElse && finish(store, type, revision, lease, snapshots, recorded)) {
                        cursors.remove(key)
                        waits.end(key)
                        return
                    }
                    // Not marked rebuilt, or a snapshot written before the mark is pending and it is rebuilding again.
                    scan.restart()
                    return@repeat
                }
                pending.forEach { ref -> scan.met(ref, rewritten(target, snapshots, store, model, ref)) }
                if (stopsAfterPage(store, type, revision, lease, snapshots, recorded)) {
                    cursors.remove(key)
                    return
                }
            }
        } finally {
            // However the run ended: a node that can complete what it left takes the table at its next round.
            if (scan.incomplete > 0) withContext(NonCancellable) { leases.release(lease, 0, node) }
        }
    }

    /**
     * Has this node leave the table of [type] in [store] alone, whose [scan] ended and left incomplete snapshots, before
     * it tries them again; the table stays rebuilding.
     */
    private fun leaveAlone(store: String, type: AggregateType, scan: RebuildCursor) {
        val wait = waits.wait(store to type, scan.rewrote)
        val told = {
            "The rebuild of $type in $store leaves ${scan.incomplete} snapshots to a node of a newer release: their " +
                "events hold fields this node's classes do not know, which it warned of. The table stays rebuilding " +
                "meanwhile; this node tries again in $wait. Finish the upgrade; or, when no release is to read a " +
                "field, name it in @JsonIgnoreProperties."
        }
        // A newer node takes the table within the first waits.
        if (wait == RebuildWaits.LONGEST) logger.warn(message = told) else logger.info(message = told)
    }

    /**
     * Ends a run of [type] in [store] whose scan found nothing left to rewrite but what is parked: marks the table
     * rebuilt at [revision], then scans it from the first once more ([unparked]). A writer writes, then marks the table
     * rebuilding: a mark of its after this one leaves the table rebuilding, and one before it followed a write that
     * returned before this scan, which lists it. A snapshot pending then that no ledger parks marks the table rebuilding
     * again, and the run goes on: false. The scan renews [lease] as the run's pages do, while it waits for each and
     * after it: lost, the table is marked rebuilding again too and the run ends, the next one checking the rest; so
     * does a failure or a cancellation of the scan, before it goes on. A node whose round read the record between the
     * two marks answers that the table is not rebuilding until its next round, up to an interval after the second mark.
     * True when the run ends here, the lease released: the table rebuilt and handed to [recorded], marked rebuilding
     * again after its lease was lost, found removed ([removed]), or claimed at another revision meanwhile, which the
     * next run acts on.
     */
    private suspend fun finish(
        store: String,
        type: AggregateType,
        revision: Int,
        lease: LeaseGroup,
        snapshots: SnapshotRebuildStore,
        recorded: (SnapshotTable) -> Unit,
    ): Boolean {
        snapshots.table(type)?.takeIf { it.removed }?.let {
            removed(store, type, lease, it, recorded)
            return true
        }
        val marked = snapshots.mark(type, revision, rebuilding = false)
        val found = try {
            marked?.takeUnless { it.removed }?.let { unparked(snapshots, type, revision, lease) }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever ends the check, the table is not left marked rebuilt.
            failure: Throwable,
        ) {
            withContext(NonCancellable) { rebuildingAgain(store, type, revision, snapshots, failure) }
            throw failure
        }
        val ended = if (found == null) {
            marked
        } else {
            logger.info { "${found.told(type, store, revision)}: the table is marked rebuilding again." }
            snapshots.mark(type, revision, rebuilding = true)?.also { if (!it.removed && found.goesOn) return false }
        }
        leases.release(lease, 0, node)
        when {
            // Claimed at another revision meanwhile: the next run acts on that claim.
            ended == null ->
                logger.info { "The table of $type in $store was claimed at another revision than $revision." }

            // Found removed by a mark, or marked rebuilding again for the next run: not rebuilt.
            ended.removed || ended.rebuilding -> recorded(ended)

            else -> {
                recorded(ended)
                logger.info { "The snapshots of $type in $store are rebuilt at state revision $revision." }
            }
        }
        return true
    }

    /**
     * Marks [type]'s table in [store] rebuilding again at [revision] after [failure] ended the check after its mark, so
     * the next run checks it; a mark that fails too is logged, and [failure] goes on.
     */
    private suspend fun rebuildingAgain(
        store: String,
        type: AggregateType,
        revision: Int,
        snapshots: SnapshotRebuildStore,
        failure: Throwable,
    ) {
        try {
            snapshots.mark(type, revision, rebuilding = true)
        } catch (
            @Suppress("TooGenericExceptionCaught") // The check's own failure is the one that goes on.
            again: Exception,
        ) {
            failure.addSuppressed(again)
            logger.warn(again) {
                "The table of $type in $store, marked rebuilt at state revision $revision before its check failed, " +
                    "could not be marked rebuilding again: a node of that revision marks it at its next round."
            }
        }
    }

    /**
     * The first snapshot of [type] pending at [revision] that no ledger parks ([MaintenanceSkips.parked]), scanning from
     * the first, or the loss of [lease], which the scan renews as the run does, while it waits for each page
     * ([nextPage]) and after it; null when every one pending is parked, or none is.
     */
    private suspend fun unparked(
        snapshots: SnapshotRebuildStore,
        type: AggregateType,
        revision: Int,
        lease: LeaseGroup,
    ): Found? {
        var after: AggregateRef? = null
        do {
            val page = nextPage(snapshots, type, revision, after, lease) ?: return Found.LeaseLost
            page.firstOrNull { skips?.parked(it) != true }?.let { return Found.Unparked(it) }
            after = page.lastOrNull()
            if (after != null && leases.renew(lease, listOf(0), node, options.leaseTtl).isEmpty()) {
                return Found.LeaseLost
            }
        } while (after != null)
        return null
    }

    /**
     * The next page of [type]'s snapshots pending at [revision], after [after], [lease] renewed while [snapshots] looks
     * for it: past the snapshots already rewritten one call reads the rest of the table, which may take longer than the
     * lease lasts, and one that ran out cannot be renewed. Another node would take it and start from the first key.
     *
     * Null when the lease is lost meanwhile: the call is cancelled, since what it finds is no longer this node's to
     * rewrite. A renewal that fails, fails the run, as one after a page does, and cancels the call too.
     */
    private suspend fun nextPage(
        snapshots: SnapshotRebuildStore,
        type: AggregateType,
        revision: Int,
        after: AggregateRef?,
        lease: LeaseGroup,
    ): List<AggregateRef>? = coroutineScope {
        val call = async { snapshots.pending(type, revision, after, options.rebuildPageSize) }
        while (withTimeoutOrNull(renewal) { call.join() } == null) {
            if (leases.renew(lease, listOf(0), node, options.leaseTtl).isEmpty()) {
                call.cancel()
                return@coroutineScope null
            }
        }
        call.await()
    }

    /** What the scan after the final mark found, so the table is marked rebuilding again ([finish]). */
    private sealed interface Found {
        /** Whether the run goes on: what was found is its to rewrite. */
        val goesOn: Boolean

        fun told(type: AggregateType, store: String, revision: Int): String

        /** A snapshot pending that no ledger parks: written, or marked stale, before the mark. */
        class Unparked(private val ref: AggregateRef) : Found {
            override val goesOn: Boolean get() = true

            override fun told(type: AggregateType, store: String, revision: Int): String =
                "The snapshot $ref of $type in $store was pending once its table was marked rebuilt at state revision " +
                    revision
        }

        /** The rebuild lease, lost before the scan's end: the next run, of whichever node, checks the rest. */
        object LeaseLost : Found {
            override val goesOn: Boolean get() = false

            override fun told(type: AggregateType, store: String, revision: Int): String =
                "The check of $type in $store after its table was marked rebuilt at state revision $revision lost " +
                    "its rebuild lease"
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
        lease: LeaseGroup,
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
        lease: LeaseGroup,
        table: SnapshotTable,
        recorded: (SnapshotTable) -> Unit,
    ) {
        leases.release(lease, 0, node)
        recorded(table)
        logger.info { "The rebuild of $type in $store stops: its table was removed under its record." }
    }

    /**
     * Rewrites the snapshot of [ref] in [store] from the log, skipped as [skips] says, and how that ended. It is parked
     * when its history does not replay, its read or rewrite failed in a way no retry changes, or its log holds no stream
     * of it.
     */
    private suspend fun rewritten(
        target: SnapshotStore,
        snapshots: SnapshotRebuildStore,
        store: String,
        model: AggregateModel<*>,
        ref: AggregateRef,
    ): Rewrite {
        var ended = Rewrite.NO_STREAM
        val work: suspend () -> Unit = {
            recordOf(model, ref)?.let { record ->
                val written = (!record.incomplete || replaces(target, record)) && snapshots.rewrite(record)
                ended = when {
                    !record.incomplete -> Rewrite.WRITTEN
                    written -> Rewrite.WRITTEN_INCOMPLETE
                    else -> Rewrite.LEFT_INCOMPLETE
                }
            }
        }
        val done = skips?.attempt(ref, resolves = { !ended.incomplete }, work) ?: run {
            work()
            true
        }
        if (!done) {
            return Rewrite.PARKED
        }
        if (ended == Rewrite.NO_STREAM) {
            if (skips?.absent(ref) == true) {
                return Rewrite.PARKED
            }
            logger.warn { "The log holds no stream of $ref: its snapshot in $store is left as it is." }
        }
        return ended
    }

    /**
     * Whether [incomplete], this node's replay, may replace the snapshot [target] holds: one behind it, of another state
     * revision, or that lacks more fields ([lacksLessThan]), but no other one of its version, which a node that knows
     * the missing fields may have written. A stored snapshot this node cannot read, [SnapshotStore.load] answering null
     * of it, is such a node's too. One written between this read and the write is lost to it, and stale in its place,
     * so the newer node writes it again.
     */
    private suspend fun replaces(target: SnapshotStore, incomplete: SnapshotRecord): Boolean {
        val stored = target.load(incomplete.ref) ?: return false
        return stored.version < incomplete.version || stored.stateRevision != incomplete.stateRevision ||
            incomplete.lacksLessThan(stored)
    }

    /** How the rewrite of one pending snapshot ended. */
    private enum class Rewrite(val incomplete: Boolean = false) {
        /** Rewritten from the log, or replaced meanwhile by a later version. */
        WRITTEN,

        /** Not rewritten, and parked for an operator. */
        PARKED,

        /** The log holds no stream of it, and no ledger takes it. */
        NO_STREAM,

        /** Written better than it was stored, and without fields this node does not know: still pending. */
        WRITTEN_INCOMPLETE(incomplete = true),

        /** Left as it is stored: this node has nothing better to write. */
        LEFT_INCOMPLETE(incomplete = true),
    }

    /**
     * Where a rebuild of a table is: under the rebuild lease of [epoch], a scan after the snapshot [after] (null to
     * start from the first), and what it met so far. The epoch alone keys it: a node rebuilds at its own revision for
     * its life.
     */
    private class RebuildCursor(private val epoch: Long) {
        var after: AggregateRef? = null
            private set

        /** Whether the scan under way, from the first, parked every snapshot it found: then only those are left. */
        var parkedOnly = true
            private set

        /** The incomplete snapshots the scan under way left to a node that can complete them. */
        var incomplete = 0
            private set

        /** Whether anything was rewritten since the first of these runs. */
        var rewrote = false
            private set

        /** The scan is done with [ref], whose rewrite [ended] so. */
        fun met(ref: AggregateRef, ended: Rewrite) {
            after = ref
            parkedOnly = parkedOnly && ended == Rewrite.PARKED
            if (ended.incomplete) incomplete++
            rewrote = rewrote || ended == Rewrite.WRITTEN || ended == Rewrite.WRITTEN_INCOMPLETE
        }

        /** Scans from the first again. */
        fun restart() {
            after = null
            parkedOnly = true
        }

        /**
         * Whether a run under a lease of [epoch] goes on from here: under the same one, no other node rewrote meanwhile.
         * A scan that left incomplete snapshots gave its lease up and goes on under any: it never marks the table
         * rebuilt, so what another node left behind it is not missed.
         */
        fun resumesAt(epoch: Long): Boolean = this.epoch == epoch || incomplete > 0
    }

    private companion object {
        /** How many renewals the lease's TTL holds while a run waits for a page. */
        const val RENEWALS_PER_TTL = 3

        /** The maintenance's own: these lines moved from it, and an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}
