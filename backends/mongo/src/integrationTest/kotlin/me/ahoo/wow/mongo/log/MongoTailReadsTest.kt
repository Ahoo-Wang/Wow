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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.PartitionLineage
import me.ahoo.wow.spi.log.Partitioner
import org.bson.Document
import org.junit.jupiter.api.Test

/** The reads of a partition: its head, against the partition's counter. */
class MongoTailReadsTest : MongoLogFixtures() {
    @Test
    fun `head refuses a partition without its counter, as lineage does`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(2, context)
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(countersCollection(context))
            .deleteOne(Filters.eq("_id", 1))
        // A damaged store: the partition is not empty, it has no counter, and every read says so.
        val missing = "The log of $context has no counter of partition 1."
        assertThrownBy<IllegalStateException> { runBlocking { log.head(1) } }.hasMessage(missing)
        assertThrownBy<IllegalStateException> { runBlocking { log.heads(listOf(0, 1)) } }.hasMessage(missing)
        assertThrownBy<IllegalStateException> { runBlocking { log.lineage(1) } }.hasMessage(missing)
        assertThrownBy<IllegalStateException> { runBlocking { log.tail(1).first() } }.hasMessage(missing)
    }

    @Test
    fun `the tail of a partition whose counter is gone refuses instead of delivering and waiting silently`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(1, context)
            val order = AggregateType(context, "order")
            for (version in 1..3) {
                log.append(stream("a-$version", 1, aggregate = order))
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(context))
                .deleteOne(Filters.eq(MongoEventLog.ID, 0))

            val missing = "The log of $context has no counter of partition 0."
            assertThrownBy<IllegalStateException> { runBlocking { log.head(0) } }.hasMessage(missing)
            val failure = withTimeout(TAIL_TIMEOUT_MS) {
                assertThrownBy<IllegalStateException> { runBlocking { log.tail(0).take(5).toList() } }
            }
            failure.hasMessage(missing)
        }

    @Test
    fun `a partition's stored lineage reads back`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(2, context)
            val counters = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(countersCollection(context))
            counters.find(Filters.eq("_id", 0)).first()!!.let { counter ->
                counter.containsKey("parent").assert().isTrue()
                counter["parent"].assert().isNull()
                counter.getInteger("epoch").assert().isZero()
            }
            // What an online split of 10.x writes: partition 1 split from partition 0 (decision D240).
            counters.updateOne(Filters.eq("_id", 1), Updates.combine(Updates.set("parent", 0), Updates.set("epoch", 1)))
            log.lineage(0).assert().isEqualTo(PartitionLineage.ROOT)
            log.lineage(1).assert().isEqualTo(PartitionLineage.of(0, 1))
            counters.deleteOne(Filters.eq("_id", 1))
            runCatching { log.lineage(1) }.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
        }

    @Test
    fun `a tail finds the aggregate collections another log created after it started`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val reader = MongoLogFixture.log(1, context, listOf("order"))
        val writer = MongoLogFixture.log(1, context)
        val order = AggregateType(context, "order")
        val cart = AggregateType(context, "cart")
        writer.append(stream("a", 1, aggregate = order))
        reader.tail(0).first().stream.ref.assert().isEqualTo(order.ref("tenant", "a"))
        writer.append(stream("b", 1, aggregate = cart))
        writer.append(stream("a", 2, aggregate = order))
        val entries = withTimeout(TAIL_TIMEOUT_MS) { reader.tail(0).take(3).toList() }
        entries.map { it.stream.ref.type }.assert().containsExactly(order, cart, order)
        (reader.findByRequestId(cart, "tenant", entries[1].stream.requestId) as EventStreamRecord?)?.ref
            .assert().isEqualTo(cart.ref("tenant", "b"))
    }

    @Test
    fun `a tail stops at a missing sequence rather than skip it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(1, context)
        for (version in 1..3) {
            log.append(stream("a", version, aggregate = AggregateType(context, "order")))
        }
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, "order"))
            // The shard key (the partition, the log's only one) routes the delete to one shard on a sharded cluster.
            .deleteOne(Filters.and(Filters.eq(MongoEventLog.PARTITION, 0), Filters.eq(MongoEventLog.SEQUENCE, 2L)))
        withTimeoutOrNull(TAIL_STALL_MS) { log.tail(0).take(2).toList() }.assert().isNull()
        withTimeout(TAIL_TIMEOUT_MS) { log.tail(0).first() }.position.sequence.assert().isEqualTo(1L)
    }

    @Test
    fun `a sequence with only a closing's placeholder past it is missing`(): Unit = runBlocking {
        // Node Z's insert at `late` has not landed (taken out here), and Z handed off: past it lies its block's closing.
        val context = MongoLogFixture.newContext()
        val order = AggregateType(context, "order")
        val zombie = MongoLogFixture.log(1, context, listOf(order.name))
        val first = (zombie.append(stream("o-1", 1, aggregate = order)) as AppendOutcome.Committed).position.sequence
        val late = (zombie.append(stream("o-2", 1, aggregate = order)) as AppendOutcome.Committed).position.sequence
        zombie.handedOff(0)
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, "order"))
            .deleteOne(Filters.and(Filters.eq(MongoEventLog.PARTITION, 0), Filters.eq(MongoEventLog.SEQUENCE, late)))
        val batch = SealNode(MongoLogFixture.client, context, "reader").reads.read(0, first)
        batch.through.assert().isEqualTo(first)
        batch.missing.assert().describedAs("waited at, so that the tail resolves it after the grace").isEqualTo(late)
        batch.sealing.assert().isFalse()
    }

    @Test
    fun `a read refuses a missing counter and treats a counter without its sequence as non-final for seals`(): Unit =
        runBlocking {
            // Node Z's block, sealed whole by another node and off the list: its placeholders are final.
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, "order")
            val zombie = MongoLogFixture.log(1, context, listOf(order.name))
            val first =
                (zombie.append(stream("o-1", 1, aggregate = order)) as AppendOutcome.Committed).position.sequence
            val node = SealNode(MongoLogFixture.client, context, "node")
            val block = node.blocks().single()
            node.placeholders.seal(0, block)
            node.reads.read(0, first).through.assert().isEqualTo(block.to)
            // A damaged store: without its counter the read refuses; with one lacking its sequence it cannot know the block.
            node.counters.deleteOne(Filters.eq("_id", 0))
            assertThrownBy<IllegalStateException> { node.reads.read(0, first) }
                .hasMessage("The log of $context has no counter of partition 0.")
            node.counters.insertOne(Document("_id", 0))
            node.reads.read(0, first).through.assert().describedAs("with a counter without its sequence")
                .isEqualTo(first)
        }

    @Test
    fun `the head counts the streams of a collection another node registered after this log read the registry`(): Unit =
        runBlocking {
            // A partition's new owner read the registry before its previous owner committed a new aggregate type's
            // first stream; the owner's tails read the store only once the head is past them.
            val context = MongoLogFixture.newContext()
            val owner = MongoLogFixture.log(1, context)
            owner.head(0).assert().isNull()
            val previous = MongoLogFixture.log(1, context)
            previous.append(stream("a", 1, aggregate = AggregateType(context, "order")))
            owner.head(0).assert().isEqualTo(1L)
            val invoice = previous.append(stream("b", 1, aggregate = AggregateType(context, "invoice")))
            owner.head(0).assert().isEqualTo((invoice as AppendOutcome.Committed).position.sequence)
            val shipment = previous.append(stream("c", 1, aggregate = AggregateType(context, "shipment")))
            val shipped = (shipment as AppendOutcome.Committed).position.sequence
            owner.heads(listOf(0)).assert().isEqualTo(mapOf(0 to shipped))
        }

    @Test
    fun `heads reads many partitions of many collections in more than one aggregation, as head reads each`(): Unit =
        runBlocking {
            // 64 partitions of 10 aggregate types: 640 reads of a collection's highest stream, past one aggregation's.
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(64, context)
            for (type in 1..10) {
                for (id in 1..8) {
                    log.append(stream("a$type-$id", 1, aggregate = AggregateType(context, "type$type")))
                }
            }
            val partitions = (0 until 64).toList()
            val heads = log.heads(partitions)
            heads.assert().isEqualTo(partitions.associateWith { log.head(it) })
            heads.values.count { it != null }.assert().isGreaterThan(1)
        }

    @Test
    fun `a placeholder that cannot be written is filled by the tail`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        var failures = 2
        val client = faulty { _: Document, insert: () -> Unit ->
            // The stream's insert and then its placeholder's are lost; the tail's fill goes through.
            if (failures > 0) failures-- else insert()
        }
        val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
        val type = AggregateType(context, "order")
        log.append(stream("a", 1, aggregate = type)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        log.append(stream("b", 1, aggregate = type)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        tailed(log, 1).single().stream.ref.id.assert().isEqualTo("b")
    }

    @Test
    fun `the head of the last of 4,096 partitions is the sequence of its stream`(): Unit = runBlocking {
        // Its positions' upper bound was positionId(4096, 0), which overflows to Long.MIN_VALUE (#6746).
        val committed = top.append(stream(idIn(LAST), 1, aggregate = topOrder))
        val position = (committed as AppendOutcome.Committed).position
        position.partition.assert().isEqualTo(LAST)

        top.head(LAST).assert().isEqualTo(position.sequence)
        top.heads(listOf(LAST)).assert().isEqualTo(mapOf(LAST to position.sequence))
    }

    @Test
    fun `a tail of the last of 4,096 partitions passes a stopped node's block longer than its window`(): Unit =
        runBlocking {
            // A node appends one stream from its block of 256 and stops; another appends after it. The tail's window
            // of 10 meets the 255 unused sequences, must see the stream past them, and seal the block (#6746).
            top.partitions.assert().isEqualTo(Partitioner.SLOTS)
            val stopped = anotherNode()
            stopped.append(stream(idIn(LAST, 1), 1, aggregate = topOrder))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val live = anotherNode()
            live.append(stream(idIn(LAST, 2), 1, aggregate = topOrder))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)

            // Another test's stream may share the partition: the tail is read for this test's two.
            val ids = setOf(idIn(LAST, 1), idIn(LAST, 2))
            val entries =
                withTimeout(TAIL_TIMEOUT_MS) { live.tail(LAST).filter { it.stream.ref.id in ids }.take(2).toList() }

            entries.map { it.stream.ref.id }.assert().containsExactly(idIn(LAST, 1), idIn(LAST, 2))
        }

    /** A node of the 4,096-partition log, with its own blocks. */
    private fun anotherNode() = MongoEventLog(
        MongoLogFixture.client,
        MongoLogFixture.DATABASE,
        topContext,
        Partitioner.SLOTS,
        options = MongoEventLogOptions(tailBatch = TOP_TAIL_BATCH),
    )

    /** The id of the [nth] aggregate of the 4,096-partition log's type in [partition]. */
    private fun idIn(partition: Int, nth: Int = 0): String = generateSequence(0) { it + 1 }
        .map { "a-$it" }
        .filter { Partitioner.partitionOf(topOrder.ref("tenant", it), Partitioner.SLOTS) == partition }
        .drop(nth)
        .first()

    private companion object {
        const val TAIL_STALL_MS = 500L

        /** The last partition of a log of 4,096, the most a position holds. */
        const val LAST = Partitioner.SLOTS - 1
        const val TOP_TAIL_BATCH = 10

        /** One log of 4,096 partitions for the class: its schema takes a counter per partition. */
        val topContext = MongoLogFixture.newContext("top")
        val topOrder = AggregateType(topContext, "order")
        val top: MongoEventLog by lazy {
            MongoLogFixture.log(Partitioner.SLOTS, topContext, listOf(topOrder.name), tailBatch = TOP_TAIL_BATCH)
        }
    }
}
