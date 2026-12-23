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

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance

/**
 * A list that names no limit is read with the default list size, and says so when that is not every match: whichever
 * [RowQueries] a program holds, the node's own or a peer's client, such a list fails before its first row. The routes
 * answer it `limited`, which `QueryRoutesTest` holds.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DefaultListSizeTest {
    private val node = QueryNode(defaultListSize = DEFAULT).also { node ->
        (1..DEFAULT + 1).forEach { node.save("alice-$it") }
        (1..DEFAULT).forEach { node.save("bob-$it", owner = "bob") }
    }
    private val reads = ProgramReads(node, DEFAULT)

    @AfterAll
    fun close() = reads.close()

    private fun rows(name: String, each: suspend (RowQueries<*>) -> Unit): List<DynamicTest> =
        reads.of(name).map { (entry, queries) -> DynamicTest.dynamicTest(entry) { runBlocking { each(queries) } } }

    private fun list(filter: FilterExpression = MatchAllFilter, limit: Int? = null) = ListQuery(filter, limit = limit)

    @TestFactory
    fun `a list that names no limit and matches more than the default should fail before its first row`() =
        rows("alice") { queries ->
            val read = mutableListOf<Any?>()
            val failure = runCatching { queries.list(list()).collect { read += it } }.exceptionOrNull()
            read.assert().isEmpty()
            val problem = failure as WowProblemException
            problem.code.assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
            problem.status.assert().isEqualTo(400)
            // The same query matches as many again: a handler's failure is parked for a person, not retried.
            problem.retry.assert().isEqualTo(RetryAdvice.NONE)
            val violation = problem.violations.single()
            violation.path.assert().isEqualTo("limit")
            violation.code.assert().isEqualTo(QueryErrorCodes.SIZE_OUT_OF_RANGE)
            problem.message.assert().contains("[$DEFAULT]", "name a limit", "stream")
        }

    @TestFactory
    fun `a list that names no limit and matches no more than the default should answer every row`() =
        rows("bob") { queries ->
            queries.list(list()).toList().assert().hasSize(DEFAULT)
            queries.list(list(AggregateIdFilter("bob-1"))).toList().assert().hasSize(1)
            queries.list(list(AggregateIdFilter("missing"))).toList().assert().isEmpty()
        }

    @TestFactory
    fun `a list that names its limit should answer up to it, whatever more it matches`() = rows("alice") { queries ->
        queries.list(list(limit = 1)).toList().assert().hasSize(1)
        queries.list(list(limit = DEFAULT)).toList().assert().hasSize(DEFAULT)
        queries.list(list(limit = 100)).toList().assert().hasSize(DEFAULT + 1)
        queries.list(list(limit = DEFAULT)).take(1).toList().assert().hasSize(1)
    }

    @TestFactory
    fun `a stream should read every match without a limit`() = rows("alice") { queries ->
        queries.stream(list()).toList().assert().hasSize(DEFAULT + 1)
    }

    private companion object {
        const val DEFAULT = 2
    }
}
