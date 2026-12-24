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

package me.ahoo.wow.clickhouse.sink

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.DataStreamWriter
import com.clickhouse.client.api.insert.InsertSettings
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.clickhouse.clickhouse
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.io.OutputStream

/** The few statements the Sink runs, so that its logic is tested without a server. */
internal interface ClickHouseStatements {
    /** Runs the DDL statement [sql]. */
    suspend fun execute(sql: String)

    /**
     * Inserts the `JSONEachRow` payload written by [write] into [table] (quoted, in its database) as one insert
     * deduplicated by [token] (`insert_deduplication_token`), through the materialized views too
     * (`deduplicate_blocks_in_dependent_materialized_views`). The insert may touch any number of the tables' monthly
     * partitions (`max_partitions_per_insert_block` 0): an imported history replayed from its start mixes commits of
     * many years in one batch, which ClickHouse's default of 100 would refuse with the code it also answers for too
     * many parts, so the Sink would pause and retry the same batch for good. A batch holds at most the Sink's batch
     * size of rows, so no insert touches more months than that. An insert that spans many months writes a part of each
     * partitioned table for each of them, which merges fold into the parts already there.
     */
    suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit)

    /** Inserts the materialized `JSONEachRow` [body] into [table] deduplicated by [token]. */
    suspend fun insert(table: String, body: ByteArray, token: String) = insert(table, token) { it.write(body) }

    /**
     * The columns of [database]'s table or view [name], in order, a computed one (`MATERIALIZED`) with its comment
     * ([ClickHouseColumn.computed]); empty when there is none.
     */
    suspend fun columns(database: String, name: String): List<ClickHouseColumn>

    /** The `system.tables.uuid` of [database]'s table or view [name]; null when there is none the account sees. */
    suspend fun uuid(database: String, name: String): String?

    /** The comment of [database]'s table or view [name], empty when it has none; null when there is no such one. */
    suspend fun comment(database: String, name: String): String?

    /** How [database]'s table [name] keeps its rows, as `system.tables` reads it; null when there is no such one. */
    suspend fun engine(database: String, name: String): ClickHouseEngine?

    /** How [database]'s materialized view [name] is defined, as `system.tables` reads it; null when absent. */
    suspend fun view(database: String, name: String): ClickHouseMaterializedView?

    /** The server version string reported by ClickHouse (`SELECT version()`), or null if unavailable. */
    suspend fun serverVersion(): String? = null

    /**
     * Reads the current `FINAL` state rows of [refs] from [database]'s `_state` table [name], projecting
     * [ClickHouseSinkSchema.STATE_COLUMNS] as `JSONEachRow` objects; refs absent from the table are omitted.
     */
    suspend fun stateRows(database: String, name: String, refs: Collection<AggregateRef>): List<ObjectNode> =
        emptyList()
}

/**
 * The statements over a client-v2 [client]. Client-v2 executes requests synchronously on the calling thread by default,
 * so each call runs on [dispatcher] ([VirtualThreads.dispatcher] by default). ClickHouse being unavailable fails a
 * call as a [me.ahoo.wow.spi.StorageUnavailableException] ([me.ahoo.wow.clickhouse.ClickHouseFailures]).
 */
internal class ClientStatements(
    private val client: Client,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
) : BatchedClickHouseStatements {
    override suspend fun execute(sql: String) {
        dispatcher.clickhouse { client.execute(sql).awaitResponse().close() }
    }

    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
        val settings = InsertSettings()
            .setDeduplicationToken(token)
            .serverSetting(DEDUPLICATE_VIEWS, "1")
            // On a Distributed table, wait for shards to acknowledge the insert before the checkpoint advances.
            .serverSetting(INSERT_DISTRIBUTED_SYNC, "1")
            // When the sink's user has async_insert = 1, wait for the flush to a part before the checkpoint advances.
            .serverSetting(WAIT_FOR_ASYNC_INSERT, "1")
            .serverSetting(MAX_PARTITIONS, "0")
            // A field the table has no column for, or no element of its named tuple, refuses the insert rather than
            // being dropped without a word, under every ddl mode; a column the row leaves out takes its default.
            .serverSetting(SKIP_UNKNOWN_FIELDS, "0")
            .serverSetting(IGNORE_UNKNOWN_TUPLE_KEYS, "0")
        dispatcher.clickhouse {
            client.insert(table, DataStreamWriter { output -> write(output) }, ClickHouseFormat.JSONEachRow, settings)
                .awaitResponse()
                .close()
        }
    }

    override suspend fun columns(database: String, name: String): List<ClickHouseColumn> = dispatcher.clickhouse {
        client.queryAll(
            "SELECT name, type, default_kind, comment FROM system.columns " +
                "WHERE database = {database:String} AND table = {name:String} ORDER BY position",
            mapOf<String, Any>("database" to database, "name" to name),
        ).map {
            val computed = it.getString("comment").takeIf { _ -> it.getString("default_kind") == MATERIALIZED }
            ClickHouseColumn(it.getString("name"), it.getString("type"), computed)
        }
    }

    override suspend fun uuid(database: String, name: String): String? = dispatcher.clickhouse {
        client.queryAll(
            "SELECT toString(uuid) AS uuid FROM system.tables WHERE database = {database:String} AND name = {name:String}",
            mapOf<String, Any>("database" to database, "name" to name),
        ).firstOrNull()?.getString("uuid")
    }

    override suspend fun comment(database: String, name: String): String? = dispatcher.clickhouse {
        client.queryAll(
            "SELECT comment FROM system.tables WHERE database = {database:String} AND name = {name:String}",
            mapOf<String, Any>("database" to database, "name" to name),
        ).firstOrNull()?.getString("comment")
    }

    override suspend fun serverVersion(): String? = dispatcher.clickhouse {
        client.queryAll(ClickHouseServerVersion.VERSION_QUERY).firstOrNull()?.getString("version")
    }

    override suspend fun stateRows(database: String, name: String, refs: Collection<AggregateRef>): List<ObjectNode> {
        if (refs.isEmpty()) {
            return emptyList()
        }
        return dispatcher.clickhouse {
            val rows = ArrayList<ObjectNode>(refs.size)
            refs.chunked(STATE_READ_BATCH).forEach { chunk ->
                val (sql, params) = stateRowsQuery(database, name, chunk)
                client.query(sql, params, STATE_QUERY_SETTINGS).awaitResponse().use { response ->
                    response.inputStream.bufferedReader(Charsets.UTF_8).lineSequence()
                        .filter(String::isNotBlank)
                        .forEach { line -> rows += parseStateRow(line) }
                }
            }
            rows
        }
    }

    override suspend fun engine(database: String, name: String): ClickHouseEngine? = dispatcher.clickhouse {
        localOf(database, name)?.let { it.row.engine().copy(table = it.table, cluster = it.cluster) }
    }

    /** A table as it keeps its rows: the local [table] on [cluster] of a `Distributed` one, else the table itself. */
    private class LocalTable(val row: TableRow, val table: String? = null, val cluster: String? = null)

    private fun localOf(database: String, name: String): LocalTable? {
        val found = tableOf(database, name) ?: return null
        if (found.engine != DISTRIBUTED) {
            return LocalTable(found)
        }
        // A Distributed table in front of a local one: Distributed('<cluster>', <database>, <table>[, <sharding key>]).
        val (cluster, localDatabase, localTable) =
            ClickHouseEngine.arguments(DISTRIBUTED, found.engineFull).takeIf { it.size >= DISTRIBUTED_ARGUMENTS }
                ?: return null
        val localDb = unquoted(localDatabase)
        val localName = unquoted(localTable)
        val local = tableOf(localDb, localName) ?: return null
        return LocalTable(
            local,
            table = "${ClickHouseSql.identifier(localDb)}.${ClickHouseSql.identifier(localName)}",
            cluster = cluster,
        )
    }

    override suspend fun view(database: String, name: String): ClickHouseMaterializedView? = dispatcher.clickhouse {
        client.queryAll(
            "SELECT engine, as_select, create_table_query FROM system.tables " +
                "WHERE database = {database:String} AND name = {name:String}",
            mapOf<String, Any>("database" to database, "name" to name),
        ).firstOrNull()?.let {
            ClickHouseMaterializedView.of(
                database = database,
                engine = it.getString("engine"),
                asSelect = it.getString("as_select"),
                createTableQuery = it.getString("create_table_query"),
            )
        }
    }

    override suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot {
        val queried = names.toCollection(LinkedHashSet())
        if (queried.isEmpty()) {
            return TableMetadataSnapshot.empty(database, queried)
        }
        return dispatcher.clickhouse {
            val tableRows = snapshotTables(database, queried.toList())
            if (tableRows.isEmpty()) {
                return@clickhouse TableMetadataSnapshot.empty(database, queried)
            }
            val locals = resolveDistributedLocals(database, tableRows)
            val columnsByTable = snapshotColumns(database, tableRows.keys.toList())
            val objects = LinkedHashMap<String, TableObjectMetadata>(tableRows.size)
            for ((name, row) in tableRows) {
                val resolved = resolveLocal(row, locals)
                objects[name] = TableObjectMetadata(
                    name = name,
                    uuid = row.uuid,
                    comment = row.comment,
                    columns = columnsByTable[name].orEmpty(),
                    engine = resolved?.let { it.row.engine().copy(table = it.table, cluster = it.cluster) },
                    view = ClickHouseMaterializedView.of(
                        database = database,
                        engine = row.engine,
                        asSelect = row.asSelect,
                        createTableQuery = row.createTableQuery,
                    ),
                )
            }
            TableMetadataSnapshot(database, objects, queried)
        }
    }

    private fun snapshotTables(database: String, names: List<String>): Map<String, SnapshotTableRow> {
        val result = LinkedHashMap<String, SnapshotTableRow>(names.size)
        client.queryAll(
            "SELECT name, toString(uuid) AS uuid, comment, engine, engine_full, sorting_key, partition_key, " +
                "as_select, create_table_query FROM system.tables " +
                "WHERE database = {database:String} AND name IN {names:Array(String)}",
            mapOf<String, Any>("database" to database, "names" to names),
        ).forEach {
            val name = it.getString("name")
            result[name] = SnapshotTableRow(
                uuid = it.getString("uuid"),
                comment = it.getString("comment"),
                asSelect = it.getString("as_select"),
                createTableQuery = it.getString("create_table_query"),
                table = TableRow(
                    it.getString("engine"),
                    it.getString("engine_full"),
                    it.getString("sorting_key"),
                    it.getString("partition_key"),
                ),
            )
        }
        return result
    }

    private fun snapshotColumns(database: String, names: List<String>): Map<String, List<ClickHouseColumn>> {
        val result = LinkedHashMap<String, MutableList<ClickHouseColumn>>(names.size)
        client.queryAll(
            "SELECT table, name, type, default_kind, comment FROM system.columns " +
                "WHERE database = {database:String} AND table IN {names:Array(String)} ORDER BY table, position",
            mapOf<String, Any>("database" to database, "names" to names),
        ).forEach {
            val table = it.getString("table")
            val computed = it.getString("comment").takeIf { _ -> it.getString("default_kind") == MATERIALIZED }
            result.computeIfAbsent(table) { ArrayList() }
                .add(ClickHouseColumn(it.getString("name"), it.getString("type"), computed))
        }
        return result
    }

    private fun resolveDistributedLocals(
        database: String,
        tableRows: Map<String, SnapshotTableRow>,
    ): Map<Pair<String, String>, TableRow> {
        val locals = LinkedHashMap<Pair<String, String>, TableRow>()
        val missingByDb = LinkedHashMap<String, LinkedHashSet<String>>()
        for (row in tableRows.values) {
            if (row.engine != DISTRIBUTED) continue
            val target = distributedTarget(row.table.engineFull) ?: continue
            val key = target.localDb to target.localName
            val existing = if (target.localDb == database) tableRows[target.localName]?.table else null
            if (existing != null) {
                locals[key] = existing
            } else {
                missingByDb.computeIfAbsent(target.localDb) { LinkedHashSet() }.add(target.localName)
            }
        }
        for ((localDb, localNames) in missingByDb) {
            client.queryAll(
                "SELECT name, engine, engine_full, sorting_key, partition_key FROM system.tables " +
                    "WHERE database = {database:String} AND name IN {names:Array(String)}",
                mapOf<String, Any>("database" to localDb, "names" to localNames.toList()),
            ).forEach {
                locals[localDb to it.getString("name")] = TableRow(
                    it.getString("engine"),
                    it.getString("engine_full"),
                    it.getString("sorting_key"),
                    it.getString("partition_key"),
                )
            }
        }
        return locals
    }

    private fun resolveLocal(
        row: SnapshotTableRow,
        locals: Map<Pair<String, String>, TableRow>,
    ): LocalTable? {
        if (row.engine != DISTRIBUTED) {
            return LocalTable(row.table)
        }
        val target = distributedTarget(row.table.engineFull) ?: return null
        val local = locals[target.localDb to target.localName] ?: return null
        return LocalTable(
            local,
            table = "${ClickHouseSql.identifier(target.localDb)}.${ClickHouseSql.identifier(target.localName)}",
            cluster = target.cluster,
        )
    }

    private class DistributedTarget(val cluster: String, val localDb: String, val localName: String)

    private fun distributedTarget(engineFull: String): DistributedTarget? {
        val args = ClickHouseEngine.arguments(DISTRIBUTED, engineFull).takeIf { it.size >= DISTRIBUTED_ARGUMENTS }
            ?: return null
        return DistributedTarget(args[0], unquoted(args[1]), unquoted(args[2]))
    }

    private class SnapshotTableRow(
        val uuid: String,
        val comment: String,
        val asSelect: String,
        val createTableQuery: String,
        val table: TableRow,
    ) {
        val engine: String get() = table.engine
    }

    /** A row of `system.tables`, its engine's columns. */
    private class TableRow(
        val engine: String,
        val engineFull: String,
        val sortingKey: String,
        val partitionKey: String,
    ) {
        fun engine(): ClickHouseEngine = ClickHouseEngine.of(engine, engineFull, sortingKey, partitionKey)
    }

    private fun tableOf(database: String, name: String): TableRow? = client.queryAll(
        "SELECT engine, engine_full, sorting_key, partition_key FROM system.tables " +
            "WHERE database = {database:String} AND name = {name:String}",
        mapOf<String, Any>("database" to database, "name" to name),
    ).firstOrNull()?.let {
        TableRow(
            it.getString("engine"),
            it.getString("engine_full"),
            it.getString("sorting_key"),
            it.getString("partition_key"),
        )
    }

    /** An identifier as an engine's argument writes it: bare, or in backquotes or single quotes. */
    private fun unquoted(identifier: String): String = identifier.trim().removeSurrounding("`").removeSurrounding("'")

    companion object {
        const val DEDUPLICATE_VIEWS: String = "deduplicate_blocks_in_dependent_materialized_views"
        const val INSERT_DISTRIBUTED_SYNC: String = "insert_distributed_sync"
        const val WAIT_FOR_ASYNC_INSERT: String = "wait_for_async_insert"
        const val MAX_PARTITIONS: String = "max_partitions_per_insert_block"
        const val SKIP_UNKNOWN_FIELDS: String = "input_format_skip_unknown_fields"
        const val IGNORE_UNKNOWN_TUPLE_KEYS: String = "input_format_json_ignore_unknown_keys_in_named_tuple"
        private const val MATERIALIZED = "MATERIALIZED"
        private const val DISTRIBUTED = "Distributed"

        /** The cluster, the database and the table a `Distributed` engine names first. */
        private const val DISTRIBUTED_ARGUMENTS = 3

        /** Maximum `(tenant_id, aggregate_id)` pairs queried per `SELECT ... FINAL` round-trip. */
        internal const val STATE_READ_BATCH: Int = 64

        private val STATE_COLUMNS_SQL: String =
            ClickHouseSinkSchema.STATE_COLUMNS.joinToString(", ") { ClickHouseSql.identifier(it.name) }

        internal val STATE_QUERY_SETTINGS: QuerySettings = QuerySettings()
            .setFormat(ClickHouseFormat.JSONEachRow)
            .serverSetting("output_format_json_quote_64bit_integers", "0")
            .serverSetting("date_time_output_format", "simple")
            .serverSetting("http_write_exception_in_output_format", "0")
            .serverSetting("cancel_http_readonly_queries_on_client_close", "1")
            .apply { FinalReads.SETTINGS.forEach { (name, value) -> serverSetting(name, value) } }

        /** Parameterized `SELECT ... FINAL` statement reading [ClickHouseSinkSchema.STATE_COLUMNS] for [refs]. */
        internal fun stateRowsQuery(
            database: String,
            name: String,
            refs: List<AggregateRef>,
        ): Pair<String, Map<String, Any>> {
            val qualified = "${ClickHouseSql.identifier(database)}.${ClickHouseSql.identifier(name)}"
            if (refs.size == 1) {
                val ref = refs.single()
                return "SELECT $STATE_COLUMNS_SQL FROM $qualified FINAL " +
                    "WHERE tenant_id = {t0:String} AND aggregate_id = {a0:String}" to
                    mapOf("t0" to ref.tenantId, "a0" to ref.id)
            }
            val params = LinkedHashMap<String, Any>(refs.size * 2)
            val tuples = refs.indices.joinToString(", ") { index ->
                val ref = refs[index]
                params["t$index"] = ref.tenantId
                params["a$index"] = ref.id
                "({t$index:String}, {a$index:String})"
            }
            return "SELECT $STATE_COLUMNS_SQL FROM $qualified FINAL " +
                "WHERE (tenant_id, aggregate_id) IN ($tuples)" to params
        }

        /** Parses one `JSONEachRow` line returned by [stateRows], rejecting mid-stream server error text. */
        internal fun parseStateRow(line: String): ObjectNode {
            check(line.startsWith('{')) { "Unexpected ClickHouse state row: $line" }
            return WowJson.mapper.readTree(line) as? ObjectNode
                ?: error("Unexpected ClickHouse state row: $line")
        }
    }
}
