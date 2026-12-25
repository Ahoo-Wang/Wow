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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.dataset.DatasetPublicationCodec
import me.ahoo.wow.query.dataset.QueryDataset
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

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
                semantic = sem(DatasetColumnSemantic.temporalDate()),
            ),
            PublishedDatasetMetric(name = "empty_filter_amt", metric = "avg", field = "amount", filter = emptyFilter),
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
        val expected = listOf("sum_amt", "avg_amt", "min_amt", "max_amt", "sd_amt", "var_amt", "buyers", "p95")
        queryDataset.metrics.map { it.name }.assert().containsExactlyElementsOf(expected)
        val avgAmt = queryDataset.metrics.first { it.name == "avg_amt" }.metric as AggregationMetric.Numeric
        avgAmt.filter.assert().isEqualTo(MatchAllFilter)
        (queryDataset.metrics.first { it.name == "p95" }.metric as AggregationMetric.Percentile)
            .percentile.assert().isEqualTo(95.0)
    }

    /** The WARN and higher events of [DatasetPublicationCodec]'s log while [block] runs. */
    @OptIn(InternalWowApi::class)
    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(DatasetPublicationCodec::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            synchronized(appender) { appender.list.toList() }.filter { it.level.isGreaterOrEqual(Level.WARN) }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `toQueryDataset leaves out KPIs with valueless filter or unknown kind, logs WARN, and keeps filterless KPIs`() {
        val metrics = listOf(
            PublishedDatasetMetric(name = "total_orders", metric = "count"),
            PublishedDatasetMetric(
                name = "paid_amount",
                metric = "sum",
                field = "amount",
                filter = DatasetMetricFilter(field = "currency"),
            ),
            PublishedDatasetMetric(name = "median_amount", metric = "median", field = "amount"),
        )
        lateinit var queryDataset: QueryDataset
        val warned = logged {
            queryDataset = PublishedDatasetDescriptors.toQueryDataset(baseDescriptor(metrics))
        }
        queryDataset.metrics.map { it.name }.assert().containsExactly("total_orders")
        (queryDataset.metrics.single().metric as AggregationMetric.Count).filter.assert().isEqualTo(MatchAllFilter)
        warned.map { it.level }.assert().containsExactly(Level.WARN, Level.WARN)
        warned[0].formattedMessage.assert().contains("shop.metrics", "paid_amount")
        warned[1].formattedMessage.assert().contains("shop.metrics", "median_amount")
    }

    @Test
    fun `toQueryDataset skips malformed KPI metric declarations cleanly and withholds out-of-range percentile`() {
        val malformed = listOf(
            PublishedDatasetMetric(name = "", metric = "count"),
            PublishedDatasetMetric(name = "bad_f", metric = "count", filter = DatasetMetricFilter(field = "")),
            PublishedDatasetMetric(name = "bad_sum", metric = "sum"),
            PublishedDatasetMetric(name = "bad_dc", metric = "distinct_count"),
            PublishedDatasetMetric(name = "bad_p1", metric = "percentile"),
            PublishedDatasetMetric(name = "bad_kind", metric = "unknown", field = "amount"),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(baseDescriptor(malformed))
        queryDataset.metrics.assert().isEmpty()

        val outOfRange = listOf(
            PublishedDatasetMetric(name = "bad_p2", metric = "percentile", field = "amount", quantile = 1.5),
        )
        val decoded = PublishedDatasetDescriptors.decode(baseDescriptor(outOfRange))
        (decoded is DecodedPublication.Withheld).assert().isTrue()
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            PublishedDatasetDescriptors.toQueryDataset(baseDescriptor(outOfRange))
        }
    }
}
