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

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import java.sql.Array as SqlArray

/**
 * A group of any size is one statement, its parameters within the wire protocol's 65,535 limit: above
 * [PostgresBatches.ARRAYS_ABOVE] streams it binds each column as one array (#7916).
 */
class PostgresLogAppenderGroupLimitTest {
    private val context = "group_limit"
    private val type = AggregateType(context, "aggregate")

    private fun stream(id: String, version: Int): EventStreamRecord = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = version,
        commandId = "command-$id-$version",
        requestId = "request-$id-$version",
        commandType = "$context.aggregate.Act",
        commitTime = 1_700_000_000_000L + version,
        events = listOf(EventRecord("$context.aggregate.Happened", 1, """{"version":$version}""")),
        scope = Scope("owner", "space"),
        appendId = "append-$id-$version",
    )

    private fun committedResultSet(count: Int, startVersion: Int = 1): ResultSet {
        var row = 0
        return mockk(relaxed = true) {
            every { next() } answers { ++row <= count }
            every { getInt("version") } answers { startVersion + row - 1 }
            every { getLong("sequence") } answers { row.toLong() }
            every { wasNull() } returns false
        }
    }

    private fun recordingGroupAppender(
        statements: CopyOnWriteArrayList<String>,
        groupSizes: CopyOnWriteArrayList<Int>,
    ): PostgresLogGroupAppender {
        val absent: ResultSet = mockk(relaxed = true) { every { next() } returns false }
        val probeStatement: PreparedStatement = mockk(relaxed = true) { every { executeQuery() } returns absent }
        val connection: Connection = mockk(relaxed = true) {
            var lastArrayLength = 0
            answersSession()
            every { autoCommit } returns true
            every { createArrayOf(any(), any()) } answers {
                lastArrayLength = secondArg<Array<out Any?>>().size
                mockk<SqlArray>(relaxed = true)
            }
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                statements += sql
                if ("WITH input" in sql) {
                    mockk<PreparedStatement>(relaxed = true) {
                        answering {
                            groupSizes += lastArrayLength
                            committedResultSet(lastArrayLength)
                        }
                    }
                } else {
                    probeStatement
                }
            }
        }
        return groupAppender(mockk { every { this@mockk.connection } returns connection })
    }

    private fun groupAppender(dataSource: DataSource): PostgresLogGroupAppender {
        val tables = PostgresEventLogTables(context)
        val logRows = PostgresLogRows(context)
        val catalog = PostgresLogCatalog(dataSource, context, 64, Ddl.NONE, tables)
        val typeRefusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, PostgresLogLookups(logRows), catalog, typeRefusals)
        return PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, typeRefusals)
    }

    /** Appends [streams] as one group, which must commit in one statement of arrays. */
    private fun appendsInOneStatement(streams: List<Append>) {
        val statements = CopyOnWriteArrayList<String>()
        val groupSizes = CopyOnWriteArrayList<Int>()
        val outcomes = recordingGroupAppender(statements, groupSizes)
            .appendAll(IntArray(streams.size), streams, unreachedDeadline())

        outcomes.assert().hasSize(streams.size)
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val group = statements.single { "WITH input" in it }
        group.assert().contains("unnest(")
        group.count { it == '?' }.assert().isEqualTo(PostgresEventLogTables.GROUP_ARRAYS)
        groupSizes.assert().containsExactly(streams.size)
        statements.filter { "WITH current" in it }.assert().describedAs("streams appended alone").isEmpty()
    }

    @Test
    fun `a chain of 3500 streams of one aggregate is one statement of arrays`() {
        appendsInOneStatement((1..CHAIN).map { Append.of(stream("agg", it)) })
    }

    @Test
    fun `a group of 3500 aggregates is one statement of arrays`() {
        appendsInOneStatement((1..CHAIN).map { Append.of(stream("agg-$it", 1)) })
    }

    @Test
    fun `each stream of a group that was not sent is unwritable with its failure, whatever is ahead of it`() {
        val poolFailed = SQLException("The connection pool is exhausted.")
        val acquisitions = AtomicInteger()
        val dataSource: DataSource = mockk {
            every { this@mockk.connection } answers {
                acquisitions.incrementAndGet()
                throw poolFailed
            }
        }
        val group = (1..CHAIN).map { Append.of(stream("a-$it", 1)) } +
            listOf(Append.of(stream("c", 1)), Append.of(stream("c", 2)))

        val outcomes = groupAppender(dataSource).appendAll(IntArray(group.size), group, unreachedDeadline())

        outcomes.assert().hasSize(group.size)
        // Not a conflict behind an aggregate's first, which would have its caller decide again and wait again.
        outcomes.forEach { (it as AppendOutcome.Unwritable).cause.assert().isSameAs(poolFailed) }
        acquisitions.get().assert().describedAs("connections asked for").isEqualTo(1)
    }

    private companion object {
        const val CHAIN = 3500
    }
}
