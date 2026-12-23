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
import me.ahoo.wow.clickhouse.sink.ClickHouseSql.identifier
import me.ahoo.wow.spi.json.WowJson
import java.security.MessageDigest

/** A sensitive value of a Wow table: its [path], the [event] and [revision] it is of (empty and 0 for none), its [level] and [mask]. */
@InternalWowApi
data class CatalogSensitive(
    val path: String,
    val level: String,
    val mask: String = "",
    val event: String = "",
    val revision: Int = 0,
)

/** A value of a Wow table that refers to an aggregate: its [path], and the aggregate's [context] and [aggregate]. */
@InternalWowApi
data class CatalogReference(val path: String, val context: String, val aggregate: String)

/** An access attribute whose computed `access_<name>` column exists on the table: its [name], [type], and [multiple]. */
@InternalWowApi
data class CatalogAccessAttribute(val name: String, val type: String, val multiple: Boolean = false)

/**
 * What the Sink adds to the warehouse's own metadata of one of its tables, one row of `wow_catalog`
 * ([ClickHouseCatalog]): who the table is of, by the Manifest and never by its name.
 *
 * - [table], [role]: the table and what it is of the aggregate (`state_events`, `state`, `events`, `state_flat`).
 * - [service], [context], [aggregate]: the aggregate's identity; [ownership] its ownership (`owner` or
 *   `tenant`).
 * - [tenantColumn], [ownerColumn], [spaceColumn]: the scope's columns; the owner's is empty for a tenant's resource.
 * - [sensitive]: each sensitive value by its path from the column that holds it (`state.customer.phone`,
 *   `body.card`, a flat column's name), an event's by its name and revision too.
 * - [references]: each value that refers to an aggregate, by path.
 * - [eventRevisions]: the revision of each event of the aggregate.
 * - [columnsHash]: [ClickHouseCatalog.columnsHash] of the columns the Sink expects the table to have.
 * - [access]: whether the aggregate's rows are read by an access policy of its own ([ClickHouseCatalog.ACCESS_POLICY])
 *   or by the default rule, its scope's columns ([ClickHouseCatalog.ACCESS_DEFAULT]), as the service that has the
 *   policies decides; empty when the Sink was told neither, which a reader takes as a policy's.
 * - [declaredPaths]: every sub-path the aggregate's state or event schema declares inside the table's JSON document
 *   columns (`state.customer.phone`, `state.wallets.{key}.label`, `body.sku`), sorted and deduplicated (#7829).
 * - [fingerprint]: a digest of all of the above: a row replaces its writer's older one of the same content.
 */
@InternalWowApi
data class CatalogEntry(
    val table: String,
    val role: String,
    val service: String,
    val context: String,
    val aggregate: String,
    val ownership: String,
    val tenantColumn: String,
    val ownerColumn: String,
    val spaceColumn: String,
    val sensitive: List<CatalogSensitive>,
    val references: List<CatalogReference>,
    val eventRevisions: Map<String, Int>,
    val columnsHash: String,
    val access: String = "",
    val declaredPaths: List<String> = emptyList(),
    val accessAttributes: List<CatalogAccessAttribute> = emptyList(),
    val accessPolicyMode: String = "",
    val accessPolicyDigest: String = "",
    val accessPolicyRule: String = "",
) {
    val fingerprint: String by lazy {
        ClickHouseCatalog.sha256(
            WowJson.mapper.writeValueAsString(
                listOf(
                    table, role, service, context, aggregate, ownership, tenantColumn, ownerColumn, spaceColumn,
                    sensitive.map { listOf(it.path, it.level, it.mask, it.event, it.revision) },
                    references.map { listOf(it.path, it.context, it.aggregate) },
                    eventRevisions.toSortedMap(),
                    columnsHash,
                    access,
                    declaredPaths,
                    accessAttributes.map { listOf(it.name, it.type, it.multiple) },
                    accessPolicyMode,
                    accessPolicyDigest,
                    accessPolicyRule,
                ),
            ),
        )
    }
}

/**
 * The `wow_catalog` table of a database: the Sink appends one row per table it keeps
 * once it created or validated them, the warehouse's metadata (`system.tables`, `system.columns`) staying the base of
 * the analytics catalog. A `ReplacingMergeTree(written_at)` ordered by `(database, table, fingerprint, writer)`:
 * a row of the same content by the same account replaces the one before it, a changed one is appended beside it, so
 * several rows of one table stand side by side during a rolling upgrade, and the catalog takes the one that matches the
 * table's columns.
 *
 * `writer` is `MATERIALIZED currentUser()`: the account that inserted the row, and which the catalog trusts or not
 * (`wow.analytics.catalog.trusted-writers`). [WRITER_CONSTRAINT] refuses an insert that states
 * another; the Sink adds it to an existing table ([addWriterConstraint]). The table does not guarantee the writer: the
 * INSERT privilege on it is the boundary, the Sinks' accounts' alone, and an account that holds it is as trusted as
 * every writer the catalog trusts. The writer is in the key, so no account's row takes the
 * place of another's. ClickHouse does not add an existing column to a table's key: one created before keeps the key
 * without it and is written as before, and the Sink says once what guards it meanwhile ([keyWarningOf]).
 *
 * `table_uuid` is the table's `system.tables.uuid` when the row was written, so a table dropped and created again is not
 * described by its predecessor's row.
 *
 * With `ddl=none` the Sink needs only the INSERT privilege on this table; a failed write is logged and never fails the
 * Sink's writes. The Sink, part of the data plane, only appends here: it never calls the catalog.
 */
@InternalWowApi
object ClickHouseCatalog {
    /** The table's name. */
    const val TABLE: String = "wow_catalog"

    /** The format of its rows; raised only by an incompatible change. */
    const val FORMAT: Int = 1

    /**
     * The `access` of an aggregate read by an access policy of its own: no reader but its service decides its rows. In
     * lower case, as every value Wow stores of a closed set is.
     */
    const val ACCESS_POLICY: String = "policy"

    /**
     * The `access` of an aggregate read by the default rule: its tenant, owner and space columns. The one value a
     * reader takes for ungoverned: any other, unknown or misspelled, reads as a policy's.
     */
    const val ACCESS_DEFAULT: String = "default"

    /** The column of declared schema sub-paths inside JSON document columns (#7829). */
    const val DECLARED_PATHS: String = "declared_paths"

    /** The column of access attributes whose computed `access_<name>` columns exist on the table. */
    const val ACCESS_ATTRIBUTES: String = "access_attributes"

    /** The read access policy mode (`"declarative"`, `"delegated"`, or empty when ungoverned/unknown). */
    const val ACCESS_POLICY_MODE: String = "access_policy_mode"

    /** Deterministic SHA-256 hex digest of the canonical declarative read rule, or empty. */
    const val ACCESS_POLICY_DIGEST: String = "access_policy_digest"

    /** Canonical JSON IR of the declarative read rule, or empty when delegated/ungoverned. */
    const val ACCESS_POLICY_RULE: String = "access_policy_rule"

    /** The column of the account that inserted a row. */
    const val WRITER: String = "writer"

    /** The constraint that a row's [WRITER] is the account that inserts it. */
    const val WRITER_CONSTRAINT: String = "writer_is_the_account"

    private const val WRITER_COLUMN =
        "String ${ClickHouseCatalogProtocol.MATERIALIZED} ${ClickHouseCatalogProtocol.WRITER_EXPRESSION}"

    private const val WRITER_CHECK =
        "CONSTRAINT $WRITER_CONSTRAINT CHECK $WRITER = ${ClickHouseCatalogProtocol.WRITER_EXPRESSION}"

    /** Additive columns introduced within format 1 that [ddl] creates and upgrades add with `ADD COLUMN IF NOT EXISTS`. */
    val ADDITIVE_COLUMNS: List<ClickHouseColumn> = listOf(
        ClickHouseColumn(DECLARED_PATHS, "Array(String)"),
        ClickHouseColumn(ACCESS_ATTRIBUTES, "Array(Tuple(name String, type String, multiple Bool))"),
        ClickHouseColumn(ACCESS_POLICY_MODE, "LowCardinality(String)"),
        ClickHouseColumn(ACCESS_POLICY_DIGEST, "String"),
        ClickHouseColumn(ACCESS_POLICY_RULE, "String"),
    )

    /** The columns of `wow_catalog`, in order, with their ClickHouse types. */
    val COLUMNS: List<ClickHouseColumn> = listOf(
        ClickHouseColumn("format", "UInt32"),
        ClickHouseColumn("database", "String"),
        ClickHouseColumn("table", "String"),
        ClickHouseColumn("table_uuid", "UUID"),
        ClickHouseColumn("role", "LowCardinality(String)"),
        ClickHouseColumn("service", "String"),
        ClickHouseColumn("context", "String"),
        ClickHouseColumn("aggregate", "String"),
        ClickHouseColumn("ownership", "LowCardinality(String)"),
        ClickHouseColumn("tenant_column", "String"),
        ClickHouseColumn("owner_column", "String"),
        ClickHouseColumn("space_column", "String"),
        ClickHouseColumn(
            "sensitive",
            "Array(Tuple(path String, level String, mask String, event String, revision UInt32))",
        ),
        ClickHouseColumn("references", "Array(Tuple(path String, context String, aggregate String))"),
        ClickHouseColumn("event_revisions", "Map(String, UInt32)"),
        ClickHouseColumn("fingerprint", "String"),
        ClickHouseColumn("columns_hash", "String"),
        ClickHouseColumn("access", "LowCardinality(String)"),
    ) + ADDITIVE_COLUMNS + listOf(
        ClickHouseColumn("written_at", "DateTime64(3, 'UTC') DEFAULT now64(3)"),
        ClickHouseColumn(WRITER, WRITER_COLUMN),
    )

    /** The statement that creates [database]'s `wow_catalog` when it is missing. */
    fun ddl(database: String): String =
        "CREATE TABLE IF NOT EXISTS ${identifier(database)}.${identifier(TABLE)}\n(\n" +
            COLUMNS.joinToString(",\n") { "    ${identifier(it.name)} ${it.type}" } +
            ",\n    $WRITER_CHECK\n)\nENGINE = ReplacingMergeTree(written_at)\nORDER BY (`database`, `table`, fingerprint, $WRITER)"

    /**
     * Whether a table defined by [definition] is a Sink's `wow_catalog`, the one the Sink looks after: an operator's own
     * table of that name, or one whose `writer` is a plain column, is left as it is.
     */
    fun isCatalog(definition: String): Boolean =
        listOf("`format` UInt32", "`fingerprint` String", "`$WRITER` $WRITER_COLUMN").all { it in definition }

    /** Whether a table defined by [definition] checks that a row's writer is the account that inserts it. */
    fun checksWriter(definition: String): Boolean = WRITER_CHECK in definition

    /**
     * What to do about [database]'s `wow_catalog` when [engine] orders it without its `writer`, as a Sink before
     * 10.0.0 created it; null when its key has it.
     */
    fun keyWarningOf(database: String, engine: ClickHouseEngine): String? {
        if (engine.engine != "ReplacingMergeTree") return null
        if (engine.sortingKey.split(',').any { it.trim().removeSurrounding("`") == WRITER }) return null
        return "$database.$TABLE is ordered by (${engine.sortingKey}), where this Sink orders a new one by its $WRITER " +
            "too: until it is, a row another account inserts may replace a service's. ClickHouse does not change the " +
            "key in place: let the services' accounts alone insert into it. A new database gets a table with the " +
            "key, as the ClickHouse page of the documentation says."
    }

    /**
     * The statement that adds [WRITER_CONSTRAINT] to [database]'s `wow_catalog` in place; to the local table of a
     * `Distributed` one, on its cluster, as [engine] says. The rows it holds already are not checked.
     */
    fun addWriterConstraint(database: String, engine: ClickHouseEngine): String {
        val table = engine.table ?: "${identifier(database)}.${identifier(TABLE)}"
        val cluster = engine.cluster?.let { " ON CLUSTER $it" }.orEmpty()
        return "ALTER TABLE $table$cluster ADD ${WRITER_CHECK.replaceFirst("CONSTRAINT", "CONSTRAINT IF NOT EXISTS")}"
    }

    /** The additive columns of format 1 that [actual] lacks, in canonical order. */
    fun lacking(actual: List<ClickHouseColumn>): List<ClickHouseColumn> {
        val present = actual.mapTo(HashSet(actual.size)) { it.name }
        return ADDITIVE_COLUMNS.filter { it.name !in present }
    }

    /**
     * The `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` statements that add [lacking] to [database]'s `wow_catalog`,
     * leaving existing and operator-defined columns untouched. When [engine] describes a `Distributed` table over a
     * local table on a cluster, both the local table and the `Distributed` table are altered `ON CLUSTER`.
     */
    fun addColumns(
        database: String,
        lacking: List<ClickHouseColumn>,
        engine: ClickHouseEngine? = null,
    ): List<String> {
        if (lacking.isEmpty()) return emptyList()
        val qualified = "${identifier(database)}.${identifier(TABLE)}"
        val cluster = engine?.cluster?.let { " ON CLUSTER $it" }.orEmpty()
        val targets = if (engine?.cluster != null && engine.table != null && engine.table != qualified) {
            listOf(engine.table, qualified)
        } else {
            listOf(qualified)
        }
        return targets.flatMap { target ->
            lacking.map { column ->
                "ALTER TABLE $target$cluster ADD COLUMN IF NOT EXISTS ${identifier(column.name)} ${column.type}"
            }
        }
    }

    /**
     * The digest of [columns] the catalog compares with the table's own: SHA-256, in lower-case
     * hex, of each column's `<name> <type>`, as `system.columns` reads them, in order, one per line.
     */
    fun columnsHash(columns: List<ClickHouseColumn>): String = sha256(
        columns.joinToString("\n") { "${it.name} ${it.type}" }
    )

    /** The `JSONEachRow` row of [entry] of the table [uuid] in [database]; `written_at` and `writer` are the server's. */
    fun rowOf(database: String, entry: CatalogEntry, uuid: String): String = WowJson.mapper.writeValueAsString(
        WowJson.mapper.createObjectNode().apply {
            put("format", FORMAT)
            put("database", database)
            put("table", entry.table)
            put("table_uuid", uuid)
            put("role", entry.role)
            put("service", entry.service)
            put("context", entry.context)
            put("aggregate", entry.aggregate)
            put("ownership", entry.ownership)
            put("tenant_column", entry.tenantColumn)
            put("owner_column", entry.ownerColumn)
            put("space_column", entry.spaceColumn)
            putArray("sensitive").apply {
                entry.sensitive.forEach {
                    addObject().put("path", it.path).put("level", it.level).put("mask", it.mask)
                        .put("event", it.event).put("revision", it.revision)
                }
            }
            putArray("references").apply {
                entry.references.forEach {
                    addObject().put("path", it.path).put("context", it.context).put("aggregate", it.aggregate)
                }
            }
            putObject(
                "event_revisions"
            ).apply { entry.eventRevisions.forEach { (name, revision) -> put(name, revision) } }
            put("fingerprint", entry.fingerprint)
            put("columns_hash", entry.columnsHash)
            put("access", entry.access)
            putArray(DECLARED_PATHS).apply { entry.declaredPaths.forEach(::add) }
            putArray(ACCESS_ATTRIBUTES).apply {
                entry.accessAttributes.forEach {
                    addObject().put("name", it.name).put("type", it.type).put("multiple", it.multiple)
                }
            }
            put(ACCESS_POLICY_MODE, entry.accessPolicyMode)
            put(ACCESS_POLICY_DIGEST, entry.accessPolicyDigest)
            put(ACCESS_POLICY_RULE, entry.accessPolicyRule)
        },
    )

    internal fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") {
            "%02x".format(it)
        }
}
