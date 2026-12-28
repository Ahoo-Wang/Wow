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
import com.mongodb.MongoClientSettings
import com.mongodb.MongoNamespace
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.lastPositionId
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * Verifies that [MongoTailReads] (`window`, `beyond`, `confirm`) and [MongoFrontier] (`settledThrough`) execute direct
 * per-collection shard-targeted `_id`-hinted `find` queries over majority-committed collections with zero `$unionWith`
 * aggregations (#11591), preserving strict sequence ordering, window bounds, hole/seal finality, causal confirmation,
 * and frontier semantics across 24 aggregate collections.
 */
class MongoTailReadsDirectFindTest {
    private val context = "shop"
    private val documents = MongoLogDocuments(context)

    @Test
    fun `24-collection window read uses direct shard-targeted _id-hinted finds with zero aggregations and merges in sequence order`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 10)
        harness.counterFindResponses += listOf(counter(reserved = 20))
        harness.collectionFindResponses[harness.names[23]] = mutableListOf(
            listOf(streamDoc(partition = 2, sequence = 11, id = "a23-11", type = harness.types[23])),
        )
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(streamDoc(partition = 2, sequence = 12, id = "a0-12", type = harness.types[0])),
        )
        harness.collectionFindResponses[harness.names[12]] = mutableListOf(
            listOf(streamDoc(partition = 2, sequence = 13, id = "a12-13", type = harness.types[12])),
        )
        harness.collectionFindResponses[harness.names[7]] = mutableListOf(
            listOf(gapDoc(partition = 2, sequence = 14)),
        )
        harness.collectionFindResponses[harness.names[19]] = mutableListOf(
            listOf(streamDoc(partition = 2, sequence = 15, id = "a19-15", type = harness.types[19])),
        )
        harness.collectionFindResponses[harness.names[3]] = mutableListOf(
            listOf(streamDoc(partition = 2, sequence = 16, id = "a3-16", type = harness.types[3])),
        )

        val batch = harness.reads.read(partition = 2, last = 10)

        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            11L to "a23-11",
            12L to "a0-12",
            13L to "a12-13",
            15L to "a19-15",
            16L to "a3-16",
        )
        batch.through.assert().isEqualTo(16L)
        batch.missing.assert().isNull()
        batch.again.assert().isFalse()
        batch.sealing.assert().isFalse()

        // Zero aggregation pipelines on counters or any aggregate collection.
        harness.counterAggregates.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()
        harness.counterFinds.assert().hasSize(1)

        val expectedRange = Filters.and(
            Filters.eq(PARTITION, 2),
            Filters.gt(ID, positionId(2, 10)),
            Filters.lte(ID, positionId(2, 20)),
        )
        harness.names.forEach { name ->
            val finds = harness.collectionFinds[name]
            finds.assert().isNotNull().hasSize(1)
            toBson(finds!!.single().filter).assert().isEqualTo(toBson(expectedRange))
            finds.single().session.assert().isNull()
            toBson(finds.single().hint!!).assert().isEqualTo(toBson(Document(ID, 1)))
            finds.single().limit.assert().isEqualTo(10)
            finds.single().batchSize.assert().isEqualTo(10)
        }
    }

    @Test
    fun `24-collection window read respects tailBatch limit and signals again when the run reaches window end`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 3)
        harness.counterFindResponses += listOf(counter(reserved = 20))
        harness.collectionFindResponses[harness.names[20]] = mutableListOf(
            listOf(streamDoc(partition = 0, sequence = 13, id = "a20-13", type = harness.types[20])),
        )
        harness.collectionFindResponses[harness.names[2]] = mutableListOf(
            listOf(streamDoc(partition = 0, sequence = 11, id = "a2-11", type = harness.types[2])),
        )
        harness.collectionFindResponses[harness.names[15]] = mutableListOf(
            listOf(streamDoc(partition = 0, sequence = 12, id = "a15-12", type = harness.types[15])),
        )

        val batch = harness.reads.read(partition = 0, last = 10)

        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            11L to "a2-11",
            12L to "a15-12",
            13L to "a20-13",
        )
        batch.through.assert().isEqualTo(13L)
        batch.missing.assert().isNull()
        batch.again.assert().isTrue()
        harness.counterAggregates.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()

        val expectedRange = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 10)),
            Filters.lte(ID, positionId(0, 13)),
        )
        harness.collectionFinds.values.flatten().forEach { recorded ->
            toBson(recorded.filter).assert().isEqualTo(toBson(expectedRange))
            toBson(recorded.hint!!).assert().isEqualTo(toBson(Document(ID, 1)))
            recorded.limit.assert().isEqualTo(3)
            recorded.batchSize.assert().isEqualTo(3)
        }
    }

    @Test
    fun `missing counter refuses immediately via direct find without querying any aggregate collection`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 10)
        harness.counterFindResponses.addLast(emptyList())

        assertThrownBy<IllegalStateException> { harness.reads.read(partition = 0, last = 0) }
            .hasMessage("The log of $context has no counter of partition 0.")
        harness.counterFinds.assert().hasSize(1)
        harness.counterAggregates.assert().isEmpty()
        harness.collectionFinds.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()
    }

    @Test
    fun `beyond probes collections via direct _id-hinted limit-1 finds with zero aggregations and short-circuits on first hit`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 4)
        harness.counterFindResponses += listOf(counter(reserved = 100))
        // Window (1..4) is empty in every collection; beyond probe hits on collection index 5.
        harness.collectionFindResponses[harness.names[5]] = mutableListOf(
            emptyList(),
            listOf(Document(ID, positionId(0, 50))),
        )

        val batch = harness.reads.read(partition = 0, last = 0)

        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(0L)
        batch.missing.assert().isEqualTo(1L)
        harness.counterAggregates.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()

        val expectedBeyond = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 4)),
            Filters.lte(ID, lastPositionId(0)),
        )
        // Collections 0..5 ran 1 window find + 1 beyond find; collections 6..23 ran only 1 window find.
        for (index in 0..5) {
            val finds = harness.collectionFinds[harness.names[index]]!!
            finds.assert().hasSize(2)
            toBson(finds[1].filter).assert().isEqualTo(toBson(expectedBeyond))
            toBson(finds[1].projection!!).assert().isEqualTo(toBson(ID_ONLY))
            finds[1].limit.assert().isEqualTo(1)
            toBson(finds[1].hint!!).assert().isEqualTo(toBson(Document(ID, 1)))
        }
        for (index in 6 until COLLECTIONS) {
            harness.collectionFinds[harness.names[index]]!!.assert().hasSize(1)
        }
    }

    @Test
    fun `mongos window and causal confirm run direct finds in the same causal session with zero aggregations`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 10, mongos = true)
        harness.counterFindResponses += listOf(counter(reserved = 10))
        // Window read sees stream at seq 1 in coll 0 and final seal placeholder at seq 2 in coll 1;
        // lagging shard hides stream at seq 2 in coll 23 during window, then confirm recovers it.
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(streamDoc(partition = 0, sequence = 1, id = "a0-1", type = harness.types[0])),
            emptyList(),
        )
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(
            listOf(sealedDoc(partition = 0, sequence = 2)),
            emptyList(),
        )
        harness.collectionFindResponses[harness.names[23]] = mutableListOf(
            emptyList(),
            listOf(streamDoc(partition = 0, sequence = 2, id = "a23-recovered", type = harness.types[23])),
        )

        val batch = harness.reads.read(partition = 0, last = 0)

        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            1L to "a0-1",
            2L to "a23-recovered",
        )
        batch.through.assert().isEqualTo(2L)
        batch.missing.assert().isNull()
        harness.counterAggregates.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()
        verify(exactly = 1) {
            harness.client.startSession(match<ClientSessionOptions> { it.isCausallyConsistent == true })
        }
        verify(exactly = 1) { harness.session.close() }
        // Counter read and confirming finds share the causal session; window finds stay session-free (no afterClusterTime).
        harness.counterFinds.single().session.assert().isSameAs(harness.session)
        harness.names.forEach { name ->
            val finds = harness.collectionFinds[name]!!
            finds.assert().hasSize(2)
            val (windowFind, confirmFind) = finds
            windowFind.session.assert().isNull()
            toBson(windowFind.hint!!).assert().isEqualTo(toBson(Document(ID, 1)))
            windowFind.limit.assert().isEqualTo(10)
            windowFind.batchSize.assert().isEqualTo(10)

            confirmFind.session.assert().isSameAs(harness.session)
            toBson(confirmFind.hint!!).assert().isEqualTo(toBson(Document(ID, 1)))
            confirmFind.limit.assert().isEqualTo(1)
            confirmFind.batchSize.assert().isEqualTo(1)
        }
        val expectedConfirm = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.and(
                Filters.gte(ID, positionId(0, 2)),
                Filters.lte(ID, positionId(0, 2)),
            ),
            Filters.exists(VERSION),
        )
        toBson(harness.collectionFinds[harness.names[23]]!![1].filter).assert().isEqualTo(toBson(expectedConfirm))
    }

    @Test
    fun `mongos confirm recovers multiple hidden streams from one collection with limit and batchSize matching sequences`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 10, mongos = true)
        harness.counterFindResponses += listOf(counter(reserved = 10))
        // Sealed span 2..4 in coll 0 hides two committed streams (2 and 4) in coll 23; seq 3 is genuinely empty.
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(
                streamDoc(partition = 0, sequence = 1, id = "a0-1", type = harness.types[0]),
                sealedDoc(partition = 0, sequence = 2),
                sealedDoc(partition = 0, sequence = 3),
                sealedDoc(partition = 0, sequence = 4),
            ),
            emptyList(),
        )
        harness.collectionFindResponses[harness.names[23]] = mutableListOf(
            emptyList(),
            listOf(
                streamDoc(partition = 0, sequence = 2, id = "a23-2", type = harness.types[23]),
                streamDoc(partition = 0, sequence = 4, id = "a23-4", type = harness.types[23]),
            ),
        )

        val batch = harness.reads.read(partition = 0, last = 0)

        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            1L to "a0-1",
            2L to "a23-2",
            4L to "a23-4",
        )
        batch.through.assert().isEqualTo(4L)
        batch.missing.assert().isNull()
        harness.names.forEach { name ->
            val confirmFind = harness.collectionFinds[name]!![1]
            confirmFind.session.assert().isSameAs(harness.session)
            confirmFind.limit.assert().isEqualTo(3)
            confirmFind.batchSize.assert().isEqualTo(3)
        }
    }

    @Test
    fun `non-final seal placeholder stops run as sealing without sending mongos confirmation`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 10, mongos = true)
        val openBlock = MongoSequencer.OpenBlock("z", 1L, 5L, listOf(harness.names[0], harness.names[1]))
        harness.counterFindResponses += listOf(counter(reserved = 5, blocks = listOf(openBlock)))
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(streamDoc(partition = 0, sequence = 1, id = "a0-1", type = harness.types[0])),
        )
        harness.collectionFindResponses[harness.names[1]] = mutableListOf(
            listOf(sealedDoc(partition = 0, sequence = 2)),
        )

        val batch = harness.reads.read(partition = 0, last = 0)

        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(1L to "a0-1")
        batch.through.assert().isEqualTo(1L)
        batch.missing.assert().isEqualTo(2L)
        batch.sealing.assert().isTrue()
        harness.counterAggregates.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()
        // Only the 1 window find per collection; zero confirming finds.
        harness.names.forEach { name -> harness.collectionFinds[name]!!.assert().hasSize(1) }
    }

    @Test
    fun `MongoFrontier settles 24 collections via direct shard-targeted _id-hinted finds with zero aggregations`() {
        val harness = Harness(count = COLLECTIONS, tailBatch = 10)
        val openBlock = MongoSequencer.OpenBlock("n1", 1L, 4L, listOf(harness.names[0], harness.names[23]))
        val counterDoc = counter(reserved = 4, blocks = listOf(openBlock))
        // 1st counter find in frontierOf, 2nd counter find in settledThrough.
        harness.counterFindResponses += listOf(counterDoc)
        harness.counterFindResponses += listOf(counterDoc)
        harness.collectionFindResponses[harness.names[0]] = mutableListOf(
            listOf(Document(SEQUENCE, 1L)),
        )
        harness.collectionFindResponses[harness.names[11]] = mutableListOf(
            listOf(Document(SEQUENCE, 2L).append(GAP, GAP_FAILED)),
        )
        // Sequence 3 is a non-final seal placeholder (block still open) -> frontier must stop at 2.
        harness.collectionFindResponses[harness.names[23]] = mutableListOf(
            listOf(Document(SEQUENCE, 3L).append(GAP, GAP_SEALED), Document(SEQUENCE, 4L)),
        )

        val frontier = MongoFrontier(
            harness.committedCounters,
            harness.collections,
            harness.sequencer,
            window = 10,
            headOf = { 4L },
        )

        frontier.frontierOf(0).assert().isEqualTo(2L)
        harness.counterAggregates.assert().isEmpty()
        harness.collectionAggregates.assert().isEmpty()

        val expectedRange = Filters.and(
            Filters.eq(PARTITION, 0),
            Filters.gt(ID, positionId(0, 0)),
            Filters.lte(ID, positionId(0, 4)),
        )
        harness.names.forEach { name ->
            val finds = harness.collectionFinds[name]
            finds.assert().isNotNull().hasSize(1)
            toBson(finds!!.single().filter).assert().isEqualTo(toBson(expectedRange))
            toBson(finds.single().hint!!).assert().isEqualTo(toBson(Document(ID, 1)))
            finds.single().limit.assert().isEqualTo(4)
            finds.single().batchSize.assert().isEqualTo(4)
        }
    }

    private fun toBson(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private fun counter(reserved: Long, blocks: List<MongoSequencer.OpenBlock> = emptyList()): Document {
        val encoded = blocks.map { block ->
            Document("node", block.node)
                .append("from", block.from)
                .append("to", block.to)
                .append("collections", block.collections)
        }
        return Document(SEQUENCE, reserved).append(MongoSequencer.BLOCKS, encoded)
    }

    private fun gapDoc(partition: Int, sequence: Long): Document =
        Document(ID, positionId(partition, sequence))
            .append(PARTITION, partition)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_FAILED)

    private fun sealedDoc(partition: Int, sequence: Long): Document =
        Document(ID, positionId(partition, sequence))
            .append(PARTITION, partition)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_SEALED)

    private fun streamDoc(partition: Int, sequence: Long, id: String, type: AggregateType): Document {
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
        return documents.documentOf(partition, stream, transport = null)
            .append(ID, positionId(partition, sequence))
            .append(SEQUENCE, sequence)
    }

    private data class RecordedFind(
        val filter: Bson,
        val session: ClientSession?,
        var projection: Bson? = null,
        var hint: Bson? = null,
        var limit: Int? = null,
        var batchSize: Int? = null,
    )

    private inner class Harness(
        count: Int,
        tailBatch: Int = 10,
        mongos: Boolean = false,
    ) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        val counterFindResponses = ArrayDeque<List<Document>>()
        val counterFinds = ArrayList<RecordedFind>()
        val counterAggregates = ArrayList<List<Bson>>()
        val collectionFindResponses = HashMap<String, MutableList<List<Document>>>()
        val collectionFinds = HashMap<String, MutableList<RecordedFind>>()
        val collectionAggregates = HashMap<String, MutableList<List<Bson>>>()

        val session: ClientSession = mockk(relaxed = true)
        val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                val recorded = RecordedFind(firstArg(), session = null)
                counterFinds += recorded
                findIterableOf(counterFindResponses.removeFirstOrNull().orEmpty(), recorded)
            }
            every { find(any<ClientSession>(), any<Bson>()) } answers {
                val recorded = RecordedFind(secondArg(), session = firstArg())
                counterFinds += recorded
                findIterableOf(counterFindResponses.removeFirstOrNull().orEmpty(), recorded)
            }
            every { aggregate(any<List<Bson>>()) } answers {
                counterAggregates += firstArg<List<Bson>>()
                aggregateIterableOf(emptyList())
            }
            every { aggregate(any<ClientSession>(), any<List<Bson>>()) } answers {
                counterAggregates += secondArg<List<Bson>>()
                aggregateIterableOf(emptyList())
            }
        }
        private val committedRegistry: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { find(any<Bson>()) } answers { findIterableOf(emptyList(), RecordedFind(firstArg(), null)) }
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } answers {
                val colName = firstArg<String>()
                val committed = mockk<MongoCollection<Document>>(relaxed = true) {
                    every { find(any<Bson>()) } answers {
                        val recorded = RecordedFind(firstArg(), session = null)
                        collectionFinds.getOrPut(colName) { ArrayList() } += recorded
                        val docs = collectionFindResponses[colName]?.removeFirstOrNull().orEmpty()
                        findIterableOf(docs, recorded)
                    }
                    every { find(any<ClientSession>(), any<Bson>()) } answers {
                        val recorded = RecordedFind(secondArg(), session = firstArg())
                        collectionFinds.getOrPut(colName) { ArrayList() } += recorded
                        val docs = collectionFindResponses[colName]?.removeFirstOrNull().orEmpty()
                        findIterableOf(docs, recorded)
                    }
                    every { aggregate(any<List<Bson>>()) } answers {
                        collectionAggregates.getOrPut(colName) { ArrayList() } += firstArg<List<Bson>>()
                        aggregateIterableOf(emptyList())
                    }
                    every { aggregate(any<ClientSession>(), any<List<Bson>>()) } answers {
                        collectionAggregates.getOrPut(colName) { ArrayList() } += secondArg<List<Bson>>()
                        aggregateIterableOf(emptyList())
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
            every { knownOrNull() } returns known
            every { known() } returns known
            every { register() } returns known
            every { register(any()) } returns known
        }
        val sequencer = MongoSequencer(mockk(relaxed = true), "reader", MongoEventLog.BLOCK, 4)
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
            primary = { FIXED_PRIMARY },
        )
    }

    private fun findIterableOf(docs: List<Document>, recorded: RecordedFind): FindIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val inner = docs.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { inner.hasNext() }
                every { next() } answers { inner.next() }
            }
        }
        return mockk(relaxed = true) {
            every { projection(any()) } answers {
                recorded.projection = firstArg()
                this@mockk
            }
            every { sort(any()) } returns this
            every { limit(any()) } answers {
                recorded.limit = firstArg()
                this@mockk
            }
            every { hint(any<Bson>()) } answers {
                recorded.hint = firstArg()
                this@mockk
            }
            every { batchSize(any()) } answers {
                recorded.batchSize = firstArg()
                this@mockk
            }
            every { first() } answers { docs.firstOrNull() }
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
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

    private companion object {
        const val COLLECTIONS = 24
    }
}
