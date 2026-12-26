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
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.math.BigDecimal

/** Which KPIs of a publication [PublicationCodec] serves, which it leaves out, and how their filters are read. */
class PublicationCodecKpiTest {
    private fun publication(
        fields: Map<String, PublicationField>,
        metrics: List<PublicationMetric>,
    ): Publication = Publication(
        name = "shop.orders",
        context = "shop",
        dataset = "orders",
        scope = PublicationScope(tenant = "tenant_id"),
        storage = PublicationStorage(backend = "clickhouse", table = "wow_datasets.ds_shop_orders_v1"),
        schema = PublicationSchema(fields),
        metrics = metrics,
    )

    private fun typed(type: String, semantic: String? = null) =
        PublicationField(types = listOf(type), semantic = semantic?.let { PublicationSemantic(it) })

    private fun sensitive(level: String) =
        PublicationField(types = listOf("string"), sensitive = PublicationSensitivity(level))

    private val kpiCheckFields: Map<String, PublicationField> = mapOf(
        "tenant_id" to typed("string"),
        "status" to typed("string"),
        "count_val" to typed("integer"),
        "amount" to typed("decimal"),
        "created_date" to typed("string", "TEMPORAL_DATE"),
        "created_epoch" to typed("integer", "TEMPORAL_EPOCH"),
        "tags" to PublicationField(kind = "array", items = typed("string")),
        "phone" to sensitive("confidential"),
        "display_code" to sensitive("display"),
        "untyped_metric" to PublicationField(),
    )

    private fun captureWarnings(block: () -> Unit): List<ILoggingEvent> {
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
    fun `unrunnable KPIs are skipped with WARN while runnable KPIs are kept in publication order`() {
        fun counted(name: String, field: String, value: Any? = null, values: List<Any> = emptyList()) =
            PublicationMetric(name = name, metric = "count", filter = PublicationMetricFilter(field, value, values))

        fun of(name: String, metric: String, field: String) =
            PublicationMetric(name = name, metric = metric, field = field)
        val descriptor = publication(
            fields = kpiCheckFields,
            metrics = listOf(
                of("missing_field", "sum", "no_such_col"),
                of("sum_string", "sum", "status"),
                of("min_date", "min", "created_date"),
                of("protected_count", "distinct_count", "phone"),
                counted("str_on_int", "count_val", "1"),
                counted("bad_date", "created_date", "bad"),
                counted("array_filter", "tags", "vip"),
                counted("both_value_and_values", "status", "PAID", listOf("SHIPPED")),
                of("sum_untyped", "sum", "untyped_metric"),
                of("dc_decimal", "distinct_count", "amount"),
                of("dc_date", "distinct_count", "created_date"),
                of("dc_array", "distinct_count", "tags"),
                of("min_epoch", "min", "created_epoch"),
                counted("display_filter", "display_code", "A1"),
            ),
        )
        lateinit var decoded: DecodedPublication
        val warnings = captureWarnings { decoded = PublicationCodec.decode(descriptor) }
        val servable = decoded as DecodedPublication.Servable
        servable.skippedMetrics.assert().containsExactly(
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

    private fun feedOf(badFilter: String): String = feedJson(
        1L,
        datasetsJson = """
            {
              "name":"shop.orders","context":"shop","dataset":"orders",
              "scope":{"tenant":"tenant_id"},
              "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},
              "schema":{"fields":{"tenant_id":{"types":["string"]},"tier":{"types":["integer"]}}},
              "metrics":[{"name":"bad","metric":"count","filter":$badFilter}]
            }
        """.trimIndent(),
    )

    @Test
    fun `a KPI filter keeps integer, decimal and boolean operands, and one of another shape is not read`() {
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
        """.trimIndent()
        val servable = decodeJson(raw) as DecodedPublication.Servable
        servable.skippedMetrics.assert().isEmpty()
        val filters = servable.dataset.metrics.associate { it.name to it.metric.filter }
        (filters.getValue("tier_one") as EqualFilter).value.assert().isEqualTo(1)
        (filters.getValue("tiers") as InFilter).values.assert().containsExactly(1, 2)
        (filters.getValue("exact_rate") as EqualFilter).value.assert().isEqualTo(BigDecimal("1.5"))
        (filters.getValue("paid_only") as EqualFilter).value.assert().isEqualTo(true)

        listOf(
            """{"field":"tier","value":{"nested":1}}""",
            """{"field":"tier","value":[1,2]}""",
            """{"field":"tier","values":[{"nested":1}]}""",
            """{"field":"tier","values":[1,null]}""",
        ).forEach { badFilter ->
            val read = CatalogFeedReading.read(feedOf(badFilter).toByteArray())
            read.feed.datasets.assert().isEmpty()
            read.unread.map { it.name.name }.assert().describedAs(badFilter).containsExactly("orders")
        }
    }

    @Test
    fun `malformed KPI names, invalid field paths, duplicate names, and unknown MetricFilter keys skip with WARN`() {
        val raw = """
            {
              "name":"shop.orders","context":"shop","dataset":"orders",
              "scope":{"tenant":"tenant_id"},
              "storage":{"backend":"clickhouse","table":"wow_datasets.orders"},
              "schema":{"fields":{
                "tenant_id":{"types":["string"]},
                "status":{"types":["string"]},
                "amount":{"types":["decimal"]}
              }},
              "metrics":[
                {"name":"orders","metric":"count"},
                {"name":"__wow_total","metric":"count"},
                {"name":"gmv.total","metric":"sum","field":"amount"},
                {"name":"bad_field_path","metric":"sum","field":"bad..path"},
                {"name":"bad_filter_path","metric":"count","filter":{"field":"bad..filter","value":"x"}},
                {"name":"orders","metric":"avg","field":"amount"},
                {"name":"unknown_op_in","metric":"count","filter":{"field":"status","operator":"NOT_IN","values":["X"]}},
                {"name":"unknown_op_collision","metric":"count","filter":{"field":"status","operator":"NOT_IN","values":["X"],"unknownProperties":{}}},
                {"name":"unknown_op_gt","metric":"count","filter":{"field":"amount","op":"gt","value":10}},
                {"name":"unknown_metric_key","metric":"count","filters":[{"field":"status","value":"PAID"}]},
                {"name":"future_null_members","metric":"count","futureMetricProp":null,"filter":{"field":"status","value":"PAID","futureFilterProp":null}},
                {"name":"total_amount","metric":"sum","field":"amount"}
              ]
            }
        """.trimIndent()
        lateinit var decoded: DecodedPublication
        val warnings = captureWarnings { decoded = decodeJson(raw) }
        val servable = decoded as DecodedPublication.Servable
        servable.dataset.metrics.map { it.name }.assert()
            .containsExactly("orders", "future_null_members", "total_amount")
        servable.skippedMetrics.assert().containsExactly(
            "__wow_total",
            "gmv.total",
            "bad_field_path",
            "bad_filter_path",
            "orders",
            "unknown_op_in",
            "unknown_op_collision",
            "unknown_op_gt",
            "unknown_metric_key",
        )
        warnings.assert().hasSize(9)

        val filterType = PublicationMetricFilter::class.java
        val mf1 = WowJson.mapper.readValue("""{"field":"status","value":"PAID"}""", filterType)
        val mf2 = WowJson.mapper.readValue("""{"field":"status","value":"PAID","op":"ne"}""", filterType)
        (mf1 == mf2).assert().isFalse()
        (mf1.hashCode() != mf2.hashCode()).assert().isTrue()

        val m1 = WowJson.mapper.readValue("""{"name":"orders","metric":"count"}""", PublicationMetric::class.java)
        val m2 = WowJson.mapper.readValue(
            """{"name":"orders","metric":"count","extra":1}""",
            PublicationMetric::class.java,
        )
        (m1 == m2).assert().isFalse()
        (m1.hashCode() != m2.hashCode()).assert().isTrue()
    }

    @Test
    fun `max and min on integer field with TEMPORAL_DATE semantic are kept while string TEMPORAL_DATE is skipped`() {
        fun of(name: String, metric: String, field: String) =
            PublicationMetric(name = name, metric = metric, field = field)
        val descriptor = publication(
            fields = mapOf(
                "tenant_id" to typed("string"),
                "day_key" to typed("integer", "TEMPORAL_DATE"),
                "created_date" to typed("string", "TEMPORAL_DATE"),
            ),
            metrics = listOf(
                of("max_day", "max", "day_key"),
                of("min_day", "min", "day_key"),
                of("max_date_str", "max", "created_date"),
            ),
        )
        val servable = PublicationCodec.decode(descriptor) as DecodedPublication.Servable
        servable.dataset.metrics.map { it.name }.assert().containsExactly("max_day", "min_day")
        servable.skippedMetrics.assert().containsExactly("max_date_str")
    }
}
