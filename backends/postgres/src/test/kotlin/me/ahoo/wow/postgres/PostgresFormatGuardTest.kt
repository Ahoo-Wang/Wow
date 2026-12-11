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
}
