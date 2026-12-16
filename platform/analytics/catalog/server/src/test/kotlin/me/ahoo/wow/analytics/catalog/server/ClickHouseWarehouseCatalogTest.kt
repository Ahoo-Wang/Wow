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
                "LEFT JOIN" in sql -> responseOf(
                    """{"name":"orders","uuid":"u-orders","engine":"MergeTree",""" +
                        """"modified":"2026-01-01 00:00:00","columns":"123"}""" + "\n",
                )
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
        queries.last().assert().contains("NOT startsWith(name, '.')")
        queries.last().assert().doesNotContain("'.inner'")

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
}
