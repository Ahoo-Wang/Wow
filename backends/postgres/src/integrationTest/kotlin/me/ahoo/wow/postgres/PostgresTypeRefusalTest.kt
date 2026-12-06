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
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #8088: a refusal of one aggregate type that is definite, found while the store makes sure of the type or at the write,
 * is thrown by an append alone and answered [AppendOutcome.Unwritable] for that type's streams in a group, which commits
 * the other types' streams.
 */
class PostgresTypeRefusalTest : PostgresLogFixtures() {
    @Test
    fun `a type whose table would be the counters' is refused by its name and the group goes on`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("refused")
            val log = PostgresFixture.log(PARTITIONS, context)
            val served = AggregateType(context, ORDER)
            val clashing = AggregateType(context, COUNTERS)
            val alone = assertThrows<IllegalStateException> {
                runBlocking { log.append(stream(clashing.ref("t", "z"), 1), null) }
            }
            val table = PostgresIdentifiers.of("wow_log", context, COUNTERS)
            alone.message.assert().isEqualTo(
                "The log table $table of the aggregate partition in $context would be the log's partition counters " +
                    "table, so the aggregate cannot have one. Rename the aggregate."
            )
            val group = listOf(stream(served.ref("t", "a"), 1), stream(clashing.ref("t", "x"), 1))

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
            outcomes[1].assertRefusedAs(alone)
        }

    @Test
    fun `a type whose table would be the counters' in a later chunk fails alone and later chunks commit`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("refused")
            val log = PostgresFixture.log(PARTITIONS, context)
            val served = AggregateType(context, ORDER)
            val clashing = AggregateType(context, COUNTERS)
            val first = (1..STATEMENT_STREAMS).map { stream(served.ref("t", "a$it"), 1) }
            val second = listOf(stream(clashing.ref("t", "x"), 1), stream(served.ref("t", "b"), 1))

            val outcomes = log.appendAll((first + second).map { Append.of(it) })

            outcomes.filterIndexed { at, _ -> at != STATEMENT_STREAMS }
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            (outcomes[STATEMENT_STREAMS] as AppendOutcome.Unwritable).cause.message.assert()
                .contains("would be the log's partition counters table")
            log.head(0).assert().isEqualTo(STATEMENT_STREAMS + 1L)
        }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private companion object {
        const val ORDER = "order"

        /** The aggregate whose table would take the counter table's name. */
        const val COUNTERS = "partition"

        /** The streams of one statement, as the log cuts a group ([PostgresLogAppender.appendAll]). */
        const val STATEMENT_STREAMS = 1000
    }
}
