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

import com.mongodb.ClientSessionOptions
import com.mongodb.MongoNamespace
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.ClientSession
import com.mongodb.client.DistinctIterable
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BRANCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Unit tests for batched `$unionWith` reads in [MongoTailReads] and [MongoFrontier] (#8872): verifies strict
 * sequence-order merge across batches, `tailBatch` limits, single-batch zero extra round trips, empty collections,
 * short-circuiting `beyond`, `headOf`/`headsOf` max merge, mongos causal `confirm`, and `frontierOf`.
 */
class MongoTailReadsBatchUnionTest {
    private val context = "shop"
    private val documents = MongoLogDocuments(context)

    @Test
    fun `rejects non-positive maxUnions`() {
        assertThrownBy<IllegalArgumentException> { Harness(count = 1, maxUnions = 0) }
    }

    @Test
    fun `single-batch read uses one aggregation with zero extra collection queries`() {
        val harness = Harness(count = 2, maxUnions = 2)
        harness.counterResponses += listOf(
            counter(reserved = 2),
            streamDoc(1, "a0-1", harness.types[0], branch = 0),
            streamDoc(2, "a1-2", harness.types[1], branch = 1),
        )
        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "a0-1", 2L to "a1-2")
        harness.counterPipelines.assert().hasSize(1)
        harness.collectionPipelines.values.flatten().assert().isEmpty()
    }

    @Test
    fun `empty collection list still validates counter and returns empty results`() {
        val harness = Harness(count = 0, maxUnions = 2)
        harness.counterResponses += listOf(counter(reserved = 5))
        val batch = harness.reads.read(0, 0)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(0)
        batch.missing.assert().isNull()

        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 0L))
        harness.reads.headOf(0).assert().isNull()

        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 0L),
            Document(ID, 1).append(SEQUENCE, 0L),
        )
        harness.reads.headsOf(listOf(0, 1)).assert().isEqualTo(mapOf(0 to null, 1 to null))
        harness.counterPipelines.assert().hasSize(1) // only the tail window read used counters.aggregate
    }

    @Test
    fun `tail read merges interleaved sequences across multiple union batches in strict sequence order and honors limit`() {
        // 5 aggregate types with maxUnions = 2 -> 3 batches: [0, 1], [2, 3], [4].
        val harness = Harness(count = 5, maxUnions = 2, tailBatch = 10)
        harness.counterResponses += listOf(
            counter(reserved = 5),
            streamDoc(2, "a0-2", harness.types[0], branch = 0),
            streamDoc(5, "a1-5", harness.types[1], branch = 1),
        )
        harness.collectionResponses[harness.names[2]] = mutableListOf(
            listOf(streamDoc(3, "a3-3", harness.types[3], branch = 3)),
        )
        harness.collectionResponses[harness.names[4]] = mutableListOf(
            listOf(
                streamDoc(1, "a4-1", harness.types[4], branch = 4),
                gapDoc(4, branch = 4),
            ),
        )

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "a4-1", 2L to "a0-2", 3L to "a3-3", 5L to "a1-5")
        batch.through.assert().isEqualTo(5)
        batch.missing.assert().isNull()
        // Every pipeline stayed within maxUnions + 2 stages.
        harness.counterPipelines.single().size.assert().isEqualTo(4)
        harness.collectionPipelines[harness.names[2]]!!.single().size.assert().isEqualTo(3)
        harness.collectionPipelines[harness.names[4]]!!.single().size.assert().isEqualTo(2)

        // With tailBatch = 2, only sequences 1 and 2 are returned even though batch 0 and batch 1 also exist.
        val limited = Harness(count = 5, maxUnions = 2, tailBatch = 2)
        limited.counterResponses += listOf(
            counter(reserved = 5),
            streamDoc(2, "a0-2", limited.types[0], branch = 0),
        )
        limited.collectionResponses[limited.names[2]] = mutableListOf(emptyList())
        limited.collectionResponses[limited.names[4]] = mutableListOf(
            listOf(streamDoc(1, "a4-1", limited.types[4], branch = 4)),
        )
        val firstPage = limited.reads.read(0, 0)
        firstPage.entries.map { it.position.sequence }.assert().containsExactly(1L, 2L)
        firstPage.through.assert().isEqualTo(2)
        firstPage.again.assert().isTrue()
    }

    @Test
    fun `beyond checks union batches sequentially and short-circuits on the first hit`() {
        val harness = Harness(count = 5, maxUnions = 2, tailBatch = 2)
        // Window read (1..2): empty, counter reserved = 10 -> triggers beyond(0, 2, known).
        harness.counterResponses += listOf(counter(reserved = 10))
        harness.collectionResponses[harness.names[2]] = mutableListOf(emptyList())
        harness.collectionResponses[harness.names[4]] = mutableListOf(emptyList())
        // Beyond batch 0 ([0, 1]): only counter -> no hit.
        harness.counterResponses += listOf(Document(ID, 0))
        // Beyond batch 1 ([2, 3]): counter + 1 past doc -> hit! Batch 2 ([4]) must not be queried.
        harness.counterResponses += listOf(Document(ID, 0), Document(ID, positionId(0, 8)))

        val batch = harness.reads.read(0, 0)
        batch.missing.assert().isEqualTo(1L)
        // 1 window counter query + 2 beyond queries (short-circuited before the 3rd beyond batch).
        harness.counterPipelines.assert().hasSize(3)
    }

    @Test
    fun `mongos confirm batches collections in the same causal session and recovers streams from later batches`() {
        val harness = Harness(count = 5, maxUnions = 2, mongos = true)
        // Window read: seq 1 is a final seal placeholder in batch 0; later batches have nothing in main read.
        harness.counterResponses += listOf(counter(reserved = 5), sealedDoc(1, branch = 0))
        harness.collectionResponses[harness.names[2]] = mutableListOf(emptyList(), emptyList())
        harness.collectionResponses[harness.names[4]] = mutableListOf(
            emptyList(),
            listOf(streamDoc(1, "a4-recovered", harness.types[4], branch = 4)),
        )
        // Confirm batch 0 runs on names[0].committed; confirm batch 1 on names[2]; confirm batch 2 on names[4].
        harness.collectionResponses[harness.names[0]] = mutableListOf(emptyList())

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "a4-recovered")
        batch.through.assert().isEqualTo(1)
        harness.collectionPipelines[harness.names[0]]!!.assert().hasSize(1)
        harness.collectionPipelines[harness.names[2]]!!.assert().hasSize(2)
        harness.collectionPipelines[harness.names[4]]!!.assert().hasSize(2)
    }

    @Test
    fun `headOf and headsOf merge maximum sequences across multiple collections and partition chunks`() {
        val harness = Harness(count = 5, maxUnions = 2)
        // headOf(0): counter reserved = 20, active in collections 0, 2, 4 -> single-partition hinted finds merge max 14.
        harness.counterFindResponses += listOf(Document(ID, 0).append(SEQUENCE, 20L))
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0))
        harness.distinctResponses[harness.names[2]] = mutableListOf(listOf(0))
        harness.distinctResponses[harness.names[4]] = mutableListOf(listOf(0))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(Document(SEQUENCE, 3L))
        harness.collectionFindResponses[harness.names[2]] = mutableListOf(Document(SEQUENCE, 9L))
        harness.collectionFindResponses[harness.names[4]] = mutableListOf(Document(SEQUENCE, 14L))

        harness.reads.headOf(0).assert().isEqualTo(14L)
        harness.counterPipelines.assert().isEmpty()

        // headsOf(listOf(0, 1, 2)) with maxUnions = 2:
        // Collection 0 has active partitions [0, 1, 2] -> chunk [0, 1] (aggregate with 1 $unionWith) + chunk [2] (find).
        // Collection 2 has active partitions [0, 1] -> chunk [0, 1] (aggregate with 1 $unionWith).
        // Collection 4 has active partition [0] -> single-partition find.
        harness.counterFindResponses += listOf(
            Document(ID, 0).append(SEQUENCE, 20L),
            Document(ID, 1).append(SEQUENCE, 20L),
            Document(ID, 2).append(SEQUENCE, 20L),
        )
        harness.registryResponses.add(emptyList())
        harness.distinctResponses[harness.names[0]] = mutableListOf(listOf(0, 1, 2))
        harness.distinctResponses[harness.names[2]] = mutableListOf(listOf(0, 1))
        harness.distinctResponses[harness.names[4]] = mutableListOf(listOf(0))
        harness.collectionResponses[harness.names[0]] = mutableListOf(
            listOf(
                Document(PARTITION, 0).append(SEQUENCE, 4L),
                Document(PARTITION, 1).append(SEQUENCE, 10L),
            ),
        )
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(Document(SEQUENCE, 5L))
        harness.collectionResponses[harness.names[2]] = mutableListOf(
            listOf(
                Document(PARTITION, 0).append(SEQUENCE, 7L),
                Document(PARTITION, 1).append(SEQUENCE, 6L),
            ),
        )
        harness.collectionFindResponses[harness.names[4]] = mutableListOf(Document(SEQUENCE, 12L))

        harness.reads.headsOf(listOf(0, 1, 2)).assert().isEqualTo(mapOf(0 to 12L, 1 to 10L, 2 to 5L))
        harness.counterPipelines.assert().isEmpty()
        // Per-collection aggregation stays within 4 base stages + (maxUnions - 1) $unionWith stages = 5.
        harness.collectionPipelines.values.flatten().forEach { it.size.assert().isLessThanOrEqualTo(5) }
    }

    @Test
    fun `MongoFrontier settles sequences across multiple collection batches`() {
        val harness = Harness(count = 5, maxUnions = 2)
        val openBlock = MongoSequencer.OpenBlock("n1", 1L, 3L, listOf(harness.names[0]))
        val counterDoc = counter(reserved = 3, blocks = listOf(openBlock))
        every { harness.committedCounters.find(any<Bson>()) } answers {
            mockk<FindIterable<Document>> {
                every { projection(any()) } returns this
                every { first() } returns counterDoc
            }
        }
        // settledThrough: batch 0 returns counter + seq 1; batch 1 returns seq 2; batch 2 returns seq 3.
        harness.counterResponses += listOf(counterDoc, Document(SEQUENCE, 1L).append(BRANCH, 0))
        harness.collectionResponses[harness.names[2]] = mutableListOf(
            listOf(Document(SEQUENCE, 2L).append(BRANCH, 0)),
        )
        harness.collectionResponses[harness.names[4]] = mutableListOf(
            listOf(Document(SEQUENCE, 3L).append(BRANCH, 0)),
        )
        val frontier = MongoFrontier(
            harness.committedCounters,
            harness.collections,
            harness.sequencer,
            window = 10,
            headOf = { 3L },
            maxUnions = 2,
        )
        frontier.frontierOf(0).assert().isEqualTo(3L)
    }

    private fun counter(reserved: Long, blocks: List<MongoSequencer.OpenBlock> = emptyList()): Document {
        val encoded = blocks.map { block ->
            Document("node", block.node)
                .append("from", block.from)
                .append("to", block.to)
                .append("collections", block.collections)
        }
        return Document(SEQUENCE, reserved).append(MongoSequencer.BLOCKS, encoded)
    }

    private fun gapDoc(sequence: Long, branch: Int): Document =
        Document(ID, positionId(0, sequence))
            .append(PARTITION, 0)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_FAILED)
            .append(BRANCH, branch)

    private fun sealedDoc(sequence: Long, branch: Int): Document =
        Document(ID, positionId(0, sequence))
            .append(PARTITION, 0)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_SEALED)
            .append(BRANCH, branch)

    private fun streamDoc(sequence: Long, id: String, type: AggregateType, branch: Int): Document {
        val stream = EventStreamRecord(
            ref = type.ref("tenant", id),
            version = 1,
            commandId = "c-$id",
            requestId = "r-$id",
            commandType = "$type.Act",
            commitTime = 1_700_000_000_000L,
            events = listOf(EventRecord("$type.Acted", 1, "{}")),
            scope = Scope.NONE,
        )
        return documents.documentOf(0, stream, transport = null)
            .append(ID, positionId(0, sequence))
            .append(SEQUENCE, sequence)
            .append(BRANCH, branch)
    }

    private inner class Harness(
        count: Int,
        maxUnions: Int,
        tailBatch: Int = 10,
        mongos: Boolean = false,
    ) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        val counterResponses = ArrayDeque<List<Document>>()
        val counterFindResponses = ArrayDeque<List<Document>>()
        val registryResponses = ArrayDeque<List<Document>>()
        val counterPipelines = ArrayList<List<Bson>>()
        val collectionResponses = HashMap<String, MutableList<List<Document>>>()
        val collectionFindResponses = HashMap<String, MutableList<Document?>>()
        val distinctResponses = HashMap<String, MutableList<List<Int>>>()
        val collectionPipelines = HashMap<String, MutableList<List<Bson>>>()

        private val session: ClientSession = mockk(relaxed = true)
        private val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                findIterableOf(counterFindResponses.removeFirst())
            }
            every { aggregate(any<List<Bson>>()) } answers {
                counterPipelines += firstArg<List<Bson>>()
                iterableOf(counterResponses.removeFirst())
            }
            every { aggregate(any<ClientSession>(), any<List<Bson>>()) } answers {
                counterPipelines += secondArg<List<Bson>>()
                iterableOf(counterResponses.removeFirst())
            }
        }
        private val committedRegistry: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { find(any<Bson>()) } answers {
                findIterableOf(registryResponses.removeFirstOrNull().orEmpty())
            }
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } answers {
                val colName = firstArg<String>()
                val committed = mockk<MongoCollection<Document>>(relaxed = true) {
                    every { distinct(any<String>(), any<Bson>(), Int::class.javaObjectType) } answers {
                        distinctIterableOf(distinctResponses[colName]?.removeFirstOrNull().orEmpty())
                    }
                    every { find(any<Bson>()) } answers {
                        val doc = collectionFindResponses[colName]?.removeFirstOrNull()
                        findIterableOf(listOfNotNull(doc))
                    }
                    every { aggregate(any<List<Bson>>()) } answers {
                        collectionPipelines.getOrPut(colName) { ArrayList() } += firstArg<List<Bson>>()
                        iterableOf(collectionResponses[colName]?.removeFirstOrNull().orEmpty())
                    }
                    every { aggregate(any<ClientSession>(), any<List<Bson>>()) } answers {
                        collectionPipelines.getOrPut(colName) { ArrayList() } += secondArg<List<Bson>>()
                        iterableOf(collectionResponses[colName]?.removeFirstOrNull().orEmpty())
                    }
                }
                mockk(relaxed = true) {
                    every { withReadConcern(ReadConcern.MAJORITY) } returns committed
                    every { withWriteConcern(WriteConcern.MAJORITY) } returns this
                    every { withTimeout(any(), any()) } returns this
                }
            }
        }
        private val known = types.zip(names).map { (type, name) ->
            AggregateCollection(type.name, name, database, 5_000L, context)
        }
        val collections: MongoLogCollections = mockk {
            every { known() } returns known
            every { register() } returns known
        }
        val sequencer = MongoSequencer(mockk(relaxed = true), "reader", MongoEventLog.BLOCK, 2)
        val reads = MongoTailReads(
            client = client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            documents = documents,
            tailBatch = tailBatch,
            committedRegistry = committedRegistry,
            context = context,
            doneBlocks = DoneBlocks(),
            mongos = mongos,
            maxUnions = maxUnions,
        )
    }

    private fun findIterableOf(docs: List<Document>): FindIterable<Document> {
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
            every { hint(any<Bson>()) } returns this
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

    private fun iterableOf(docs: List<Document>): AggregateIterable<Document> {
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
