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
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoCollection
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_CLOSED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_FAILED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_UNKNOWN
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.MAX_SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * What the entries a log still holds prove of a sequence nothing holds in an open block (#11581): a committed entry
 * lost, which no seal may step over, or a write its node abandoned, which one must.
 */
class MongoLostEntriesTest {
    /** What each collection of the log holds, and every `find` it was sent, in order. */
    private val stored = linkedMapOf<String, List<Document>>(ORDER to emptyList())
    private val finds = mutableListOf<Pair<String, String>>()

    @Test
    fun `a version between two the block holds is lost`() {
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 3))

        proven().assert().isTrue()
    }

    @Test
    fun `an aggregate's first version is lost when its second is held`() {
        // Between the partition's start and v2, wherever in the block the hole is.
        stored[ORDER] = listOf(stream("a", 2, 2), stream("b", 1, 3), stream("b", 2, 4))
        proven().assert().isTrue()

        stored[ORDER] = listOf(stream("b", 1, 1), stream("a", 2, 4), stream("b", 2, 3))
        proven().assert().isTrue()
    }

    @Test
    fun `a version whose next lies pages past the block is lost`() {
        // a's v2 was at 2, and its v3 lies 2,496 sequences past the block, behind other aggregates' streams.
        val others = (3L..2_499L).map { stream("other-$it", 1, it) }
        stored[ORDER] = listOf(stream("a", 1, 1)) + others + stream("a", 3, 2_500)
        proven().assert().isTrue()
        // The block and a page, a page, and the rest; then v2, and the latest held before it.
        pages().assert().isEqualTo(3)
        finds.assert().hasSize(5)

        // None is lost when v2 is held, wherever it lies: every stream follows one the look met.
        stored[ORDER] = listOf(stream("a", 1, 1)) + others.dropLast(1) + stream("a", 2, 2_499) + stream("a", 3, 2_500)
        proven().assert().isFalse()
        pages().assert().isEqualTo(3)
        finds.assert().hasSize(3)
    }

    @Test
    fun `sequences a collection holds nothing at cost no read, however many lie before the next version`() {
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 5_000_000))

        proven().assert().isTrue()
        pages().assert().isOne()
    }

    @Test
    fun `the look goes on after a full page, one of placeholders alone too, and ends at one that is not full`() {
        // The first page holds as many documents as the block has sequences, 4, and a page of 2.
        val sealed = (5L..10L).map { gap(it, GAP_SEALED) }
        stored[ORDER] = listOf(stream("a", 1, 1)) + sealed + stream("a", 3, 11)
        proven(pageSize = 2).assert().isTrue()
        pages().assert().isEqualTo(2)

        // Nothing after a full page: one more read says so. None after one that is not full.
        stored[ORDER] = listOf(stream("a", 1, 1)) + sealed.take(5)
        proven(pageSize = 2).assert().isFalse()
        pages().assert().isEqualTo(2)
        stored[ORDER] = listOf(stream("a", 1, 1)) + sealed.take(4)
        proven(pageSize = 2).assert().isFalse()
        pages().assert().isOne()
    }

    @Test
    fun `each collection of the block is looked through to its own end`() {
        val block = BLOCK.copy(collections = listOf(ORDER, REFUND))
        stored[ORDER] = listOf(stream("a", 1, 1)) + (5L..20L).map { stream("other-$it", 1, it) }
        stored[REFUND] = listOf(stream("a", 1, 2)) + (21L..40L).map { stream("other-$it", 1, it) } + stream("a", 3, 41)

        proven(block, pageSize = 2).assert().isTrue()
        finds.count { it.first == ORDER }.assert().isGreaterThan(2)
        finds.last().first.assert().isEqualTo(REFUND)
    }

    @Test
    fun `an aggregate past those a look keeps is looked up, and decided the same`() {
        // a is kept, b is not: b's v1 is met, yet looked up.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 2), stream("a", 2, 4), stream("b", 2, 5))
        proven(maxTracked = 1).assert().isFalse()
        finds.filter { "\$or" in it.second }.single().second.assert().contains("\"b\"").doesNotContain("\"a\"")
        proven().assert().isFalse()
        finds.none { "\$or" in it.second }.assert().isTrue()

        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 2), stream("a", 2, 4), stream("b", 3, 5))
        proven(maxTracked = 1).assert().isTrue()
        // One kept goes on being followed once no other is taken in.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 2), stream("a", 3, 5))
        proven(maxTracked = 1).assert().isTrue()
    }

    @Test
    fun `several versions lost in a row lie between the latest held before them and the one after`() {
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 4, 4))
        proven().assert().isTrue()

        // None is left before the one after: they lie anywhere before it.
        stored[ORDER] = listOf(stream("b", 1, 1), stream("a", 4, 4))
        proven().assert().isTrue()
    }

    @Test
    fun `a seal's placeholder at the lost entry's sequence holds nothing`() {
        stored[ORDER] = listOf(stream("a", 1, 1), gap(2, GAP_SEALED), stream("a", 3, 3), gap(4, GAP_SEALED))

        proven().assert().isTrue()
    }

    @Test
    fun `a write its node abandoned between other aggregates' streams is no lost entry`() {
        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 3))
        proven().assert().isFalse()

        // Nor one of an aggregate another node went on with: its versions are all held, in order.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 3), stream("a", 2, 6), stream("a", 3, 7))
        proven().assert().isFalse()
        finds.none { "\$or" in it.second }.assert().describedAs("each previous version was read already").isTrue()
    }

    @Test
    fun `a previous version before the block is held, not lost`() {
        val block = MongoSequencer.OpenBlock("stopped", 5, 8, listOf(ORDER))
        stored[ORDER] = listOf(stream("a", 1, 2), stream("a", 2, 7))

        proven(block).assert().isFalse()
        finds.last().second.assert().contains("\$or")
    }

    @Test
    fun `an aggregate's last version lost leaves nothing that shows it`() {
        // The boundary the documentation of the look names: this block is sealed.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 3))
        proven().assert().isFalse()
        stored[ORDER] = emptyList()
        proven().assert().isFalse()
    }

    @Test
    fun `a version lost where the block has no sequence unheld is not this block's`() {
        // Every sequence between v1 and v3 is held: the block's hole, after them or before them, is another's.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("b", 1, 2), stream("a", 3, 3))
        proven().assert().isFalse()
        stored[ORDER] = listOf(stream("a", 1, 2), stream("b", 1, 3), stream("a", 3, 4))
        proven().assert().isFalse()

        // Lost before the block began: the next version lies before the block's first hole.
        val block = MongoSequencer.OpenBlock("stopped", 11, 14, listOf(ORDER))
        stored[ORDER] = listOf(stream("a", 1, 5), stream("a", 3, 11), stream("b", 1, 13))
        proven(block).assert().isFalse()
    }

    @Test
    fun `a placeholder its own node wrote holds its sequences, a range every one of them`() {
        stored[ORDER] = listOf(stream("a", 1, 1), gap(2, GAP_CLOSED, to = 3), stream("a", 3, 4))
        proven().assert().isFalse()
        stored[ORDER] = listOf(stream("a", 1, 1), gap(2, GAP_FAILED), gap(3, GAP_UNKNOWN), stream("a", 3, 4))
        proven().assert().isFalse()

        // Up to the range's last, and no further.
        stored[ORDER] = listOf(stream("a", 1, 1), gap(2, GAP_CLOSED, to = 2), stream("a", 3, 4))
        proven().assert().isTrue()
    }

    @Test
    fun `a block with nothing unheld costs one look by position`() {
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 2), gap(3, GAP_CLOSED, to = 4))

        proven().assert().isFalse()
        finds.assert().hasSize(1)
    }

    @Test
    fun `a sequence another collection of the block holds is held, and a version counts in its own collection alone`() {
        val block = BLOCK.copy(collections = listOf(ORDER, REFUND))
        // Sequence 2 is the refund's, of an aggregate with the same id.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 3), stream("b", 1, 4))
        stored[REFUND] = listOf(stream("a", 1, 2))
        proven(block).assert().isFalse()

        // The refund's v2 is not the order's: the order's is lost, at 3.
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 4))
        stored[REFUND] = listOf(stream("a", 1, 2), stream("a", 2, 5))
        proven(block).assert().isTrue()

        // A loss shown by the second collection counts as one shown by the first.
        stored[ORDER] = listOf(stream("a", 1, 1))
        stored[REFUND] = listOf(stream("a", 1, 2), stream("a", 3, 4))
        proven(block).assert().isTrue()
    }

    @Test
    fun `another tenant's version, and another partition's, is another aggregate's`() {
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 2, 3, tenant = "other"))
        proven().assert().isTrue()

        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 3), stream("a", 2, 2, partition = 1))
        proven().assert().isTrue()
    }

    @Test
    fun `the previous versions are asked for a batch at a time, all of them`() {
        // One stream more than a lookup takes, each a second version whose first lies before the block.
        val count = MongoLostEntries.LOOKUP_BATCH + 1
        val first = 1_000L
        val block = MongoSequencer.OpenBlock("stopped", first, first + count + 1, listOf(ORDER))
        val before = (1..count).map { stream("a-$it", 1, it.toLong()) }
        val after = (1..count).map { stream("a-$it", 2, first + it) }
        stored[ORDER] = before + after
        proven(block).assert().isFalse()
        finds.count { "\$or" in it.second }.assert().isEqualTo(2)

        stored[ORDER] = before.dropLast(1) + after
        proven(block).assert().isTrue()
    }

    @Test
    fun `the look goes no further than a partition's last sequence`() {
        val block = MongoSequencer.OpenBlock("stopped", MAX_SEQUENCE - 3, MAX_SEQUENCE, listOf(ORDER))
        stored[ORDER] = listOf(
            stream("a", 1, 7),
            stream("a", 3, MAX_SEQUENCE - 1),
            // The next partition's first positions, which a look past the last would read as this one's.
            stream("b", 5, 1, partition = 1),
        )

        proven(block).assert().isTrue()
        finds.first().second.assert().contains(positionId(0, MAX_SEQUENCE).toString())
    }

    @Test
    fun `a read that fails is thrown, in the look by position and in the lookups after it`() {
        val failing = { failsAt: Int ->
            var calls = 0
            MongoLostEntries(
                collections { filter, docs ->
                    if (++calls == failsAt) throw MongoException("transient")
                    foundIn(docs, filter)
                },
            )
        }
        stored[ORDER] = listOf(stream("a", 1, 1), stream("a", 3, 3))

        // By position, then the previous version, then the latest held before it.
        (1..3).forEach { failsAt ->
            assertThrows<MongoException> { failing(failsAt).provenIn(0, BLOCK) }
                .message.assert().describedAs("read $failsAt").isEqualTo("transient")
        }
        failing(4).provenIn(0, BLOCK).assert().isTrue()
    }

    @Test
    fun `a version committed while the look is on is met by the lookup after it`() {
        // The look by position reads v3 but not v2, as if v2 came to a majority's view after: the lookup finds it.
        val v1 = stream("a", 1, 1)
        val v2 = stream("a", 2, 2)
        val v3 = stream("a", 3, 3)
        var reads = 0
        val lostEntries = MongoLostEntries(
            collections { filter, _ -> foundIn(if (++reads == 1) listOf(v1, v3) else listOf(v1, v2, v3), filter) },
        )

        lostEntries.provenIn(0, BLOCK).assert().isFalse()
        reads.assert().isEqualTo(2)
    }

    @Test
    fun `an operator is told the context, the partition, the block and what to do`() {
        MongoLostEntries.lossOf("shop", 7, BLOCK).assert()
            .contains("shop", "partition 7", "1..4", "stopped", "restore a complete backup")
    }

    private fun proven(
        block: MongoSequencer.OpenBlock = BLOCK,
        pageSize: Int = MongoLostEntries.PAGE_SIZE,
        maxTracked: Int = MongoLostEntries.MAX_TRACKED,
    ): Boolean {
        finds.clear()
        return MongoLostEntries(collections { filter, docs -> foundIn(docs, filter) }, pageSize, maxTracked)
            .provenIn(0, block)
    }

    /** How many of the reads sent were by position: those that name no aggregate. */
    private fun pages(): Int = finds.count { AGGREGATE_ID !in it.second }

    /** The log's collections, each answering a majority `find` of what it holds as [answer] does. */
    private fun collections(answer: (Bson, List<Document>) -> FindIterable<Document>): MongoLogCollections = mockk {
        stored.keys.forEach { name ->
            val read = mockk<MongoCollection<Document>> {
                every { find(any<Bson>()) } answers {
                    val filter = firstArg<Bson>()
                    finds += name to filter.toBsonDocument().toJson()
                    answer(filter, stored.getValue(name))
                }
            }
            val collection = mockk<AggregateCollection> {
                every { committed } returns read
            }
            every { named(name) } returns collection
        }
    }

    private fun stream(
        id: String,
        version: Int,
        sequence: Long,
        tenant: String = "tenant",
        partition: Int = 0,
    ): Document = at(sequence, partition)
        .append(TENANT_ID, tenant)
        .append(AGGREGATE_ID, id)
        .append(VERSION, version)

    private fun gap(sequence: Long, reason: String, to: Long? = null): Document =
        at(sequence, 0).append(GAP, reason).apply { to?.let { append(GAP_TO, it) } }

    private fun at(sequence: Long, partition: Int): Document =
        Document(ID, positionId(partition, sequence)).append(PARTITION, partition).append(SEQUENCE, sequence)

    private companion object {
        const val ORDER = "wow_log__shop__order"
        const val REFUND = "wow_log__shop__refund"
        val BLOCK = MongoSequencer.OpenBlock("stopped", 1, 4, listOf(ORDER))
    }
}
