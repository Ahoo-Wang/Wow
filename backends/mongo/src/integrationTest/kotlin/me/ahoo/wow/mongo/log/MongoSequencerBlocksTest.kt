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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.ExecutionLease
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * The blocks of sequences the sequencer reserves for each node (MongoSequencer), as the log's appends meet them: a
 * node's remainder closed, a stopped node's block sealed, a collection a block does not list.
 */
class MongoSequencerBlocksTest : MongoLogFixtures() {
    @Test
    fun `a node's unused remainder is closed when another node's block lies past it`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val first = MongoLogFixture.log(1, context)
        val second = MongoLogFixture.log(1, context)
        val type = AggregateType(context, "order")
        first.append(stream("a", 1, aggregate = type))
        (second.append(stream("b", 1, aggregate = type)) as AppendOutcome.Committed).position.sequence
            .assert().isEqualTo(MongoEventLog.BLOCK + 1)
        // The first node's tail waits at 2, its own sequence not allocated, then closes its block there.
        tailed(first, 2).map { it.stream.ref.id }.assert().containsExactly("a", "b")
        (first.append(stream("c", 1, aggregate = type)) as AppendOutcome.Committed).position.sequence
            .assert().isGreaterThan(MongoEventLog.BLOCK * 2)
        counter(context).getList("blocks", org.bson.Document::class.java).map { it.getLong("from") }
            .assert().doesNotContain(1L)
    }

    @Test
    fun `a stopped node's block is sealed, and its late write takes a new block`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val stopped = MongoLogFixture.log(1, context)
        val owner = MongoLogFixture.log(1, context)
        val type = AggregateType(context, "order")
        stopped.append(stream("a", 1, aggregate = type))
        owner.append(stream("b", 1, aggregate = type))
        // The owner's tail waits at 2, in the stopped node's block, then seals the rest of it with placeholders.
        tailed(owner, 2).map { it.stream.ref.id }.assert().containsExactly("a", "b")
        // The node was not stopped after all: its next sequence is taken, so it appends from a new block.
        val late = stopped.append(stream("c", 1, aggregate = type)) as AppendOutcome.Committed
        late.position.sequence.assert().isGreaterThan(MongoEventLog.BLOCK * 2)
        tailed(owner, 3).map { it.stream.ref.id }.assert().containsExactly("a", "b", "c")
    }

    @Test
    fun `an aggregate's next stream lands after its previous one, whichever node wrote that`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val first = MongoLogFixture.log(1, context)
        val second = MongoLogFixture.log(1, context)
        val type = AggregateType(context, "order")
        first.append(stream("x", 1, aggregate = type))
        val v2 = second.append(stream("a", 1, aggregate = type)).let { second.append(stream("a", 2, aggregate = type)) }
        val v3 = first.append(stream("a", 3, aggregate = type))
        ((v3 as AppendOutcome.Committed).position.sequence > (v2 as AppendOutcome.Committed).position.sequence)
            .assert().isTrue()
        val versions = withTimeout(TAIL_TIMEOUT_MS + MongoEventLog.STALL_GRACE.inWholeMilliseconds * 4) {
            first.tail(0).take(4).toList()
        }.filter { it.stream.ref.id == "a" }.map { it.stream.version }
        versions.assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `an append to a collection its block does not list takes a new block`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(1, context)
        val order = AggregateType(context, "order")
        val cart = AggregateType(context, "cart")
        log.append(stream("a", 1, aggregate = order))
        (log.append(stream("b", 1, aggregate = cart)) as AppendOutcome.Committed).position.sequence
            .assert().isEqualTo(MongoEventLog.BLOCK + 1)
        tailed(log, 2).map { it.stream.ref.type }.assert().containsExactly(order, cart)
    }

    @Test
    fun `a group whose block another node sealed is appended again, each stream alone`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val stopped = MongoLogFixture.log(1, context)
        val owner = MongoLogFixture.log(1, context)
        stopped.append(group(context, "a").single().stream)
        owner.append(group(context, "b").single().stream)
        tailed(owner, 2).map { it.stream.ref.id }.assert().containsExactly("a", "b")
        stopped.appendAll(group(context, "c", "d")).forEach { outcome ->
            (outcome as AppendOutcome.Committed).position.sequence.assert().isGreaterThan(MongoEventLog.BLOCK * 2)
        }
        tailed(owner, 4).map { it.stream.ref.id }.assert().containsExactly("a", "b", "c", "d")
    }

    @Test
    fun `a block of this node no lane holds is sealed by its own tail, as after a reservation's lost reply`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(1, context)
            val other = MongoLogFixture.log(1, context)
            val type = AggregateType(context, "order")
            log.append(stream("a", 1, aggregate = type))
            // The node's next reservation committed and its reply was lost: the block is listed in the node's name,
            // and none of its lanes knows it.
            val first = counter(context).getList("blocks", Document::class.java).single()
            val lost = Document(first).append("from", MongoEventLog.BLOCK + 1).append("to", MongoEventLog.BLOCK * 2)
            counters(context).updateOne(
                Filters.eq("_id", 0),
                Updates.combine(Updates.push("blocks", lost), Updates.set("sequence", MongoEventLog.BLOCK * 2)),
            )
            (other.append(stream("b", 1, aggregate = type)) as AppendOutcome.Committed).position.sequence
                .assert().isEqualTo(MongoEventLog.BLOCK * 2 + 1)
            // The node's tail closes its own remainder at 2, waits at the lost block's first sequence past the stall
            // grace, then seals the block.
            tailed(log, 2).map { it.stream.ref.id }.assert().containsExactly("a", "b")
            counter(context).getList("blocks", Document::class.java).map { it.getLong("from") }
                .assert().doesNotContain(MongoEventLog.BLOCK + 1)
        }

    @Test
    fun `a node that hands a partition off closes its remainder, so the next owner's tail does not wait at it`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val old = MongoLogFixture.log(1, context)
            val next = MongoLogFixture.log(1, context)
            val type = AggregateType(context, "order")
            old.append(stream("a", 1, aggregate = type))
            old.handedOff(0)
            // One range placeholder over the sequences the node did not give out.
            val closed = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(collection(context, "order"))
                .find(Filters.eq(MongoEventLog.GAP_TO, MongoEventLog.BLOCK)).toList()
            closed.map { it.getLong(MongoEventLog.SEQUENCE) }.assert().containsExactly(2L)
            (next.append(stream("b", 1, aggregate = type)) as AppendOutcome.Committed).position.sequence
                .assert().isEqualTo(MongoEventLog.BLOCK + 1)
            tailed(next, 2).map { it.stream.ref.id }.assert().containsExactly("a", "b")
            // Nothing is left to close: a second hand-off writes nothing.
            old.handedOff(0)
            assertThrownBy<IllegalArgumentException> { runBlocking { old.handedOff(1) } }
            assertThrownBy<IllegalArgumentException> { runBlocking { old.handedOff(-1) } }
        }

    @Test
    fun `an append without the lease takes exactly the sequences it writes, alone or in a group`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val degraded = MongoLogFixture.log(1, context)
            val owner = MongoLogFixture.log(1, context)
            val type = AggregateType(context, "order")
            withContext(ExecutionLease.NOT_HELD) {
                (degraded.append(stream("a", 1, aggregate = type)) as AppendOutcome.Committed).position.sequence
                    .assert().isEqualTo(1L)
                degraded.appendAll(group(context, "b", "c")).map { (it as AppendOutcome.Committed).position.sequence }
                    .assert().containsExactly(2L, 3L)
            }
            // No block of the node is open past them: the owner's block starts right after.
            (owner.append(stream("d", 1, aggregate = type)) as AppendOutcome.Committed).position.sequence
                .assert().isEqualTo(4L)
            tailed(owner, 4).map { it.stream.ref.id }.assert().containsExactly("a", "b", "c", "d")
        }

    @Test
    fun `a partition gives out no sequence past the highest a position holds`(): Unit = runBlocking {
        // A block past 2^51 - 1 would take positions of the next partition (#6746): it is refused, the counter kept.
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(1, context, listOf("order"))
        val near = MongoEventLog.MAX_SEQUENCE - MongoEventLog.BLOCK + 1
        counters(context).updateOne(Filters.eq("_id", 0), Updates.set(MongoEventLog.SEQUENCE, near))

        log.append(stream("a", 1, aggregate = AggregateType(context, "order")))
            .unwritten<IllegalStateException>().assert()
            .hasMessageContaining("fewer than ${MongoEventLog.BLOCK} sequences left")

        counter(context).getLong(MongoEventLog.SEQUENCE).assert().isEqualTo(near)
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, "order"))
            .countDocuments().assert().isZero()
    }

    private fun counters(context: String) =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(countersCollection(context))

    private fun counter(context: String) =
        counters(context).find(Filters.eq("_id", 0)).first()!!
}
