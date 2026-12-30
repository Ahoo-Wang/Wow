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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricFilter
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/**
 * Contract tests for wide-table advanced features in catalog domain:
 * JSON array `unnest`, 1:N pre-aggregated `rollups`, semantic column passthrough, and predefined KPI `metrics`.
 */
class DatasetUnnestAndRollupTest {
    private val orderId = DatasetFixtures.id("shop__order__state")
    private val paymentId = DatasetFixtures.id("shop__payment__state")
    private val productId = DatasetFixtures.id("catalog__product__state")

    private fun orderSource(
        governed: Boolean = false,
        extraPaths: List<String> = emptyList(),
    ): SourceState = SourceState().apply {
        val cols = buildList {
            add(SourceColumn("tenant_id", "String"))
            add(SourceColumn("aggregate_id", "String"))
            add(SourceColumn("state", "String"))
            add(SourceColumn("status", "String"))
            add(SourceColumn("amount", "Decimal(18, 2)"))
            if (governed) {
                add(SourceColumn("access", "String"))
                add(SourceColumn("access_region", "String"))
            }
        }
        val sensitive = listOf(
            FieldSensitivity("state.items.recipientPhone", SensitivityLevel.DISPLAY, keepPrefix = 3),
            FieldSensitivity("state.items.secretNote", SensitivityLevel.CONFIDENTIAL),
        )
        val claimed = SourceSensitivity.claimed(sensitive, cols)
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__order__state",
                tableUuid = "uuid-order",
                tableEngine = "ReplacingMergeTree",
                columns = cols,
                enrichment = WowEnrichment(
                    service = "shop-service",
                    context = "shop",
                    aggregate = "order",
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-order",
                    writer = "wow_sink",
                    writtenAt = "t",
                    access = if (governed) "policy" else "default",
                    accessAttributes = if (governed) listOf(SourceAccessAttribute("region", "string")) else emptyList(),
                ),
                tenantColumn = "tenant_id",
                references = listOf(SourceReference("state.items.productId", "catalog", "product")),
                sensitivity = claimed,
                claimed = claimed,
                declaredPaths = listOf(
                    "state.items",
                    "state.items.sku",
                    "state.items.productId",
                    "state.items.qty",
                    "state.items.recipientPhone",
                    "state.items.secretNote",
                ) + extraPaths,
                describedColumns = cols,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun paymentSource(governed: Boolean = false): SourceState = SourceState().apply {
        val cols = buildList {
            add(SourceColumn("tenant_id", "String"))
            add(SourceColumn("aggregate_id", "String"))
            add(SourceColumn("order_id", "String"))
            add(SourceColumn("status", "String"))
            add(SourceColumn("paid_amount", "Decimal(18, 2)"))
            add(SourceColumn("card_last4", "String"))
            if (governed) {
                add(SourceColumn("access", "String"))
                add(SourceColumn("access_region", "Nullable(String)"))
            }
        }
        val sensitive = listOf(FieldSensitivity("card_last4", SensitivityLevel.DISPLAY, keepSuffix = 4))
        val claimed = SourceSensitivity.claimed(sensitive, cols)
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__payment__state",
                tableUuid = "uuid-payment",
                tableEngine = "ReplacingMergeTree",
                columns = cols,
                enrichment = WowEnrichment(
                    service = "shop-service",
                    context = "shop",
                    aggregate = "payment",
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-payment",
                    writer = "wow_sink",
                    writtenAt = "t",
                    access = if (governed) "policy" else "default",
                    accessAttributes = if (governed) listOf(SourceAccessAttribute("region", "string")) else emptyList(),
                ),
                tenantColumn = "tenant_id",
                sensitivity = claimed,
                claimed = claimed,
                describedColumns = cols,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun productDim(): SourceState = DatasetFixtures.analyst(
        table = "catalog__product__state",
        columns = listOf(
            SourceColumn("aggregate_id", "String"),
            SourceColumn("sku", "String"),
            SourceColumn("title", "String"),
            SourceColumn("category", "String"),
        ),
        tenantless = true,
        sensitivity = listOf(
            FieldSensitivity("aggregate_id"),
            FieldSensitivity("sku"),
            FieldSensitivity("title"),
            FieldSensitivity("category"),
        ),
    )

    @Test
    fun `unnest compiles LEFT ARRAY JOIN JSONExtractArrayRaw, joins product dim, and inherits sensitivity and references`() {
        val sources = mapOf(orderId to orderSource(governed = true), productId to productDim())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId), DatasetSource("p", productId)),
            subject = "o",
            unnests = listOf(DatasetUnnest(alias = "item", from = "o.state.items")),
            joins = listOf(
                DatasetJoin(
                    alias = "p",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(DatasetJoinKey("item.sku", "p.sku")),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("sku", from = "item.sku"),
                DatasetColumn("product_id", from = "item.productId"),
                DatasetColumn("recipient_phone", from = "item.recipientPhone"),
                DatasetColumn("product_title", from = "p.title"),
            ),
            identity = null,
        )
        val compiled = DatasetCompiler.compile(definition, sources, "shop", "order_items", 1)
            as DatasetCompilation.Compiled
        val sql = compiled.artifact.select
        sql.assert().contains("LEFT ARRAY JOIN JSONExtractArrayRaw(`o`.`state`, 'items') AS `item`")
        sql.assert().contains("JSONExtract(`item`, 'sku', 'Nullable(String)') AS `sku`")
        sql.assert().contains("ON nullIf(JSONExtractString(`item`, 'sku'), '') = `p`.`sku`")
        // Inherited sensitivity & reference lineage from state.items.*
        val phoneField = compiled.artifact.fields.first { it.name == "recipient_phone" }
        phoneField.sensitivity?.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
        phoneField.sensitivity?.keepPrefix.assert().isEqualTo(3)
        phoneField.inputs.assert().containsExactly("$orderId/state.items.recipientPhone")
        val productField = compiled.artifact.fields.first { it.name == "product_id" }
        productField.reference?.context.assert().isEqualTo("catalog")
        productField.reference?.aggregate.assert().isEqualTo("product")
        // Governed parent access source tracks unnest-derived columns as dependent columns
        compiled.artifact.accessSources.single().dependentColumns.assert()
            .contains("order_id", "sku", "product_id", "recipient_phone")
    }

    @Test
    fun `unnest rejects duplicate alias, invalid alias, undeclared path and non-json column`() {
        val sources = mapOf(orderId to orderSource())
        val badAlias = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest(alias = "o", from = "o.state.items")),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
        )
        (DatasetBinder.bind(badAlias, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert().contains("alias")

        val undeclared = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest(alias = "item", from = "o.state.items")),
            columns = listOf(DatasetColumn("secret", from = "item.undeclaredField")),
        )
        (DatasetBinder.bind(undeclared, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert().contains("not declared")

        val nonJson = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest(alias = "x", from = "o.amount")),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
        )
        (DatasetBinder.bind(nonJson, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert().contains("JSON")
    }

    /** The orders, each with what its paid payments come to: a rollup over a source an access policy governs. */
    private fun orderPayments(): DatasetCompilation.Compiled {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource(governed = true))
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = paymentId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "pay.tenant_id"),
                        DatasetRollupKey("order_id", "pay.order_id"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("paid_total", DatasetRollupFunction.SUM, "pay.paid_amount"),
                        DatasetRollupMetric("payment_count", DatasetRollupFunction.COUNT),
                    ),
                    filters = listOf("pay.status = 'PAID'"),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "pay",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.MASK_COLUMNS,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "pay.order_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("amount", from = "o.amount"),
                DatasetColumn("paid_total", from = "pay.paid_total"),
                DatasetColumn("payment_count", from = "pay.payment_count"),
            ),
            identity = "order_id",
        )
        return DatasetCompiler.compile(definition, sources, "shop", "order_payments", 1) as DatasetCompilation.Compiled
    }

    @Test
    fun `rollups compile pre-aggregated subquery with groupBy, metrics, filters and governed access isolation`() {
        val compiled = orderPayments()
        val sql = compiled.artifact.select
        sql.assert().contains("sum(`pay`.`paid_amount`) AS `paid_total`")
        sql.assert().contains("count() AS `payment_count`")
        sql.assert().contains("WHERE ((`pay`.`status` = 'PAID'))")
        // The declared keys alone: another access record under them is no row of its own, which the join would repeat.
        sql.assert().contains("GROUP BY `pay`.`tenant_id`, `pay`.`order_id`) AS `pay` ON ")
        sql.assert().contains(
            "CAST(groupUniqArray(tuple(`pay`.`access`, `pay`.`access_region`)), " +
                "'Array(Tuple(`access` String, `access_region` Nullable(String)))') AS `__access_pay__records`",
        )
        sql.assert().contains("    `pay`.`__access_pay__records` AS `__access_pay__records`\nFROM ")
        compiled.artifact.sources.assert().containsExactlyInAnyOrder(orderId, paymentId)
        val accessSource = compiled.artifact.accessSources.single()
        accessSource.alias.assert().isEqualTo("pay")
        accessSource.accessMode.assert().isEqualTo(JoinAccessMode.MASK_COLUMNS)
        accessSource.accessColumnPrefix.assert().isEqualTo("__access_pay_")
        accessSource.rawAccessColumn.assert().isEqualTo("__access_pay__raw")
        accessSource.dependentColumns.assert().containsExactly("paid_total", "payment_count")
    }

    @Test
    fun `a version whose view gave a row to each access record under a key is served no more once it is recompiled`() {
        val compiled = orderPayments()
        val declared = "GROUP BY `pay`.`tenant_id`, `pay`.`order_id`"
        val former = compiled.artifact.copy(
            ddl = compiled.artifact.ddl.replace("$declared)", "$declared, `pay`.`access`, `pay`.`access_region`)"),
        )
        DatasetExposure.exposed(compiled.artifact, compiled).assert().isFalse()
        DatasetExposure.exposed(former, compiled).assert().isTrue()
    }

    @Test
    fun `semantic column metadata and predefined KPI metrics validate and propagate onto artifact`() {
        val sources = mapOf(orderId to orderSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            description = "Order revenue overview",
            columns = listOf(
                DatasetColumn(
                    name = "order_id",
                    from = "o.aggregate_id",
                    description = "Order identifier",
                    group = "order",
                    semantic = DatasetColumnSemantic.reference("shop", "order", tenantField = "tenant_id"),
                ),
                DatasetColumn(
                    name = "status",
                    from = "o.status",
                    group = "order",
                    enumValues = listOf(DatasetEnumValue("PAID", "Paid"), DatasetEnumValue("CANCELLED", "Cancelled")),
                ),
                DatasetColumn(
                    name = "amount",
                    from = "o.amount",
                    description = "Order gross amount",
                    group = "finance",
                    semantic = DatasetColumnSemantic(DatasetColumnSemantic.MONEY, currency = "CNY", scale = 2),
                    exactNumber = true,
                ),
            ),
            metrics = listOf(
                DatasetMetric(
                    name = "gmv",
                    kind = DatasetMetricKind.SUM,
                    field = "amount",
                    title = "GMV",
                    description = "Gross merchandise value",
                    semantic = DatasetColumnSemantic(DatasetColumnSemantic.MONEY, currency = "CNY", scale = 2),
                    group = "revenue",
                ),
                DatasetMetric(
                    name = "paid_orders",
                    kind = DatasetMetricKind.COUNT,
                    filter = DatasetMetricFilter(field = "status", value = "PAID"),
                    title = "Paid Orders",
                    group = "revenue",
                ),
            ),
            identity = "order_id",
        )
        val compiled = DatasetCompiler.compile(definition, sources, "shop", "orders_kpi", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.description.assert().isEqualTo("Order revenue overview")
        val amountField = compiled.artifact.fields.first { it.name == "amount" }
        amountField.description.assert().isEqualTo("Order gross amount")
        amountField.group.assert().isEqualTo("finance")
        amountField.semantic?.currency.assert().isEqualTo("CNY")
        amountField.exactNumber.assert().isEqualTo(true)
        compiled.artifact.metrics.map { it.name }.assert().containsExactly("gmv", "paid_orders")
    }

    private fun fullSemanticColumns(): List<DatasetColumn> = listOf(
        DatasetColumn("order_id", from = "o.aggregate_id"),
        DatasetColumn(
            "tag_code",
            from = "tag.code",
            semantic = DatasetColumnSemantic(DatasetColumnSemantic.TEMPORAL_FORMATTED, pattern = "yyyy-MM-dd"),
        ),
        DatasetColumn(
            "min_paid",
            from = "pay.min_paid",
            semantic = DatasetColumnSemantic(DatasetColumnSemantic.DECIMAL, scale = 2),
        ),
        DatasetColumn(
            "max_paid",
            from = "pay.max_paid",
            semantic = DatasetColumnSemantic(DatasetColumnSemantic.MONEY, currencyField = "order_id", scale = 2),
        ),
        DatasetColumn(
            "dur",
            from = "o.amount",
            semantic = DatasetColumnSemantic(DatasetColumnSemantic.DURATION, timeUnit = "MILLISECONDS"),
        ),
        DatasetColumn(
            "ep",
            from = "o.amount",
            semantic = DatasetColumnSemantic(DatasetColumnSemantic.TEMPORAL_EPOCH, timeUnit = "SECONDS"),
        ),
        DatasetColumn("dt", from = "o.status", semantic = DatasetColumnSemantic.temporalDate()),
    )

    @Test
    fun `nested unnest, rollup MIN MAX, REFERENCE_ONLY non-sensitive rollup and full semantics compile cleanly`() {
        val sources = mapOf(
            orderId to orderSource(extraPaths = listOf("state.items.tags", "state.items.tags.code")),
            paymentId to paymentSource(governed = false),
        )
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest("item", "o.state.items"), DatasetUnnest("tag", "item.tags")),
            rollups = listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = paymentId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "pay.tenant_id"),
                        DatasetRollupKey("order_id", "pay.order_id"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("min_paid", DatasetRollupFunction.MIN, "pay.paid_amount"),
                        DatasetRollupMetric("max_paid", DatasetRollupFunction.MAX, "pay.paid_amount"),
                    ),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "pay",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.REFERENCE_ONLY,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "pay.order_id"),
                    ),
                ),
            ),
            columns = fullSemanticColumns(),
            metrics = listOf(
                DatasetMetric("p95_min", DatasetMetricKind.PERCENTILE, field = "min_paid", quantile = 0.95),
            ),
            identity = null,
        )
        val compiled = DatasetCompiler.compile(definition, sources, "shop", "nested_unnest", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.select.assert()
            .contains("LEFT ARRAY JOIN JSONExtractArrayRaw(`o`.`state`, 'items') AS `item`")
            .contains("LEFT ARRAY JOIN JSONExtractArrayRaw(`o`.`__unnest_item`, 'tags') AS `tag`")
            .contains("min(`pay`.`paid_amount`) AS `min_paid`")
            .contains("max(`pay`.`paid_amount`) AS `max_paid`")
    }

    @Test
    fun `invalid unnest declarations fail closed`() {
        val sources = mapOf(orderId to orderSource())
        val badUnnest = DatasetCompiler.compile(
            DatasetDefinition(
                sources = listOf(DatasetSource("o", orderId)),
                subject = "o",
                unnests = listOf(
                    DatasetUnnest("o", "o.state.items"),
                    DatasetUnnest("bad alias", "o.state.items"),
                    DatasetUnnest("missing_parent", "nope.state.items"),
                    DatasetUnnest("dup", "o.state.items"),
                    DatasetUnnest("dup", "o.state.items"),
                ),
                columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
            ),
            sources,
            "shop",
            "bad_unnest",
            1,
        )
        (badUnnest is DatasetCompilation.Invalid).assert().isTrue()
    }

    @Test
    fun `invalid rollup declarations fail closed`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource(governed = true))
        val badRollup = DatasetCompiler.compile(
            DatasetDefinition(
                sources = listOf(DatasetSource("o", orderId)),
                subject = "o",
                rollups = listOf(
                    DatasetRollup(
                        alias = "pay",
                        sourceId = paymentId,
                        groupBy = listOf(
                            DatasetRollupKey("tenant_id", "pay.tenant_id"),
                            DatasetRollupKey("order_id", "pay.order_id")
                        ),
                        metrics = listOf(
                            DatasetRollupMetric("bad_sum", DatasetRollupFunction.SUM, from = null),
                            DatasetRollupMetric("card_min", DatasetRollupFunction.MIN, from = "pay.card_last4"),
                        ),
                        filters = listOf("o.status = 'PAID'"),
                    ),
                    DatasetRollup("empty_r", paymentId, emptyList(), emptyList()),
                ),
                joins = listOf(
                    DatasetJoin(
                        alias = "pay",
                        kind = DatasetJoinKind.LEFT,
                        accessMode = JoinAccessMode.REFERENCE_ONLY,
                        on = listOf(
                            DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                            DatasetJoinKey("o.aggregate_id", "pay.order_id")
                        ),
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.aggregate_id"),
                    DatasetColumn("card_min", from = "pay.card_min")
                ),
            ),
            sources,
            "shop",
            "bad_rollup",
            1,
        )
        (badRollup is DatasetCompilation.Invalid).assert().isTrue()
    }

    @Test
    fun `a rollup as the subject is refused as a problem of the definition`() {
        val rollup = DatasetRollup(
            alias = "pay",
            sourceId = paymentId,
            groupBy = listOf(
                DatasetRollupKey("tenant_id", "pay.tenant_id"),
                DatasetRollupKey("order_id", "pay.order_id"),
            ),
            metrics = listOf(DatasetRollupMetric("paid_amount", DatasetRollupFunction.SUM, from = "pay.paid_amount")),
            filters = listOf("pay.status = 'CAPTURED'"),
        )
        // The order joined onto it: each output is a column of the raw table too, so nothing else is wrong of it.
        val joined = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "pay",
            rollups = listOf(rollup),
            joins = listOf(
                DatasetJoin(
                    alias = "o",
                    on = listOf(
                        DatasetJoinKey("pay.tenant_id", "o.tenant_id"),
                        DatasetJoinKey("pay.order_id", "o.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "pay.order_id"),
                DatasetColumn("paid_amount", from = "pay.paid_amount"),
            ),
        )
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        for (definition in listOf(joined, joined.copy(sources = emptyList(), joins = emptyList()))) {
            val compiled = DatasetCompiler.compile(definition, sources, "shop", "paid", 1)
            (compiled is DatasetCompilation.Invalid).assert().isTrue()
            (compiled as DatasetCompilation.Invalid).problems.assert().contains(
                "The subject pay is a rollup: the subject is one of the sources, which a rollup joins.",
            )
        }
    }

    @Test
    fun `invalid semantic and enumValues declarations fail closed`() {
        val sources = mapOf(orderId to orderSource())
        val badSemantics = DatasetCompiler.compile(
            DatasetDefinition(
                sources = listOf(DatasetSource("o", orderId)),
                subject = "o",
                columns = listOf(
                    DatasetColumn(
                        name = "order_id",
                        from = "o.aggregate_id",
                        group = " ",
                        enumValues = listOf(DatasetEnumValue("A"), DatasetEnumValue("A")),
                        semantic = DatasetColumnSemantic(
                            type = "MONEY",
                            currency = "CNY",
                            currencyField = "status",
                            scale = -1,
                        ),
                    ),
                    DatasetColumn(
                        "dec_bad",
                        from = "o.amount",
                        semantic = DatasetColumnSemantic(type = "DECIMAL", scale = 20)
                    ),
                    DatasetColumn(
                        "dur_bad",
                        from = "o.amount",
                        semantic = DatasetColumnSemantic(type = "DURATION", timeUnit = "CENTURIES")
                    ),
                    DatasetColumn(
                        "fmt_bad",
                        from = "o.status",
                        semantic = DatasetColumnSemantic(type = "TEMPORAL_FORMATTED")
                    ),
                    DatasetColumn(
                        "ref_bad",
                        from = "o.status",
                        semantic = DatasetColumnSemantic(type = "REFERENCE", contextName = "shop")
                    ),
                    DatasetColumn("unk_bad", from = "o.status", semantic = DatasetColumnSemantic(type = "NO_SUCH")),
                ),
            ),
            sources,
            "shop",
            "bad_semantics",
            1,
        )
        (badSemantics is DatasetCompilation.Invalid).assert().isTrue()
    }

    @Test
    fun `invalid KPI metric declarations fail closed`() {
        val sources = mapOf(orderId to orderSource())
        val badMetrics = DatasetCompiler.compile(
            DatasetDefinition(
                sources = listOf(DatasetSource("o", orderId)),
                subject = "o",
                columns = listOf(
                    DatasetColumn("order_id", from = "o.aggregate_id"),
                    DatasetColumn("phone", from = "o.state.items.recipientPhone"),
                ),
                metrics = listOf(
                    DatasetMetric("m1", DatasetMetricKind.COUNT, field = "order_id"),
                    DatasetMetric("m2", DatasetMetricKind.SUM, field = null),
                    DatasetMetric("m3", DatasetMetricKind.SUM, field = "phone"),
                    DatasetMetric("m4", DatasetMetricKind.PERCENTILE, field = "order_id", quantile = 1.5),
                    DatasetMetric(
                        "m5",
                        DatasetMetricKind.COUNT,
                        filter = DatasetMetricFilter(field = "missing", value = "X")
                    ),
                    DatasetMetric(
                        "m6",
                        DatasetMetricKind.COUNT,
                        filter = DatasetMetricFilter(field = "order_id", value = "X", values = listOf("Y")),
                    ),
                    DatasetMetric("m1", DatasetMetricKind.COUNT),
                ),
            ),
            sources,
            "shop",
            "bad_metrics",
            1,
        )
        (badMetrics is DatasetCompilation.Invalid).assert().isTrue()
    }
}
