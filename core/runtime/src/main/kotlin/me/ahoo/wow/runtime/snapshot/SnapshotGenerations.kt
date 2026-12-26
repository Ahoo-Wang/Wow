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
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import java.util.concurrent.ConcurrentHashMap

/**
 * The generations of a context's snapshot tables ([SnapshotTable.generation]), as [SnapshotMaintenance] claims them:
 * a table whose configured generation ([SnapshotTargets.generationOf], `wow.aggregates.[<context>.<aggregate>]
 * .snapshot.generation`, or `.query.snapshot.generation` for a copy) is above its record's is renewed via
 * [SnapshotRebuildStore.prepare] and [SnapshotRebuildStore.replace] with [SnapshotTable.renewed], so filled again from
 * the log's beginning by a backfill of that generation, or of the first one above it whose backfill never ran; one
 * below leaves the record's, as a sink's lowered generation does. What it tells, it tells once a node: a renewal, a
 * generation below the record's, and a table found removed, with the step that fills it again. A record above a key at
 * its default is no more than information: Wow raises a generation itself ([SnapshotRefills]).
 *
 * It keeps the round in which this node first saw each table's generation ([seen]): a table's backfill is checked only
 * against heads read in a later round ([checkable]). A node not yet restarted when another renewed the table passed
 * the type's entries over until its next round, so heads read before then may come before entries no backfill wrote;
 * with the nodes on one maintenance interval, every node has seen the generation by the round after, unless a round
 * of its runs long: the in-place rebuild of a raised state revision runs inside the round, up to
 * [SnapshotOptions.rebuildMaxPages] pages of [SnapshotOptions.rebuildPageSize] rewrites for each table it rebuilds, and
 * the node reads the record again only at its next round. An entry it passes over after the heads stays out of the
 * table until its aggregate's next event: Operate › Rebuild and Replay asks that a generation be raised while no
 * revision is rebuilt in place.
 */
internal class SnapshotGenerations(
    private val targets: SnapshotTargets,
    /** The first generation of a store's table, from the given one on, whose backfill never ran. */
    private val free: suspend (String, AggregateType, Int) -> Int = { _, _, from -> from },
) {
    private val told: MutableSet<Any> = ConcurrentHashMap.newKeySet()

    /** The generation of each table this node last saw, and the round in which it first saw it, by store and type. */
    private val sightings = ConcurrentHashMap<Pair<String, AggregateType>, Sighting>()

    /** Keeps [round] as the one in which this node first saw [table]'s generation, unless it saw that one before. */
    fun seen(store: String, type: AggregateType, table: SnapshotTable, round: Long) {
        sightings.compute(store to type) { _, sighting ->
            sighting?.takeIf { it.generation == table.generation } ?: Sighting(table.generation, round)
        }
    }

    /** Whether [type]'s table in [store] may be checked against heads read in [headsRound]: a round after its sight. */
    fun checkable(store: String, type: AggregateType, headsRound: Long): Boolean =
        sightings[store to type]?.let { headsRound > it.round } ?: false

    /** [table], [type]'s record in [store] after its claim, renewed when its configured generation is above it. */
    suspend fun claimed(
        store: String,
        type: AggregateType,
        rebuilds: SnapshotRebuildStore,
        table: SnapshotTable,
    ): SnapshotTable {
        val configured = targets.generationOf(store, type)
        if (configured < table.generation) {
            tell(Lowered(store, type, configured, table.generation), if (configured == 1) Level.INFO else Level.WARN) {
                "${keyOf(store, type)} is $configured on this node, below the generation ${table.generation} of the " +
                    "snapshot table of $type in the store $store: the record's stands. Wow raises a generation itself " +
                    "to fill a table again. During a rolling restart that raised the key, this node says so until it " +
                    "restarts with the raised key; a key lowered changes nothing, so only raise it."
            }
        }
        if (configured <= table.generation) {
            return table
        }
        rebuilds.prepare(type)
        val generation = free(store, type, configured)
        var current: SnapshotTable? = table
        repeat(MAX_CAS_ATTEMPTS) {
            val existing = current ?: return table
            if (existing.generation >= configured) {
                return existing
            }
            val renewed = existing.renewed(generation)
            if (rebuilds.replace(type, existing, renewed)) {
                val passed = if (generation == configured) "" else ", $configured having been filled before"
                tell(Renewed(store, type, generation)) {
                    "The snapshot table of $type in the store $store is at generation $generation " +
                        "(${keyOf(store, type)})$passed: it is filled again from the log's beginning by a backfill of " +
                        "that generation, and answers rebuilding until it caught up."
                }
                return renewed
            }
            current = rebuilds.table(type)
        }
        return current ?: table
    }

    /** Tells once a node that [type]'s [table] in [store] was removed under its record, and what fills it again. */
    fun removed(store: String, type: AggregateType, table: SnapshotTable) {
        tell(Removed(store, type, table.generation), Level.ERROR) {
            "The snapshot table of $type in the store $store was removed under its record: its structure is missing, " +
                "so it holds nothing the log committed before. Its queries are refused " +
                "(wow.query.dataset-unavailable), its loads read the log, and nothing is written to it. Raise " +
                "${keyOf(store, type)} above ${table.generation} and restart the nodes: the table is filled again " +
                "from the log's beginning."
        }
    }

    /** The key of [type]'s table generation in [store]: its copy's when [store] is its copy, else its own. */
    private fun keyOf(store: String, type: AggregateType): String =
        "wow.aggregates.[$type]." + if (targets.placementOf(type).isCopy(store)) QUERY_KEY else OWN_KEY

    private fun tell(key: Any, level: Level = Level.WARN, message: () -> String) {
        if (!told.add(key)) return
        when (level) {
            Level.INFO -> logger.info(message)
            Level.WARN -> logger.warn(message)
            Level.ERROR -> logger.error(message)
        }
    }

    private enum class Level { INFO, WARN, ERROR }

    private data class Sighting(val generation: Int, val round: Long)

    private data class Lowered(val store: String, val type: AggregateType, val configured: Int, val recorded: Int)

    private data class Renewed(val store: String, val type: AggregateType, val generation: Int)

    private data class Removed(val store: String, val type: AggregateType, val generation: Int)

    private companion object {
        /** The maintenance's own: an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
        const val OWN_KEY = "snapshot.generation"
        const val QUERY_KEY = "query.snapshot.generation"
        const val MAX_CAS_ATTEMPTS = 64
    }
}
