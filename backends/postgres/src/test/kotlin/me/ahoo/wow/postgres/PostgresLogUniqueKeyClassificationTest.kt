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
import me.ahoo.wow.spi.log.LogPosition
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import org.postgresql.util.ServerErrorMessage
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Edge-case `23505` error shapes on [PostgresLogAppender] and [PostgresLogGroupAppender]: missing server error
 * metadata, missing constraint name, missing or foreign table name, and catalog lookup failures during group fallback.
 */
class PostgresLogUniqueKeyClassificationTest {
    private val context = "shop"
    private val order = AggregateType(context, "order")
    private val tables = PostgresEventLogTables(context)
    private val orderTable = tables.aggregate("order")

    @Test
    fun `single append leaves 23505 without server error, constraint, or matching table Unknown`() {
        val cases = listOf(
            PSQLException("duplicate key", PSQLState.UNIQUE_VIOLATION),
            PSQLException(ServerErrorMessage("SERROR\u0000C23505\u0000Mdup\u0000t${orderTable.base}\u0000")),
            PSQLException(
                ServerErrorMessage(
                    "SERROR\u0000C23505\u0000Mdup\u0000tother_table\u0000n${orderTable.requestKey}\u0000",
                ),
            ),
        )
        cases.forEach { failure ->
            val connection = mockk<Connection>(relaxed = true)
            val failingInsert = mockk<PreparedStatement>(relaxed = true)
            failingInsert.answering { throw failure }
            every { connection.prepareStatement(match { it.endsWith(orderTable.append) }) } returns failingInsert

            val appender = appenderFor(connection)
            appender.appendIn(connection, orderTable, 0, stream("o-1", 1, "req-1"), null, null, deadline())
                .assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        }
    }

    @Test
    fun `single append classifies 23505 when server error omits table name`() {
        val connection = mockk<Connection>(relaxed = true)
        val failingInsert = mockk<PreparedStatement>(relaxed = true)
        val failure = PSQLException(
            ServerErrorMessage("SERROR\u0000C23505\u0000Mdup\u0000n${orderTable.versionKey}\u0000"),
        )
        failingInsert.answering { throw failure }
        every { connection.prepareStatement(match { it.endsWith(orderTable.append) }) } returns failingInsert

        val versionQuery = mockk<PreparedStatement>(relaxed = true)
        val versionRows = mockk<ResultSet>(relaxed = true)
        every { versionRows.next() } returns true
        every { versionRows.getInt(1) } returns 3
        every { versionQuery.executeQuery() } returns versionRows
        every { connection.prepareStatement(orderTable.currentVersion) } returns versionQuery

        val appender = appenderFor(connection)
        appender.appendIn(connection, orderTable, 0, stream("o-1", 1, "req-1"), null, null, deadline())
            .assert().isEqualTo(AppendOutcome.Conflict(3))
    }

    @Test
    fun `group append leaves incomplete 23505 and catalog lookup failures Unknown`() {
        val cases = listOf(
            PSQLException("duplicate key", PSQLState.UNIQUE_VIOLATION) to false,
            PSQLException(ServerErrorMessage("SERROR\u0000C23505\u0000Mdup\u0000t${orderTable.base}\u0000")) to false,
            PSQLException(
                ServerErrorMessage("SERROR\u0000C23505\u0000Mdup\u0000tother_table\u0000n${orderTable.requestKey}\u0000"),
            ) to false,
            PSQLException(
                ServerErrorMessage("SERROR\u0000C23505\u0000Mdup\u0000t${orderTable.base}\u0000nrenamed_uq\u0000"),
            ) to true,
        )
        cases.forEach { (failure, failCatalog) ->
            val connection = groupConnection(groupFailure = failure, failCatalog = failCatalog)
            val groups = groupAppenderFor(connection)
            val entries = listOf(Append.of(stream("o-1", 1, "req-1")), Append.of(stream("o-2", 1, "req-2")))
            val outcomes = groups.appendAll(listOf(0, 0), entries, null, deadline())
            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
        }
    }

    @Test
    fun `group append falls back when 23505 omits table name`() {
        val failure = PSQLException(
            ServerErrorMessage("SERROR\u0000C23505\u0000Mdup\u0000n${orderTable.versionKey}\u0000"),
        )
        val connection = groupConnection(groupFailure = failure, singleSequences = listOf(10L, 11L))
        val groups = groupAppenderFor(connection)
        val entries = listOf(Append.of(stream("o-1", 1, "req-1")), Append.of(stream("o-2", 1, "req-2")))
        val outcomes = groups.appendAll(listOf(0, 0), entries, null, deadline())
        outcomes.assert().containsExactly(
            AppendOutcome.Committed(LogPosition(0, 10L)),
            AppendOutcome.Committed(LogPosition(0, 11L)),
        )
    }

    private fun deadline() = PostgresAppendDeadline(PostgresEventLogOptions.DEFAULT_APPEND_TIMEOUT.inWholeMilliseconds)

    private fun appenderFor(connection: Connection): PostgresLogAppender {
        val dataSource = dataSourceOf(connection)
        val logRows = PostgresLogRows(context)
        val catalog = PostgresLogCatalog(dataSource, context, 1, Ddl.NONE, tables)
        return PostgresLogAppender(
            dataSource,
            logRows,
            PostgresLogLookups(logRows),
            catalog,
            PostgresTypeRefusals(tables, catalog),
        )
    }

    private fun groupAppenderFor(connection: Connection): PostgresLogGroupAppender {
        val dataSource = dataSourceOf(connection)
        val logRows = PostgresLogRows(context)
        val catalog = PostgresLogCatalog(dataSource, context, 1, Ddl.NONE, tables)
        val refusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, PostgresLogLookups(logRows), catalog, refusals)
        return PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, refusals)
    }

    private fun dataSourceOf(connection: Connection): DataSource = mockk<DataSource>(relaxed = true).also {
        every { it.connection } returns connection
    }

    private fun groupConnection(
        groupFailure: PSQLException,
        failCatalog: Boolean = false,
        singleSequences: List<Long> = emptyList(),
    ): Connection {
        val connection = mockk<Connection>(relaxed = true)
        every { connection.autoCommit } returns true

        val existsStatement = mockk<PreparedStatement>(relaxed = true)
        val existsRows = mockk<ResultSet>(relaxed = true)
        every { existsRows.next() } returns false
        every { existsStatement.executeQuery() } returns existsRows
        every {
            connection.prepareStatement(match { "to_regclass" in it && "pg_index" !in it })
        } returns existsStatement

        val groupStatement = mockk<PreparedStatement>(relaxed = true)
        groupStatement.answering { throw groupFailure }
        val groupSql = tables.appendGroup(0, listOf(orderTable), listOf(0, 0))
        every { connection.prepareStatement(match { it.endsWith(groupSql) }) } returns groupStatement

        if (failCatalog) {
            val catalogStatement = mockk<PreparedStatement>(relaxed = true)
            every { catalogStatement.executeQuery() } throws SQLException("catalog unreadable", "42501")
            every { connection.prepareStatement(match { "pg_index" in it }) } returns catalogStatement
        }

        if (singleSequences.isNotEmpty()) {
            val seqIter = singleSequences.iterator()
            val singleStatement = mockk<PreparedStatement>(relaxed = true)
            singleStatement.answering {
                val seq = seqIter.next()
                mockk<ResultSet>(relaxed = true).also { rows ->
                    every { rows.next() } returns true
                    every { rows.getLong(1) } returns seq
                }
            }
            every { connection.prepareStatement(match { it.endsWith(orderTable.append) }) } returns singleStatement
        }

        return connection
    }

    private fun stream(id: String, version: Int, requestId: String) = EventStreamRecord(
        ref = order.ref("tenant", id),
        version = version,
        commandId = "cmd-$requestId",
        requestId = requestId,
        commandType = "$context.order.Act",
        commitTime = version.toLong(),
        events = listOf(EventRecord("$context.order.Acted", 1, "{}")),
        scope = Scope.NONE,
    )
}
