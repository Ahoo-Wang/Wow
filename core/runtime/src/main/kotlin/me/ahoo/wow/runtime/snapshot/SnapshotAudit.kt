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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.streamFrom
import me.ahoo.wow.runtime.health.RoundFailures
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds, in the background of a node that started, the snapshots of [context] of commits its log no longer holds, in the
 * tables of which the start could not tell ([me.ahoo.wow.runtime.node.RestoredLogs], which [plan]s them): those of a
 * store apart from the log that cannot name its newest snapshot without a scan, and those of one that did not answer.
 *
 * Each one found is marked stale, and its table for the rebuild ([SnapshotRebuildLoop]), which moves it back to what the
 * log holds, or parks it when that is nothing; it is told to the [observer]. Until a table's audit is over, its queries
 * answer that their freshness is unknown ([isPending]), and from then on `rebuilding` while the rebuild has work: the
 * mark is [recorded] before the audit ends. A node with nothing planned runs nothing.
 *
 * What is planned is kept in memory alone, a safety net for a restore whose operator did not delete the tables. A node
 * that stops before the end leaves the rest unfound once the log holds commits after theirs: the next start checks from
 * the newest of those on. A command, or a state read of a store apart from the log, still meets what is left.
 *
 * A round goes on where the last one stopped, table by table: one whose store fails
 * leaves the others to end, and is tried again after half a [SnapshotOptions.maintenanceInterval], as the loop's health
 * tells. After a whole one, the audit would each time find a snapshot just after the maintenance's round that rebuilds
 * what it marks, and leave it as it is for another interval.
 */
internal class SnapshotAudit(
    private val context: String,
    private val targets: SnapshotTargets,
    private val kernel: Kernel,
    private val options: SnapshotOptions,
    /** The skip ledger of each store: a stale snapshot parked there is not given to the rebuild again. */
    private val skips: Map<String, MaintenanceSkips>,
    private val observer: Observer,
    private val recorded: (store: String, type: AggregateType, table: SnapshotTable) -> Unit,
) {
    /** What is left to do for one table. */
    sealed interface Step {
        /**
         * Asks the store again for its newest snapshot, which it could not tell at the start, when a snapshot of a commit
         * after [cutoff] was not known to go with the log.
         */
        class RetryNewest(val cutoff: Long) : Step

        /** Checks every snapshot of a commit after [cutoff], in key order. */
        class ScanAfter(val cutoff: Long) : Step {
            /** The last one checked: a round that failed goes on after it. */
            internal var after: AggregateRef? = null

            /** How many of them do not go with the log. */
            internal var rejected = 0

            /** The table's record as last marked here. */
            internal var table: SnapshotTable? = null
        }
    }

    private val pending = ConcurrentHashMap<Pair<String, AggregateType>, Step>()

    @Volatile
    private var worker: Job? = null

    /** Plans [steps], by store and aggregate type: before the gateway opens, so that no query is told less. */
    fun plan(steps: Map<Pair<String, AggregateType>, Step>) {
        pending.putAll(steps)
    }

    /** Whether the audit of [type]'s table in [store] is not over; from memory. */
    fun isPending(store: String, type: AggregateType): Boolean = pending.containsKey(store to type)

    /** Runs what is planned in [scope] until it is done or [stop] ends it. */
    fun start(scope: CoroutineScope) {
        if (pending.isEmpty()) return
        worker = scope.launchWorker("snapshot audit of $context") {
            reportRound("audit the snapshot tables") { round() }
            val goesOn = pending.isNotEmpty()
            if (goesOn) delay(options.maintenanceInterval / 2)
            goesOn
        }
    }

    suspend fun stop() {
        worker?.cancelAndJoin()
        worker = null
    }

    private suspend fun round() {
        val failures = RoundFailures()
        ArrayList(pending.keys).forEach { (store, type) -> failures.attempt("$type in $store") { audit(store, type) } }
        failures.throwAll()
    }

    private suspend fun audit(store: String, type: AggregateType) {
        val key = store to type
        val step = pending[key]
        val scan = if (step is Step.RetryNewest) scanBy(step, store, type) else step as Step.ScanAfter?
        if (scan != null) {
            pending[key] = scan
            scan(store, type, scan)
        }
        pending.remove(key)
    }

    /**
     * The scan [store]'s newest snapshot of [type] calls for, now that it answers; null when nothing there is of a commit
     * the log does not hold. One after the cutoff says nothing of the others, though it goes with the log: it may be of a
     * commit made since the start. One not after it that does not go with the log was left there before the log went on
     * past its restore, and so may others be, whatever their time: the whole table is checked.
     */
    private suspend fun scanBy(step: Step.RetryNewest, store: String, type: AggregateType): Step.ScanAfter? =
        when (val newest = targets.stores.getValue(store).rebuilds.newest(type)) {
            SnapshotNewest.None -> null
            SnapshotNewest.Unsupported -> Step.ScanAfter(step.cutoff)
            is SnapshotNewest.Found -> when {
                newest.snapshot.lastEventTime > step.cutoff -> Step.ScanAfter(step.cutoff)
                rejectionOf(newest.snapshot) != null -> Step.ScanAfter(Long.MIN_VALUE)
                else -> null
            }
        }

    private suspend fun scan(store: String, type: AggregateType, scan: Step.ScanAfter) {
        val target = targets.stores.getValue(store)
        do {
            val page = target.rebuilds.committedAfter(type, scan.cutoff, scan.after, options.rebuildPageSize)
            page.forEach { ref ->
                target.load(ref)?.let { check(store, target, it, scan) }
                scan.after = ref
            }
        } while (page.size == options.rebuildPageSize)
        if (scan.rejected > 0) {
            logger.warn {
                "The store $store holds ${scan.rejected} snapshots of $type that the event log does not hold or " +
                    "disagrees with: one of the two was restored to another point in time. The rebuild moves each back " +
                    "to what the log holds, and parks those it holds nothing of, for an operator to retry, which " +
                    "deletes them."
            }
        }
    }

    /**
     * Leaves [stored] to the table's rebuild when it does not go with the log. It is marked before its table, so that no
     * seal passes it by, and told once both marks stand: a round that fails in between checks it again.
     */
    private suspend fun check(store: String, target: SnapshotStore, stored: SnapshotRecord, scan: Step.ScanAfter) {
        val reason = rejectionOf(stored) ?: return
        val ref = stored.ref
        // A snapshot no longer there needs no rebuild, and a parked one waits for its operator.
        if (stored.staleVersion == null && !target.rebuilds.markStale(ref)) return
        if (stored.staleVersion == null || skips[store]?.parked(ref) != true) {
            SnapshotTableMarks.markTable(target.rebuilds, ref.type, scan.table)?.let {
                scan.table = it
                recorded(store, ref.type, it)
            }
        }
        scan.rejected++
        observer.observed(SnapshotRejected(ref.type, store, reason))
    }

    /**
     * Why [snapshot] does not go with its log; null when it does, and when the log lost its version but goes on past it:
     * that is the log's own damage, which no rebuild mends.
     */
    private suspend fun rejectionOf(snapshot: SnapshotRecord): SnapshotRejected.Reason? {
        val stream = kernel.streamFrom(snapshot.ref, snapshot.version) ?: return SnapshotRejected.Reason.AHEAD
        return SnapshotRejected.Reason.DIVERGED
            .takeIf { stream.version == snapshot.version && !kernel.snapshotMatches(snapshot, stream) }
    }

    private companion object {
        /** The maintenance's own: an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}

/**
 * Whether nothing tells yet that [type]'s snapshots in [store] go with the log, so that a query of them answers `unknown`:
 * their audit is not over ([SnapshotAudit.isPending]), or the node is on [standby] and they are apart from the log
 * ([SnapshotMaintenance.isApart]), which a node checks only as it is activated. From memory.
 */
internal fun SnapshotMaintenance.isUnchecked(store: String, type: AggregateType, standby: Boolean): Boolean =
    (standby && isApart(store, type)) || audit.isPending(store, type)
