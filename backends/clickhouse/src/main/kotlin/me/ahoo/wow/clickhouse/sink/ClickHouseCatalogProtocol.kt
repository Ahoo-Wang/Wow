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

import com.clickhouse.client.api.query.QuerySettings
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.ClickHouseMetadata
import me.ahoo.wow.clickhouse.ClickHouseSql
import me.ahoo.wow.clickhouse.DistributedFinal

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
     * Outer projection for `catalogRowsSql` / `catalogRowsByUuidSql`: casts `event_revisions` from
     * `Map(String, UInt32)` to `Array(Tuple(String, UInt32))` so writer-controlled event names serialize as JSON string
     * values rather than JSON object property names (avoiding Jackson's 50,000-char property-name length limit).
     */
    private val CATALOG_ROW_PROJECTION: List<String> = BASE_CATALOG_COLUMNS.map { column ->
        if (column == "event_revisions") {
            "CAST(event_revisions AS Array(Tuple(String, UInt32))) AS event_revisions"
        } else {
            column
        }
    }

    /**
     * Settings sent on every analytics catalog read of `wow_catalog`, `system.*`, and dataset views: extends
     * [ClickHouseMetadata.READ_SETTINGS] with `additional_table_filters` (so no profile row filter can hide
     * `wow_catalog` entries) and `output_format_json_named_tuples_as_objects` (so named tuples serialize as objects).
     */
    val READ_SETTINGS: Map<String, String> = ClickHouseMetadata.READ_SETTINGS + mapOf(
        "additional_table_filters" to "{}",
        "output_format_json_named_tuples_as_objects" to "1",
    )

    /** Builds a [QuerySettings] carrying every entry in [READ_SETTINGS]. */
    fun querySettings(): QuerySettings = ClickHouseMetadata.querySettings(settings = READ_SETTINGS)

    internal const val MATERIALIZED: String = ClickHouseMetadata.MATERIALIZED
    internal const val WRITER_EXPRESSION: String = "currentUser()"

    /**
     * Subquery returning the latest `wow_catalog` row per `(table, fingerprint, writer, format)` in [database].
     * Uses `LIMIT 1 BY` rather than `FINAL` so an older table ordered without `writer` never drops one account's row
     * in favour of another's; a row of another format never hides behind one of [ClickHouseCatalog.FORMAT]. On equal
     * `written_at`, newer formats rank first, and policy rows rank ahead of default/empty access rows.
     */
    fun lastRowsSql(database: String, columns: String): String =
        "(SELECT $columns, ${ClickHouseCatalog.WRITER} FROM ${ClickHouseSql.identifier(database)}.${ClickHouseCatalog.TABLE} " +
            "WHERE `database` = {database:String} " +
            "ORDER BY written_at DESC, format DESC, access = '${ClickHouseCatalog.ACCESS_DEFAULT}', access = '', " +
            "table_uuid, columns_hash " +
            "LIMIT 1 BY `table`, fingerprint, ${ClickHouseCatalog.WRITER}, format)"

    /**
     * Query reading all latest `wow_catalog` rows for `{database}` / `{table}` (by name or table UUID), of every format:
     * a row left out may be the one that says an access policy decides the table's rows, so the reader is given each and
     * refuses the ones whose `format` it does not know.
     */
    fun catalogRowsSql(database: String): String {
        val inner = BASE_CATALOG_COLUMNS.joinToString()
        val outer = CATALOG_ROW_PROJECTION.joinToString()
        val lastRows = lastRowsSql(database, "$inner, format, table_uuid, written_at")
        return "SELECT $outer, format, ${ClickHouseCatalog.WRITER}, toString(c.table_uuid) AS table_uuid, " +
            "toString(c.written_at) AS written_at " +
            "FROM $lastRows AS c " +
            "WHERE (`table` = {table:String} OR " +
            "c.table_uuid != toUUID('$NO_UUID') AND c.table_uuid IN (SELECT uuid FROM system.tables " +
            "WHERE database = {database:String} AND name = {table:String}))"
    }

    /**
     * As [catalogRowsSql], when the table's live UUID (`{table_uuid}`) has already been fetched, avoiding an inline
     * `system.tables` subquery.
     */
    fun catalogRowsByUuidSql(database: String): String {
        val inner = BASE_CATALOG_COLUMNS.joinToString()
        val outer = CATALOG_ROW_PROJECTION.joinToString()
        val lastRows = lastRowsSql(database, "$inner, format, table_uuid, written_at")
        return "SELECT $outer, format, ${ClickHouseCatalog.WRITER}, toString(c.table_uuid) AS table_uuid, " +
            "toString(c.written_at) AS written_at " +
            "FROM $lastRows AS c " +
            "WHERE (`table` = {table:String} OR " +
            "(c.table_uuid != toUUID('$NO_UUID') AND c.table_uuid = toUUID({table_uuid:String})))"
    }

    /**
     * Query summarizing per-table `wow_catalog` latest write timestamp and writer-row digest in [database], together
     * with a per-`table_uuid` summary (`table = ''`) so rows referencing a live table only by UUID are also observed.
     *
     * For by-table rows, `sole` identifies the latest row of a table that has only one: the lower-case hex SHA-256 of
     * its writer, fingerprint, access, format and table uuid, joined by NUL. It leaves `written_at` out, so a reader
     * that adopted that row knows it again however often its Sink has refreshed it. It is empty for a table of several
     * latest rows. For by-UUID rows, `sole` holds the single table name when every row for that UUID names the same
     * table, or empty when multiple table names share that UUID.
     */
    fun catalogChangesSql(database: String): String {
        val lastRows = lastRowsSql(database, "`table`, fingerprint, access, format, written_at, table_uuid")
        return "SELECT `table`, '' AS table_uuid, toString(max(written_at)) AS written_at, " +
            "toString(sum(cityHash64(c.${ClickHouseCatalog.WRITER}, c.fingerprint, c.access, c.format, c.written_at))) " +
            "AS `rows`, " +
            "if(count() = 1, lower(hex(SHA256(concat(any(c.${ClickHouseCatalog.WRITER}), '\\0', any(c.fingerprint), " +
            "'\\0', any(c.access), '\\0', toString(any(c.format)), '\\0', toString(any(c.table_uuid)))))), '') AS sole " +
            "FROM $lastRows AS c GROUP BY `table` " +
            "UNION ALL " +
            "SELECT '' AS `table`, toString(c.table_uuid) AS table_uuid, toString(max(written_at)) AS written_at, " +
            "toString(sum(cityHash64(c.`table`, c.${ClickHouseCatalog.WRITER}, c.fingerprint, c.access, c.format, " +
            "c.written_at))) AS `rows`, " +
            "if(countDistinct(c.`table`) = 1, any(c.`table`), '') AS sole " +
            "FROM $lastRows AS c WHERE c.table_uuid != toUUID('$NO_UUID') GROUP BY c.table_uuid"
    }

    /**
     * Query returning the most recent `wow_catalog` row per `(table, fingerprint, table_uuid, format)` written by
     * `currentUser()` in [database] for `{names}`, with server-computed `age_ms` so a restarting Sink can skip
     * redundant startup inserts without clock skew. Keeping one latest row per `(table, fingerprint, table_uuid,
     * format)` lets the caller detect both rollbacks (a newer different fingerprint) and same-millisecond
     * `written_at` ties between distinct rows and force a fresh insert.
     */
    internal fun catalogFreshnessSql(database: String): String =
        "SELECT `table`, format, toString(table_uuid) AS table_uuid, fingerprint, " +
            "toInt64(toUnixTimestamp64Milli(now64(3)) - toUnixTimestamp64Milli(written_at)) AS age_ms " +
            "FROM ${ClickHouseSql.identifier(database)}.${ClickHouseCatalog.TABLE} " +
            "WHERE `database` = {database:String} AND ${ClickHouseCatalog.WRITER} = $WRITER_EXPRESSION " +
            "AND `table` IN {names:Array(String)} " +
            "ORDER BY written_at DESC " +
            "LIMIT 1 BY `table`, fingerprint, table_uuid, format"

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
        val ok = DistributedFinal.baseEngine(engine) == DistributedFinal.REPLACING_MERGE_TREE &&
            writerKind == MATERIALIZED &&
            writerExpression == WRITER_EXPRESSION
        check(ok) {
            val writer = ClickHouseCatalog.WRITER
            val found = when {
                !hasWriterColumn -> "no `$writer` column"
                writerKind.isEmpty() -> "a plain `$writer` column"
                else -> "`$writer` $writerKind $writerExpression"
            }
            "${ClickHouseSql.identifier(database)}.${ClickHouseCatalog.TABLE} is not read: the analytics catalog reads one whose " +
                "`$writer` is `$MATERIALIZED $WRITER_EXPRESSION` on a ${DistributedFinal.REPLACING_MERGE_TREE}, " +
                "as the ClickHouse sink creates it, and this one has $found on $engine."
        }
    }
}
