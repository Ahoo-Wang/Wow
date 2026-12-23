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

import com.mongodb.MongoClientSettings
import com.mongodb.MongoInterruptedException
import com.mongodb.MongoNamespace
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.DistinctIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.lastPositionId
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * Unit tests for counter-first [MongoTailReads.headsOf] and [MongoTailReads.headOf] (#9550, #9591): verifies
 * empty-partition skipping, missing-counter refusal, unknown-collection discovery, covered `distinct` active-partition
 * pruning, Step A exact reserved-ID shard-targeted batch probing with immediate ceiling short-circuit, Step B
 * single-partition shard-targeted `_id`-hinted tail-window and fallback probing, missing-sequence counter handling,
 * and zero `$unionWith` / `aggregate` calls on both replica sets and mongos.
 */
class MongoTailReadsHeadsTest {
    private val context = "wms"

    @Test
    fun `empty partition list returns empty map without querying counters`() {
        val harness = Harness(count = 2)
        harness.reads.headsOf(emptyList()).assert().isEmpty()
        harness.counterFinds.assert().isEmpty()
        harness.registryFinds.assert().isZero()
    }

    @Test
    fun `all empty partitions return null without querying registry or log collections`() {
        val harness = Harness(count = 3)
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 0L),
            Document(ID, 1).append(SEQUENCE, 0L),
        )
        harness.reads.headsOf(listOf(1, 0, 1)).assert().isEqualTo(mapOf(1 to null, 0 to null))
        harness.counterFinds.assert().hasSize(1)
        harness.registryFinds.assert().isZero()
        harness.distinctCalls.assert().isEmpty()
        harness.collectionFinds.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()
    }

    @Test
    fun `missing counter throws naming the lowest missing partition`() {
        val harness = Harness(count = 1)
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 0L))
        assertThrownBy<IllegalStateException> { harness.reads.headsOf(listOf(3, 0, 1)) }
            .hasMessage("The log of $context has no counter of partition 1.")
    }

    @Test
    fun `non-empty partitions with no known collections or no active partitions return null`() {
        val emptyKnown = Harness(count = 0)
        emptyKnown.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        emptyKnown.registryResponses.add(emptyList())
        emptyKnown.reads.headsOf(listOf(0)).assert().isEqualTo(mapOf(0 to null))
        emptyKnown.registryFinds.assert().isEqualTo(1)

        val noActive = Harness(count = 2)
        noActive.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 256L))
        noActive.registryResponses += listOf(Document(ID, noActive.names[0]))
        noActive.reads.headsOf(listOf(0)).assert().isEqualTo(mapOf(0 to null))
        noActive.distinctCalls.assert().containsExactly(noActive.names[0], noActive.names[1])
        noActive.collectionFinds.assert().isEmpty()
        noActive.collectionAggregates.assert().isEmpty()
    }

    @Test
    fun `discovers unknown collection registered by another node and handles no-op register`() {
        // Case 1: registry lists a new collection that register() adds -> newly registered collection is queried.
        val discovered = Harness(count = 2, initiallyKnown = 1)
        discovered.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        discovered.registryResponses += listOf(
            Document(ID, discovered.names[0]),
            Document(ID, discovered.names[1]),
        )
        discovered.distinctResponses[discovered.names[1]] = mutableListOf(listOf(0))
        discovered.collectionFindResponses[discovered.names[1]] = mutableListOf(
            emptyList(),
            listOf(Document(SEQUENCE, 7L)),
        )

        discovered.reads.headOf(0).assert().isEqualTo(7L)
        discovered.registerCalls.assert().isEqualTo(1)

        // Case 2: registry lists an unknown id (or null id) that register() does not return -> falls back to known.
        val stale = Harness(count = 1, initiallyKnown = 1)
        stale.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        stale.registryResponses += listOf(
            Document(ID, null),
            Document(ID, "wow_log__wms__vanished"),
        )
        stale.distinctResponses[stale.names[0]] = mutableListOf(listOf(0))
        stale.collectionFindResponses[stale.names[0]] = mutableListOf(
            emptyList(),
            listOf(Document(SEQUENCE, 4L)),
        )

        stale.reads.headOf(0).assert().isEqualTo(4L)
        stale.registerCalls.assert().isEqualTo(1)
    }

    @Test
    fun `step A exact reserved-ID batch probe resolves hits, skips remaining collections, and issues zero aggregates`() {
        val harness = Harness(count = 3)
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 512L),
            Document(ID, 1).append(SEQUENCE, 300L),
        )
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0, 1))
        harness.distinctResponses[harness.names[1]] = mutableListOf(listOf(0, 1))
        harness.distinctResponses[harness.names[2]] = mutableListOf(listOf(0, 1))
        // Collection 0 hits exact ceiling 512 for partition 0 -> collection 1 probes ONLY partition 1,
        // and once partition 1 hits 300 in collection 1, collection 2 and Step B are skipped completely.
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 512L)),
        )
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(
            listOf(Document(PARTITION, 1).append(SEQUENCE, 300L)),
        )

        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to 512L, 1 to 300L))
        harness.collectionAggregates.assert().isEmpty()
        harness.collectionFinds[harness.names[0]]!!.assert().hasSize(1)
        harness.collectionFinds[harness.names[1]]!!.assert().hasSize(1)
        harness.collectionFinds[harness.names[2]].assert().isNull()

        val expectedBatch = Filters.and(
            Filters.`in`(PARTITION, listOf(0, 1)),
            Filters.`in`(ID, listOf(positionId(0, 512L), positionId(1, 300L))),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!!.single()).assert().isEqualTo(toBson(expectedBatch))
        toBson(harness.collectionHints[harness.names[0]]!!.single()).assert().isEqualTo(toBson(Document(ID, 1)))

        val expectedSingle = Filters.and(
            Filters.eq(PARTITION, 1),
            Filters.eq(ID, positionId(1, 300L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[1]]!!.single()).assert().isEqualTo(toBson(expectedSingle))
        toBson(harness.collectionHints[harness.names[1]]!!.single()).assert().isEqualTo(toBson(Document(ID, 1)))
    }

    @Test
    fun `step B falls back to shard-routed _id-hinted finds for tail window and below tail window with zero aggregates`() {
        val harness = Harness(count = 2)
        // reserved = 768 -> Step A misses 768; Step B Pass 1 searches (512, 768] and finds p1 = 600;
        // Step B Pass 2 falls back to [0, 512] for p0 alone, advancing lowerExclusive from 0 to 300 to find 420.
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 768L),
            Document(ID, 1).append(SEQUENCE, 768L),
        )
        harness.registryResponses.add(emptyList())
        // Partition 0 active in coll0 + coll1; partition 1 active only in coll0 and resolved in Step B Pass 1.
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0, 1))
        harness.distinctResponses[harness.names[1]] = mutableListOf(listOf(0))
        // coll0 finds: [0] Step A batch exact probe (miss), [1] Pass 1 p0 (miss), [2] Pass 1 p1 (600), [3] Pass 2 p0 (300).
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            emptyList(),
            emptyList(),
            listOf(Document(SEQUENCE, 600L)),
            listOf(Document(SEQUENCE, 300L)),
        )
        // coll1 finds: [0] Step A single exact probe (miss), [1] Pass 1 p0 (miss), [2] Pass 2 p0 (420).
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(
            emptyList(),
            emptyList(),
            listOf(Document(SEQUENCE, 420L)),
        )

        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to 420L, 1 to 600L))
        harness.collectionAggregates.assert().isEmpty()
        // Pass 1 on coll0 checked p0 with partition shard key, gt 512, lte 768.
        val expectedPass1P0 = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 512L)),
            Filters.lte(ID, positionId(0, 768L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!![1]).assert().isEqualTo(toBson(expectedPass1P0))
        // coll1 Pass 2 filter narrowed lowerExclusive to 300 and upper to 512, still carrying partition shard key.
        val expectedPass2 = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 300L)),
            Filters.lte(ID, positionId(0, 512L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[1]]!![2]).assert().isEqualTo(toBson(expectedPass2))
        // Every single find across both collections carried the _id index hint.
        harness.collectionHints[harness.names[0]]!!.assert().hasSize(4)
        harness.collectionHints[harness.names[1]]!!.assert().hasSize(3)
        harness.collectionHints.values.flatten().forEach { hint ->
            toBson(hint).assert().isEqualTo(toBson(Document(ID, 1)))
        }
    }

    @Test
    fun `counter without sequence skips step A and probes full partition range without pass 2 fallback`() {
        val harness = Harness(count = 1)
        harness.counterFindResponses += listOf(Document(ID, 0))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(emptyList())

        harness.reads.headOf(0).assert().isNull()
        harness.collectionAggregates.assert().isEmpty()
        harness.collectionFinds[harness.names[0]]!!.assert().hasSize(1)
        val expectedFilter = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gte(ID, positionId(0, 0L)),
            Filters.lte(ID, lastPositionId(0)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!!.single()).assert().isEqualTo(toBson(expectedFilter))
    }

    @Test
    fun `all headsOf finds include partition shard key and _id hint on both replica set and mongos`() {
        for (mongos in listOf(false, true)) {
            val harness = Harness(count = 1, mongos = mongos)
            harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
            harness.registryResponses.add(emptyList())
            harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
            harness.collectionFindResponses[harness.names[0]] = mutableListOf(
                emptyList(),
                listOf(Document(SEQUENCE, 5L)),
            )

            harness.reads.headOf(0).assert().isEqualTo(5L)
            harness.collectionAggregates.assert().isEmpty()
            val finds = harness.collectionFinds[harness.names[0]]!!
            finds.assert().hasSize(2)
            val expectedExact = Filters.and(
                Filters.eq(PARTITION, 0),
                Filters.eq(ID, positionId(0, 10L)),
                Filters.exists(VERSION),
            )
            val expectedWindow = Filters.and(
                Filters.eq(PARTITION, 0),
                Filters.gte(ID, positionId(0, 0L)),
                Filters.lte(ID, positionId(0, 10L)),
                Filters.exists(VERSION),
            )
            toBson(finds[0]).assert().isEqualTo(toBson(expectedExact))
            toBson(finds[1]).assert().isEqualTo(toBson(expectedWindow))
            harness.collectionHints[harness.names[0]]!!.forEach { hint ->
                toBson(hint).assert().isEqualTo(toBson(Document(ID, 1)))
            }
        }
    }

    @Test
    fun `active partitions are cached permanently and markActive skips distinct probes`() {
        val harness = Harness(count = 2)
        // Mark coll0 partition 0 active via local append before first headsOf: coll0 needs zero distinct probes!
        harness.reads.markActive(harness.names[0], 0)
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[1]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(listOf(Document(PARTITION, 0).append(SEQUENCE, 10L)))

        harness.reads.headOf(0).assert().isEqualTo(10L)
        // Only coll1 ran distinct; coll0 was already known active via markActive.
        harness.distinctCalls.assert().containsExactly(harness.names[1])

        // Second call: both coll0 and coll1 are permanently known active -> zero distinct calls!
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 12L))
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(listOf(Document(PARTITION, 0).append(SEQUENCE, 12L)))

        harness.reads.headOf(0).assert().isEqualTo(12L)
        harness.distinctCalls.assert().containsExactly(harness.names[1])
    }

    @Test
    fun `inactive partitions are cached while counter is unchanged and re-queried on counter advance or TTL expiry`() {
        val time = TestTimeSource()
        val harness = Harness(count = 1, inactiveCacheTtl = 5.seconds, time = time)
        // Call 1: counter=10, distinct returns empty -> cached inactive at seq=10.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        harness.registryResponses.add(emptyList())
        harness.reads.headOf(0).assert().isNull()
        harness.distinctCalls.assert().hasSize(1)

        // Call 2 (within TTL, same counter=10): skips distinct!
        time += 2.seconds
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        harness.registryResponses.add(emptyList())
        harness.reads.headOf(0).assert().isNull()
        harness.distinctCalls.assert().hasSize(1)

        // Call 3 (within TTL, counter advanced to 20): invalidates inactive cache and re-queries distinct!
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 20L))
        harness.registryResponses.add(emptyList())
        harness.reads.headOf(0).assert().isNull()
        harness.distinctCalls.assert().hasSize(2)

        // Call 4 (TTL expired, same counter=20): re-queries distinct and discovers newly active partition!
        time += 6.seconds
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 20L))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(listOf(Document(PARTITION, 0).append(SEQUENCE, 20L)))
        harness.reads.headOf(0).assert().isEqualTo(20L)
        harness.distinctCalls.assert().hasSize(3)
    }

    @Test
    fun `headsOf starting after leader entered readCounters runs a fresh wave and coalesces later arrivals`() {
        val wave1Entered = CountDownLatch(1)
        val wave2Queued = CountDownLatch(1)
        val wave2FollowerJoined = CountDownLatch(1)
        val releaseWave1 = CountDownLatch(1)
        val counterCalls = java.util.concurrent.atomic.AtomicInteger()
        val harness = Harness(
            count = 1,
            onCounterFind = {
                if (counterCalls.incrementAndGet() == 1) {
                    wave1Entered.countDown()
                    releaseWave1.await(5, TimeUnit.SECONDS).assert().isTrue()
                }
            },
        )
        harness.reads.activePartitions.onWaveQueued = { wave2Queued.countDown() }
        harness.reads.activePartitions.onFollowerJoined = { wave2FollowerJoined.countDown() }
        // Wave 1 sees head 10; commit 15 happens while wave 1 is in flight -> wave 2 must run fresh and see 15!
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 15L))
        harness.registryResponses.add(emptyList())
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 10L)),
            listOf(Document(PARTITION, 0).append(SEQUENCE, 15L)),
        )

        val executor = Executors.newFixedThreadPool(3)
        try {
            val first = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave1Entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            // Second arrives after wave 1 entered readCounters -> queues wave 2 rather than joining stale wave 1.
            val second = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave2Queued.await(5, TimeUnit.SECONDS).assert().isTrue()
            // Third arrives while wave 2 has not started yet -> coalesces into wave 2.
            val third = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave2FollowerJoined.await(5, TimeUnit.SECONDS).assert().isTrue()
            releaseWave1.countDown()
            first.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 10L))
            second.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 15L))
            third.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 15L))
        } finally {
            executor.shutdownNow()
        }
        // Exactly 2 sweeps for 3 concurrent callers: wave 2 ran fresh (linearizable) and coalesced second + third.
        harness.counterFinds.assert().hasSize(2)
        harness.distinctCalls.assert().hasSize(1)
    }

    @Test
    fun `inactive cache never skips a collection listed in an open block of the partition counter`() {
        val time = TestTimeSource()
        val harness = Harness(count = 1, inactiveCacheTtl = 5.seconds, time = time)
        val openBlock = listOf(
            Document(MongoSequencer.NODE, "other-node")
                .append(MongoSequencer.FROM, 1L)
                .append(MongoSequencer.TO, 256L)
                .append(MongoSequencer.COLLECTIONS, listOf(harness.names[0])),
        )
        // Call 1: counter=256 with open block listing coll0, distinct returns empty -> MUST NOT cache inactive!
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 256L).append(MongoSequencer.BLOCKS, openBlock),
        )
        harness.registryResponses.add(emptyList())
        harness.reads.headOf(0).assert().isNull()
        harness.distinctCalls.assert().hasSize(1)

        // Call 2 (same counter=256, within TTL, another node committed seq 2 inside open block): MUST re-query distinct!
        time += 1.seconds
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 256L).append(MongoSequencer.BLOCKS, openBlock),
        )
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            emptyList(),
            listOf(Document(SEQUENCE, 2L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(2L)
        harness.distinctCalls.assert().hasSize(2)
    }

    @Test
    fun `leader interruption during coalesced headsOf lets uncancelled waiter recompute and succeed`() {
        val wave1Entered = CountDownLatch(1)
        val wave2Queued = CountDownLatch(1)
        val wave2FollowerJoined = CountDownLatch(1)
        val releaseWave1 = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val harness = Harness(
            count = 1,
            onCounterFind = {
                when (calls.incrementAndGet()) {
                    1 -> {
                        wave1Entered.countDown()
                        releaseWave1.await(5, TimeUnit.SECONDS).assert().isTrue()
                    }
                    2 -> throw MongoInterruptedException("leader timed out", InterruptedException("timeout"))
                }
            },
        )
        harness.reads.activePartitions.onWaveQueued = { wave2Queued.countDown() }
        harness.reads.activePartitions.onFollowerJoined = { wave2FollowerJoined.countDown() }
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 15L))
        harness.registryResponses.add(emptyList())
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 10L)),
            listOf(Document(PARTITION, 0).append(SEQUENCE, 15L)),
        )

        val executor = Executors.newFixedThreadPool(3)
        try {
            val first = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave1Entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val wave2Leader = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave2Queued.await(5, TimeUnit.SECONDS).assert().isTrue()
            val wave2Waiter = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave2FollowerJoined.await(5, TimeUnit.SECONDS).assert().isTrue()
            releaseWave1.countDown()
            first.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 10L))
            runCatching { wave2Leader.get(5, TimeUnit.SECONDS) }.isFailure.assert().isTrue()
            wave2Waiter.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 15L))
        } finally {
            executor.shutdownNow()
        }
        calls.get().assert().isEqualTo(3)
    }

    @Test
    fun `interrupting wave2 leader while waiting for wave1 fails leader and lets follower recover`() {
        val wave1Entered = CountDownLatch(1)
        val wave2Queued = CountDownLatch(1)
        val wave2FollowerJoined = CountDownLatch(1)
        val releaseWave1 = CountDownLatch(1)
        val leaderThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val harness = Harness(
            count = 1,
            onCounterFind = {
                if (calls.incrementAndGet() == 1) {
                    wave1Entered.countDown()
                    releaseWave1.await(5, TimeUnit.SECONDS).assert().isTrue()
                }
            },
        )
        harness.reads.activePartitions.onWaveQueued = {
            leaderThread.set(Thread.currentThread())
            wave2Queued.countDown()
        }
        harness.reads.activePartitions.onFollowerJoined = { wave2FollowerJoined.countDown() }
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 15L))
        harness.registryResponses.add(emptyList())
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 10L)),
            listOf(Document(PARTITION, 0).append(SEQUENCE, 15L)),
        )

        val executor = Executors.newFixedThreadPool(3)
        try {
            val first = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave1Entered.await(5, TimeUnit.SECONDS).assert().isTrue()
            val wave2Leader = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave2Queued.await(5, TimeUnit.SECONDS).assert().isTrue()
            val wave2Follower = executor.submit<Map<Int, Long?>> { harness.reads.headsOf(listOf(0)) }
            wave2FollowerJoined.await(5, TimeUnit.SECONDS).assert().isTrue()
            val target = checkNotNull(leaderThread.get())
            while (target.state != Thread.State.WAITING) {
                Thread.onSpinWait()
            }
            target.interrupt()
            runCatching { wave2Leader.get(5, TimeUnit.SECONDS) }.isFailure.assert().isTrue()
            releaseWave1.countDown()
            first.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 10L))
            wave2Follower.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf(0 to 15L))
        } finally {
            executor.shutdownNow()
        }
        calls.get().assert().isEqualTo(2)
    }

    private fun toBson(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private inner class Harness(
        count: Int,
        initiallyKnown: Int = count,
        mongos: Boolean = false,
        maxUnions: Int = UNIONS,
        inactiveCacheTtl: Duration = DEFAULT_INACTIVE_CACHE_TTL,
        time: TimeSource = TimeSource.Monotonic,
        onCounterFind: (() -> Unit)? = null,
    ) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        val counterFindResponses = ArrayDeque<List<Document>>()
        val counterFinds = ArrayList<Bson>()
        val registryResponses = ArrayDeque<List<Document>>()
        var registryFinds = 0
        var registerCalls = 0
        val distinctCalls = ArrayList<String>()
        val distinctResponses = HashMap<String, MutableList<List<Int>>>()
        val collectionFinds = HashMap<String, MutableList<Bson>>()
        val collectionHints = HashMap<String, MutableList<Bson>>()
        val collectionFindResponses = HashMap<String, MutableList<List<Document>>>()
        val collectionAggregates = HashMap<String, MutableList<List<Bson>>>()
        val collectionAggregateResponses = HashMap<String, MutableList<List<Document>>>()

        private val client: MongoClient = mockk(relaxed = true)
        private val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                onCounterFind?.invoke()
                counterFinds += firstArg<Bson>()
                findIterableOf(counterFindResponses.removeFirst())
            }
        }
        private val committedRegistry: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { find(any<Bson>()) } answers {
                registryFinds++
                findIterableOf(registryResponses.removeFirstOrNull().orEmpty())
            }
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } answers {
                val colName = firstArg<String>()
                val committed = mockk<MongoCollection<Document>>(relaxed = true) {
                    every { distinct(any<String>(), any<Bson>(), Int::class.javaObjectType) } answers {
                        distinctCalls += colName
                        distinctIterableOf(distinctResponses[colName]?.removeFirstOrNull().orEmpty())
                    }
                    every { find(any<Bson>()) } answers {
                        collectionFinds.getOrPut(colName) { ArrayList() } += firstArg<Bson>()
                        val docs = collectionFindResponses[colName]?.removeFirstOrNull().orEmpty()
                        findIterableOf(docs) { hint ->
                            collectionHints.getOrPut(colName) { ArrayList() } += hint
                        }
                    }
                    every { aggregate(any<List<Bson>>()) } answers {
                        collectionAggregates.getOrPut(colName) { ArrayList() } += firstArg<List<Bson>>()
                        aggregateIterableOf(collectionAggregateResponses[colName]?.removeFirstOrNull().orEmpty())
                    }
                }
                mockk(relaxed = true) {
                    every { withReadConcern(ReadConcern.MAJORITY) } returns committed
                    every { withWriteConcern(WriteConcern.MAJORITY) } returns this
                    every { withTimeout(any(), any()) } returns this
                }
            }
        }
        private val allCollections = types.zip(names).map { (type, name) ->
            AggregateCollection(type.name, name, database, 5_000L, context)
        }
        private var currentKnown: List<AggregateCollection> = allCollections.take(initiallyKnown)
        val collections: MongoLogCollections = mockk {
            every { known() } answers { currentKnown }
            every { register() } answers {
                registerCalls++
                currentKnown = allCollections
                allCollections
            }
        }
        val reads = MongoTailReads(
            client = client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = MongoSequencer(mockk(relaxed = true), "reader", MongoEventLog.BLOCK, 4),
            documents = MongoLogDocuments(context),
            tailBatch = 10,
            committedRegistry = committedRegistry,
            context = context,
            mongos = mongos,
            maxUnions = maxUnions,
            inactiveCacheTtl = inactiveCacheTtl,
            time = time,
        )
    }

    private fun findIterableOf(
        docs: List<Document>,
        onHint: ((Bson) -> Unit)? = null,
    ): FindIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val inner = docs.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { inner.hasNext() }
                every { next() } answers { inner.next() }
            }
        }
        return mockk(relaxed = true) {
            every { projection(any()) } returns this
            every { sort(any()) } returns this
            every { limit(any()) } returns this
            every { hint(any<Bson>()) } answers {
                onHint?.invoke(firstArg())
                this@mockk
            }
            every { first() } answers { docs.firstOrNull() }
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }

    private fun distinctIterableOf(values: List<Int>): DistinctIterable<Int> {
        fun cursor(): MongoCursor<Int> {
            val inner = values.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { inner.hasNext() }
                every { next() } answers { inner.next() }
            }
        }
        return mockk(relaxed = true) {
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Int>).iterator() } answers { cursor() }
        }
    }

    private fun aggregateIterableOf(docs: List<Document>): AggregateIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val inner = docs.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { inner.hasNext() }
                every { next() } answers { inner.next() }
            }
        }
        return mockk {
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }
}
