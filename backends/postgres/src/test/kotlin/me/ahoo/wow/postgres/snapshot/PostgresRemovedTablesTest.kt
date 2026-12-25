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

package me.ahoo.wow.postgres.snapshot

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource

/** What a query that missed its snapshot table asks of the table's record, apart from a database. */
class PostgresRemovedTablesTest {
    private fun removed(dataSource: DataSource, ddl: Ddl) =
        PostgresRemovedTables(dataSource, "sales", ddl, "main") { _, _ -> error("A query makes sure of no table.") }

    /** A DataSource whose statements fail with [failure], or whose connections do when [lending]. */
    private fun failing(failure: SQLException, lending: Boolean): DataSource = mockk {
        every { connection } answers {
            if (lending) throw failure
            mockk(relaxed = true) {
                every { autoCommit } returns true
                every { prepareStatement(any<String>()) } throws failure
                every { createStatement() } throws failure
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a database that is down should fail the query as unavailable, never as a table not removed`(ddl: Ddl) {
        val down = SQLException("The database is down.", "08006")
        listOf(true, false).forEach { lending ->
            assertThrownBy<StorageUnavailableException> { removed(failing(down, lending), ddl).missed("order") }
        }
    }

    @Test
    fun `a record the account may not read should fail the query with the database's refusal`() {
        val denied = SQLException("permission denied for table wow_snapshot_table", "42501")
        val failure = assertThrows<SQLException> { removed(failing(denied, lending = false), Ddl.NONE).missed("order") }
        failure.sqlState.assert().isEqualTo("42501")
    }

    /** A DataSource that finds every relation, its registry recorded in the format [version]; it holds no record. */
    private fun recorded(version: Int): DataSource = mockk {
        every { connection } returns mockk(relaxed = true) {
            every { autoCommit } returns true
            answersSession()
            every { prepareStatement(any<String>()) } answers {
                val sql = firstArg<String>()
                val rows = mockk<ResultSet>(relaxed = true) {
                    every { next() } returnsMany listOf(
                        PostgresFormat.TABLE in sql || "to_regclass" in sql || "pg_class" in sql,
                        false,
                    )
                    every { getInt(1) } returns version
                    every { getString(1) } returns "r"
                    every { getBoolean(1) } returns true
                }
                mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns rows }
            }
        }
    }

    @Test
    fun `under none a registry of a later format should be refused before a record is read from it`() {
        removed(recorded(PostgresSnapshotTables.FORMAT), Ddl.NONE).missed("order").assert().isFalse()
        assertThrownBy<IllegalStateException> {
            removed(recorded(PostgresSnapshotTables.FORMAT + 1), Ddl.NONE).missed("order")
        }.message().contains(PostgresSnapshotTables.TABLES, "this version")
    }
}
