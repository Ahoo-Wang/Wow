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

package me.ahoo.wow.mongo.log

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CONTEXT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.lastPositionId
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.Document
import org.bson.conversions.Bson
import java.util.concurrent.ConcurrentHashMap

/**
 * Counter-first, bounded `_id`-indexed head reads for [MongoEventLog.head] and [MongoEventLog.heads] (#9550, #9591,
 * #10715):
 *
 * 1. Reads the partition counters first (`_id`, `sequence`) and refuses any partition without its counter. Partitions
 *    with `sequence <= 0` have head `null` immediately without touching the registry or any log collection.
 * 2. Reads the context's committed registry once to discover collections registered by another node.
 * 3. **Tail-window scan** ([probeTailWindows]): for each known collection, sends one shard-targeted (`partition`),
 *    `_id`-hinted `find` per chunk of at most [WINDOW_CHUNK] unresolved partitions, scanning each partition's trailing
 *    window `(lowerExclusive, reserved]` (at most [MongoEventLog.BLOCK] + 1 sequences wide, narrowed further by the
 *    last observed head of each partition so repeated sweeps on an idle open-block partition without trailing
 *    placeholders examine only the latest head slot; a single-partition chunk uses a descending `_id` `limit(1)` scan
 *    so `head(p)` stops at the first committed stream). Every collection is still read on every call until all
 *    partitions hit their exact reserved ceiling, preserving full linearizability and immediate visibility of open
 *    256-sequence blocks with zero `distinct`, zero `aggregate` / `$unionWith`, zero `SORT`, and zero `getMore`.
 * 4. **Below-window fallback** ([probeFallback]): only for partitions left unresolved after step 3 (a trailing sealed,
 *    closed, or uncommitted block holding no committed stream, or a corrupted counter missing `sequence`), runs a
 *    covered `DISTINCT_SCAN` on `version_key` (`version >= 1`) to skip empty collections and then shard-targeted,
 *    `_id`-hinted descending `find`s with `limit(1)` over `[0, firstPassLower]` (or `[0, MAX_SEQUENCE]`), advancing
 *    each partition's lower bound as higher sequences are discovered.
 */
internal class MongoLogHeads(
    private val committedCounters: MongoCollection<Document>,
    private val collections: MongoLogCollections,
    private val committedRegistry: MongoCollection<Document>,
    private val context: String,
) {
    /**
     * Last observed committed head per partition: used only to narrow step 3's lower bound (`>= previous`) while
     * still verifying it in MongoDB. If a document is absent at or above that bound, step 4 falls back below it, so
     * this map never serves a stale answer. Bounded by the context's partition count (at most 4,096 entries).
     */
    private val lastHeads = ConcurrentHashMap<Int, Long>()

    /** The head of [partition], delegated to [headsOf] so single- and multi-partition reads share the same path. */
    fun headOf(partition: Int): Long? = headsOf(listOf(partition))[partition]

    /** The highest committed sequence in each of [partitions], or `null` when a partition holds no committed stream. */
    fun headsOf(partitions: Collection<Int>): Map<Int, Long?> {
        val uniquePartitions = partitions.distinct()
        if (uniquePartitions.isEmpty()) {
            return emptyMap()
        }
        val counters = readCounters(uniquePartitions)
        val missing = uniquePartitions.filter { it !in counters }
        check(missing.isEmpty()) { "The log of $context has no counter of partition ${missing.min()}." }

        val heads = partitions.associateWithTo(LinkedHashMap<Int, Long?>()) { null }
        val nonEmpty = LinkedHashMap<Int, Long?>()
        for (partition in uniquePartitions) {
            val reserved = counters[partition]
            if (reserved == null || reserved > 0L) {
                nonEmpty[partition] = reserved
            }
        }
        if (nonEmpty.isEmpty()) {
            return heads
        }
        val known = knownCollections()
        if (known.isEmpty()) {
            return heads
        }

        val previousHeads = HashMap<Int, Long>(nonEmpty.size)
        val firstPassLower = HashMap<Int, Long>(nonEmpty.size)
        for ((partition, reserved) in nonEmpty) {
            if (reserved == null) continue
            val windowFloor = (reserved - MongoEventLog.BLOCK).coerceAtLeast(0L)
            val previous = lastHeads[partition]?.takeIf { it in 1L..reserved }
            if (previous != null) {
                previousHeads[partition] = previous
            }
            // Start at `previous - 1` (inclusive of `previous`) when above `windowFloor` so an idle partition verifies
            // its known head in a single index lookup instead of re-reading up to 256 earlier streams.
            firstPassLower[partition] = maxOf(windowFloor, (previous ?: 0L) - 1L).coerceAtLeast(0L)
        }

        probeTailWindows(known, nonEmpty, firstPassLower, heads)
        probeFallback(known, nonEmpty, firstPassLower, heads)
        rememberHeads(nonEmpty.keys, previousHeads, heads)
        return heads
    }

    /** Reads `_id` and `sequence` for [uniquePartitions] from the committed counters collection. */
    private fun readCounters(uniquePartitions: List<Int>): Map<Int, Long?> {
        val filter = if (uniquePartitions.size == 1) {
            Filters.eq(ID, uniquePartitions.single())
        } else {
            Filters.`in`(ID, uniquePartitions)
        }
        val counters = HashMap<Int, Long?>(uniquePartitions.size)
        for (document in committedCounters.find(filter).projection(COUNTER_HEAD_PROJECTION)) {
            counters[document.getInteger(ID)] = document.getLong(SEQUENCE)
        }
        return counters
    }

    /**
     * Returns this log's known aggregate collections after checking the committed registry for any collection another
     * node registered since the last read, re-reading the registry once when an unknown collection appears. A cold log
     * populates its registry once directly from [committedRegistry] instead of reading the registry twice.
     */
    private fun knownCollections(): List<AggregateCollection> {
        val known = collections.knownOrNull()
        if (known == null) {
            collections.register(committedRegistry)
            return collections.known()
        }
        val names = known.mapTo(HashSet()) { it.name }
        var unknown = false
        for (document in committedRegistry.find(Filters.eq(CONTEXT, context)).projection(ID_ONLY)) {
            val id = document.getString(ID)
            if (id != null && id !in names) {
                unknown = true
                break
            }
        }
        if (!unknown) {
            return known
        }
        val found = collections.register(committedRegistry).mapTo(HashSet()) { it.name } - names
        if (found.isEmpty()) {
            return known
        }
        logger.info { "The log of $context found the collections $found, registered by another node; it reads them now." }
        return collections.known()
    }

    /**
     * Step 3: scans each collection's bounded tail window for all unresolved partitions with a known `reserved > 0`,
     * issuing one `_id`-hinted, shard-targeted `find` per chunk of at most [WINDOW_CHUNK] partitions.
     */
    private fun probeTailWindows(
        known: List<AggregateCollection>,
        nonEmpty: Map<Int, Long?>,
        firstPassLower: Map<Int, Long>,
        heads: MutableMap<Int, Long?>,
    ) {
        for (collection in known) {
            val windows = buildTailWindows(nonEmpty, firstPassLower, heads)
            if (windows.isEmpty()) {
                return
            }
            for (chunk in windows.chunked(WINDOW_CHUNK)) {
                if (chunk.size == 1) {
                    probeSingleWindow(collection, chunk.single(), heads)
                } else {
                    probeWindowChunk(collection, chunk, heads)
                }
            }
        }
    }

    private fun probeSingleWindow(
        collection: AggregateCollection,
        window: PartitionWindow,
        heads: MutableMap<Int, Long?>,
    ) {
        val found = collection.committed.find(window.filter())
            .sort(Sorts.descending(ID))
            .limit(1)
            .projection(SEQUENCE_ONLY)
            .hint(ID_HINT)
            .first()
        if (found != null) {
            val sequence = found.getLong(SEQUENCE)
            heads[window.partition] = maxOf(heads[window.partition] ?: sequence, sequence)
        }
    }

    private fun probeWindowChunk(
        collection: AggregateCollection,
        chunk: List<PartitionWindow>,
        heads: MutableMap<Int, Long?>,
    ) {
        val cursor = collection.committed.find(Filters.or(chunk.map { it.filter() }))
            .projection(PARTITION_AND_SEQUENCE)
            .hint(ID_HINT)
            .batchSize(chunk.size * WINDOW_BATCH_PER_PARTITION)
        for (document in cursor) {
            val partition = document.getInteger(PARTITION)
            val sequence = document.getLong(SEQUENCE)
            heads[partition] = maxOf(heads[partition] ?: sequence, sequence)
        }
    }

    private fun buildTailWindows(
        nonEmpty: Map<Int, Long?>,
        firstPassLower: Map<Int, Long>,
        heads: Map<Int, Long?>,
    ): List<PartitionWindow> = buildList(nonEmpty.size) {
        for ((partition, reserved) in nonEmpty) {
            if (reserved == null) continue
            val current = heads[partition]
            if (current != null && current >= reserved) continue
            val lower = maxOf(firstPassLower.getValue(partition), current ?: 0L).takeIf { it > 0L }
            add(PartitionWindow(partition, lower, reserved))
        }
    }

    /**
     * Step 4: fallback below [firstPassLower] for partitions whose tail window held no committed stream, and full-range
     * fallback for counters missing `sequence`.
     */
    private fun probeFallback(
        known: List<AggregateCollection>,
        nonEmpty: Map<Int, Long?>,
        firstPassLower: Map<Int, Long>,
        heads: MutableMap<Int, Long?>,
    ) {
        val fallback = fallbackTargets(nonEmpty, firstPassLower, heads)
        if (fallback.isEmpty()) {
            return
        }
        val activeByCollection = activePartitionsByCollection(known, fallback.keys)
        for ((collection, activePartitions) in activeByCollection) {
            probeFallbackCollection(collection, activePartitions, fallback, heads)
        }
    }

    private fun fallbackTargets(
        nonEmpty: Map<Int, Long?>,
        firstPassLower: Map<Int, Long>,
        heads: Map<Int, Long?>,
    ): Map<Int, Long?> = buildMap {
        for ((partition, reserved) in nonEmpty) {
            if (heads[partition] != null) continue
            if (reserved == null) {
                put(partition, null)
            } else {
                val lower = firstPassLower.getValue(partition)
                if (lower > 0L) {
                    put(partition, lower)
                }
            }
        }
    }

    private fun probeFallbackCollection(
        collection: AggregateCollection,
        activePartitions: List<Int>,
        fallback: Map<Int, Long?>,
        heads: MutableMap<Int, Long?>,
    ) {
        for (partition in activePartitions) {
            val upper = fallback[partition]
            val current = heads[partition]
            if (upper != null && current != null && current >= upper) continue
            val target = PartitionWindow(partition, current?.takeIf { it > 0L }, upper)
            val found = collection.committed.find(target.filter())
                .sort(Sorts.descending(ID))
                .limit(1)
                .projection(SEQUENCE_ONLY)
                .hint(ID_HINT)
                .first()
            if (found != null) {
                val sequence = found.getLong(SEQUENCE)
                heads[partition] = maxOf(heads[partition] ?: sequence, sequence)
            }
        }
    }

    /**
     * For each collection in [known], returns the subset of [candidates] holding at least one committed stream
     * (`version >= 1`, answered as a covered `DISTINCT_SCAN` on `version_key` with zero documents examined).
     */
    private fun activePartitionsByCollection(
        known: List<AggregateCollection>,
        candidates: Set<Int>,
    ): List<Pair<AggregateCollection, List<Int>>> {
        val partitionFilter = if (candidates.size == 1) {
            Filters.eq(PARTITION, candidates.single())
        } else {
            Filters.`in`(PARTITION, candidates)
        }
        val filter = Filters.and(partitionFilter, Filters.gte(VERSION, 1))
        return buildList {
            for (collection in known) {
                val active = collection.committed.distinct(PARTITION, filter, Int::class.javaObjectType)
                    .filterTo(ArrayList()) { it in candidates }
                if (active.isNotEmpty()) {
                    add(collection to active)
                }
            }
        }
    }

    private fun rememberHeads(
        partitions: Set<Int>,
        previousHeads: Map<Int, Long>,
        heads: Map<Int, Long?>,
    ) {
        for (partition in partitions) {
            val head = heads[partition]
            val previous = previousHeads[partition]
            when {
                head == null -> if (previous != null) lastHeads.remove(partition, previous)
                previous != null && head < previous -> lastHeads.replace(partition, previous, head)
                else -> lastHeads.merge(partition, head, ::maxOf)
            }
        }
    }

    private companion object {
        /** Maximum partitions per `$or` window `find`, keeping query size bounded even on 4,096-partition logs. */
        const val WINDOW_CHUNK = 64

        /** Maximum documents a single partition's `(lowerExclusive, reserved]` window can hold (`BLOCK + 1`). */
        const val WINDOW_BATCH_PER_PARTITION = MongoEventLog.BLOCK.toInt() + 1
    }
}

/** A partition's `_id` sequence window for [MongoLogHeads.headsOf]: `(lowerExclusive, upperInclusive]`. */
private data class PartitionWindow(
    val partition: Int,
    val lowerExclusive: Long?,
    val upperInclusive: Long?,
) {
    fun filter(): Bson {
        val lower = if (lowerExclusive == null) {
            Filters.gte(ID, positionId(partition, 0))
        } else {
            Filters.gt(ID, positionId(partition, lowerExclusive))
        }
        val upper = Filters.lte(
            ID,
            if (upperInclusive == null) lastPositionId(partition) else positionId(partition, upperInclusive),
        )
        return Filters.and(Filters.eq(PARTITION, partition), lower, upper, Filters.exists(VERSION))
    }
}

// The log's category, which the head's line on a collection another node registered keeps.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)

/** Counter fields needed by [MongoLogHeads.headsOf]: partition `_id` and reserved `sequence`. */
private val COUNTER_HEAD_PROJECTION: Bson = Projections.include(ID, SEQUENCE)

/** `_id` alone: which registry records there are, or whether anything lies in a range of positions. */
internal val ID_ONLY: Bson = Projections.include(ID)

/** Single-partition head probe projection: `sequence` alone without `_id` or payload fields. */
private val SEQUENCE_ONLY: Bson = Projections.fields(Projections.include(SEQUENCE), Projections.excludeId())

/** Per-collection multi-partition head probe projection: `partition` and `sequence` without `_id`. */
private val PARTITION_AND_SEQUENCE: Bson =
    Projections.fields(Projections.include(PARTITION, SEQUENCE), Projections.excludeId())

/** Explicit `_id` index hint of the reads by position: never `version_key` (+ a blocking `SORT`) or `request_key`. */
internal val ID_HINT: Bson = Document(ID, 1)
