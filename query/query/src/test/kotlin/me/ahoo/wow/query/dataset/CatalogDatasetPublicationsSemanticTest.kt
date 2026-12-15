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

@file:OptIn(ExperimentalWowApi::class, InternalWowApi::class)

package me.ahoo.wow.query.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.NumericFormat
import me.ahoo.wow.query.schema.Reference
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.TimeSpan
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class CatalogDatasetPublicationsSemanticTest {
    @Test
    fun `toQuerySemanticType decodes every supported semantic type and ignores invalid shapes`() {
        CatalogDatasetPublications.toQuerySemanticType(null).assert().isNull()
        CatalogDatasetPublications.toQuerySemanticType(CatalogDatasetPublications.Semantic("TEMPORAL_DATE"))
            .assert().isEqualTo(Temporal.Date)
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("TEMPORAL_EPOCH", timeUnit = "SECONDS"),
        ).assert().isEqualTo(Temporal.Epoch.of(TimeUnit.SECONDS))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("TEMPORAL_EPOCH"),
        ).assert().isEqualTo(Temporal.Epoch.of(TimeUnit.MILLISECONDS))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("TEMPORAL_FORMATTED", pattern = "yyyy-MM-dd"),
        ).assert().isEqualTo(Temporal.Formatted.of("yyyy-MM-dd"))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("DECIMAL", scale = 4),
        ).assert().isEqualTo(NumericFormat.Decimal(4))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("MONEY", currency = "CNY", scale = 2),
        ).assert().isEqualTo(NumericFormat.Money.of(currency = "CNY", scale = 2))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("MONEY", currencyField = "currency_code", scale = 2),
        ).assert().isEqualTo(NumericFormat.Money.of(currencyField = "currency_code", scale = 2))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("DURATION", timeUnit = "MILLISECONDS"),
        ).assert().isEqualTo(TimeSpan(TimeUnit.MILLISECONDS))
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic(
                "REFERENCE",
                contextName = "shop",
                aggregateName = "order",
                tenantField = "tenant_id",
            ),
        ).assert().isEqualTo(Reference("shop", "order", tenantField = "tenant_id"))

        // Invalid / incomplete semantics return null cleanly without throwing.
        CatalogDatasetPublications.toQuerySemanticType(CatalogDatasetPublications.Semantic("UNKNOWN")).assert().isNull()
        CatalogDatasetPublications.toQuerySemanticType(CatalogDatasetPublications.Semantic("DECIMAL")).assert().isNull()
        CatalogDatasetPublications.toQuerySemanticType(CatalogDatasetPublications.Semantic("MONEY")).assert().isNull()
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("DURATION", timeUnit = "BAD"),
        ).assert().isNull()
        CatalogDatasetPublications.toQuerySemanticType(
            CatalogDatasetPublications.Semantic("REFERENCE", contextName = "shop"),
        ).assert().isNull()
    }

    @Test
    fun `metric toAggregationMetric translates all KPI kinds and optional filter`() {
        val eqFilter = CatalogDatasetPublications.MetricFilter(field = "status", value = "PAID")
        val inFilter = CatalogDatasetPublications.MetricFilter(field = "status", values = listOf("PAID", "SHIPPED"))
        val emptyFilter = CatalogDatasetPublications.MetricFilter(field = "status")

        val count = CatalogDatasetPublications.Metric(name = "orders", metric = "count", filter = eqFilter)
            .toAggregationMetric()
        (count is AggregationMetric.Count).assert().isTrue()
        (count as AggregationMetric.Count).filter.assert().isNotNull()

        val sum = CatalogDatasetPublications.Metric(name = "gmv", metric = "sum", field = "amount", filter = inFilter)
            .toAggregationMetric()
        (sum as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.SUM)

        val avg = CatalogDatasetPublications.Metric(
            name = "aov",
            metric = "avg",
            field = "amount",
            filter = emptyFilter
        )
            .toAggregationMetric()
        (avg as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.AVG)

        val min = CatalogDatasetPublications.Metric(name = "min_amt", metric = "min", field = "amount")
            .toAggregationMetric()
        (min as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.MIN)

        val max = CatalogDatasetPublications.Metric(name = "max_amt", metric = "max", field = "amount")
            .toAggregationMetric()
        (max as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.MAX)

        val stddev = CatalogDatasetPublications.Metric(name = "sd_amt", metric = "stddev", field = "amount")
            .toAggregationMetric()
        (stddev as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.STDDEV)

        val variance = CatalogDatasetPublications.Metric(name = "var_amt", metric = "variance", field = "amount")
            .toAggregationMetric()
        (variance as AggregationMetric.Numeric).function.assert().isEqualTo(AggregationFunction.VARIANCE)

        val distinct = CatalogDatasetPublications.Metric(name = "buyers", metric = "distinct_count", field = "buyer_id")
            .toAggregationMetric()
        (distinct is AggregationMetric.DistinctCount).assert().isTrue()

        val p95 = CatalogDatasetPublications.Metric(
            name = "p95",
            metric = "percentile",
            field = "amount",
            quantile = 0.95,
            filter = eqFilter,
        ).toAggregationMetric()
        (p95 as AggregationMetric.Percentile).percentile.assert().isEqualTo(0.95)

        // Invalid metric declarations return null cleanly.
        CatalogDatasetPublications.Metric(name = "", metric = "count").toAggregationMetric().assert().isNull()
        CatalogDatasetPublications.Metric(name = "bad_sum", metric = "sum").toAggregationMetric().assert().isNull()
        CatalogDatasetPublications.Metric(name = "bad_pct", metric = "percentile", field = "amount", quantile = 1.5)
            .toAggregationMetric().assert().isNull()
        CatalogDatasetPublications.Metric(name = "bad_kind", metric = "unknown", field = "amount")
            .toAggregationMetric().assert().isNull()
        CatalogDatasetPublications.Metric(
            name = "bad_filter",
            metric = "count",
            filter = CatalogDatasetPublications.MetricFilter(field = ""),
        ).toAggregationMetric().assert().isNull()
    }

    @Test
    fun `toQueryDataset maps field descriptions, enum values, and semantic types`() {
        val descriptor = CatalogDatasetPublications.Descriptor(
            name = "shop.order_metrics",
            context = "shop",
            dataset = "order_metrics",
            catalogVersion = 1,
            title = "Order Metrics",
            description = "Wide order metrics table",
            tags = setOf("sales", "kpi"),
            scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
            storage = CatalogDatasetPublications.Storage(
                backend = "clickhouse",
                table = "wow_datasets.ds_shop_order_metrics_v1",
            ),
            schema = CatalogDatasetPublications.Schema(
                fields = mapOf(
                    "tenant_id" to CatalogDatasetPublications.Field(
                        types = listOf("string"),
                        nullable = false,
                    ),
                    "amount" to CatalogDatasetPublications.Field(
                        types = listOf("decimal"),
                        title = "Amount",
                        description = "Order amount in CNY",
                        group = "finance",
                        exactNumber = true,
                        semantic = CatalogDatasetPublications.Semantic("MONEY", currency = "CNY", scale = 2),
                    ),
                    "status" to CatalogDatasetPublications.Field(
                        types = listOf("string"),
                        enumValues = listOf(CatalogDatasetPublications.EnumValue("PAID", "Paid")),
                    ),
                ),
            ),
            metrics = listOf(
                CatalogDatasetPublications.Metric(
                    name = "gmv",
                    metric = "sum",
                    field = "amount",
                    title = "GMV",
                    semantic = CatalogDatasetPublications.Semantic("MONEY", currency = "CNY", scale = 2),
                    group = "revenue",
                ),
            ),
        )
        val dataset = CatalogDatasetPublications.toQueryDataset(descriptor)
        dataset.description.assert().isEqualTo("Wide order metrics table")
        dataset.tags.assert().containsExactly("sales", "kpi")
        dataset.fieldGroups.assert().isEqualTo(mapOf(QueryField("amount") to "finance"))
        dataset.exactNumbers.assert().isEqualTo(mapOf(QueryField("amount") to true))
        dataset.metrics.map { it.name to it.group }.assert().containsExactly("gmv" to "revenue")
        val amountDecl = dataset.declaration.fields.getValue(QueryField("amount"))
        (amountDecl.description as DeclarationValue.Set).value.assert().isEqualTo("Order amount in CNY")
        (amountDecl.semanticType as DeclarationValue.Set).value.assert()
            .isEqualTo(NumericFormat.Money.of(currency = "CNY", scale = 2))
        val statusDecl = dataset.declaration.fields.getValue(QueryField("status"))
        (statusDecl.enumValues as DeclarationValue.Set).value!!.map { it.asString() }.assert().containsExactly("PAID")
    }
}
