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

package me.ahoo.wow.http

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.aggregate
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance

/**
 * A sorted aggregation that names no limit is answered with every group, up to the default number of them, and refused
 * when it has more, rather than cut there without a word: whichever way a program reads, and on the route. One that
 * names its limit is a top N, answered as asked.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DefaultGroupLimitTest {
    private val node = QueryNode().also { node ->
        (1..DEFAULT + 1).forEach { node.save("alice-$it", items = it) }
        (1..DEFAULT).forEach { node.save("bob-$it", owner = "bob", items = it) }
    }
    private val reads = ProgramReads(node)

    @AfterAll
    fun close() = reads.close()

    private fun rows(name: String, each: suspend (RowQueries<*>) -> Unit): List<DynamicTest> =
        reads.of(name).map { (entry, queries) -> DynamicTest.dynamicTest(entry) { runBlocking { each(queries) } } }

    /** The carts by their number of items, the most items first. */
    private fun byItems(limit: Int? = null): AggregationQuery = aggregationQuery {
        terms("state.items", "items")
        count("carts")
        sort { "items".desc() }
        limit?.let(::limit)
    }

    private suspend fun RowQueries<*>.items(query: AggregationQuery): List<Int> =
        aggregate<Map<String, Number>>(query).toList().map { it.getValue("items").toInt() }

    @TestFactory
    fun `more groups than the default without a limit should be refused`() = rows("alice") { queries ->
        val problem = runCatching { queries.items(byItems()) }.exceptionOrNull() as WowProblemException
        problem.code.assert().isEqualTo(FrameworkCodes.QUERY_TOO_MANY_GROUPS)
        problem.status.assert().isEqualTo(400)
        problem.retry.assert().isEqualTo(RetryAdvice.NONE)
        val violation = problem.violations.single()
        violation.path.assert().isEqualTo("limit")
        violation.code.assert().isEqualTo(QueryErrorCodes.TOO_MANY_GROUPS)
        problem.message.assert().contains("[$DEFAULT]", "a sort and a limit")
    }

    @TestFactory
    fun `as many groups as the default without a limit should be answered whole`() = rows("bob") { queries ->
        queries.items(byItems()).assert().containsExactlyElementsOf((DEFAULT downTo 1).toList())
    }

    @TestFactory
    fun `a limit should answer the first groups up to it, however many there are`() = rows("alice") { queries ->
        queries.items(byItems(DEFAULT)).assert().containsExactlyElementsOf((DEFAULT + 1 downTo 2).toList())
        queries.items(byItems(DEFAULT + 1)).assert().hasSize(DEFAULT + 1)
    }

    @Test
    fun `the route should refuse, answer whole and answer up to a limit alike`() {
        fun query(user: String, limit: String = "") = node.query(
            """{"kind":"aggregate","groupBy":[{"type":"terms","field":"state.items","alias":"items"}],""" +
                """"metrics":[{"type":"count","alias":"carts"}],"sort":[{"field":"items","direction":"desc"}]$limit}""",
            user,
        )
        query("alice").assertQueryProblem(400, FrameworkCodes.QUERY_TOO_MANY_GROUPS)
        query("bob").body!!["rows"].size().assert().isEqualTo(DEFAULT)
        query("alice", ""","limit":$DEFAULT""").body!!["rows"].size().assert().isEqualTo(DEFAULT)
        // A limit is left out, never null: the route still says so.
        query("alice", ""","limit":null""").assertQueryProblem(400, FrameworkCodes.QUERY_MALFORMED)
    }

    private companion object {
        const val DEFAULT = AggregationQuery.DEFAULT_LIMIT
    }
}
