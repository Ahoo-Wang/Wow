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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.clickhouse.clickhouse
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.io.OutputStream

/**
 * Summary of the latest `wow_catalog` row written by `currentUser()` for one [table]: its [format], [tableUuid],
 * [fingerprint], and server-computed [ageMs] since `written_at`.
 */
internal data class CatalogRowFreshness(
    val table: String,
    val format: Long,
    val tableUuid: String,
    val fingerprint: String,
    val ageMs: Long,
)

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

    /**
     * Whether [database]'s table or view [name] exists according to `EXISTS TABLE`. Unlike `system.tables` (which
     * hides objects the account has no grant on), `EXISTS TABLE` refuses ungranted objects with `ACCESS_DENIED` (497),
     * which counts as present; `UNKNOWN_DATABASE` (81) and `result = 0` count as absent.
     */
    suspend fun tableExists(database: String, name: String): Boolean = comment(database, name) != null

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

    /**
     * Reads the most recent `wow_catalog` row per table written by `currentUser()` in [database] for [tables], used
     * on startup to skip redundant `wow_catalog` inserts when matching rows are already fresh.
     */
    suspend fun catalogFreshness(database: String, tables: Collection<String>): List<CatalogRowFreshness> =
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
            ClickHouseMetadata.DETAILED_COLUMNS_SQL,
            ClickHouseMetadata.tableParams(database, name),
            METADATA_QUERY_SETTINGS,
        ).map(ClickHouseMetadata::decodeDetailedColumn)
    }

    override suspend fun uuid(database: String, name: String): String? = dispatcher.clickhouse {
        client.queryAll(
            ClickHouseMetadata.TABLE_UUID_SQL,
            ClickHouseMetadata.tableParams(database, name),
            METADATA_QUERY_SETTINGS,
        ).firstOrNull()?.getString("uuid")
    }

    override suspend fun comment(database: String, name: String): String? = dispatcher.clickhouse {
        client.queryAll(
            ClickHouseMetadata.TABLE_COMMENT_SQL,
            ClickHouseMetadata.tableParams(database, name),
            METADATA_QUERY_SETTINGS,
        ).firstOrNull()?.getString("comment")
    }

    override suspend fun tableExists(database: String, name: String): Boolean {
        val sql = "EXISTS TABLE ${ClickHouseSql.identifier(database)}.${ClickHouseSql.identifier(name)}"
        return try {
            dispatcher.clickhouse {
                client.queryAll(sql, METADATA_QUERY_SETTINGS).firstOrNull()?.getLong("result")?.let { it != 0L } == true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            // ACCESS_DENIED (497) means the account lacks visibility, not that the object is absent;
            // UNKNOWN_DATABASE (81) means the database itself was dropped, so the object is absent.
            @Suppress("TooGenericExceptionCaught")
            error: Exception,
        ) {
            when (ClickHouseFailures.codeOf(error)) {
                ClickHouseFailures.ACCESS_DENIED_CODE -> true
                ClickHouseFailures.UNKNOWN_DATABASE_CODE -> false
                else -> throw error
            }
        }
    }

    override suspend fun serverVersion(): String? = dispatcher.clickhouse {
        client.queryAll(ClickHouseServerVersion.VERSION_QUERY, METADATA_QUERY_SETTINGS)
            .firstOrNull()?.getString("version")
    }

    override suspend fun catalogFreshness(
        database: String,
        tables: Collection<String>,
    ): List<CatalogRowFreshness> {
        if (tables.isEmpty()) {
            return emptyList()
        }
        return dispatcher.clickhouse {
            client.queryAll(
                ClickHouseCatalogProtocol.catalogFreshnessSql(database),
                ClickHouseMetadata.tablesParams(database, tables),
                CATALOG_QUERY_SETTINGS,
            ).map {
                CatalogRowFreshness(
                    table = it.getString("table"),
                    format = it.getLong("format"),
                    tableUuid = it.getString("table_uuid"),
                    fingerprint = it.getString("fingerprint"),
                    ageMs = it.getLong("age_ms"),
                )
            }
        }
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
        val found = tableOf(database, name) ?: return@clickhouse null
        resolveEngine(database, found, ::tableOf)
    }

    override suspend fun view(database: String, name: String): ClickHouseMaterializedView? = dispatcher.clickhouse {
        client.queryAll(
            ClickHouseMetadata.TABLE_VIEW_SQL,
            ClickHouseMetadata.tableParams(database, name),
            METADATA_QUERY_SETTINGS,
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
                objects[name] = TableObjectMetadata(
                    name = name,
                    uuid = row.uuid,
                    comment = row.comment,
                    columns = columnsByTable[name].orEmpty(),
                    engine = resolveEngine(database, row.table) { localDb, localName -> locals[localDb to localName] },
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
            ClickHouseMetadata.BATCH_SNAPSHOT_TABLES_SQL,
            ClickHouseMetadata.tablesParams(database, names),
            METADATA_QUERY_SETTINGS,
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
            ClickHouseMetadata.BATCH_COLUMNS_SQL,
            ClickHouseMetadata.tablesParams(database, names),
            METADATA_QUERY_SETTINGS,
        ).forEach {
            result.computeIfAbsent(it.getString("table")) { ArrayList() }
                .add(ClickHouseMetadata.decodeDetailedColumn(it))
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
            if (row.engine != DistributedFinal.DISTRIBUTED) continue
            val (localDb, localName) = DistributedFinal.localTarget(database, row.table.engineFull) ?: continue
            val key = localDb to localName
            val existing = if (localDb == database) tableRows[localName]?.table else null
            if (existing != null) {
                locals[key] = existing
            } else {
                missingByDb.computeIfAbsent(localDb) { LinkedHashSet() }.add(localName)
            }
        }
        for ((localDb, localNames) in missingByDb) {
            client.queryAll(
                ClickHouseMetadata.BATCH_TABLE_STORAGE_SQL,
                ClickHouseMetadata.tablesParams(localDb, localNames),
                METADATA_QUERY_SETTINGS,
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

    private fun resolveEngine(
        database: String,
        row: TableRow,
        localOf: (String, String) -> TableRow?,
    ): ClickHouseEngine = Companion.resolveEngine(database, row, localOf)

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
    internal class TableRow(
        val engine: String,
        val engineFull: String,
        val sortingKey: String,
        val partitionKey: String,
    ) {
        fun engine(): ClickHouseEngine = ClickHouseEngine.of(engine, engineFull, sortingKey, partitionKey)
    }

    private fun tableOf(database: String, name: String): TableRow? = client.queryAll(
        ClickHouseMetadata.TABLE_STORAGE_SQL,
        ClickHouseMetadata.tableParams(database, name),
        METADATA_QUERY_SETTINGS,
    ).firstOrNull()?.let {
        TableRow(
            it.getString("engine"),
            it.getString("engine_full"),
            it.getString("sorting_key"),
            it.getString("partition_key"),
        )
    }

    companion object {
        const val DEDUPLICATE_VIEWS: String = "deduplicate_blocks_in_dependent_materialized_views"
        const val INSERT_DISTRIBUTED_SYNC: String = "insert_distributed_sync"
        const val WAIT_FOR_ASYNC_INSERT: String = "wait_for_async_insert"
        const val MAX_PARTITIONS: String = "max_partitions_per_insert_block"
        const val SKIP_UNKNOWN_FIELDS: String = "input_format_skip_unknown_fields"
        const val IGNORE_UNKNOWN_TUPLE_KEYS: String = "input_format_json_ignore_unknown_keys_in_named_tuple"

        /** Profile-hardening settings applied to every `system.*` metadata query run by [ClientStatements]. */
        internal val METADATA_QUERY_SETTINGS: QuerySettings = ClickHouseMetadata.querySettings()

        /** Profile-hardening settings applied to `wow_catalog` freshness probes, including empty `additional_table_filters`. */
        internal val CATALOG_QUERY_SETTINGS: QuerySettings = ClickHouseCatalogProtocol.querySettings()

        /** Maximum `(tenant_id, aggregate_id)` pairs queried per `SELECT ... FINAL` round-trip. */
        internal const val STATE_READ_BATCH: Int = 64

        internal fun resolveEngine(
            database: String,
            row: TableRow,
            localOf: (String, String) -> TableRow?,
        ): ClickHouseEngine {
            if (row.engine != DistributedFinal.DISTRIBUTED) {
                return row.engine()
            }
            val shardingKey = DistributedFinal.shardingKey(row.engineFull)
            val target = DistributedFinal.localTarget(database, row.engineFull)
            val local = target?.let { (localDb, localName) -> localOf(localDb, localName) }
            if (target == null || local == null) {
                return ClickHouseEngine(
                    engine = DistributedFinal.DISTRIBUTED,
                    version = null,
                    sortingKey = "",
                    partitionKey = "",
                    ttl = null,
                    shardingKey = shardingKey,
                )
            }
            val (localDb, localName) = target
            val cluster = checkNotNull(DistributedFinal.arguments(row.engineFull))[0]
            return local.engine().copy(
                table = "${ClickHouseSql.identifier(localDb)}.${ClickHouseSql.identifier(localName)}",
                cluster = cluster,
                shardingKey = shardingKey,
            )
        }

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
