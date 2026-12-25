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
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * The format checks name the cause of a refusal: a log whose schema was applied without its partition counters is
 * refused as that by `validate`, not as a repartition, and has them written by `auto`, unless a table of its own holds
 * an entry, whether or not the registry lists it (#10550); the snapshot tables' registry has a format record, so a
 * registry missing under `validate` is refused at start, naming it, not at the first read; a fresh store's tables are
 * their `CREATE` statements whole, no column added after.
 */
class PostgresFormatChecksTest : PostgresLogFixtures() {
    private val dataSource = PostgresFixture.dataSource

    @Test
    fun `a log without its partition counters should be refused as that, naming the ddl that writes them`() {
        val context = PostgresFixture.newContext("formats")
        PostgresEventLog(dataSource, context, 2).createSchema()
        val tables = PostgresEventLogTables(context)
        execute("DELETE FROM ${tables.partitions}")

        assertThrows<IllegalStateException> {
            PostgresEventLog(dataSource, context, 2, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE))
                .createSchema()
        }.message.assert().contains("no partition counters", "ddl auto writes them at a start")
            .doesNotContain("repartition")
        // auto writes them, as it does when it creates the log; validate then finds them.
        PostgresEventLog(dataSource, context, 2).createSchema()
        PostgresEventLog(dataSource, context, 2, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE)).createSchema()
    }

    @Test
    fun `a log that lost its registry rows and its counters should be refused while a table of it holds entries`() {
        // A table's name whole, then cut and hashed within its aggregate, then within its context.
        val order = AggregateType(PostgresFixture.newContext("formats"), ORDER)
        val longAggregate = AggregateType(PostgresFixture.newContext("formats"), "a".repeat(80))
        val longContext = AggregateType(longContext(), ORDER)
        listOf(order, longAggregate, longContext).forEach { type ->
            commit(type, versions = 2)
            loseRegistryRows(type.context)
            loseCounters(type.context)

            EVERY_DDL.forEach { ddl -> refusedStart(type.context, ddl, tableOf(type), "partition 0 up to sequence 2") }
            counters(type.context).assert().isEmpty()
        }
    }

    @Test
    fun `a log whose registry and counter tables are gone should be refused while a table of it holds entries`() {
        isolated().use { dataSource ->
            val type = AggregateType(PostgresFixture.newContext("formats"), ORDER)
            commit(type, versions = 1, dataSource)
            val counters = PostgresEventLogTables(type.context).partitions
            execute(dataSource, "DELETE FROM $counters")
            execute(dataSource, "DROP TABLE ${PostgresEventLogTables.REGISTRY}")
            refusedStart(type.context, Ddl.NONE, tableOf(type), "sequence 1", dataSource = dataSource)
            execute(dataSource, "DROP TABLE $counters")
            refusedStart(type.context, Ddl.AUTO, tableOf(type), "sequence 1", dataSource = dataSource)
        }
    }

    @Test
    fun `a log that lost its registry rows and its counters should have them written by auto over empty tables`() {
        val type = AggregateType(PostgresFixture.newContext("formats"), ORDER)
        PostgresFixture.log(2, type.context, listOf(ORDER))
        loseRegistryRows(type.context)
        loseCounters(type.context)

        val restarted = PostgresFixture.log(2, type.context)
        counters(type.context).assert().isEqualTo(mapOf(0 to 0L, 1 to 0L))
        runBlocking { restarted.append(stream("a", 1, aggregate = type)) }
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        counters(type.context).values.sum().assert().isEqualTo(1L)
    }

    @Test
    fun `a new log should not be refused for the entries of another context's table`() {
        val context = PostgresFixture.newContext("formats")
        // The name alone tells these from the context's own, so their registry rows are gone too.
        listOf("$context-other", "${context}x").forEach { other ->
            commit(AggregateType(other, ORDER))
            loseRegistryRows(other)
        }
        PostgresFixture.log(2, context)
        counters(context).assert().isEqualTo(mapOf(0 to 0L, 1 to 0L))

        // Cut and hashed within the context, two contexts' names are of one shape: the registry tells whose one is.
        val long = longContext()
        val sibling = AggregateType(long + "x", ORDER)
        commit(sibling)
        PostgresFixture.log(2, long)
        counters(long).assert().isEqualTo(mapOf(0 to 0L, 1 to 0L))

        // Without its row it cannot be told whose entries it holds, which is refused.
        loseRegistryRows(sibling.context)
        loseCounters(long)
        refusedStart(long, Ddl.AUTO, tableOf(sibling), "sequence 1")
        counters(long).assert().isEmpty()
    }

    @Test
    fun `a table of the log's name that cannot be read as one should be refused, not taken as empty`() {
        isolated().use { dataSource ->
            val context = PostgresFixture.newContext("formats")
            val table = "${table(context, "order")}_\"notes\""
            execute(dataSource, "CREATE TABLE \"${table.replace("\"", "\"\"")}\" (id integer)")
            refusedStart(context, Ddl.AUTO, table, "could not be read", dataSource = dataSource)
        }
    }

    @Test
    fun `a log that lost one of its counters should be refused by auto, which adds none`() {
        val type = AggregateType(PostgresFixture.newContext("formats"), ORDER)
        PostgresFixture.log(2, type.context, listOf(ORDER))
        execute("DELETE FROM ${PostgresEventLogTables(type.context).partitions} WHERE partition = 1")
        loseRegistryRows(type.context)

        assertThrows<IllegalStateException> { PostgresFixture.log(2, type.context) }.message.assert()
            .contains("has 1 partitions, not 2")
        counters(type.context).assert().isEqualTo(mapOf(0 to 0L))
    }

    /** A context so long that every log table's name is cut and hashed within it. */
    private fun longContext() = PostgresFixture.newContext("formats") + "-" + "c".repeat(40)

    private fun tableOf(type: AggregateType) = PostgresEventLogTables(type.context).aggregate(type.name).base

    /** Commits [versions] streams of an aggregate of [type] to a log of one partition. */
    private fun commit(type: AggregateType, versions: Int = 1, dataSource: DataSource = this.dataSource) {
        val log = PostgresEventLog(dataSource, type.context, 1).also { it.createSchema() }
        for (version in 1..versions) {
            runBlocking { log.append(stream("a", version, aggregate = type)) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    private fun loseRegistryRows(context: String) =
        execute("DELETE FROM ${PostgresEventLogTables.REGISTRY} WHERE context = '$context'")

    private fun loseCounters(context: String) = execute("DELETE FROM ${PostgresEventLogTables(context).partitions}")

    /** A start of [context]'s log under [ddl] is refused, naming [table] and [said], and never as a first start. */
    private fun refusedStart(
        context: String,
        ddl: Ddl,
        table: String,
        said: String,
        dataSource: DataSource = this.dataSource,
    ) {
        val log = PostgresEventLog(dataSource, context, 1, options = PostgresEventLogOptions(ddl = ddl))
        assertThrows<IllegalStateException>("$context under $ddl") { log.createSchema() }.message.assert()
            .contains(context, table, said, "refusing to initialize counters at sequence 0")
            .doesNotContain("ddl auto writes them")
    }

    /** The sequence of each partition's counter. */
    private fun counters(context: String): Map<Int, Long> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT partition, sequence FROM ${PostgresEventLogTables(context).partitions}")
                .use { rows -> buildMap { while (rows.next()) put(rows.getInt(1), rows.getLong(2)) } }
        }
    }

    private fun execute(dataSource: DataSource, sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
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
            runBlocking {
                PostgresSnapshotStore(dataSource, context).let { store ->
                    store.prepare(type)
                    store.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
                }
            }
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
        const val ORDER = "order"
        val EVERY_DDL = listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE)
        val CREATE_TABLE = Regex("""^\s*CREATE\s+TABLE""", RegexOption.IGNORE_CASE)
        val CONSTRAINT = Regex("""^(?:PRIMARY\s+KEY|UNIQUE|CONSTRAINT)\b""", RegexOption.IGNORE_CASE)
    }
}
