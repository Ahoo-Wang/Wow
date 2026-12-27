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

package me.ahoo.wow.analytics.catalog.domain.warehouse

import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode

/**
 * The warehouse's metadata, the base of the data-source catalog: the tables and views of the
 * configured databases ([databases]) of one warehouse [connection], each a source identified by (connection, database,
 * table), and the `wow_catalog` rows the Wow Sink appended of them. 10.0 has the ClickHouse implementation
 * (`system.tables`, `system.columns`, `<database>.wow_catalog`); the service binds it.
 *
 * The catalog is the analytics platform's control plane (②④): only the catalog service calls this
 * port, to discover, adopt and review the sources. The data plane (the Sink's writes, the dataset queries) never calls
 * the catalog on its own path: the Sink only appends its `wow_catalog` rows, and a query node serves the dataset
 * versions it was given, so the data plane goes on when the catalog is down.
 */
interface WarehouseCatalog {
    /** The name of the warehouse connection, the first part of each source's identity. */
    val connection: String

    /**
     * The engine type of the warehouse: `clickhouse`, the one 10.0 implements. Nothing else of the
     * port is an engine's: its types, table kinds and column types are the warehouse's own names, as text.
     */
    val engine: String

    /** The databases whose tables are sources. */
    val databases: List<String>

    /** [database]'s [table] with its columns, or null when the warehouse has none of that name. */
    suspend fun table(database: String, table: String): WarehouseTable?

    /**
     * Every `wow_catalog` row of [database]'s [table], whoever wrote it: those that name it, and those that name another
     * table by this one's uuid ([tableUuid] when already read), as a table renamed since has them; none without
     * `wow_catalog`.
     */
    suspend fun catalogRows(database: String, table: String, tableUuid: String? = null): List<CatalogRow>

    /**
     * The other tables of [databases] whose rows [database]'s [table] holds or reads: those a `Distributed` definition of
     * ClickHouse links to it, over it or under it, and those a plain `View` selects from, directly or through another.
     * What is said of their rows is said of this table's. A view is no such table of the ones it selects from, so two
     * tables one view joins are not linked to each other.
     */
    suspend fun sameRows(database: String, table: String): List<WarehouseTableName>

    /** One watch pass across all [databases]: each database's tables and `wow_catalog` change tokens. */
    suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot>

    companion object {
        /** A warehouse that has no table: the service's catalog without a warehouse connection. */
        @JvmField
        val NONE: WarehouseCatalog = object : WarehouseCatalog {
            override val connection: String = "none"
            override val engine: String = "none"
            override val databases: List<String> = emptyList()
            override suspend fun table(database: String, table: String): WarehouseTable? = null
            override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> =
                emptyList()
            override suspend fun sameRows(database: String, table: String): List<WarehouseTableName> = emptyList()
            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> = emptyMap()
        }
    }
}

/**
 * One database's watch pass: its listed [tables] and per-table `wow_catalog` [changes] tokens, or [failure] when
 * reading that database's metadata failed (leaving its previously seen tables untouched).
 */
data class DatabaseWatchSnapshot(
    val tables: List<WarehouseTableInfo>,
    val changes: Map<String, String>,
    val failure: Exception? = null,
)

/**
 * A table or view of the warehouse as its list says: its [name], [uuid], [tableEngine] (the kind of table, as the
 * warehouse names it), when its metadata last changed ([modifiedAt]) and a fingerprint of its columns ([columns]: their
 * positions, names and types), both opaque text compared for change only. The fingerprint tells a change the time
 * cannot, such as an `ALTER` in the same second as the last look.
 */
data class WarehouseTableInfo(
    val name: String,
    val uuid: String,
    val tableEngine: String,
    val modifiedAt: String,
    val columns: String = "",
    val readState: String = "",
)

/** The [database] and the name of a [table] of the warehouse. */
data class WarehouseTableName(val database: String, val table: String)

/**
 * [database]'s table [name] as the warehouse has it now: its [uuid], its [tableEngine], its [columns] in order, and
 * how a dataset view reads it ([readMode], with [readProblem] when [TableReadMode.UNSUPPORTED]). [hiddenBackingState]
 * names a Sink `_state_flat` view's backing `_state` table when the catalog account lacks `SHOW TABLES` on it: a
 * trusted Wow source may still read it via Sink DDL validation, whereas an analyst source cannot rely on an unverified
 * hidden backing table.
 */
data class WarehouseTable(
    val database: String,
    val name: String,
    val uuid: String,
    val tableEngine: String,
    val columns: List<SourceColumn>,
    val readMode: TableReadMode,
    val readProblem: String? = null,
    val hiddenBackingState: String? = null,
) {
    init {
        require((readMode == TableReadMode.UNSUPPORTED) == (readProblem != null)) {
            "WarehouseTable requires readProblem if and only if readMode is UNSUPPORTED."
        }
    }
}

/**
 * One `wow_catalog` row: what the Wow Sink says of [database]'s [table] (whose uuid it
 * read as [tableUuid] and whose columns it expects to hash to [columnsHash]), and the account that wrote it
 * ([writer], the server's `currentUser()`, which no insert can set).
 */
data class CatalogRow(
    val database: String,
    val table: String,
    val tableUuid: String,
    val role: String,
    val service: String,
    val context: String,
    val aggregate: String,
    val ownership: String,
    val tenantColumn: String,
    val ownerColumn: String,
    val spaceColumn: String,
    val sensitive: List<FieldSensitivity>,
    val references: List<SourceReference>,
    val eventRevisions: Map<String, Int>,
    val fingerprint: String,
    val columnsHash: String = "",
    val writtenAt: String,
    val writer: String,
    /**
     * `policy` or `default` ([me.ahoo.wow.analytics.catalog.api.source.WowEnrichment.access]); empty in a row of a
     * Sink whose node has no query engine.
     */
    val access: String = "",
    /**
     * Every sub-path the aggregate's schema declares inside the table's JSON document columns (`state.customer.phone`,
     * `state.wallets.{key}.label`, `body.sku`), as `wow_catalog.declared_paths` records them (#7829).
     */
    val declaredPaths: List<String> = emptyList(),
    /** Declared + built-in access attributes whose `access_<name>` columns exist on the table. */
    val accessAttributes: List<SourceAccessAttribute> = emptyList(),
    /** Read access policy mode (`"declarative"`, `"delegated"`, or empty). */
    val accessPolicyMode: String = "",
    /** Deterministic SHA-256 hex digest of the declarative read rule, or empty. */
    val accessPolicyDigest: String = "",
    /** Canonical JSON IR of the declarative read rule, or empty. */
    val accessPolicyRule: String = "",
    /** Columns with their ClickHouse types that the Sink expects the table to have (`wow_catalog.columns`). */
    val columns: List<SourceColumn> = emptyList(),
    /** Declared JSON sub-path type metadata adopted from `wow_catalog.path_types`. */
    val pathTypes: List<SourcePathType> = emptyList(),
    /** Refusal reasons when one or more `wow_catalog` columns are malformed, or empty when valid. */
    val parseProblems: List<String> = emptyList(),
    /**
     * The row's `wow_catalog.format`; `-1` when it is no integer. A row of another format than
     * [CatalogTrust.SUPPORTED_FORMAT] is never adopted and counts as a claim that protects its table.
     */
    val format: Int = CatalogTrust.SUPPORTED_FORMAT,
)
