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
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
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
 * (plain missing sequence, unlisted collection, `ddl: none` seal refusal, an entry lost in the block, transient
 * [MongoException], and success).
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
    fun `leaves a half-sealed block alone while the log shows that it lost an entry in it, and seals it once not`() {
        val harness = Harness(lost = true)
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

        // The tail itself is past the block: it goes on. A loss shown once is not told yet.
        errors { harness.triggerReadThrough().through.assert().isEqualTo(3) }.assert().isEmpty()
        // Shown by the next grace's look too it is told, and not again within the error's cooldown.
        errors { harness.graces(1) }.single().formattedMessage.assert()
            .contains("Cannot finish a seal begun", "partition 0", "1..3", "stopped", "restore a complete backup")
        errors { harness.graces(1) }.assert().isEmpty()

        verify(exactly = 3) { harness.lostEntries.provenIn(0, block) }
        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        verify(exactly = 0) { harness.sequencer.remove(any(), any()) }

        every { harness.lostEntries.provenIn(any(), any()) } returns false
        harness.graces(1)

        verify(exactly = 1) { harness.placeholders.sealCollections(0, block) }
        verify(exactly = 1) { harness.sequencer.remove(0, block) }
    }

    @Test
    fun `a loss the next look does not show is none, so nothing is told and the seal is finished`() {
        val harness = Harness()
        // As right after a failover: one read is served an older commit point than the one before it.
        every { harness.lostEntries.provenIn(any(), any()) } returnsMany listOf(true, false)
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

        errors { harness.triggerReadThrough() }.assert().isEmpty()
        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        errors { harness.graces(1) }.assert().isEmpty()

        verify(exactly = 1) { harness.placeholders.sealCollections(0, block) }
        verify(exactly = 1) { harness.sequencer.remove(0, block) }
    }

    @Test
    fun `only looks in a row that show a loss tell of it, a failed one between them counting neither way`() {
        // Not sealed by the look that shows none, so the block stays and is looked into again.
        val harness = Harness(sealResult = false)
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))
        every { harness.lostEntries.provenIn(any(), any()) } returnsMany listOf(true, false, true)
        errors { harness.triggerReadThrough() }.assert().isEmpty()
        errors { harness.graces(2) }.assert().describedAs("shown, not shown, shown").isEmpty()

        every { harness.lostEntries.provenIn(any(), any()) } throws MongoException("transient")
        errors { harness.graces(1) }.assert().isEmpty()
        every { harness.lostEntries.provenIn(any(), any()) } returns true
        errors { harness.graces(1) }.assert().hasSize(1)
    }

    @Test
    fun `a look for a lost entry that fails seals nothing, as it proves nothing`() {
        val harness = Harness()
        every { harness.lostEntries.provenIn(any(), any()) } throws MongoException("transient")
        harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

        harness.triggerReadThrough().through.assert().isEqualTo(3)

        verify(exactly = 0) { harness.placeholders.sealCollections(any(), any()) }
        verify(exactly = 0) { harness.sequencer.remove(any(), any()) }
    }

    @Test
    fun `does not look for a lost entry in a block it may not seal at all`() {
        listOf(Harness(allListed = false), Harness(sealRefusal = "refund lacks unique keys")).forEach { harness ->
            harness.readThroughDocs = listOf(counter(reserved = 5, blocks = listOf(block)), sealedDoc(1))

            harness.triggerReadThrough()

            verify(exactly = 0) { harness.lostEntries.provenIn(any(), any()) }
        }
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

    private inner class Harness(
        allListed: Boolean = true,
        sealRefusal: String? = null,
        sealResult: Boolean = true,
        sealFailure: MongoException? = null,
        lost: Boolean = false,
    ) {
        val time = TestTimeSource()
        val lostEntries: MongoLostEntries = mockk {
            every { provenIn(any(), any()) } returns lost
        }

        /** What the readThrough finds: the counter, then what the order collection holds. The refund collection is empty. */
        var readThroughDocs: List<Document> = emptyList()
        private var calls = 0
        private val mainDocs = listOf(counter(reserved = 5, blocks = listOf(block)))
        private var docs = mainDocs

        private val client: MongoClient = mockk(relaxed = true)
        private val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                // A read's counter comes first and says which read the collections' finds after it belong to: the first
                // is the initial tail read; the second the tail read after the grace; the third its readThrough.
                docs = if (++calls >= 3 && calls % 2 == 1) readThroughDocs else mainDocs
                foundOf(docs.take(1))
            }
        }
        private val orderRaw = raw { docs.drop(1) }
        private val otherRaw = raw { emptyList() }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } returns otherRaw
            every { getCollection(orderName) } returns orderRaw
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
            primary = { FIXED_PRIMARY },
            lostEntries = lostEntries,
        )

        fun triggerReadThrough(): TailBatch {
            // Tail starts past the block (last = 3): first read marks the block seen; after GRACE, readThrough runs.
            reads.read(0, 3)
            time += GRACE
            return reads.read(0, 3)
        }

        /** [count] more graces pass, each ending in a read that goes through the block again. */
        fun graces(count: Int) = repeat(count) {
            time += GRACE
            reads.read(0, 3)
        }

        private fun raw(held: () -> List<Document>): MongoCollection<Document> = mockk(relaxed = true) {
            every { withReadConcern(ReadConcern.MAJORITY) } returns this
            every { withWriteConcern(WriteConcern.MAJORITY) } returns this
            every { withTimeout(any(), any()) } returns this
            every { find(any<Bson>()) } answers { foundOf(held()) }
        }
    }

    private companion object {
        val GRACE = 30.seconds
    }
}
