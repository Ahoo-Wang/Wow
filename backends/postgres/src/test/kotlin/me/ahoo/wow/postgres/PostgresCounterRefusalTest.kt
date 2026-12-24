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
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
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
    fun `createSchema under ddl none skips surviving-entry scan when registry table does not exist`() {
        val countRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns true
            every { getInt(1) } returns 0
        }
        val countStmt = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns countRows
        }
        val noRegistryRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns false
        }
        val registryCheckStmt = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns noRegistryRows
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { prepareStatement(match { it.startsWith("SELECT count(*)") }) } returns countStmt
            every { prepareStatement(match { "pg_class" in it }) } returns registryCheckStmt
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        val catalog = PostgresLogCatalog(dataSource, context, partitions = 1, ddl = Ddl.NONE, tables = tables)

        val failure = assertThrows<IllegalStateException> { catalog.createSchema() }
        failure.message.assert().contains("its schema was applied without them")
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
