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
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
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
import java.sql.Array as SqlArray

/**
 * After a definite abort across partitions lets an earlier partition commit, neither the `42P01` re-check nor an
 * arrays bind failure (`22023`) in the retry round may answer a committed stream [AppendOutcome.Unwritable] or
 * [AppendOutcome.Rejected] (#8202).
 */
class PostgresPostCommitRefusalTest {
    private val context = "shop"
    private val tables = PostgresEventLogTables(context)
    private val logRows = PostgresLogRows(context)
    private val refund = AggregateType(context, "refund")
    private val order = AggregateType(context, "order")
    private val refundTable = tables.aggregate(refund.name)
    private val orderTable = tables.aggregate(order.name)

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

    private fun committedResultSet(count: Int): ResultSet {
        var row = 0
        return mockk(relaxed = true) {
            every { next() } answers { ++row <= count }
            every { getInt("version") } returns 1
            every { getLong("sequence") } answers { row.toLong() }
            every { wasNull() } returns false
        }
    }

    private fun fail(state: PSQLState, message: String): Nothing = throw PSQLException(message, state)

    @Test
    fun `a type dropped under validate after an earlier partition committed it leaves the chunk Unknown`() {
        var calls = 0
        var refundEnsures = 0
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(any()) } answers {
                mockk<PreparedStatement>(relaxed = true) {
                    answering {
                        when (++calls) {
                            1 -> fail(PSQLState.DATA_ERROR, "nul byte")
                            2 -> committedResultSet(1)
                            3 -> fail(PSQLState.UNDEFINED_TABLE, "relation does not exist")
                            else -> error("unexpected statement #$calls")
                        }
                    }
                }
            }
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(connection, refund) } answers {
                if (++refundEnsures <= 4) {
                    refundTable
                } else {
                    throw IllegalStateException("${refundTable.base} does not exist, and the store only validates its schema.")
                }
            }
            every { tableOf(connection, order) } returns orderTable
        }
        val typeRefusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, mockk(relaxed = true), catalog, typeRefusals)
        val groupAppender = PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, typeRefusals)

        val streams = listOf(
            Append.of(stream(refund, "r0")),
            Append.of(stream(refund, "r1")),
        )
        val outcomes = groupAppender.appendAll(listOf(0, 1), streams, marks = null, deadline = PostgresAppendDeadline(PostgresEventLogOptions.DEFAULT_APPEND_TIMEOUT.inWholeMilliseconds))

        calls.assert().isEqualTo(3)
        refundEnsures.assert().isEqualTo(5)
        outcomes.assert().hasSize(2)
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
    }

    @Test
    fun `ensureRecord wrapping 42501 is refused up front when grants are checked, and thrown when grants are off`() {
        val connection = mockk<Connection>()
        val registryDenied = IllegalStateException(
            "The log table ${orderTable.base} has no record in wow_log_aggregate.",
            SQLException("permission denied for table wow_log_aggregate", PostgresLogAccess.INSUFFICIENT_PRIVILEGE),
        )
        val catalog = mockk<PostgresLogCatalog> {
            every { tableOf(connection, order) } throws registryDenied
        }
        val typeRefusals = PostgresTypeRefusals(tables, catalog)

        typeRefusals.refusalOf(connection, order, grants = true).assert().isSameAs(registryDenied)
        assertThrows<IllegalStateException> {
            typeRefusals.refusalOf(connection, order, grants = false)
        }.assert().isSameAs(registryDenied)
    }

    @Test
    fun `an arrays bind failure in the retry round after an earlier partition committed answers Unknown, not Rejected`() {
        var calls = 0
        var orderEnsures = 0
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { createArrayOf(any(), any()) } returns mockk<SqlArray>(relaxed = true)
            every { prepareStatement(any()) } answers {
                mockk<PreparedStatement>(relaxed = true) {
                    answering {
                        when (++calls) {
                            // Round 1 cross-partition arrays statement: definite abort -> appendByPartition.
                            1 -> fail(PSQLState.DATA_ERROR, "nul byte")
                            // Partition 0 (refund only): commits r0.
                            2 -> committedResultSet(1)
                            // Partition 1 (refund + order): order's table dropped -> 42P01 (AfterCommits(ranTypes={refund})).
                            3 -> fail(PSQLState.UNDEFINED_TABLE, "relation does not exist")
                            // Round 2 cross-partition arrays statement (refund across partitions 0 & 1): 22023 bind failure.
                            4 -> fail(PSQLState.INVALID_PARAMETER_VALUE, "No value specified for a parameter.")
                            else -> error("unexpected statement #$calls")
                        }
                    }
                }
            }
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(connection, refund) } returns refundTable
            every { tableOf(connection, order) } answers {
                if (++orderEnsures <= 3) {
                    orderTable
                } else {
                    throw IllegalStateException("${orderTable.base} does not exist, and the store only validates its schema.")
                }
            }
        }
        val typeRefusals = PostgresTypeRefusals(tables, catalog)
        val single = PostgresLogAppender(dataSource, logRows, mockk(relaxed = true), catalog, typeRefusals)
        val groupAppender = PostgresLogGroupAppender(
            single,
            dataSource,
            tables,
            logRows,
            catalog,
            typeRefusals,
            arraysAbove = 0,
        )

        val streams = listOf(
            Append.of(stream(refund, "r0")),
            Append.of(stream(refund, "r1")),
            Append.of(stream(order, "o1")),
        )
        val outcomes = groupAppender.appendAll(listOf(0, 1, 1), streams, marks = null, deadline = PostgresAppendDeadline(PostgresEventLogOptions.DEFAULT_APPEND_TIMEOUT.inWholeMilliseconds))

        calls.assert().isEqualTo(4)
        orderEnsures.assert().isEqualTo(4)
        groupAppender.bindFailures.assert().isEqualTo(1L)
        outcomes[0].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        // order never ran in partition 0, so its missing table under validate stays Unwritable.
        outcomes[2].assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
    }
}
