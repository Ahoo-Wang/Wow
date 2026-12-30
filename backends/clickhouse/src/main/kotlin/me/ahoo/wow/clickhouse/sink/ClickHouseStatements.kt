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
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.ClickHouseFailures
import me.ahoo.wow.clickhouse.ClickHouseJsonRows
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseServerVersion
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.FinalReads
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.clickhouse.awaitResponse
import me.ahoo.wow.clickhouse.clickhouse
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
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

    /**
     * Loads a batched metadata snapshot of [names] in [database] from `system.tables` (resolving any `Distributed`
     * local tables) and `system.columns`.
     */
    suspend fun snapshot(database: String, names: Collection<String>): TableMetadataSnapshot

    /**
     * The uuid of each of [names] that `system.tables` lists in [database], in one read: none for a table or view that
     * does not exist or that the account may not see. One dropped and created again has another uuid.
     */
    suspend fun visibleUuids(database: String, names: Collection<String>): Map<String, String>

    /**
     * Hands [take] the current `FINAL` state rows of [refs] in [database]'s `_state` table [name] as they arrive, one
     * at a time and in no order, until it answers false; returns whether it took them all. Each row is
     * [ClickHouseSinkSchema.STATE_COLUMNS] as a `JSONEachRow` object, [take]'s to change; a ref the table does not hold
     * has none. The read is over, its connection given back, when this returns.
     */
    suspend fun stateRows(
        database: String,
        name: String,
        refs: Collection<AggregateRef>,
        take: (ObjectNode) -> Boolean,
    ): Boolean

    /**
     * Reads the most recent `wow_catalog` row per table written by `currentUser()` in [database] for [tables], used
     * on startup to skip redundant `wow_catalog` inserts when matching rows are already fresh.
     */
    suspend fun catalogFreshness(database: String, tables: Collection<String>): List<CatalogRowFreshness>

    /** The server version string reported by ClickHouse (`SELECT version()`), or null if unavailable. */
    suspend fun serverVersion(): String?

    /**
     * Probes `EXISTS TABLE` on [database].[name], distinguishing [ObjectLookup.Present], [ObjectLookup.Absent]
     * (`result = 0` or `UNKNOWN_DATABASE` 81), and [ObjectLookup.Hidden] (`ACCESS_DENIED` 497).
     */
    suspend fun tableExists(database: String, name: String): ObjectLookup<Unit>

    /**
     * Whether the connected ClickHouse node is itself a local shard of [cluster] (`system.clusters.is_local = 1`,
     * expanding any `{macro}` references via `system.macros`): `true` when `is_local = 1`, `false` when `system.clusters`
     * explicitly reports no local shard (coordinator-only node or unknown cluster), or `null` when unknown (`ACCESS_DENIED`
     * `497` on `system.clusters`/`system.macros`, or an unresolvable `{macro}`).
     */
    suspend fun hasLocalShard(cluster: String): Boolean?

    /**
     * Reads the newest row of [database].[name] (`_state_events` or `_state`) using a two-step read-only probe
     * (`count()` + `max(commit_time)` so ClickHouse uses `_minmax_count_projection` instead of scanning, then
     * `WHERE commit_time >= fromUnixTimestamp64Milli(...) ORDER BY commit_time DESC, version DESC LIMIT 1`),
     * optionally bounded by [maxExecutionTimeSeconds]. Returns `null` when step one reports zero rows; throws
     * [me.ahoo.wow.spi.StorageUnavailableException] when step one reports rows but step two finds none (for example
     * across a lagging replica); all ClickHouse errors propagate.
     */
    suspend fun newestStateRow(
        database: String,
        name: String,
        maxExecutionTimeSeconds: Int? = null,
    ): SampledStateRow?
}

/** Inserts the materialized `JSONEachRow` [body] into [table] deduplicated by [token]. */
internal suspend fun ClickHouseStatements.insert(table: String, body: ByteArray, token: String) =
    insert(table, token) { it.write(body) }

/**
 * The statements over a client-v2 [client]. Client-v2 executes requests synchronously on the calling thread by default,
 * so each call runs on [dispatcher] ([VirtualThreads.dispatcher] by default). ClickHouse being unavailable fails a
 * call as a [me.ahoo.wow.spi.StorageUnavailableException] ([me.ahoo.wow.clickhouse.ClickHouseFailures]).
 */
internal class ClientStatements(
    private val client: Client,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
) : ClickHouseStatements {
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

    override suspend fun serverVersion(): String? = dispatcher.clickhouse {
        client.queryAll(ClickHouseServerVersion.VERSION_QUERY, METADATA_QUERY_SETTINGS)
            .firstOrNull()?.getString("version")
    }

    override suspend fun tableExists(database: String, name: String): ObjectLookup<Unit> =
        ClickHouseMetadata.existence {
            ClickHouseMetadata.decodeExists(
                ClickHouseJsonRows.list(
                    client = client,
                    sql = ClickHouseMetadata.existsTableSql(database, name),
                    settings = ClickHouseMetadata.READ_SETTINGS,
                    dispatcher = dispatcher,
                ),
            )
        }

    override suspend fun visibleUuids(database: String, names: Collection<String>): Map<String, String> =
        dispatcher.clickhouse {
            client.queryAll(
                VISIBLE_UUIDS_SQL,
                ClickHouseMetadata.tablesParams(database, names),
                METADATA_QUERY_SETTINGS,
            ).associate { it.getString("name") to it.getString("uuid") }
        }

    override suspend fun hasLocalShard(cluster: String): Boolean? {
        if (cluster.isBlank()) return false
        return dispatcher.clickhouse {
            val resolved = expandMacros(cluster) ?: return@clickhouse null
            try {
                client.queryAll(
                    LOCAL_SHARD_SQL,
                    mapOf("cluster" to resolved),
                    METADATA_QUERY_SETTINGS,
                ).firstOrNull()?.getLong("n")?.let { it > 0L } ?: false
            } catch (
                @Suppress("TooGenericExceptionCaught")
                failure: Exception,
            ) {
                if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.ACCESS_DENIED_CODE) {
                    null
                } else {
                    throw failure
                }
            }
        }
    }

    private fun expandMacros(raw: String): String? {
        if ('{' !in raw) return raw.takeUnless { '}' in it }
        val macros = try {
            client.queryAll(MACROS_SQL, METADATA_QUERY_SETTINGS)
                .associate { it.getString("macro") to it.getString("substitution") }
        } catch (
            @Suppress("TooGenericExceptionCaught")
            failure: Exception,
        ) {
            if (ClickHouseFailures.codeOf(failure) == ClickHouseFailures.ACCESS_DENIED_CODE) {
                return null
            }
            throw failure
        }
        var expanded = raw
        macros.forEach { (name, value) -> expanded = expanded.replace("{$name}", value) }
        return expanded.takeUnless { '{' in it || '}' in it }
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

    /**
     * Reads current `_state` rows (`FINAL`, one row per aggregate under the documented `sipHash64` sharding key) for
     * [refs] in chunks of [ClientStatements.STATE_READ_BATCH], handing each row to [take] until it returns false.
     * Returns whether all rows were read; closing a cut-short statement still drains the remainder of that chunk's HTTP
     * response on the client connection, so callers that cut early should adapt [refs] size.
     */
    override suspend fun stateRows(
        database: String,
        name: String,
        refs: Collection<AggregateRef>,
        take: (ObjectNode) -> Boolean,
    ): Boolean = withFreshRead(database, name) {
        refs.chunked(STATE_READ_BATCH).all { chunk ->
            val (sql, params) = stateRowsQuery(database, name, chunk)
            ClickHouseJsonRows.each(client, sql, params, STATE_QUERY_SETTINGS, dispatcher, take)
        }
    }

    override suspend fun newestStateRow(
        database: String,
        name: String,
        maxExecutionTimeSeconds: Int?,
    ): SampledStateRow? = withFreshRead(database, name) {
        val settings = ClickHouseSinkRestoreCheck.settingsOf(maxExecutionTimeSeconds)
        val table = "$database.$name"
        val maxRows = ClickHouseJsonRows.list(
            client = client,
            sql = ClickHouseSinkRestoreCheck.maxCommitTimeSql(database, name),
            settings = settings,
            dispatcher = dispatcher,
        )
        val maxMs = maxRows.firstOrNull()?.let { ClickHouseSinkRestoreCheck.parseMaxCommitTime(it, table) }
            ?: return@withFreshRead null
        val rows = ClickHouseJsonRows.list(
            client = client,
            sql = ClickHouseSinkRestoreCheck.newestRowAtSql(database, name),
            parameters = mapOf("maxMs" to maxMs),
            settings = settings,
            dispatcher = dispatcher,
        )
        val row = rows.firstOrNull() ?: throw StorageUnavailableException(
            "Restore probe read inconsistent state for $table: max commit_time found without a matching row.",
        )
        ClickHouseSinkRestoreCheck.parseNewestStateRow(row, table)
    }

    /**
     * Runs [block] on [database].[name] with [FinalReads.FRESH_REPLICA_SETTINGS]. ClickHouse reports
     * `ALL_REPLICAS_ARE_STALE` (369) even when a remote shard's local table was dropped; a zero-row probe without
     * replica-delay settings surfaces the real missing-table error when the table is gone, and leaves genuine stale
     * replica errors untouched.
     */
    private suspend fun <T> withFreshRead(database: String, name: String, block: suspend () -> T): T = try {
        block()
    } catch (unavailable: StorageUnavailableException) {
        if (ClickHouseFailures.codeOf(unavailable) == ClickHouseFailures.ALL_REPLICAS_ARE_STALE_CODE) {
            probeMissingTable(database, name)?.let { throw it }
        }
        throw unavailable
    }

    private suspend fun probeMissingTable(database: String, name: String): Exception? = try {
        val qualified = ClickHouseSql.qualified(database, name)
        ClickHouseJsonRows.list(
            client = client,
            sql = "SELECT 1 FROM $qualified WHERE 0",
            settings = PRESENCE_PROBE_SETTINGS,
            dispatcher = dispatcher,
        )
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Rethrow fatal errors; surface only missing-table causes.
        probeFailure: Exception,
    ) {
        Fatals.fatalIn(probeFailure)?.let { throw it }
        probeFailure.takeIf {
            ClickHouseMissingObjects.isAllRemoteMissingTable(it) ||
                (!ClickHouseFailures.isUnavailable(it) && ClickHouseFailures.isMissingObject(it))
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
                val distributedTarget = distributedTargetOf(database, row.table)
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
                    distributedTarget = distributedTarget,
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

        internal const val VISIBLE_UUIDS_SQL: String =
            "SELECT name, toString(uuid) AS uuid FROM system.tables " +
                "WHERE database = {database:String} AND name IN {names:Array(String)}"

        internal const val LOCAL_SHARD_SQL: String =
            "SELECT count() AS n FROM system.clusters WHERE cluster = {cluster:String} AND is_local = 1"

        internal const val MACROS_SQL: String =
            "SELECT macro, substitution FROM system.macros"

        internal fun distributedTargetOf(database: String, row: TableRow): DistributedTarget? {
            if (row.engine != DistributedFinal.DISTRIBUTED) return null
            val (localDb, localTable) = DistributedFinal.localTarget(database, row.engineFull) ?: return null
            val rawCluster = checkNotNull(DistributedFinal.arguments(row.engineFull))[0]
            val cluster = if (rawCluster.isNotEmpty() && ClickHouseSql.isQuote(rawCluster[0])) {
                ClickHouseSql.unquote(rawCluster).orEmpty()
            } else {
                rawCluster
            }
            if (cluster.isEmpty()) return null
            return DistributedTarget(cluster, localDb, localTable)
        }

        internal suspend fun resolveEngine(
            database: String,
            row: TableRow,
            localOf: suspend (String, String) -> TableRow?,
        ): ClickHouseEngine {
            if (row.engine != DistributedFinal.DISTRIBUTED) {
                return row.engine()
            }
            val shardingKey = DistributedFinal.shardingKey(row.engineFull)
            val resolved = ClickHouseMetadata.resolveLocalTarget(database, row.engine, row.engineFull) { db, name ->
                localOf(db, name)?.let { Triple(db, name, it) }
            }
            if (resolved == null) {
                return ClickHouseEngine(
                    engine = DistributedFinal.DISTRIBUTED,
                    version = null,
                    sortingKey = "",
                    partitionKey = "",
                    ttl = null,
                    shardingKey = shardingKey,
                )
            }
            val (localDb, localName, local) = resolved
            val cluster = checkNotNull(DistributedFinal.arguments(row.engineFull))[0]
            return local.engine().copy(
                table = ClickHouseSql.qualified(localDb, localName),
                cluster = cluster,
                shardingKey = shardingKey,
            )
        }

        private val STATE_COLUMNS_SQL: String =
            ClickHouseSinkSchema.STATE_COLUMNS.joinToString(", ") { ClickHouseSql.identifier(it.name) }

        /**
         * Settings of the read of the current `_state` rows the sink decides by, from no stale replica
         * ([FinalReads.FRESH_REPLICA_SETTINGS]): what it answers is written back as if it were current.
         */
        internal val STATE_QUERY_SETTINGS: Map<String, String> =
            FinalReads.SETTINGS + FinalReads.FRESH_REPLICA_SETTINGS + ClickHouseJsonRows.SETTINGS + mapOf(
                "output_format_json_quote_64bit_integers" to "0",
                "date_time_output_format" to "simple",
                "cancel_http_readonly_queries_on_client_close" to "1",
            )

        private val PRESENCE_PROBE_SETTINGS: Map<String, String> = FinalReads.BASE + mapOf(
            "final" to "0",
            "skip_unavailable_shards" to "0",
            "cancel_http_readonly_queries_on_client_close" to "1",
        )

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
    }
}
