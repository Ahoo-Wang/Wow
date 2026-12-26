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
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.FindOneAndUpdateOptions
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/** [MongoSequencer] over a counter that hands out blocks of [BLOCK] (decision D271). */
class MongoSequencerTest {
    private var reserved = 0L
    private var failReservation = false

    /** Each reservation's update, as JSON. */
    private val reservations = ArrayList<String>()
    private val counters = mockk<MongoCollection<Document>>(relaxed = true).also { counters ->
        every { counters.findOneAndUpdate(any<Bson>(), any<List<Bson>>(), any<FindOneAndUpdateOptions>()) } answers {
            if (failReservation) throw MongoException("unreachable")
            val update = secondArg<List<Bson>>()
            reservations += update.joinToString { (it as Document).toJson() }
            // The size the reservation asked for: the counter's sequence plus it.
            val set = (update.single() as Document).get("\$set", Document::class.java)
            val sequence = set.get(MongoEventLog.SEQUENCE, Document::class.java)
            reserved += sequence.getList("\$add", Any::class.java)[1] as Long
            Document(MongoEventLog.SEQUENCE, reserved)
        }
        // A reservation takes the counters within what is left of its append's bound: the same counters here.
        every { counters.withTimeout(any(), any()) } returns counters
    }
    private val sequencer = MongoSequencer(counters, NODE, BLOCK, 1)
    private val registered = { listOf(ORDER) }

    private fun allocate(collection: String = ORDER, after: Long = 0, exact: Boolean = false) =
        // Each allocation an append's own, within its own bound.
        sequencer.allocate(0, collection, after, exact, AppendDeadline(APPEND_MILLIS), registered)

    private fun removals() = verify(exactly = 0) { counters.updateOne(any<Bson>(), any<Bson>()) }

    /** Whether the last reservation took this node's blocks starting at [froms] out of the list. */
    private fun tookOut(vararg froms: Long): Boolean = reservations.last().let { update ->
        update.contains("\"\$filter\"") && update.contains("\"\$\$block.from\", [${froms.joinToString(", ")}]")
    }

    @Test
    fun `a block gives its sequences in turn, one reservation for all of them`() {
        (1..BLOCK).map { allocate().sequence }.assert().isEqualTo((1L..BLOCK).toList())
        allocate().sequence.assert().isEqualTo(BLOCK + 1)
        reserved.assert().isEqualTo(BLOCK * 2)
    }

    @Test
    fun `an append to a collection the block does not list takes a new block and closes the old one`() {
        allocate().sequence.assert().isEqualTo(1L)
        val cart = allocate(CART)
        cart.sequence.assert().isEqualTo(BLOCK + 1)
        val closing = checkNotNull(cart.closing)
        listOf(closing.from, closing.to, closing.collection).assert().containsExactly(2L, BLOCK, ORDER)
        sequencer.settle(0, 1)
        sequencer.settle(closing)
        // Done, the old block waits on the list for the next reservation, which takes it out in its own update.
        removals()
        allocate(CART, after = BLOCK * 3).sequence.assert().isEqualTo(BLOCK * 2 + 1)
        tookOut(1).assert().isTrue()
        removals()
    }

    @Test
    fun `a sequence after one beyond the block takes a new block`() {
        allocate()
        allocate(after = BLOCK * 3).sequence.assert().isEqualTo(BLOCK + 1)
    }

    @Test
    fun `a reservation that fails leaves the current block as it was`() {
        allocate()
        failReservation = true
        assertThrownBy<MongoException> { allocate(CART) }
        failReservation = false
        allocate().sequence.assert().isEqualTo(2L)
    }

    @Test
    fun `a used-up block whose sequences are settled leaves the list when the next is reserved`() {
        (1..BLOCK).forEach { sequencer.settle(0, allocate().sequence) }
        removals()
        allocate()
        // Taken out in the next reservation's own update, no write of its own.
        tookOut(1).assert().isTrue()
        removals()
    }

    @Test
    fun `an abandoned block gives no more sequences`() {
        val first = allocate().sequence
        sequencer.abandon(0, first)
        allocate().sequence.assert().isEqualTo(BLOCK + 1)
    }

    @Test
    fun `an abandoned block stays listed for a tail to seal, whatever its node reserves next`() {
        val first = allocate().sequence
        sequencer.settle(0, first)
        val second = allocate().sequence
        sequencer.abandon(0, second)
        sequencer.settle(0, second)

        val mine = MongoSequencer.OpenBlock(NODE, 1, BLOCK, listOf(ORDER))
        (sequencer.resolve(0, BLOCK, listOf(mine)) as MongoSequencer.Resolution.Seal).block.assert().isEqualTo(mine)
        allocate().sequence.assert().isEqualTo(BLOCK + 1)
        reservations.last().contains("\"\$filter\"").assert().isFalse()
    }

    @Test
    fun `a block is abandoned once, whichever append meets the seal first, its closing written or not`() {
        val first = allocate().sequence
        val second = allocate().sequence
        val closing = checkNotNull(sequencer.handOff(0))

        sequencer.abandon(0, first)
        sequencer.abandon(0, second)
        sequencer.settle(0, first)
        sequencer.settle(0, second)
        sequencer.settle(closing)

        allocate().sequence.assert().isEqualTo(BLOCK + 1)
        reservations.last().contains("\"\$filter\"").assert().isFalse()
    }

    @Test
    fun `the tail waits at a sequence in flight or in no block, and seals another node's block`() {
        val inFlight = allocate().sequence
        val mine = MongoSequencer.OpenBlock(NODE, 1, BLOCK, listOf(ORDER))
        val theirs = MongoSequencer.OpenBlock("other", BLOCK + 1, BLOCK * 2, listOf(ORDER))
        sequencer.resolve(0, inFlight, listOf(mine)).assert().isEqualTo(MongoSequencer.Resolution.Wait)
        sequencer.resolve(0, BLOCK * 5, listOf(mine)).assert().isEqualTo(MongoSequencer.Resolution.Wait)
        (sequencer.resolve(0, BLOCK + 3, listOf(mine, theirs)) as MongoSequencer.Resolution.Seal).block
            .assert().isEqualTo(theirs)
    }

    @Test
    fun `the tail seals a block of this node no lane holds, and waits in a done block the lane still keeps`() {
        // Two blocks done, the second first, each kept for the next reservation to take out.
        val first = allocate().sequence
        val second = allocate(CART)
        val third = allocate(ITEM)
        sequencer.settle(0, second.sequence)
        sequencer.settle(checkNotNull(third.closing))
        sequencer.settle(0, first)
        sequencer.settle(checkNotNull(second.closing))
        val done = MongoSequencer.OpenBlock(NODE, 1, BLOCK, listOf(ORDER))
        sequencer.resolve(0, first + 2, listOf(done)).assert().isEqualTo(MongoSequencer.Resolution.Wait)
        // Listed in this node's name, never known to its lane: a reservation whose reply was lost.
        val lost = MongoSequencer.OpenBlock(NODE, BLOCK * 3 + 1, BLOCK * 4, listOf(ORDER))
        (sequencer.resolve(0, BLOCK * 3 + 1, listOf(lost)) as MongoSequencer.Resolution.Seal).block
            .assert().isEqualTo(lost)
    }

    @Test
    fun `the tail closes this node's unallocated remainder, and closes it again while its range is unwritten`() {
        allocate()
        val mine = listOf(MongoSequencer.OpenBlock(NODE, 1, BLOCK, listOf(ORDER)))
        val close = sequencer.resolve(0, 2, mine) as MongoSequencer.Resolution.Close
        close.closing.from.assert().isEqualTo(2L)
        (sequencer.resolve(0, 2, mine) as MongoSequencer.Resolution.Close).closing.from.assert().isEqualTo(2L)
        sequencer.settle(close.closing)
        sequencer.resolve(0, 2, mine).assert().isEqualTo(MongoSequencer.Resolution.Wait)
    }

    @Test
    fun `the tail fills an unfilled sequence in the collection its append wrote to`() {
        allocate()
        val sequence = allocate(CART).sequence
        sequencer.unfilled(0, sequence, CART, MongoEventLog.GAP_FAILED)
        val mine = listOf(MongoSequencer.OpenBlock(NODE, BLOCK + 1, BLOCK * 2, listOf(ORDER, CART)))
        val fill = sequencer.resolve(0, sequence, mine) as MongoSequencer.Resolution.Fill
        fill.collection.assert().isEqualTo(CART)
        // The reason it was left with: whether its stream surely did not land decides where its placeholder may go.
        fill.reason.assert().isEqualTo(MongoEventLog.GAP_FAILED)
        // Left unfilled again, by the tail's own fill, it keeps when its append first left it: the stream's attempts
        // are bounded from then.
        sequencer.unfilled(0, sequence, ORDER, MongoEventLog.GAP_FAILED)
        val again = sequencer.resolve(0, sequence, mine) as MongoSequencer.Resolution.Fill
        again.collection.assert().isEqualTo(ORDER)
        again.since.assert().isSameAs(fill.since)
        sequencer.settle(0, sequence)
        sequencer.resolve(0, sequence, mine).assert().isEqualTo(MongoSequencer.Resolution.Wait)
    }

    @Test
    fun `the counter's open blocks read back`() {
        sequencer.openBlocks(null).assert().isEmpty()
        val counter = Document(
            MongoSequencer.BLOCKS,
            listOf(
                Document(MongoSequencer.NODE, NODE).append(MongoSequencer.FROM, 1L).append(MongoSequencer.TO, BLOCK)
                    .append(MongoSequencer.COLLECTIONS, listOf(ORDER)),
            ),
        )
        sequencer.openBlocks(counter).assert().containsExactly(MongoSequencer.OpenBlock(NODE, 1, BLOCK, listOf(ORDER)))
    }

    @Test
    fun `an append without the lease takes exactly its sequence and closes the current block`() {
        allocate().sequence.assert().isEqualTo(1L)
        val degraded = allocate(exact = true)
        degraded.sequence.assert().isEqualTo(BLOCK + 1)
        val closing = checkNotNull(degraded.closing)
        listOf(closing.from, closing.to).assert().containsExactly(2L, BLOCK)
        reserved.assert().isEqualTo(BLOCK + 1)
        // Its block is used up: the next takes one of its own again, with nothing to close.
        allocate(exact = true).let { listOf(it.sequence, it.closing) }.assert().containsExactly(BLOCK + 2, null)
        reserved.assert().isEqualTo(BLOCK + 2)
        // With the lease again, a whole block.
        allocate().sequence.assert().isEqualTo(BLOCK + 3)
        reserved.assert().isEqualTo(BLOCK * 2 + 2)
    }

    @Test
    fun `a hand-off closes the current block's remainder, and nothing once it is used up or there is none`() {
        sequencer.handOff(0).assert().isNull()
        allocate().sequence.assert().isEqualTo(1L)
        val closing = checkNotNull(sequencer.handOff(0))
        listOf(closing.from, closing.to, closing.collection).assert().containsExactly(2L, BLOCK, ORDER)
        // The node allocates from a new block after it, should it own the partition again.
        allocate().sequence.assert().isEqualTo(BLOCK + 1)
        repeat(BLOCK.toInt() - 1) { allocate() }
        sequencer.handOff(0).assert().isNull()
    }

    @Test
    fun `a sequence this node never gave out of its current block is closed at once, one it gave out is not`() {
        allocate().sequence.assert().isEqualTo(1L)
        // Given out, its append may still land: the tail waits the grace.
        sequencer.unallocated(0, 1).assert().isNull()
        // Past the block: another node's, whose seal is the tail's after the grace.
        sequencer.unallocated(0, BLOCK + 1).assert().isNull()
        val closing = checkNotNull(sequencer.unallocated(0, 3))
        listOf(closing.from, closing.to, closing.collection).assert().containsExactly(2L, BLOCK, ORDER)
        // Closed, the block is no longer current; a sequence in no block of this node is not its to close.
        sequencer.unallocated(0, 3).assert().isNull()
        sequencer.unallocated(0, BLOCK + 1).assert().isNull()
        // The next append takes a new block.
        allocate().sequence.assert().isEqualTo(BLOCK + 1)
    }

    @Test
    fun `every closing names the collection its block was reserved for, not the first one the registry lists`() {
        // Under ddl none the registry may list item, which does not exist: a closing there would create it (#8067).
        // The block's own collection in the middle of what it names, neither its first nor its last.
        val listed = { listOf(ITEM, ORDER, CART) }
        val closings = ArrayList<MongoSequencer.Closing?>()
        fun node() = MongoSequencer(counters, NODE, BLOCK, 1).also {
            it.allocate(0, ORDER, 0, false, AppendDeadline(APPEND_MILLIS), listed)
        }
        // A hand-off, and the tail's close again of a closing not written.
        node().let { sequencer ->
            closings += sequencer.handOff(0)
            val block = MongoSequencer.OpenBlock(NODE, reserved - BLOCK + 1, reserved, listOf(ITEM, ORDER, CART))
            closings += (sequencer.resolve(0, reserved - 1, listOf(block)) as MongoSequencer.Resolution.Close).closing
        }
        // The tail's close at once, another node's block past this one, and an append without the lease.
        closings += node().unallocated(0, reserved)
        closings += node().overtaken(0, reserved + 1)
        closings += node().allocate(0, ORDER, 0, true, AppendDeadline(APPEND_MILLIS), listed).closing

        closings.map { it?.collection }.assert().containsExactly(ORDER, ORDER, ORDER, ORDER, ORDER)
    }

    @Test
    fun `a block holds at least one sequence`() {
        assertThrownBy<IllegalArgumentException> { MongoSequencer(counters, NODE, 0, 1) }
    }

    private companion object {
        const val BLOCK = 4L
        const val NODE = "node"
        const val ORDER = "wow_log__shop__order"
        const val CART = "wow_log__shop__cart"
        const val ITEM = "wow_log__shop__item"
        const val APPEND_MILLIS = 5_000L
    }
}
