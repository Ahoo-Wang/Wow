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
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource
import java.sql.Array as SqlArray

/**
 * Whether an append that sent more than one statement, or failed after its insert answered, may still be answered as
 * surely not written (#10880): never once an insert committed, always when what it sent ran nothing, and a group's later
 * chunks go on unless the store itself is out of reach. [PostgresUnsentAppendTest] holds the appends of one statement.
 */
class PostgresSentAppendTest {
    private val context = "shop"
    private val tables = PostgresEventLogTables(context)
    private val order = AggregateType(context, "order")
    private val refund = AggregateType(context, "refund")

    private val lost = PSQLException("This connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST)
    private val cancelled = PSQLException("canceling statement due to user request", PSQLState.QUERY_CANCELED)

    /** The inserts that ran, in order. */
    private val ran = ArrayList<String>()

    private fun stream(type: AggregateType, id: String): Append = Append.of(
        EventStreamRecord(
            ref = type.ref("t", id),
            version = 1,
            commandId = "cmd-$id",
            requestId = "req-$id",
            commandType = "Create",
            commitTime = 1_000L,
            events = listOf(EventRecord("Created", 1, "{}")),
            scope = Scope.NONE,
        ),
    )

    private fun committed(count: Int): ResultSet {
        var row = 0
        return mockk(relaxed = true) {
            every { next() } answers { ++row <= count }
            every { getInt("version") } returns 0
            every { getLong(any<String>()) } answers { row.toLong() }
            every { getLong(any<Int>()) } answers { row.toLong() }
            every { wasNull() } returns false
        }
    }

    /**
     * The appenders on a connection borrowed in `REPEATABLE READ`, so that giving it back sends a statement: [preparing]
     * and [running] are told how many inserts were prepared before, and may fail; [restoring] fails the giving back, and
     * [ensuring] the making sure of a type's table.
     */
    private inner class Database(
        val preparing: (Int) -> Unit = {},
        val running: (Int) -> Unit = {},
        val restoring: SQLException? = null,
        val ensuring: (AggregateType) -> Unit = {},
    ) {
        private var prepared = 0
        var lent = 0
            private set

        private val connection: Connection = mockk(relaxed = true) {
            every { autoCommit } returns true
            answersSession(isolation = "repeatable read")
            restoring?.let {
                every { transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ } throws it
            }
            var rows = 1
            every { createArrayOf(any(), any()) } answers {
                rows = secondArg<Array<out Any?>>().size
                mockk<SqlArray>(relaxed = true)
            }
            every { prepareStatement(any()) } answers {
                val at = prepared++
                preparing(at)
                val sql = firstArg<String>()
                val streams = if ("unnest(" in sql) null else ROW.findAll(sql).count().coerceAtLeast(1)
                mockk<PreparedStatement>(relaxed = true) {
                    answering {
                        ran += sql
                        running(at)
                        committed(streams ?: rows)
                    }
                }
            }
        }

        private val dataSource = mockk<DataSource> {
            every { this@mockk.connection } answers {
                lent++
                this@Database.connection
            }
        }

        private val catalog = mockk<PostgresLogCatalog>(relaxed = true) {
            every { tableOf(any<Connection>(), any<AggregateType>()) } answers {
                val type = secondArg<AggregateType>()
                ensuring(type)
                this@PostgresSentAppendTest.tables.aggregate(type.name)
            }
        }

        private val logRows = PostgresLogRows(context)
        private val typeRefusals = PostgresTypeRefusals(tables, catalog)
        private val single = PostgresLogAppender(dataSource, logRows, mockk(relaxed = true), catalog, typeRefusals)
        private val group = PostgresLogGroupAppender(single, dataSource, tables, logRows, catalog, typeRefusals)

        fun append(append: Append): AppendOutcome = single.append(0, append.stream, null, null, unreachedDeadline())

        fun appendAll(streams: List<Append>): List<AppendOutcome> =
            group.appendAll(IntArray(streams.size), streams, null, unreachedDeadline())
    }

    /** What [database] answers for a stream alone, and for the two of a group. */
    private fun outcomes(database: () -> Database): List<AppendOutcome> =
        database().append(stream(order, "a")).let(::listOf) +
            database().appendAll(listOf(stream(order, "b"), stream(order, "c")))

    @Test
    fun `an insert that answered stands, so a cancel as the connection is given back leaves its streams unknown`() {
        val outcomes = outcomes { Database(restoring = cancelled) }
        ran.assert().hasSize(2)
        outcomes.assert().hasSize(3)
        // Not unwritable, for which the command would be compensated while its events stand.
        outcomes.forEach { (it as AppendOutcome.Unknown).cause.assert().isSameAs(cancelled) }
    }

    @Test
    fun `an insert that found no table ran nothing, so a store lost before it is sent again was not written to`() {
        var gone = false
        outcomes {
            gone = false
            Database(
                running = {
                    gone = true
                    throw PSQLException("relation does not exist", PSQLState.UNDEFINED_TABLE)
                },
                ensuring = { if (gone) throw lost },
            )
        }.forEach { outcome ->
            (outcome as AppendOutcome.Unwritable).cause.assert().isInstanceOf(StorageUnavailableException::class.java)
                .hasCause(lost)
        }
    }

    @Test
    fun `an insert sent again after it found no table may be written, so a store lost as it runs leaves it unknown`() {
        outcomes {
            Database(
                running = { at ->
                    throw if (at == 0) PSQLException("relation does not exist", PSQLState.UNDEFINED_TABLE) else lost
                },
            )
        }.forEach { (it as AppendOutcome.Unknown).cause.assert().isSameAs(lost) }
    }

    @Test
    fun `a group's stream appended again alone whose own insert was never sent is unwritable, the one before committed`() {
        val refused = PSQLException("nul byte", PSQLState.DATA_ERROR)
        val outcomes = Database(
            // The group's insert is a definite abort; then the first stream's is sent, the second's is not.
            preparing = { at -> if (at == 2) throw lost },
            running = { at -> if (at == 0) throw refused },
        ).appendAll(listOf(stream(order, "a"), stream(order, "b"), stream(order, "c")))
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (outcomes[1] as AppendOutcome.Unwritable).cause.assert().isInstanceOf(StorageUnavailableException::class.java)
            .hasCause(lost)
        outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a chunk its type fails before it is sent leaves the chunks after it to go on, and a store out of reach none`() {
        val streams = (1..PostgresLogGroupAppender.MAX_GROUP).map { stream(refund, "r-$it") } + stream(order, "o-1")
        // A trigger of the registry that refuses one type, say: no refusal the store can name as the type's.
        val refused = SQLException("The registry is refused.", "P0001")
        val failing = Database(ensuring = { if (it == refund) throw refused })
        val outcomes = failing.appendAll(streams)
        outcomes.dropLast(1).forEach { (it as AppendOutcome.Unwritable).cause.assert().isSameAs(refused) }
        outcomes.last().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        failing.lent.assert().isEqualTo(2)

        val outOfReach = Database(ensuring = { throw lost })
        outOfReach.appendAll(streams).forEach {
            (it as AppendOutcome.Unwritable).cause.assert().isInstanceOf(StorageUnavailableException::class.java)
        }
        outOfReach.lent.assert().describedAs("the later chunk would wait for the store again").isEqualTo(1)
    }

    private companion object {
        /** A stream's row in a group's `VALUES` insert. */
        val ROW = Regex("""\(\d+, \d+,""")
    }
}
