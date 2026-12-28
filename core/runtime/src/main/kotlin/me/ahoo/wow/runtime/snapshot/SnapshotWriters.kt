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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.cluster.snapshotStoresGroup
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup

/**
 * A subscription that writes [type]'s table in [store]: the default store's, `wow.snapshot`, when [store] is the
 * context's [default] one, else [store]'s own, `wow.snapshot:<store>`.
 */
internal data class SnapshotWriter(val type: AggregateType, val store: String, val default: Boolean) {
    /** The subscription's name. */
    val subscription: String get() = SnapshotTargets.subscriptionOf(store, default)

    /** The one that writes the table while [store] has the other role. */
    val other: SnapshotWriter get() = copy(default = !default)

    /** Where its count is kept: a checkpoint's subscription, only compared and never parsed, and its partition. */
    val row: Pair<String, Int> get() = "${type.name}/$store" to if (default) DEFAULT_ROW else OWN_ROW

    /**
     * The tag this writer advertises in `<context>#model` (`snapshot:<aggregate>/<store>/<writer>`), so a live node
     * without the type, with snapshots disabled, or writing to another store holds back marking the table caught up.
     */
    val memberTag: String get() = "snapshot:${type.name}/$store/${if (default) DEFAULT_ROW else OWN_ROW}"

    internal companion object {
        const val DEFAULT_ROW = 0
        const val OWN_ROW = 1

        /** The `<context>#model` writer tags for [models] under [targets], empty when snapshots are disabled. */
        fun tagsOf(models: Collection<AggregateModel<*>>, targets: SnapshotTargets?): Set<String> {
            if (targets == null) return emptySet()
            return targets.storesOf(models.map { it.type }).flatMapTo(LinkedHashSet()) { (store, types) ->
                types.map { SnapshotWriter(it, store, store == targets.default).memberTag }
            }
        }
    }
}

/**
 * Which subscription writes which snapshot table of a [context], as the service last started, whatever its release and
 * its configuration were: a table no subscription writes misses what is committed meanwhile, and nothing in it says so
 * (#10376). It is kept as checkpoints of the default log group's store, in a group of its own ([snapshotStoresGroup])
 * that no subscription reads, so a release that has the type no more records that too.
 *
 * A [SnapshotWriter]'s position is a count that only rises: odd while its subscription writes the table, even once a
 * node started that has it write there no more. Dropping raises an even count too, by 2: it then stands above the odd
 * one a node starting at the same time was to save, and the table is filled once more rather than taken as whole.
 */
internal class SnapshotWriters(context: LeaseGroup, private val checkpoints: CheckpointStore) {
    private val group = CheckpointGroup.of(snapshotStoresGroup(context.service, context.name))

    /**
     * Records that this node's subscriptions write the tables of [active], and no other one, before it joins: first
     * [refill] is given each writer that was not recorded, and whether the table's other writer was.
     *
     * A service that recorded nothing yet adopts its tables as they are, except an unbackfilled subscription-filled
     * table whose writer another live member [lacked]: that member passes the type over. A table this node claims is
     * left to a backfill at its first claim; one `migrate-data` or a node on standby claimed before is given to
     * [refill] here, while already-backfilled tables are adopted untouched (#11482).
     */
    suspend fun settle(
        active: List<SnapshotWriter>,
        lacked: (writer: SnapshotWriter) -> Boolean = { false },
        refill: suspend (writer: SnapshotWriter, otherWrites: Boolean, adopting: Boolean) -> Unit = { _, _, _ -> },
    ) {
        val counts = adopted(active) { writer -> if (lacked(writer)) refill(writer, false, true) }
        active.filterNot { counts.writes(it.row) }.forEach { refill(it, counts.writes(it.other.row), false) }
        record(active.mapTo(HashSet()) { it.row }, counts)
    }

    /** Whether [writer] is recorded as writing its table now. */
    suspend fun writes(writer: SnapshotWriter): Boolean {
        val (subscription, partition) = writer.row
        return isOdd(checkpoints.loadCheckpoint(group, subscription, partition)?.position)
    }

    /**
     * The counts recorded, those of [active] stored first when there are none, each given to [adopting] before: a node
     * that stops in between leaves none recorded, so the next one gives them again.
     */
    private suspend fun adopted(
        active: List<SnapshotWriter>,
        adopting: suspend (SnapshotWriter) -> Unit,
    ): Map<Pair<String, Int>, Long> {
        val recorded = counts()
        if (recorded.isNotEmpty() || active.isEmpty()) {
            return recorded
        }
        active.forEach { adopting(it) }
        checkpoints.begin(group, active.map { checkpointOf(it.row, 1) })
        // Another configuration may have adopted its own at the same time.
        return counts()
    }

    private suspend fun record(active: Set<Pair<String, Int>>, counts: Map<Pair<String, Int>, Long>) {
        val written = active.filterNot { counts.writes(it) }.map { checkpointOf(it, (counts[it] ?: 0L) + 1) }
        val dropped = counts.filterKeys { it !in active }.map { (row, count) ->
            checkpointOf(row, count + if (isOdd(count)) 1 else 2)
        }
        var moved = written + dropped
        while (moved.isNotEmpty()) {
            checkpoints.saveAll(group, moved)
            // Two configurations that start at once each read the counts before the other saved its own.
            moved = counts().filter { (row, count) -> row !in active && isOdd(count) }
                .map { (row, count) -> checkpointOf(row, count + 1) }
        }
    }

    private suspend fun counts(): Map<Pair<String, Int>, Long> =
        checkpoints.list(group).associate { (it.subscription to it.partition) to it.position }

    private fun Map<Pair<String, Int>, Long>.writes(row: Pair<String, Int>): Boolean = isOdd(get(row))

    private fun isOdd(count: Long?): Boolean = count != null && count % 2 == 1L

    private fun checkpointOf(row: Pair<String, Int>, count: Long): Checkpoint =
        Checkpoint.of(row.first, row.second, count)
}

/**
 * Fills a snapshot table again as a subscription comes to write it that did not until now ([SnapshotWriters]): its
 * type was rolled back and returned, its store was replaced and came back, or a copy became the default store. The
 * subscription goes on from its own checkpoints, so what it passed while it did not write the table a backfill of the
 * table's next generation writes.
 */
internal class SnapshotRefills(
    private val targets: SnapshotTargets,
    private val progress: List<LogProgress>,
    private val writers: SnapshotWriters,
    private val backfills: SnapshotBackfills,
) {
    /**
     * [writer]'s [table] as it is to be filled, in the store: at a new generation when a backfill is needed (or as
     * `backfilled = false` under [SnapshotFill.SUBSCRIPTION] when its subscription has no checkpoint yet and no live
     * member lacks it), else as it stands. While [otherWrites], its other subscription wrote it until now and holds
     * what is before its checkpoints, so a backfill goes on from those, unless it parked an aggregate, whose snapshot
     * only its own retry would have written. [running] names the other live nodes of the context; [lacked] is true when
     * another live member does not advertise [writer].
     */
    suspend fun refilled(
        writer: SnapshotWriter,
        otherWrites: Boolean,
        table: SnapshotTable,
        running: List<String>,
        lacked: Boolean,
        adopting: Boolean = false,
    ): SnapshotTable {
        val rebuilds = targets.stores.getValue(writer.store).rebuilds
        var current = table
        repeat(MAX_CAS_ATTEMPTS) {
            val plan = planOf(writer, otherWrites, current, lacked, adopting) ?: return current
            if (rebuilds.replace(writer.type, current, plan.table)) {
                plan.seed?.let { goOnFrom(it, backfills.nameOf(writer.store, writer.type, plan.table.generation)) }
                tell(writer, plan, running, adopting)
                return plan.table
            }
            // Read before the table: a node of this configuration that started at once filled it before it recorded so.
            val recorded = writers.writes(writer)
            current = checkNotNull(rebuilds.table(writer.type)) {
                "The snapshot table of ${writer.type} in ${writer.store} disappeared as it was to be filled again."
            }
            if (recorded) {
                return current
            }
        }
        throw StorageBusyException(
            "The snapshot table of ${writer.type} in ${writer.store} kept changing for $MAX_CAS_ATTEMPTS attempts to " +
                "fill it again; start the node again.",
        )
    }

    /**
     * What [refilled] writes to the store for [current], or null when [current] needs no change:
     * - a removed table waits for an operator's raised generation; an unfinished backfill already covers every commit;
     * - when [writer]'s subscription has checkpoints or another live member lacks [writer], a new-generation backfill
     *   fills the gap (seeded from [writer.other] when [otherWrites] and nothing is parked);
     * - otherwise, when [current] was marked backfilled, clearing `backfilled` under `SUBSCRIPTION` keeps queries
     *   answering `rebuilding` while [writer]'s subscription reads from the beginning.
     */
    private suspend fun planOf(
        writer: SnapshotWriter,
        otherWrites: Boolean,
        current: SnapshotTable,
        lacked: Boolean,
        adopting: Boolean,
    ): Plan? {
        if (current.removed || (!current.backfilled && current.fill == SnapshotFill.BACKFILL)) {
            return null
        }
        if (adopting && (current.backfilled || current.fill != SnapshotFill.SUBSCRIPTION)) {
            return null
        }
        val started = backfills.started(writer.subscription)
        if (!started && !lacked) {
            return if (current.backfilled) {
                Plan(current.copyWith(backfilled = false, fill = SnapshotFill.SUBSCRIPTION), from = null, seed = null)
            } else {
                null
            }
        }
        val other = writer.other.subscription
        val seed = if (otherWrites) seedOf(other) else null
        val generation = backfills.freeGeneration(writer.store, writer.type, Math.addExact(current.generation, 1))
        // The claim stands, so the snapshots the table holds stay as they are: only the entries are read again.
        val refilled = current.copyWith(generation = generation, backfilled = false, fill = SnapshotFill.BACKFILL)
        return Plan(refilled, from = other.takeIf { seed != null }, seed = seed)
    }

    /**
     * Loads [subscription]'s checkpoints *before* checking the ledger for parked entries: a live node running
     * [subscription] that parks an aggregate and advances its checkpoint in between is then seen in the ledger, so the
     * backfill falls back to the log's beginning instead of seeding past the parked entry.
     */
    private suspend fun seedOf(subscription: String): List<Pair<LogProgress, List<Checkpoint>>>? {
        val loaded = progress.map { group ->
            group to (0 until group.log.partitions).mapNotNull { partition ->
                group.checkpoints.loadCheckpoint(group.checkpointGroup, subscription, partition)
            }
        }
        return if (backfills.holdsParked(subscription)) null else loaded
    }

    /** Stores the pre-loaded checkpoints as [backfill]'s first ones, except where another node began it already. */
    private suspend fun goOnFrom(seed: List<Pair<LogProgress, List<Checkpoint>>>, backfill: String) =
        seed.forEach { (group, checkpoints) ->
            group.checkpoints.begin(
                group.checkpointGroup,
                checkpoints.map { Checkpoint.of(backfill, it.partition, it.position) },
            )
        }

    private fun tell(writer: SnapshotWriter, plan: Plan, running: List<String>, adopting: Boolean) {
        val table = plan.table
        val filler = if (table.fill == SnapshotFill.BACKFILL) {
            "at generation ${table.generation} by ${backfills.nameOf(writer.store, writer.type, table.generation)}"
        } else {
            "by ${writer.subscription}"
        }
        val start = plan.from?.let { "where $it stood" } ?: "the log's beginning"
        val cause = if (adopting) {
            "another live node of the context does not write it"
        } else {
            "the service last ran without the type or with another snapshot store"
        }
        val waits = if (running.isEmpty() || table.fill != SnapshotFill.BACKFILL) {
            ""
        } else {
            " The nodes that run already do not run that backfill in the partitions they own, so the table stays " +
                "rebuilding until each of them restarted or stopped: $running."
        }
        logger.warn {
            "The snapshot table of ${writer.type} in the store ${writer.store} may miss commits: " +
                "${writer.subscription} did not write it until this start, as $cause. It is filled again $filler, " +
                "from $start, and answers rebuilding until that caught up.$waits"
        }
    }

    private class Plan(
        val table: SnapshotTable,
        val from: String?,
        val seed: List<Pair<LogProgress, List<Checkpoint>>>?,
    )

    private companion object {
        /** The maintenance's own: an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
        const val MAX_CAS_ATTEMPTS = 64
    }
}
