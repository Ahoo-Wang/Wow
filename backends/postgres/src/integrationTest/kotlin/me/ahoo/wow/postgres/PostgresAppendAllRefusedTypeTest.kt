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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #7622: a group whose one aggregate type's table the store refuses (missing under `ddl: validate`) answers each stream
 * of that type [AppendOutcome.Unwritable], carrying what its append alone throws, and commits the other types', in any
 * chunk of the call; a group of refused streams alone is answered so too.
 */
class PostgresAppendAllRefusedTypeTest : PostgresLogFixtures() {
    @Test
    fun `a group fails the refused type's streams alone and commits the others`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("refused")
        val (log, alone) = refusing(context)
        val served = AggregateType(context, "order")
        val forgotten = AggregateType(context, REFUND)
        // Two aggregates of the refused type, one with a later stream: each answered by the refusal.
        val group = listOf(
            stream(served.ref("t", "a"), 1),
            stream(forgotten.ref("t", "x"), 1),
            stream(served.ref("t", "b"), 1),
            stream(forgotten.ref("t", "x"), 2),
            stream(forgotten.ref("t", "y"), 1),
        )
        val outcomes = log.appendAll(group.map { Append.of(it) })

        outcomes.size.assert().isEqualTo(group.size)
        listOf(0, 2).forEach { at ->
            outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
        }
        listOf(1, 3, 4).forEach { at -> outcomes[at].assertRefusedAs(alone) }
    }

    @Test
    fun `a group of refused streams alone, or of one, is answered, not thrown`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("refused")
        val (log, alone) = refusing(context)
        val forgotten = AggregateType(context, REFUND)
        val streams = listOf(
            stream(forgotten.ref("t", "x"), 1),
            stream(forgotten.ref("t", "x"), 2),
            stream(forgotten.ref("t", "y"), 1),
        )
        log.appendAll(streams.map { Append.of(it) }).forEach { it.assertRefusedAs(alone) }
        log.appendAll(listOf(Append.of(stream(forgotten.ref("t", "w"), 1)))).single().assertRefusedAs(alone)
        log.head(0).assert().isNull()
    }

    @Test
    fun `a refused type in a later chunk fails alone, after the first chunk committed`(): Unit = runBlocking {
        // The call commits a chunk a time: a refusal in the second is not thrown once the first committed.
        val context = PostgresFixture.newContext("refused")
        val (log, alone) = refusing(context)
        val served = AggregateType(context, "order")
        val forgotten = AggregateType(context, REFUND)
        val first = (1..STATEMENT_STREAMS).map { stream(served.ref("t", "a$it"), 1) }
        val second = listOf(stream(forgotten.ref("t", "x"), 1), stream(served.ref("t", "b"), 1))
        val outcomes = log.appendAll((first + second).map { Append.of(it) })

        outcomes.take(STATEMENT_STREAMS + 2).filterIndexed { at, _ -> at != STATEMENT_STREAMS }
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        outcomes[STATEMENT_STREAMS].assertRefusedAs(alone)
        log.head(0).assert().isEqualTo(STATEMENT_STREAMS + 1L)
    }

    /** [context]'s log under `validate`, `order`'s table made and `refund`'s forgotten; what an append of refund throws. */
    private fun refusing(context: String): Pair<PostgresEventLog, IllegalStateException> {
        PostgresFixture.log(PARTITIONS, context, listOf("order"))
        val log = PostgresFixture.log(PARTITIONS, context, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE))
        val alone = assertThrows<IllegalStateException> {
            runBlocking { log.append(stream(AggregateType(context, REFUND).ref("t", "z"), 1), null) }
        }
        return log to alone
    }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private companion object {
        const val REFUND = "refund"

        /** The streams of one statement, as the log cuts a group ([PostgresLogAppender.appendAll]). */
        const val STATEMENT_STREAMS = 1000
    }
}
