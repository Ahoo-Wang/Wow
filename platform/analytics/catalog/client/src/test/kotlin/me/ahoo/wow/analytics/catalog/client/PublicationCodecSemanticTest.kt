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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class PublicationCodecSemanticTest {
    @Test
    fun `toQuerySemanticType decodes every supported semantic type and ignores invalid shapes`() {
        toQuerySemanticType(null).assert().isNull()
        toQuerySemanticType(PublicationSemantic("TEMPORAL_DATE"))
            .assert().isEqualTo(Temporal.Date)
        toQuerySemanticType(
            PublicationSemantic("TEMPORAL_EPOCH", timeUnit = "SECONDS"),
        ).assert().isEqualTo(Temporal.Epoch.of(TimeUnit.SECONDS))
        toQuerySemanticType(
            PublicationSemantic("TEMPORAL_EPOCH"),
        ).assert().isEqualTo(Temporal.Epoch.of(TimeUnit.MILLISECONDS))
        toQuerySemanticType(
            PublicationSemantic("TEMPORAL_FORMATTED", pattern = "yyyy-MM-dd"),
        ).assert().isEqualTo(Temporal.Formatted.of("yyyy-MM-dd"))
        toQuerySemanticType(
            PublicationSemantic("DECIMAL", scale = 4),
        ).assert().isEqualTo(semanticTypeOf { decimal(4) })
        toQuerySemanticType(
            PublicationSemantic("MONEY", currency = "CNY", scale = 2),
        ).assert().isEqualTo(semanticTypeOf { money("CNY", 2) })
        toQuerySemanticType(
            PublicationSemantic("MONEY", currencyField = "currency_code", scale = 2),
        ).assert().isEqualTo(semanticTypeOf { moneyByField("currency_code", 2) })
        toQuerySemanticType(
            PublicationSemantic("DURATION", timeUnit = "MILLISECONDS"),
        ).assert().isEqualTo(semanticTypeOf { duration(TimeUnit.MILLISECONDS) })
        toQuerySemanticType(
            PublicationSemantic(
                "REFERENCE",
                contextName = "shop",
                aggregateName = "order",
                tenantField = "tenant_id",
            ),
        ).assert().isEqualTo(semanticTypeOf { reference("shop", "order", tenantField = "tenant_id") })

        // Invalid / incomplete semantics return null cleanly without throwing; unknown timeUnit is refused.
        toQuerySemanticType(PublicationSemantic("UNKNOWN")).assert().isNull()
        toQuerySemanticType(PublicationSemantic("DECIMAL")).assert().isNull()
        toQuerySemanticType(PublicationSemantic("MONEY")).assert().isNull()
        assertThrows<IllegalArgumentException> {
            toQuerySemanticType(
                PublicationSemantic("TEMPORAL_EPOCH", timeUnit = "BAD"),
            )
        }.message.assert().contains("BAD")
        assertThrows<IllegalArgumentException> {
            toQuerySemanticType(
                PublicationSemantic("DURATION", timeUnit = "BAD"),
            )
        }.message.assert().contains("BAD")
        toQuerySemanticType(
            PublicationSemantic("REFERENCE", contextName = "shop"),
        ).assert().isNull()
    }

    @Test
    fun `metric toAggregationMetric translates all KPI kinds and optional filter`() {
        val eqFilter = PublicationMetricFilter(field = "status", value = "PAID")
        val inFilter = PublicationMetricFilter(field = "status", values = listOf("PAID", "SHIPPED"))
        val emptyFilter = PublicationMetricFilter(field = "status")

        val count = PublicationMetric(name = "orders", metric = "count", filter = eqFilter)
            .toAggregationMetric()
        (count is AggregationMetric.Count).assert().isTrue()
        (count as AggregationMetric.Count).filter.assert().isNotNull()

        val sum = PublicationMetric(name = "gmv", metric = "sum", field = "amount", filter = inFilter)
            .toAggregationMetric()
        (sum as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.SUM)

        val avg = PublicationMetric(name = "aov", metric = "avg", field = "amount")
            .toAggregationMetric()
        (avg as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.AVG)
        avg.filter.assert().isEqualTo(MatchAllFilter)

        PublicationMetric(
            name = "empty_filter_aov",
            metric = "avg",
            field = "amount",
            filter = emptyFilter,
        ).toAggregationMetric().assert().isNull()

        val min = PublicationMetric(name = "min_amt", metric = "min", field = "amount")
            .toAggregationMetric()
        (min as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.MIN)

        val max = PublicationMetric(name = "max_amt", metric = "max", field = "amount")
            .toAggregationMetric()
        (max as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.MAX)

        val stddev = PublicationMetric(name = "sd_amt", metric = "stddev", field = "amount")
            .toAggregationMetric()
        (stddev as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.STDDEV)

        val variance = PublicationMetric(name = "var_amt", metric = "variance", field = "amount")
            .toAggregationMetric()
        (variance as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.VARIANCE)

        val distinct = PublicationMetric(name = "buyers", metric = "distinct_count", field = "buyer_id")
            .toAggregationMetric()
        (distinct is AggregationMetric.DistinctCount).assert().isTrue()

        val p95 = PublicationMetric(
            name = "p95",
            metric = "percentile",
            field = "amount",
            quantile = 0.95,
            filter = eqFilter,
        ).toAggregationMetric()
        (p95 as AggregationMetric.Percentile).percentile.assert().isEqualTo(95.0)

        // Invalid metric declarations return null cleanly.
        PublicationMetric(name = "", metric = "count").toAggregationMetric().assert().isNull()
        PublicationMetric(name = "bad_sum", metric = "sum").toAggregationMetric().assert().isNull()
        PublicationMetric(name = "bad_pct", metric = "percentile", field = "amount", quantile = 1.5)
            .toAggregationMetric().assert().isNull()
        PublicationMetric(name = "bad_kind", metric = "unknown", field = "amount")
            .toAggregationMetric().assert().isNull()
        PublicationMetric(
            name = "bad_filter",
            metric = "count",
            filter = PublicationMetricFilter(field = ""),
        ).toAggregationMetric().assert().isNull()
    }

    @Test
    fun `percentile KPI converts quantile by exact decimal shift without binary drift`() {
        val p7 = PublicationMetric(
            name = "p7",
            metric = "percentile",
            field = "amount",
            quantile = 0.07,
        ).toAggregationMetric()
        (p7 as AggregationMetric.Percentile).percentile.assert().isEqualTo(7.0)
    }

    @Test
    fun `toQueryDataset maps field descriptions, enum values, and semantic types`() {
        val descriptor = Publication(
            name = "shop.order_metrics",
            context = "shop",
            dataset = "order_metrics",
            catalogVersion = 1,
            title = "Order Metrics",
            description = "Wide order metrics table",
            tags = setOf("sales", "kpi"),
            scope = PublicationScope(tenant = "tenant_id"),
            storage = PublicationStorage(
                backend = "clickhouse",
                table = "wow_datasets.ds_shop_order_metrics_v1",
            ),
            schema = PublicationSchema(
                fields = mapOf(
                    "tenant_id" to PublicationField(
                        types = listOf("string"),
                        nullable = false,
                    ),
                    "amount" to PublicationField(
                        types = listOf("decimal"),
                        title = "Amount",
                        description = "Order amount in CNY",
                        group = "finance",
                        exactNumber = true,
                        semantic = PublicationSemantic("MONEY", currency = "CNY", scale = 2),
                    ),
                    "status" to PublicationField(
                        types = listOf("string"),
                        enumValues = listOf(PublicationEnumValue("PAID", "Paid")),
                    ),
                ),
            ),
            metrics = listOf(
                PublicationMetric(
                    name = "gmv",
                    metric = "sum",
                    field = "amount",
                    title = "GMV",
                    semantic = PublicationSemantic("MONEY", currency = "CNY", scale = 2),
                    group = "revenue",
                ),
            ),
        )
        val dataset = toQueryDataset(descriptor)
        dataset.description.assert().isEqualTo("Wide order metrics table")
        dataset.tags.assert().containsExactly("kpi", "sales")
        dataset.fieldGroups.assert().isEqualTo(mapOf(QueryField("amount") to "finance"))
        dataset.exactNumbers.assert().isEqualTo(mapOf(QueryField("amount") to true))
        dataset.metrics.map { it.name to it.group }.assert().containsExactly("gmv" to "revenue")
        val amountDecl = dataset.declaration.fields.getValue(QueryField("amount"))
        (amountDecl.description as DeclarationValue.Set).value.assert().isEqualTo("Order amount in CNY")
        (amountDecl.semanticType as DeclarationValue.Set).value.assert()
            .isEqualTo(semanticTypeOf { money("CNY", 2) })
        val statusDecl = dataset.declaration.fields.getValue(QueryField("status"))
        (statusDecl.enumValues as DeclarationValue.Set).value!!.map { it.asString() }.assert().containsExactly("PAID")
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
    fun `toQueryDataset leaves out KPIs with valueless filter or unknown kind, logs WARN, and keeps valid KPIs`() {
        val descriptor = Publication(
            name = "shop.order_metrics",
            context = "shop",
            dataset = "order_metrics",
            catalogVersion = 1,
            scope = PublicationScope(tenant = "tenant_id"),
            storage = PublicationStorage(
                backend = "clickhouse",
                table = "wow_datasets.ds_shop_order_metrics_v1",
            ),
            schema = PublicationSchema(
                fields = mapOf(
                    "tenant_id" to PublicationField(types = listOf("string"), nullable = false),
                    "amount" to PublicationField(types = listOf("decimal")),
                    "status" to PublicationField(types = listOf("string")),
                ),
            ),
            metrics = listOf(
                PublicationMetric(name = "total_orders", metric = "count"),
                PublicationMetric(
                    name = "paid_gmv",
                    metric = "sum",
                    field = "amount",
                    filter = PublicationMetricFilter(field = "status", value = "PAID"),
                ),
                PublicationMetric(
                    name = "paid_amount",
                    metric = "sum",
                    field = "amount",
                    filter = PublicationMetricFilter(field = "status"),
                ),
                PublicationMetric(
                    name = "median_amount",
                    metric = "median",
                    field = "amount",
                ),
            ),
        )
        lateinit var dataset: QueryDataset
        val warned = logged {
            dataset = toQueryDataset(descriptor)
        }
        dataset.metrics.map { it.name }.assert().containsExactly("total_orders", "paid_gmv")
        val totalOrders = dataset.metrics.first { it.name == "total_orders" }.metric as AggregationMetric.Count
        totalOrders.filter.assert().isEqualTo(MatchAllFilter)
        val paidGmv = dataset.metrics.first { it.name == "paid_gmv" }.metric as AggregationMetric.Numeric
        paidGmv.filter.assert().isEqualTo(EqualFilter.of(QueryField("status"), "PAID"))

        warned.map { it.level }.assert().containsExactly(Level.WARN, Level.WARN)
        warned[0].formattedMessage.assert().contains("shop.order_metrics", "paid_amount")
        warned[1].formattedMessage.assert().contains("shop.order_metrics", "median_amount")
    }
}
