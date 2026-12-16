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
import me.ahoo.wow.spi.log.notAppendedAfter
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
 * Every PostgreSQL group commit statement keeps its bound parameters within the wire protocol's 65,535 limit even for
 * a single aggregate's chain of 3,500+ streams, while keeping chains within [PostgresLogGroupAppender.MAX_STATEMENT_STREAMS]
 * (such as 1,001 streams) in one statement (#7916).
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
        arraysAbove: Int = PostgresBatches.ARRAYS_ABOVE,
        statements: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        chunkSizes: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList(),
    ): PostgresLogGroupAppender {
        val absent: ResultSet = mockk(relaxed = true) { every { next() } returns false }
        val probeStatement: PreparedStatement = mockk(relaxed = true) { every { executeQuery() } returns absent }
        val connection: Connection = mockk(relaxed = true) {
            var lastArrayLength = 0
            every { autoCommit } returns true
            every { createArrayOf(any(), any()) } answers {
                lastArrayLength = secondArg<Array<out Any?>>().size
                mockk<SqlArray>(relaxed = true)
            }
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                statements += sql
                if ("WITH input" in sql) {
                    val valuesRows = ROW.findAll(sql).count()
                    mockk<PreparedStatement>(relaxed = true) {
                        answering {
                            val rows = if (valuesRows > 0) valuesRows else lastArrayLength
                            chunkSizes += rows
                            committedResultSet(rows)
                        }
                    }
                } else {
                    probeStatement
                }
            }
        }
        val dataSource: DataSource = mockk { every { this@mockk.connection } returns connection }
        val tables = PostgresEventLogTables(context)
        val logRows = PostgresLogRows(context)
        val catalog = PostgresLogCatalog(dataSource, context, 64, Ddl.NONE, tables)
        val typeRefusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, PostgresLogLookups(logRows), catalog, typeRefusals)
        return PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, typeRefusals, arraysAbove)
    }

    @Test
    fun `a chain of 3500 streams is committed by group statements each within the wire protocol parameter limit`() {
        val statements = CopyOnWriteArrayList<String>()
        val chunkSizes = CopyOnWriteArrayList<Int>()
        val arrayAppender = recordingGroupAppender(statements = statements, chunkSizes = chunkSizes)
        val streams = (1..CHAIN).map { Append.of(stream("agg", it)) }
        val arrayOutcomes = arrayAppender.appendAll(IntArray(CHAIN), streams, null, unreachedDeadline())

        arrayOutcomes.assert().hasSize(CHAIN)
        arrayOutcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val arrayGroups = statements.filter { "WITH input" in it }
        arrayGroups.assert().hasSize(2)
        arrayGroups.forEach { sql ->
            sql.assert().contains("unnest(")
            sql.count { it == '?' }.assert().isEqualTo(PostgresEventLogTables.GROUP_ARRAYS)
        }
        chunkSizes.assert().containsExactly(
            PostgresLogGroupAppender.MAX_STATEMENT_STREAMS,
            CHAIN - PostgresLogGroupAppender.MAX_STATEMENT_STREAMS,
        )
    }

    @Test
    fun `a chain of 3500 streams in VALUES mode stays within the wire protocol parameter limit`() {
        val statements = CopyOnWriteArrayList<String>()
        val valuesAppender = recordingGroupAppender(arraysAbove = Int.MAX_VALUE, statements = statements)
        val streams = (1..CHAIN).map { Append.of(stream("agg", it)) }
        val outcomes = valuesAppender.appendAll(IntArray(CHAIN), streams, null, unreachedDeadline())

        outcomes.assert().hasSize(CHAIN)
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

        val groups = statements.filter { "WITH input" in it }
        val alone = statements.filter { "WITH current" in it }
        groups.assert().hasSize(2)
        alone.assert().isEmpty()
        groups.forEach { sql ->
            val rows = ROW.findAll(sql).count()
            val parameters = rows * AggregateLogTable.STREAM_PARAMETERS
            (parameters <= PROTOCOL_LIMIT).assert()
                .describedAs("group of $rows streams binds $parameters parameters (limit $PROTOCOL_LIMIT)")
                .isTrue()
        }
    }

    @Test
    fun `chunksOf keeps a 1001 stream chain in one chunk and cuts past MAX_STATEMENT_STREAMS preserving version order`() {
        val medium = (1..1_001).map { Append.of(stream("a", it)) }
        chunksOf(medium, PostgresLogGroupAppender.MAX_GROUP).assert().hasSize(1)

        val cap = PostgresLogGroupAppender.MAX_STATEMENT_STREAMS
        val long = (1..(cap + 50)).map { Append.of(stream("a", it)) }
        val split = chunksOf(long, PostgresLogGroupAppender.MAX_GROUP, cap)
        split.map { it.size }.assert().containsExactly(cap, 50)
        split.flatten().map { it.value.stream.version }.assert().isEqualTo((1..(cap + 50)).toList())

        // Interleaved: aggregate b starts chunk 1 once chunk 0 reaches MAX_GROUP, then a overflows chunk 0 into chunk 1.
        val interleaved = (1..1_000).map { Append.of(stream("a", it)) } +
            listOf(Append.of(stream("b", 1))) +
            (1_001..(cap + 10)).map { Append.of(stream("a", it)) }
        val chunks = chunksOf(interleaved, PostgresLogGroupAppender.MAX_GROUP, cap)
        chunks.assert().hasSize(2)
        chunks[0].size.assert().isEqualTo(cap)
        chunks[1].size.assert().isEqualTo(11)
        val versionsOfA = chunks.flatten().filter { it.value.stream.ref.id == "a" }.map { it.value.stream.version }
        versionsOfA.assert().isEqualTo((1..(cap + 10)).toList())
    }

    @Test
    fun `an aggregate's later untried stream in a failing or skipped later chunk is a conflict behind its first (#8112)`() {
        val absent: ResultSet = mockk(relaxed = true) {
            every { next() } returns false
        }
        val probeStatement: PreparedStatement = mockk(relaxed = true) {
            every { executeQuery() } returns absent
        }
        val connection: Connection = mockk(relaxed = true) {
            var lastArrayLength = 0
            every { autoCommit } returns true
            every { createArrayOf(any(), any()) } answers {
                lastArrayLength = secondArg<Array<out Any?>>().size
                mockk<SqlArray>(relaxed = true)
            }
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                if ("WITH input" in sql) {
                    val valuesRows = ROW.findAll(sql).count()
                    mockk<PreparedStatement>(relaxed = true) {
                        answering { committedResultSet(if (valuesRows > 0) valuesRows else lastArrayLength) }
                    }
                } else {
                    probeStatement
                }
            }
        }
        val poolFailed = SQLException("The connection pool is exhausted.")
        val acquisitions = AtomicInteger()
        val dataSource: DataSource = mockk {
            every { this@mockk.connection } answers {
                // Chunk 0 acquires one connection and commits; chunk 1 fails before sending any statement.
                if (acquisitions.incrementAndGet() == 1) connection else throw poolFailed
            }
        }
        val tables = PostgresEventLogTables(context)
        val logRows = PostgresLogRows(context)
        val catalog = PostgresLogCatalog(dataSource, context, 64, Ddl.NONE, tables)
        val typeRefusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, PostgresLogLookups(logRows), catalog, typeRefusals)
        val groupAppender = PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, typeRefusals)

        val maxGroup = PostgresLogGroupAppender.MAX_GROUP
        // Chunk 0: maxGroup distinct aggregates; chunk 1: (maxGroup - 2) + [c v1, c v2]; chunk 2: [d v1, d v2].
        val chunk0 = (1..maxGroup).map { Append.of(stream("a-$it", 1)) }
        val c1 = stream("c", 1)
        val c2 = stream("c", 2)
        val chunk1 = (1..(maxGroup - 2)).map { Append.of(stream("b-$it", 1)) } + listOf(Append.of(c1), Append.of(c2))
        val d1 = stream("d", 1)
        val d2 = stream("d", 2)
        val chunk2 = listOf(Append.of(d1), Append.of(d2))
        val all = chunk0 + chunk1 + chunk2

        val outcomes = groupAppender.appendAll(IntArray(all.size), all, marks = null, deadline = unreachedDeadline())
        outcomes.take(maxGroup).forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val c1At = maxGroup + maxGroup - 2
        val c2At = c1At + 1
        val d1At = c2At + 1
        val d2At = d1At + 1
        (outcomes[c1At] as AppendOutcome.Unknown).cause.assert().isSameAs(poolFailed)
        outcomes[c2At].assert().isEqualTo(notAppendedAfter(c1, outcomes[c1At]))
        (outcomes[d1At] as AppendOutcome.Unknown).cause.assert().isSameAs(poolFailed)
        outcomes[d2At].assert().isEqualTo(notAppendedAfter(d1, outcomes[d1At]))
    }

    private companion object {
        const val CHAIN = 3500
        const val PROTOCOL_LIMIT = 65_535
        val ROW = Regex("""\(\d+, \d+,""")
    }
}
