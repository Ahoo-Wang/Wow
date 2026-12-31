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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Unit tests for partition counter refusals on PostgreSQL (#8739, #8746, #8760):
 * - [PostgresTailReads.readTail] refuses a missing counter row rather than answering head 0 (#8739);
 * - [PostgresTypeRefusals.countersMissingRefusal] classifies a dropped counter table, non-table relation,
 *   present counter table, and read failure (#8760);
 * - [PostgresLogCatalog.createSchema] handles missing registry cleanly when checking surviving entries (#8746).
 */
class PostgresCounterRefusalTest {
    private val context = "shop"
    private val tables = PostgresEventLogTables(context)
    private val order = AggregateType(context, "order")
    private val refund = AggregateType(context, "refund")

    private fun connectionReturningKind(kind: String?): Connection {
        val resultSet = mockk<ResultSet>(relaxed = true) {
            every { next() } returns (kind != null)
            if (kind != null) every { getString(1) } returns kind
        }
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns resultSet
        }
        return mockk {
            every { prepareStatement(any()) } returns statement
        }
    }

    private fun stream(type: AggregateType, id: String): EventStreamRecord = EventStreamRecord(
        ref = type.ref("t", id),
        version = 1,
        commandId = "cmd-$id",
        requestId = "req-$id",
        commandType = "Create",
        commitTime = 1_000L,
        events = listOf(EventRecord("Created", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    @Test
    fun `readTail refuses a partition whose counter row is missing`() {
        val emptyRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns false
        }
        val statement = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns emptyRows
        }
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } returns statement
        }
        val catalog = mockk<PostgresLogCatalog> {
            every { known(any()) } returns emptyList()
        }
        val reads = PostgresTailReads(
            dataSource = mockk(),
            dispatcher = mockk(),
            context = context,
            partitions = 2,
            tailBatch = 10,
            catalog = catalog,
            tables = tables,
            logRows = PostgresLogRows(context),
        )

        val failure = assertThrows<IllegalStateException> {
            reads.readTail(connection, partition = 1, last = 0L)
        }
        failure.message.assert().isEqualTo("The log of $context has no counter of partition 1.")
    }

    @Test
    fun `countersMissingRefusal classifies missing table, present table, non-table relation, and SQL error`() {
        val refusals = PostgresTypeRefusals(tables, mockk(relaxed = true))

        refusals.countersMissingRefusal(connectionReturningKind("r")).assert().isNull()

        val missing = refusals.countersMissingRefusal(connectionReturningKind(null))
        missing.assert().isNotNull()
        missing!!.message.assert()
            .contains(tables.partitionsBase)
            .contains(context)
            .contains("does not exist")

        val view = refusals.countersMissingRefusal(connectionReturningKind("v"))
        view.assert().isNotNull()
        view!!.message.assert()
            .contains(tables.partitionsBase)
            .contains("exists as a view, not a table")

        val failing = mockk<Connection> {
            every { prepareStatement(any()) } throws SQLException("catalog unreadable", "XX000")
        }
        refusals.countersMissingRefusal(failing).assert().isNull()
    }

    @Test
    fun `refusedAgain skips countersMissingRefusal when every pending type was already refused for its log table`() {
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(any(), any<AggregateType>()) } returns tables.aggregate(order.name)
        }
        val refusals = PostgresTypeRefusals(tables, catalog)
        val connection = connectionReturningKind(null)
        val group = listOf(Append.of(stream(order, "a")))
        val map = HashMap<AggregateType, IllegalStateException>()
        val rounds = PostgresTypeRefusals.Rounds()

        refusals.refusedAgain(
            connection,
            group,
            map,
            PSQLException("relation does not exist", PSQLState.UNDEFINED_TABLE),
            rounds,
        ).assert().isTrue()

        map.keys.assert().containsExactly(order)
        map.getValue(order).message.assert().contains("The log table ${tables.aggregate(order.name).base}")
    }

    @Test
    fun `refusedAgain refuses remaining pending types when counter table is missing`() {
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(any(), order) } returns tables.aggregate(order.name)
            every { tableOf(any(), refund) } returns tables.aggregate(refund.name)
        }
        val refusals = PostgresTypeRefusals(tables, catalog)
        val queried = ArrayList<String>()
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } answers {
                val stmt = mockk<PreparedStatement>(relaxed = true)
                var param = ""
                every { stmt.setString(1, any()) } answers {
                    param = secondArg()
                    queried += param
                }
                every { stmt.executeQuery() } answers {
                    val exists = param != tables.partitions
                    mockk<ResultSet>(relaxed = true) {
                        every { next() } returns exists
                        if (exists) every { getString(1) } returns "r"
                    }
                }
                stmt
            }
        }
        val group = listOf(Append.of(stream(order, "a")), Append.of(stream(refund, "b")))
        val map = HashMap<AggregateType, IllegalStateException>()
        val rounds = PostgresTypeRefusals.Rounds()

        refusals.refusedAgain(
            connection,
            group,
            map,
            PSQLException("relation does not exist", PSQLState.UNDEFINED_TABLE),
            rounds,
        ).assert().isTrue()

        map.keys.assert().containsExactlyInAnyOrder(order, refund)
        map.getValue(order).assert().isSameAs(map.getValue(refund))
        map.getValue(order).message.assert().contains(tables.partitionsBase)
        queried.assert().contains(tables.partitions)
    }

    @Test
    fun `createSchema under ddl none finds no surviving entry when neither the registry nor a log table exists`() {
        val emptyRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns false
        }
        val emptyStmt = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns emptyRows
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(match { it.startsWith("SELECT partition FROM") }) } returns emptyStmt
            every { prepareStatement(match { "pg_class" in it }) } returns emptyStmt
            every { prepareStatement(match { "to_regclass" in it }) } returns emptyStmt
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        val catalog = PostgresLogCatalog(dataSource, context, partitions = 1, ddl = Ddl.NONE, tables = tables)

        val failure = assertThrows<IllegalStateException> { catalog.createSchema() }
        failure.message.assert().contains("its schema was applied without them")
    }

    private fun intStatement(values: List<Int>): PreparedStatement {
        val iterator = values.iterator()
        var current = -1
        val rows = mockk<ResultSet>(relaxed = true) {
            every { next() } answers { iterator.hasNext().also { if (it) current = iterator.next() } }
            every { getInt(1) } answers { current }
        }
        return mockk(relaxed = true) { every { executeQuery() } returns rows }
    }

    private fun stringStatement(values: List<String>): PreparedStatement {
        val iterator = values.iterator()
        var current = ""
        val rows = mockk<ResultSet>(relaxed = true) {
            every { next() } answers { iterator.hasNext().also { if (it) current = iterator.next() } }
            every { getString(1) } answers { current }
        }
        return mockk(relaxed = true) { every { executeQuery() } returns rows }
    }

    @Test
    fun `createSchema at max partitions skips higher-partition log table lookup`() {
        val grantedRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns true
            every { getBoolean(1) } returns true
        }
        val grantStmt = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns grantedRows }
        val emptyStmt = stringStatement(emptyList())
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(match { it.startsWith("SELECT partition FROM") }) } returns
                intStatement((0 until Partitioner.SLOTS).toList())
            every {
                prepareStatement(match { ("wow_format" in it || "to_regclass" in it) && "has_column_privilege" !in it })
            } returns emptyStmt
            every { prepareStatement(match { "has_column_privilege" in it }) } returns grantStmt
            every { prepareStatement(match { "starts_with(c.relname" in it }) } throws
                AssertionError("must not scan log tables at Partitioner.SLOTS")
        }
        PostgresLogCatalog(
            mockk { every { this@mockk.connection } returns connection },
            context,
            partitions = Partitioner.SLOTS,
            ddl = Ddl.NONE,
            tables = tables,
        ).createSchema()
    }

    @Test
    fun `createSchema skips 42501 on higher-partition check with intact counters, refuses 42703 and rethrows non-42`() {
        val tableName = tables.aggregate(order.name).base
        fun catalogWith(sqlState: String, existingIds: List<Int>, partitions: Int): PostgresLogCatalog {
            val failingStmt = mockk<PreparedStatement>(relaxed = true) {
                every { executeQuery() } throws SQLException("boom", sqlState)
            }
            val grantedRows = mockk<ResultSet>(relaxed = true) {
                every { next() } returns true
                every { getBoolean(1) } returns true
            }
            val grantStmt = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns grantedRows }
            val emptyStmt = stringStatement(emptyList())
            val connection = mockk<Connection>(relaxed = true) {
                answersSession()
                every { autoCommit } returns true
                every { prepareStatement(match { it.startsWith("SELECT partition FROM") }) } returns
                    intStatement(existingIds)
                every {
                    prepareStatement(
                        match { ("wow_format" in it || "to_regclass" in it) && "has_column_privilege" !in it },
                    )
                } returns emptyStmt
                every { prepareStatement(match { "has_column_privilege" in it }) } returns grantStmt
                every { prepareStatement(match { "starts_with(c.relname" in it }) } returns
                    stringStatement(listOf(tableName))
                every { prepareStatement(match { tableName in it }) } returns failingStmt
            }
            return PostgresLogCatalog(
                mockk { every { this@mockk.connection } returns connection },
                context,
                partitions = partitions,
                ddl = Ddl.NONE,
                tables = tables,
            )
        }

        // Intact counters: 42501 warns and skips (per-type #8088), 42703 refuses, 57014 rethrows.
        val logger = LoggerFactory.getLogger(PostgresEventLog::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            catalogWith("42501", existingIds = listOf(0), partitions = 1).createSchema()
        } finally {
            logger.detachAppender(appender)
        }
        appender.list.filter { it.level == Level.WARN && tableName in it.formattedMessage }
            .single().formattedMessage.assert().contains(context, tableName, "SELECT")

        assertThrows<IllegalStateException> {
            catalogWith("42703", existingIds = listOf(0), partitions = 1).createSchema()
        }.message.assert().contains(context, tableName, "refusing to start with 1 partitions", "Restore a complete")
        assertThrows<SQLException> {
            catalogWith("57014", existingIds = listOf(0), partitions = 1).createSchema()
        }.sqlState.assert().isEqualTo("57014")

        // Missing counters: 42501 advises granting SELECT (not restore backup) and 57014 rethrows as-is.
        assertThrows<IllegalStateException> {
            catalogWith("42501", existingIds = listOf(0, 2), partitions = 4).createSchema()
        }.message.assert()
            .contains(context, tableName, "refusing to start with 4 partitions", "Grant the store's account SELECT")
            .doesNotContain("Restore a complete backup")
        assertThrows<SQLException> {
            catalogWith("57014", existingIds = listOf(0, 2), partitions = 4).createSchema()
        }.sqlState.assert().isEqualTo("57014")

        // Empty counters: 42501 advises granting SELECT rather than restoring a backup.
        assertThrows<IllegalStateException> {
            catalogWith("42501", existingIds = emptyList(), partitions = 1).createSchema()
        }.message.assert()
            .contains(
                context,
                tableName,
                "refusing to initialize counters at sequence 0",
                "Grant the store's account SELECT",
            )
            .doesNotContain("Restore a complete backup")
    }

    @Test
    fun `refusedAgain keeps missing log table refusal and refuses remaining types for missing counter table`() {
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(any(), order) } returns tables.aggregate(order.name)
            every { tableOf(any(), refund) } returns tables.aggregate(refund.name)
        }
        val refusals = PostgresTypeRefusals(tables, catalog)
        val orderLog = tables.aggregate(order.name).log
        val connection = mockk<Connection> {
            every { prepareStatement(any()) } answers {
                val stmt = mockk<PreparedStatement>(relaxed = true)
                var param = ""
                every { stmt.setString(1, any()) } answers { param = secondArg() }
                every { stmt.executeQuery() } answers {
                    // Only order's log table exists; refund's log table and the counters table are missing.
                    val exists = param == orderLog
                    mockk<ResultSet>(relaxed = true) {
                        every { next() } returns exists
                        if (exists) every { getString(1) } returns "r"
                    }
                }
                stmt
            }
        }
        val group = listOf(Append.of(stream(order, "a")), Append.of(stream(refund, "b")))
        val map = HashMap<AggregateType, IllegalStateException>()
        val rounds = PostgresTypeRefusals.Rounds()

        refusals.refusedAgain(
            connection,
            group,
            map,
            PSQLException("relation does not exist", PSQLState.UNDEFINED_TABLE),
            rounds,
        ).assert().isTrue()

        map.keys.assert().containsExactlyInAnyOrder(order, refund)
        map.getValue(refund).message.assert().contains("The log table ${tables.aggregate(refund.name).base}")
        map.getValue(order).message.assert().contains(tables.partitionsBase)
    }

    @Test
    fun `countersUngrantedRefusal classifies missing UPDATE, missing SELECT, missing both, present, and read failure`() {
        val refusals = PostgresTypeRefusals(tables, mockk(relaxed = true))

        fun connWith(hasUpdate: Boolean, hasSelect: Boolean): Connection {
            val rs = mockk<ResultSet>(relaxed = true) {
                every { next() } returns true
                every { getBoolean(1) } returns hasUpdate
                every { getBoolean(2) } returns hasSelect
            }
            val stmt = mockk<PreparedStatement>(relaxed = true) {
                every { executeQuery() } returns rs
            }
            return mockk { every { prepareStatement(any()) } returns stmt }
        }

        refusals.countersUngrantedRefusal(connWith(hasUpdate = true, hasSelect = true)).assert().isNull()
        refusals.countersUngrantedRefusal(connWith(hasUpdate = false, hasSelect = true))!!.message.assert()
            .contains("lacks UPDATE on the partition counters table ${tables.partitionsBase}")
        refusals.countersUngrantedRefusal(connWith(hasUpdate = true, hasSelect = false))!!.message.assert()
            .contains("lacks SELECT on the partition counters table ${tables.partitionsBase}")
        refusals.countersUngrantedRefusal(connWith(hasUpdate = false, hasSelect = false))!!.message.assert()
            .contains("lacks UPDATE and SELECT on the partition counters table ${tables.partitionsBase}")

        val noTable = mockk<Connection> {
            every { prepareStatement(any()) } returns mockk(relaxed = true) {
                every { executeQuery() } returns mockk(relaxed = true) { every { next() } returns false }
            }
        }
        refusals.countersUngrantedRefusal(noTable).assert().isNull()

        val failing = mockk<Connection> {
            every { prepareStatement(any()) } throws SQLException("catalog unreadable", "XX000")
        }
        refusals.countersUngrantedRefusal(failing).assert().isNull()
    }
}
