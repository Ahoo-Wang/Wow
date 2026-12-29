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
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.kernel.leftOutFields
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ClaimedRun
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.access.WalkLease
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuildContext
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The in-place rebuild of a context's snapshot tables, driven by [ClaimedRun] under a [WalkLease]:
 * - pages pending snapshots (`epoch != claim.epoch || stale_version IS NOT NULL`) carrying their [PendingSnapshot.tag];
 * - stops immediately if a row carries a higher epoch than `claim.epoch`;
 * - for clean rows (`staleVersion == null`), tries O(1) state-derived [rederived] (`Derived | Replay | Skip`) before
 *   replaying the log, checked against the log's stream where the store is apart from it ([isApart]);
 * - rewrites every row via 4-field tag compare-and-set (`rewrite(record, pending.tag)`), using `lacksLessThan`
 *   atomically through `pending.tag` for incomplete snapshots;
 * - moves a row past the end of its log back to the version the log ends at, in two visits: the first retracts it
 *   ([SnapshotRebuildStore.retract]), which leaves it marked stale, and the second replays the log again, confirms it and
 *   clears the mark. A node that stops between the two leaves the second to the next one, for the table is not sealed;
 * - never deletes a row the log holds no stream of: it is parked, for an operator to retry ([SnapshotTargetRebuild]);
 * - seals the table atomically via whole-record CAS `replace(type, claim, claim.finished())` only after a clean scan
 *   from key 0 (under unchanged `claim.epoch` and `claim.marks`) finds nothing unparked and no foreign member is alive;
 * - gives up its lease after each run of a scan that met incomplete snapshots, and goes on where it was under the next
 *   one: nodes of one release that take the lease in turns each reach the last page.
 */
internal class SnapshotRebuildLoop(
    private val node: String,
    private val leases: LeaseStore,
    private val options: SnapshotOptions,
    private val skips: Map<String, MaintenanceSkips>,
    private val kernel: Kernel,
    private val membership: ModelMembership,
    private val time: TimeSource,
    /** Whether a store may keep a type's snapshots of another point in time than its log ([SnapshotTargets.isApart]). */
    private val isApart: (String, AggregateType) -> Boolean = { _, _ -> false },
    private val recordOf: suspend (AggregateModel<*>, AggregateRef) -> SnapshotRecord?,
) {
    /** Where each table's rebuild stopped, by store and aggregate type. */
    private val cursors = ConcurrentHashMap<Pair<String, AggregateType>, RebuildCursor>()

    /** The tables this node leaves alone for now, by store and aggregate type, for a node that can complete them. */
    private val waits = RebuildWaits<Pair<String, AggregateType>>(time)

    /** What this node left in one of those tables, the scan under way included, and when it first left it alone. */
    private class LeftAloneEntry(
        val store: String,
        val type: AggregateType,
        val incomplete: Int,
        val fields: Set<String>,
        val wait: Duration,
        val since: TimeMark,
    ) {
        fun toTable(): LeftAloneTable = LeftAloneTable(store, type, incomplete, fields, wait, since.elapsedNow())
    }

    /** What this node left in each of those tables, by store and aggregate type. */
    private val leftAlone = ConcurrentHashMap<Pair<String, AggregateType>, LeftAloneEntry>()

    /** The tables this node leaves alone, by store and type, each until it is sealed, removed or claimed anew. */
    fun leftAlone(): List<LeftAloneTable> {
        val entries = ArrayList(leftAlone.values)
        entries.sortWith(compareBy({ it.store }, { it.type.context }, { it.type.name }))
        return entries.map(LeftAloneEntry::toTable)
    }

    /** Clears the cursors, waits and left-alone tables held here as the node stops, before it releases its leases. */
    fun clear() {
        cursors.clear()
        waits.clear()
        leftAlone.clear()
    }

    /** Has the next run of [type]'s table in [store] start at once and from the first key. */
    fun startOver(store: String, type: AggregateType) {
        val key = store to type
        cursors -= key
        waits.end(key)
        leftAlone -= key
    }

    /** Forgets [type]'s table in [store], removed, renewed or claimed anew: it is left alone no more. */
    fun settled(store: String, type: AggregateType) = startOver(store, type)

    /**
     * Notes that [type]'s table in [store] was sealed under the claim it had: nothing there is left alone, yet its wait
     * stands. In a rolling upgrade the next incomplete snapshot sets it rebuilding again, for a newer node once more.
     */
    fun sealed(store: String, type: AggregateType) {
        val key = store to type
        cursors -= key
        leftAlone -= key
    }

    /** Rewrites up to [SnapshotOptions.rebuildMaxPages] pages of pending snapshots for [type] in [store]. */
    suspend fun run(
        store: String,
        type: AggregateType,
        lease: LeaseGroup,
        target: SnapshotStore,
        model: AggregateModel<*>,
        recorded: (SnapshotTable) -> Unit,
    ) {
        val key = store to type
        if (waits.waiting(key)) return
        val asked = time.markNow()
        val held = leases.acquire(lease, 0, node, options.leaseTtl)
        if (held == null) {
            // A scan that met incomplete snapshots goes on under a later lease: dropped here, it would start over
            // whenever another node of this release came first, and neither would reach the last page.
            cursors.computeIfPresent(key) { _, cursor -> cursor.takeIf { it.incomplete > 0 } }
            return
        }
        val scan = cursors[key]?.takeIf { it.resumesAt(held.epoch) } ?: RebuildCursor(held.epoch, time)
        cursors[key] = scan
        val walkLease = WalkLease(leases, node, lease, options.leaseTtl, time, asked)
        val accessSchema = AccessSchema.of(model)
        val rebuilds = target.rebuilds
        var pages = 0
        var releaseLease = false

        val work = object : ClaimedRun.Work<SnapshotTable, PendingSnapshot> {
            private fun isOwned(table: SnapshotTable): Boolean =
                !table.removed && table.revision == model.stateRevision && table.accessSchema == accessSchema

            /** The table's record as it stands: [settled] unless it is claimed at this node's model, or [sealed]. */
            private suspend fun tableNow(): SnapshotTable? = rebuilds.table(type).also { table ->
                if (table == null || !isOwned(table)) {
                    settled(store, type)
                } else if (!table.rebuilding) {
                    sealed(store, type)
                }
            }

            override suspend fun claim(): SnapshotTable? {
                val table = tableNow()
                if (table == null) {
                    releaseLease = true
                    return null
                }
                if (table.removed) {
                    recorded(table)
                    releaseLease = true
                    logger.info { "The rebuild of $type in $store stops: its table was removed under its record." }
                    return null
                }
                if (!table.rebuilding || table.revision != model.stateRevision || table.accessSchema != accessSchema) {
                    releaseLease = true
                    return null
                }
                if (scan.after == null) {
                    scan.beginClean(table, membership.foreign(type))
                }
                return table
            }

            override suspend fun page(claim: SnapshotTable): List<PendingSnapshot> =
                rebuilds.pending(type, claim.epoch, scan.after, options.rebuildPageSize)

            override suspend fun visit(claim: SnapshotTable, row: PendingSnapshot): Boolean {
                if (row.tag.epoch > claim.epoch) {
                    settled(store, type)
                    releaseLease = true
                    return false
                }
                scan.met(row.ref, rewritten(target, store, model, claim, row))
                return true
            }

            override suspend fun turned(claim: SnapshotTable, page: List<PendingSnapshot>): SnapshotTable? {
                pages++
                val current = tableNow()
                if (current == null) {
                    releaseLease = true
                    return null
                }
                if (current.removed) {
                    recorded(current)
                    releaseLease = true
                    logger.info { "The rebuild of $type in $store stops: its table was removed under its record." }
                    return null
                }
                if (current.epoch != claim.epoch ||
                    current.revision != model.stateRevision ||
                    current.accessSchema != accessSchema
                ) {
                    settled(store, type)
                    releaseLease = true
                    logger.info { "The rebuild of $type in $store stops: its table claim moved." }
                    return null
                }
                if (!current.rebuilding) {
                    releaseLease = true
                    return null
                }
                return current
            }

            override suspend fun ended(claim: SnapshotTable): SnapshotTable? {
                if (scan.incomplete > 0) {
                    cursors.remove(key)
                    leaveAlone(store, type, scan)
                    releaseLease = true
                    return null
                }
                if (scan.parkedOnly) {
                    // Nothing is left alone any more, though a foreign member may still keep the table from its seal.
                    waits.end(key)
                    leftAlone -= key
                }
                if (scan.cleanForeign && membership.foreign(type)) {
                    cursors.remove(key)
                    releaseLease = true
                    return null
                }
                if (scan.isCleanFor(claim) && trySeal(claim)) {
                    return null
                }
                pages++
                scan.restart()
                return claim()
            }

            /** Attempts to finish or stop the rebuild after a clean scan; true when the run should end. */
            private suspend fun trySeal(claim: SnapshotTable): Boolean {
                val latest = tableNow()
                if (latest == null) {
                    releaseLease = true
                    return true
                }
                if (latest.removed) {
                    recorded(latest)
                    releaseLease = true
                    logger.info { "The rebuild of $type in $store stops: its table was removed under its record." }
                    return true
                }
                if (latest.epoch != claim.epoch ||
                    latest.revision != model.stateRevision ||
                    latest.accessSchema != accessSchema
                ) {
                    settled(store, type)
                    releaseLease = true
                    return true
                }
                if (latest != claim) return false
                if (membership.foreign(type)) {
                    cursors.remove(key)
                    releaseLease = true
                    return true
                }
                val finished = claim.finished()
                if (!rebuilds.replace(type, claim, finished)) return false
                cursors.remove(key)
                waits.end(key)
                leftAlone.remove(key)
                recorded(finished)
                releaseLease = true
                logger.info {
                    "The snapshots of $type in $store are rebuilt at epoch ${claim.epoch} " +
                        "(state revision ${claim.revision})."
                }
                return true
            }
        }

        try {
            when (ClaimedRun(walkLease, work).run { pages < options.rebuildMaxPages }) {
                ClaimedRun.End.DEADLINE -> Unit
                ClaimedRun.End.LEASE_LOST -> {
                    if (scan.incomplete == 0) cursors.remove(key)
                    logger.info { "The rebuild of $type in $store stops: its lease was lost." }
                }

                ClaimedRun.End.MOVED, ClaimedRun.End.DONE -> cursors.remove(key)
            }
        } finally {
            // The cursor stands only while the scan is to go on: not once it ended, nor of a table sealed or moved.
            if (scan.incomplete > 0 && cursors[key] === scan) recordLeftAlone(store, type, scan)
            if (releaseLease || scan.incomplete > 0) {
                withContext(NonCancellable) { leases.release(lease, 0, node) }
            }
        }
    }

    /**
     * Records what [scan], stopped before its last page, left alone so far: [leftAlone] tells it from the first run on,
     * however many the table takes. Nothing waits for it: the next round goes on. Until the scan ends, what the last
     * whole one left stands where it is more, for this one is still to meet the rest again.
     */
    private fun recordLeftAlone(store: String, type: AggregateType, scan: RebuildCursor) {
        val key = store to type
        val last = leftAlone[key]
        val fields = LeftOutFieldCollector()
        last?.let { fields.add(it.fields) }
        fields.add(scan.fields())
        val incomplete = maxOf(last?.incomplete ?: 0, scan.incomplete)
        val wait = last?.wait ?: Duration.ZERO
        leftAlone[key] = LeftAloneEntry(store, type, incomplete, fields.snapshot(), wait, leftSince(key, scan))
    }

    /** Since when the table [key] is left alone: the first incomplete snapshot met there, in whichever scan. */
    private fun leftSince(key: Pair<String, AggregateType>, scan: RebuildCursor): TimeMark =
        leftAlone[key]?.since ?: scan.firstIncomplete ?: time.markNow()

    /** Leaves the table alone for a while, now that [scan] read its last page and met incomplete snapshots. */
    private fun leaveAlone(store: String, type: AggregateType, scan: RebuildCursor) {
        val key = store to type
        val wait = waits.wait(key, scan.rewrote)
        val fields = scan.fields()
        val since = leftSince(key, scan)
        leftAlone[key] = LeftAloneEntry(store, type, scan.incomplete, fields, wait, since)
        val listed = LeftOutFieldCollector.formatForLog(fields, moreHint = "; see maintenance health")
        val told = {
            "The rebuild of $type in $store leaves ${scan.incomplete} snapshots to a node of a newer release: their " +
                "events hold fields this node's classes do not know ($listed). " +
                "The table stays rebuilding meanwhile; this node tries again in $wait. Finish the upgrade; or, when " +
                "no release is to read a field, name it in @JsonIgnoreProperties."
        }
        if (wait == RebuildWaits.LONGEST || since.elapsedNow() >= RebuildWaits.LONGEST) {
            logger.warn(message = told)
        } else {
            logger.info(message = told)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun rewritten(
        target: SnapshotStore,
        store: String,
        model: AggregateModel<*>,
        claim: SnapshotTable,
        pending: PendingSnapshot,
    ): RewriteOutcome {
        val ref = pending.ref
        val rebuilds = target.rebuilds
        var ended = RewriteOutcome(Rewrite.NO_STREAM)
        val work: suspend () -> Unit = {
            withContext(SnapshotRebuildContext) {
                val derived = if (pending.tag.staleVersion == null) {
                    val stored = target.load(ref)
                    val apart = isApart(store, ref.type)
                    rederived(kernel, model as AggregateModel<Any>, pending, stored, claim.epoch, apart)
                } else {
                    Rederivation.Replay
                }
                ended = when (derived) {
                    Rederivation.Skip -> RewriteOutcome(Rewrite.SKIPPED)
                    is Rederivation.Derived -> {
                        val written = rebuilds.rewrite(derived.record, pending.tag)
                        RewriteOutcome(if (written) Rewrite.WRITTEN else Rewrite.SKIPPED)
                    }

                    Rederivation.Replay -> replayAndRewrite(target, model, claim, pending)
                }
            }
        }
        val storeSkips = skips[store]
        val done = storeSkips?.attempt(ref, resolves = { ended.rewrite.resolves }, work) ?: run {
            work()
            true
        }
        if (!done) return RewriteOutcome(Rewrite.PARKED)
        if (ended.rewrite == Rewrite.NO_STREAM) {
            if (storeSkips?.absent(ref) == true) return RewriteOutcome(Rewrite.PARKED)
            logger.warn { "The log holds no stream of $ref: its snapshot in $store is left as it is." }
        }
        return ended
    }

    /**
     * Moves [pending] back to [record], what its log ends at, before it. Only a row marked stale is retracted, so one
     * that is not, its epoch another's, is marked first and met again in the next pass. A row [retracted] stays marked, at
     * [record]'s version, and is met again too: the replay of that visit confirms it. False from the store says that
     * the row moved since the scan, or is gone: the next pass meets what stands then.
     */
    private suspend fun retracted(
        rebuilds: SnapshotRebuildStore,
        pending: PendingSnapshot,
        record: SnapshotRecord,
    ): Rewrite = when {
        pending.tag.staleVersion == null ->
            if (rebuilds.markStale(pending.ref)) Rewrite.MARKED_STALE else Rewrite.SKIPPED

        rebuilds.retract(pending.ref, pending.tag, record) -> Rewrite.RETRACTED
        else -> Rewrite.SKIPPED
    }

    private suspend fun replayAndRewrite(
        target: SnapshotStore,
        model: AggregateModel<*>,
        claim: SnapshotTable,
        pending: PendingSnapshot,
    ): RewriteOutcome {
        val record = recordOf(model, pending.ref)?.copyWith(epoch = claim.epoch)
            ?: return RewriteOutcome(Rewrite.NO_STREAM)
        return RewriteOutcome(rewriteReplayed(target, pending, record), record.leftOutFields())
    }

    /** Writes [record], what the log of [pending] replays to on this node, over it where it may. */
    private suspend fun rewriteReplayed(
        target: SnapshotStore,
        pending: PendingSnapshot,
        record: SnapshotRecord,
    ): Rewrite {
        val rebuilds = target.rebuilds
        if (record.version < pending.tag.version) return retracted(rebuilds, pending, record)
        if (!record.incomplete) {
            return if (rebuilds.rewrite(record, pending.tag)) Rewrite.WRITTEN else Rewrite.SKIPPED
        }
        val stored = target.load(pending.ref) ?: return Rewrite.LEFT_INCOMPLETE
        if (stored.tag != pending.tag) return Rewrite.SKIPPED
        // Other access attributes alone never replace what lacks less, which this partial state cannot judge; over what
        // lacks as much, the last stream's, or none, replace those a partial state may have given it ([snapshotAccess]).
        val improves = stored.version < record.version ||
            stored.stateRevision != record.stateRevision ||
            record.lacksLessThan(stored) ||
            (stored.access != record.access && !stored.lacksLessThan(record))
        val written = improves && rebuilds.rewrite(record, pending.tag)
        return if (written) Rewrite.WRITTEN_INCOMPLETE else Rewrite.LEFT_INCOMPLETE
    }

    /**
     * How the rewrite of one pending snapshot ended: whether it [resolves] the aggregate's entry in the skip ledger,
     * [rewrote] the row, or left it to a node of a newer release ([incomplete]).
     */
    private enum class Rewrite(
        val incomplete: Boolean = false,
        val resolves: Boolean = true,
        val rewrote: Boolean = false,
    ) {
        WRITTEN(rewrote = true),
        SKIPPED(resolves = false),

        /** Past the end of its log and marked stale, so that the next pass may retract it. */
        MARKED_STALE(resolves = false),

        /** Moved back to the end of its log, and marked stale until the next visit confirms it. */
        RETRACTED(resolves = false, rewrote = true),

        /** Left as it is, in the skip ledger where there is one: it does not keep the table rebuilding. */
        PARKED(resolves = false),

        /** The log holds no stream of it: the entry that says so stands, rather than be resolved and parked anew. */
        NO_STREAM(resolves = false),
        WRITTEN_INCOMPLETE(incomplete = true, resolves = false, rewrote = true),
        LEFT_INCOMPLETE(incomplete = true, resolves = false),
    }

    /** How a rewrite ended ([rewrite]), and the event fields its replayed state was computed without ([leftOut]). */
    private class RewriteOutcome(val rewrite: Rewrite, val leftOut: Set<String> = emptySet())

    /** Where a rebuild of a table is under lease [leaseEpoch], or a later one once it met [incomplete] snapshots. */
    private class RebuildCursor(private val leaseEpoch: Long, private val time: TimeSource) {
        private val leftOut = LeftOutFieldCollector()

        var after: AggregateRef? = null
            private set

        var parkedOnly = true
            private set

        var incomplete = 0
            private set

        /** When this scan met the first of the [incomplete] snapshots. */
        var firstIncomplete: TimeMark? = null
            private set

        var rewrote = false
            private set

        private var cleanEpoch: Int = 0
        private var cleanMarks: Long = -1L
        var cleanForeign: Boolean = false
            private set

        fun beginClean(table: SnapshotTable, foreign: Boolean) {
            cleanEpoch = table.epoch
            cleanMarks = table.marks
            cleanForeign = foreign
            parkedOnly = true
        }

        fun isCleanFor(table: SnapshotTable): Boolean =
            !cleanForeign && parkedOnly && cleanEpoch == table.epoch && cleanMarks == table.marks

        fun met(ref: AggregateRef, outcome: RewriteOutcome) {
            val ended = outcome.rewrite
            after = ref
            parkedOnly = parkedOnly && ended == Rewrite.PARKED
            if (ended.incomplete) {
                if (firstIncomplete == null) firstIncomplete = time.markNow()
                incomplete++
                leftOut.add(outcome.leftOut)
            }
            rewrote = rewrote || ended.rewrote
        }

        /** The event fields the [incomplete] snapshots met lack. */
        fun fields(): Set<String> = leftOut.snapshot()

        fun restart() {
            after = null
            firstIncomplete = null
            leftOut.clear()
            parkedOnly = true
            cleanEpoch = 0
            cleanMarks = -1L
            cleanForeign = false
        }

        fun resumesAt(epoch: Long): Boolean = this.leaseEpoch == epoch || incomplete > 0
    }

    private companion object {
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}
