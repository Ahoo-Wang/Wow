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

package me.ahoo.wow.postgres

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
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

/** A tail of some aggregates on PostgreSQL: the statement that reads the other tables by position alone (#11619). */
class PostgresFilteredTailIntegrationTest : PostgresLogFixtures() {
    @Test
    fun `a filtered tail gives what the whole tail does of its aggregate, and advances past the run of others behind it`():
        Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val order = AggregateType(context, ORDER)
        val cart = AggregateType(context, CART)
        val log = PostgresFixture.log(1, context, options = PostgresEventLogOptions(tailBatch = BATCH))
        val types = listOf(cart, order, cart, cart, order, cart, cart, cart)
        types.forEachIndexed { index, type -> log.commit(stream("a-$index", 1, aggregate = type)) }
        val head = types.size.toLong()

        val signals = log.signals(after = null, through = head)

        val whole = withTimeout(TAIL_TIMEOUT_MS) { log.tail(0).take(types.size).toList() }
        signals.filterIsInstance<LogEntry>().assert().isEqualTo(whole.filter { it.stream.ref.type == order })
        val sequences = signals.map { it.position.sequence }
        sequences.assert().isEqualTo(sequences.distinct().sorted())
        signals.last().assert().isEqualTo(TailSignal.Advanced.of(LogPosition(0, head)))

        // The checkpoint it told is one to resume from.
        val next = log.commit(stream("next", 1, aggregate = order))
        log.signals(after = head, through = next.sequence).single().position.assert().isEqualTo(next)
    }

    @Test
    fun `a filtered tail waits at a missing sequence, though the entries past it are of other aggregates`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext()
            val log = PostgresFixture.log(1, context)
            val first = log.commit(stream("o-1", 1, aggregate = AggregateType(context, ORDER)))
            val lost = log.commit(stream("c-1", 1, aggregate = AggregateType(context, CART)))
            val past = log.commit(stream("c-2", 1, aggregate = AggregateType(context, CART)))
            execute("DELETE FROM \"${table(context, CART)}\" WHERE sequence = ${lost.sequence}")

            withTimeoutOrNull(TAIL_STALL_MS) { log.signals(after = null, through = past.sequence) }.assert().isNull()
            withTimeout(TAIL_TIMEOUT_MS) { log.tail(0, null, setOf(ORDER)).first() }
                .position.assert().isEqualTo(first)
        }

    @Test
    fun `a filtered tail goes past the entries of a table another log created after it started`(): Unit = runBlocking {
        val context = PostgresFixture.newContext()
        val order = AggregateType(context, ORDER)
        val reader = PostgresFixture.log(1, context, listOf(ORDER))
        val writer = PostgresFixture.log(1, context)
        val first = writer.commit(stream("o-1", 1, aggregate = order))
        reader.signals(after = null, through = first.sequence).single().position.assert().isEqualTo(first)

        // A type the reader's log does not know: the counter is ahead of the tables it reads.
        writer.commit(stream("c-1", 1, aggregate = AggregateType(context, CART)))
        val second = writer.commit(stream("o-2", 1, aggregate = order))

        reader.signals(after = first.sequence, through = second.sequence).filterIsInstance<LogEntry>()
            .single().position.assert().isEqualTo(second)
    }

    private suspend fun PostgresEventLog.commit(stream: EventStreamRecord): LogPosition =
        (append(stream, null) as AppendOutcome.Committed).position

    /** What this log's tail of [ORDER] tells after [after], until it came to [through]. */
    private suspend fun PostgresEventLog.signals(after: Long?, through: Long): List<TailSignal> =
        withTimeout(TAIL_TIMEOUT_MS) {
            tail(0, after, setOf(ORDER)).transformWhile {
                emit(it)
                it.position.sequence < through
            }.toList()
        }

    private companion object {
        const val ORDER = "order"
        const val CART = "cart"
        const val BATCH = 3
        const val TAIL_STALL_MS = 500L
    }
}
