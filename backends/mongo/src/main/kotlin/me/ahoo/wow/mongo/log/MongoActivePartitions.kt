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
 * - **Linearizable two-wave coalescing**: concurrent callers asking for the exact same sorted partition set never join
 *   a sweep that has already started reading counters; instead they queue into the next pending wave, which detaches
 *   before its leader begins [compute], so every caller observes commits completed before its call started. If a
 *   wave's leader is cancelled or interrupted, uncancelled followers retry cleanly.
 */
internal class MongoActivePartitions(
    private val inactiveCacheTtl: Duration = DEFAULT_INACTIVE_CACHE_TTL,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    private class Wave {
        val result = CompletableFuture<Map<Int, Long?>>()
    }

    private class KeyQueue {
        var running = false
        var pending: Wave? = null
        var retired = false
    }

    private val knownActive = ConcurrentHashMap<String, MutableSet<Int>>()
    private val recentlyInactive = ConcurrentHashMap<Pair<String, Int>, InactiveCheck>()
    private val queues = ConcurrentHashMap<List<Int>, KeyQueue>()

    /** Invoked right after a caller creates the next pending wave; used by concurrency tests as a deterministic gate. */
    @Volatile
    internal var onWaveQueued: () -> Unit = {}

    /** Invoked right before a follower awaits a pending wave; used by concurrency tests as a deterministic gate. */
    @Volatile
    internal var onFollowerJoined: () -> Unit = {}

    private class InactiveCheck(val counterSequence: Long, val at: TimeMark)

    /** Records that [collectionName] now holds a committed stream in [partition], skipping future `distinct` probes. */
    fun markActive(collectionName: String, partition: Int) {
        knownActive.computeIfAbsent(collectionName) { ConcurrentHashMap.newKeySet() }.add(partition)
        recentlyInactive.remove(collectionName to partition)
    }

    /**
     * Coalesces concurrent [compute] sweeps for [requested] partitions into linearizable waves: callers arriving while
     * a sweep is already running share the next pending wave, which detaches before its own [compute] starts.
     */
    fun coalesce(
        uniquePartitions: List<Int>,
        requested: Collection<Int>,
        compute: () -> Map<Int, Long?>,
    ): Map<Int, Long?> {
        val key = uniquePartitions.sorted()
        while (true) {
            val queue = queues.computeIfAbsent(key) { KeyQueue() }
            var follow: Wave? = null
            var myWave: Wave? = null
            var runNow = false
            synchronized(queue) {
                if (!queue.retired) {
                    if (!queue.running && queue.pending == null) {
                        queue.running = true
                        runNow = true
                    } else if (queue.pending == null) {
                        val wave = Wave()
                        queue.pending = wave
                        myWave = wave
                    } else {
                        follow = queue.pending
                    }
                }
            }
            if (!runNow && myWave == null && follow == null) {
                continue
            }
            if (follow != null) {
                onFollowerJoined()
                val result = awaitWave(follow) ?: continue
                return requested.associateWithTo(LinkedHashMap(uniquePartitions.size)) { result[it] }
            }
            if (myWave != null) {
                onWaveQueued()
                awaitTurn(key, queue, myWave)
            }
            return runWave(key, queue, myWave, compute)
        }
    }

    private fun awaitWave(wave: Wave): Map<Int, Long?>? = try {
        awaitHeads(wave.result)
    } catch (
        @Suppress("TooGenericExceptionCaught")
        failure: Throwable,
    ) {
        if (isLeaderCancellation(failure) && !Thread.currentThread().isInterrupted) {
            null
        } else {
            throw failure
        }
    }

    private fun awaitTurn(key: List<Int>, queue: KeyQueue, wave: Wave) {
        synchronized(queue) {
            try {
                while (queue.running) {
                    (queue as Object).wait()
                }
                // Detach this wave before compute() starts so later callers enter a fresh wave.
                queue.running = true
                queue.pending = null
            } catch (interrupted: InterruptedException) {
                if (queue.pending === wave) {
                    queue.pending = null
                }
                if (!queue.running && queue.pending == null) {
                    queue.retired = true
                    queues.remove(key, queue)
                }
                wave.result.completeExceptionally(interrupted)
                Thread.currentThread().interrupt()
                throw interrupted
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun runWave(
        key: List<Int>,
        queue: KeyQueue,
        wave: Wave?,
        compute: () -> Map<Int, Long?>,
    ): Map<Int, Long?> = try {
        val computed = compute()
        wave?.result?.complete(computed)
        computed
    } catch (failure: Throwable) {
        wave?.result?.completeExceptionally(failure)
        throw failure
    } finally {
        synchronized(queue) {
            queue.running = false
            if (queue.pending == null) {
                queue.retired = true
                queues.remove(key, queue)
            } else {
                (queue as Object).notifyAll()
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
