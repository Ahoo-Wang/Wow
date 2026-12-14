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
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Verifies that `wow_format` compatibility is enforced under `Ddl.NONE` and on dynamic registry refreshes in
 * [PostgresLogCatalog] and [PostgresTimerStore] before any higher-format table is queried.
 */
class PostgresFormatGuardTest {
    private fun resultSetOf(vararg rows: List<Any?>): ResultSet {
        var index = -1
        return mockk(relaxed = true) {
            every { next() } answers { ++index < rows.size }
            every { getString(any<Int>()) } answers { rows[index][firstArg<Int>() - 1] as String? }
            every { getInt(any<Int>()) } answers { rows[index][firstArg<Int>() - 1] as Int }
        }
    }

    private fun connectionOf(
        existingTables: Set<String>,
        formats: Map<String, Int>,
        registeredAggregates: List<String> = emptyList(),
        formatQueries: AtomicInteger = AtomicInteger(),
    ): Connection = mockk(relaxed = true) {
        every { autoCommit } returns true
        every { prepareStatement(any<String>()) } answers {
            val sql = firstArg<String>()
            val bound = HashMap<Int, String>()
            mockk<PreparedStatement>(relaxed = true) {
                every { setString(any(), any()) } answers {
                    bound[firstArg()] = secondArg()
                }
                every { executeQuery() } answers {
                    when {
                        "pg_class" in sql -> {
                            val name = bound[1]
                            if (name in existingTables) resultSetOf(listOf("r")) else resultSetOf()
                        }

                        sql.startsWith("SELECT version FROM ${PostgresFormat.TABLE}") -> {
                            formatQueries.incrementAndGet()
                            val version = formats[bound[1]]
                            if (version != null) resultSetOf(listOf(version)) else resultSetOf()
                        }

                        sql.startsWith("SELECT structure, version FROM ${PostgresFormat.TABLE}") -> {
                            formatQueries.incrementAndGet()
                            val matched = bound.values.mapNotNull { name -> formats[name]?.let { listOf(name, it) } }
                            resultSetOf(*matched.toTypedArray())
                        }

                        "FROM ${PostgresEventLogTables.REGISTRY}" in sql ||
                            "FROM ${PostgresTimerTables.REGISTRY}" in sql -> {
                            resultSetOf(*registeredAggregates.map { listOf(it) }.toTypedArray())
                        }

                        else -> resultSetOf()
                    }
                }
            }
        }
    }

    @Test
    fun `PostgresFormat schema under ddl none refuses a higher recorded wow_format and allows matching or absent`() {
        val table = "wow_log__shop__order"
        val higher = connectionOf(setOf(PostgresFormat.TABLE, table), mapOf(table to 2))
        assertThrownBy<IllegalStateException> {
            PostgresFormat.schema(higher, Ddl.NONE, listOf(table to 1), emptyList())
        }.hasMessageContaining("$table is stored in format 2", "reads format 1")

        val matching = connectionOf(setOf(PostgresFormat.TABLE, table), mapOf(table to 1))
        PostgresFormat.schema(matching, Ddl.NONE, listOf(table to 1), emptyList())

        val absentRecord = connectionOf(setOf(PostgresFormat.TABLE, table), emptyMap())
        PostgresFormat.schema(absentRecord, Ddl.NONE, listOf(table to 1), emptyList())

        val noFormatTable = connectionOf(setOf(table), emptyMap())
        PostgresFormat.schema(noFormatTable, Ddl.NONE, listOf(table to 1), emptyList())

        PostgresFormat.checkRecorded(matching, emptyList()).assert().isEmpty()
    }

    @Test
    fun `PostgresFormat validateRegistered handles empty list, missing wow_format, absent tables, and unrecorded tables`() {
        val table = "wow_log__shop__order"
        val emptyConn = connectionOf(emptySet(), emptyMap())
        PostgresFormat.validateRegistered(emptyConn, Ddl.VALIDATE, emptyList()).assert().isEmpty()
        PostgresFormat.validateRegistered(emptyConn, Ddl.VALIDATE, listOf(table to 1)).assert().isEmpty()

        val unrecordedWithoutFormatTable = connectionOf(setOf(table), emptyMap())
        assertThrownBy<IllegalStateException> {
            PostgresFormat.validateRegistered(unrecordedWithoutFormatTable, Ddl.VALIDATE, listOf(table to 1))
        }.hasMessageContaining("$table exists without a format record")

        val unrecordedWithFormatTable = connectionOf(setOf(PostgresFormat.TABLE, table), emptyMap())
        assertThrownBy<IllegalStateException> {
            PostgresFormat.validateRegistered(unrecordedWithFormatTable, Ddl.VALIDATE, listOf(table to 1))
        }.hasMessageContaining("$table exists without a format record")
    }

    @Test
    fun `PostgresLogCatalog register refuses dynamically discovered higher wow_format table under every ddl`() {
        val context = "shop"
        val tables = PostgresEventLogTables(context)
        val orderTable = tables.aggregate("order").base
        val futureTable = tables.aggregate("future").base

        Ddl.entries.forEach { ddl ->
            val connection = connectionOf(
                existingTables = setOf(PostgresFormat.TABLE, orderTable, futureTable),
                formats = mapOf(orderTable to 1, futureTable to 2),
                registeredAggregates = listOf("order", "future"),
            )
            val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
            val catalog = PostgresLogCatalog(dataSource, context, partitions = 1, ddl = ddl, tables = tables)

            assertThrownBy<IllegalStateException> { catalog.register(connection) }
                .hasMessageContaining("$futureTable is stored in format 2", "reads format 1")
            catalog.registered.assert().isNull()
        }
    }

    @Test
    fun `PostgresLogCatalog register caches verified format records and rechecks after forget`() {
        val context = "shop"
        val tables = PostgresEventLogTables(context)
        val orderTable = tables.aggregate("order").base
        val formatQueries = AtomicInteger()
        val connection = connectionOf(
            existingTables = setOf(PostgresFormat.TABLE, orderTable),
            formats = mapOf(orderTable to 1),
            registeredAggregates = listOf("order"),
            formatQueries = formatQueries,
        )
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val catalog = PostgresLogCatalog(dataSource, context, partitions = 1, ddl = Ddl.VALIDATE, tables = tables)

        catalog.register(connection).map { it.base }.assert().containsExactly(orderTable)
        formatQueries.get().assert().isEqualTo(1)

        // Second refresh does not re-query wow_format for already verified tables.
        catalog.register(connection).map { it.base }.assert().containsExactly(orderTable)
        formatQueries.get().assert().isEqualTo(1)

        catalog.forget("order")
        catalog.register(connection).map { it.base }.assert().containsExactly(orderTable)
        formatQueries.get().assert().isEqualTo(2)
    }

    @Test
    fun `PostgresTimerStore refuses dynamically discovered higher wow_format timer table before querying it`() {
        val context = "shop"
        val tables = PostgresTimerTables(context)
        val orderTable = tables.aggregate("order").base
        val futureTable = tables.aggregate("future").base
        val owner = AggregateType(context, "order").ref("t", "o-1")

        Ddl.entries.forEach { ddl ->
            val connection = connectionOf(
                existingTables = setOf(PostgresFormat.TABLE, orderTable, futureTable),
                formats = mapOf(orderTable to 1, futureTable to 2),
                registeredAggregates = listOf("order", "future"),
            )
            val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
            val store = PostgresTimerStore(dataSource, context, dispatcher = Dispatchers.Unconfined, ddl = ddl)

            assertThrownBy<IllegalStateException> {
                runBlocking { store.parked(owner) }
            }.hasMessageContaining("$futureTable is stored in format 2", "reads format 1")
        }
    }

    @Test
    fun `PostgresFormat schema under ddl auto skips table schema lock when current and uses creation lock only for side-records`() {
        val table = "wow_log__shop__order"
        val index = "wow_log__shop__order_ix"
        val statements = listOf(
            "CREATE TABLE IF NOT EXISTS $table (id text)",
            "CREATE INDEX IF NOT EXISTS $index ON $table (id)",
        )
        val relations = mapOf(PostgresFormat.TABLE to "r", table to "r", index to "i")
        val formats = mapOf(table to 1)
        mockkObject(PostgresKeys)
        try {
            every { PostgresKeys.check(any(), any()) } just runs

            // 1. Current schema with no create callback: takes neither table schema lock nor creation lock.
            val locksNoCallback = mutableListOf<String>()
            PostgresFormat.schema(
                schemaConnection(relations, formats, locksNoCallback),
                Ddl.AUTO,
                listOf(table to 1),
                statements,
            )
            PostgresFormat.schemaCreated(
                schemaConnection(relations, formats, locksNoCallback),
                Ddl.AUTO,
                listOf(table to 1),
                statements,
            )
            locksNoCallback.assert().isEmpty()

            // 2. Current schema with a create callback: skips table schema lock, runs under creation lock with emptySet().
            val locksWithCallback = mutableListOf<String>()
            var callbackCreated: Set<String>? = null
            PostgresFormat.schemaCreated(
                schemaConnection(relations, formats, locksWithCallback),
                Ddl.AUTO,
                listOf(table to 1),
                statements,
            ) { created -> callbackCreated = created }
            callbackCreated.assert().isEqualTo(emptySet<String>())
            locksWithCallback.none { "pg_try_advisory_lock" in it }.assert().isTrue()
            locksWithCallback.any { "pg_advisory_xact_lock" in it }.assert().isTrue()

            // 3. Current schema via schema(..., create = { ... }): invokes callback under creation lock only.
            val locksSchemaCallback = mutableListOf<String>()
            var ran = false
            PostgresFormat.schema(
                schemaConnection(relations, formats, locksSchemaCallback),
                Ddl.AUTO,
                listOf(table to 1),
                statements,
            ) { ran = true }
            ran.assert().isTrue()
            locksSchemaCallback.none { "pg_try_advisory_lock" in it }.assert().isTrue()
            locksSchemaCallback.any { "pg_advisory_xact_lock" in it }.assert().isTrue()
        } finally {
            unmockkObject(PostgresKeys)
        }
    }

    @Test
    fun `PostgresFormat schema under ddl auto takes table schema lock when an index or table is missing`() {
        val table = "wow_log__shop__order"
        val index = "wow_log__shop__order_ix"
        val statements = listOf(
            "CREATE TABLE IF NOT EXISTS $table (id text)",
            "CREATE INDEX IF NOT EXISTS $index ON $table (id)",
        )
        mockkObject(PostgresKeys)
        try {
            every { PostgresKeys.check(any(), any()) } just runs

            val locksMissingIndex = mutableListOf<String>()
            val missingIndex = schemaConnection(
                relations = mapOf(PostgresFormat.TABLE to "r", table to "r"),
                formats = mapOf(table to 1),
                lockSqls = locksMissingIndex,
            )
            PostgresFormat.schema(missingIndex, Ddl.AUTO, listOf(table to 1), statements)
            locksMissingIndex.any { "pg_try_advisory_lock" in it }.assert().isTrue()
            locksMissingIndex.any { "pg_advisory_xact_lock" in it }.assert().isTrue()

            val locksMissingTable = mutableListOf<String>()
            val relations = mutableMapOf(PostgresFormat.TABLE to "r")
            val formats = mutableMapOf<String, Int>()
            var createdTables: Set<String>? = null
            val missingTable = schemaConnection(
                relations = relations,
                formats = formats,
                lockSqls = locksMissingTable,
                onInsertFormat = { name, ver -> formats[name] = ver },
                onExecuteDdl = { sql ->
                    if ("CREATE TABLE" in sql) relations[table] = "r"
                    if ("CREATE INDEX" in sql) relations[index] = "i"
                },
            )
            PostgresFormat.schemaCreated(missingTable, Ddl.AUTO, listOf(table to 1), statements) { created ->
                createdTables = created
            }
            createdTables.assert().isEqualTo(setOf(table))
            locksMissingTable.any { "pg_try_advisory_lock" in it }.assert().isTrue()
            locksMissingTable.any { "pg_advisory_xact_lock" in it }.assert().isTrue()
        } finally {
            unmockkObject(PostgresKeys)
        }
    }

    private fun schemaConnection(
        relations: Map<String, String>,
        formats: Map<String, Int>,
        lockSqls: MutableList<String>,
        onInsertFormat: (String, Int) -> Unit = { _, _ -> },
        onExecuteDdl: (String) -> Unit = {},
    ): Connection = mockk(relaxed = true) {
        var auto = true
        every { autoCommit } answers { auto }
        every { autoCommit = any() } answers { auto = firstArg() }
        every { createStatement() } answers {
            mockk(relaxed = true) {
                every { execute(any<String>()) } answers {
                    onExecuteDdl(firstArg())
                    false
                }
            }
        }
        every { prepareStatement(any<String>()) } answers {
            val sql = firstArg<String>()
            if ("pg_try_advisory_lock" in sql || "pg_advisory_xact_lock" in sql) {
                lockSqls += sql
            }
            val strings = HashMap<Int, String>()
            val ints = HashMap<Int, Int>()
            mockk<PreparedStatement>(relaxed = true) {
                every { setString(any(), any()) } answers { strings[firstArg()] = secondArg() }
                every { setInt(any(), any()) } answers { ints[firstArg()] = secondArg() }
                every { executeUpdate() } answers {
                    if (sql.startsWith("INSERT INTO ${PostgresFormat.TABLE}")) {
                        onInsertFormat(strings.getValue(1), ints.getValue(2))
                    }
                    1
                }
                every { executeQuery() } answers {
                    when {
                        "pg_try_advisory_lock" in sql || "pg_advisory_unlock" in sql -> {
                            mockk(relaxed = true) {
                                every { next() } returnsMany listOf(true, false)
                                every { getBoolean(1) } returns true
                            }
                        }
                        "pg_class" in sql -> {
                            val name = strings[1]?.removeSurrounding("\"")
                            val kind = relations[name]
                            if (kind != null) resultSetOf(listOf(kind)) else resultSetOf()
                        }
                        sql.startsWith("SELECT version FROM ${PostgresFormat.TABLE}") -> {
                            val version = formats[strings[1]]
                            if (version != null) resultSetOf(listOf(version)) else resultSetOf()
                        }
                        else -> resultSetOf()
                    }
                }
            }
        }
    }
}
