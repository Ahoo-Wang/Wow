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
import com.mongodb.MongoSocketReadTimeoutException
import com.mongodb.ServerAddress
import com.mongodb.client.model.Filters
import com.mongodb.client.model.ReplaceOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.Document
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * What takes a block off the counter's list, now that the list decides whether a seal's placeholder is final (#7597):
 * a block leaves it only once every sequence of it is held in every collection it names, and a placeholder is final
 * only against a counter that already knew its block.
 */
class MongoSealBlockTest : MongoLogFixtures() {
    @Test
    fun `a seal from a later sequence takes the block off the list only with its earlier sequences sealed too`(): Unit =
        runBlocking {
            val (context, first, late) = halfSealed()
            // A second node, a subscription started at the log's end, waits further on and seals from there.
            val second = SealNode(MongoLogFixture.client, context, "second")
            second.placeholders.seal(0, second.blocks().single())
            // The block is off the list: the late sequence must be taken in refund too, or Z's late insert lands there
            // and a tail that already stepped over order's placeholder never reads it.
            refunds(context).find(Filters.eq("_id", positionId(0, late))).first().assert().isNotNull()
            first.assert().isLessThan(late)
        }

    @Test
    fun `a seal's placeholder above the sequence of the counter a read got is not final`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("seal")
        val order = AggregateType(context, ORDER)
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val reader = SealNode(MongoLogFixture.client, context, "reader")
        // The counter as a read's first batch got it before Z reserved its block.
        val before = checkNotNull(reader.counter())
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = order))
        val sealer = SealNode(faulty(many = refusingTheSecondSeal()), context, "sealer")
        val block = sealer.blocks().single()
        assertThrownBy<MongoException> { sealer.placeholders.seal(0, block) }
        val now = checkNotNull(reader.counter())
        reader.counters.replaceOne(Filters.eq("_id", 0), before, ReplaceOptions())
        try {
            reader.reads.read(0, first).through.assert().describedAs("a read against the earlier counter")
                .isEqualTo(first)
        } finally {
            reader.counters.replaceOne(Filters.eq("_id", 0), now, ReplaceOptions())
        }
    }

    @Test
    fun `a caught-up tail takes out a block it read as it was written once its node stopped and the grace passed`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("seal")
            val order = AggregateType(context, ORDER)
            val writer = MongoLogFixture.log(1, context, listOf(ORDER))
            val time = TestTimeSource()
            val tail = Tail(SealNode(MongoLogFixture.client, context, "reader", GRACE, time))
            writer.sequenceOf(stream("o-1", 1, aggregate = order))
            tail.read()
            writer.sequenceOf(stream("o-2", 1, aggregate = order))
            tail.read()
            // The writer hands the partition off and stops: its block, its remainder closed, is done and stays listed.
            writer.handedOff(0)
            val block = tail.node.blocks().single()
            tail.read().through.assert().isEqualTo(block.to)
            time += GRACE - 1.milliseconds
            tail.read()
            tail.node.blocks().assert().describedAs("within the grace, for its node's next reservation")
                .containsExactly(block)
            time += 1.milliseconds
            tail.read()
            tail.node.blocks().assert().isEmpty()
        }

    @Test
    fun `a tail that begins inside a closed block takes it out once the grace passed`(): Unit = runBlocking {
        // The previous owner wrote o-1 and o-2 and handed off; the next owner's tail begins at its checkpoint, o-2.
        val context = MongoLogFixture.newContext("seal")
        val order = AggregateType(context, ORDER)
        val writer = MongoLogFixture.log(1, context, listOf(ORDER))
        writer.sequenceOf(stream("o-1", 1, aggregate = order))
        val checkpoint = writer.sequenceOf(stream("o-2", 1, aggregate = order))
        writer.handedOff(0)
        val time = TestTimeSource()
        val tail = Tail(SealNode(MongoLogFixture.client, context, "reader", GRACE, time), last = checkpoint)
        val block = tail.node.blocks().single()
        tail.read().through.assert().isEqualTo(block.to)
        time += GRACE
        tail.read()
        tail.node.blocks().assert().isEmpty()
    }

    @Test
    fun `a tail that begins inside or past a half sealed block does not take it off the list`(): Unit = runBlocking {
        val (context, _, late) = halfSealed()
        val time = TestTimeSource()
        val node = SealNode(MongoLogFixture.client, context, "reader", GRACE, time)
        val block = node.blocks().single()
        val past = Tail(node, last = block.to)
        val inside = Tail(node, last = late)
        past.read()
        inside.read()
        time += GRACE
        past.read()
        inside.read()
        node.blocks().assert().containsExactly(block)
        // Looked at again a grace later, and still not read through.
        time += GRACE
        past.read()
        node.blocks().assert().containsExactly(block)
    }

    @Test
    fun `a read whose last is a block's first sequence has not read that sequence`(): Unit = runBlocking {
        // Z wrote r-1 to refund at its block's first sequence, the insert late (taken out here), then o-2 to order, and
        // handed off; a seal of its block wrote order and failed on refund. Only the first sequence is not final.
        val context = MongoLogFixture.newContext("seal")
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("r-1", 1, aggregate = AggregateType(context, REFUND)))
        zombie.sequenceOf(stream("o-2", 1, aggregate = AggregateType(context, ORDER)))
        zombie.handedOff(0)
        refunds(context).deleteOne(Filters.eq("_id", positionId(0, first)))
        val sealer = SealNode(faulty(many = refusingTheSecondSeal()), context, "sealer")
        val block = sealer.blocks().single()
        block.from.assert().isEqualTo(first)
        assertThrownBy<MongoException> { sealer.placeholders.seal(0, block) }

        val time = TestTimeSource()
        val node = SealNode(MongoLogFixture.client, context, "reader", GRACE, time)
        // A tail past the block sees it first; a grace later, a tail beginning at its first sequence reads the rest.
        Tail(node, last = block.to).read()
        time += GRACE
        Tail(node, last = first).read().through.assert().isEqualTo(block.to)
        node.blocks().assert().containsExactly(block)
    }

    @Test
    fun `a node waiting at a seal another node left half done in its own block seals it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("seal")
        val order = AggregateType(context, ORDER)
        val lost = AtomicBoolean(true)
        // Z's stream at `p` never lands, and neither does its placeholder there, once.
        val zombie = MongoEventLog(
            faulty(insert = { document, write ->
                val placeholder = document.containsKey(MongoEventLog.GAP)
                when {
                    document.getString("aggregate_id") == "lost" -> Unit
                    placeholder && lost.compareAndSet(true, false) -> Unit
                    else -> write()
                }
            }),
            MongoLogFixture.DATABASE,
            context,
            1,
        ).also { log ->
            log.createSchema()
            log.createCollection(ORDER)
            log.createCollection(REFUND)
        }
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = order))
        zombie.append(stream("lost", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        val lostAt = first + 1
        // Another node seals Z's block in order, and stops before refund. The block is still Z's current one.
        val sealer = SealNode(faulty(many = refusingTheSecondSeal()), context, "sealer")
        val block = sealer.blocks().single()
        assertThrownBy<MongoException> { sealer.placeholders.seal(0, block) }

        // Z's own tail fills the lost sequence, meets the seal's placeholder there, and then must finish the seal
        // itself: no other node's tail runs here.
        val tailing = launch(Dispatchers.IO) { zombie.tail(0, first).collect {} }
        try {
            withTimeout(WAIT) {
                while (refunds(context).find(Filters.eq("_id", positionId(0, lostAt))).first() == null) delay(POLL)
            }
            withTimeout(WAIT) { while (sealer.blocks().isNotEmpty()) delay(POLL) }
        } finally {
            tailing.cancelAndJoin()
        }
    }

    @Test
    fun `a seal's lone placeholder at the run's end is waited at, and the tail seals the block`(): Unit = runBlocking {
        // What a seal that stopped after one write leaves: order holds the seal's placeholder at the sequence after Z's
        // stream, and nothing lies past it.
        val context = MongoLogFixture.newContext("seal")
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))
        val node = SealNode(MongoLogFixture.client, context, "node")
        orders(context).insertOne(node.placeholders.placeholder(0, first + 1, MongoEventLog.GAP_SEALED))

        val reader = MongoLogFixture.log(1, context)
        val tailing = launch(Dispatchers.IO) { reader.tail(0, first).collect {} }
        try {
            withTimeout(WAIT) { while (node.blocks().isNotEmpty()) delay(POLL) }
        } finally {
            tailing.cancelAndJoin()
        }
        refunds(context).find(Filters.eq("_id", positionId(0, first + 1))).first().assert().isNotNull()
    }

    /**
     * A context whose node Z appended `o-1` to order at `first` and `r-1` to refund at `late`, its refund insert late
     * (taken out here), then `o-2` to order at `late + 1`; and a seal of Z's block from `late` that wrote order and
     * failed on refund, so the block is still listed.
     */
    private suspend fun halfSealed(): Triple<String, Long, Long> {
        val context = MongoLogFixture.newContext("seal")
        val order = AggregateType(context, ORDER)
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = order))
        val late = zombie.sequenceOf(stream("r-1", 1, aggregate = AggregateType(context, REFUND)))
        zombie.sequenceOf(stream("o-2", 1, aggregate = order)).assert().isEqualTo(late + 1)
        refunds(context).deleteOne(Filters.eq("_id", positionId(0, late)))
        val sealer = SealNode(faulty(many = refusingTheSecondSeal()), context, "sealer")
        val block = sealer.blocks().single()
        assertThrownBy<MongoException> { sealer.placeholders.seal(0, block) }
        sealer.blocks().assert().containsExactly(block)
        return Triple(context, first, late)
    }

    /** A hook that writes a seal's first collection and fails its second, as a node that stops between them. */
    private fun refusingTheSecondSeal(): (List<Document>, (List<Document>) -> Unit) -> Unit {
        var seals = 0
        return { documents, insert ->
            val sealing = documents.all { it.getString(MongoEventLog.GAP) == MongoEventLog.GAP_SEALED }
            if (sealing && ++seals == 2) {
                throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("stopped"))
            }
            insert(documents)
        }
    }

    private fun orders(context: String) = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(MongoNames.of(MongoEventLog.PREFIX, context, ORDER))

    private fun refunds(context: String) = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
        .getCollection(MongoNames.of(MongoEventLog.PREFIX, context, REFUND))

    /** The sequence [stream] is committed at. */
    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

    /** A tail of [node]'s after [last], as [MongoEventLog.tail] reads: each read from the end of the one before. */
    private class Tail(val node: SealNode, private var last: Long = 0L) {
        fun read(): TailBatch = node.reads.read(0, last).also { last = it.through }
    }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"
        const val WAIT = 15_000L
        const val POLL = 50L

        /** The done blocks' grace, counted on each test's own time source. */
        val GRACE = 30.seconds
    }
}
