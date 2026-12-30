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
import me.ahoo.wow.analytics.catalog.client.DecodedPublication
import me.ahoo.wow.analytics.catalog.client.Publication
import me.ahoo.wow.analytics.catalog.client.PublicationCodec
import me.ahoo.wow.analytics.catalog.client.PublicationField
import me.ahoo.wow.analytics.catalog.client.PublicationMetric
import me.ahoo.wow.analytics.catalog.client.PublicationMetricFilter
import me.ahoo.wow.analytics.catalog.client.PublicationSchema
import me.ahoo.wow.analytics.catalog.client.PublicationScope
import me.ahoo.wow.analytics.catalog.client.PublicationSemantic
import me.ahoo.wow.analytics.catalog.client.PublicationStorage
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.dataset.QueryDataset
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

@OptIn(ExperimentalWowApi::class, InternalWowApi::class)
class PublishedDatasetDescriptorsMetricTest {
    private fun basePublication(metrics: List<PublicationMetric>): Publication =
        Publication(
            name = "shop.metrics",
            context = "shop",
            dataset = "metrics",
            catalogVersion = 1,
            scope = PublicationScope(tenant = "tenant_id"),
            storage = PublicationStorage("clickhouse", "wow_datasets.ds_shop_metrics_v1"),
            metrics = metrics,
            schema = PublicationSchema(
                fields = mapOf(
                    "tenant_id" to PublicationField(types = listOf("string"), nullable = false),
                    "amount" to PublicationField(
                        types = listOf("decimal"),
                        semantic = PublicationSemantic(type = "MONEY", currencyField = "currency", scale = 2),
                    ),
                    "amount_cny" to PublicationField(
                        types = listOf("decimal"),
                        semantic = PublicationSemantic(type = "MONEY", currency = "CNY"),
                    ),
                    "currency" to PublicationField(types = listOf("string")),
                    "buyer_id" to PublicationField(types = listOf("string")),
                ),
            ),
        )

    private fun sem(semantic: DatasetColumnSemantic): PublicationSemantic =
        PublishedDatasetDescriptors.toPublication(semantic)

    @Test
    fun `toQueryDataset translates all KPI metric kinds, filters and metric semantics`() {
        val inFilter = PublicationMetricFilter(field = "currency", values = listOf("CNY", "USD"))
        val emptyFilter = PublicationMetricFilter(field = "currency")
        val metrics = listOf(
            PublicationMetric(
                name = "sum_amt",
                metric = "sum",
                field = "amount",
                filter = inFilter,
                semantic = sem(DatasetColumnSemantic(DatasetColumnSemantic.DECIMAL, scale = 2)),
            ),
            PublicationMetric(
                name = "avg_amt",
                metric = "avg",
                field = "amount",
                semantic = sem(DatasetColumnSemantic.temporalDate()),
            ),
            PublicationMetric(name = "empty_filter_amt", metric = "avg", field = "amount", filter = emptyFilter),
            PublicationMetric(
                name = "min_amt",
                metric = "min",
                field = "amount",
                semantic = sem(DatasetColumnSemantic(DatasetColumnSemantic.TEMPORAL_EPOCH, timeUnit = "MILLISECONDS")),
            ),
            PublicationMetric(
                name = "max_amt",
                metric = "max",
                field = "amount",
                semantic = sem(DatasetColumnSemantic(DatasetColumnSemantic.TEMPORAL_FORMATTED, pattern = "yyyy-MM-dd")),
            ),
            PublicationMetric(
                name = "sd_amt",
                metric = "stddev",
                field = "amount",
                semantic = sem(DatasetColumnSemantic(DatasetColumnSemantic.DURATION, timeUnit = "SECONDS")),
            ),
            PublicationMetric(
                name = "var_amt",
                metric = "variance",
                field = "amount",
                semantic = PublicationSemantic(type = "UNKNOWN"),
            ),
            PublicationMetric(name = "buyers", metric = "distinct_count", field = "buyer_id"),
            PublicationMetric(name = "p95", metric = "percentile", field = "amount", quantile = 0.95),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(basePublication(metrics))
        val expected = listOf("sum_amt", "avg_amt", "min_amt", "max_amt", "sd_amt", "var_amt", "buyers", "p95")
        queryDataset.metrics.map { it.name }.assert().containsExactlyElementsOf(expected)
        val avgAmt = queryDataset.metrics.first { it.name == "avg_amt" }.metric as AggregationMetric.Numeric
        avgAmt.filter.assert().isEqualTo(MatchAllFilter)
        (queryDataset.metrics.first { it.name == "p95" }.metric as AggregationMetric.Percentile)
            .percentile.assert().isEqualTo(95.0)
    }

    /** The WARN and higher events of [PublicationCodec]'s log while [block] runs. */
    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PublicationCodec::class.java) as Logger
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
            PublicationMetric(name = "total_orders", metric = "count"),
            PublicationMetric(
                name = "paid_amount",
                metric = "sum",
                field = "amount",
                filter = PublicationMetricFilter(field = "currency"),
            ),
            PublicationMetric(name = "median_amount", metric = "median", field = "amount"),
        )
        lateinit var queryDataset: QueryDataset
        val warned = logged {
            queryDataset = PublishedDatasetDescriptors.toQueryDataset(basePublication(metrics))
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
            PublicationMetric(name = "", metric = "count"),
            PublicationMetric(name = "bad_f", metric = "count", filter = PublicationMetricFilter(field = "")),
            PublicationMetric(name = "bad_sum", metric = "sum"),
            PublicationMetric(name = "bad_dc", metric = "distinct_count"),
            PublicationMetric(name = "bad_p1", metric = "percentile"),
            PublicationMetric(name = "bad_kind", metric = "unknown", field = "amount"),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(basePublication(malformed))
        queryDataset.metrics.assert().isEmpty()

        val outOfRange = listOf(
            PublicationMetric(name = "bad_p2", metric = "percentile", field = "amount", quantile = 1.5),
        )
        val decoded = PublicationCodec.decode(basePublication(outOfRange))
        (decoded is DecodedPublication.Withheld).assert().isTrue()
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            PublishedDatasetDescriptors.toQueryDataset(basePublication(outOfRange))
        }
    }
}
