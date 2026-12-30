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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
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
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.CREDIT_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.SHIPMENT_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.creditSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.invoiceSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.typedSource
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/**
 * Contract tests for `DatasetRollup.unnests`, `DatasetRollupMetric.expression`, and right-hand pre-unnest subqueries.
 */
class DatasetRollupUnnestAndPreUnnestTest {
    private fun rollupExpressionDefinition(): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        unnests = listOf(DatasetUnnest("item", "inv.state.items")),
        rollups = listOf(
            DatasetRollup(
                alias = "cr",
                sourceId = CREDIT_ID,
                unnests = listOf(DatasetUnnest("cl", "cr.state.lines")),
                groupBy = listOf(
                    DatasetRollupKey("tenant_id", "cr.tenant_id"),
                    DatasetRollupKey("orig_item_id", "cl.originalItemId"),
                ),
                metrics = listOf(
                    DatasetRollupMetric(
                        name = "signed_cost",
                        function = DatasetRollupFunction.SUM,
                        expression = "if(cl.kind = 'CREDIT', -cl.amount, cl.amount)",
                    ),
                    DatasetRollupMetric("raw_amount", DatasetRollupFunction.SUM, from = "cl.amount"),
                    DatasetRollupMetric(
                        name = "secret_hits",
                        function = DatasetRollupFunction.SUM,
                        expression = "if(cl.secretTag = 'VIP', 1, 0)",
                    ),
                ),
                filters = listOf("cl.qty > 0"),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "cr",
                kind = DatasetJoinKind.LEFT,
                accessMode = JoinAccessMode.MASK_COLUMNS,
                on = listOf(
                    DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                    DatasetJoinKey("item.id", "cr.orig_item_id"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("id", from = "inv.aggregate_id"),
            DatasetColumn("signed_cost", from = "cr.signed_cost"),
            DatasetColumn("raw_amount", from = "cr.raw_amount"),
            DatasetColumn("secret_hits", from = "cr.secret_hits"),
        ),
        identity = null,
    )

    @Test
    fun `rollup unnests and metric expression compile inner ARRAY JOIN and propagate condition sensitivity`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))
        val compiled = DatasetCompiler.compile(rollupExpressionDefinition(), sources, "billing", "invoice_cost", 1)
            as DatasetCompilation.Compiled
        val sql = compiled.artifact.select
        sql.assert()
            .contains("ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl`")
            .doesNotContain("LEFT ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines')")
            .contains("sum(toDecimal256OrNull(JSONExtractString(`cl`, 'amount'), 38)) AS `raw_amount`")
            .contains(
                "sum(if((JSONExtract(`cl`, 'kind', 'Nullable(String)') = 'CREDIT'), -(JSONExtractFloat(concat(toString(",
            )
            .contains("sum(toUInt128(if((JSONExtract(`cl`, 'secretTag', 'Nullable(String)') = 'VIP'), 1, 0)))")
        val secretField = compiled.artifact.fields.first { it.name == "secret_hits" }
        secretField.sensitivity?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        secretField.inputs.assert().containsExactly("$CREDIT_ID/state.lines.secretTag")
        compiled.artifact.approvals.assert().contains(
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.METRIC,
                name = "secret_hits",
                rollup = "cr",
                values = listOf(DatasetSensitiveValue("cl.secretTag", SensitivityLevel.CONFIDENTIAL)),
            ),
        )
    }

    @Test
    fun `rollup rejects non-numeric SUM, dual from and expression, and duplicate unnest alias`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))
        val base = rollupExpressionDefinition()
        fun invalidMetric(metric: DatasetRollupMetric): String {
            val def = base.copy(
                rollups = listOf(base.rollups.single().copy(metrics = listOf(metric))),
                columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
            )
            return (DatasetBinder.bind(def, sources) as DatasetBinder.Result.Invalid).problems.single()
        }
        invalidMetric(DatasetRollupMetric("bad_sum", DatasetRollupFunction.SUM, from = "cl.kind"))
            .assert().contains("SUM").contains("numeric")
        invalidMetric(DatasetRollupMetric("bad", DatasetRollupFunction.SUM, from = "cl.amount", expression = "cl.qty"))
            .assert().contains("both from and expression")
        invalidMetric(DatasetRollupMetric("bad_bin", DatasetRollupFunction.SUM, expression = "cl.kind + 1"))
            .assert().contains("numeric expression")

        val dupAlias = base.copy(
            rollups = listOf(base.rollups.single().copy(unnests = listOf(DatasetUnnest("item", "cr.state.lines")))),
        )
        (DatasetBinder.bind(dupAlias, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert().contains("names one source or unnest only")

        val crossRollupReuse = base.copy(
            rollups = listOf(
                base.rollups.single(),
                DatasetRollup(
                    alias = "cl",
                    sourceId = CREDIT_ID,
                    groupBy = listOf(DatasetRollupKey("tenant_id", "cl.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
        )
        (DatasetBinder.bind(crossRollupReuse, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert().contains("The alias cl names one source only.")
    }

    @Test
    fun `unnest aliases cannot shadow physical columns and output names cannot shadow unnest aliases`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))
        val shadowOuterUnnest = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("state", "inv.state.items"),
                DatasetUnnest("item", "inv.state.items"),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("item", from = "inv.aggregate_id"),
            ),
        )
        (DatasetBinder.bind(shadowOuterUnnest, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert()
            .contains("shadows physical column state on analytics.billing__invoice__state")
            .contains("shadows unnest alias item")

        val shadowRollup = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(
                        DatasetUnnest("aggregate_id", "cr.state.lines"),
                        DatasetUnnest("cl", "cr.state.lines"),
                    ),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("cl", "cl.originalItemId"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cl", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin("cr", listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id")), DatasetJoinKind.LEFT),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(shadowRollup, sources) as DatasetBinder.Result.Invalid).problems.joinToString()
            .assert()
            .contains("shadows physical column aggregate_id on analytics.billing__credit__state")
            .contains("shadows rollup unnest alias cl")
    }

    @Test
    fun `absent rollup unnest path preserves absent Invalid state and keeps serving`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val definition = rollupExpressionDefinition().copy(
            rollups = listOf(
                rollupExpressionDefinition().rollups.single().copy(
                    metrics = listOf(
                        DatasetRollupMetric(
                            name = "signed_cost",
                            function = DatasetRollupFunction.SUM,
                            expression = "if(cl.kind = 'CREDIT', -cl.amount, cl.amount)",
                        ),
                        DatasetRollupMetric("raw_amount", DatasetRollupFunction.SUM, from = "cl.amount"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("signed_cost", from = "cr.signed_cost"),
                DatasetColumn("raw_amount", from = "cr.raw_amount"),
            ),
        )
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "absent_rollup_unnest", 1)
            as DatasetCompilation.Compiled
        val withoutLines = typedSource(
            table = "billing__credit__state",
            aggregate = "credit",
            declaredPaths = listOf("state.kind"),
            pathTypes = listOf(SourcePathType("state.kind", SourcePathType.SCALAR, "string", arrayDepth = 0)),
        )
        val recompiled = DatasetCompiler.compile(
            definition,
            mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to withoutLines),
            "billing",
            "absent_rollup_unnest",
            2,
        ) as DatasetCompilation.Invalid
        recompiled.absent.assert().isTrue()
        DatasetExposure.exposed(compiled.artifact, recompiled).assert().isFalse()
    }

    @Test
    fun `rollup rejects unnesting a sensitive array under REFERENCE_ONLY`() {
        val sources = mapOf(INVOICE_ID to invoiceSource())
        val secretArrId = DatasetFixtures.id("billing__secret_arr__state")
        val confidentialArray = typedSource(
            table = "billing__secret_arr__state",
            aggregate = "secret_arr",
            declaredPaths = listOf("state.secrets", "state.secrets.code"),
            pathTypes = listOf(
                SourcePathType("state.secrets", SourcePathType.ARRAY, arrayDepth = 0),
                SourcePathType("state.secrets.code", SourcePathType.SCALAR, "string", arrayDepth = 1),
            ),
            sensitive = listOf(FieldSensitivity("state.secrets.code", SensitivityLevel.CONFIDENTIAL)),
        )
        val refOnly = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            rollups = listOf(
                DatasetRollup(
                    alias = "sr",
                    sourceId = secretArrId,
                    unnests = listOf(DatasetUnnest("sc", "sr.state.secrets")),
                    groupBy = listOf(DatasetRollupKey("tenant_id", "sr.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "sr",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.REFERENCE_ONLY,
                    on = listOf(DatasetJoinKey("inv.tenant_id", "sr.tenant_id")),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("cnt", from = "sr.cnt")),
        )
        (DatasetBinder.bind(refOnly, sources + (secretArrId to confidentialArray)) as DatasetBinder.Result.Invalid)
            .problems.joinToString().assert().contains("REFERENCE_ONLY").contains("cannot read sensitive values")
    }

    @Test
    fun `right-hand pre-unnest supports multi-level chain, post-join child with ifNull, governed access, and avoids state bloat`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
                DatasetUnnest("btag", "bline.tags"),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.MASK_COLUMNS,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "bline.id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("line_amount", from = "bline.amount"),
                DatasetColumn("tag_code", from = "btag.code"),
            ),
            identity = null,
        )
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "pre_unnest_chain", 1)
            as DatasetCompilation.Compiled
        val sql = compiled.artifact.select
        val kept = "`cr`.`tenant_id` AS `tenant_id`, `cr`.`access` AS `access`, `cr`.`access_region` AS `access_region`"
        sql.assert()
            .contains(
                "\nFROM (SELECT `inv`.`tenant_id` AS `tenant_id`, `inv`.`aggregate_id` AS `aggregate_id`, " +
                    "JSONExtract(`item`, 'id', 'Nullable(String)') AS `__unnest_v_0` " +
                    "FROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv` " +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`) AS `inv`\n",
            )
            .contains(
                "\nGLOBAL LEFT JOIN (SELECT $kept, `cr`.`__unnest_v_0` AS `__unnest_v_0`, " +
                    "`cr`.`__unnest_v_2` AS `__unnest_v_2`, JSONExtract(`btag`, 'code', 'Nullable(String)') AS `__unnest_v_1` " +
                    "FROM (SELECT $kept, `bline` AS `__unnest_bline`, " +
                    "toDecimal256OrNull(JSONExtractString(`bline`, 'amount'), 38) AS `__unnest_v_0`, " +
                    "JSONExtract(`bline`, 'id', 'Nullable(String)') AS `__unnest_v_2` " +
                    "FROM (SELECT $kept, `batch` AS `__unnest_batch` " +
                    "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                    "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'batches') AS `batch`) AS `cr` " +
                    "ARRAY JOIN JSONExtractArrayRaw(`cr`.`__unnest_batch`, 'lines') AS `bline`) AS `cr` " +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`cr`.`__unnest_bline`, 'tags') AS `btag`) AS `cr` " +
                    "ON `inv`.`tenant_id` = `cr`.`tenant_id` AND " +
                    "nullIf(`inv`.`__unnest_v_0`, '') = nullIf(`cr`.`__unnest_v_2`, '')",
            )
            .contains("    `cr`.`__unnest_v_0` AS `line_amount`")
            .contains("    `cr`.`__unnest_v_1` AS `tag_code`")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
        sql.lines().count { it.startsWith("FROM ") }.assert().isEqualTo(1)
    }

    @Test
    fun `normal LEFT JOIN unnest wraps nullable parent in ifNull`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("cl", "cr.state.lines")),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "cr.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("cid", from = "cl.id")),
        )
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "left_unnest_ifnull", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.select.assert()
            .contains("LEFT ARRAY JOIN JSONExtractArrayRaw(ifNull(`cr`.`state`, ''), 'lines') AS `cl`")
    }

    @Test
    fun `right-hand pre-unnest rejects __unnest_ collision, reserved prefix, and tenant spoofing via unnest`() {
        val collidingCredit = creditSource(extraCols = listOf(SourceColumn("__unnest_cl", "String")))
        val collide = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items"), DatasetUnnest("cl", "cr.state.lines")),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "cl.originalItemId"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (
            DatasetBinder.bind(collide, mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to collidingCredit))
                as DatasetBinder.Result.Invalid
            ).problems.single().assert().contains("collides with physical column __unnest_cl")

        val reserved = collide.copy(columns = listOf(DatasetColumn("__unnest_x", from = "inv.aggregate_id")))
        (
            DatasetBinder.bind(reserved, mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource()))
                as DatasetBinder.Result.Invalid
            ).problems.single().assert().contains("reserved prefix __unnest_")

        val spoofSource = typedSource(
            table = "logistics__shipment__state",
            aggregate = "shipment",
            declaredPaths = listOf("state.lines", "state.lines.tenant_id"),
            pathTypes = listOf(
                SourcePathType("state.lines", SourcePathType.ARRAY, arrayDepth = 0),
                SourcePathType("state.lines.tenant_id", SourcePathType.SCALAR, "string", arrayDepth = 1),
            ),
        )
        val spoofTenant = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("sh", SHIPMENT_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("sl", "sh.state.lines")),
            joins = listOf(
                DatasetJoin("sh", listOf(DatasetJoinKey("inv.tenant_id", "sl.tenant_id")), DatasetJoinKind.LEFT),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (
            DatasetBinder.bind(spoofTenant, mapOf(INVOICE_ID to invoiceSource(), SHIPMENT_ID to spoofSource))
                as DatasetBinder.Result.Invalid
            ).problems.joinToString().assert().contains("keys on no tenant")
    }

    @Test
    fun `invalid rollup unnests, rollup expression mismatches, and __unnest_ prefixes fail closed`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        fun sumExpr(name: String, expr: String) =
            DatasetRollupMetric(name, DatasetRollupFunction.SUM, expression = expr)
        val badRollupUnnests = DatasetDefinition(
            sources = listOf(DatasetSource("__unnest_s", INVOICE_ID), DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("__unnest_u", "inv.state.items")),
            rollups = listOf(
                DatasetRollup(
                    alias = "__unnest_r",
                    sourceId = CREDIT_ID,
                    groupBy = listOf(DatasetRollupKey("tenant_id", "__unnest_r.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(
                        DatasetUnnest("bad alias", "cr.state.lines"),
                        DatasetUnnest("__access_u", "cr.state.lines"),
                        DatasetUnnest("__unnest_ru", "cr.state.lines"),
                        DatasetUnnest("wrong_parent", "inv.state.items"),
                        DatasetUnnest("not_ref", "1 + 2"),
                        DatasetUnnest("cl1", "cr.state.lines"),
                        DatasetUnnest("cl2", "cr.state.batches"),
                    ),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("__unnest_k", "cr.aggregate_id"),
                    ),
                    metrics = listOf(
                        sumExpr("bad_expr", "concat(cl1.kind, 'x')"),
                        sumExpr("parse_err", "cl1.amount +"),
                        sumExpr("bad_cmp", "if(cl1.amount = '', 1, 0)"),
                        DatasetRollupMetric("sec_cnt", DatasetRollupFunction.COUNT, expression = "cl1.secretTag"),
                    ),
                    filters = listOf("cl1.amount = ''", "inv.state.status = 'OPEN'"),
                ),
            ),
            joins = listOf(
                DatasetJoin("cr", listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id")), DatasetJoinKind.LEFT),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
            filters = listOf("inv.state.status = 'OPEN' AND inv.state.seqNo > 0"),
        )
        val invalid = DatasetBinder.bind(badRollupUnnests, sources) as DatasetBinder.Result.Invalid
        invalid.problems.joinToString().assert()
            .contains("reserved prefix __unnest_")
            .contains("reserved prefix __access_")
            .contains("Cartesian product")
            .contains("numeric expression")
            .contains("compares numeric path cl1.amount")
    }

    @Test
    fun `chained three-hop linked unnests and AND-filtered siblings bind cleanly`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val andLinked = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("adj", "inv.state.adjustments"),
                DatasetUnnest("cl", "cr.state.lines"),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "cl.originalItemId"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("delta", from = "adj.delta"),
                DatasetColumn("camt", from = "cl.amount"),
            ),
            filters = listOf("item.id = adj.itemId AND inv.state.status = 'OPEN'"),
        )
        (DatasetBinder.bind(andLinked, sources) is DatasetBinder.Result.Bound).assert().isTrue()
    }

    @Test
    fun `top-level chained nested unnests should emit at most one ARRAY JOIN per SELECT level`() {
        val sources = mapOf(CREDIT_ID to creditSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("cr", CREDIT_ID)),
            subject = "cr",
            unnests = listOf(
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
            ),
            columns = listOf(
                DatasetColumn("id", from = "cr.aggregate_id"),
                DatasetColumn("batch_id", from = "batch.id"),
                DatasetColumn("line_id", from = "bline.id"),
                DatasetColumn("line_amount", from = "bline.amount"),
            ),
            identity = null,
        )
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "nested_top_level", 1)
            as DatasetCompilation.Compiled
        maxArrayJoinsPerSelect(compiled.artifact.select).assert()
            .describedAs(compiled.artifact.select)
            .isLessThanOrEqualTo(1)
    }

    @Test
    fun `rollup chained nested unnests should emit at most one ARRAY JOIN per SELECT level`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(
                        DatasetUnnest("batch", "cr.state.batches"),
                        DatasetUnnest("bline", "batch.lines"),
                    ),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("line_id", "bline.id"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("total_amount", DatasetRollupFunction.SUM, from = "bline.amount"),
                    ),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "cr.line_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("total_amount", from = "cr.total_amount"),
            ),
            identity = "id",
        )
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "nested_rollup", 1)
            as DatasetCompilation.Compiled
        maxArrayJoinsPerSelect(compiled.artifact.select).assert()
            .describedAs(compiled.artifact.select)
            .isLessThanOrEqualTo(1)
    }

    @Test
    fun `pre-unnest chained nested unnests should emit at most one ARRAY JOIN per SELECT level`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.MASK_COLUMNS,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "bline.id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("line_amount", from = "bline.amount"),
            ),
            identity = null,
        )
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "nested_pre_unnest", 1)
            as DatasetCompilation.Compiled
        maxArrayJoinsPerSelect(compiled.artifact.select).assert()
            .describedAs(compiled.artifact.select)
            .isLessThanOrEqualTo(1)
    }
}

/** Counts the maximum number of `ARRAY JOIN` clauses appearing inside any single `SELECT` level of [sql]. */
internal fun maxArrayJoinsPerSelect(sql: String): Int {
    val stack = ArrayDeque<IntArray>()
    var depth = 0
    var maxCount = 0
    var previousWord = ""
    var i = 0
    while (i < sql.length) {
        when (val ch = sql[i]) {
            '\'', '`' -> {
                i = skipSqlQuoted(sql, i, ch)
                previousWord = ""
            }
            '(' -> {
                depth++
                i++
                previousWord = ""
            }
            ')' -> {
                maxCount = popClosedSelects(stack, depth, maxCount)
                depth = (depth - 1).coerceAtLeast(0)
                i++
                previousWord = ""
            }
            else -> if (ch.isLetter() || ch == '_') {
                val end = sqlWordEnd(sql, i)
                val word = sql.substring(i, end).uppercase()
                maxCount = recordSelectWord(stack, depth, previousWord, word, maxCount)
                previousWord = word
                i = end
            } else {
                i++
            }
        }
    }
    stack.forEach { maxCount = maxOf(maxCount, it[1]) }
    return maxCount
}

private fun skipSqlQuoted(sql: String, start: Int, quote: Char): Int {
    var i = start + 1
    while (i < sql.length) {
        if (sql[i] == '\\' && quote == '\'') {
            i += 2
        } else if (sql[i] == quote) {
            i++
            if (i < sql.length && sql[i] == quote) i++ else break
        } else {
            i++
        }
    }
    return i
}

private fun sqlWordEnd(sql: String, start: Int): Int {
    var i = start
    while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
    return i
}

private fun popClosedSelects(stack: ArrayDeque<IntArray>, depth: Int, maxCount: Int): Int {
    var max = maxCount
    while (stack.isNotEmpty() && stack.last()[0] >= depth) {
        max = maxOf(max, stack.removeLast()[1])
    }
    return max
}

private fun recordSelectWord(
    stack: ArrayDeque<IntArray>,
    depth: Int,
    previousWord: String,
    word: String,
    maxCount: Int,
): Int {
    if (word == "SELECT") {
        stack.addLast(intArrayOf(depth, 0))
        return maxCount
    }
    if (word == "JOIN" && previousWord == "ARRAY") {
        val frame = stack.lastOrNull { it[0] == depth } ?: return maxCount
        frame[1]++
        return maxOf(maxCount, frame[1])
    }
    return maxCount
}
