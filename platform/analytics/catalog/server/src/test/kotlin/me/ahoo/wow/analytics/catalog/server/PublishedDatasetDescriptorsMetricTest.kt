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

@file:OptIn(ExperimentalWowApi::class)

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricFilter
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import org.junit.jupiter.api.Test

class PublishedDatasetDescriptorsMetricTest {
    private fun baseDescriptor(metrics: List<PublishedDatasetMetric>): PublishedDatasetDescriptor =
        PublishedDatasetDescriptor(
            name = "shop.metrics",
            context = "shop",
            dataset = "metrics",
            channel = "stable",
            catalogVersion = 1,
            etag = "e1",
            status = DatasetStatus.PUBLISHED,
            scope = DatasetScope(tenant = "tenant_id"),
            storage = PublishedDatasetStorage("clickhouse", "wow_datasets.ds_shop_metrics_v1"),
            metrics = metrics,
            schema = PublishedDatasetSchema(
                fields = mapOf(
                    "tenant_id" to PublishedDatasetField(types = listOf("string"), nullable = false),
                    "amount" to PublishedDatasetField(
                        types = listOf("decimal"),
                        semantic = PublishedDatasetSemantic(type = "MONEY", currencyField = "currency", scale = 2),
                    ),
                    "amount_cny" to PublishedDatasetField(
                        types = listOf("decimal"),
                        semantic = PublishedDatasetSemantic(type = "MONEY", currency = "CNY"),
                    ),
                    "currency" to PublishedDatasetField(types = listOf("string")),
                    "buyer_id" to PublishedDatasetField(types = listOf("string")),
                ),
            ),
        )

    private fun sem(semantic: DatasetColumnSemantic): PublishedDatasetSemantic =
        PublishedDatasetSemantic.from(semantic)

    @Test
    fun `toQueryDataset translates all KPI metric kinds, filters and metric semantics`() {
        val inFilter = DatasetMetricFilter(field = "currency", values = listOf("CNY", "USD"))
        val emptyFilter = DatasetMetricFilter(field = "currency")
        val metrics = listOf(
            PublishedDatasetMetric(
                name = "sum_amt",
                metric = "sum",
                field = "amount",
                filter = inFilter,
                semantic = sem(DatasetColumnSemantic.decimal(2)),
            ),
            PublishedDatasetMetric(
                name = "avg_amt",
                metric = "avg",
                field = "amount",
                filter = emptyFilter,
                semantic = sem(DatasetColumnSemantic.temporalDate()),
            ),
            PublishedDatasetMetric(
                name = "min_amt",
                metric = "min",
                field = "amount",
                semantic = sem(DatasetColumnSemantic.temporalEpoch("MILLISECONDS")),
            ),
            PublishedDatasetMetric(
                name = "max_amt",
                metric = "max",
                field = "amount",
                semantic = sem(DatasetColumnSemantic.temporalFormatted("yyyy-MM-dd")),
            ),
            PublishedDatasetMetric(
                name = "sd_amt",
                metric = "stddev",
                field = "amount",
                semantic = sem(DatasetColumnSemantic.duration("SECONDS")),
            ),
            PublishedDatasetMetric(
                name = "var_amt",
                metric = "variance",
                field = "amount",
                semantic = PublishedDatasetSemantic(type = "UNKNOWN"),
            ),
            PublishedDatasetMetric(name = "buyers", metric = "distinct_count", field = "buyer_id"),
            PublishedDatasetMetric(name = "p95", metric = "percentile", field = "amount", quantile = 0.95),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(baseDescriptor(metrics))
        queryDataset.metrics.map { it.name }.assert().containsExactly(
            "sum_amt",
            "avg_amt",
            "min_amt",
            "max_amt",
            "sd_amt",
            "var_amt",
            "buyers",
            "p95",
        )
    }

    @Test
    fun `toQueryDataset skips malformed KPI metric declarations cleanly`() {
        val malformed = listOf(
            PublishedDatasetMetric(name = "", metric = "count"),
            PublishedDatasetMetric(name = "bad_f", metric = "count", filter = DatasetMetricFilter(field = "")),
            PublishedDatasetMetric(name = "bad_sum", metric = "sum"),
            PublishedDatasetMetric(name = "bad_dc", metric = "distinct_count"),
            PublishedDatasetMetric(name = "bad_p1", metric = "percentile"),
            PublishedDatasetMetric(name = "bad_p2", metric = "percentile", field = "amount", quantile = 1.5),
            PublishedDatasetMetric(name = "bad_kind", metric = "unknown", field = "amount"),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(baseDescriptor(malformed))
        queryDataset.metrics.assert().isEmpty()
    }
}
