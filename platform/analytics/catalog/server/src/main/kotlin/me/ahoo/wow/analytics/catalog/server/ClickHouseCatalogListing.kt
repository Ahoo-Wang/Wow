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

import me.ahoo.wow.analytics.catalog.domain.warehouse.DatabaseWatchSnapshot
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import tools.jackson.databind.JsonNode

internal data class UuidListing(
    val soleTable: String,
    val token: String,
)

internal data class CatalogListing(
    val byTable: Map<String, String>,
    val byUuid: Map<String, UuidListing>,
)

internal fun decodeCatalogListing(rows: List<JsonNode>): CatalogListing {
    val byTable = LinkedHashMap<String, String>()
    val byUuid = LinkedHashMap<String, UuidListing>()
    rows.forEach { row ->
        val table = row.get("table")?.asString().orEmpty()
        if (table.isNotEmpty()) {
            byTable[table] = listOf(
                row.get("written_at")?.asString().orEmpty(),
                row.get("rows")?.asString().orEmpty(),
                row.get("sole")?.asString().orEmpty(),
            ).filter(String::isNotEmpty).joinToString("|")
        } else {
            val uuid = row.get("table_uuid")?.asString().orEmpty()
            if (uuid.isNotEmpty()) {
                val token = listOf(
                    row.get("written_at")?.asString().orEmpty(),
                    row.get("rows")?.asString().orEmpty(),
                ).filter(String::isNotEmpty).joinToString("|")
                byUuid[uuid] = UuidListing(soleTable = row.get("sole")?.asString().orEmpty(), token = token)
            }
        }
    }
    return CatalogListing(byTable, byUuid)
}

internal fun buildWatchSnapshots(
    databases: List<String>,
    tablesByDb: Map<String, List<WarehouseTableInfo>>,
    listingsByDb: Map<String, CatalogListing>,
    spreads: ClickHouseWarehouseSpreads,
    failuresByDb: Map<String, Exception>,
): Map<String, DatabaseWatchSnapshot> {
    val effectiveByDb = listingsByDb.mapValues { (database, listing) ->
        mergeUuidListings(tablesByDb[database].orEmpty(), listing)
    }
    return databases.associateWith { database ->
        val failure = failuresByDb[database]
        if (failure != null) {
            DatabaseWatchSnapshot(emptyList(), emptyMap(), failure)
        } else {
            DatabaseWatchSnapshot(
                tables = tablesByDb[database].orEmpty(),
                changes = spreads.changesFor(database, effectiveByDb),
            )
        }
    }
}

/**
 * Merges UUID-grouped `wow_catalog` digests into per-table change tokens whenever at least one row references a
 * live table's UUID under a different table name, so UUID-only claims are always detected.
 */
internal fun mergeUuidListings(
    tables: List<WarehouseTableInfo>,
    listing: CatalogListing,
): Map<String, String> {
    if (listing.byUuid.isEmpty()) return listing.byTable
    val merged = LinkedHashMap(listing.byTable)
    tables.forEach { table ->
        val uuidListing = table.uuid.takeIf(String::isNotEmpty)?.let(listing.byUuid::get) ?: return@forEach
        if (uuidListing.soleTable != table.name) {
            val uuidToken = "uuid=${uuidListing.token}"
            merged[table.name] = listOfNotNull(merged[table.name], uuidToken).joinToString("|")
        }
    }
    return merged
}
