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
import me.ahoo.wow.postgres.PostgresSchema.Kind
import me.ahoo.wow.postgres.PostgresSchema.Target
import me.ahoo.wow.postgres.ledger.PostgresFailureLedgerTables
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import kotlin.time.Duration.Companion.milliseconds

/** The catalog check of the schema's statements (finding F10): each statement of every store names what it makes. */
class PostgresSchemaTest {
    private fun everyStatement(): List<String> {
        val log = PostgresEventLogTables("sales")
        val order = log.aggregate("order")
        val snapshots = PostgresSnapshotTables("sales", "order")
        val timers = PostgresTimerTables("sales")
        return log.ddl() + order.ddl() + snapshots.ddl() +
            timers.ddl() + timers.aggregate("order").ddl() +
            PostgresReservationTables("sales", "order").ddl + PostgresFailureLedgerTables("wow_failure").ddls +
            PostgresCheckpointStore.DDL + PostgresLeaseStore.DDL + PostgresDatabaseLife.DDL
    }

    @Test
    fun `every statement of every store's schema should name what it makes`() {
        everyStatement().forEach { PostgresSchema.target(it) }
    }

    @Test
    fun `every store's tables should be made whole by their CREATE statements, no column added to one after`() {
        PostgresKeys.additive(everyStatement()).assert().isEmpty()
    }

    @Test
    fun `a table and an index should be read from their statements`() {
        PostgresSchema.target("CREATE TABLE IF NOT EXISTS \"wow_x\" (id text)")
            .assert().isEqualTo(Target("\"wow_x\"", "\"wow_x\""))
        PostgresSchema.target("CREATE UNLOGGED TABLE IF NOT EXISTS \"wow_x\" (id text)")
            .assert().isEqualTo(Target("\"wow_x\"", "\"wow_x\""))
        PostgresSchema.target("CREATE INDEX IF NOT EXISTS \"x_ix\" ON \"wow_x\" (id)")
            .assert().isEqualTo(Target("\"x_ix\"", "\"wow_x\""))
        PostgresSchema.target("CREATE INDEX CONCURRENTLY IF NOT EXISTS \"x_q\" ON \"wow_x\" (id) WHERE NOT deleted")
            .assert().isEqualTo(Target("\"x_q\"", "\"wow_x\""))
    }

    @Test
    fun `a column added within a format should be a statement the catalog checks`() {
        PostgresSchema.target("ALTER TABLE \"wow_x\" ADD COLUMN IF NOT EXISTS a jsonb").assert()
            .isEqualTo(PostgresSchema.Target("\"wow_x\".a", "\"wow_x\"", "a"))
        val added = "ALTER TABLE t ADD COLUMN IF NOT EXISTS b text"
        PostgresKeys.additive(listOf("CREATE TABLE IF NOT EXISTS t (a text)", added)).assert().containsExactly(added)
        PostgresKeys.indexes(listOf("ALTER TABLE t ADD COLUMN IF NOT EXISTS b text")).assert().isEmpty()
    }

    @Test
    fun `a statement the catalog cannot check should be refused`() {
        assertThrows<IllegalArgumentException> { PostgresSchema.target("CREATE TABLE \"wow_x\" (id text)") }
        assertThrows<IllegalArgumentException> { PostgresSchema.target("ALTER TABLE \"wow_x\" DROP COLUMN a") }
        assertThrows<IllegalArgumentException> { PostgresSchema.target("INSERT INTO wow_x VALUES (1)") }
    }

    @Test
    fun `a lock wait should be positive, and a step tried at least once`() {
        assertThrows<IllegalArgumentException> { PostgresSchema.LockWait(0.milliseconds, 1, 1.milliseconds) }
        assertThrows<IllegalArgumentException> { PostgresSchema.LockWait(1.milliseconds, 0, 1.milliseconds) }
    }

    @Test
    fun `describeKind labels known PostgreSQL relkinds and falls back for unknown ones`() {
        PostgresSchema.describeKind("r").assert().isEqualTo("a table")
        PostgresSchema.describeKind("i").assert().isEqualTo("an index")
        PostgresSchema.describeKind("v").assert().isEqualTo("a view")
        PostgresSchema.describeKind("S").assert().isEqualTo("a sequence")
        PostgresSchema.describeKind("z").assert().isEqualTo("a relation of kind 'z'")
    }

    @Test
    fun `exists checks relation kind and refuses when a non-matching kind holds the name`() {
        fun connectionReturning(relkind: String?): Connection {
            val rows = mockk<ResultSet>(relaxed = true) {
                every { next() } returns (relkind != null)
                if (relkind != null) every { getString(1) } returns relkind
            }
            val query = mockk<PreparedStatement>(relaxed = true) {
                every { executeQuery() } returns rows
            }
            return mockk<Connection> {
                every { prepareStatement(any()) } returns query
            }
        }

        PostgresSchema.exists(connectionReturning(null), "\"t\"", Kind.TABLE).assert().isFalse()
        PostgresSchema.exists(connectionReturning("r"), "\"t\"", Kind.TABLE).assert().isTrue()
        PostgresSchema.exists(connectionReturning("p"), "\"t\"", Kind.TABLE).assert().isTrue()
        PostgresSchema.exists(connectionReturning("i"), "\"ix\"", Kind.INDEX).assert().isTrue()
        PostgresSchema.exists(connectionReturning("I"), "\"ix\"", Kind.INDEX).assert().isTrue()

        assertThrows<IllegalStateException> {
            PostgresSchema.exists(connectionReturning("i"), "\"t\"", Kind.TABLE)
        }.message.assert().contains("t exists as an index, not a table")

        assertThrows<IllegalStateException> {
            PostgresSchema.exists(connectionReturning("v"), "\"t\"", Kind.TABLE)
        }.message.assert().contains("t exists as a view, not a table")

        assertThrows<IllegalStateException> {
            PostgresSchema.exists(connectionReturning("r"), "\"ix\"", Kind.INDEX)
        }.message.assert().contains("ix exists as a table, not an index")

        // PostgresTypeRefusals.missingRefusal returns the wrong-kind refusal directly for that type.
        val tables = PostgresEventLogTables("shop")
        val refusals = PostgresTypeRefusals(tables, mockk(relaxed = true))
        refusals.missingRefusal(connectionReturning("i"), AggregateType("shop", "order"))
            ?.message.assert().contains("exists as an index, not a table")
    }

    @Test
    fun `every store CREATE TABLE explicitly names its primary key with __pkey`() {
        val createTable = Regex(
            """^\s*CREATE\s+(?:UNLOGGED\s+)?TABLE\s+IF\s+NOT\s+EXISTS\s+("[^"]+"|[\w.]+)""",
            RegexOption.IGNORE_CASE,
        )
        everyStatement().filter { createTable.containsMatchIn(it) }.forEach { statement ->
            val table = createTable.find(statement)!!.groupValues[1].removeSurrounding("\"")
            val expectedPk = PostgresIdentifiers.limited(table, "pkey")
            statement.assert().describedAs("CREATE TABLE for $table")
                .contains("""CONSTRAINT "$expectedPk" PRIMARY KEY""")
        }
    }
}
