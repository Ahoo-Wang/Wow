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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.TailSignal
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/** A tail of some aggregates on MongoDB, over the blocks, closings and seals of several nodes (#11619). */
class MongoFilteredTailIntegrationTest : MongoLogFixtures() {
    @Test
    fun `a filtered tail steps over a closed and a sealed block, and advances past the run of others behind it`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, ORDER)
            val cart = AggregateType(context, CART)
            // One node hands its block off closed, one stops with its own open, and the last goes on past both: its tail
            // seals the stopped node's block once the grace passed.
            val previous = MongoLogFixture.log(1, context, listOf(ORDER, CART))
            previous.commit(stream("c-1", 1, aggregate = cart))
            previous.commit(stream("o-1", 1, aggregate = order))
            previous.handedOff(0)
            val stopped = MongoLogFixture.log(1, context, listOf(ORDER, CART))
            stopped.commit(stream("o-2", 1, aggregate = order))
            val live = MongoLogFixture.log(1, context, listOf(ORDER, CART))
            live.commit(stream("c-2", 1, aggregate = cart))
            live.commit(stream("o-3", 1, aggregate = order))
            val head = live.commit(stream("c-3", 1, aggregate = cart)).sequence

            val signals = live.signals(after = null, through = head)

            val sequences = signals.map { it.position.sequence }
            sequences.assert().isEqualTo(sequences.distinct().sorted())
            signals.last().assert().isInstanceOf(TailSignal.Advanced::class.java)
            val entries = signals.filterIsInstance<LogEntry>()
            entries.map { it.stream.ref.id }.assert().containsExactly("o-1", "o-2", "o-3")
            entries.assert().isEqualTo(tailed(live, count = 6).filter { it.stream.ref.type == order })

            // The checkpoint it told is one to resume from: the next stream asked for is the next signal.
            val next = live.commit(stream("o-4", 1, aggregate = order))
            live.signals(after = sequences.last(), through = next.sequence)
                .filterIsInstance<LogEntry>().single().position.assert().isEqualTo(next)
        }

    /**
     * The rest of a handed-off block is one placeholder behind the partition's last stream, so past its head. A start
     * refuses a checkpoint past the head (`WorkerStarts.requireWithinHead` in `:runtime`, which this module does not
     * reach): a filtered tail that told the placeholder would keep the next owner from starting. The restart itself is
     * `FilteredTailCatchUpTest`'s.
     */
    @Test
    fun `no signal of a filtered tail lies past the head, whatever a handed-off block left behind it`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val order = AggregateType(context, ORDER)
            val previous = MongoLogFixture.log(1, context, listOf(ORDER, CART))
            previous.commit(stream("o-1", 1, aggregate = order))
            val last = previous.commit(stream("c-1", 1, aggregate = AggregateType(context, CART)))
            previous.handedOff(0)
            // The case it is about: the tail does read past the head.
            SealNode(MongoLogFixture.client, context, "reader").reads.read(0, 0L, setOf(ORDER)).through
                .assert().isGreaterThan(last.sequence)

            val owner = MongoLogFixture.log(1, context)
            owner.head(0).assert().isEqualTo(last.sequence)
            val told = CopyOnWriteArrayList<TailSignal>()
            val tail = launch(Dispatchers.Default) { owner.tail(0, null, setOf(ORDER)).collect { told += it } }
            try {
                withTimeout(TAIL_TIMEOUT_MS) { while (told.lastOrNull()?.position != last) delay(POLL_MS) }
                // Its polls go on past the placeholder meanwhile, and tell nothing of it.
                delay(TAIL_STALL_MS)
            } finally {
                tail.cancelAndJoin()
            }
            told.map { it.position }.assert().isEqualTo(told.map { it.position }.distinct())
            told.last().position.assert().isEqualTo(last)
            told.forEach { it.position.sequence.assert().isLessThanOrEqualTo(last.sequence) }

            // Saved as a checkpoint, it is one the next start takes, and reads on from.
            val restarted = MongoLogFixture.log(1, context)
            val head = checkNotNull(restarted.heads(listOf(0)).getValue(0))
            told.last().position.sequence.assert().isLessThanOrEqualTo(head)
            val next = restarted.commit(stream("o-2", 1, aggregate = order))
            restarted.signals(after = told.last().position.sequence, through = next.sequence)
                .single().position.assert().isEqualTo(next)
        }

    @Test
    fun `a filtered tail waits at a missing sequence, though the streams past it are of other aggregates`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(1, context)
            val first = log.commit(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))
            val lost = log.commit(stream("c-1", 1, aggregate = AggregateType(context, CART)))
            val past = log.commit(stream("c-2", 1, aggregate = AggregateType(context, CART)))
            MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, CART))
                .deleteOne(
                    Filters.and(
                        Filters.eq(MongoEventLog.PARTITION, 0),
                        Filters.eq(MongoEventLog.SEQUENCE, lost.sequence),
                    ),
                )

            // Within the grace, after which this node's tail fills its own unwritten sequence.
            withTimeoutOrNull(TAIL_STALL_MS) { log.signals(after = null, through = past.sequence) }.assert().isNull()
            withTimeout(TAIL_TIMEOUT_MS) { log.tail(0, null, setOf(ORDER)).first() }
                .position.assert().isEqualTo(first)
        }

    @Test
    fun `a filtered tail crosses a run of others longer than its window a window at a time`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(1, context, tailBatch = WINDOW)
        repeat(WINDOW * 3) { log.commit(stream("c-$it", 1, aggregate = AggregateType(context, CART))) }
        val order = log.commit(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))

        val signals = log.signals(after = null, through = order.sequence)

        signals.filterIsInstance<LogEntry>().single().position.assert().isEqualTo(order)
        // Each window told how far it went, so a restart half way reads no run again.
        signals.filterIsInstance<TailSignal.Advanced>().size.assert().isGreaterThanOrEqualTo(3)
    }

    private suspend fun MongoEventLog.commit(stream: EventStreamRecord): LogPosition =
        (append(stream, null) as AppendOutcome.Committed).position

    /** What this log's tail of [ORDER] tells after [after], until it came to [through]. */
    private suspend fun MongoEventLog.signals(after: Long?, through: Long): List<TailSignal> =
        withTimeout(TAIL_TIMEOUT_MS) {
            tail(0, after, setOf(ORDER)).transformWhile {
                emit(it)
                it.position.sequence < through
            }.toList()
        }

    private companion object {
        const val ORDER = "order"
        const val CART = "cart"
        const val WINDOW = 4
        const val POLL_MS = 10L

        /** Under the grace a tail waits at a missing sequence before it resolves it (one second). */
        const val TAIL_STALL_MS = 500L
    }
}
