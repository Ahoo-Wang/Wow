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

import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.FIXED_LIFE
import me.ahoo.wow.postgres.PostgresFrozenSamplesFixture.OrderState
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.spi.json.WowJson
import org.postgresql.util.PGobject
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types
import java.util.Base64
import javax.sql.DataSource

/** Raw PostgreSQL DDL recording, table dumping, and lossless schema/row restoration for [PostgresFrozenSamplesTest]. */
internal object PostgresFrozenSamplesIo {
    /** Wraps [delegate] to record every persistent `CREATE ...` and `ALTER TABLE ...` DDL statement in order. */
    class DdlRecordingDataSource(private val delegate: DataSource) : DataSource by delegate {
        private val statements = LinkedHashSet<String>()

        fun recorded(): List<String> = synchronized(statements) { statements.toList() }

        override fun getConnection(): Connection = wrapConnection(delegate.connection)

        override fun getConnection(username: String?, password: String?): Connection =
            wrapConnection(delegate.getConnection(username, password))

        private fun wrapConnection(connection: Connection): Connection =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, args ->
                val result = invokeUnwrapped(connection, method, args)
                if (method.name == "createStatement" && result is Statement) {
                    wrapStatement(result)
                } else {
                    result
                }
            } as Connection

        private fun wrapStatement(statement: Statement): Statement =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(Statement::class.java),
            ) { _, method, args ->
                persistentDdlOf(method.name, args)?.let { sql ->
                    synchronized(statements) { statements += sql }
                }
                invokeUnwrapped(statement, method, args)
            } as Statement

        private fun invokeUnwrapped(target: Any, method: Method, args: Array<out Any?>?): Any? =
            try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

        private fun persistentDdlOf(methodName: String, args: Array<out Any?>?): String? {
            if (methodName != "execute" && methodName != "executeUpdate") return null
            val sql = (args?.firstOrNull() as? String)?.trim() ?: return null
            val isPersistentCreate = sql.startsWith("CREATE ", ignoreCase = true) &&
                !sql.startsWith("CREATE TEMP ", ignoreCase = true)
            val isAlter = sql.startsWith("ALTER TABLE ", ignoreCase = true)
            return sql.takeIf { isPersistentCreate || isAlter }
        }
    }

    /** Dumps every table in the current schema in deterministic table, column, and primary-key order. */
    fun dumpSchemaTables(connection: Connection, expectedState: OrderState): ObjectNode {
        val root = WowJson.mapper.createObjectNode()
        root.set("expected_state", WowJson.mapper.valueToTree(expectedState))
        val tablesNode = WowJson.mapper.createObjectNode()
        for (table in listTables(connection)) {
            val columns = tableColumns(connection, table)
            val pkColumns = primaryKeyColumns(connection, table)
            val orderClause = pkColumns.joinToString(", ") { "\"$it\"" }
            val selectColumns = columns.joinToString(", ") { "\"${it.first}\"" }
            val rowsArray = WowJson.mapper.createArrayNode()
            val sql = "SELECT $selectColumns FROM \"$table\"" +
                if (orderClause.isNotEmpty()) " ORDER BY $orderClause" else ""
            connection.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        val row = WowJson.mapper.createObjectNode()
                        columns.forEachIndexed { idx, (name, udt) ->
                            putColumnValue(row, table, name, udt, rs, idx + 1)
                        }
                        rowsArray.add(row)
                    }
                }
            }
            tablesNode.set(table, rowsArray)
        }
        root.set("tables", tablesNode)
        return root
    }

    private fun putColumnValue(
        row: ObjectNode,
        table: String,
        column: String,
        udt: String,
        rs: ResultSet,
        index: Int,
    ) {
        if (table == PostgresDatabaseLife.TABLE && column == "life") {
            row.put(column, FIXED_LIFE)
            return
        }
        when (udt) {
            "int4" -> rs.getInt(index).let { if (rs.wasNull()) row.putNull(column) else row.put(column, it) }
            "int8" -> rs.getLong(index).let { if (rs.wasNull()) row.putNull(column) else row.put(column, it) }
            "bool" -> rs.getBoolean(index).let { if (rs.wasNull()) row.putNull(column) else row.put(column, it) }
            else -> putObjectColumnValue(row, column, udt, rs, index)
        }
    }

    private fun putObjectColumnValue(
        row: ObjectNode,
        column: String,
        udt: String,
        rs: ResultSet,
        index: Int,
    ) {
        when (udt) {
            "jsonb" -> rs.getString(index)?.let { row.set(column, WowJson.mapper.readTree(it)) } ?: row.putNull(column)
            "bytea" -> rs.getBytes(index)?.let { row.put(column, Base64.getEncoder().encodeToString(it)) }
                ?: row.putNull(column)
            "_text" -> {
                val array = rs.getArray(index)
                if (array == null) {
                    row.putNull(column)
                } else {
                    val jsonArray = WowJson.mapper.createArrayNode()
                    (array.array as Array<*>).forEach { jsonArray.add(it.toString()) }
                    row.set(column, jsonArray)
                }
            }
            else -> rs.getString(index)?.let { row.put(column, it) } ?: row.putNull(column)
        }
    }

    /** Executes every semicolon-terminated DDL statement from [schemaSql] and inserts all raw rows from [records]. */
    fun restoreSchema(connection: Connection, schemaSql: String, records: JsonNode) {
        splitSqlStatements(schemaSql).forEach { ddl ->
            connection.createStatement().use { it.execute(ddl) }
        }
        val tablesNode = records.get("tables") as ObjectNode
        tablesNode.properties().forEach { (table, rowsNode) ->
            val rows = rowsNode as ArrayNode
            if (rows.isEmpty) return@forEach
            val columnTypes = tableColumns(connection, table).toMap()
            rows.forEach { rowNode ->
                val obj = rowNode as ObjectNode
                val names = obj.propertyNames().toList()
                val cols = names.joinToString(", ") { "\"$it\"" }
                val placeholders = names.joinToString(", ") { "?" }
                val sql = "INSERT INTO \"$table\" ($cols) VALUES ($placeholders)"
                connection.prepareStatement(sql).use { stmt ->
                    names.forEachIndexed { idx, name ->
                        bindColumnValue(connection, stmt, idx + 1, columnTypes.getValue(name), obj.get(name))
                    }
                    stmt.executeUpdate()
                }
            }
        }
    }

    private fun bindColumnValue(
        connection: Connection,
        stmt: PreparedStatement,
        index: Int,
        udt: String,
        value: JsonNode?,
    ) {
        if (value == null || value.isNull) {
            stmt.setNull(index, nullSqlType(udt))
            return
        }
        when (udt) {
            "int4" -> stmt.setInt(index, value.intValue())
            "int8" -> stmt.setLong(index, value.longValue())
            "bool" -> stmt.setBoolean(index, value.booleanValue())
            "jsonb" -> stmt.setObject(
                index,
                PGobject().apply {
                    type = "jsonb"
                    this.value = WowJson.mapper.writeValueAsString(value)
                },
            )
            "bytea" -> stmt.setBytes(index, Base64.getDecoder().decode(value.asString()))
            "_text" -> {
                val items = buildList { (value as ArrayNode).forEach { add(it.asString()) } }.toTypedArray()
                stmt.setArray(index, connection.createArrayOf("text", items))
            }
            else -> stmt.setString(index, value.asString())
        }
    }

    private fun nullSqlType(udt: String): Int = when (udt) {
        "int4" -> Types.INTEGER
        "int8" -> Types.BIGINT
        "bool" -> Types.BOOLEAN
        "bytea" -> Types.BINARY
        "_text" -> Types.ARRAY
        "jsonb" -> Types.OTHER
        else -> Types.VARCHAR
    }

    private fun splitSqlStatements(sql: String): List<String> {
        val cleaned = sql.lineSequence()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
        return cleaned.split(";\n")
            .map { it.trim().removeSuffix(";").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun listTables(connection: Connection): List<String> =
        connection.prepareStatement(
            "SELECT table_name FROM information_schema.tables " +
                "WHERE table_schema = current_schema() AND table_type = 'BASE TABLE' ORDER BY table_name",
        ).use { query ->
            query.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

    private fun tableColumns(connection: Connection, table: String): List<Pair<String, String>> =
        connection.prepareStatement(
            "SELECT column_name, udt_name FROM information_schema.columns " +
                "WHERE table_schema = current_schema() AND table_name = ? ORDER BY ordinal_position",
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) }
            }
        }

    private fun primaryKeyColumns(connection: Connection, table: String): List<String> =
        connection.prepareStatement(
            """
            SELECT a.attname
            FROM pg_index i
            JOIN pg_class c ON c.oid = i.indrelid
            JOIN pg_namespace n ON n.oid = c.relnamespace
            JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord) ON true
            JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum
            WHERE n.nspname = current_schema() AND c.relname = ? AND i.indisprimary
            ORDER BY k.ord
            """.trimIndent(),
        ).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
}
