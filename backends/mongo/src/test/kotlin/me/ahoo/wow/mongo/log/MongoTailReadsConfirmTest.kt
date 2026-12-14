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
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BRANCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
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
 * Unit tests for causal confirmation of final seal placeholders on a mongos (#7619): a replica set never starts a
 * session or confirms, a mongos confirms only when the run is about to step over a final seal placeholder with no
 * entry, and any stream recovered by the confirming read is delivered in sequence order.
 */
class MongoTailReadsConfirmTest {
    private val context = "shop"
    private val order = AggregateType(context, "order")
    private val refund = AggregateType(context, "refund")
    private val documents = MongoLogDocuments(context)

    @Test
    fun `on a replica set stepping over a final seal placeholder starts no session and sends no confirmation`() {
        val harness = Harness(mongos = false)
        harness.mainDocs = listOf(
            counter(reserved = 5),
            sealedDoc(sequence = 2, branch = 0),
        )
        val batch = harness.reads.read(0, 1)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(2)
        verify(exactly = 0) { harness.client.startSession(any<ClientSessionOptions>()) }
        harness.confirmPipelines.assert().isEmpty()
    }

    @Test
    fun `on a mongos a read with no final seal placeholder to step over sends no confirmation`() {
        val harness = Harness(mongos = true)
        // 1. Streams only.
        harness.mainDocs = listOf(counter(reserved = 5), streamDoc(1, "o-1", order, branch = 0))
        harness.reads.read(0, 0).entries.map { it.stream.ref.id }.assert().containsExactly("o-1")
        harness.confirmPipelines.assert().isEmpty()

        // 2. Non-final seal placeholder (its block is still listed on the counter).
        harness.mainDocs = listOf(
            counter(reserved = 5, blocks = listOf(MongoSequencer.OpenBlock("z", 1, 5, listOf(harness.orderName)))),
            sealedDoc(sequence = 2, branch = 0),
        )
        harness.reads.read(0, 1).through.assert().isEqualTo(1)
        harness.confirmPipelines.assert().isEmpty()

        // 3. Final seal placeholder whose sequence already has a stream in the main read.
        harness.mainDocs = listOf(
            counter(reserved = 5),
            sealedDoc(sequence = 2, branch = 0),
            streamDoc(2, "r-1", refund, branch = 1),
        )
        harness.reads.read(0, 1).entries.map { it.stream.ref.id }.assert().containsExactly("r-1")
        harness.confirmPipelines.assert().isEmpty()

        // 4. Final seal placeholder past a missing sequence (run stops at 2, does not step over 3).
        harness.mainDocs = listOf(
            counter(reserved = 5),
            sealedDoc(sequence = 3, branch = 0),
        )
        harness.reads.read(0, 1).through.assert().isEqualTo(1)
        harness.confirmPipelines.assert().isEmpty()
    }

    @Test
    fun `on a mongos stepping over a final seal placeholder sends one confirmation in the same causal session`() {
        val harness = Harness(mongos = true)
        harness.mainDocs = listOf(
            counter(reserved = 5),
            sealedDoc(sequence = 2, branch = 0),
            streamDoc(3, "o-3", order, branch = 0),
        )
        harness.confirmDocs = emptyList()

        val batch = harness.reads.read(0, 1)
        batch.entries.map { it.stream.ref.id }.assert().containsExactly("o-3")
        batch.through.assert().isEqualTo(3)
        harness.confirmPipelines.assert().hasSize(1)
        verify(exactly = 1) {
            harness.client.startSession(match<ClientSessionOptions> { it.isCausallyConsistent == true })
        }
        verify(exactly = 1) { harness.session.close() }
        verify(exactly = 1) { harness.committedCounters.aggregate(harness.session, any<List<Bson>>()) }
        verify(exactly = 1) { harness.committedOrder.aggregate(harness.session, any<List<Bson>>()) }
    }

    @Test
    fun `on a mongos a stream the confirmation finds is delivered in sequence order and respects tailBatch`() {
        val harness = Harness(mongos = true, tailBatch = 2)
        // Sequence 1 is a stream, sequence 2 is a final seal placeholder hiding refund stream r-2.
        harness.mainDocs = listOf(
            counter(reserved = 5),
            streamDoc(1, "o-1", order, branch = 0),
            sealedDoc(sequence = 2, branch = 0),
        )
        harness.confirmDocs = listOf(streamDoc(2, "r-2", refund, branch = 1))

        val batch = harness.reads.read(0, 0)
        batch.entries.map { it.position.sequence to it.stream.ref.id }.assert()
            .containsExactly(1L to "o-1", 2L to "r-2")
        batch.through.assert().isEqualTo(2)
        harness.confirmPipelines.assert().hasSize(1)
    }

    @Test
    fun `a contiguous sealed span confirms by id range while non-contiguous sealed sequences confirm by id in`() {
        val harness = Harness(mongos = true)
        // Contiguous sealed span 2..4 -> $gte / $lte filter.
        harness.mainDocs = listOf(
            counter(reserved = 10),
            sealedDoc(sequence = 2, branch = 0),
            sealedDoc(sequence = 3, branch = 0),
            sealedDoc(sequence = 4, branch = 0),
        )
        harness.reads.read(0, 1)
        val contiguousMatch = harness.confirmPipelines.single().first().toBsonDocument().getDocument("\$match")
        contiguousMatch.toJson().assert()
            .contains("\"\$gte\": ${positionId(0, 2)}")
            .contains("\"\$lte\": ${positionId(0, 4)}")
            .contains("\"\$exists\": true")

        // Non-contiguous sealed sequences 2 and 4 with stream at 3 -> $in filter (does not re-fetch sequence 3).
        harness.confirmPipelines.clear()
        harness.mainDocs = listOf(
            counter(reserved = 10),
            sealedDoc(sequence = 2, branch = 0),
            streamDoc(3, "o-3", order, branch = 0),
            sealedDoc(sequence = 4, branch = 0),
        )
        harness.reads.read(0, 1)
        val sparseMatch = harness.confirmPipelines.single().first().toBsonDocument().getDocument("\$match")
        sparseMatch.toJson().assert()
            .contains("\"\$in\": [${positionId(0, 2)}, ${positionId(0, 4)}]")
            .contains("\"\$exists\": true")
    }

    @Test
    fun `read refuses a partition whose counter document is missing on replica set and mongos`() {
        val expected = "The log of $context has no counter of partition 0."
        // Replica set: entries exist in collections, counter document is absent.
        val replica = Harness(mongos = false)
        replica.mainDocs = listOf(streamDoc(1, "o-1", order, branch = 0))
        assertThrownBy<IllegalStateException> { replica.reads.read(0, 0) }.hasMessage(expected)

        // Mongos: counter document is absent; refusal still closes the causal session without confirming.
        val sharded = Harness(mongos = true)
        sharded.mainDocs = listOf(sealedDoc(sequence = 2, branch = 0))
        assertThrownBy<IllegalStateException> { sharded.reads.read(0, 1) }.hasMessage(expected)
        verify(exactly = 1) { sharded.session.close() }
        sharded.confirmPipelines.assert().isEmpty()
    }

    @Test
    fun `read treats a counter document without a sequence field as zero reserved`() {
        val harness = Harness(mongos = false, tailBatch = 2)
        // Counter document is present (no branch field), but lacks the `sequence` field.
        harness.mainDocs = listOf(
            Document(),
            sealedDoc(sequence = 2, branch = 0),
        )
        val batch = harness.reads.read(0, 1)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(1)
        batch.missing.assert().isEqualTo(2L)
        batch.sealing.assert().isTrue()

        // Counter without sequence also triggers unread=false when nothing is past run.
        harness.mainDocs = listOf(Document())
        val empty = harness.reads.read(0, 0)
        empty.entries.assert().isEmpty()
        empty.through.assert().isEqualTo(0)
        empty.missing.assert().isNull()

        // Counter with sequence past end exercises the non-null sequence path of unread/pastWindow.
        harness.mainDocs = listOf(counter(reserved = 10))
        val beyond = harness.reads.read(0, 0)
        beyond.through.assert().isEqualTo(0)
        beyond.missing.assert().isNull()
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

    private inner class Harness(mongos: Boolean, tailBatch: Int = 10) {
        val orderName: String = MongoNames.of(MongoEventLog.PREFIX, context, order.name)
        val refundName: String = MongoNames.of(MongoEventLog.PREFIX, context, refund.name)
        var mainDocs: List<Document> = emptyList()
        var confirmDocs: List<Document> = emptyList()
        val confirmPipelines = ArrayList<List<Bson>>()

        val session: ClientSession = mockk(relaxed = true)
        val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        val committedCounters: MongoCollection<Document> = mockk {
            every { aggregate(any<List<Bson>>()) } answers { iterableOf(mainDocs) }
            every { aggregate(any<ClientSession>(), any<List<Bson>>()) } answers { iterableOf(mainDocs) }
        }
        val committedOrder: MongoCollection<Document> = mockk {
            val pipeline = slot<List<Bson>>()
            every { aggregate(any<ClientSession>(), capture(pipeline)) } answers {
                confirmPipelines += pipeline.captured
                iterableOf(confirmDocs)
            }
        }
        private val orderRaw: MongoCollection<Document> = mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns committedOrder
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
        private val refundRaw: MongoCollection<Document> = mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns this
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
        private val claimsRaw: MongoCollection<Document> = mockk(relaxed = true) {
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(orderName) } returns orderRaw
            every { getCollection(refundName) } returns refundRaw
            every { getCollection(match { it.startsWith("wow_claim__") }) } returns claimsRaw
        }
        private val known = listOf(
            AggregateCollection(order.name, orderName, database, 5_000L, context),
            AggregateCollection(refund.name, refundName, database, 5_000L, context),
        )
        private val collections: MongoLogCollections = mockk {
            every { known() } returns known
            every { register() } returns known
        }
        private val sequencer = MongoSequencer(mockk(relaxed = true), "reader", MongoEventLog.BLOCK, 1)
        val reads = MongoTailReads(
            client,
            committedCounters,
            collections,
            sequencer,
            documents,
            tailBatch,
            mockk(relaxed = true),
            context,
            DoneBlocks(),
            mongos,
        )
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
