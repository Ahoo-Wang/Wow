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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture

/** Source table discovery and lookup SQL filtering in [ClickHouseWarehouseCatalog]. */
class ClickHouseWarehouseCatalogTest {
    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        return CompletableFuture.completedFuture(response)
    }

    @Test
    fun `tables and table queries exclude all dot-prefixed internal tables`(): Unit = runBlocking {
        val queries = mutableListOf<String>()
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            val params = secondArg<Map<String, Any>>()
            queries += sql
            when {
                "metadata_modification_time" in sql -> responseOf(
                    """{"name":"orders","uuid":"u-orders","engine":"MergeTree",""" +
                        """"modified":"2026-01-01 00:00:00","server_now":"2026-01-01 00:05:00"}""" + "\n",
                )
                "GROUP BY table" in sql -> responseOf("""{"table":"orders","fingerprint":"123"}""" + "\n")
                "FROM system.tables" in sql -> {
                    val table = params["table"].toString()
                    if (table.startsWith(".")) {
                        responseOf("")
                    } else {
                        responseOf("""{"uuid":"u-orders","engine":"MergeTree"}""" + "\n")
                    }
                }
                "FROM system.columns" in sql -> responseOf("""{"name":"id","type":"String"}""" + "\n")
                else -> error("Unexpected SQL: $sql")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("wow_finance"))

        val listed = catalog.tables("wow_finance")
        listed.map { it.name }.assert().containsExactly("orders")
        listed.single().columns.assert().isEqualTo("123")
        queries.first().assert().contains("NOT startsWith(name, '.')")
        queries.first().assert().doesNotContain("'.inner'")

        val hidden = catalog.table("wow_finance", ".tmp.inner_id.365a65c4-1a79-4224-bf9c-000000000000")
        hidden.assert().isNull()
        queries.last().assert().contains("NOT startsWith(name, '.')")
        queries.last().assert().doesNotContain("'.inner'")

        val visible = checkNotNull(catalog.table("wow_finance", "orders"))
        visible.name.assert().isEqualTo("orders")
        visible.columns.assert().containsExactly(SourceColumn("id", "String"))
        val tableLookupSql = queries[queries.size - 2]
        tableLookupSql.assert().contains("NOT startsWith(name, '.')")
        tableLookupSql.assert().doesNotContain("'.inner'")
    }

    @Test
    fun `the tables a Distributed definition links should be followed within the catalog's databases`(): Unit = runBlocking {
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            when {
                "engine = 'Distributed'" in sql -> responseOf(
                    listOf(
                        spread("a", "whole", "Distributed('c', 'a', 'part')"),
                        spread("a", "far", "Distributed('c', 'outside', 'part')"),
                        spread("a", "odd", "Distributed('c', concat('a', 'b'), 'part')"),
                        spread("b", "whole", "Distributed('c', 'a', 'part')"),
                    ).joinToString("\n"),
                )
                "SELECT name FROM system.tables" in sql -> responseOf("""{"name":"wow_catalog"}""")
                "GROUP BY `table`" in sql -> responseOf("""{"table":"part","written_at":"t1","rows":"7"}""")
                else -> error("Unexpected SQL: $sql")
            }
        }
        val catalog = ClickHouseWarehouseCatalog(client, "ch", listOf("a", "b"))

        catalog.sameRows("a", "part").assert()
            .containsExactlyInAnyOrder(WarehouseTableName("a", "whole"), WarehouseTableName("b", "whole"))
        catalog.sameRows("b", "whole").assert()
            .containsExactlyInAnyOrder(WarehouseTableName("a", "part"), WarehouseTableName("a", "whole"))
        // One over a table the catalog does not read, and one whose definition it cannot read, are linked to none.
        catalog.sameRows("a", "far").assert().isEmpty()
        catalog.sameRows("a", "odd").assert().isEmpty()
        catalog.catalogChanges("a").assert().isEqualTo(mapOf("part" to "t1|7", "whole" to "part=t1|7"))
    }

    private fun spread(database: String, name: String, definition: String) =
        """{"database":"$database","name":"$name","engine_full":"$definition"}"""
}
