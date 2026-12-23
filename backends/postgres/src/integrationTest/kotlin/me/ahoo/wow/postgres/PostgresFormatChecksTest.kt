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

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.ledger.PostgresFailureLedgerTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/**
 * The format checks name the cause of a refusal: a log whose schema was applied without its partition counters is
 * refused as that by `validate`, not as a repartition, and has them written by `auto`; the snapshot tables' registry has a format record, so a registry missing
 * under `validate` is refused at start, naming it, not at the first read; a fresh store's tables are their `CREATE`
 * statements whole, no column added after.
 */
class PostgresFormatChecksTest {
    private val dataSource = PostgresFixture.dataSource

    private fun execute(sql: String) = dataSource.connection.use { it.createStatement().use { s -> s.execute(sql) } }

    @Test
    fun `a log without its partition counters should be refused as that, naming the ddl that writes them`() {
        val context = PostgresFixture.newContext("formats")
        PostgresEventLog(dataSource, context, 2).createSchema()
        val tables = PostgresEventLogTables(context)
        execute("DELETE FROM ${tables.partitions}")

        assertThrows<IllegalStateException> {
            PostgresEventLog(dataSource, context, 2, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE))
                .createSchema()
        }.message.assert().contains("no partition counters", "Start it once with ddl auto, which writes them.")
            .doesNotContain("repartition")
        // auto writes them, as it does when it creates the log; validate then finds them.
        PostgresEventLog(dataSource, context, 2).createSchema()
        PostgresEventLog(dataSource, context, 2, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE)).createSchema()
    }

    private fun isolated(): HikariDataSource = PostgresFixture.isolated("formats")

    @Test
    fun `the snapshot tables' registry should have a format record, its absence refused under validate`() {
        isolated().use { dataSource -> registryChecked(dataSource) }
    }

    private fun registryChecked(dataSource: HikariDataSource) {
        val context = PostgresFixture.newContext("formats")
        PostgresSnapshotStore(dataSource, context).createTable("order")
        val recorded = "SELECT version FROM ${PostgresFormat.TABLE} WHERE structure = ?"
        dataSource.connection.use { connection ->
            connection.prepareStatement(recorded).use { query ->
                query.setString(1, PostgresSnapshotTables.TABLES)
                query.executeQuery().use { rows ->
                    rows.next().assert().isTrue()
                    rows.getInt(1).assert().isEqualTo(PostgresSnapshotTables.FORMAT)
                }
            }
        }
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE ${PostgresSnapshotTables.TABLES}") }
        }
        assertThrows<IllegalStateException> {
            PostgresSnapshotStore(dataSource, context, ddl = Ddl.VALIDATE).createTable("order")
        }.message.assert().contains(PostgresSnapshotTables.TABLES)
    }

    @Test
    fun `a member record should carry the node's version of Wow`() {
        val service = PostgresFixture.newContext("formats-service")
        PostgresLeaseStore(dataSource, wowVersion = VERSION).use { store ->
            store.createSchema()
            runBlocking {
                store.heartbeat(service, "node-a", "127.0.0.1:9090", 10.seconds).wowVersion.assert().isEqualTo(VERSION)
                store.members(service).single().wowVersion.assert().isEqualTo(VERSION)
            }
        }
    }

    @Test
    fun `a fresh store's tables should have exactly the columns their CREATE statements declare, none added after`() {
        isolated().use { dataSource ->
            PostgresLeaseStore(dataSource).use { it.createSchema() }
            PostgresFailureLedger(dataSource).createSchema()
            PostgresSnapshotStore(dataSource, PostgresFixture.newContext("formats")).createTable("order")
            val statements = PostgresLeaseStore.DDL +
                PostgresFailureLedgerTables(PostgresFailureLedger.DEFAULT_TABLE).ddls + PostgresSnapshotTables.REGISTRY
            PostgresKeys.additive(statements).assert().isEmpty()
            statements.filter { CREATE_TABLE.containsMatchIn(it) }.forEach { statement ->
                val table = PostgresSchema.target(statement).table.removeSurrounding("\"")
                columnsOf(dataSource, table).assert().describedAs(table).isEqualTo(declaredColumns(statement))
            }
        }
    }

    /** [table]'s columns in the current schema, in order, as the catalog has them. */
    private fun columnsOf(dataSource: HikariDataSource, table: String): List<String> = dataSource.connection.use {
        it.prepareStatement(
            "SELECT column_name FROM information_schema.columns " +
                "WHERE table_schema = current_schema() AND table_name = ? ORDER BY ordinal_position",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    /** The columns a `CREATE TABLE` statement declares, in order: each element of its body that is not a constraint. */
    private fun declaredColumns(statement: String): List<String> {
        val body = statement.substring(statement.indexOf('(') + 1, statement.lastIndexOf(')'))
        val elements = mutableListOf<String>()
        var depth = 0
        var from = 0
        body.forEachIndexed { index, char ->
            when {
                char == '(' -> depth++
                char == ')' -> depth--
                char == ',' && depth == 0 -> elements += body.substring(from, index).also { from = index + 1 }
            }
        }
        elements += body.substring(from)
        return elements.map { it.trim() }.filterNot { CONSTRAINT.containsMatchIn(it) }.map { it.substringBefore(' ') }
    }

    @Test
    fun `a query that missed a table before its first use should find it removed under its record`() {
        isolated().use { dataSource ->
            val context = PostgresFixture.newContext("formats")
            val type = AggregateType(context, "order")
            runBlocking { PostgresSnapshotStore(dataSource, context).claim(type, 1, SnapshotFill.SUBSCRIPTION, false) }
            // The type's table dropped under its record.
            dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("DROP TABLE ${PostgresSnapshotTables(context, type.name).snapshot}")
                }
            }
            // A node that has not used the type yet, whose query missed the table (PostgresQueries.refuseRemoved).
            val store = PostgresSnapshotStore(dataSource, context)
            store.missed(type.name).assert().isTrue()
            runBlocking { store.table(type) }!!.removed.assert().isTrue()
        }
    }

    private companion object {
        const val VERSION = "10.0.0-test"
        val CREATE_TABLE = Regex("""^\s*CREATE\s+TABLE""", RegexOption.IGNORE_CASE)
        val CONSTRAINT = Regex("""^(?:PRIMARY\s+KEY|UNIQUE|CONSTRAINT)\b""", RegexOption.IGNORE_CASE)
    }
}
