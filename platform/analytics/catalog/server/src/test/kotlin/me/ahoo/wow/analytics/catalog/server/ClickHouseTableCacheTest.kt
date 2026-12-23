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
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** Edge-case tests for [ClickHouseTableCache] timestamp granularity and Distributed spreads error invalidation. */
class ClickHouseTableCacheTest {
    @Test
    fun `withinModificationGranularity handles blank, short, malformed, and boundary timestamps`() {
        ClickHouseTableCache.withinModificationGranularity("2026-10-20 10:00:00", "").assert().isTrue()
        ClickHouseTableCache.withinModificationGranularity("short", "short").assert().isTrue()
        ClickHouseTableCache.withinModificationGranularity("short", "other").assert().isFalse()
        ClickHouseTableCache.withinModificationGranularity("not-a-timestamp-1234", "2026-10-20 10:00:00")
            .assert().isFalse()
        ClickHouseTableCache.withinModificationGranularity("2026-10-20 10:00:00", "2026-10-20 10:00:01")
            .assert().isTrue()
        ClickHouseTableCache.withinModificationGranularity("2026-10-20 10:00:00", "2026-10-20 10:00:02")
            .assert().isFalse()
    }

    @Test
    fun `spreads query failures invalidate cached Distributed spreads and propagate`(): Unit = runBlocking {
        var failSpreads = false
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            if ("engine = 'Distributed'" in sql && failSpreads) {
                CompletableFuture<QueryResponse>().apply {
                    completeExceptionally(IllegalStateException("spreads failed"))
                }
            } else {
                val body = if ("engine = 'Distributed'" in sql) {
                    """{"database":"db1","name":"dist_orders","engine_full":"Distributed('c','db1','orders')"}""" + "\n"
                } else {
                    ""
                }
                val response = mockk<QueryResponse>(relaxed = true)
                every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
                CompletableFuture.completedFuture(response)
            }
        }
        val catalog = ClickHouseWarehouseCatalog(
            client = client,
            connection = "ch",
            databases = listOf("db1"),
            metadataTtl = Duration.ofMinutes(5),
            clock = { 0L },
        )
        failSpreads = true
        assertThrows<IllegalStateException> { runBlocking { catalog.sameRows("db1", "orders") } }
        failSpreads = false
        catalog.sameRows("db1", "orders").assert().containsExactly(WarehouseTableName("db1", "dist_orders"))
    }
}
