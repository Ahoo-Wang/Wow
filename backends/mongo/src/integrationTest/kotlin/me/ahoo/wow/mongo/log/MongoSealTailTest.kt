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
import com.mongodb.WriteConcern
import com.mongodb.client.model.Filters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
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
import org.junit.jupiter.api.Test

/**
 * A seal of another node's block writes its placeholders one collection after another (#7597): until the last is
 * written, that node's late insert may still land in a collection not sealed yet, and its append answers committed.
 * A tail that reads meanwhile must not step over the sequence on the strength of the placeholder another collection
 * holds: a seal's placeholder inside a block the counter still lists is not final.
 */
class MongoSealTailTest : MongoLogFixtures() {
    @Test
    fun `a stream that lands in a collection a seal has not reached yet is delivered`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("seal")
        val order = AggregateType(context, ORDER)
        val refund = AggregateType(context, REFUND)
        // Node Z: its block lists both collections; its refund stream's insert is late, held back here.
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = order))
        val late = zombie.sequenceOf(stream("r-1", 1, aggregate = refund))
        val refunds = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoNames.of(MongoEventLog.PREFIX, context, REFUND))
        // Another node's block listed beside Z's: the late stream's sequence lies in one of the two only.
        MongoLogFixture.log(1, context).sequenceOf(stream("o-9", 1, aggregate = order))
        val stream = checkNotNull(refunds.findOneAndDelete(Filters.eq("_id", positionId(0, late))))

        val reader = SealNode(MongoLogFixture.client, context, "reader")
        var during: TailBatch? = null
        // The seal's `insertMany`s of Z's block so far, from its first sequence: one a collection, in the block's order.
        var seals = 0
        // Node A seals Z's block. Between its two collections' seals, a tail reads once, then Z's insert lands.
        val sealer = SealNode(
            faulty(
                many = { documents, insert ->
                    if (documents.all { it.getString(MongoEventLog.GAP) == MongoEventLog.GAP_SEALED } &&
                        documents.first().getLong(MongoEventLog.SEQUENCE) == first &&
                        ++seals == 2
                    ) {
                        during = reader.reads.read(0, first)
                        refunds.withWriteConcern(WriteConcern.MAJORITY).insertOne(stream)
                    }
                    insert(documents)
                },
            ),
            context,
            "sealer",
        )
        val block = sealer.blocks().single { late in it.from..it.to }
        block.collections.assert().containsExactly(
            MongoNames.of(MongoEventLog.PREFIX, context, ORDER),
            MongoNames.of(MongoEventLog.PREFIX, context, REFUND),
        )
        sealer.placeholders.seal(0, block)
        sealer.blocks().assert().doesNotContain(block)

        // The tail goes on from where the read during the seal left it: Z's committed stream is delivered.
        val read = checkNotNull(during)
        val after = reader.reads.read(0, read.through)
        (read.entries + after.entries).map { it.stream.ref.id }.assert().contains("r-1")
        read.through.assert().describedAs("the read while the seal was half done").isLessThan(late)
    }

    @Test
    fun `a closing's placeholder in a block the counter still lists is final`(): Unit = runBlocking {
        // A hand-off closes the block's remainder: done, and listed until its node reserves again or a tail clears it.
        val context = MongoLogFixture.newContext("seal")
        val writer = MongoLogFixture.log(1, context, listOf(ORDER))
        val first = writer.sequenceOf(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))
        writer.handedOff(0)
        val reader = SealNode(MongoLogFixture.client, context, "reader")
        val block = reader.blocks().single()
        reader.reads.read(0, first).through.assert().isEqualTo(block.to)
    }

    @Test
    fun `a seal that stops half done is done by the tail that waits at it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("seal")
        val zombie = MongoLogFixture.log(1, context, listOf(ORDER, REFUND))
        val first = zombie.sequenceOf(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))
        // The refund collection's seal fails: the block stays listed, sealed in order alone.
        var seals = 0
        val sealer = SealNode(
            faulty(many = { documents, insert -> if (++seals != 2) insert(documents) }),
            context,
            "sealer",
        )
        val block = sealer.blocks().single()
        assertThrownBy<MongoException> { sealer.placeholders.seal(0, block) }
        sealer.blocks().assert().containsExactly(block)

        // A node's tail waits at the seal's first placeholder, and seals the block again after the grace: refund
        // takes the seal's placeholders, which only a seal writes there, and then the block leaves the list.
        val refunds = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoNames.of(MongoEventLog.PREFIX, context, REFUND))
        val reader = MongoLogFixture.log(1, context)
        // Each wait ends at an event only the tail's seal produces (no other node's tail runs, DoneBlocks' 30 s grace is
        // longer than WAIT, and no read goes through a half sealed block), about 2 s after the tail starts (WAIT).
        val tailing = launch(Dispatchers.IO) { reader.tail(0, first).collect {} }
        try {
            withTimeout(WAIT) {
                while (refunds.find(Filters.eq("_id", positionId(0, first + 1))).first() == null) delay(POLL)
            }
            refunds.find(Filters.eq("_id", positionId(0, block.to))).first()!!.getString(MongoEventLog.GAP)
                .assert().isEqualTo(MongoEventLog.GAP_SEALED)
            withTimeout(WAIT) { while (sealer.blocks().isNotEmpty()) delay(POLL) }
        } finally {
            tailing.cancelAndJoin()
        }
    }

    /** The sequence [stream] is committed at. */
    private suspend fun MongoEventLog.sequenceOf(stream: EventStreamRecord): Long =
        (append(stream) as AppendOutcome.Committed).position.sequence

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
    }
}
