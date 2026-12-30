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

import com.mongodb.WriteConcern
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A committed entry lost from a block still open (#11581), as an incomplete restore or a deletion by hand loses one:
 * another node's tail keeps the block and stops at the hole while the aggregate's next version shows the loss, and
 * still seals a block whose hole is a write its node abandoned.
 */
class MongoLostEntrySealTest : MongoLogFixtures() {
    private val logContext = MongoLogFixture.newContext("lost")
    private val order = AggregateType(logContext, ORDER)
    private val writer = MongoLogFixture.log(1, logContext, listOf(ORDER))
    private val orders: MongoCollection<Document> = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(collection(logContext, ORDER))
        .withWriteConcern(WriteConcern.MAJORITY)

    @Test
    fun `a version lost between two of an open block stops the tail until a restore brings it back`(): Unit =
        runBlocking {
            writer.appended("a", 1).assert().isEqualTo(1L)
            writer.appended("a", 2).assert().isEqualTo(2L)
            writer.appended("a", 3).assert().isEqualTo(3L)
            val lost = lose(2)

            val reader = Reader()
            reader.reads(READS)
            reader.delivered.assert().containsExactly("a v1")
            assertKept(reader)

            orders.insertOne(lost)
            reader.reads(READS)
            reader.delivered.assert().containsExactly("a v1", "a v2", "a v3")
        }

    @Test
    fun `an aggregate's first version lost from an open block stops the tail`(): Unit = runBlocking {
        writer.appended("b", 1).assert().isEqualTo(1L)
        writer.appended("a", 1).assert().isEqualTo(2L)
        writer.appended("a", 2).assert().isEqualTo(3L)
        lose(2)

        val reader = Reader()
        reader.reads(READS)
        reader.delivered.assert().containsExactly("b v1")
        assertKept(reader)
    }

    @Test
    fun `a version lost from an open block is shown by the next one in a later block`(): Unit = runBlocking {
        writer.appended("a", 1).assert().isEqualTo(1L)
        writer.appended("a", 2).assert().isEqualTo(2L)
        // Another node goes on with the aggregate, from a block of its own.
        MongoLogFixture.log(1, logContext).appended("a", 3).assert().isEqualTo(MongoEventLog.BLOCK + 1)
        lose(2)

        val reader = Reader()
        reader.reads(READS)
        reader.delivered.assert().containsExactly("a v1")
        assertKept(reader)
    }

    @Test
    fun `a write its node abandoned between an aggregate's versions is sealed, and lands past the seal`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val paused = MongoEventLog(
                faulty(
                    insert = { document, write ->
                        if (document.getString(MongoEventLog.AGGREGATE_ID) == "b" && entered.complete(Unit)) {
                            runBlocking { release.await() }
                        }
                        write()
                    },
                ),
                MongoLogFixture.DATABASE,
                logContext,
                1,
            )
            paused.appended("a", 1).assert().isEqualTo(1L)
            val held = async(Dispatchers.IO) { paused.appended("b", 1) }
            try {
                withTimeout(TAIL_TIMEOUT_MS) { entered.await() }
                val other = MongoLogFixture.log(1, logContext)
                other.appended("a", 2).assert().isEqualTo(MongoEventLog.BLOCK + 1)
                other.appended("a", 3).assert().isEqualTo(MongoEventLog.BLOCK + 2)

                val reader = Reader()
                reader.reads(READS)
                reader.delivered.assert().containsExactly("a v1", "a v2", "a v3")
                reader.node.blocks().map { it.from }.assert().containsExactly(MongoEventLog.BLOCK + 1)
                orders.find(Filters.eq("_id", positionId(0, 2))).first()!!.getString(MongoEventLog.GAP)
                    .assert().isEqualTo(MongoEventLog.GAP_SEALED)

                // The late write meets the seal's placeholder and takes a sequence of a new block: it is not lost.
                release.complete(Unit)
                held.await().assert().isGreaterThan(MongoEventLog.BLOCK + 2)
                reader.reads(READS)
                reader.delivered.assert().containsExactly("a v1", "a v2", "a v3", "b v1")
            } finally {
                release.complete(Unit)
            }
        }

    @Test
    fun `a seal that stopped at a lost entry is not finished for a block every tail is past`(): Unit = runBlocking {
        listOf(1, 2, 3).forEach { writer.appended("a", it).assert().isEqualTo(it.toLong()) }
        lose(2)
        // A tail of a version that did not look sealed the hole, and stopped before the block's other sequences.
        orders.insertOne(
            Document(MongoEventLog.ID, positionId(0, 2))
                .append(MongoEventLog.PARTITION, 0)
                .append(MongoEventLog.SEQUENCE, 2L)
                .append(MongoEventLog.GAP, MongoEventLog.GAP_SEALED)
                .append(MongoEventLog.GAP_NODE, "other"),
        )

        val time = TestTimeSource()
        val node = SealNode(MongoLogFixture.client, logContext, "reader", DONE_GRACE, time)
        val block = node.blocks().single()
        repeat(3) {
            node.reads.read(0, block.to).through.assert().isEqualTo(block.to)
            time += DONE_GRACE
        }

        node.blocks().assert().containsExactly(block)
        orders.countDocuments(Filters.eq(MongoEventLog.GAP, MongoEventLog.GAP_SEALED)).assert().isOne()
    }

    /** Takes the committed entry at [sequence] out of the log, and gives it. */
    private fun lose(sequence: Long): Document = checkNotNull(
        orders.findOneAndDelete(
            Filters.and(Filters.eq(MongoEventLog.PARTITION, 0), Filters.eq("_id", positionId(0, sequence))),
        ),
    )

    /** Asserts that the first block, the writer's, is still listed and that no seal wrote anything into it. */
    private fun assertKept(reader: Reader) {
        reader.node.blocks().map { it.from }.assert().contains(1L)
        orders.countDocuments(Filters.eq(MongoEventLog.GAP, MongoEventLog.GAP_SEALED)).assert().isZero()
    }

    /** The sequence [id]'s stream of [version] is committed at. */
    private suspend fun MongoEventLog.appended(id: String, version: Int): Long =
        (append(stream(id, version, aggregate = order)) as AppendOutcome.Committed).position.sequence

    /** Another node's tail from the partition's start, as [MongoEventLog.tail] reads, a stall grace between two reads. */
    private inner class Reader {
        private val time = TestTimeSource()
        val node = SealNode(MongoLogFixture.client, logContext, "reader", time = time)
        private val missing = node.missingSequences()
        private var last = 0L
        val delivered = ArrayList<String>()

        suspend fun reads(count: Int) = repeat(count) {
            val batch = node.reads.read(0, last)
            last = batch.through
            delivered += batch.entries.map { "${it.stream.ref.id} v${it.stream.version}" }
            missing.met(batch.missing, batch.sealing)
            time += MongoEventLog.STALL_GRACE
        }
    }

    private companion object {
        const val ORDER = "order"

        /** Enough reads for a tail to meet a hole, seal the block that holds it and go on, twice over. */
        const val READS = 8

        /** The done blocks' grace, counted on the test's own time source. */
        val DONE_GRACE = 30.seconds
    }
}
