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
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The partition count a log was created with, as PostgreSQL holds it in its counters
 * ([PostgresLogCatalog.persistedPartitions]). The connection answers the look for the counter table and the read of it
 * alone, so any other statement, one that writes among them, fails a test.
 */
class PostgresPersistedPartitionsTest {
    private val tables = PostgresEventLogTables(CONTEXT)
    private var tableExists = true
    private var counters: List<Int> = emptyList()
    private var failure: SQLException? = null

    private val connection: Connection = mockk {
        every { autoCommit } returns true
        every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
        every { isWrapperFor(any()) } returns false
        every { close() } returns Unit
        every { prepareStatement("SELECT to_regclass(?) IS NOT NULL") } answers {
            statement { rows -> every { rows.getBoolean(1) } returns tableExists }
        }
        every { prepareStatement("SELECT partition FROM ${tables.partitions} ORDER BY partition") } answers {
            failure?.let { throw it }
            val left = counters.sorted().iterator()
            var current = 0
            statement { rows ->
                every { rows.next() } answers { left.hasNext().also { if (it) current = left.next() } }
                every { rows.getInt(1) } answers { current }
            }
        }
    }
    private val dataSource: DataSource = mockk {
        every { this@mockk.connection } returns this@PostgresPersistedPartitionsTest.connection
    }

    private fun statement(answers: (ResultSet) -> Unit): PreparedStatement {
        val rows = mockk<ResultSet>(relaxed = true) { every { next() } returnsMany listOf(true, false) }
        answers(rows)
        return mockk(relaxed = true) { every { executeQuery() } returns rows }
    }

    private fun persisted(): Int? = PostgresLogCatalog.persistedPartitions(dataSource, tables)

    @Test
    fun `the counters should tell the count, and the connection be given back`() {
        for (count in listOf(1, 2, 16, 64, Partitioner.SLOTS)) {
            counters = (0 until count).toList()
            persisted().assert().isEqualTo(count)
        }
        PostgresHeldLogs(dataSource).partitionsOf(CONTEXT).assert().isEqualTo(Partitioner.SLOTS)
        verify(exactly = 6) { connection.close() }
        // One of them missing is told by the start's own check, of the count they were created as.
        counters = listOf(0, 1, 3)
        persisted().assert().isEqualTo(4)
    }

    @Test
    fun `without a counter table, or without a counter in it, there should be none`() {
        persisted().assert().isNull()
        tableExists = false
        counters = listOf(0, 1)
        persisted().assert().isNull()
        verify(exactly = 1) { connection.prepareStatement(match { it.startsWith("SELECT partition FROM") }) }
    }

    @Test
    fun `counters of no valid count or of no partition should tell none, for the start to refuse`() {
        listOf(listOf(0, 1, 2), listOf(-1, 0), listOf(0, Partitioner.SLOTS)).forEach { ids ->
            counters = ids
            persisted().assert().describedAs("$ids").isNull()
        }
    }

    @Test
    fun `a table gone since or one the account may not read should tell none, for the start to refuse`() {
        listOf("42P01", "42501").forEach { state ->
            failure = SQLException("refused", state)
            persisted().assert().describedAs(state).isNull()
        }
    }

    @Test
    fun `any other failure should be thrown as it is, never taken for a new log`() {
        listOf("08006", "57014", "42703", null).forEach { state ->
            val thrown = SQLException("boom", state)
            failure = thrown
            runCatching { persisted() }.exceptionOrNull().assert().isSameAs(thrown)
            runCatching { PostgresEventLog(dataSource, CONTEXT) }.exceptionOrNull().assert().isSameAs(thrown)
        }
    }

    @Test
    fun `a log given no count should take the persisted one, else the default, and one given a count ask nothing`() {
        PostgresEventLog(dataSource, CONTEXT).partitions.assert().isEqualTo(64)
        counters = (0 until 16).toList()
        PostgresEventLog(dataSource, CONTEXT, partitions = null).partitions.assert().isEqualTo(16)

        // Neither asks PostgreSQL anything: this data source answers nothing.
        PostgresEventLog(mockk(), CONTEXT, 32).partitions.assert().isEqualTo(32)
        assertThrownBy<IllegalArgumentException> { PostgresEventLog(mockk(), CONTEXT, 3) }
            .message().contains("A log has 3 partitions")
    }

    private companion object {
        const val CONTEXT = "shop"
    }
}
