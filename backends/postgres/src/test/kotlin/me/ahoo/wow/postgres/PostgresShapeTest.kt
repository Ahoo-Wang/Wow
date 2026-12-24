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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Savepoint
import java.sql.Statement
import java.util.concurrent.atomic.AtomicBoolean

/** Normalization and formatting of PostgreSQL column defaults in [PostgresShape]. */
class PostgresShapeTest {
    @Test
    fun `column formatting includes collation, not null, and default when present`() {
        PostgresShape.Column("bigint", "", notNull = true, default = "0").toString()
            .assert().isEqualTo("bigint NOT NULL DEFAULT 0")
        PostgresShape.Column("text", "C", notNull = true, default = "'unknown'::text").toString()
            .assert().isEqualTo("text COLLATE \"C\" NOT NULL DEFAULT 'unknown'::text")
        PostgresShape.Column("integer", "", notNull = false, default = null).toString()
            .assert().isEqualTo("integer")
    }

    @Test
    fun `literal NULL defaults normalize to none, and non-null expressions stay`() {
        listOf(
            null,
            "",
            "   ",
            "NULL",
            "null",
            "NULL::text",
            "NULL::bigint",
            "NULL::integer[]",
            "NULL::character varying(32)",
            "NULL::timestamp with time zone",
            "NULL::\"custom_type\"",
        ).forEach { expr ->
            PostgresShape.normalizeDefault(expr).assert().describedAs("$expr").isNull()
        }
        listOf("0", "false", "'unknown'::text", "'{}'::jsonb", "now()", "NULL::integer + 1").forEach { expr ->
            PostgresShape.normalizeDefault(expr).assert().describedAs(expr).isEqualTo(expr)
        }
        PostgresShape.normalizeDefault("'0'::bigint").assert().isEqualTo("0")
        PostgresShape.normalizeDefault("0::bigint").assert().isEqualTo("0")
        PostgresShape.normalizeDefault("'-1'::integer").assert().isEqualTo("-1")
        PostgresShape.normalizeDefault("'1'::smallint").assert().isEqualTo("1")
        PostgresShape.normalizeDefault("'false'::boolean").assert().isEqualTo("false")
        PostgresShape.normalizeDefault("'TRUE'::boolean").assert().isEqualTo("true")
        PostgresShape.normalizeDefault("'0'::text").assert().isEqualTo("'0'::text")
    }

    @Test
    fun `nextval sequence defaults drop their schema qualifier while keeping the sequence name`() {
        val unqualified = "nextval('wow_migrate_imported_key_sequence_seq'::regclass)"
        PostgresShape.normalizeDefault(unqualified).assert().isEqualTo(unqualified)
        PostgresShape.normalizeDefault("nextval('public.wow_migrate_imported_key_sequence_seq'::regclass)")
            .assert().isEqualTo(unqualified)
        PostgresShape.normalizeDefault("nextval('pg_temp_3.wow_migrate_imported_key_sequence_seq'::regclass)")
            .assert().isEqualTo(unqualified)
        PostgresShape.normalizeDefault("nextval('\"my_schema\".\"my_seq\"'::regclass)")
            .assert().isEqualTo("nextval('\"my_seq\"'::regclass)")
    }

    @Test
    fun `localSearchPath places pg_temp first and preserves remaining schemas`() {
        PostgresShape.localSearchPath(null).assert().isEqualTo("pg_temp")
        PostgresShape.localSearchPath("").assert().isEqualTo("pg_temp")
        val userDefault = "\"\$user\", public"
        val userExpected = "pg_temp, \"\$user\", public"
        PostgresShape.localSearchPath(userDefault).assert().isEqualTo(userExpected)
        PostgresShape.localSearchPath("public, pg_temp").assert().isEqualTo("pg_temp, public")
        PostgresShape.localSearchPath("app, public, pg_temp").assert().isEqualTo("pg_temp, app, public")
        PostgresShape.localSearchPath(""""my,schema", "pg_temp", public""")
            .assert().isEqualTo("""pg_temp, "my,schema", public""")
        PostgresShape.localSearchPath("pg_temp_3, public").assert().isEqualTo("pg_temp, public")
        PostgresShape.localSearchPath("pg_temp").assert().isEqualTo("pg_temp")
        PostgresShape.localSearchPath(""""my""schema", , public, """)
            .assert().isEqualTo("""pg_temp, "my""schema", public""")
        PostgresShape.localSearchPath(""""quoted_at_end"""")
            .assert().isEqualTo("""pg_temp, "quoted_at_end"""")
    }

    @Test
    fun `differences puts pg_temp first in search_path and matches quoted and unquoted additive table names`() {
        val executed = mutableListOf<String>()
        val emptyRows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val searchPathRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returnsMany listOf(true, false)
            every { getString(1) } returns "public, pg_temp"
        }
        val statement = mockk<Statement>(relaxed = true) {
            every { executeQuery("SELECT current_setting('search_path')") } returns searchPathRows
            every { execute(any<String>()) } answers {
                executed += firstArg<String>()
                true
            }
        }
        val setPathValues = mutableListOf<String>()
        val setPathStatement = mockk<PreparedStatement>(relaxed = true) {
            every { setString(1, any()) } answers {
                setPathValues += secondArg<String>()
            }
            every { executeQuery() } returns emptyRows
        }
        val prepared = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns emptyRows
        }
        val connection = mockk<Connection>(relaxed = true) {
            every { autoCommit } returns true
            every { createStatement() } returns statement
            every { prepareStatement("SELECT set_config('search_path', ?, true)") } returns setPathStatement
            every { prepareStatement(match { it != "SELECT set_config('search_path', ?, true)" }) } returns prepared
        }

        val ddl = listOf(
            """CREATE TABLE IF NOT EXISTS "wow_x" (id text NOT NULL)""",
            """ALTER TABLE wow_x ADD COLUMN IF NOT EXISTS extra text""",
            """CREATE TABLE IF NOT EXISTS wow_y (id text NOT NULL)""",
            """ALTER TABLE "wow_y" ADD COLUMN IF NOT EXISTS note text""",
            """CREATE UNLOGGED TABLE IF NOT EXISTS wow_u (id text NOT NULL)""",
            """ALTER TABLE other_table ADD COLUMN IF NOT EXISTS ignored text""",
        )
        PostgresShape.differences(connection, ddl)

        setPathValues.assert().containsExactly("pg_temp, public")
        executed.assert().containsExactly(
            """CREATE TEMP TABLE "wow_x" (id text NOT NULL)""",
            """ALTER TABLE wow_x ADD COLUMN IF NOT EXISTS extra text""",
            """CREATE TEMP TABLE wow_y (id text NOT NULL)""",
            """ALTER TABLE "wow_y" ADD COLUMN IF NOT EXISTS note text""",
            """CREATE TEMP TABLE wow_u (id text NOT NULL)""",
        )

        // When current_setting('search_path') returns no rows, localSearchPath still installs pg_temp.
        every { statement.executeQuery("SELECT current_setting('search_path')") } returns emptyRows
        setPathValues.clear()
        PostgresShape.differences(connection, listOf("""CREATE TABLE IF NOT EXISTS wow_z (id text NOT NULL)"""))
        setPathValues.assert().containsExactly("pg_temp")
    }

    @Test
    fun `differences preserves primary TEMPORARY-privilege exception and restores autoCommit when rollback throws`() {
        val denied = SQLException("permission denied for database", "42501")
        val rollbackErr = SQLException("connection closed during rollback", "08003")
        val autoCommitRestored = AtomicBoolean(false)
        val connection = referenceConnection(
            autoCommit = true,
            createTempTableFailure = denied,
            rollbackFailure = rollbackErr,
            onAutoCommitTrue = { autoCommitRestored.set(true) },
        )

        val thrown = assertThrows<IllegalStateException> {
            PostgresShape.differences(connection, SIMPLE_DDL)
        }

        thrown.cause.assert().isSameAs(denied)
        thrown.suppressed.toList().assert().containsExactly(rollbackErr)
        autoCommitRestored.get().assert().isTrue()
        verify(exactly = 1) { connection.rollback() }
    }

    @Test
    fun `differences attaches both rollback and autoCommit restore failures to primary exception`() {
        val primary = SQLException("statement failed", "08006")
        val rollbackErr = SQLException("rollback failed", "08003")
        val autoCommitErr = SQLException("reset autoCommit failed", "08003")
        val connection = referenceConnection(
            autoCommit = true,
            createTempTableFailure = primary,
            rollbackFailure = rollbackErr,
            autoCommitFailure = autoCommitErr,
        )

        val thrown = assertThrows<SQLException> {
            PostgresShape.differences(connection, SIMPLE_DDL)
        }

        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(rollbackErr, autoCommitErr)
    }

    @Test
    fun `differences preserves non-Exception Throwable and restores autoCommit when rollback throws`() {
        val primary = LinkageError("simulated error")
        val rollbackErr = SQLException("rollback failed", "08003")
        val autoCommitRestored = AtomicBoolean(false)
        val connection = referenceConnection(
            autoCommit = true,
            createTempTableFailure = primary,
            rollbackFailure = rollbackErr,
            onAutoCommitTrue = { autoCommitRestored.set(true) },
        )

        val thrown = assertThrows<LinkageError> {
            PostgresShape.differences(connection, SIMPLE_DDL)
        }

        (thrown as Throwable).assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(rollbackErr)
        autoCommitRestored.get().assert().isTrue()
    }

    @Test
    fun `differences propagates cleanup failures on normal completion while still restoring autoCommit`() {
        val rollbackErr = SQLException("rollback failed", "08003")
        val autoCommitRestored = AtomicBoolean(false)
        val rollbackOnlyConnection = referenceConnection(
            autoCommit = true,
            rollbackFailure = rollbackErr,
            onAutoCommitTrue = { autoCommitRestored.set(true) },
        )

        val rollbackThrown = assertThrows<SQLException> {
            PostgresShape.differences(rollbackOnlyConnection, SIMPLE_DDL)
        }
        (rollbackThrown as Throwable).assert().isSameAs(rollbackErr)
        rollbackThrown.suppressed.assert().isEmpty()
        autoCommitRestored.get().assert().isTrue()

        val rollbackBothErr = SQLException("rollback failed", "08003")
        val autoCommitErr = SQLException("reset autoCommit failed", "08003")
        val bothFailConnection = referenceConnection(
            autoCommit = true,
            rollbackFailure = rollbackBothErr,
            autoCommitFailure = autoCommitErr,
        )
        val bothThrown = assertThrows<SQLException> {
            PostgresShape.differences(bothFailConnection, SIMPLE_DDL)
        }
        (bothThrown as Throwable).assert().isSameAs(rollbackBothErr)
        bothThrown.suppressed.toList().assert().containsExactly(autoCommitErr)

        val restoreOnlyErr = SQLException("reset autoCommit failed", "08003")
        val restoreOnlyConnection = referenceConnection(
            autoCommit = true,
            autoCommitFailure = restoreOnlyErr,
        )
        val restoreThrown = assertThrows<SQLException> {
            PostgresShape.differences(restoreOnlyConnection, SIMPLE_DDL)
        }
        (restoreThrown as Throwable).assert().isSameAs(restoreOnlyErr)
    }

    @Test
    fun `differences suppresses savepoint rollback failure when caller already holds a transaction`() {
        val savepoint = mockk<Savepoint>()
        val primary = SQLException("permission denied for database", "42501")
        val rollbackErr = SQLException("savepoint rollback failed", "08003")
        val failedConnection = referenceConnection(
            autoCommit = false,
            savepoint = savepoint,
            createTempTableFailure = primary,
            rollbackSavepointFailure = rollbackErr,
        )

        val thrown = assertThrows<IllegalStateException> {
            PostgresShape.differences(failedConnection, SIMPLE_DDL)
        }
        thrown.cause.assert().isSameAs(primary)
        thrown.suppressed.toList().assert().containsExactly(rollbackErr)
        verify(exactly = 1) { failedConnection.rollback(savepoint) }
        verify(exactly = 0) { failedConnection.autoCommit = true }

        val cleanupOnlyErr = SQLException("savepoint rollback failed", "08003")
        val cleanupOnlyConnection = referenceConnection(
            autoCommit = false,
            savepoint = savepoint,
            rollbackSavepointFailure = cleanupOnlyErr,
        )
        val cleanupThrown = assertThrows<SQLException> {
            PostgresShape.differences(cleanupOnlyConnection, SIMPLE_DDL)
        }
        (cleanupThrown as Throwable).assert().isSameAs(cleanupOnlyErr)

        val okConnection = referenceConnection(autoCommit = false, savepoint = savepoint)
        PostgresShape.differences(okConnection, SIMPLE_DDL).assert().isEmpty()
        verify(exactly = 1) { okConnection.rollback(savepoint) }
        verify(exactly = 0) { okConnection.rollback() }
    }

    @Suppress("LongParameterList")
    private fun referenceConnection(
        autoCommit: Boolean,
        savepoint: Savepoint? = null,
        createTempTableFailure: Throwable? = null,
        rollbackFailure: Throwable? = null,
        rollbackSavepointFailure: Throwable? = null,
        autoCommitFailure: Throwable? = null,
        onAutoCommitTrue: () -> Unit = {},
    ): Connection {
        val searchPathRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returnsMany listOf(true, false)
            every { getString(1) } returns "public"
        }
        val emptyRows = mockk<ResultSet>(relaxed = true) {
            every { next() } returns false
        }
        val queryStmt = mockk<PreparedStatement>(relaxed = true) {
            every { executeQuery() } returns emptyRows
        }
        val plainStmt = mockk<Statement>(relaxed = true) {
            every { executeQuery("SELECT current_setting('search_path')") } returns searchPathRows
            if (createTempTableFailure != null) {
                every { execute(match { it.startsWith("CREATE TEMP TABLE") }) } throws createTempTableFailure
            }
        }
        return mockk(relaxed = true) {
            every { this@mockk.autoCommit } returns autoCommit
            every { this@mockk.autoCommit = false } returns Unit
            if (autoCommitFailure != null) {
                every { this@mockk.autoCommit = true } throws autoCommitFailure
            } else {
                every { this@mockk.autoCommit = true } answers { onAutoCommitTrue() }
            }
            if (savepoint != null) {
                every { setSavepoint() } returns savepoint
                if (rollbackSavepointFailure != null) {
                    every { rollback(savepoint) } throws rollbackSavepointFailure
                }
            }
            if (rollbackFailure != null) {
                every { rollback() } throws rollbackFailure
            }
            every { prepareStatement(any()) } returns queryStmt
            every { createStatement() } returns plainStmt
        }
    }

    private companion object {
        val SIMPLE_DDL = listOf("CREATE TABLE IF NOT EXISTS wow_test (id text NOT NULL)")
    }
}
