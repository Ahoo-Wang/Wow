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

package me.ahoo.wow.analytics.catalog.domain

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/** A warehouse in memory: its [tables] and their `wow_catalog` [rows], as a test sets them. */
class FakeCatalog(override val connection: String = CONNECTION) : WarehouseCatalog {
    override val engine: String = "clickhouse"
    val tables = linkedMapOf<String, WarehouseTable>()
    val rows = mutableListOf<CatalogRow>()

    override val databases: List<String> = listOf(DATABASE)

    fun put(table: WarehouseTable) {
        tables["${table.database}.${table.name}"] = table
    }

    override suspend fun table(database: String, table: String): WarehouseTable? = tables["$database.$table"]

    /** The other tables that have a table's rows, by its name. */
    val sameRows = mutableMapOf<String, List<String>>()

    override suspend fun sameRows(database: String, table: String): List<WarehouseTableName> =
        sameRows[table].orEmpty().map { WarehouseTableName(database, it) }

    override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> = rows.filter {
        it.database == database && (it.table == table || it.tableUuid == (tableUuid ?: tables["$database.$table"]?.uuid))
    }

    override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> = databases.associateWith { database ->
        DatabaseWatchSnapshot(
            tables = tables.values.filter { it.database == database }.map {
                WarehouseTableInfo(it.name, it.uuid, it.tableEngine, "")
            },
            changes = rows.filter { it.database == database }.groupBy { it.table }
                .mapValues { (_, list) -> list.maxOf { row -> row.writtenAt } },
        )
    }

    companion object {
        const val CONNECTION = "warehouse"
        const val DATABASE = "analytics"
    }
}

object SourceFixtures {
    const val SINK = "wow_sink"
    const val ORDERS = "orders"
    const val STATE = "shop__order__state"

    val ORDERS_ID = AnalyticsCatalogContext.sourceIdOf(FakeCatalog.CONNECTION, FakeCatalog.DATABASE, ORDERS)
    val STATE_ID = AnalyticsCatalogContext.sourceIdOf(FakeCatalog.CONNECTION, FakeCatalog.DATABASE, STATE)

    /** An analyst's table: a tenant, an owner, a customer's phone, a member id and an amount. */
    val ORDERS_TABLE = WarehouseTable(
        database = FakeCatalog.DATABASE,
        name = ORDERS,
        uuid = "uuid-orders",
        tableEngine = "MergeTree",
        columns = listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("owner", "LowCardinality(String)"),
            SourceColumn("phone", "Nullable(String)"),
            SourceColumn("member_id", "String"),
            SourceColumn("amount", "Decimal(18, 2)"),
        ),
        readMode = TableReadMode.DIRECT,
    )

    /** A Wow table: the current state of `shop.order`. */
    val STATE_TABLE = WarehouseTable(
        database = FakeCatalog.DATABASE,
        name = STATE,
        uuid = "uuid-state",
        tableEngine = "ReplacingMergeTree",
        columns = listOf(
            SourceColumn("id", "String"),
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("state", "String"),
        ),
        readMode = TableReadMode.FINAL,
    )

    val PHONE = FieldSensitivity("state.customer.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4)
    val CARD = FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL)

    /** The Sink's row of [STATE_TABLE], as [writer] wrote it. */
    fun stateRow(
        writer: String = SINK,
        sensitive: List<FieldSensitivity> = listOf(PHONE, CARD),
        fingerprint: String = "fingerprint-1",
        writtenAt: String = "2026-10-19 10:00:00.000",
        table: WarehouseTable = STATE_TABLE,
        tableUuid: String = table.uuid,
        access: String = "default",
    ): CatalogRow = CatalogRow(
        database = table.database,
        table = table.name,
        tableUuid = tableUuid,
        role = "state",
        service = "shop-service",
        context = "shop",
        aggregate = "order",
        ownership = "OWNER",
        tenantColumn = "tenant_id",
        ownerColumn = "owner_id",
        spaceColumn = "space_id",
        sensitive = sensitive,
        references = listOf(SourceReference("state.memberId", "crm", "member")),
        eventRevisions = mapOf("order_placed" to 1),
        fingerprint = fingerprint,
        columnsHash = CatalogTrust.columnsHash(table.columns),
        columns = table.columns,
        writtenAt = writtenAt,
        writer = writer,
        access = access,
    )
}
