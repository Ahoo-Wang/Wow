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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName

/** Lightweight table metadata captured during a batched `system.tables` scan for read-mode evaluation. */
internal data class ScannedTableMeta(
    val engine: String,
    val engineFull: String,
    val sortingKey: String,
)

/**
 * What the definition of a [table] whose rows are those of others says: the tables it reads ([targets]), and why there may
 * be others the catalog cannot tell ([problem], a predicate of the table), or null when those are all.
 */
internal class WarehouseDefinition(
    val table: WarehouseTableName,
    val kind: Kind,
    val targets: Set<WarehouseTableName>,
    val problem: String? = null,
) {
    enum class Kind {
        /**
         * A `Distributed` table and the table of this server under it hold the same rows, so what is said of either holds
         * for both. Of which cluster's nodes is not asked: one over another cluster's table of the same name counts as over
         * this server's, the side that protects more.
         */
        DISTRIBUTED,

        /** A `View` has the rows of the tables it selects from, which have none of its own. */
        VIEW,

        /**
         * A `MaterializedView`, no source itself, is read from the table it writes `TO`; one that writes to none has the
         * rows its query made of the tables it selects from.
         */
        MATERIALIZED_VIEW,

        /** A table of another engine, which may read tables it does not say one by one (`Merge`, `StorageProxy`). */
        FORWARDING,
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        /** A `Distributed` [table] over [local], or over none this can tell (null), which is warned of once ([unread]). */
        fun ofDistributed(
            table: WarehouseTableName,
            local: WarehouseTableName?,
            unread: MutableSet<String>,
        ): WarehouseDefinition {
            if (local != null) return WarehouseDefinition(table, Kind.DISTRIBUTED, setOf(local))
            if (unread.add("${table.database}.${table.table}")) {
                logger.warn {
                    "The catalog cannot tell which table ${table.database}.${table.table} is over: what a wow_catalog row " +
                        "says of either holds for that one alone. Its reviewer has to look."
                }
            }
            val problem = "is a Distributed table whose definition names no table the catalog can tell"
            return WarehouseDefinition(table, Kind.DISTRIBUTED, emptySet(), problem)
        }

        /** A `View` [table] that selects [asSelect] (`as_select`). */
        fun ofView(table: WarehouseTableName, asSelect: String): WarehouseDefinition =
            ClickHouseViewTargets.ofView(table.database, asSelect)
                .let { WarehouseDefinition(table, Kind.VIEW, it.tables, it.problem) }

        /** A `MaterializedView` [table] made by [createQuery] (`create_table_query`) that selects [asSelect] (`as_select`). */
        fun ofMaterializedView(table: WarehouseTableName, createQuery: String, asSelect: String): WarehouseDefinition =
            ClickHouseViewTargets.ofMaterializedView(table.database, createQuery, asSelect)
                .let { WarehouseDefinition(table, Kind.MATERIALIZED_VIEW, it.tables, it.problem) }

        const val VIEW_ENGINE: String = "View"
        const val MATERIALIZED_VIEW_ENGINE: String = "MaterializedView"
    }
}

/**
 * How the tables of [databases] have each other's rows, as the [definitions] of those that have no rows of their own say.
 * [knownTables] are all the tables of [databases] the server lists for the catalog's account.
 */
internal class ClickHouseWarehouseSpreads(
    definitions: List<WarehouseDefinition>,
    private val databases: List<String>,
    private val knownTables: Set<WarehouseTableName>,
) {
    private val byTable: Map<WarehouseTableName, WarehouseDefinition> = definitions.associateBy { it.table }

    /** The `Distributed` tables over each table. */
    private val over: Map<WarehouseTableName, List<WarehouseTableName>> = definitions
        .filter { it.kind == WarehouseDefinition.Kind.DISTRIBUTED }
        .flatMap { definition -> definition.targets.map { it to definition.table } }
        .groupBy({ it.first }, { it.second })

    /**
     * The tables whose rows [table] has, through any number of definitions; not itself. A `Distributed` table and the one
     * under it lead to each other, a view only to what it reads: two tables one view joins do not have each other's rows.
     */
    fun sameRows(table: WarehouseTableName): List<WarehouseTableName> {
        val found = linkedSetOf(table)
        val next = ArrayDeque(listOf(table))
        while (next.isNotEmpty()) {
            val at = next.removeFirst()
            (byTable[at]?.targets.orEmpty() + over[at].orEmpty()).forEach { if (found.add(it)) next += it }
        }
        return found.filter {
            it != table && it.database in databases &&
                byTable[it]?.kind != WarehouseDefinition.Kind.MATERIALIZED_VIEW
        }
    }

    /**
     * Why the rows of a view that selects from [targets] cannot all be traced to tables of [databases] the catalog sees, as
     * a predicate of the view; null when they can. What any table on the way cannot tell, the view over it cannot either.
     */
    fun problemOf(targets: Set<WarehouseTableName>): String? {
        untracedOf(targets)?.let { return it }
        val seen = targets.toMutableSet()
        val next = ArrayDeque(targets)
        while (next.isNotEmpty()) {
            val definition = byTable[next.removeFirst()] ?: continue
            val problem = definition.problem ?: untracedOf(definition.targets)
            if (problem != null) return "reads [${definition.table.database}.${definition.table.table}], which $problem"
            definition.targets.forEach { if (seen.add(it)) next += it }
        }
        return null
    }

    /**
     * Why the rows of one of [targets] cannot be traced: the `wow_catalog` of its database is not read, or the server does
     * not list it, so it may be a view or hold a Wow table's rows for all the catalog knows. Null when neither is so.
     */
    private fun untracedOf(targets: Set<WarehouseTableName>): String? = targets.firstNotNullOfOrNull { target ->
        val name = "${target.database}.${target.table}"
        when {
            target.database !in databases -> "reads [$name], a table of a database the catalog does not read"
            target !in knownTables -> "reads [$name], which the catalog cannot see; grant SHOW TABLES on it"
            else -> null
        }
    }

    /**
     * The change token of each table of [database] by its name, from the tokens of the `wow_catalog` rows of each database
     * ([listingsByDb]): what changes of the rows of a table changes what is said of each one that has its rows.
     */
    fun changesFor(database: String, listingsByDb: Map<String, Map<String, String>>): Map<String, String> {
        val listing = listingsByDb[database].orEmpty()
        val linked = byTable.values.flatMap { definition ->
            when (definition.kind) {
                WarehouseDefinition.Kind.DISTRIBUTED -> definition.targets + definition.table
                WarehouseDefinition.Kind.VIEW -> listOf(definition.table)
                else -> emptyList<WarehouseTableName>()
            }
        }.filter { it.database == database }.distinct()
        val said = linked.associate { table ->
            table.table to sameRows(table).mapNotNull { other ->
                val token = listingsByDb[other.database]?.get(other.table) ?: return@mapNotNull null
                if (other.database == database) "${other.table}=$token" else "${other.database}.${other.table}=$token"
            }.sorted()
        }.filterValues { it.isNotEmpty() }
        return listing + said.mapValues { (table, others) -> (listOfNotNull(listing[table]) + others).joinToString("|") }
    }
}
