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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoException
import com.mongodb.client.MongoCollection
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.STALL_GRACE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.mongo.log.MongoMissingSequences.Companion.LOST_CONFIRMED
import me.ahoo.wow.mongo.log.MongoMissingSequences.Companion.UNHELD_REPEAT
import me.ahoo.wow.mongo.log.MongoMissingSequences.Companion.UNHELD_WARN
import me.ahoo.wow.mongo.log.MongoMissingSequences.Companion.looksAt
import me.ahoo.wow.mongo.log.MongoMissingSequences.Companion.warnsAt
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import kotlin.time.TestTimeSource

/**
 * When a tail that waits at a sequence no open block holds warns (#6745), and how one keeps an open block in which the
 * log shows that it lost a committed entry (#11581).
 */
class MongoMissingSequencesTest {
    @Test
    fun `a tail warns at its tenth grace without a holder, then once each sixtieth`() {
        (1..UNHELD_REPEAT * 2).filter(::warnsAt).assert().containsExactly(UNHELD_WARN, UNHELD_REPEAT, UNHELD_REPEAT * 2)
    }

    @Test
    fun `a tail looks for a lost entry until it is confirmed, then once each sixtieth grace after`() {
        (1..UNHELD_REPEAT * 2 + LOST_CONFIRMED).filter(::looksAt).assert()
            .containsExactly(1, 2, UNHELD_REPEAT + LOST_CONFIRMED, UNHELD_REPEAT * 2 + LOST_CONFIRMED)
    }

    @Test
    fun `does not seal a foreign open block when a surviving later version proves a committed entry was lost`(): Unit =
        runBlocking {
            // The collection holds sequence 1 (a's v1) and sequence 3 (a's v3); sequence 2 (a's v2) was deleted.
            val docs = listOf(stream("a", 1, 1), stream("a", 3, 3))
            val placeholders = sealsPastGrace(docs)

            verify(exactly = 0) { placeholders.seal(any(), any()) }
        }

    @Test
    fun `seals a foreign open block whose missing sequence is a write its node abandoned`(): Unit = runBlocking {
        val placeholders = sealsPastGrace(listOf(stream("a", 1, 1), stream("b", 1, 3)))

        verify(exactly = 1) { placeholders.seal(0, BLOCK) }
    }

    @Test
    fun `a loss shown twice is told to the operator, and looked for and told again once a minute alone`(): Unit =
        runBlocking {
            val tail = Tail()
            every { tail.lostEntries.provenIn(0, BLOCK) } returns true
            tail.meets(2)

            errors { tail.graces(1) }.assert().describedAs("shown once").isEmpty()
            errors { tail.graces(1) }.single().formattedMessage.assert()
                .contains("partition 0 of shop", "sequence 2", "1..4", "stopped-node", "restore a complete backup")
            verify(exactly = 2) { tail.lostEntries.provenIn(any(), any()) }

            errors { tail.graces(UNHELD_REPEAT - 1) }.assert().isEmpty()
            verify(exactly = 2) { tail.lostEntries.provenIn(any(), any()) }
            errors { tail.graces(1) }.assert().hasSize(1)
            verify(exactly = 3) { tail.lostEntries.provenIn(any(), any()) }

            verify(exactly = 0) { tail.placeholders.seal(any(), any()) }
        }

    @Test
    fun `a loss the next look does not show is none, and the block is sealed`(): Unit = runBlocking {
        val tail = Tail()
        // As right after a failover: one read is served an older commit point than the one before it.
        every { tail.lostEntries.provenIn(0, BLOCK) } returnsMany listOf(true, false)
        tail.meets(2)

        errors { tail.graces(1) }.assert().isEmpty()
        verify(exactly = 0) { tail.placeholders.seal(any(), any()) }
        errors { tail.graces(1) }.assert().isEmpty()
        verify(exactly = 1) { tail.placeholders.seal(0, BLOCK) }
    }

    @Test
    fun `a confirmed loss that is shown no more at a later look lets the block be sealed`(): Unit = runBlocking {
        val tail = Tail()
        every { tail.lostEntries.provenIn(0, BLOCK) } returns true
        tail.meets(2)
        tail.graces(LOST_CONFIRMED)

        every { tail.lostEntries.provenIn(0, BLOCK) } returns false
        tail.graces(UNHELD_REPEAT - 1)
        verify(exactly = 0) { tail.placeholders.seal(any(), any()) }
        tail.graces(1)
        verify(exactly = 1) { tail.placeholders.seal(0, BLOCK) }
    }

    @Test
    fun `another sequence missing, or none, forgets the loss counted before`(): Unit = runBlocking {
        val tail = Tail()
        every { tail.lostEntries.provenIn(0, BLOCK) } returns true
        tail.meets(2)
        errors { tail.graces(LOST_CONFIRMED) }.assert().hasSize(1)

        // Each time the loss is shown once before it is told: at 4, then at 2 again after a read that missed none.
        listOf(listOf(4L), listOf(null, 2L)).forEach { met ->
            met.forEach { tail.meets(it) }
            errors { tail.graces(1) }.assert().describedAs("met $met").isEmpty()
            errors { tail.graces(1) }.assert().describedAs("met $met").hasSize(1)
        }
        verify(exactly = 3 * LOST_CONFIRMED) { tail.lostEntries.provenIn(any(), any()) }
        verify(exactly = 0) { tail.placeholders.seal(any(), any()) }
    }

    @Test
    fun `another block that holds the sequence is looked into for itself`(): Unit = runBlocking {
        val tail = Tail()
        every { tail.lostEntries.provenIn(0, BLOCK) } returns true
        tail.meets(2)
        errors { tail.graces(LOST_CONFIRMED) }.assert().hasSize(1)

        val other = BLOCK.copy(node = "another-node")
        every { tail.lostEntries.provenIn(0, other) } returns true
        tail.blocks = listOf(other)
        errors { tail.graces(1) }.assert().isEmpty()
        errors { tail.graces(1) }.single().formattedMessage.assert().contains("another-node")
        verify(exactly = LOST_CONFIRMED) { tail.lostEntries.provenIn(0, other) }
    }

    @Test
    fun `a look that fails is thrown, seals nothing and counts as no grace`(): Unit = runBlocking {
        val tail = Tail()
        every { tail.lostEntries.provenIn(0, BLOCK) } throws MongoException("transient")
        tail.meets(2)
        repeat(LOST_CONFIRMED) {
            assertThrows<MongoException> { runBlocking { tail.graces(1) } }.message.assert().isEqualTo("transient")
        }

        every { tail.lostEntries.provenIn(0, BLOCK) } returns true
        errors { tail.graces(1) }.assert().describedAs("shown once").isEmpty()
        errors { tail.graces(1) }.assert().hasSize(1)
        verify(exactly = 0) { tail.placeholders.seal(any(), any()) }
    }

    @Test
    fun `a seal begun is not finished over a lost entry either, in this node's own block too`(): Unit = runBlocking {
        listOf(BLOCK, BLOCK.copy(node = LIVE)).forEach { block ->
            val tail = Tail()
            tail.blocks = listOf(block)
            every { tail.lostEntries.provenIn(0, block) } returns true
            tail.meets(2, sealing = true)
            tail.graces(LOST_CONFIRMED, sealing = true)
            verify(exactly = 0) { tail.placeholders.seal(any(), any()) }

            every { tail.lostEntries.provenIn(0, block) } returns false
            tail.meets(3, sealing = true)
            tail.graces(1, sealing = true)
            verify(exactly = 1) { tail.placeholders.seal(0, block) }
        }
    }

    @Test
    fun `a block that may not be sealed at all is not looked into`(): Unit = runBlocking {
        val unlisted = Tail(listed = false)
        unlisted.meets(2)
        errors { unlisted.graces(LOST_CONFIRMED) }.assert().isEmpty()

        val refused = Tail(refusal = "order lacks its unique keys")
        refused.meets(2)
        errors { refused.graces(LOST_CONFIRMED) }.single().formattedMessage.assert().contains("under ddl none")

        listOf(unlisted, refused).forEach { tail ->
            verify(exactly = 0) { tail.lostEntries.provenIn(any(), any()) }
            verify(exactly = 0) { tail.placeholders.seal(any(), any()) }
        }
    }

    /**
     * One tail of partition 0, which waits at a sequence the counter's [blocks] hold: its graces pass as [graces] says,
     * and what the log shows of a lost entry is [lostEntries]' to say.
     */
    private class Tail(listed: Boolean = true, refusal: String? = null) {
        val lostEntries: MongoLostEntries = mockk()
        val placeholders: MongoLogPlaceholders = mockk(relaxed = true)
        var blocks = listOf(BLOCK)
        private val time = TestTimeSource()
        private val counters = countersOf { blocks }
        private val missing = MongoMissingSequences(
            context = "shop",
            partition = 0,
            sequencer = MongoSequencer(counters, node = LIVE, blockSize = 4, partitions = 1),
            placeholders = placeholders,
            collections = mockk {
                every { lists(any()) } returns listed
                every { sealRefusal(any()) } returns refusal
            },
            counters = counters,
            dispatcher = Dispatchers.Unconfined,
            lostEntries = lostEntries,
            time = time,
        )
        private var waitedAt: Long? = null

        /** A read finds [sequence] missing, null for none: the tail waits at it from now. */
        suspend fun meets(sequence: Long?, sealing: Boolean = false) {
            waitedAt = sequence
            missing.met(sequence, sealing).assert().isFalse()
        }

        /** [count] graces pass, a read after each finding the same sequence missing. */
        suspend fun graces(count: Int, sealing: Boolean = false) = repeat(count) {
            time += STALL_GRACE
            missing.met(waitedAt, sealing).assert().isFalse()
        }
    }

    /** What a tail that waits at sequence 2 of [BLOCK] past the grace writes, the log's collection holding [docs]. */
    private suspend fun sealsPastGrace(docs: List<Document>): MongoLogPlaceholders {
        val read = mockk<MongoCollection<Document>> {
            every { find(any<Bson>()) } answers { foundIn(docs, firstArg()) }
        }
        val collection = mockk<AggregateCollection> {
            every { committed } returns read
        }
        val collections = mockk<MongoLogCollections> {
            every { lists(COLLECTION) } returns true
            every { sealRefusal(any()) } returns null
            every { named(COLLECTION) } returns collection
        }
        val counters = countersOf { listOf(BLOCK) }
        val placeholders = mockk<MongoLogPlaceholders>(relaxed = true)
        val missing = MongoMissingSequences(
            context = "shop",
            partition = 0,
            sequencer = MongoSequencer(counters, node = LIVE, blockSize = 4, partitions = 1),
            placeholders = placeholders,
            collections = collections,
            counters = counters,
            dispatcher = Dispatchers.Unconfined,
        )

        missing.met(2L, sealing = false)
        delay(STALL_GRACE * 1.1)
        missing.met(2L, sealing = false)
        return placeholders
    }

    private fun stream(id: String, version: Int, sequence: Long): Document =
        Document(ID, positionId(0, sequence)).append(PARTITION, 0).append(SEQUENCE, sequence)
            .append(TENANT_ID, "t").append(AGGREGATE_ID, id).append(VERSION, version)

    private companion object {
        const val COLLECTION = "wow_log__shop__order"
        const val LIVE = "live-node"
        val BLOCK = MongoSequencer.OpenBlock("stopped-node", 1L, 4L, listOf(COLLECTION))

        /** Partition counters that list [blocks] as open. */
        fun countersOf(blocks: () -> List<MongoSequencer.OpenBlock>): MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers {
                val listed = blocks().map { block ->
                    Document(MongoSequencer.NODE, block.node)
                        .append(MongoSequencer.FROM, block.from)
                        .append(MongoSequencer.TO, block.to)
                        .append(MongoSequencer.COLLECTIONS, block.collections)
                }
                foundOf(listOf(Document(MongoSequencer.BLOCKS, listed)))
            }
        }

        /** The errors the log says while [block] runs. */
        inline fun errors(block: () -> Unit): List<ILoggingEvent> {
            val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
            val lines = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(lines)
            try {
                block()
            } finally {
                logger.detachAppender(lines)
            }
            return lines.list.filter { it.level == Level.ERROR }
        }
    }
}
