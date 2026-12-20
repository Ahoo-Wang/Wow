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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.QueryDatasets
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/** Each publication of the catalog's feed is read on its own (#10158). */
class CatalogFeedPublicationsTest {
    @Test
    fun `a publication that does not read is refused under its name, and the rest of the feed is served (#10158)`(
        @TempDir tempDir: Path,
    ) {
        val lines = AggregateType("shop", "lines")
        val totals = AggregateType("shop", "totals")
        val unreadable = """{"name":"shop.lines","context":"shop","dataset":"lines","catalogVersion":"two"}"""
        val nullItem = descriptorJson("totals", 1).replace(""""accessSources":[]""", """"accessSources":[null]""")
        val nameless = """{"name":"shop.","context":" ","dataset":"x"}"""
        val responseBody = AtomicReference(
            feedJson(
                1000L,
                datasetsJson = listOf(descriptorJson("orders", 1), unreadable, nullItem, nameless).joinToString(",")
            ),
        )
        val responseEtag = AtomicReference("\"e1\"")
        withCatalogServer(responseBody, responseEtag, mutableListOf()) { port ->
            val options = testOptions(port, tempDir.resolve("catalog-lkg.json")).copy(reconcileInterval = Duration.ZERO)
            val datasets = QueryDatasets()
            val subscriber = HostDatasetCatalogSubscriber(datasets, options)
            subscriber.sync()

            subscriber.synced.assert().isTrue()
            subscriber.degraded.assert().isNull()
            datasets[AggregateType("shop", "orders")]!!.title.assert().isEqualTo("Orders v1")
            subscriber.refused.keys.assert().containsExactlyInAnyOrder(lines, totals)
            subscriber.refused.getValue(totals).assert().contains("holds null")
            listOf(lines, totals).forEach {
                datasets[it]!!.unavailable.assert().isEqualTo(HostDatasetCatalogSubscriber.UNREADABLE_PUBLICATION)
            }

            // One it reads serves the name again; one gone from a full feed leaves it.
            responseBody.set(feedJson(1001L, datasetsJson = descriptorJson("lines", 2)))
            responseEtag.set("\"e2\"")
            subscriber.sync()
            datasets[lines]!!.unavailable.assert().isNull()
            datasets[lines]!!.title.assert().isEqualTo("Orders v2")
            datasets[totals].assert().isNull()
            subscriber.refused.assert().isEmpty()
        }
    }
}
