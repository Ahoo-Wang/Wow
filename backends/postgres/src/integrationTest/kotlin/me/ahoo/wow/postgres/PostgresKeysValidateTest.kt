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
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.sql.DataSource

/**
 * The keys and indexes of a store's tables, checked under `validate` and `auto` (#7062): a table Wow's schema made, or
 * one made by hand, that lacks a unique key its statements declare is refused, since the stores rely on it to refuse a
 * duplicate write; an index is made by `auto` and must exist under `validate`. A store checks, as it starts, each table
 * its registry lists (a log, those of the types its node serves; a reservation store, those `wow_format` lists), not
 * only at a type's first use (#7686).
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
    fun `a reservation table without its key refuses the start of a reservation store that checks, not a first key`() {
        PostgresFixture.isolated("reservation_keys").use { isolated ->
            val tables = reservationTable(isolated, "order")
            isolated.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("ALTER TABLE ${tables.table} DROP CONSTRAINT \"${tables.primaryKey}\"")
                }
            }

            listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                assertThrows<IllegalStateException> {
                    PostgresReservationStore(isolated, ddl = ddl).createSchema()
                }.message.assert().contains(tables.name, "tenant_id, namespace, key_digest")
            }
            PostgresReservationStore(isolated, ddl = Ddl.NONE).createSchema()
        }
    }

    @Test
    fun `a reservation store starts on an empty database, and leaves a recorded table that was dropped alone`() {
        PostgresFixture.isolated("reservation_start").use { isolated ->
            Ddl.entries.forEach { PostgresReservationStore(isolated, ddl = it).createSchema() }

            val kept = reservationTable(isolated, "order")
            val retired = reservationTable(isolated, "retired")
            isolated.connection.use { connection ->
                connection.createStatement().use { it.execute("DROP TABLE ${retired.table}") }
            }

            Ddl.entries.forEach { ddl ->
                PostgresReservationStore(isolated, ddl = ddl).createSchema()
                isolated.connection.use { connection ->
                    PostgresFormat.tableExists(connection, kept.name).assert().isTrue()
                    PostgresFormat.tableExists(connection, retired.name).assert().describedAs("$ddl").isFalse()
                }
            }
        }
    }

    /** The reservation table of the type [aggregate] of a new context, made in [database] by its first use. */
    private fun reservationTable(database: DataSource, aggregate: String): PostgresReservationTables {
        val type = AggregateType(PostgresFixture.newContext("keys"), aggregate)
        val scope = ReservationScope(type, "t", "email")
        runBlocking { PostgresReservationStore(database).read(scope, scope.digestOf("a@example.com")) }
        return PostgresReservationTables(type.context, type.name)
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
            starting.accessWalks.serve(mapOf(AggregateType(context, "order") to "schema"))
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
        starting.accessWalks.serve(listOf("order", "cart").associate { AggregateType(context, it) to "schema" })
        starting.createSchema()
        val cart = PostgresEventLogTables(context).aggregate("cart")
        dataSource.connection.use { PostgresSchema.exists(it, cart.log, PostgresSchema.Kind.TABLE) }.assert().isFalse()
    }

    @Test
    fun `a none start makes sure of no table its registries list, running only format and higher-partition probes`() {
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
        // Under ddl none, createSchema still checks wow_format (pg_class relkind + wow_format version),
        // but touches neither the timer registry nor any listed timer table and prepares no DDL or key check.
        val timerTable = PostgresTimerTables(context).aggregate("order").base
        val timerStatements = counted.since(mark)
        timerStatements.filter { it.contains(PostgresTimerTables.REGISTRY) || it.contains(timerTable) }
            .assert().isEmpty()
        timerStatements.filterNot(::isFormatCheck).assert().isEmpty()
        timerStatements.count { it.startsWith("SELECT c.relkind::text FROM pg_class ") }
            .assert().isLessThanOrEqualTo(1)

        val none = PostgresEventLogOptions(ddl = Ddl.NONE)
        val starting = PostgresEventLog(counted.dataSource, context, 2, options = none)
        starting.accessWalks.serve(mapOf(type to "schema"))
        val started = counted.begin()
        starting.createSchema()
        val logTable = PostgresEventLogTables(context).aggregate("order").base
        // Under ddl none, createSchema probes existing log tables once for surviving entries beyond the configured
        // partition count (#11138), and runs no DDL, key, or shape check on any listed table.
        val logStatements = counted.since(started)
            .filter { it.contains(PostgresEventLogTables.REGISTRY) || it.contains(logTable) }
        logStatements.assert().containsExactly(
            "SELECT context, aggregate FROM ${PostgresEventLogTables.REGISTRY} WHERE log_table = ?",
            "SELECT partition, sequence FROM \"$logTable\" WHERE partition >= ? " +
                "ORDER BY partition DESC, sequence DESC LIMIT 1",
        )
        counted.since(started).filter { "pg_index" in it || "CREATE " in it || "ALTER " in it }.assert().isEmpty()
    }

    /** A log of [context] with its table for `order`, as `auto` made it, and that table. */
    private fun madeLog(context: String): AggregateLogTable {
        log(context).also {
            it.createSchema()
            it.createTable("order")
        }
        return PostgresEventLogTables(context).aggregate("order")
    }

    /** The refusal of [context]'s log table for `order` by a log that checks under [ddl]. */
    private fun refusal(context: String, ddl: Ddl): String? =
        assertThrows<IllegalStateException> { log(context, ddl).createTable("order") }.message

    @Test
    fun `a log table whose key column was given another collation should be refused, by validate and by auto`() {
        val context = PostgresFixture.newContext("shape")
        val table = madeLog(context)
        execute("ALTER TABLE ${table.log} ALTER COLUMN tenant_id TYPE text COLLATE \"default\"")

        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            refusal(context, ddl).assert().contains(
                "${table.base}.tenant_id is text COLLATE \"default\" NOT NULL",
                "where Wow's schema makes text COLLATE \"C\" NOT NULL",
                "Restore them as Wow's schema creates them",
            )
        }
    }

    @Test
    fun `a log table whose column dropped its not null, or changed its type, should be refused naming each`() {
        val context = PostgresFixture.newContext("shape")
        val table = madeLog(context)
        execute("ALTER TABLE ${table.log} ALTER COLUMN request_id DROP NOT NULL")
        execute("ALTER TABLE ${table.log} ALTER COLUMN commit_time TYPE numeric")

        refusal(context, Ddl.VALIDATE).assert().contains(
            "${table.base}.request_id is text COLLATE \"C\", where Wow's schema makes text COLLATE \"C\" NOT NULL",
            "${table.base}.commit_time is numeric, where Wow's schema makes bigint",
        )
    }

    @Test
    fun `a log table without a column its statement declares should be refused naming the column`() {
        val context = PostgresFixture.newContext("shape")
        val table = madeLog(context)
        execute("ALTER TABLE ${table.log} DROP COLUMN transport")

        refusal(context, Ddl.VALIDATE).assert().contains("${table.base} lacks the column transport (bytea)")
    }

    @Test
    fun `a log table without its check of a void's shape should be refused, and one under another name passes`() {
        val context = PostgresFixture.newContext("shape")
        val table = madeLog(context)
        val definition = dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = to_regclass(?) " +
                    "AND contype = 'c'",
            ).use { query ->
                query.setString(1, table.log)
                query.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getString(1) to rows.getString(2)
                }
            }
        }
        execute("ALTER TABLE ${table.log} DROP CONSTRAINT \"${definition.first}\"")

        refusal(context, Ddl.VALIDATE).assert().contains("${table.base} lacks ${definition.second}")
        execute("ALTER TABLE ${table.log} ADD CONSTRAINT \"restored_shape\" ${definition.second}")
        log(context, Ddl.VALIDATE).createTable("order")
    }

    @Test
    fun `a snapshot table whose owner index has another predicate should be refused naming both definitions`() {
        val context = PostgresFixture.newContext("shape")
        PostgresSnapshotStore(dataSource, context).createTable("order")
        val tables = PostgresSnapshotTables(context, "order")
        // The same keys in the same order: the predicate alone differs.
        val columns = PostgresSnapshotTables.OWNER_INDEX_KEYS
        execute("DROP INDEX \"${tables.ownerIndex}\"")
        execute("CREATE INDEX \"${tables.ownerIndex}\" ON ${tables.snapshot} ($columns)")

        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                PostgresSnapshotStore(dataSource, context, ddl = ddl).createTable("order")
            }.message.assert().contains(
                "${tables.ownerIndex} is CREATE INDEX ${tables.ownerIndex} ON ",
                "where Wow's schema makes CREATE INDEX ${tables.ownerIndex} ON ",
                "WHERE (NOT deleted)",
            )
        }
    }

    @Test
    fun `a store's check leaves no temporary table behind, and keeps the caller's transaction open`() {
        val context = PostgresFixture.newContext("shape")
        val table = madeLog(context)
        val statements = listOf(PostgresEventLogTables(context).aggregate("order").ddl())
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { it.execute("CREATE TEMP TABLE caller_mark (id integer)") }
            PostgresShape.differences(connection, statements).assert().isEmpty()
            PostgresSchema.exists(connection, "caller_mark", PostgresSchema.Kind.TABLE).assert().isTrue()
            PostgresSchema.exists(connection, "pg_temp.${table.log}", PostgresSchema.Kind.TABLE).assert().isFalse()
            connection.rollback()
        }
        dataSource.connection.use { connection ->
            PostgresShape.differences(connection, statements).assert().isEmpty()
            connection.autoCommit.assert().isTrue()
            PostgresSchema.exists(connection, "pg_temp.${table.log}", PostgresSchema.Kind.TABLE).assert().isFalse()
        }
    }

    @Test
    fun `tables that do not exist differ in every column and index, and statements of no table in nothing`() {
        val context = PostgresFixture.newContext("shape")
        val tables = PostgresSnapshotTables(context, "order")
        val statements = tables.ddl()
        dataSource.connection.use { connection ->
            PostgresShape.differences(connection, statements).assert()
                .contains("${tables.base} lacks the column version (integer NOT NULL)")
                .anyMatch { it.startsWith("${tables.ownerIndex} does not exist; Wow's schema makes CREATE INDEX") }
            PostgresShape.differences(connection, statements.filterNot { it.contains("CREATE TABLE") })
                .assert().isEmpty()
        }
    }

    @Test
    fun `a role that may not create temporary tables should be refused, naming the grant`() {
        val context = PostgresFixture.newContext("shape")
        madeLog(context)
        val statements = listOf(PostgresEventLogTables(context).aggregate("order").ddl())
        dataSource.connection.use { connection ->
            val denying = java.lang.reflect.Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(java.sql.Connection::class.java),
            ) { _, method, args ->
                val result = method.invoke(connection, *(args ?: emptyArray()))
                if (method.name != "createStatement") return@newProxyInstance result
                val statement = result as java.sql.Statement
                java.lang.reflect.Proxy.newProxyInstance(
                    javaClass.classLoader,
                    arrayOf(java.sql.Statement::class.java),
                ) { _, call, callArgs ->
                    val sql = callArgs?.firstOrNull() as? String
                    if (call.name == "execute" && sql != null && sql.contains("CREATE TEMP TABLE")) {
                        throw java.sql.SQLException("permission denied to create temporary tables", "42501")
                    }
                    call.invoke(statement, *(callArgs ?: emptyArray()))
                }
            } as java.sql.Connection
            assertThrows<IllegalStateException> { PostgresShape.differences(denying, statements) }.message.assert()
                .contains("GRANT TEMPORARY ON DATABASE <database> TO <role>")
            connection.autoCommit.assert().isTrue()
        }
    }

    @Test
    fun `a failure ledger whose revision default is dropped or changed should be refused, and an equivalent cast passes`() {
        val table = PostgresFixture.newContext("ledger").replace('-', '_')
        PostgresFailureLedger(dataSource, table = table).createSchema()

        execute("ALTER TABLE \"$table\" ALTER COLUMN revision DROP DEFAULT")
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                PostgresFailureLedger(dataSource, table = table, ddl = ddl).createSchema()
            }.message.assert().contains(
                "$table.revision is bigint NOT NULL, where Wow's schema makes bigint NOT NULL DEFAULT 0"
            )
        }

        execute("ALTER TABLE \"$table\" ALTER COLUMN revision SET DEFAULT 1")
        listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
            assertThrows<IllegalStateException> {
                PostgresFailureLedger(dataSource, table = table, ddl = ddl).createSchema()
            }.message.assert().contains(
                "$table.revision is bigint NOT NULL DEFAULT 1, where Wow's schema makes bigint NOT NULL DEFAULT 0",
            )
        }

        execute("ALTER TABLE \"$table\" ALTER COLUMN revision SET DEFAULT '0'::bigint")
        PostgresFailureLedger(dataSource, table = table, ddl = Ddl.VALIDATE).createSchema()
    }

    @Test
    fun `a snapshot registry whose removed or generation default differs should be refused, and equivalent casts pass`() {
        PostgresFixture.isolated("shape_defaults").use { isolated ->
            val context = PostgresFixture.newContext("shape")
            PostgresSnapshotStore(isolated, context).createTable("order")
            isolated.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "ALTER TABLE ${PostgresSnapshotTables.TABLES} ALTER COLUMN removed SET DEFAULT true"
                    )
                    statement.execute(
                        "ALTER TABLE ${PostgresSnapshotTables.TABLES} ALTER COLUMN generation DROP DEFAULT"
                    )
                }
            }

            listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                assertThrows<IllegalStateException> {
                    PostgresSnapshotStore(isolated, context, ddl = ddl).createTable("order")
                }.message.assert().contains(
                    "${PostgresSnapshotTables.TABLES}.removed is boolean NOT NULL DEFAULT true, " +
                        "where Wow's schema makes boolean NOT NULL DEFAULT false",
                    "${PostgresSnapshotTables.TABLES}.generation is integer NOT NULL, " +
                        "where Wow's schema makes integer NOT NULL DEFAULT 1",
                )
            }

            isolated.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "ALTER TABLE ${PostgresSnapshotTables.TABLES} ALTER COLUMN removed SET DEFAULT 'false'::boolean",
                    )
                    statement.execute(
                        "ALTER TABLE ${PostgresSnapshotTables.TABLES} ALTER COLUMN generation SET DEFAULT 1"
                    )
                }
            }
            PostgresSnapshotStore(isolated, context, ddl = Ddl.VALIDATE).createTable("order")
        }
    }

    @Test
    fun `an unexpected default on a nullable column should be refused, while DEFAULT NULL passes`() {
        val context = PostgresFixture.newContext("shape")
        PostgresSnapshotStore(dataSource, context).createTable("order")
        val tables = PostgresSnapshotTables(context, "order")

        execute("ALTER TABLE ${tables.snapshot} ALTER COLUMN stale_version SET DEFAULT 0")
        assertThrows<IllegalStateException> {
            PostgresSnapshotStore(dataSource, context, ddl = Ddl.VALIDATE).createTable("order")
        }.message.assert().contains(
            "${tables.base}.stale_version is integer DEFAULT 0, where Wow's schema makes integer"
        )

        execute("ALTER TABLE ${tables.snapshot} ALTER COLUMN stale_version SET DEFAULT NULL")
        PostgresSnapshotStore(dataSource, context, ddl = Ddl.VALIDATE).createTable("order")
    }

    @Test
    fun `wow_format itself should be shape-checked for its columns and primary key`() {
        PostgresFixture.isolated("shape_format").use { isolated ->
            val context = PostgresFixture.newContext("shape")
            PostgresSnapshotStore(isolated, context).createTable("order")

            isolated.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE ${PostgresFormat.TABLE} ALTER COLUMN version DROP NOT NULL")
                }
            }
            listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                assertThrows<IllegalStateException> {
                    PostgresSnapshotStore(isolated, context, ddl = ddl).createTable("order")
                }.message.assert().contains(
                    "${PostgresFormat.TABLE}.version is integer, where Wow's schema makes integer NOT NULL",
                )
            }

            isolated.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("ALTER TABLE ${PostgresFormat.TABLE} ALTER COLUMN version SET NOT NULL")
                    statement.execute(
                        "ALTER TABLE ${PostgresFormat.TABLE} DROP CONSTRAINT \"${PostgresFormat.TABLE}__pkey\""
                    )
                }
            }
            assertThrows<IllegalStateException> {
                PostgresSnapshotStore(isolated, context, ddl = Ddl.VALIDATE).createTable("order")
            }.message.assert().contains("${PostgresFormat.TABLE} has no unique key on (structure)")
        }
    }

    @Test
    fun `extra columns and extra checks pass, while an INCLUDE column does not satisfy a unique key`() {
        val context = PostgresFixture.newContext("shape")
        val table = madeLog(context)
        execute("ALTER TABLE ${table.log} ADD COLUMN audit_note text")
        execute(
            "ALTER TABLE ${table.log} ADD CONSTRAINT audit_check CHECK (audit_note IS NULL OR length(audit_note) > 0)"
        )
        log(context, Ddl.VALIDATE).createTable("order")

        execute("ALTER TABLE ${table.log} DROP CONSTRAINT \"${table.requestKey}\"")
        execute("CREATE UNIQUE INDEX \"included_request\" ON ${table.log} (tenant_id) INCLUDE (request_id)")
        refusal(context, Ddl.VALIDATE).assert().contains(table.base, "tenant_id, request_id", table.requestKey)
    }

    /** Read-only `wow_format` check queries prepared under `ddl: none` by [PostgresFormat.validateRegistered]. */
    private fun isFormatCheck(sql: String): Boolean =
        sql.startsWith("SELECT c.relkind::text FROM pg_class ") ||
            sql.startsWith("SELECT version FROM ${PostgresFormat.TABLE} WHERE ") ||
            sql.startsWith("SELECT structure, version FROM ${PostgresFormat.TABLE} WHERE ")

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
