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

package me.ahoo.wow.query.dataset

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Descriptor
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Field
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Metric
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Schema
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Scope
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Semantic
import me.ahoo.wow.query.dataset.CatalogDatasetPublications.Storage
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * Contract tests for [DatasetPublicationCodec]: percentile quantile decimal scaling, unknown time-unit withholding,
 * skipped non-critical KPIs, and unreadable JSON withholding.
 */
class DatasetPublicationCodecTest {
    private fun baseDescriptor(
        fields: Map<String, Field> = mapOf(
            "tenant_id" to Field(types = listOf("string"), nullable = false),
            "amount" to Field(types = listOf("decimal")),
        ),
        metrics: List<Metric> = emptyList(),
    ): Descriptor = Descriptor(
        name = "shop.orders",
        context = "shop",
        dataset = "orders",
        scope = Scope(tenant = "tenant_id"),
        storage = Storage(backend = "clickhouse", table = "wow_datasets.ds_shop_orders_v1"),
        schema = Schema(fields),
        metrics = metrics,
    )

    @Test
    fun `percentile quantiles scale from (0, 1) to (0, 100) by exact decimal shift`() {
        val descriptor = baseDescriptor(
            metrics = listOf(
                Metric(name = "p95", metric = "percentile", field = "amount", quantile = 0.95),
                Metric(name = "p7", metric = "percentile", field = "amount", quantile = 0.07),
                Metric(name = "p999", metric = "percentile", field = "amount", quantile = 0.999),
            ),
        )
        val decoded = DatasetPublicationCodec.decode(descriptor)
        check(decoded is DatasetPublicationCodec.Decoded.Servable) {
            "Expected Servable, got Withheld: ${(decoded as DatasetPublicationCodec.Decoded.Withheld).reason}"
        }
        val servable = decoded
        servable.skippedKpis.assert().isEmpty()
        val percentiles = servable.dataset.metrics.associate {
            it.name to (it.metric as AggregationMetric.Percentile).percentile
        }
        percentiles.assert().isEqualTo(mapOf("p95" to 95.0, "p7" to 7.0, "p999" to 99.9))
    }

    @Test
    fun `percentile quantiles outside (0, 1) or scaling outside (0, 100) withhold the publication`() {
        val invalid = listOf(0.0, -0.5, 1.0, 1.5, 95.0, Double.NaN, Double.POSITIVE_INFINITY, Double.MIN_VALUE / 2.0)
        invalid.forEach { q ->
            val descriptor = baseDescriptor(
                metrics = listOf(Metric(name = "bad_p", metric = "percentile", field = "amount", quantile = q)),
            )
            val decoded = DatasetPublicationCodec.decode(descriptor)
            val withheld = decoded as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs("quantile=$q").isFalse()
        }
        // The largest Double strictly below 1.0 stays strictly below 100.0 after exact decimal shift.
        val justBelowOne = Math.nextDown(1.0)
        val decoded = DatasetPublicationCodec.decode(
            baseDescriptor(
                metrics = listOf(
                    Metric(name = "edge", metric = "percentile", field = "amount", quantile = justBelowOne),
                ),
            ),
        ) as DatasetPublicationCodec.Decoded.Servable
        val p = (decoded.dataset.metrics.single().metric as AggregationMetric.Percentile).percentile
        (p > 99.9 && p < 100.0).assert().isTrue()
    }

    @Test
    fun `unknown timeUnit on temporal epoch, duration, array items, or metric semantics withholds the publication`() {
        val cases = listOf(
            baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "ts" to Field(types = listOf("integer"), semantic = Semantic("TEMPORAL_EPOCH", timeUnit = "FORTNIGHTS")),
                ),
            ),
            baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "ts" to Field(types = listOf("integer"), semantic = Semantic("TEMPORAL_EPOCH", timeUnit = " ")),
                ),
            ),
            baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "elapsed" to Field(types = listOf("integer"), semantic = Semantic("DURATION", timeUnit = "WEEKS")),
                ),
            ),
            baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "timestamps" to Field(
                        kind = "array",
                        items = Field(
                            types = listOf("integer"),
                            semantic = Semantic("TEMPORAL_EPOCH", timeUnit = "BAD_UNIT"),
                        ),
                    ),
                ),
            ),
            baseDescriptor(
                metrics = listOf(
                    Metric(
                        name = "avg_dur",
                        metric = "avg",
                        field = "amount",
                        semantic = Semantic("DURATION", timeUnit = "BAD_UNIT"),
                    ),
                ),
            ),
        )
        cases.forEach { descriptor ->
            val decoded = DatasetPublicationCodec.decode(descriptor)
            val withheld = decoded as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().isFalse()
            withheld.reason.assert().contains("Unknown timeUnit")
        }
    }

    @Test
    fun `decode reports skipped non-critical KPIs and decodes identically from wire JSON bytes`() {
        val descriptor = baseDescriptor(
            metrics = listOf(
                Metric(name = "orders", metric = "count"),
                Metric(name = "median_amount", metric = "median", field = "amount"),
            ),
        )
        val fromDto = DatasetPublicationCodec.decode(descriptor) as DatasetPublicationCodec.Decoded.Servable
        val fromJson = DatasetPublicationCodec.decode(
            WowJson.mapper.writeValueAsBytes(descriptor),
        ) as DatasetPublicationCodec.Decoded.Servable

        fromDto.skippedKpis.assert().containsExactly("median_amount")
        fromJson.skippedKpis.assert().containsExactly("median_amount")
        fromJson.dataset.name.assert().isEqualTo(fromDto.dataset.name)
        fromJson.dataset.metrics.assert().isEqualTo(fromDto.dataset.metrics)
        fromJson.dataset.storage.assert().isEqualTo(fromDto.dataset.storage)

        val unreadable = DatasetPublicationCodec.decode(
            "{not-json".toByteArray(),
        ) as DatasetPublicationCodec.Decoded.Withheld
        unreadable.protection.assert().isFalse()

        val unreadableProtection = DatasetPublicationCodec.decode(
            baseDescriptor().copy(
                accessSources = listOf(
                    CatalogDatasetPublications.AccessSource(
                        alias = "o",
                        context = "shop",
                        aggregate = "order",
                        policyMode = "declarative",
                        policyRule = "{}",
                    ),
                ),
            ),
        ) as DatasetPublicationCodec.Decoded.Withheld
        unreadableProtection.protection.assert().isTrue()

        val unavailableByStorage = DatasetPublicationCodec.unavailableOf(
            descriptor.aggregateType,
            descriptor.storage,
            "unavailable-reason",
        )
        unavailableByStorage.name.assert().isEqualTo(descriptor.aggregateType)
        unavailableByStorage.unavailable.assert().isEqualTo("unavailable-reason")

        val unavailableByDescriptor = DatasetPublicationCodec.unavailableOf(descriptor, "unavailable-reason")
        unavailableByDescriptor.name.assert().isEqualTo(descriptor.aggregateType)
        unavailableByDescriptor.unavailable.assert().isEqualTo("unavailable-reason")
    }

    @Test
    fun `decode handles blank optional fields and incomplete semantics cleanly`() {
        val descriptor = baseDescriptor(
            fields = mapOf(
                "tenant_id" to Field(types = listOf("string"), group = " ", nullable = false),
                "amount" to Field(
                    types = listOf("decimal"),
                    semantic = Semantic("MONEY", currency = " ", currencyField = " "),
                ),
                "fmt" to Field(types = listOf("string"), semantic = Semantic("TEMPORAL_FORMATTED", pattern = " ")),
                "dur" to Field(types = listOf("integer"), semantic = Semantic("DURATION")),
                "ref_blank_ctx" to Field(
                    types = listOf("string"),
                    semantic = Semantic("REFERENCE", contextName = " ", aggregateName = "order"),
                ),
                "ref_blank_agg" to Field(
                    types = listOf("string"),
                    semantic = Semantic("REFERENCE", contextName = "shop", aggregateName = " "),
                ),
                "ref_blank_tenant" to Field(
                    types = listOf("string"),
                    semantic = Semantic("REFERENCE", contextName = "shop", aggregateName = "order", tenantField = " "),
                ),
            ),
            metrics = listOf(
                Metric(name = "cnt", metric = "count", group = " "),
                Metric(name = "dc_missing", metric = "distinct_count", field = " "),
                Metric(name = "p_missing_field", metric = "percentile", field = " ", quantile = 0.5),
            ),
        ).copy(
            identity = " ",
            eventTime = " ",
            description = " ",
            unavailable = " ",
            storage = Storage(backend = " ", table = "wow_datasets.t", deduplicate = " "),
        )
        val decoded = DatasetPublicationCodec.decode(descriptor)
        check(decoded is DatasetPublicationCodec.Decoded.Servable) {
            "Expected Servable, got Withheld: ${(decoded as DatasetPublicationCodec.Decoded.Withheld).reason}"
        }
        val servable = decoded
        servable.dataset.identity.assert().isNull()
        servable.dataset.eventTime.assert().isNull()
        servable.dataset.description.assert().isNull()
        servable.dataset.unavailable.assert().isNull()
        servable.dataset.fieldGroups.assert().isEmpty()
        servable.skippedKpis.assert().containsExactly("dc_missing", "p_missing_field")
    }

    @Test
    fun `decode parses kebab-case access modes and joinKind fallbacks`() {
        val descriptor = baseDescriptor().copy(
            accessSources = listOf(
                CatalogDatasetPublications.AccessSource(
                    alias = "c",
                    context = "crm",
                    aggregate = "customer",
                    joinKind = "LEFT",
                    role = "",
                    accessMode = "mask-columns",
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                ),
                CatalogDatasetPublications.AccessSource(
                    alias = "i",
                    context = "inv",
                    aggregate = "item",
                    joinKind = "INNER",
                    role = "",
                    accessMode = "",
                    accessColumnPrefix = "__access_i_",
                    rawAccessColumn = "__access_i__raw",
                ),
            ),
        )
        val decoded = DatasetPublicationCodec.decode(descriptor)
        check(decoded is DatasetPublicationCodec.Decoded.Servable) {
            "Expected Servable, got Withheld: ${(decoded as DatasetPublicationCodec.Decoded.Withheld).reason}"
        }
        val servable = decoded
        servable.dataset.scope.accessSources.map { it.role to it.mode }.assert().containsExactly(
            DatasetAccessSourceRole.LEFT to DatasetJoinAccessMode.MASK_COLUMNS,
            DatasetAccessSourceRole.INNER to DatasetJoinAccessMode.RESTRICT,
        )
    }

    @Test
    fun `uncompilable typed schema is withheld before serving while untyped and unavailable publications stay servable`() {
        val uncompilable = listOf(
            "masked integer without redact" to baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "salary" to Field(
                        types = listOf("integer"),
                        sensitive = CatalogDatasetPublications.Sensitivity("confidential", keepSuffix = 2),
                    ),
                ),
            ),
            "array without items" to baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "tags" to Field(kind = "array"),
                ),
            ),
            "scalar without types" to baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "label" to Field(kind = "scalar"),
                ),
            ),
            "money semantic on string" to baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "amount" to Field(types = listOf("string"), semantic = Semantic("MONEY", currency = "USD")),
                ),
            ),
            "conflicting scalar and nested path" to baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "a" to Field(types = listOf("string")),
                    "a.b" to Field(types = listOf("string")),
                ),
            ),
            "typed publication with untyped masked field" to baseDescriptor(
                fields = mapOf(
                    "tenant_id" to Field(types = listOf("string")),
                    "secret" to Field(sensitive = CatalogDatasetPublications.Sensitivity("confidential")),
                ),
            ),
        )
        uncompilable.forEach { (label, descriptor) ->
            val decoded = DatasetPublicationCodec.decode(descriptor)
            val withheld = decoded as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs(label).isFalse()
        }

        // Fully untyped publication (no field states kind, types, or items) stays servable.
        val untyped = baseDescriptor(
            fields = mapOf(
                "tenant_id" to Field(),
                "phone" to Field(sensitive = CatalogDatasetPublications.Sensitivity("confidential")),
            ),
        )
        (DatasetPublicationCodec.decode(untyped) is DatasetPublicationCodec.Decoded.Servable).assert().isTrue()

        // Unavailable publication preserves its unavailable reason rather than turning into an unreadable refusal.
        val unavailable = uncompilable.first().second.copy(unavailable = "needs revision")
        val decodedUnavailable = DatasetPublicationCodec.decode(unavailable) as DatasetPublicationCodec.Decoded.Servable
        decodedUnavailable.dataset.unavailable.assert().isEqualTo("needs revision")
    }

    private fun kpiCheckFields(): Map<String, Field> = mapOf(
        "tenant_id" to Field(types = listOf("string")),
        "status" to Field(types = listOf("string")),
        "count_val" to Field(types = listOf("integer")),
        "amount" to Field(types = listOf("decimal")),
        "created_date" to Field(types = listOf("string"), semantic = Semantic("TEMPORAL_DATE")),
        "created_epoch" to Field(types = listOf("integer"), semantic = Semantic("TEMPORAL_EPOCH")),
        "tags" to Field(kind = "array", items = Field(types = listOf("string"))),
        "phone" to Field(types = listOf("string"), sensitive = CatalogDatasetPublications.Sensitivity("confidential")),
        "display_code" to Field(types = listOf("string"), sensitive = CatalogDatasetPublications.Sensitivity("display")),
        "untyped_metric" to Field(),
    )

    private fun captureWarnings(block: () -> Unit): List<ILoggingEvent> {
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
    fun `unrunnable KPIs are skipped with WARN while runnable KPIs are kept in publication order`() {
        val filterOf = CatalogDatasetPublications::MetricFilter
        val descriptor = baseDescriptor(
            fields = kpiCheckFields(),
            metrics = listOf(
                Metric(name = "missing_field", metric = "sum", field = "no_such_col"),
                Metric(name = "sum_string", metric = "sum", field = "status"),
                Metric(name = "min_date", metric = "min", field = "created_date"),
                Metric(name = "protected_count", metric = "distinct_count", field = "phone"),
                Metric(name = "str_on_int", metric = "count", filter = filterOf("count_val", "1", emptyList())),
                Metric(name = "bad_date", metric = "count", filter = filterOf("created_date", "bad", emptyList())),
                Metric(name = "array_filter", metric = "count", filter = filterOf("tags", "vip", emptyList())),
                Metric(
                    name = "both_value_and_values",
                    metric = "count",
                    filter = filterOf("status", "PAID", listOf("SHIPPED")),
                ),
                Metric(name = "sum_untyped", metric = "sum", field = "untyped_metric"),
                Metric(name = "dc_decimal", metric = "distinct_count", field = "amount"),
                Metric(name = "dc_date", metric = "distinct_count", field = "created_date"),
                Metric(name = "dc_array", metric = "distinct_count", field = "tags"),
                Metric(name = "min_epoch", metric = "min", field = "created_epoch"),
                Metric(name = "display_filter", metric = "count", filter = filterOf("display_code", "A1", emptyList())),
            ),
        )
        lateinit var decoded: DatasetPublicationCodec.Decoded
        val warnings = captureWarnings { decoded = DatasetPublicationCodec.decode(descriptor) }
        val servable = decoded as DatasetPublicationCodec.Decoded.Servable
        servable.skippedKpis.assert().containsExactly(
            "missing_field",
            "sum_string",
            "min_date",
            "protected_count",
            "str_on_int",
            "bad_date",
            "array_filter",
            "both_value_and_values",
        )
        warnings.assert().hasSize(8)
        servable.dataset.metrics.map { it.name }.assert().containsExactly(
            "sum_untyped",
            "dc_decimal",
            "dc_date",
            "dc_array",
            "min_epoch",
            "display_filter",
        )
    }

    @Test
    fun `redact decodes to QueryMask REDACT across string, integer, and decimal fields`() {
        val descriptor = baseDescriptor(
            fields = mapOf(
                "tenant_id" to Field(types = listOf("string")),
                "ssn" to Field(
                    types = listOf("string"),
                    sensitive = CatalogDatasetPublications.Sensitivity("confidential", redact = true),
                ),
                "salary" to Field(
                    types = listOf("integer"),
                    sensitive = CatalogDatasetPublications.Sensitivity("confidential", redact = true),
                ),
                "bonus" to Field(
                    types = listOf("decimal"),
                    sensitive = CatalogDatasetPublications.Sensitivity("confidential", redact = true),
                ),
            ),
        )
        val fromJson = DatasetPublicationCodec.decode(
            WowJson.mapper.writeValueAsBytes(descriptor),
        ) as DatasetPublicationCodec.Decoded.Servable
        listOf("ssn", "salary", "bonus").forEach { col ->
            val rule = (
                fromJson.dataset.declaration.fields.getValue(me.ahoo.wow.api.query.QueryField(col)).maskRule
                    as me.ahoo.wow.query.schema.DeclarationValue.Set
                ).value
            rule.mask.assert().describedAs(col).isEqualTo(me.ahoo.wow.query.schema.QueryMask.REDACT)
        }
    }

    @Test
    fun `MetricFilter preserves integer, decimal, and boolean operand types and withholds non-scalar operands`() {
        val raw = """
            {
              "name":"shop.orders","context":"shop","dataset":"orders",
              "scope":{"tenant":"tenant_id"},
              "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},
              "schema":{"fields":{
                "tenant_id":{"types":["string"]},
                "tier":{"types":["integer"]},
                "rate":{"types":["decimal"]},
                "paid":{"types":["boolean"]},
                "amount":{"types":["decimal"]}
              }},
              "metrics":[
                {"name":"tier_one","metric":"count","filter":{"field":"tier","value":1}},
                {"name":"tiers","metric":"count","filter":{"field":"tier","values":[1,2]}},
                {"name":"exact_rate","metric":"sum","field":"amount","filter":{"field":"rate","value":1.5}},
                {"name":"paid_only","metric":"count","filter":{"field":"paid","value":true}}
              ]
            }
        """.trimIndent().toByteArray()
        val servable = DatasetPublicationCodec.decode(raw) as DatasetPublicationCodec.Decoded.Servable
        servable.skippedKpis.assert().isEmpty()
        val filters = servable.dataset.metrics.associate { it.name to it.metric.filter }
        (filters.getValue("tier_one") as me.ahoo.wow.api.query.EqualFilter).value.assert().isEqualTo(1)
        (filters.getValue("tiers") as me.ahoo.wow.api.query.InFilter).values.assert().containsExactly(1, 2)
        (filters.getValue("exact_rate") as me.ahoo.wow.api.query.EqualFilter).value.assert()
            .isEqualTo(java.math.BigDecimal("1.5"))
        (filters.getValue("paid_only") as me.ahoo.wow.api.query.EqualFilter).value.assert().isEqualTo(true)

        listOf(
            """{"field":"tier","value":{"nested":1}}""",
            """{"field":"tier","value":[1,2]}""",
            """{"field":"tier","values":[{"nested":1}]}""",
            """{"field":"tier","values":[1,null]}""",
        ).forEach { badFilter ->
            val badRaw = """
                {
                  "name":"shop.orders","context":"shop","dataset":"orders",
                  "scope":{"tenant":"tenant_id"},
                  "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},
                  "schema":{"fields":{"tenant_id":{"types":["string"]},"tier":{"types":["integer"]}}},
                  "metrics":[{"name":"bad","metric":"count","filter":$badFilter}]
                }
            """.trimIndent().toByteArray()
            val withheld = DatasetPublicationCodec.decode(badRaw) as DatasetPublicationCodec.Decoded.Withheld
            withheld.protection.assert().describedAs(badFilter).isFalse()
        }
    }
}
