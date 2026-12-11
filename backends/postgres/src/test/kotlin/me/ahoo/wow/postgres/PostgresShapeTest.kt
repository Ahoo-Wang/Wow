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
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement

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
            """ALTER TABLE other_table ADD COLUMN IF NOT EXISTS ignored text""",
        )
        PostgresShape.differences(connection, ddl)

        setPathValues.assert().containsExactly("pg_temp, public")
        executed.assert().containsExactly(
            """CREATE TEMP TABLE "wow_x" (id text NOT NULL)""",
            """ALTER TABLE wow_x ADD COLUMN IF NOT EXISTS extra text""",
            """CREATE TEMP TABLE wow_y (id text NOT NULL)""",
            """ALTER TABLE "wow_y" ADD COLUMN IF NOT EXISTS note text""",
        )

        // When current_setting('search_path') returns no rows, localSearchPath still installs pg_temp.
        every { statement.executeQuery("SELECT current_setting('search_path')") } returns emptyRows
        setPathValues.clear()
        PostgresShape.differences(connection, listOf("""CREATE TABLE IF NOT EXISTS wow_z (id text NOT NULL)"""))
        setPathValues.assert().containsExactly("pg_temp")
    }
}
