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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * Regression tests for [DatasetQueryModelProfile.cursorUniqueKey]: multi-tenant datasets include the tenant column
 * before the identity column so cross-tenant cursor paging never drops rows sharing the same identity across tenants.
 */
class DatasetCrossTenantCursorTest {
    private val sales = AggregateType("shop", "sales")

    private val multiTenantDataset = QueryDataset.of(sales) {
        tenant("tenant_id")
        identity("id")
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id").forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("amount") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
    }

    private val tenantlessDataset = QueryDataset.of(AggregateType("platform", "regions")) {
        tenantless()
        identity("code")
        field("code") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    private val keylessDataset = QueryDataset.of(AggregateType("shop", "events_log")) {
        tenant("tenant_id")
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    private val sameTenantAndIdentityDataset = QueryDataset.of(AggregateType("platform", "tenants")) {
        tenant("tenant_id")
        identity("tenant_id")
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    @Test
    fun `cursorUniqueKey includes tenant before identity for multi-tenant datasets and handles edge shapes`() {
        multiTenantDataset.profile.cursorUniqueKey.assert()
            .containsExactly(QueryField("tenant_id"), QueryField("id"))
        tenantlessDataset.profile.cursorUniqueKey.assert()
            .containsExactly(QueryField("code"))
        keylessDataset.profile.cursorUniqueKey.assert()
            .isEmpty()
        sameTenantAndIdentityDataset.profile.cursorUniqueKey.assert()
            .containsExactly(QueryField("tenant_id"))
    }

    @Test
    fun `cross-tenant cursor paging returns every row when two tenants share the same identity value`() = runTest {
        val storage = InMemoryDatasetStorage()
        fun row(tenant: String, id: String, amount: Long) = WowJson.mapper.createObjectNode()
            .put("tenant_id", tenant)
            .put("id", id)
            .put("amount", amount)

        // Two tenants share identity "ord-1" and "ord-2" with identical primary sort value (amount = 100).
        storage.put(
            "sales",
            listOf(
                row("t1", "ord-1", 100),
                row("t2", "ord-1", 100),
                row("t1", "ord-2", 100),
                row("t2", "ord-2", 100),
            ),
        )
        val engine = QueryEngine.Builder(Manifest())
            .crossTenant(true)
            .datasets(QueryDatasets(listOf(multiTenantDataset)), storage)
            .build()

        val caller = QueryCaller(
            Caller(tenantId = "t1", crossScope = true),
            entry = QueryEntry.HTTP,
            crossTenant = CrossTenant.ALL,
        )
        val gateway = engine.datasets[sales]!!
        val seen = mutableListOf<Pair<String, String>>()
        var cursor: String? = null
        do {
            val page = gateway.cursor(
                CursorQuery(
                    filter = MatchAllFilter,
                    sort = listOf(Sort(QueryField("amount"), Sort.Direction.ASC)),
                    size = 1,
                    cursor = cursor,
                ),
                caller,
            )
            page.list.forEach { seen += it["tenant_id"].asString() to it["id"].asString() }
            cursor = page.nextCursor
        } while (cursor != null)

        seen.assert().containsExactly(
            "t1" to "ord-1",
            "t1" to "ord-2",
            "t2" to "ord-1",
            "t2" to "ord-2",
        )
    }
}
