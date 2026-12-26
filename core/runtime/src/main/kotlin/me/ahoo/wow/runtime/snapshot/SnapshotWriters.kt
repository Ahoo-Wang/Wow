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

    private companion object {
        const val DEFAULT_ROW = 0
        const val OWN_ROW = 1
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
     * A service that recorded nothing yet adopts its tables as they are.
     */
    suspend fun settle(
        active: List<SnapshotWriter>,
        refill: suspend (writer: SnapshotWriter, otherWrites: Boolean) -> Unit = { _, _ -> },
    ) {
        val counts = adopted(active)
        active.filterNot { counts.writes(it.row) }.forEach { refill(it, counts.writes(it.other.row)) }
        record(active.mapTo(HashSet()) { it.row }, counts)
    }

    /** Whether [writer] is recorded as writing its table now. */
    suspend fun writes(writer: SnapshotWriter): Boolean {
        val (subscription, partition) = writer.row
        return isOdd(checkpoints.loadCheckpoint(group, subscription, partition)?.position)
    }

    /** The counts recorded, those of [active] stored first when there are none. */
    private suspend fun adopted(active: List<SnapshotWriter>): Map<Pair<String, Int>, Long> {
        val recorded = counts()
        if (recorded.isNotEmpty() || active.isEmpty()) {
            return recorded
        }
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
     * [writer]'s [table] as it is to be filled, in the store: at a new generation when it [misses] entries, else as it
     * stands. While [otherWrites], its other subscription wrote it until now and holds what is before its checkpoints,
     * so the backfill goes on from those, unless it parked an aggregate, whose snapshot only its own retry would have
     * written. [running] names the other live nodes of the context.
     */
    suspend fun refilled(
        writer: SnapshotWriter,
        otherWrites: Boolean,
        table: SnapshotTable,
        running: List<String>,
    ): SnapshotTable {
        val rebuilds = targets.stores.getValue(writer.store).rebuilds
        var current = table
        repeat(MAX_CAS_ATTEMPTS) {
            if (!misses(writer, current)) {
                return current
            }
            val generation = backfills.freeGeneration(writer.store, writer.type, Math.addExact(current.generation, 1))
            // The claim stands, so the snapshots the table holds stay as they are: only the entries are read again.
            val refilled = current.copyWith(generation = generation, backfilled = false, fill = SnapshotFill.BACKFILL)
            if (rebuilds.replace(writer.type, current, refilled)) {
                val from = writer.other.subscription.takeIf { otherWrites && !backfills.holdsParked(it) }
                from?.let { goOnFrom(it, backfills.nameOf(writer.store, writer.type, generation)) }
                tell(writer, refilled, from, running)
                return refilled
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
     * Whether [table] may miss entries [writer] passed. Not one a backfill still fills, which reads on from where it
     * stood; nor one whose subscription has no checkpoint, so reads the log from its beginning; nor a removed one,
     * which an operator has filled again by raising its generation.
     */
    private suspend fun misses(writer: SnapshotWriter, table: SnapshotTable): Boolean =
        !table.removed &&
            (table.backfilled || table.fill != SnapshotFill.BACKFILL) &&
            backfills.started(writer.subscription)

    /** Stores the checkpoints of [subscription] as [backfill]'s first ones, but where another node began it already. */
    private suspend fun goOnFrom(subscription: String, backfill: String) = progress.forEach { group ->
        val reached = (0 until group.log.partitions).mapNotNull { partition ->
            group.checkpoints.loadCheckpoint(group.checkpointGroup, subscription, partition)
                ?.let { Checkpoint.of(backfill, partition, it.position) }
        }
        group.checkpoints.begin(group.checkpointGroup, reached)
    }

    private fun tell(writer: SnapshotWriter, table: SnapshotTable, from: String?, running: List<String>) {
        val backfill = backfills.nameOf(writer.store, writer.type, table.generation)
        val start = from?.let { "where $it stood" } ?: "the log's beginning"
        val waits = if (running.isEmpty()) {
            ""
        } else {
            " The nodes that run already do not run that backfill in the partitions they own, so the table stays " +
                "rebuilding until each of them restarted or stopped: $running."
        }
        logger.warn {
            "The snapshot table of ${writer.type} in the store ${writer.store} may miss commits: " +
                "${writer.subscription} did not write it until this start, as the service last ran without the type " +
                "or with another snapshot store. It is filled again at generation ${table.generation} by $backfill, " +
                "from $start, and answers rebuilding until that caught up.$waits"
        }
    }

    private companion object {
        /** The maintenance's own: an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
        const val MAX_CAS_ATTEMPTS = 64
    }
}
