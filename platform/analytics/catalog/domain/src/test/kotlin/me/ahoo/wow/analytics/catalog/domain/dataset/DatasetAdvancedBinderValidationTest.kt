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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricFilter
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

class DatasetAdvancedBinderValidationTest {
    private val orderId = DatasetFixtures.id("shop__order__state")
    private val paymentId = DatasetFixtures.id("shop__payment__state")

    private fun orderSource(vararg marks: FieldSensitivity): SourceState = SourceState().apply {
        val cols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("state", "String"),
            SourceColumn("amount", "Decimal(18, 2)"),
            SourceColumn("status", "String"),
        )
        val sens = (listOf(FieldSensitivity("state.items.phone", SensitivityLevel.DISPLAY, keepPrefix = 3)) + marks)
            .associateBy { it.path }.values.toList()
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__order__state",
                tableUuid = "u-o",
                tableEngine = "ReplacingMergeTree",
                columns = cols,
                enrichment = WowEnrichment("shop-svc", "shop", "order", "state", "TENANT", "fp", "w", "t", access = "default"),
                tenantColumn = "tenant_id",
                sensitivity = SourceSensitivity.claimed(sens, cols),
                claimed = SourceSensitivity.claimed(sens, cols),
                declaredPaths = listOf(
                    "state.items",
                    "state.items.sku",
                    "state.items.phone",
                    "state.items.tags",
                    "state.wallets",
                    "state.wallets.{key}",
                    "state.wallets.{key}.cards",
                    "state.wallets.{key}.cards.number",
                ),
                describedColumns = cols,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun paymentSource(): SourceState = SourceState().apply {
        val cols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("order_id", "String"),
            SourceColumn("paid_amount", "Decimal(18, 2)"),
            SourceColumn("card", "String"),
        ) + DatasetFixtures.ACCESS_COLUMNS
        val sens = listOf(FieldSensitivity("card", SensitivityLevel.DISPLAY, keepSuffix = 4))
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__payment__state",
                tableUuid = "u-p",
                tableEngine = "ReplacingMergeTree",
                columns = cols,
                enrichment = WowEnrichment("shop-svc", "shop", "payment", "state", "TENANT", "fp2", "w", "t", access = "default"),
                tenantColumn = "tenant_id",
                sensitivity = SourceSensitivity.claimed(sens, cols),
                claimed = SourceSensitivity.claimed(sens, cols),
                declaredPaths = emptyList(),
                describedColumns = cols,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    @Test
    fun `rollup validation rejects invalid aliases, missing sources, bad refs, missing tenant key and bad filters`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup("bad alias", paymentId, emptyList(), emptyList()),
                DatasetRollup("__access_r", paymentId, emptyList(), emptyList()),
                DatasetRollup("o", paymentId, emptyList(), emptyList()),
                DatasetRollup("missing_src", "warehouse.clickhouse.db.missing", emptyList(), emptyList()),
                DatasetRollup(
                    alias = "p1",
                    sourceId = paymentId,
                    groupBy = listOf(
                        DatasetRollupKey("bad key", "p1.order_id"),
                        DatasetRollupKey("__access_k", "p1.order_id"),
                        DatasetRollupKey("dup", "p1.order_id"),
                        DatasetRollupKey("dup", "1 + 2"),
                        DatasetRollupKey("bad_syntax", "p1.."),
                        DatasetRollupKey("wrong_alias", "o.aggregate_id"),
                        DatasetRollupKey("no_col", "p1.no_such_col"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("bad m", DatasetRollupFunction.COUNT),
                        DatasetRollupMetric("m_bad_ref", DatasetRollupFunction.SUM, from = "p1.no_such_col"),
                    ),
                    filters = listOf("p1..broken", "p1.no_such_col = 'x'"),
                ),
            ),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
        )
        val result = DatasetCompiler.compile(definition, sources, "shop", "bad_rollups", 1)
            as DatasetCompilation.Invalid
        result.problems.any { "not a name" in it }.assert().isTrue()
        result.problems.any { "reserved prefix" in it }.assert().isTrue()
        result.problems.any { "must include its tenant column" in it }.assert().isTrue()
        result.problems.any { "declared once only" in it }.assert().isTrue()
    }

    @Test
    fun `rollup with sensitive filter and metric records approvals when compiled`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "p",
                    sourceId = paymentId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "p.tenant_id"),
                        DatasetRollupKey("order_id", "p.order_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("max_card", DatasetRollupFunction.MAX, from = "p.card")),
                    filters = listOf("p.card != ''"),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "p",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "p.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "p.order_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("max_card", from = "p.max_card"),
            ),
        )
        val compiled = DatasetCompiler.compile(definition, sources, "shop", "sens_rollup", 1)
            as DatasetCompilation.Compiled
        val card = listOf(DatasetSensitiveValue("p.card", SensitivityLevel.DISPLAY))
        compiled.artifact.approvals.assert().containsExactlyInAnyOrder(
            DatasetApproval.SensitiveRead(DatasetReadUse.METRIC, "max_card", rollup = "p", values = card),
            DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "1", rollup = "p", values = card),
        )
    }

    @Test
    fun `unnest validation rejects reserved prefix, bad syntax, non-ref, rollup source, missing or non-json column and undeclared path`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "p",
                    sourceId = paymentId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "p.tenant_id"),
                        DatasetRollupKey("order_id", "p.order_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            unnests = listOf(
                DatasetUnnest("__access_u", "o.state.items"),
                DatasetUnnest("u_syntax", "o..bad"),
                DatasetUnnest("u_expr", "1 + 2"),
                DatasetUnnest("u_rollup", "p.order_id"),
                DatasetUnnest("u_nocol", "o.missing_col"),
                DatasetUnnest("u_nonjson", "o.amount"),
                DatasetUnnest("u_undeclared", "o.state.secret_array"),
            ),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
        )
        val result = DatasetCompiler.compile(definition, sources, "shop", "bad_unnests", 1)
            as DatasetCompilation.Invalid
        result.problems.any { "reserved prefix" in it }.assert().isTrue()
        result.problems.any { "not a rollup" in it }.assert().isTrue()
        result.problems.any { "not a JSON column" in it }.assert().isTrue()
        result.problems.any { "not a column" in it }.assert().isTrue()
    }

    @Test
    fun `semantic validation rejects invalid epoch, pattern, currency, currencyField and tenantField`() {
        val sources = mapOf(orderId to orderSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn(
                    "c_ep",
                    from = "o.amount",
                    semantic = DatasetColumnSemantic("TEMPORAL_EPOCH", timeUnit = "BAD")
                ),
                DatasetColumn(
                    "c_fmt",
                    from = "o.status",
                    semantic = DatasetColumnSemantic("TEMPORAL_FORMATTED", pattern = "[[invalid")
                ),
                DatasetColumn("c_cur", from = "o.amount", semantic = DatasetColumnSemantic("MONEY", currency = "ZZZ")),
                DatasetColumn(
                    "c_cf",
                    from = "o.amount",
                    semantic = DatasetColumnSemantic("MONEY", currencyField = "status")
                ),
                DatasetColumn(
                    "c_ref",
                    from = "o.status",
                    semantic = DatasetColumnSemantic(
                        "REFERENCE",
                        contextName = "shop",
                        aggregateName = "order",
                        tenantField = " "
                    ),
                ),
            ),
        )
        val result = DatasetCompiler.compile(definition, sources, "shop", "bad_sem", 1) as DatasetCompilation.Invalid
        result.problems.any { "unsupported timeUnit" in it }.assert().isTrue()
        result.problems.any { "invalid date pattern" in it }.assert().isTrue()
        result.problems.any { "invalid ISO 4217 currency" in it }.assert().isTrue()
        result.problems.any { "currencyField) requires scale" in it }.assert().isTrue()
        result.problems.any { "tenantField must not be blank" in it }.assert().isTrue()
    }

    @Test
    fun `metric validation rejects invalid names, blank group, unknown field, non-percentile quantile and bad filters`() {
        val sources = mapOf(orderId to orderSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("phone", from = "o.state.items.phone"),
            ),
            metrics = listOf(
                DatasetMetric("bad name", DatasetMetricKind.COUNT),
                DatasetMetric("__access_m", DatasetMetricKind.COUNT),
                DatasetMetric("m_grp", DatasetMetricKind.COUNT, group = " "),
                DatasetMetric("m_unk", DatasetMetricKind.SUM, field = "no_such"),
                DatasetMetric("m_q", DatasetMetricKind.SUM, field = "order_id", quantile = 0.5),
                DatasetMetric("m_sf", DatasetMetricKind.COUNT, filter = DatasetMetricFilter("phone", value = "1")),
                DatasetMetric("m_ef", DatasetMetricKind.COUNT, filter = DatasetMetricFilter("order_id")),
            ),
        )
        val result = DatasetCompiler.compile(
            definition,
            sources,
            "shop",
            "bad_metrics",
            1
        ) as DatasetCompilation.Invalid
        result.problems.any { "does not accept quantile" in it }.assert().isTrue()
        result.problems.any { "cannot reference sensitive column" in it }.assert().isTrue()
    }

    private fun sensitiveRollup(): DatasetRollup = DatasetRollup(
        alias = "p",
        sourceId = paymentId,
        groupBy = listOf(
            DatasetRollupKey("tenant_id", "p.tenant_id"),
            DatasetRollupKey("order_id", "p.order_id"),
        ),
        metrics = listOf(
            DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT),
            DatasetRollupMetric("max_card", DatasetRollupFunction.MAX, from = "p.card"),
        ),
    )

    @Test
    fun `binder rejects unjoined unnest refs, rollup sub-paths, unknown rollup outputs and metric join keys`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId), DatasetSource("o2", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest("u2", "o2.state.items")),
            rollups = listOf(sensitiveRollup()),
            joins = listOf(
                DatasetJoin(
                    alias = "p",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "p.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "p.order_id"),
                        DatasetJoinKey("u2.sku", "p.cnt"),
                    ),
                ),
                DatasetJoin(
                    alias = "o2",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "o2.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "o2.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("bad_sub", from = "p.order_id.sub"),
                DatasetColumn("bad_out", from = "p.no_such_output"),
            ),
        )
        val result = DatasetCompiler.compile(definition, sources, "shop", "bad_binder_adv", 1)
            as DatasetCompilation.Invalid
        result.problems.any { "before u2 is joined" in it }.assert().isTrue()
        result.problems.any { "must be a groupBy key" in it }.assert().isTrue()
        result.problems.any { "has no sub-path" in it }.assert().isTrue()
        result.problems.any { "is not an output of rollup" in it }.assert().isTrue()
    }

    @Test
    fun `binder rejects REFERENCE_ONLY join on rollup that reads sensitive values`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            rollups = listOf(sensitiveRollup()),
            joins = listOf(
                DatasetJoin(
                    alias = "p",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.REFERENCE_ONLY,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "p.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "p.order_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
        )
        val result = DatasetCompiler.compile(definition, sources, "shop", "bad_sens_ref_only", 1)
            as DatasetCompilation.Invalid
        result.problems.any { "cannot read sensitive values" in it }.assert().isTrue()
    }

    private fun rolledUp(keys: List<DatasetRollupKey>, on: List<DatasetJoinKey>, mode: JoinAccessMode? = null) =
        DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "p",
                    sourceId = paymentId,
                    groupBy = keys,
                    metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, from = "p.paid_amount")),
                ),
            ),
            joins = listOf(DatasetJoin(alias = "p", kind = DatasetJoinKind.LEFT, accessMode = mode, on = on)),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("paid", from = "p.paid")
            ),
        )

    private val tenantKey = DatasetRollupKey("tenant_id", "p.tenant_id")
    private val cardKey = DatasetRollupKey("card", "p.card")
    private val onTenant = DatasetJoinKey("o.tenant_id", "p.tenant_id")

    private fun compile(definition: DatasetDefinition, orders: SourceState = orderSource()) = DatasetCompiler.compile(
        definition,
        mapOf(orderId to orders, paymentId to paymentSource()),
        "shop",
        "reasons",
        1,
    )

    private fun reasons(definition: DatasetDefinition, orders: SourceState = orderSource()): List<DatasetApproval> =
        (compile(definition, orders) as DatasetCompilation.Compiled).artifact.approvals

    @Test
    fun `a rollup's sensitive group key should take an approver once, shown or not`() {
        val joined = listOf(onTenant, DatasetJoinKey("o.aggregate_id", "p.order_id"))
        val order = DatasetRollupKey("order_id", "p.order_id")
        val pCard = listOf(DatasetSensitiveValue("p.card", SensitivityLevel.DISPLAY))
        reasons(rolledUp(listOf(tenantKey, order), joined)).assert().isEmpty()
        reasons(rolledUp(listOf(tenantKey, order, cardKey), joined)).assert().containsExactly(
            DatasetApproval.RollupKeysOmitted("p", listOf("card")),
            DatasetApproval.SensitiveRead(DatasetReadUse.GROUP_KEY, "card", rollup = "p", values = pCard),
        )
        // A key its join names already is not named twice; another key of the same value is.
        val onCard = listOf(onTenant, DatasetJoinKey("o.aggregate_id", "p.card"))
        val join = DatasetApproval.SensitiveRead(DatasetReadUse.JOIN_KEY, "p", values = pCard)
        reasons(rolledUp(listOf(tenantKey, cardKey), onCard)).assert().containsExactly(join)
        reasons(rolledUp(listOf(tenantKey, cardKey, DatasetRollupKey("again", "p.card")), onCard)).assert()
            .containsExactly(
                join,
                DatasetApproval.SensitiveRead(DatasetReadUse.GROUP_KEY, "again", rollup = "p", values = pCard),
            )
        // A key named otherwise than its value: its join names the key alone.
        val renamed = listOf(onTenant, DatasetJoinKey("o.aggregate_id", "p.k"))
        reasons(rolledUp(listOf(tenantKey, DatasetRollupKey("k", "p.card")), renamed)).assert().containsExactly(
            DatasetApproval.SensitiveRead(
                DatasetReadUse.JOIN_KEY,
                "p",
                values = listOf(DatasetSensitiveValue("p.k", SensitivityLevel.DISPLAY)),
            ),
            DatasetApproval.SensitiveRead(DatasetReadUse.GROUP_KEY, "k", rollup = "p", values = pCard),
        )
        // Each rollup's keys are those of its own join.
        val one = rolledUp(listOf(tenantKey, cardKey), onCard)
        val two = one.copy(
            rollups = one.rollups + one.rollups.single().copy(
                alias = "q",
                groupBy = listOf("tenant_id", "order_id", "card").map { DatasetRollupKey(it, "q.$it") },
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
            ),
            joins = one.joins + DatasetJoin(
                alias = "q",
                kind = DatasetJoinKind.LEFT,
                on = listOf(
                    DatasetJoinKey("o.tenant_id", "q.tenant_id"),
                    DatasetJoinKey("o.aggregate_id", "q.order_id")
                ),
            ),
        )
        reasons(two).assert().containsExactly(
            join,
            DatasetApproval.RollupKeysOmitted("q", listOf("card")),
            DatasetApproval.SensitiveRead(
                DatasetReadUse.GROUP_KEY,
                "card",
                rollup = "q",
                values = listOf(DatasetSensitiveValue("q.card", SensitivityLevel.DISPLAY)),
            ),
        )
    }

    @Test
    fun `a REFERENCE_ONLY join of a rollup with a sensitive group key should be refused`() {
        val keys = listOf(tenantKey, DatasetRollupKey("order_id", "p.order_id"))
        val joined = listOf(onTenant, DatasetJoinKey("o.aggregate_id", "p.order_id"))
        val exempt = JoinAccessMode.REFERENCE_ONLY
        compile(rolledUp(keys, joined, exempt)).assert().isInstanceOf(DatasetCompilation.Compiled::class.java)
        (compile(rolledUp(keys + cardKey, joined, exempt)) as DatasetCompilation.Invalid).problems.assert()
            .containsExactly("The join of p uses REFERENCE_ONLY and its rollup cannot read sensitive values.")
    }

    @Test
    fun `expanding a sensitive array should take an approver, and one with sensitive values inside should not`() {
        fun unnest(alias: String, ref: String, level: SensitivityLevel) = DatasetApproval.SensitiveRead(
            DatasetReadUse.UNNEST,
            alias,
            values = listOf(DatasetSensitiveValue(ref, level)),
        )
        val expanded = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest("item", "o.state.items"), DatasetUnnest("tag", "item.tags")),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id")),
        )
        reasons(expanded).assert().isEmpty()
        val confidential = SensitivityLevel.CONFIDENTIAL
        reasons(expanded, orderSource(FieldSensitivity("state.items.tags", confidential))).assert()
            .containsExactly(unnest("tag", "o.state.items.tags", confidential))
        val both = listOf(
            unnest("item", "o.state.items", confidential),
            unnest("tag", "o.state.items.tags", confidential),
        )
        reasons(expanded, orderSource(FieldSensitivity("state.items", confidential))).assert().isEqualTo(both)
        val reviewed = orderSource().apply {
            onSourcing(SourceSensitivityReviewed(listOf(FieldSensitivity("state", confidential))))
        }
        reasons(expanded, reviewed).assert().isEqualTo(both)
        // The highest of the marks that hold it.
        val display = SensitivityLevel.DISPLAY
        val marks =
            arrayOf(FieldSensitivity("state.items", display), FieldSensitivity("state.items.tags", confidential))
        reasons(expanded, orderSource(*marks)).assert().containsExactly(
            unnest("item", "o.state.items", display),
            unnest("tag", "o.state.items.tags", confidential),
        )
        // Every value of its elements confidential: a query folds the array, so that its length does not show.
        val values = listOf("sku", "phone", "tags").map { FieldSensitivity("state.items.$it", confidential) }
        val folded = orderSource(*values.toTypedArray())
        reasons(expanded.copy(unnests = expanded.unnests.take(1)), folded).assert()
            .containsExactly(unnest("item", "o.state.items", confidential))
        reasons(expanded.copy(unnests = expanded.unnests.take(1)), orderSource(*values.drop(1).toTypedArray())).assert()
            .isEmpty()
        val shown = values.drop(1).toTypedArray() + FieldSensitivity("state.items.sku", display)
        reasons(expanded.copy(unnests = expanded.unnests.take(1)), orderSource(*shown)).assert().isEmpty()
        // The length of an array marked lower is protected as its values are.
        val lower = values.toTypedArray() + FieldSensitivity("state.items", display)
        reasons(expanded.copy(unnests = expanded.unnests.take(1)), orderSource(*lower)).assert()
            .containsExactly(unnest("item", "o.state.items", confidential))
        // Under a map's key, whose name the definition gives.
        val keyed = expanded.copy(unnests = listOf(DatasetUnnest("card", "o.state.wallets.main.cards")))
        reasons(keyed, orderSource(FieldSensitivity("state.wallets.{key}.cards.number", confidential))).assert()
            .containsExactly(unnest("card", "o.state.wallets.main.cards", confidential))
        val main = FieldSensitivity("state.wallets.main.cards.number", confidential)
        reasons(keyed, orderSource(main)).assert()
            .containsExactly(unnest("card", "o.state.wallets.main.cards", confidential))
        // The whole document, whose mark is that of the values inside it until a reviewer marks the document.
        val documents = expanded.copy(unnests = listOf(DatasetUnnest("part", "o.state")))
        reasons(documents).assert().isEmpty()
        reasons(documents, reviewed).assert()
            .containsExactly(unnest("part", "o.state", confidential))
    }

    @Test
    fun `compiler handles nullable inequality filters over unnest and rollup and sensitive rollup groupBy keys`() {
        val sources = mapOf(orderId to orderSource(), paymentId to paymentSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId)),
            subject = "o",
            unnests = listOf(DatasetUnnest("item", "o.state.items")),
            rollups = listOf(
                DatasetRollup(
                    alias = "p",
                    sourceId = paymentId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "p.tenant_id"),
                        DatasetRollupKey("order_id", "p.order_id"),
                        DatasetRollupKey("card", "p.card"),
                    ),
                    metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, from = "p.paid_amount")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "p",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.RESTRICT,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "p.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "p.order_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("card", from = "p.card"),
                DatasetColumn("paid", from = "p.paid"),
            ),
            filters = listOf("item.sku != 'X'", "p.paid != 0"),
        )
        val compiled = DatasetCompiler.compile(definition, sources, "shop", "null_ineq_adv", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.select.assert()
            .contains("OR isNull(`p`.`paid`)")
            .contains("`p`.`card` AS `card`")
    }
}
