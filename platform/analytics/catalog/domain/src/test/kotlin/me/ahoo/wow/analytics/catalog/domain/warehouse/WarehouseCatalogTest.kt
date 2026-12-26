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
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class WarehouseCatalogTest {
    @Test
    fun `watchSnapshot and catalogRows expose tables, changes, and rows on WarehouseCatalog`(): Unit = runBlocking {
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
        catalog.catalogRows(FakeCatalog.DATABASE, SourceFixtures.STATE).assert().containsExactly(row)
    }

    @Test
    fun `WarehouseTable requires readProblem if and only if readMode is UNSUPPORTED`() {
        WarehouseTable("db", "t", "u", "MergeTree", emptyList(), TableReadMode.DIRECT).readProblem.assert().isNull()
        WarehouseTable("db", "t", "u", "ReplacingMergeTree", emptyList(), TableReadMode.FINAL)
            .readProblem.assert().isNull()
        WarehouseTable("db", "t", "u", "Distributed", emptyList(), TableReadMode.UNSUPPORTED, "no sharding key")
            .readProblem.assert().isEqualTo("no sharding key")

        assertThrows<IllegalArgumentException> {
            WarehouseTable("db", "t", "u", "Distributed", emptyList(), TableReadMode.UNSUPPORTED, readProblem = null)
        }
        assertThrows<IllegalArgumentException> {
            WarehouseTable("db", "t", "u", "MergeTree", emptyList(), TableReadMode.DIRECT, readProblem = "unexpected")
        }
        assertThrows<IllegalArgumentException> {
            WarehouseTable(
                "db",
                "t",
                "u",
                "ReplacingMergeTree",
                emptyList(),
                TableReadMode.FINAL,
                readProblem = "unexpected"
            )
        }
    }
}
