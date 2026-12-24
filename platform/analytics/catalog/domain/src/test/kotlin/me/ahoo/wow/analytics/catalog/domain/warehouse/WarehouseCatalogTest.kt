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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import org.junit.jupiter.api.Test

internal class WarehouseCatalogTest {
    @Test
    fun `extension functions fall back to per-database methods for plain WarehouseCatalog`(): Unit = runBlocking {
        val catalog = FakeCatalog()
        catalog.put(SourceFixtures.STATE_TABLE)
        val row = SourceFixtures.stateRow()
        catalog.rows += row

        val snapshot = catalog.watchSnapshot()
        snapshot.keys.assert().containsExactly(FakeCatalog.DATABASE)
        snapshot.getValue(FakeCatalog.DATABASE).tables.map { it.name }.assert().containsExactly(SourceFixtures.STATE)
        snapshot.getValue(FakeCatalog.DATABASE).changes.assert().containsEntry(SourceFixtures.STATE, row.writtenAt)

        catalog.catalogRows(FakeCatalog.DATABASE, SourceFixtures.STATE, SourceFixtures.STATE_TABLE.uuid)
            .assert().containsExactly(row)
    }

    @Test
    fun `extension functions dispatch to BatchedWarehouseCatalog when implemented`(): Unit = runBlocking {
        var watchCalls = 0
        var seenUuid: String? = null
        val row = SourceFixtures.stateRow()
        val expectedSnapshot = mapOf(
            "db" to DatabaseWatchSnapshot(
                tables = listOf(WarehouseTableInfo("orders", "u-1", "MergeTree", "0", "fp")),
                changes = mapOf("orders" to "t-1"),
            ),
        )
        val batched = object : BatchedWarehouseCatalog, WarehouseCatalog by WarehouseCatalog.NONE {
            override val databases: List<String> = listOf("db")

            override suspend fun watchSnapshot(): Map<String, DatabaseWatchSnapshot> {
                watchCalls++
                return expectedSnapshot
            }

            override suspend fun catalogRows(database: String, table: String, tableUuid: String?): List<CatalogRow> {
                seenUuid = tableUuid
                return listOf(row)
            }
        }

        val asBase: WarehouseCatalog = batched
        asBase.watchSnapshot().assert().isEqualTo(expectedSnapshot)
        watchCalls.assert().isEqualTo(1)
        asBase.catalogRows("db", "orders", "550e8400-e29b-41d4-a716-446655440000").assert().containsExactly(row)
        seenUuid.assert().isEqualTo("550e8400-e29b-41d4-a716-446655440000")
    }

    @Test
    fun `fallback watchSnapshot isolates per-database failures while keeping healthy databases`(): Unit = runBlocking {
        val partial = object : WarehouseCatalog by WarehouseCatalog.NONE {
            override val databases: List<String> = listOf("bad", "good")

            override suspend fun tables(database: String): List<WarehouseTableInfo> =
                if (database == "bad") {
                    throw IllegalStateException("denied")
                } else {
                    listOf(WarehouseTableInfo("ok", "u-1", "MergeTree", "0", "fp"))
                }
        }
        val snapshots = partial.watchSnapshot()
        snapshots.getValue("bad").failure?.message.assert().isEqualTo("denied")
        snapshots.getValue("good").failure.assert().isNull()
        snapshots.getValue("good").tables.map { it.name }.assert().containsExactly("ok")
    }
}
