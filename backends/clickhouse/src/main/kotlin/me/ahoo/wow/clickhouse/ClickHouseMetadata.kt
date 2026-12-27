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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.query.GenericRecord
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.databind.JsonNode

/**
 * Shared ClickHouse `system.tables` / `system.columns` metadata protocol — SQL statements, profile-hardening
 * [READ_SETTINGS], row decoders, and `Distributed` local-table resolution — with no client inside.
 *
 * Consumed by the ClickHouse Sink (`ClientStatements`), dataset query executor (`ClickHouseExecutor`), and analytics
 * catalog (`ClickHouseWarehouseCatalog`, `ClickHouseDatasetWarehouse`) so every metadata read enforces fail-closed
 * overflow/limit settings and shares one `Distributed` resolution rule ([DistributedFinal]).
 */
@InternalWowApi
object ClickHouseMetadata {
    /** `system.columns.default_kind` value for `MATERIALIZED` columns. */
    const val MATERIALIZED: String = "MATERIALIZED"

    /** Reads `(name, type)` of every column of `{database}.{table}` in definition order. */
    const val COLUMNS_SQL: String =
        "SELECT name, type FROM system.columns WHERE database = {database:String} AND table = {table:String} " +
            "ORDER BY position"

    /** Batched `(table, name, type, default_kind, comment)` query for `{database}` and `{names}` in definition order. */
    const val BATCH_COLUMNS_SQL: String =
        "SELECT table, name, type, default_kind, comment FROM system.columns " +
            "WHERE database = {database:String} AND table IN {names:Array(String)} ORDER BY table, position"

    /** Reads `(engine, engine_full)` of `{database}.{table}`. */
    const val TABLE_ENGINE_SQL: String =
        "SELECT engine, engine_full FROM system.tables WHERE database = {database:String} AND name = {table:String}"

    /** Reads `(engine, sorting_key)` of a local table `{database}.{table}` for `FINAL` sharding verification. */
    const val LOCAL_ENGINE_SQL: String =
        "SELECT engine, sorting_key FROM system.tables WHERE database = {database:String} AND name = {table:String}"

    /** Batched `(name, engine, engine_full, sorting_key, partition_key)` query for `{database}` and `{names}`. */
    const val BATCH_TABLE_STORAGE_SQL: String =
        "SELECT name, engine, engine_full, sorting_key, partition_key FROM system.tables " +
            "WHERE database = {database:String} AND name IN {names:Array(String)}"

    /** Batched full table/view snapshot query for `{database}` and `{names}`. */
    const val BATCH_SNAPSHOT_TABLES_SQL: String =
        "SELECT name, toString(uuid) AS uuid, comment, engine, engine_full, sorting_key, partition_key, " +
            "as_select, create_table_query FROM system.tables " +
            "WHERE database = {database:String} AND name IN {names:Array(String)}"

    /**
     * The `system.tables` columns that say which tables a view selects from (`as_select`, a materialized view's too) and
     * which one a materialized view writes `TO` (`create_table_query`).
     */
    const val VIEW_DEFINITION_COLUMNS: String =
        "if(engine IN ('View', 'MaterializedView'), as_select, '') AS as_select, " +
            "if(engine = 'MaterializedView', create_table_query, '') AS create_table_query"

    /**
     * Lists every table of `{databases}` the account may see, with the definition of each one whose rows are other
     * tables': a table a definition names and this does not list is hidden from the account, or gone.
     */
    const val SPREAD_TABLES_SQL: String =
        "SELECT database, name, engine, engine_full, $VIEW_DEFINITION_COLUMNS FROM system.tables " +
            "WHERE database IN {databases:Array(String)} ORDER BY database, name"

    /**
     * Profile-hardening settings sent on every `system.*` metadata read, whatever the ClickHouse user profile sets:
     * any read over a limit throws rather than silently truncating rows, and query cache plus implicit `FINAL` /
     * `limit` / `offset` / `additional_result_filter` are disabled.
     *
     * `additional_table_filters` is intentionally left alone here so Sink and dataset query accounts whose profile
     * locks row-level table filters with a setting constraint are not rejected with `SETTING_CONSTRAINT_VIOLATION`;
     * catalog reads of `wow_catalog` add it in `ClickHouseCatalogProtocol.READ_SETTINGS`.
     */
    val READ_SETTINGS: Map<String, String> = FinalReads.BASE + mapOf(
        "final" to "0",
        "additional_result_filter" to "",
    )

    /** Engine and sorting key of a local table referenced by a `Distributed` table. */
    @InternalWowApi
    data class LocalTableMeta(val engine: String, val sortingKey: String)

    /** Result of resolving a `Distributed` table's local target with three-valued visibility. */
    @InternalWowApi
    data class LocalTargetLookup(
        val database: String,
        val table: String,
        val lookup: ObjectLookup<LocalTableMeta>,
    )

    /** Builds a [QuerySettings] carrying every entry in [settings], and optionally setting [format]. */
    fun querySettings(
        format: ClickHouseFormat? = null,
        settings: Map<String, String> = READ_SETTINGS,
    ): QuerySettings = QuerySettings().apply {
        if (format != null) {
            setFormat(format)
        }
        settings.forEach { (name, value) -> serverSetting(name, value) }
    }

    /** Parameter map for single-table metadata queries (`{database}`, `{table}`). */
    fun tableParams(database: String, table: String): Map<String, Any> =
        mapOf("database" to database, "table" to table)

    /** Parameter map for batched metadata queries (`{database}`, `{names}`). */
    fun tablesParams(database: String, names: Collection<String>): Map<String, Any> =
        mapOf("database" to database, "names" to names.toList())

    /** Decodes a detailed `system.columns` [GenericRecord] row into a [ClickHouseColumn]. */
    fun decodeDetailedColumn(record: GenericRecord): ClickHouseColumn {
        val computed = record.getString("comment").takeIf { record.getString("default_kind") == MATERIALIZED }
        return ClickHouseColumn(record.getString("name"), record.getString("type"), computed)
    }

    /** Decodes a `JSONEachRow` `system.columns` `(name, type)` row into a [ClickHouseColumn]. */
    fun decodeColumn(row: JsonNode): ClickHouseColumn =
        ClickHouseColumn(row.get("name").stringValue(), row.get("type").stringValue())

    /** Decodes a `JSONEachRow` `system.tables` `(engine, sorting_key)` row into [LocalTableMeta]. */
    fun decodeLocalMeta(row: JsonNode): LocalTableMeta =
        LocalTableMeta(row.get("engine").stringValue(), row.get("sorting_key")?.stringValue().orEmpty())

    /** Builds an `EXISTS TABLE` statement for [database].[name], quoting both identifiers. */
    fun existsTableSql(database: String, name: String): String =
        "EXISTS TABLE ${ClickHouseSql.qualified(database, name)}"

    /**
     * Decodes the `result` column of a `JSONEachRow` `EXISTS TABLE` response; throws [IllegalStateException] when the
     * response does not contain exactly one row with a numeric `0` or `1` `result` field.
     */
    fun decodeExists(rows: List<JsonNode>): Boolean {
        val row = rows.singleOrNull()
            ?: error("Expected 1 row from EXISTS TABLE, got ${rows.size}.")
        val result = row.get("result")?.takeIf { it.isIntegralNumber }?.longValue()
            ?: error("Expected numeric `result` (0 or 1) from EXISTS TABLE.")
        return when (result) {
            0L -> false
            1L -> true
            else -> error("Unexpected `result` value from EXISTS TABLE: $result.")
        }
    }

    /**
     * Classifies an `EXISTS TABLE` probe [exists] into [ObjectLookup.Present] (`result == 1`), [ObjectLookup.Absent]
     * (`result == 0` or `UNKNOWN_DATABASE` code 81), or [ObjectLookup.Hidden] (`ACCESS_DENIED` code 497). Any other
     * failure or [CancellationException] is rethrown.
     */
    suspend fun existence(exists: suspend () -> Boolean): ObjectLookup<Unit> = try {
        if (exists()) ObjectLookup.Present(Unit) else ObjectLookup.Absent
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // ClickHouse client surfaces server errors in varying wrapper types.
        failure: Exception,
    ) {
        when (ClickHouseFailures.codeOf(failure)) {
            ClickHouseFailures.ACCESS_DENIED_CODE -> ObjectLookup.Hidden
            ClickHouseFailures.UNKNOWN_DATABASE_CODE -> ObjectLookup.Absent
            else -> throw failure
        }
    }

    /**
     * Distinguishes listed, absent, and grant-hidden ClickHouse objects: reads `system.tables` via [read] first; when
     * no row is returned, probes `EXISTS TABLE` via [exists] (`0` or code `81` -> [ObjectLookup.Absent], code `497` ->
     * [ObjectLookup.Hidden], `1` -> re-reads [read] once, returning [ObjectLookup.Present] if found else
     * [ObjectLookup.Hidden]). Any other failure or [CancellationException] is rethrown.
     */
    suspend fun <T : Any> lookup(
        read: suspend () -> T?,
        exists: suspend () -> Boolean,
    ): ObjectLookup<T> {
        read()?.let { return ObjectLookup.Present(it) }
        return when (existence(exists)) {
            ObjectLookup.Absent -> ObjectLookup.Absent
            ObjectLookup.Hidden -> ObjectLookup.Hidden
            is ObjectLookup.Present -> read()?.let { ObjectLookup.Present(it) } ?: ObjectLookup.Hidden
        }
    }

    /**
     * Resolves the local target of a `Distributed` table when [engine] is `Distributed` and [engineFull] names a
     * concrete local target; returns null for non-`Distributed` tables, unresolvable targets, or absent local tables.
     */
    suspend fun <T : Any> resolveLocalTarget(
        database: String,
        engine: String,
        engineFull: String,
        lookup: suspend (localDb: String, localTable: String) -> T?,
    ): T? {
        if (engine != DistributedFinal.DISTRIBUTED) return null
        val (localDb, localTable) = DistributedFinal.localTarget(database, engineFull) ?: return null
        return lookup(localDb, localTable)
    }

    /** Resolves a `Distributed` table's local target while preserving three-valued [ObjectLookup] visibility. */
    suspend fun resolveLocalLookup(
        database: String,
        engine: String,
        engineFull: String,
        lookup: suspend (localDb: String, localTable: String) -> ObjectLookup<LocalTableMeta>,
    ): LocalTargetLookup? = resolveLocalTarget(database, engine, engineFull) { localDb, localTable ->
        LocalTargetLookup(localDb, localTable, lookup(localDb, localTable))
    }

    /** Evaluates [DistributedFinal.evaluate] after resolving any `Distributed` local target via [lookup]. */
    suspend fun resolveReadVerdict(
        database: String,
        engine: String,
        engineFull: String,
        lookup: suspend (localDb: String, localTable: String) -> LocalTableMeta?,
    ): DistributedFinal.Verdict {
        val local = resolveLocalTarget(database, engine, engineFull, lookup)
        return DistributedFinal.evaluate(engine, engineFull, local?.engine, local?.sortingKey)
    }
}
