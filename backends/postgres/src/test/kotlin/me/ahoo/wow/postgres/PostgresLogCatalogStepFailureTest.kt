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
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

/** Verifies [PostgresLogCatalog] emits [NodeStepFailed.Step.LOG_CATALOG] when SELECT on a log table is denied. */
class PostgresLogCatalogStepFailureTest {
    @Test
    fun `highestEntry 42501 skip during createSchema emits LOG_CATALOG via StoreConfig observer`() {
        val context = "shop"
        val tables = PostgresEventLogTables(context)
        val deniedTable = tables.aggregate("order").base
        val seen = mutableListOf<NodeStepFailed>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed) seen += event
            }
        }
        val dataSource = deniedLogDataSource(tables, deniedTable)
        val store = PostgresStore(
            StoreConfig.of("main", "postgres", ddl = Ddl.NONE, development = true, observer = observer),
            dataSource,
        )
        store.log(context, 2)
        store.createSchemas()

        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.LOG_CATALOG, deniedTable, SQLException::class.java.name),
        )
    }

    private fun deniedLogDataSource(tables: PostgresEventLogTables, deniedTable: String): DataSource {
        val versionRs = mockk<ResultSet>(relaxed = true) {
            every { next() } returnsMany listOf(true, false)
            every { getString(1) } returns "16.2"
        }
        val plainStatement = mockk<Statement>(relaxed = true) {
            answersSession()
            every { executeQuery(PostgresServerVersion.VERSION_QUERY) } returns versionRs
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
            every { isWrapperFor(any()) } returns false
            every { createStatement() } returns plainStatement
            every { prepareStatement(match { it.startsWith("SELECT partition FROM ${tables.partitions}") }) } answers {
                var idx = 0
                val ids = listOf(0, 1)
                val rows = mockk<ResultSet>(relaxed = true) {
                    every { next() } answers { idx < ids.size }
                    every { getInt(1) } answers { ids[idx++] }
                }
                mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            }
            every { prepareStatement(match { it.startsWith("SELECT c.relname FROM pg_class") }) } answers {
                val rows = mockk<ResultSet>(relaxed = true) {
                    every { next() } returnsMany listOf(true, false)
                    every { getString(1) } returns deniedTable
                }
                mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            }
            every { prepareStatement("SELECT to_regclass(?) IS NOT NULL") } answers {
                val rows = mockk<ResultSet>(relaxed = true) {
                    every { next() } returnsMany listOf(true, false)
                    every { getBoolean(1) } returns false
                }
                mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            }
            every { prepareStatement(match { it.startsWith("SELECT partition, sequence FROM") }) } answers {
                mockk<PreparedStatement>(relaxed = true) {
                    every { executeQuery() } throws
                        SQLException("permission denied for secret_schema.$deniedTable", "42501")
                }
            }
            every { prepareStatement(match { it.startsWith("SELECT has_column_privilege") }) } answers {
                val rows = mockk<ResultSet>(relaxed = true) {
                    every { next() } returnsMany listOf(true, false)
                    every { getBoolean(1) } returns true
                }
                mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            }
            every { prepareStatement(match { it.startsWith("SELECT structure, version FROM") }) } answers {
                val rows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
                mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            }
        }
        return mockk<DataSource> { every { this@mockk.connection } returns connection }
    }
}
