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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The keys and indexes of a store's tables, checked under `validate` and `auto` (#7062): a table Wow's schema made, or
 * one made by hand, that lacks a unique key its statements declare is refused, since the stores rely on it to refuse a
 * duplicate write; an index is made by `auto` and must exist under `validate`. A store checks, as it starts, each table
 * its registry lists (a log, those of the types its node serves), not only at a type's first use (#7686).
 */
class PostgresKeysValidateTest {
    private val dataSource = PostgresFixture.dataSource

    private fun execute(sql: String) = dataSource.connection.use { it.createStatement().use { s -> s.execute(sql) } }

    private fun log(context: String, ddl: Ddl = Ddl.AUTO) =
        PostgresEventLog(dataSource, context, 2, options = PostgresEventLogOptions(ddl = ddl))

    @Test
    fun `a log table whose version key was dropped should be refused, by validate and by auto`() {
        val context = PostgresFixture.newContext("keys")
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        val table = PostgresEventLogTables(context).aggregate("order")
        execute("ALTER TABLE ${table.log} DROP CONSTRAINT \"${table.versionKey}\"")

        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> { log(context, ddl).createTable("order") }.message.assert()
                .contains(table.base, "tenant_id, aggregate_id, version", table.versionKey)
        }
    }

    @Test
    fun `a key restored as another constraint over the same columns should pass`() {
        val context = PostgresFixture.newContext("keys")
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        val table = PostgresEventLogTables(context).aggregate("order")
        execute("ALTER TABLE ${table.log} DROP CONSTRAINT \"${table.requestKey}\"")
        execute("CREATE UNIQUE INDEX \"restored_request\" ON ${table.log} (request_id, tenant_id)")

        log(context, Ddl.VALIDATE).createTable("order")
    }

    @Test
    fun `a log table without its void sequence should be refused by validate, and have it made by auto`() {
        val context = PostgresFixture.newContext("keys")
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        val table = PostgresEventLogTables(context).aggregate("order")
        execute("DROP SEQUENCE ${table.voids}")

        assertThrows<IllegalStateException> { log(context, Ddl.VALIDATE).createTable("order") }.message.assert()
            .contains(table.voids.removeSurrounding("\""), "does not exist", "CREATE SEQUENCE IF NOT EXISTS")
        log(context).createTable("order")
        log(context, Ddl.VALIDATE).createTable("order")
    }

    @Test
    fun `a snapshot table without its owner index should be refused by validate, and have it made by auto`() {
        val context = PostgresFixture.newContext("keys")
        PostgresSnapshotStore(dataSource, context).createTable("order")
        val tables = PostgresSnapshotTables(context, "order")
        execute("DROP INDEX \"${tables.ownerIndex}\"")

        assertThrows<IllegalStateException> {
            PostgresSnapshotStore(dataSource, context, ddl = Ddl.VALIDATE).createTable("order")
        }.message.assert().contains(tables.ownerIndex, "does not exist")
        PostgresSnapshotStore(dataSource, context).createTable("order")
        PostgresSnapshotStore(dataSource, context, ddl = Ddl.VALIDATE).createTable("order")
    }

    @Test
    fun `a timer table without its key refuses the start of a timer store that checks, not the type's first timer`() {
        val context = PostgresFixture.newContext("keys")
        val made = PostgresTimerStore(dataSource, context).also { it.createSchema() }
        runBlocking { made.find(AggregateType(context, "order").ref("t", "o-1"), "k") }
        val table = PostgresTimerTables(context).aggregate("order")
        execute("ALTER TABLE ${table.table} DROP CONSTRAINT \"${primaryKeyOf(table.base)}\"")

        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                PostgresTimerStore(dataSource, context, ddl = ddl).createSchema()
            }.message.assert().contains(table.base, "aggregate_tenant_id, aggregate_id, key")
        }
    }

    @Test
    fun `a timer table without its due index refuses a validate start, and has it made by an auto start`() {
        val context = PostgresFixture.newContext("keys")
        val made = PostgresTimerStore(dataSource, context).also { it.createSchema() }
        runBlocking { made.find(AggregateType(context, "order").ref("t", "o-1"), "k") }
        val table = PostgresTimerTables(context).aggregate("order")
        execute("DROP INDEX \"${table.due}\"")

        assertThrows<IllegalStateException> {
            PostgresTimerStore(dataSource, context, ddl = Ddl.VALIDATE).createSchema()
        }.message.assert().contains(table.due, "does not exist")
        PostgresTimerStore(dataSource, context).createSchema()
        PostgresTimerStore(dataSource, context, ddl = Ddl.VALIDATE).createSchema()
    }

    @Test
    fun `a log table without its version key refuses the start of a log that checks, for a type its node serves`() {
        // With the query engine off nothing but the log makes sure of a type's table at start (#7686).
        val context = PostgresFixture.newContext("keys")
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        val table = PostgresEventLogTables(context).aggregate("order")
        execute("ALTER TABLE ${table.log} DROP CONSTRAINT \"${table.versionKey}\"")

        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            val starting = log(context, ddl)
            starting.serve(mapOf(AggregateType(context, "order") to "schema"))
            assertThrows<IllegalStateException> { starting.createSchema() }.message.assert()
                .contains(table.base, "tenant_id, aggregate_id, version", table.versionKey)
        }
    }

    @Test
    fun `a log that checks starts serving a type with no table yet, which is left to its first use`() {
        val context = PostgresFixture.newContext("keys")
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        val starting = log(context, Ddl.VALIDATE)
        starting.serve(listOf("order", "cart").associate { AggregateType(context, it) to "schema" })
        starting.createSchema()
        val cart = PostgresEventLogTables(context).aggregate("cart")
        dataSource.connection.use { PostgresSchema.exists(it, cart.log) }.assert().isFalse()
    }

    @Test
    fun `a none start makes sure of no table its registries list, and prepares no statement on one`() {
        val context = PostgresFixture.newContext("keys")
        val type = AggregateType(context, "order")
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        val made = PostgresTimerStore(dataSource, context).also { it.createSchema() }
        runBlocking { made.find(type.ref("t", "o-1"), "k") }
        val counted = CountedDataSource(dataSource)

        val mark = counted.begin()
        PostgresTimerStore(counted.dataSource, context, ddl = Ddl.NONE).createSchema()
        counted.since(mark).assert().isEmpty()

        val none = PostgresEventLogOptions(ddl = Ddl.NONE)
        val starting = PostgresEventLog(counted.dataSource, context, 2, options = none)
        starting.serve(mapOf(type to "schema"))
        val started = counted.begin()
        starting.createSchema()
        val logTable = PostgresEventLogTables(context).aggregate("order").base
        counted.since(started).filter { it.contains(PostgresEventLogTables.REGISTRY) || it.contains(logTable) }
            .assert().isEmpty()
    }

    /** The name of [table]'s primary key, as PostgreSQL named it. */
    private fun primaryKeyOf(table: String): String = dataSource.connection.use { connection ->
        val sql = "SELECT conname FROM pg_constraint WHERE conrelid = to_regclass(?) AND contype = 'p'"
        connection.prepareStatement(sql).use { query ->
            query.setString(1, "\"$table\"")
            query.executeQuery().use { rows ->
                check(rows.next()) { "$table has no primary key." }
                rows.getString(1)
            }
        }
    }
}
