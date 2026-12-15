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
    fun `a seal takes the block off the list only with every sequence of it held in every collection`(): Unit =
        runBlocking {
            val (context, _, _) = halfSealed()
            // A second node seals the block again, a tail that waits at any of its sequences.
            val second = SealNode(MongoLogFixture.client, context, "second")
            val block = second.blocks().single()
            second.placeholders.seal(0, block)
            second.blocks().assert().isEmpty()
            // The block is off the list: refund, which held none of its sequences, must hold each of them now, its
            // first included, or Z's late insert lands there and a tail that stepped over order's placeholder never
            // reads it.
            refunds(context).countDocuments(
                Filters.and(
                    Filters.eq(MongoEventLog.PARTITION, 0),
                    Filters.gte("_id", positionId(0, block.from)),
                    Filters.lte("_id", positionId(0, block.to)),
                ),
            ).assert().isEqualTo(block.to - block.from + 1)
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
    fun `a tail that begins past a half sealed block finishes the seal after the grace and takes it off the list`():
        Unit = runBlocking {
        val (context, _, late) = halfSealed()
        val time = TestTimeSource()
        val node = SealNode(MongoLogFixture.client, context, "reader", GRACE, time)
        val block = node.blocks().single()
        val past = Tail(node, last = block.to)
        val inside = Tail(node, last = late)
        past.read()
        inside.read()
        // Before the grace passes, the half-sealed block is left alone for any waiting tail or live owner.
        time += GRACE - 1.milliseconds
        past.read()
        inside.read()
        node.blocks().assert().containsExactly(block)

        // Once the grace passes (#7650), readThrough stops at the non-final seal placeholder, finishes sealing every
        // collection the block names, and only then removes the block from the counter's list.
        time += 1.milliseconds
        past.read()
        node.blocks().assert().isEmpty()
        refunds(context).countDocuments(
            Filters.and(
                Filters.eq(MongoEventLog.PARTITION, 0),
                Filters.gte("_id", positionId(0, block.from)),
                Filters.lte("_id", positionId(0, block.to)),
            ),
        ).assert().isEqualTo(block.to - block.from + 1)
    }

    @Test
    fun `a tail that begins past a half sealed block leaves it listed if finishing the seal fails`(): Unit =
        runBlocking {
            val (context, _, _) = halfSealed()
            val time = TestTimeSource()
            val block = SealNode(MongoLogFixture.client, context, "peek").blocks().single()
            // Finishing the seal fails on the second collection (refund) while armed: the block must stay listed (#7606).
            var failSecond = true
            var seals = 0
            val failing = SealNode(
                faulty(
                    many = { documents, insert ->
                        val sealing = documents.all { it.getString(MongoEventLog.GAP) == MongoEventLog.GAP_SEALED }
                        if (sealing && ++seals % 2 == 0 && failSecond) {
                            throw MongoSocketReadTimeoutException("no reply", ServerAddress(), IOException("stopped"))
                        }
                        insert(documents)
                    },
                ),
                context,
                "failing-reader",
                GRACE,
                time,
            )
            val past = Tail(failing, last = block.to)
            past.read()
            time += GRACE
            past.read()
            failing.blocks().assert().containsExactly(block)
            // Looked at again a grace later while refund is still failing: still listed.
            time += GRACE
            past.read()
            failing.blocks().assert().containsExactly(block)
            // Once refund becomes reachable again, the next grace finishes the seal and removes the block.
            failSecond = false
            time += GRACE
            past.read()
            failing.blocks().assert().isEmpty()
        }

    @Test
    fun `a read whose last is a block's first sequence has not read that sequence`(): Unit = runBlocking {
        // Z wrote r-1 to refund at its block's first sequence, the insert late (taken out here), then o-2 to order, and
        // handed off; no seal has started yet, so the first sequence is genuinely missing (unsealed).
        val context = MongoLogFixture.newContext("seal")
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("r-1", 1, aggregate = AggregateType(context, REFUND)))
        zombie.sequenceOf(stream("o-2", 1, aggregate = AggregateType(context, ORDER)))
        zombie.handedOff(0)
        refunds(context).deleteOne(
            Filters.and(Filters.eq(MongoEventLog.PARTITION, 0), Filters.eq("_id", positionId(0, first))),
        )
        val time = TestTimeSource()
        val node = SealNode(MongoLogFixture.client, context, "reader", GRACE, time)
        val block = node.blocks().single()
        block.from.assert().isEqualTo(first)

        // A tail past the block sees it first; a grace later, a tail beginning at its first sequence reads the rest.
        // Because block.from > last is strict (first > first is false), readThrough runs, stops at the missing first
        // sequence (not sealed), and keeps the block listed.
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

        // Z's own tail waits at the lost sequence, where order holds the seal's placeholder, not final while the block
        // is listed, and must finish the seal itself after the grace: its lane would fill the sequence in order, where
        // the placeholder already lies, and no other node's tail runs here. The seal writes refund's placeholder there.
        // Each wait ends at an event only that seal produces (DoneBlocks' 30 s grace is longer than WAIT, and no read
        // goes through a half sealed block), about 2 s after the tail starts (WAIT).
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
        // Only the tail's seal takes the block off the list here (DoneBlocks' 30 s grace is longer than WAIT, and no
        // read goes through a block with a seal's placeholder not final), about 2 s after the tail starts (WAIT).
        val tailing = launch(Dispatchers.IO) { reader.tail(0, first).collect {} }
        try {
            withTimeout(WAIT) { while (node.blocks().isNotEmpty()) delay(POLL) }
        } finally {
            tailing.cancelAndJoin()
        }
        refunds(context).find(Filters.eq("_id", positionId(0, first + 1))).first().assert().isNotNull()
    }

    @Test
    fun `a seal's placeholder whose block left the list since the read seals no other block`(): Unit = runBlocking {
        val (context, first, late) = halfSealed()
        val node = SealNode(MongoLogFixture.client, context, "node")
        val batch = node.reads.read(0, first)
        batch.missing.assert().isEqualTo(late)
        batch.sealing.assert().isTrue()
        // Before this tail resolves it, another node's seal ends, so the block leaves the list, and a third node
        // lists a block of its own, which does not hold the sequence.
        SealNode(MongoLogFixture.client, context, "other").let { it.placeholders.seal(0, it.blocks().single()) }
        MongoLogFixture.log(1, context).sequenceOf(stream("o-9", 1, aggregate = AggregateType(context, ORDER)))
        val live = node.blocks().single()
        val missing = node.missingSequences()
        missing.met(late, sealing = true).assert().isFalse()
        // Certain: the second sighting comes at least the grace after the first, so it resolves the sequence.
        delay(MongoEventLog.STALL_GRACE)
        missing.met(late, sealing = true).assert().isFalse()
        node.blocks().assert().containsExactly(live)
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
        refunds(context).deleteOne(
            Filters.and(Filters.eq(MongoEventLog.PARTITION, 0), Filters.eq("_id", positionId(0, late))),
        )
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

        /**
         * The bound of a wait for what a tail does past the grace: its first read finds the sequence missing at once,
         * a read at least [MongoEventLog.STALL_GRACE] later (1 s, then at most the 1 s an idle tail waits between
         * reads) resolves it, and the seal is a few round trips, so the event comes about 2 s after the tail starts.
         * 15 s leaves a loaded machine seven times that, and the wait ends as soon as the event is seen.
         */
        const val WAIT = 15_000L
        const val POLL = 50L

        /** The done blocks' grace, counted on each test's own time source. */
        val GRACE = 30.seconds
    }
}
