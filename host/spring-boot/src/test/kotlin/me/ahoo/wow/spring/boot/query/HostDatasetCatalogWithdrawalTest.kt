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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicReference

/** Pins the wire contract for minimal `RETIRED` withdrawal tombstones on [HostDatasetCatalogSubscriber]. */
class HostDatasetCatalogWithdrawalTest {
    private fun fileDataset(name: String, title: String = "From File"): QueryDataset =
        QueryDataset.of(AggregateType("shop", name)) {
            tenant("tenant_id")
            title(title)
            field("tenant_id") {}
        }

    private fun withdrawalEntry(dataset: String): String = """
        {
          "name": "shop.$dataset",
          "context": "shop",
          "dataset": "$dataset",
          "schema": { "fields": {} },
          "scope": {},
          "storage": { "backend": "", "table": "", "deduplicate": "NONE" },
          "accessSources": [],
          "metrics": [],
          "catalogVersion": 0,
          "channel": "stable",
          "etag": "",
          "status": "RETIRED",
          "tags": [],
          "updatedAt": 2000
        }
    """.trimIndent()

    @Test
    fun `incremental withdrawal tombstone drops the catalog dataset and restores its file fallback`(): Unit =
        runBlocking {
            val responseBody = AtomicReference(
                feedJson(
                    1000L,
                    datasetsJson = descriptorJson("orders", 1) + "," + descriptorJson("catalog_only", 1),
                ),
            )
            withCatalogServer(responseBody) { port ->
                val datasets = QueryDatasets(listOf(fileDataset("orders", "From File")))
                val options = HostDatasetCatalogOptions(
                    endpoint = "http://127.0.0.1:$port",
                    precedence = DatasetPrecedence.CATALOG_FIRST,
                )
                val subscriber = HostDatasetCatalogSubscriber(datasets, options, launch = testCatalogLaunch)
                subscriber.sync().assert().isEqualTo(2)
                datasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("Orders v1")
                datasets[AggregateType("shop", "catalog_only")].assert().isNotNull()

                val withdrawalFeed = feedJson(
                    2000L,
                    incremental = true,
                    datasetsJson = withdrawalEntry("orders") + "," + withdrawalEntry("catalog_only"),
                )
                responseBody.set(withdrawalFeed)
                subscriber.sync().assert().isEqualTo(2)
                datasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("From File")
                datasets[AggregateType("shop", "catalog_only")].assert().isNull()
            }
        }
}
