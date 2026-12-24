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

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Single source of truth for reading and verifying ClickHouse `wow_catalog` metadata written by [ClickHouseCatalog]:
 * profile-hardening read settings, writer-keyed deduplication SQL, trustworthiness validation of
 * `writer String MATERIALIZED currentUser()` on a `ReplacingMergeTree`, and `system.grants` trust queries.
 */
@InternalWowApi
object ClickHouseCatalogProtocol {
    /** The uuid of every table of a database that gives its tables none. */
    const val NO_UUID: String = "00000000-0000-0000-0000-000000000000"

    /** The `system.tables` predicate excluding materialized views, dot-prefixed internal tables, and `wow_catalog`. */
    const val SOURCE_TABLES_FILTER: String =
        "engine != 'MaterializedView' AND name != '${ClickHouseCatalog.TABLE}' AND NOT startsWith(name, '.')"

    /** `system.tables` probe for a database's `wow_catalog` existence. */
    const val EXISTS_PROBE_SQL: String =
        "SELECT name FROM system.tables WHERE database = {database:String} AND name = '${ClickHouseCatalog.TABLE}'"

    /** `system.tables` probe for a database's `wow_catalog` engine. */
    const val ENGINE_PROBE_SQL: String =
        "SELECT engine FROM system.tables WHERE database = {database:String} AND name = '${ClickHouseCatalog.TABLE}'"

    /** `system.columns` probe for a database's `wow_catalog` columns and writer default expression. */
    const val COLUMNS_PROBE_SQL: String =
        "SELECT name, default_kind, default_expression FROM system.columns " +
            "WHERE database = {database:String} AND table = '${ClickHouseCatalog.TABLE}'"

    /** `system.grants` query listing every `INSERT` or `ALL` grant (excluding grant-option-only partial revokes). */
    const val INSERT_GRANTS_SQL: String =
        "SELECT user_name, role_name, database, `table`, column, is_partial_revoke FROM system.grants " +
            "WHERE access_type IN ('INSERT', 'ALL') AND NOT (is_partial_revoke AND grant_option)"

    /** `system.role_grants` query listing role memberships for grant evaluation. */
    const val ROLE_GRANTS_SQL: String =
        "SELECT user_name, role_name, granted_role_name FROM system.role_grants"

    /** `system.tables` query listing configured databases that currently contain a `wow_catalog` table. */
    const val CATALOG_DATABASES_SQL: String =
        "SELECT database FROM system.tables " +
            "WHERE name = '${ClickHouseCatalog.TABLE}' AND database IN {databases:Array(String)} ORDER BY database"

    private val BASE_CATALOG_COLUMNS: List<String> = listOf(
        "`database`",
        "`table`",
        "role",
        "service",
        "context",
        "aggregate",
        "ownership",
        "tenant_column",
        "owner_column",
        "space_column",
        "sensitive",
        "`references`",
        "event_revisions",
        "fingerprint",
        "columns_hash",
        "`${ClickHouseCatalog.TABLE_COLUMNS}`",
        "access",
        ClickHouseCatalog.DECLARED_PATHS,
        ClickHouseCatalog.ACCESS_ATTRIBUTES,
        ClickHouseCatalog.ACCESS_POLICY_MODE,
        ClickHouseCatalog.ACCESS_POLICY_DIGEST,
        ClickHouseCatalog.ACCESS_POLICY_RULE,
        ClickHouseCatalog.PATH_TYPES,
    )

    /**
     * Settings sent on every `wow_catalog` and `system.*` read, whatever the ClickHouse user profile sets: a read over
     * a limit fails rather than returning partial rows, query cache is disabled, `FINAL` is disabled, no implicit limit
     * or row filter is applied, and named tuples serialize as JSON objects.
     */
    val READ_SETTINGS: Map<String, String> = listOf(
        "read_overflow_mode",
        "read_overflow_mode_leaf",
        "group_by_overflow_mode",
        "sort_overflow_mode",
        "distinct_overflow_mode",
        "set_overflow_mode",
        "join_overflow_mode",
        "transfer_overflow_mode",
        "result_overflow_mode",
        "timeout_overflow_mode",
        "timeout_overflow_mode_leaf",
    ).associateWith { "throw" } + mapOf(
        "use_query_cache" to "0",
        "final" to "0",
        "limit" to "0",
        "offset" to "0",
        "additional_table_filters" to "{}",
        "additional_result_filter" to "",
        "output_format_json_named_tuples_as_objects" to "1",
    )

    internal const val MATERIALIZED: String = "MATERIALIZED"
    internal const val WRITER_EXPRESSION: String = "currentUser()"
    internal const val REPLACING_ENGINE: String = "ReplacingMergeTree"

    /** Quotes a ClickHouse SQL identifier with backticks. */
    fun identifier(name: String): String = ClickHouseSql.identifier(name)

    /**
     * Subquery returning the latest `wow_catalog` row per `(table, fingerprint, writer)` in [database].
     * Uses `LIMIT 1 BY` rather than `FINAL` so an older table ordered without `writer` never drops one account's row
     * in favour of another's; on equal `written_at`, policy rows rank ahead of default/empty access rows.
     */
    fun lastRowsSql(database: String, columns: String): String =
        "(SELECT $columns, ${ClickHouseCatalog.WRITER} FROM ${identifier(database)}.${ClickHouseCatalog.TABLE} " +
            "WHERE `database` = {database:String} " +
            "ORDER BY written_at DESC, access = '${ClickHouseCatalog.ACCESS_DEFAULT}', access = '', " +
            "table_uuid, columns_hash " +
            "LIMIT 1 BY `table`, fingerprint, ${ClickHouseCatalog.WRITER})"

    /** Query reading all latest format-1 `wow_catalog` rows for `{database}` / `{table}` (by name or table UUID). */
    fun catalogRowsSql(database: String): String {
        val plain = BASE_CATALOG_COLUMNS.joinToString()
        val lastRows = lastRowsSql(database, "$plain, format, table_uuid, written_at")
        return "SELECT $plain, ${ClickHouseCatalog.WRITER}, toString(c.table_uuid) AS table_uuid, " +
            "toString(c.written_at) AS written_at " +
            "FROM $lastRows AS c " +
            "WHERE format = ${ClickHouseCatalog.FORMAT} AND (`table` = {table:String} OR " +
            "c.table_uuid != toUUID('$NO_UUID') AND c.table_uuid IN (SELECT uuid FROM system.tables " +
            "WHERE database = {database:String} AND name = {table:String}))"
    }

    /**
     * Query reading all latest format-1 `wow_catalog` rows for `{database}` / `{table}` when the table's live UUID
     * (`{table_uuid}`) has already been fetched, avoiding an inline `system.tables` subquery.
     */
    fun catalogRowsByUuidSql(database: String): String {
        val plain = BASE_CATALOG_COLUMNS.joinToString()
        val lastRows = lastRowsSql(database, "$plain, format, table_uuid, written_at")
        return "SELECT $plain, ${ClickHouseCatalog.WRITER}, toString(c.table_uuid) AS table_uuid, " +
            "toString(c.written_at) AS written_at " +
            "FROM $lastRows AS c " +
            "WHERE format = ${ClickHouseCatalog.FORMAT} AND (`table` = {table:String} OR " +
            "(c.table_uuid != toUUID('$NO_UUID') AND c.table_uuid = toUUID({table_uuid:String})))"
    }

    /** Query summarizing per-table `wow_catalog` latest write timestamp and writer-row digest in [database]. */
    fun catalogChangesSql(database: String): String {
        val lastRows = lastRowsSql(database, "`table`, fingerprint, access, written_at")
        return "SELECT `table`, toString(max(written_at)) AS written_at, " +
            "toString(sum(cityHash64(c.${ClickHouseCatalog.WRITER}, c.fingerprint, c.access, c.written_at))) " +
            "AS `rows` " +
            "FROM $lastRows AS c GROUP BY `table`"
    }

    /**
     * Verifies that [database]'s `wow_catalog` uses a `ReplacingMergeTree` family engine and declares
     * `writer String MATERIALIZED currentUser()`; throws [IllegalStateException] otherwise.
     */
    fun verifyTrustworthy(
        database: String,
        engine: String,
        hasWriterColumn: Boolean,
        writerKind: String,
        writerExpression: String,
    ) {
        val ok = engine.endsWith(REPLACING_ENGINE) &&
            writerKind == MATERIALIZED &&
            writerExpression == WRITER_EXPRESSION
        check(ok) {
            val writer = ClickHouseCatalog.WRITER
            val found = when {
                !hasWriterColumn -> "no `$writer` column"
                writerKind.isEmpty() -> "a plain `$writer` column"
                else -> "`$writer` $writerKind $writerExpression"
            }
            "${identifier(database)}.${ClickHouseCatalog.TABLE} is not read: the analytics catalog reads one whose " +
                "`$writer` is `$MATERIALIZED $WRITER_EXPRESSION` on a $REPLACING_ENGINE, as the ClickHouse sink " +
                "creates it, and this one has $found on $engine."
        }
    }
}
