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
import com.clickhouse.client.api.ClientConfigProperties
import com.clickhouse.client.api.DataStreamWriter
import com.clickhouse.client.api.insert.InsertSettings
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.clickhouse.clickhouse
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.io.OutputStream

/** The aggregate [type] and [role] (`state_events`, `state`, `events`, `state_flat`) `wow_catalog` records for a table. */
internal data class CatalogOwner(val type: AggregateType, val role: String)

/** Metadata of one ClickHouse table or view from `system.tables`. */
internal data class TableSnapshot(
    val name: String,
    val uuid: String?,
    val comment: String,
    val engine: String,
    val engineFull: String,
    val sortingKey: String,
    val partitionKey: String,
    val asSelect: String,
    val createTableQuery: String,
) {
    fun toEngine(): ClickHouseEngine = ClickHouseEngine.of(engine, engineFull, sortingKey, partitionKey)
}

/** A `Distributed` table's resolved local target snapshot, with its qualified local table name and cluster. */
internal data class LocalTableSnapshot(
    val row: TableSnapshot,
    val table: String,
    val cluster: String,
)

/** Batched `system.tables` + `system.columns` snapshot for a set of tables in one database. */
internal data class DatabaseMetadata(
    val tables: Map<String, TableSnapshot>,
    val columns: Map<String, List<ClickHouseColumn>>,
    val localTables: Map<String, LocalTableSnapshot> = emptyMap(),
) {
    fun engineOf(name: String): ClickHouseEngine? {
        val row = tables[name] ?: return null
        if (row.engine != DISTRIBUTED) {
            return row.toEngine()
        }
        val local = localTables[name] ?: return null
        return local.row.toEngine().copy(table = local.table, cluster = local.cluster)
    }

    fun definitionOf(name: String): String? {
        val row = tables[name] ?: return null
        return if (row.engine != DISTRIBUTED) row.createTableQuery else localTables[name]?.row?.createTableQuery
    }

    private companion object {
        const val DISTRIBUTED = "Distributed"
    }
}

/** The few statements the Sink runs, so that its logic is tested without a server. */
internal interface ClickHouseStatements {
    /** The ClickHouse user account this connection writes as, or null when unknown. */
    val writerAccount: String? get() = null

    /**
     * Reads `system.tables` (and `system.columns` plus `Distributed` local targets when [includeColumns] is true) for
     * [names] in [database] in a batched query set. Returns null when batched snapshots are not implemented, falling
     * back to per-table calls.
     */
    suspend fun snapshot(
        database: String,
        names: Collection<String>,
        includeColumns: Boolean = true,
    ): DatabaseMetadata? = null

    /**
     * Returns true when [database]'s `wow_catalog` already holds a latest row written by the current account
     * (`writer = currentUser()`) matching `(table_uuid, fingerprint)` for every entry in [expected].
     * Implementations that cannot read `wow_catalog` return false so the Sink inserts normally.
     */
    suspend fun catalogAlreadyDescribed(
        database: String,
        expected: Map<String, Pair<String, String>>,
    ): Boolean = false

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

    /**
     * The statement [database]'s table [name] was created by and stands as now (`system.tables.create_table_query`), or
     * the local one's of a `Distributed` table; null when there is no such table the account sees.
     */
    suspend fun definition(database: String, name: String): String? = null

    /** How [database]'s materialized view [name] is defined, as `system.tables` reads it; null when absent. */
    suspend fun view(database: String, name: String): ClickHouseMaterializedView?

    /**
     * The aggregate and role `wow_catalog` records for [database]'s table or view [name] of its current uuid, or null
     * when `wow_catalog` does not exist, cannot be read, or names no single owner for it.
     */
    suspend fun catalogOwner(database: String, name: String): CatalogOwner? = null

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
    private val asyncInsert: Boolean = false,
) : ClickHouseStatements {
    override val writerAccount: String?
        get() = client.configuration[ClientConfigProperties.USER.key]?.takeIf { it.isNotBlank() }

    override suspend fun snapshot(
        database: String,
        names: Collection<String>,
        includeColumns: Boolean,
    ): DatabaseMetadata {
        val distinct = names.distinct()
        if (distinct.isEmpty()) {
            return DatabaseMetadata(emptyMap(), emptyMap())
        }
        return dispatcher.clickhouse {
            val tables = LinkedHashMap<String, TableSnapshot>(distinct.size)
            client.queryAll(
                "SELECT name, toString(uuid) AS uuid, comment, engine, engine_full, sorting_key, partition_key, " +
                    "as_select, create_table_query FROM system.tables " +
                    "WHERE database = {database:String} AND name IN {names:Array(String)}",
                mapOf<String, Any>("database" to database, "names" to distinct),
            ).forEach {
                val name = it.getString("name")
                tables[name] = TableSnapshot(
                    name = name,
                    uuid = it.getString("uuid")?.takeIf { value -> value.isNotBlank() },
                    comment = it.getString("comment").orEmpty(),
                    engine = it.getString("engine").orEmpty(),
                    engineFull = it.getString("engine_full").orEmpty(),
                    sortingKey = it.getString("sorting_key").orEmpty(),
                    partitionKey = it.getString("partition_key").orEmpty(),
                    asSelect = it.getString("as_select").orEmpty(),
                    createTableQuery = it.getString("create_table_query").orEmpty(),
                )
            }
            if (!includeColumns) {
                return@clickhouse DatabaseMetadata(tables, emptyMap())
            }
            val columns = LinkedHashMap<String, MutableList<ClickHouseColumn>>()
            client.queryAll(
                "SELECT table, name, type, default_kind, comment FROM system.columns " +
                    "WHERE database = {database:String} AND table IN {names:Array(String)} ORDER BY table, position",
                mapOf<String, Any>("database" to database, "names" to distinct),
            ).forEach {
                val table = it.getString("table")
                val computed = it.getString("comment").takeIf { _ -> it.getString("default_kind") == MATERIALIZED }
                columns.computeIfAbsent(table) { ArrayList() } +=
                    ClickHouseColumn(it.getString("name"), it.getString("type"), computed)
            }
            val localTables = resolveDistributedLocals(tables)
            DatabaseMetadata(tables, columns, localTables)
        }
    }

    private fun resolveDistributedLocals(tables: Map<String, TableSnapshot>): Map<String, LocalTableSnapshot> {
        val targets = LinkedHashMap<String, Triple<String, String, String>>()
        tables.forEach { (name, row) ->
            if (row.engine == DISTRIBUTED) {
                val args = ClickHouseEngine.arguments(DISTRIBUTED, row.engineFull)
                if (args.size >= DISTRIBUTED_ARGUMENTS) {
                    targets[name] = Triple(args[0], unquoted(args[1]), unquoted(args[2]))
                }
            }
        }
        if (targets.isEmpty()) {
            return emptyMap()
        }
        val byLocalDb = targets.values.groupBy({ it.second }, { it.third })
        val fetched = HashMap<Pair<String, String>, TableSnapshot>()
        byLocalDb.forEach { (localDb, localNames) ->
            client.queryAll(
                "SELECT name, toString(uuid) AS uuid, comment, engine, engine_full, sorting_key, partition_key, " +
                    "as_select, create_table_query FROM system.tables " +
                    "WHERE database = {database:String} AND name IN {names:Array(String)}",
                mapOf<String, Any>("database" to localDb, "names" to localNames.distinct()),
            ).forEach {
                val localName = it.getString("name")
                fetched[localDb to localName] = TableSnapshot(
                    name = localName,
                    uuid = it.getString("uuid")?.takeIf { value -> value.isNotBlank() },
                    comment = it.getString("comment").orEmpty(),
                    engine = it.getString("engine").orEmpty(),
                    engineFull = it.getString("engine_full").orEmpty(),
                    sortingKey = it.getString("sorting_key").orEmpty(),
                    partitionKey = it.getString("partition_key").orEmpty(),
                    asSelect = it.getString("as_select").orEmpty(),
                    createTableQuery = it.getString("create_table_query").orEmpty(),
                )
            }
        }
        val result = LinkedHashMap<String, LocalTableSnapshot>(targets.size)
        targets.forEach { (name, triple) ->
            val (cluster, localDb, localName) = triple
            val localRow = fetched[localDb to localName] ?: return@forEach
            result[name] = LocalTableSnapshot(
                row = localRow,
                table = "${ClickHouseSql.identifier(localDb)}.${ClickHouseSql.identifier(localName)}",
                cluster = cluster,
            )
        }
        return result
    }

    override suspend fun catalogAlreadyDescribed(
        database: String,
        expected: Map<String, Pair<String, String>>,
    ): Boolean {
        if (expected.isEmpty()) {
            return true
        }
        return dispatcher.clickhouse {
            val rows = try {
                client.queryAll(
                    "SELECT `table`, toString(table_uuid) AS table_uuid, fingerprint FROM " +
                        "${ClickHouseSql.identifier(database)}.${ClickHouseSql.identifier(ClickHouseCatalog.TABLE)} " +
                        "WHERE `database` = {database:String} AND `table` IN {tables:Array(String)} " +
                        "AND ${ClickHouseCatalog.WRITER} = currentUser() " +
                        "ORDER BY written_at DESC LIMIT 1 BY `table`",
                    mapOf<String, Any>("database" to database, "tables" to expected.keys.toList()),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                // An account with INSERT-only privilege on wow_catalog falls through to insert normally.
                @Suppress("TooGenericExceptionCaught")
                _: Exception,
            ) {
                return@clickhouse false
            }
            if (rows.size != expected.size) {
                return@clickhouse false
            }
            val actual = rows.associate {
                it.getString("table") to (it.getString("table_uuid") to it.getString("fingerprint"))
            }
            actual == expected
        }
    }

    override suspend fun execute(sql: String) {
        dispatcher.clickhouse { client.execute(sql).awaitResponse().close() }
    }

    override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
        val settings = InsertSettings()
            .setDeduplicationToken(token)
            .serverSetting(DEDUPLICATE_VIEWS, "1")
            // On a Distributed table, wait for shards to acknowledge the insert before the checkpoint advances.
            .serverSetting(INSERT_DISTRIBUTED_SYNC, "1")
            .serverSetting(MAX_PARTITIONS, "0")
            // A field the table has no column for, or no element of its named tuple, refuses the insert rather than
            // being dropped without a word, under every ddl mode; a column the row leaves out takes its default.
            .serverSetting(SKIP_UNKNOWN_FIELDS, "0")
            .serverSetting(IGNORE_UNKNOWN_TUPLE_KEYS, "0")
            .apply {
                if (asyncInsert) {
                    // Durability floor: wait_for_async_insert=1 is mandatory so checkpoints never pass un-flushed rows.
                    serverSetting(ASYNC_INSERT, "1")
                    serverSetting(WAIT_FOR_ASYNC_INSERT, "1")
                    serverSetting(ASYNC_INSERT_DEDUPLICATE, "1")
                }
            }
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
        tableUuid(database, name)
    }

    override suspend fun catalogOwner(database: String, name: String): CatalogOwner? = dispatcher.clickhouse {
        val tableUuid = tableUuid(database, name) ?: return@clickhouse null
        if (tableUuid(database, ClickHouseCatalog.TABLE) == null) {
            return@clickhouse null
        }
        val rows = try {
            client.queryAll(
                "SELECT DISTINCT context, aggregate, role FROM " +
                    "${ClickHouseSql.identifier(database)}.${ClickHouseSql.identifier(ClickHouseCatalog.TABLE)} " +
                    "WHERE `database` = {database:String} AND `table` = {name:String} AND toString(table_uuid) = {uuid:String}",
                mapOf<String, Any>("database" to database, "name" to name, "uuid" to tableUuid),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            // An unreadable wow_catalog leaves ownership unknown, never failing the look.
            @Suppress("TooGenericExceptionCaught")
            _: Exception,
        ) {
            return@clickhouse null
        }
        rows.singleOrNull()?.let {
            CatalogOwner(
                AggregateType(it.getString("context"), it.getString("aggregate")),
                it.getString("role"),
            )
        }
    }

    private fun tableUuid(database: String, name: String): String? = client.queryAll(
        "SELECT toString(uuid) AS uuid FROM system.tables WHERE database = {database:String} AND name = {name:String}",
        mapOf<String, Any>("database" to database, "name" to name),
    ).firstOrNull()?.getString("uuid")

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

    override suspend fun definition(database: String, name: String): String? =
        dispatcher.clickhouse { localOf(database, name)?.row?.definition }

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

    /** A row of `system.tables`, its engine's columns. */
    private class TableRow(
        val engine: String,
        val engineFull: String,
        val sortingKey: String,
        val partitionKey: String,
        val definition: String,
    ) {
        fun engine(): ClickHouseEngine = ClickHouseEngine.of(engine, engineFull, sortingKey, partitionKey)
    }

    private fun tableOf(database: String, name: String): TableRow? = client.queryAll(
        "SELECT engine, engine_full, sorting_key, partition_key, create_table_query FROM system.tables " +
            "WHERE database = {database:String} AND name = {name:String}",
        mapOf<String, Any>("database" to database, "name" to name),
    ).firstOrNull()?.let {
        TableRow(
            it.getString("engine"),
            it.getString("engine_full"),
            it.getString("sorting_key"),
            it.getString("partition_key"),
            it.getString("create_table_query"),
        )
    }

    /** An identifier as an engine's argument writes it: bare, or in backquotes or single quotes. */
    private fun unquoted(identifier: String): String = identifier.trim().removeSurrounding("`").removeSurrounding("'")

    companion object {
        const val DEDUPLICATE_VIEWS: String = "deduplicate_blocks_in_dependent_materialized_views"
        const val INSERT_DISTRIBUTED_SYNC: String = "insert_distributed_sync"
        const val MAX_PARTITIONS: String = "max_partitions_per_insert_block"
        const val SKIP_UNKNOWN_FIELDS: String = "input_format_skip_unknown_fields"
        const val IGNORE_UNKNOWN_TUPLE_KEYS: String = "input_format_json_ignore_unknown_keys_in_named_tuple"
        const val ASYNC_INSERT: String = "async_insert"
        const val WAIT_FOR_ASYNC_INSERT: String = "wait_for_async_insert"
        const val ASYNC_INSERT_DEDUPLICATE: String = "async_insert_deduplicate"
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
