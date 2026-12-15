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

import com.mongodb.MongoException
import com.mongodb.ReadConcern
import com.mongodb.WriteConcern
import com.mongodb.client.AggregateIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BRANCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Unit tests for finishing half-sealed done blocks in [MongoTailReads.read] (#7650), covering every safety branch
 * (plain missing sequence, unlisted collection, `ddl: none` seal refusal, transient [MongoException], and success).
 */
class MongoHalfSealedDoneBlockTest {
    private val context = "shop"
    private val order = AggregateType(context, "order")
    private val refund = AggregateType(context, "refund")
    private val orderName = MongoNames.of(MongoEventLog.PREFIX, context, order.name)
    private val refundName = MongoNames.of(MongoEventLog.PREFIX, context, refund.name)
    private val block = MongoSequencer.OpenBlock("stopped", 1L, 3L, listOf(orderName, refundName))

    @Test
    fun `finishes a half-sealed done block after the grace and removes it from the counter`() {
        val harness = Harness()
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

        harness.triggerReadThrough()

        verify(exactly = 1) { harness.placeholders.sealCollections(0, block) }
        verify(exactly = 1) { harness.sequencer.remove(0, block) }
    }

    @Test
    fun `leaves a block with a plain missing sequence alone without sealing`() {
        val harness = Harness()
        // No seal placeholder at sequence 1 -> genuine gap, must not be sealed by DoneBlocks.
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)))

        harness.triggerReadThrough()

        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        verify(exactly = 0) { harness.sequencer.remove(any(), any()) }
    }

    @Test
    fun `leaves a half-sealed block alone when a named collection is not listed in the registry`() {
        val harness = Harness(allListed = false)
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

        harness.triggerReadThrough()

        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        verify(exactly = 0) { harness.sequencer.remove(any(), any()) }
    }

    @Test
    fun `leaves a half-sealed block alone and logs once when ddl none refuses the seal`() {
        val harness = Harness(sealRefusal = "refund lacks unique keys")
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

        harness.triggerReadThrough()
        // A second grace within the warning cooldown also skips sealing without throwing.
        harness.time += GRACE
        harness.reads.read(0, 3)

        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        verify(exactly = 0) { harness.sequencer.remove(any(), any()) }
    }

    @Test
    fun `keeps the block listed when finishing the seal returns false or throws MongoException`() {
        val unsealed = Harness(sealResult = false)
        unsealed.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))
        unsealed.triggerReadThrough()
        verify(exactly = 1) { unsealed.placeholders.sealCollections(0, block) }
        verify(exactly = 0) { unsealed.sequencer.remove(any(), any()) }

        val failing = Harness(sealFailure = MongoException("transient"))
        failing.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))
        val batch = failing.triggerReadThrough()
        batch.through.assert().isEqualTo(3)
        verify(exactly = 1) { failing.placeholders.sealCollections(0, block) }
        verify(exactly = 0) { failing.sequencer.remove(any(), any()) }
    }

    @Test
    fun `does not seal when the counter no longer lists the block at readThrough time`() {
        val harness = Harness()
        // Counter at readThrough has reserved=0 (stale counter) and no blocks, so seq 1 is in notFinal via seq > reserved.
        harness.readThroughDocs = listOf(counter(reserved = 0, blocks = emptyList()), sealedDoc(1))

        harness.triggerReadThrough()

        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        verify(exactly = 0) { harness.sequencer.remove(any(), any()) }
    }

    private fun counter(reserved: Long, blocks: List<MongoSequencer.OpenBlock>): Document {
        val encoded = blocks.map { b ->
            Document("node", b.node)
                .append("from", b.from)
                .append("to", b.to)
                .append("collections", b.collections)
        }
        return Document(SEQUENCE, reserved).append(MongoSequencer.BLOCKS, encoded)
    }

    private fun sealedDoc(sequence: Long): Document =
        Document(ID, positionId(0, sequence))
            .append(PARTITION, 0)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_SEALED)
            .append(BRANCH, 0)

    private inner class Harness(
        allListed: Boolean = true,
        sealRefusal: String? = null,
        sealResult: Boolean = true,
        sealFailure: MongoException? = null,
    ) {
        val time = TestTimeSource()
        var readThroughDocs: List<Document> = emptyList()
        private var calls = 0
        private val mainDocs = listOf(counter(reserved = 5, blocks = listOf(block)))

        private val client: MongoClient = mockk(relaxed = true)
        private val committedCounters: MongoCollection<Document> = mockk {
            every { aggregate(any<List<Bson>>()) } answers {
                // First call is initial tail read; second call is tail read after grace; third call is readThrough.
                val docs = if (++calls >= 3 && calls % 2 == 1) readThroughDocs else mainDocs
                iterableOf(docs)
            }
        }
        private val raw: MongoCollection<Document> = mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns this
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } returns raw
        }
        private val known = listOf(
            AggregateCollection(order.name, orderName, database, 5_000L, context),
            AggregateCollection(refund.name, refundName, database, 5_000L, context),
        )
        private val collections: MongoLogCollections = mockk {
            every { known() } returns known
            every { register() } returns known
            every { lists(any()) } returns allListed
            every { sealRefusal(any()) } returns sealRefusal
        }
        val sequencer: MongoSequencer = mockk(relaxed = true) {
            every { openBlocks(any()) } answers {
                val doc = firstArg<Document?>()
                doc?.getList(MongoSequencer.BLOCKS, Document::class.java)
                    ?.map(MongoSequencer.OpenBlock::of)
                    .orEmpty()
            }
        }
        val placeholders: MongoLogPlaceholders = mockk {
            if (sealFailure != null) {
                every { sealCollections(any(), any()) } throws sealFailure
            } else {
                every { sealCollections(any(), any()) } returns sealResult
            }
        }
        val reads = MongoTailReads(
            client,
            committedCounters,
            collections,
            sequencer,
            MongoLogDocuments(context),
            tailBatch = 10,
            committedRegistry = mockk(relaxed = true),
            context = context,
            doneBlocks = DoneBlocks(GRACE, time),
            mongos = false,
            placeholders = placeholders,
        )

        fun triggerReadThrough(): TailBatch {
            // Tail starts past the block (last = 3): first read marks the block seen; after GRACE, readThrough runs.
            reads.read(0, 3)
            time += GRACE
            return reads.read(0, 3)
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

    private companion object {
        val GRACE = 30.seconds
    }
}
