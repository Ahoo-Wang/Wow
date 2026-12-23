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

package me.ahoo.wow.postgres.query

import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.tck.DatasetAccessSourcesSpec
import me.ahoo.wow.query.tck.DatasetColumn
import me.ahoo.wow.query.tck.DatasetTable
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.sql.PreparedStatement
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Multi-source governed dataset access TCK (`__access_*` wide-table plans) on PostgreSQL. */
class PostgresDatasetAccessSourcesTest : DatasetAccessSourcesSpec() {
    private val schema: String = "tck_src_" + UUID.randomUUID().toString().replace("-", "").take(12)

    private fun ensureSchema() {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA IF NOT EXISTS \"$schema\"") }
        }
    }

    override fun createDatasetBindings(): QueryBindings<QueryDataset> {
        ensureSchema()
        return PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema = schema))
    }

    override suspend fun createTable(table: DatasetTable): ObjectNode {
        ensureSchema()
        val qualified = "\"$schema\".\"${table.name}\""
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TABLE IF EXISTS $qualified CASCADE")
                val columns = table.columns.joinToString(", ") { column ->
                    "\"${column.name}\" ${column.nativeType()}"
                }
                statement.execute("CREATE TABLE $qualified ($columns)")
            }
            if (table.rows.isNotEmpty()) {
                val names = table.columns.joinToString(", ") { "\"${it.name}\"" }
                val placeholders = table.columns.joinToString(", ") { "?" }
                connection.prepareStatement("INSERT INTO $qualified ($names) VALUES ($placeholders)").use { insert ->
                    table.rows.forEach { row ->
                        table.columns.forEachIndexed { index, column ->
                            bind(insert, index + 1, column, row[column.name])
                        }
                        insert.addBatch()
                    }
                    insert.executeBatch()
                }
            }
        }
        return WowJson.mapper.createObjectNode().put("table", "$schema.${table.name}")
    }

    private fun DatasetColumn.nativeType(): String {
        val base = when (type) {
            DatasetColumn.Type.STRING -> "text"
            DatasetColumn.Type.INTEGER -> "bigint"
            DatasetColumn.Type.FLOAT -> "double precision"
            DatasetColumn.Type.FLOAT32 -> "real"
            DatasetColumn.Type.DECIMAL -> "numeric(18, 2)"
            DatasetColumn.Type.BOOLEAN -> "boolean"
            DatasetColumn.Type.DATE -> "timestamptz"
            DatasetColumn.Type.STRING_ARRAY -> "text[]"
        }
        return if (nullable) base else "$base NOT NULL"
    }

    private fun bind(statement: PreparedStatement, index: Int, column: DatasetColumn, value: Any?) {
        if (value == null) {
            statement.setNull(index, sqlTypeOf(column.type))
            return
        }
        when (value) {
            is String -> statement.setString(index, value)
            is Boolean -> statement.setBoolean(index, value)
            is Long -> statement.setLong(index, value)
            is Int -> statement.setLong(index, value.toLong())
            is Double -> statement.setDouble(index, value)
            is Float -> statement.setDouble(index, value.toDouble())
            is BigDecimal -> statement.setBigDecimal(index, value)
            is Instant -> statement.setObject(index, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
            is List<*> -> statement.setArray(
                index,
                statement.connection.createArrayOf("text", value.toTypedArray()),
            )
            else -> error("Unsupported TCK value [$value].")
        }
    }

    private fun sqlTypeOf(type: DatasetColumn.Type): Int = when (type) {
        DatasetColumn.Type.STRING -> Types.VARCHAR
        DatasetColumn.Type.INTEGER -> Types.BIGINT
        DatasetColumn.Type.FLOAT -> Types.DOUBLE
        DatasetColumn.Type.FLOAT32 -> Types.REAL
        DatasetColumn.Type.DECIMAL -> Types.NUMERIC
        DatasetColumn.Type.BOOLEAN -> Types.BOOLEAN
        DatasetColumn.Type.DATE -> Types.TIMESTAMP_WITH_TIMEZONE
        DatasetColumn.Type.STRING_ARRAY -> Types.ARRAY
    }
}
