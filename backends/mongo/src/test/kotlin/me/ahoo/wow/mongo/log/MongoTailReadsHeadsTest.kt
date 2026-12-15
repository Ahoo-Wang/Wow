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
 * Unit tests for counter-first [MongoTailReads.headsOf] and [MongoTailReads.headOf] (#9550): verifies empty-partition
 * skipping, missing-counter refusal, unknown-collection discovery, covered `distinct` active-partition pruning, recent
 * tail-window probing with exact-ceiling short-circuit, fallback below the trailing block, missing-sequence counter
 * handling, and `_id` index hints / shard-key filtering.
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
        discovered.collectionFindResponses[discovered.names[1]] = mutableListOf(Document(SEQUENCE, 7L))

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
        stale.collectionFindResponses[stale.names[0]] = mutableListOf(Document(SEQUENCE, 4L))

        stale.reads.headOf(0).assert().isEqualTo(4L)
        stale.registerCalls.assert().isEqualTo(1)
    }

    @Test
    fun `pass 1 hits exact counter ceiling and skips remaining collections for that partition`() {
        val harness = Harness(count = 2)
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 512L))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.distinctResponses[harness.names[1]] = mutableListOf(listOf(0))
        // Collection 0 hits exact ceiling 512 -> collection 1 must not be probed at all for partition 0.
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(Document(SEQUENCE, 512L))

        harness.reads.headOf(0).assert().isEqualTo(512L)
        harness.collectionFinds[harness.names[0]]!!.assert().hasSize(1)
        harness.collectionFinds[harness.names[1]].assert().isNull()

        // Verify Pass 1 lower bound was reserved - BLOCK = 256 (exclusive) and upper was 512 (inclusive).
        val expectedFilter = Filters.and(
            Filters.gt(ID, positionId(0, 256L)),
            Filters.lte(ID, positionId(0, 512L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!!.single()).assert().isEqualTo(toBson(expectedFilter))
    }

    @Test
    fun `pass 2 falls back below tail window when trailing block holds no committed stream`() {
        val harness = Harness(count = 2)
        // reserved = 768 -> Pass 1 searches (512, 768] and finds nothing; Pass 2 falls back to [0, 512].
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 768L),
            Document(ID, 1).append(SEQUENCE, 768L),
        )
        harness.registryResponses.add(emptyList())
        // Partition 0 active in coll0 + coll1; partition 1 active only in coll0 and resolved in Pass 1.
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0, 1))
        harness.distinctResponses[harness.names[1]] = mutableListOf(listOf(0))
        // Pass 1 on coll0 (2 partitions -> aggregate): only partition 1 has a stream in (512, 768].
        harness.collectionAggregateResponses[harness.names[0]] = mutableListOf(
            listOf(Document(PARTITION, 1).append(SEQUENCE, 600L)),
        )
        // Pass 1 on coll1 (1 partition -> find): nothing in (512, 768].
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(null, Document(SEQUENCE, 420L))
        // Pass 2 on coll0 (only partition 0 -> find): finds seq 300; coll1 then narrows lower > 300 and finds 420.
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(Document(SEQUENCE, 300L))

        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to 420L, 1 to 600L))
        // coll1 Pass 2 filter narrowed lowerExclusive to 300 and upper to 512.
        val expectedPass2 = Filters.and(
            Filters.gt(ID, positionId(0, 300L)),
            Filters.lte(ID, positionId(0, 512L)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[1]]!![1]).assert().isEqualTo(toBson(expectedPass2))
    }

    @Test
    fun `counter without sequence probes full partition range without pass 2 fallback`() {
        val harness = Harness(count = 1)
        harness.counterFindResponses += listOf(Document(ID, 0))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(null)

        harness.reads.headOf(0).assert().isNull()
        harness.collectionFinds[harness.names[0]]!!.assert().hasSize(1)
        val expectedFilter = Filters.and(
            Filters.gte(ID, positionId(0, 0L)),
            Filters.lte(ID, lastPositionId(0)),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[0]]!!.single()).assert().isEqualTo(toBson(expectedFilter))
    }

    @Test
    fun `single-partition find includes partition shard key only on mongos and always hints _id`() {
        val replica = Harness(count = 1, mongos = false)
        replica.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        replica.registryResponses.add(emptyList())
        replica.distinctResponses[replica.names[0]] = mutableListOf(listOf(0))
        replica.collectionFindResponses[replica.names[0]] = mutableListOf(Document(SEQUENCE, 5L))
        replica.reads.headOf(0).assert().isEqualTo(5L)
        val expectedReplica = Filters.and(
            Filters.gte(ID, positionId(0, 0L)),
            Filters.lte(ID, positionId(0, 10L)),
            Filters.exists(VERSION),
        )
        toBson(replica.collectionFinds[replica.names[0]]!!.single()).assert().isEqualTo(toBson(expectedReplica))
        toBson(replica.collectionHints[replica.names[0]]!!.single()).assert().isEqualTo(toBson(Document(ID, 1)))

        val sharded = Harness(count = 1, mongos = true)
        sharded.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 10L))
        sharded.registryResponses.add(emptyList())
        sharded.distinctResponses[sharded.names[0]] = mutableListOf(listOf(0))
        sharded.collectionFindResponses[sharded.names[0]] = mutableListOf(Document(SEQUENCE, 5L))
        sharded.reads.headOf(0).assert().isEqualTo(5L)
        val expectedSharded = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gte(ID, positionId(0, 0L)),
            Filters.lte(ID, positionId(0, 10L)),
            Filters.exists(VERSION),
        )
        toBson(sharded.collectionFinds[sharded.names[0]]!!.single()).assert().isEqualTo(toBson(expectedSharded))
        toBson(sharded.collectionHints[sharded.names[0]]!!.single()).assert().isEqualTo(toBson(Document(ID, 1)))
    }

    private fun toBson(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private inner class Harness(
        count: Int,
        initiallyKnown: Int = count,
        mongos: Boolean = false,
        maxUnions: Int = UNIONS,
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
        val collectionFindResponses = HashMap<String, MutableList<Document?>>()
        val collectionAggregates = HashMap<String, MutableList<List<Bson>>>()
        val collectionAggregateResponses = HashMap<String, MutableList<List<Document>>>()

        private val client: MongoClient = mockk(relaxed = true)
        private val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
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
                        val doc = collectionFindResponses[colName]?.removeFirstOrNull()
                        findIterableOf(listOfNotNull(doc)) { hint ->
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
