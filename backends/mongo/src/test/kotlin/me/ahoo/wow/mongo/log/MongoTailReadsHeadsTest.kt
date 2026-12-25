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

/**
 * Unit tests for counter-first [MongoLogHeads] via [MongoTailReads.headsOf] and [MongoTailReads.headOf]
 * (#9550, #9591, #10715): verifies empty-partition skipping, missing-counter refusal, unknown-collection discovery,
 * single bounded `_id`-hinted `$or` tail-window finds with zero `distinct` / `aggregate`, ceiling short-circuit,
 * warm-sweep lower-bound narrowing (and deletion fallback), 64-partition chunking, below-window fallback, and
 * missing-sequence counter handling.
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
    fun `non-empty partitions with no known collections or empty tail windows return null without extra fallback when reserved fits in one block`() {
        val emptyKnown = Harness(count = 0)
        emptyKnown.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        emptyKnown.registryResponses.add(emptyList())
        emptyKnown.reads.headsOf(listOf(0)).assert().isEqualTo(mapOf(0 to null))
        emptyKnown.registryFinds.assert().isEqualTo(1)

        // reserved = 256 -> tail window already covers [0, 256], so empty window needs zero distinct fallback.
        val noStreams = Harness(count = 2)
        noStreams.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 256L))
        noStreams.registryResponses += listOf(Document(ID, noStreams.names[0]))
        noStreams.reads.headsOf(listOf(0)).assert().isEqualTo(mapOf(0 to null))
        noStreams.distinctCalls.assert().isEmpty()
        noStreams.collectionFinds[noStreams.names[0]]!!.assert().hasSize(1)
        noStreams.collectionFinds[noStreams.names[1]]!!.assert().hasSize(1)
        noStreams.collectionAggregates.assert().isEmpty()
    }

    @Test
    fun `cold log populates registry once from committedRegistry without a second registry read`() {
        val cold = Harness(count = 1, cold = true)
        cold.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        cold.collectionFindResponses[cold.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 9L)),
        )

        cold.reads.headOf(0).assert().isEqualTo(9L)
        cold.registerCalls.assert().isEqualTo(1)
        cold.registryFinds.assert().isZero()
        cold.registerSources.single().assert().isSameAs(cold.committedRegistry)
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
        discovered.collectionFindResponses[discovered.names[1]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 7L)),
        )

        discovered.reads.headOf(0).assert().isEqualTo(7L)
        discovered.registerCalls.assert().isEqualTo(1)
        discovered.distinctCalls.assert().isEmpty()

        // Case 2: registry lists an unknown id (or null id) that register() does not return -> falls back to known.
        val stale = Harness(count = 1, initiallyKnown = 1)
        stale.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        stale.registryResponses += listOf(
            Document(ID, null),
            Document(ID, "wow_log__wms__vanished"),
        )
        stale.collectionFindResponses[stale.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 4L)),
        )

        stale.reads.headOf(0).assert().isEqualTo(4L)
        stale.registerCalls.assert().isEqualTo(1)
    }

    @Test
    fun `tail-window scan issues one _id-hinted $or find per collection, skips collections after ceiling, and issues zero distinct or aggregate`() {
        val harness = Harness(count = 3)
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 512L),
            Document(ID, 1).append(SEQUENCE, 300L),
        )
        harness.registryResponses.add(emptyList())
        // Collection 0 hits exact ceiling 512 for p0 and finds 290 for p1 -> collection 1 probes ONLY p1 over (290, 300],
        // hits 300 (ceiling), and collection 2 is skipped completely!
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(
                Document(PARTITION, 0).append(SEQUENCE, 512L),
                Document(PARTITION, 1).append(SEQUENCE, 290L),
            ),
        )
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(
            listOf(Document(PARTITION, 1).append(SEQUENCE, 300L)),
        )

        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to 512L, 1 to 300L))
        harness.distinctCalls.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()
        harness.collectionFinds[harness.names[0]]!!.assert().hasSize(1)
        harness.collectionFinds[harness.names[1]]!!.assert().hasSize(1)
        harness.collectionFinds[harness.names[2]].assert().isNull()

        val expectedColl0 = Filters.or(
            Filters.and(
                Filters.eq(PARTITION, 0),
                Filters.gt(ID, positionId(0, 256L)),
                Filters.lte(ID, positionId(0, 512L)),
                Filters.exists(VERSION),
            ),
            Filters.and(
                Filters.eq(PARTITION, 1),
                Filters.gt(ID, positionId(1, 44L)),
                Filters.lte(ID, positionId(1, 300L)),
                Filters.exists(VERSION),
            ),
        )
        toBson(harness.collectionFinds[harness.names[0]]!!.single()).assert().isEqualTo(toBson(expectedColl0))
        toBson(harness.collectionHints[harness.names[0]]!!.single()).assert().isEqualTo(toBson(Document(ID, 1)))
        harness.collectionBatchSizes[harness.names[0]]!!.single().assert()
            .isEqualTo(2 * (MongoEventLog.BLOCK.toInt() + 1))

        val expectedColl1 = Filters.and(
            Filters.eq(PARTITION, 1),
            Filters.gt(ID, positionId(1, 290L)),
            Filters.lte(ID, positionId(1, 300L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[1]]!!.single()).assert().isEqualTo(toBson(expectedColl1))
        toBson(harness.collectionHints[harness.names[1]]!!.single()).assert().isEqualTo(toBson(Document(ID, 1)))
    }

    @Test
    fun `warm sweep narrows lower bound to previous head minus one and recovers cleanly if that stream disappears`() {
        val harness = Harness(count = 1)
        // Cold sweep: reserved = 256 -> scans [0, 256], discovers head = 150.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 256L))
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 150L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(150L)

        // Warm sweep: reserved still 256 -> narrows lowerExclusive to 149 (inclusive of 150).
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 256L))
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 0).append(SEQUENCE, 150L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(150L)
        val expectedWarm = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 149L)),
            Filters.lte(ID, positionId(0, 256L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!![1]).assert().isEqualTo(toBson(expectedWarm))
        harness.distinctCalls.assert().isEmpty()

        // If doc 150 were removed, warm window (149, 256] returns empty and fallback searches [0, 149] -> recovers 120.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 256L))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            emptyList(),
            listOf(Document(SEQUENCE, 120L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(120L)
        harness.distinctCalls.assert().containsExactly(harness.names[0])
        val expectedFallback = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gte(ID, positionId(0, 0L)),
            Filters.lte(ID, positionId(0, 149L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!![3]).assert().isEqualTo(toBson(expectedFallback))
    }

    @Test
    fun `falls back below trailing empty block via covered distinct and _id-hinted descending finds`() {
        val harness = Harness(count = 2)
        // reserved = 768 -> tail window (512, 768] finds p1 = 600 in coll0, misses p0 in both collections;
        // fallback runs distinct ONLY for p0 and probes [0, 512] advancing lowerExclusive from 300 to 420.
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 768L),
            Document(ID, 1).append(SEQUENCE, 768L),
        )
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.distinctResponses[harness.names[1]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 1).append(SEQUENCE, 600L)),
            listOf(Document(SEQUENCE, 300L)),
        )
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(
            emptyList(),
            listOf(Document(SEQUENCE, 420L)),
        )

        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to 420L, 1 to 600L))
        harness.collectionAggregates.assert().isEmpty()
        harness.distinctCalls.assert().containsExactly(harness.names[0], harness.names[1])
        val expectedFallbackColl1 = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 300L)),
            Filters.lte(ID, positionId(0, 512L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[1]]!![1]).assert().isEqualTo(toBson(expectedFallbackColl1))
        // Every find across both collections (tail window + fallback) carried the _id index hint.
        harness.collectionHints[harness.names[0]]!!.assert().hasSize(2)
        harness.collectionHints[harness.names[1]]!!.assert().hasSize(2)
        harness.collectionHints.values.flatten().forEach { hint ->
            toBson(hint).assert().isEqualTo(toBson(Document(ID, 1)))
        }
    }

    @Test
    fun `lastHeads clears on null head and ignores previous head exceeding counter sequence`() {
        val harness = Harness(count = 1)
        // Cold sweep establishes lastHeads[0] = 150.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 256L))
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(SEQUENCE, 150L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(150L)

        // Counter reset below 150 (previous > reserved): clamps previous out and scans full [0, 100].
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 100L))
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(SEQUENCE, 80L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(80L)
        val expectedClamped = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gte(ID, positionId(0, 0L)),
            Filters.lte(ID, positionId(0, 100L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!![1]).assert().isEqualTo(toBson(expectedClamped))

        // If all documents disappear (head becomes null), lastHeads[0] is cleared so the next sweep scans from 0.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 100L))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(emptyList())
        harness.reads.headOf(0).assert().isNull()

        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 100L))
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(SEQUENCE, 5L)),
        )
        harness.reads.headOf(0).assert().isEqualTo(5L)
        toBson(harness.collectionFinds[harness.names[0]]!![3]).assert().isEqualTo(toBson(expectedClamped))
    }

    @Test
    fun `chunks tail-window finds at 64 partitions per collection`() {
        val harness = Harness(count = 1)
        val partitions = (0 until 70).toList()
        harness.counterFindResponses += partitions.map { Document(ID, it).append(SEQUENCE, 10L) }
        harness.registryResponses.add(emptyList())
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            (0 until 64).map { Document(PARTITION, it).append(SEQUENCE, 5L) },
            (64 until 70).map { Document(PARTITION, it).append(SEQUENCE, 6L) },
        )

        val result = harness.reads.headsOf(partitions)
        result[0].assert().isEqualTo(5L)
        result[69].assert().isEqualTo(6L)
        harness.collectionFinds[harness.names[0]]!!.assert().hasSize(2)
        harness.collectionBatchSizes[harness.names[0]]!!.assert().containsExactly(
            64 * (MongoEventLog.BLOCK.toInt() + 1),
            6 * (MongoEventLog.BLOCK.toInt() + 1),
        )
        harness.distinctCalls.assert().isEmpty()
    }

    @Test
    fun `counter without sequence skips tail window and probes full partition range via fallback`() {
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
            harness.collectionFindResponses[harness.names[0]] = mutableListOf(
                listOf(Document(PARTITION, 0).append(SEQUENCE, 5L)),
            )

            harness.reads.headOf(0).assert().isEqualTo(5L)
            harness.distinctCalls.assert().isEmpty()
            harness.collectionAggregates.assert().isEmpty()
            val finds = harness.collectionFinds[harness.names[0]]!!
            finds.assert().hasSize(1)
            val expectedWindow = Filters.and(
                Filters.eq(PARTITION, 0),
                Filters.gte(ID, positionId(0, 0L)),
                Filters.lte(ID, positionId(0, 10L)),
                Filters.exists(VERSION),
            )
            toBson(finds.single()).assert().isEqualTo(toBson(expectedWindow))
            harness.collectionHints[harness.names[0]]!!.forEach { hint ->
                toBson(hint).assert().isEqualTo(toBson(Document(ID, 1)))
            }
        }
    }

    private fun toBson(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private inner class Harness(
        count: Int,
        initiallyKnown: Int = count,
        mongos: Boolean = false,
        maxUnions: Int = UNIONS,
        cold: Boolean = false,
    ) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        val counterFindResponses = ArrayDeque<List<Document>>()
        val counterFinds = ArrayList<Bson>()
        val registryResponses = ArrayDeque<List<Document>>()
        var registryFinds = 0
        var registerCalls = 0
        val registerSources = ArrayList<MongoCollection<Document>>()
        val distinctCalls = ArrayList<String>()
        val distinctResponses = HashMap<String, MutableList<List<Int>>>()
        val collectionFinds = HashMap<String, MutableList<Bson>>()
        val collectionHints = HashMap<String, MutableList<Bson>>()
        val collectionBatchSizes = HashMap<String, MutableList<Int>>()
        val collectionFindResponses = HashMap<String, MutableList<List<Document>>>()
        val collectionAggregates = HashMap<String, MutableList<List<Bson>>>()
        val collectionAggregateResponses = HashMap<String, MutableList<List<Document>>>()

        private val client: MongoClient = mockk(relaxed = true)
        private val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                counterFinds += firstArg<Bson>()
                findIterableOf(counterFindResponses.removeFirst())
            }
        }
        val committedRegistry: MongoCollection<Document> = mockk {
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
                        findIterableOf(
                            docs = docs,
                            onHint = { hint -> collectionHints.getOrPut(colName) { ArrayList() } += hint },
                            onBatchSize = { size -> collectionBatchSizes.getOrPut(colName) { ArrayList() } += size },
                        )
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
        private var currentKnown: List<AggregateCollection>? =
            if (cold) null else allCollections.take(initiallyKnown)
        val collections: MongoLogCollections = mockk {
            every { knownOrNull() } answers { currentKnown }
            every { known() } answers { currentKnown ?: allCollections }
            every { register(any()) } answers {
                registerCalls++
                registerSources += firstArg<MongoCollection<Document>>()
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
        )
    }

    private fun findIterableOf(
        docs: List<Document>,
        onHint: ((Bson) -> Unit)? = null,
        onBatchSize: ((Int) -> Unit)? = null,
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
            every { batchSize(any()) } answers {
                onBatchSize?.invoke(firstArg())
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
