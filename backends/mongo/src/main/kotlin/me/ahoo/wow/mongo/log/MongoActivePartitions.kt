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

import com.mongodb.MongoInterruptedException
import com.mongodb.client.model.Filters
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import org.bson.Document
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Partition counter snapshot read by [MongoTailReads.headsOf]: the reserved [sequence] and the aggregate collection
 * names currently listed in any open 256-sequence block (`blocks[].collections`).
 */
internal class CounterHead(val sequence: Long?, val openBlockCollections: Set<String>) {
    companion object {
        fun of(counter: Document): CounterHead {
            val blocks = counter.getList(MongoSequencer.BLOCKS, Document::class.java)
            val openCollections = if (blocks.isNullOrEmpty()) {
                emptySet()
            } else {
                HashSet<String>().also { names ->
                    for (block in blocks) {
                        block.getList(MongoSequencer.COLLECTIONS, String::class.java)?.let(names::addAll)
                    }
                }
            }
            return CounterHead(counter.getLong(MongoEventLog.SEQUENCE), openCollections)
        }
    }
}

/**
 * Tracks active and recently-empty `(collection, partition)` pairs for [MongoTailReads.headsOf] and coalesces
 * concurrent head sweeps for identical partition sets.
 *
 * - **Permanent active cache**: because an event log is append-only, once a `(collection, partition)` holds a committed
 *   stream (`version >= 1`, discovered by `distinct` or recorded via [markActive] on local append), it never becomes
 *   inactive and never needs another `ReadConcern.MAJORITY` `distinct("partition")` probe.
 * - **Linearizable inactive cache**: an empty `(collection, partition)` result is cached for at most [inactiveCacheTtl]
 *   ONLY while the partition counter's `sequence` is unchanged AND the collection is not listed in any open block of
 *   that counter (`blocks[].collections`). If another node commits into a pre-reserved block, its collection is listed
 *   in `blocks`, so `distinct` is never skipped and `head()`/`heads()` stay linearizable.
 * - **Cancellation-safe single-flight**: concurrent callers asking for the exact same sorted partition set share one
 *   sweep; if the leader is cancelled or interrupted, uncancelled waiters retry instead of inheriting the failure.
 */
internal class MongoActivePartitions(
    private val inactiveCacheTtl: Duration = DEFAULT_INACTIVE_CACHE_TTL,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    private val knownActive = ConcurrentHashMap<String, MutableSet<Int>>()
    private val recentlyInactive = ConcurrentHashMap<Pair<String, Int>, InactiveCheck>()
    private val inFlightHeads = ConcurrentHashMap<List<Int>, CompletableFuture<Map<Int, Long?>>>()

    private class InactiveCheck(val counterSequence: Long, val at: TimeMark)

    /** Records that [collectionName] now holds a committed stream in [partition], skipping future `distinct` probes. */
    fun markActive(collectionName: String, partition: Int) {
        knownActive.computeIfAbsent(collectionName) { ConcurrentHashMap.newKeySet() }.add(partition)
        recentlyInactive.remove(collectionName to partition)
    }

    /** Coalesces concurrent [compute] sweeps for [requested] partitions, surviving leader interruption/cancellation. */
    fun coalesce(
        uniquePartitions: List<Int>,
        requested: Collection<Int>,
        compute: () -> Map<Int, Long?>,
    ): Map<Int, Long?> {
        val key = uniquePartitions.sorted()
        while (true) {
            val existing = inFlightHeads[key]
            if (existing != null) {
                @Suppress("TooGenericExceptionCaught")
                val result = try {
                    awaitHeads(existing)
                } catch (failure: Throwable) {
                    if (isLeaderCancellation(failure) && !Thread.currentThread().isInterrupted) {
                        continue
                    }
                    throw failure
                }
                return requested.associateWithTo(LinkedHashMap<Int, Long?>(uniquePartitions.size)) { result[it] }
            }
            val flight = CompletableFuture<Map<Int, Long?>>()
            if (inFlightHeads.putIfAbsent(key, flight) != null) {
                continue
            }
            @Suppress("TooGenericExceptionCaught")
            return try {
                val computed = compute()
                inFlightHeads.remove(key, flight)
                flight.complete(computed)
                computed
            } catch (failure: Throwable) {
                inFlightHeads.remove(key, flight)
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightHeads.remove(key, flight)
            }
        }
    }

    /** Returns each collection in [known] paired with its active partitions among [nonEmpty]. */
    fun activeByCollection(
        known: List<AggregateCollection>,
        nonEmpty: Map<Int, CounterHead>,
    ): List<Pair<AggregateCollection, List<Int>>> = buildList {
        for (collection in known) {
            val resolved = activePartitionsFor(collection, nonEmpty)
            if (resolved.isNotEmpty()) {
                add(collection to resolved)
            }
        }
    }

    private fun activePartitionsFor(
        collection: AggregateCollection,
        nonEmpty: Map<Int, CounterHead>,
    ): List<Int> {
        val activeSet = knownActive[collection.name]
        val resolved = ArrayList<Int>()
        val toQuery = ArrayList<Int>()
        for ((partition, counter) in nonEmpty) {
            if (activeSet != null && partition in activeSet) {
                resolved += partition
            } else if (!isRecentlyInactive(collection.name, partition, counter)) {
                toQuery += partition
            }
        }
        if (toQuery.isEmpty()) {
            return resolved
        }
        val found = queryActivePartitions(collection, toQuery)
        if (found.isNotEmpty()) {
            val set = knownActive.computeIfAbsent(collection.name) { ConcurrentHashMap.newKeySet() }
            found.forEach { partition ->
                set.add(partition)
                recentlyInactive.remove(collection.name to partition)
                resolved += partition
            }
        }
        recordInactiveChecks(collection.name, toQuery, found, nonEmpty)
        return resolved
    }

    private fun recordInactiveChecks(
        collectionName: String,
        queried: List<Int>,
        found: Set<Int>,
        nonEmpty: Map<Int, CounterHead>,
    ) {
        val now = time.markNow()
        for (partition in queried) {
            if (partition in found) continue
            val counter = nonEmpty.getValue(partition)
            val seq = counter.sequence
            if (seq != null && inactiveCacheTtl.isPositive() && collectionName !in counter.openBlockCollections) {
                recentlyInactive[collectionName to partition] = InactiveCheck(seq, now)
            } else {
                recentlyInactive.remove(collectionName to partition)
            }
        }
    }

    private fun isRecentlyInactive(collectionName: String, partition: Int, counter: CounterHead): Boolean {
        val counterSequence = counter.sequence
        if (counterSequence == null || !inactiveCacheTtl.isPositive() || collectionName in counter.openBlockCollections) {
            return false
        }
        val key = collectionName to partition
        val cached = recentlyInactive[key] ?: return false
        if (cached.counterSequence != counterSequence || cached.at.elapsedNow() >= inactiveCacheTtl) {
            recentlyInactive.remove(key, cached)
            return false
        }
        return true
    }

    private fun queryActivePartitions(collection: AggregateCollection, toQuery: List<Int>): Set<Int> {
        val partitionFilter = if (toQuery.size == 1) {
            Filters.eq(PARTITION, toQuery.single())
        } else {
            Filters.`in`(PARTITION, toQuery)
        }
        val filter = Filters.and(partitionFilter, Filters.gte(VERSION, 1))
        val target = toQuery.toHashSet()
        return collection.committed.distinct(PARTITION, filter, Int::class.javaObjectType)
            .filterTo(LinkedHashSet()) { it in target }
    }

    private fun awaitHeads(flight: CompletableFuture<Map<Int, Long?>>): Map<Int, Long?> = try {
        flight.get()
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }

    private fun isLeaderCancellation(failure: Throwable): Boolean =
        failure is CancellationException ||
            failure is InterruptedException ||
            failure is MongoInterruptedException ||
            failure.cause?.let(::isLeaderCancellation) == true
}
