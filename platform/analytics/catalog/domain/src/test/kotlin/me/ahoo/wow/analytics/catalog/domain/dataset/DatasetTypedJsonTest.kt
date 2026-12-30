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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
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
 * Contract tests for typed JSON extraction (`wow_catalog.path_types`), bidirectional `retyped` exposure checks,
 * binder type-mismatch guards, join-key typing/`nullIf`, depth checks, and Cartesian-product guards.
 */
class DatasetTypedJsonTest {
    @Test
    fun `typed JSON extraction emits exact ClickHouse functions, wideScale protection, nullable NE, and sensitive toString`() {
        val sources = mapOf(INVOICE_ID to invoiceSource())
        val definition = typedExtractionDefinition()
        val compiled = DatasetCompiler.compile(definition, sources, "billing", "typed_items", 1)
            as DatasetCompilation.Compiled
        val sql = compiled.artifact.select
        sql.assert()
            .contains("JSONExtract(`inv`.`state`, 'seqNo', 'Nullable(Int64)') AS `seq_no`")
            .contains("toInt256OrNull(JSONExtractString(`inv`.`state`, 'bigCounter')) AS `big_int`")
            .contains("JSONExtract(`inv`.`state`, 'exchangeRate', 'Nullable(Float64)') AS `rate`")
            .contains("JSONExtract(`inv`.`state`, 'active', 'Nullable(Bool)') AS `active`")
            .contains("JSONExtract(`inv`.`state`, 'status', 'Nullable(String)') AS `status`")
            .contains("JSONExtract(`item`, 'qty', 'Nullable(Int64)') AS `qty`")
            .contains("toDecimal256OrNull(JSONExtractString(`item`, 'amount'), 38) AS `amount`")
            .contains("toDecimal64(toDecimal256OrNull(JSONExtractString(`item`, 'amount'), 38), 2) AS `amount_2dp`")
            .contains(
                "JSONExtractFloat(concat(toString(toDecimal256OrNull(JSONExtractString(`item`, 'amount'), 38)), 'e0'))) AS `extended`"
            )
            .contains("toString(toDecimal256OrNull(JSONExtractString(`item`, 'secretCost'), 38)) AS `secret_cost`")
            .contains("JSONExtract(`item`, 'secretNote', 'Nullable(String)') AS `secret_note`")
            .contains(
                "toDecimal256OrNull(JSONExtractString(`inv`.`state`, 'wallets', 'usd', 'balance'), 38) AS `wallet_bal`"
            )
            .contains("toString(JSONLength(`inv`.`state`, 'items')) AS `items_len`")
            .contains("JSONLength(`item`, 'tags') AS `tags_len`")
            .contains(
                "((JSONExtract(`item`, 'qty', 'Nullable(Int64)') != 0) OR isNull(JSONExtract(`item`, 'qty', 'Nullable(Int64)')))"
            )
        compiled.artifact.sourceColumns.orEmpty().assert().contains(
            SourceColumn("$INVOICE_ID/state.seqNo", "Nullable(Int64)"),
            SourceColumn("$INVOICE_ID/state.bigCounter", "Nullable(Int256)"),
            SourceColumn("$INVOICE_ID/state.exchangeRate", "Nullable(Float64)"),
            SourceColumn("$INVOICE_ID/state.active", "Nullable(Bool)"),
            SourceColumn("$INVOICE_ID/state.items.qty", "Nullable(Int64)"),
            SourceColumn("$INVOICE_ID/state.items.amount", "Nullable(Decimal(76, 38))"),
            SourceColumn("$INVOICE_ID/state.wallets.usd.balance", "Nullable(Decimal(76, 38))"),
        )
    }

    private fun typedExtractionDefinition(): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        unnests = listOf(DatasetUnnest("item", "inv.state.items")),
        columns = listOf(
            DatasetColumn("id", from = "inv.aggregate_id"),
            DatasetColumn("seq_no", from = "inv.state.seqNo"),
            DatasetColumn("big_int", from = "inv.state.bigCounter"),
            DatasetColumn("rate", from = "inv.state.exchangeRate"),
            DatasetColumn("active", from = "inv.state.active"),
            DatasetColumn("status", from = "inv.state.status"),
            DatasetColumn("sku", from = "item.sku"),
            DatasetColumn("qty", from = "item.qty"),
            DatasetColumn("amount", from = "item.amount"),
            DatasetColumn("amount_2dp", expression = "toDecimal64(item.amount, 2)"),
            DatasetColumn("extended", expression = "item.qty * item.amount"),
            DatasetColumn("secret_cost", from = "item.secretCost"),
            DatasetColumn("secret_note", from = "item.secretNote"),
            DatasetColumn("wallet_bal", from = "inv.state.wallets.usd.balance"),
            DatasetColumn("items_len", expression = "length(inv.state.items)"),
            DatasetColumn("tags_len", expression = "length(item.tags)"),
        ),
        filters = listOf("item.qty != 0"),
        identity = null,
    )

    private fun partialCompileWithAbsent(def: DatasetDefinition, invoice: SourceState = invoiceSource()) =
        DatasetCompiler.compile(
            def.copy(
                sources = def.sources + DatasetSource("absent", SHIPMENT_ID),
                joins = listOf(
                    DatasetJoin(
                        "absent",
                        on = listOf(DatasetJoinKey("inv.tenant_id", "absent.tenant_id")),
                        kind = DatasetJoinKind.LEFT,
                    ),
                ),
            ),
            mapOf(INVOICE_ID to invoice, SHIPMENT_ID to null),
            "billing",
            "partial",
            4,
        ) as DatasetCompilation.Invalid

    @Test
    fun `retyped detects typed JSON path addition, change, and removal bidirectionally on Compiled and Invalid`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items")),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("amount", from = "item.amount"),
                DatasetColumn("wallet_bal", from = "inv.state.wallets.usd.balance"),
            ),
            identity = null,
        )
        val untyped = DatasetCompiler.compile(
            definition,
            mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            "billing",
            "retype_test",
            1,
        ) as DatasetCompilation.Compiled
        val typed = DatasetCompiler.compile(
            definition,
            mapOf(INVOICE_ID to invoiceSource()),
            "billing",
            "retype_test",
            2,
        ) as DatasetCompilation.Compiled
        val floatTypes = INVOICE_PATH_TYPES.map {
            if (it.path == "state.items.amount") it.copy(format = null) else it
        }
        val changed = DatasetCompiler.compile(
            definition,
            mapOf(INVOICE_ID to invoiceSource(pathTypes = floatTypes)),
            "billing",
            "retype_test",
            3,
        ) as DatasetCompilation.Compiled

        DatasetExposure.retyped(untyped.artifact, typed).joinToString()
            .assert().contains("was Nullable(String)").contains("Nullable(Decimal(76, 38))")
        DatasetExposure.exposed(untyped.artifact, typed).assert().isTrue()
        DatasetExposure.retyped(typed.artifact, changed).single()
            .assert().contains("was Nullable(Decimal(76, 38))").contains("Nullable(Float64)")
        DatasetExposure.retyped(typed.artifact, untyped).joinToString()
            .assert().contains("was Nullable(Decimal(76, 38))").contains("is Nullable(String) now")

        val invalidSame = partialCompileWithAbsent(definition)
        DatasetExposure.retyped(typed.artifact, invalidSame).assert().isEmpty()
        DatasetExposure.retyped(untyped.artifact, invalidSame).joinToString()
            .assert().contains("was Nullable(String)").contains("Nullable(Decimal(76, 38))")
    }

    @Test
    fun `retyped ignores vanished paths on Invalid`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items")),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("amount", from = "item.amount"),
            ),
            identity = null,
        )
        val typed = DatasetCompiler.compile(
            definition,
            mapOf(INVOICE_ID to invoiceSource()),
            "billing",
            "retype_lost_test",
            1,
        ) as DatasetCompilation.Compiled
        val invalidLost = DatasetCompilation.Invalid(
            problems = listOf("enrichment lost"),
            absent = true,
            sourceColumns = listOf(
                SourceColumn("$INVOICE_ID/tenant_id", "String"),
                SourceColumn("$INVOICE_ID/aggregate_id", "String"),
                SourceColumn("$INVOICE_ID/state", "String"),
            ),
        )
        DatasetExposure.retyped(typed.artifact, invalidLost).assert().isEmpty()
    }

    @Test
    fun `retyped and typeOf prefer explicit paths and more specific wildcards`() {
        val wildcardSource = typedSource(
            table = "billing__wc__state",
            aggregate = "wc",
            declaredPaths = listOf("state.nested.{key}.{key}", "state.nested.exact.{key}", "state.nested.exact.note"),
            pathTypes = listOf(
                SourcePathType("state.nested.{key}.{key}", SourcePathType.SCALAR, "number", "decimal", 0),
                SourcePathType("state.nested.exact.{key}", SourcePathType.SCALAR, "integer", "int64", 0),
                SourcePathType("state.nested.exact.note", SourcePathType.SCALAR, "string", arrayDepth = 0),
            ),
        )
        fun chType(vararg path: String) =
            DatasetPathTypes.clickHouseTypeOf(wildcardSource, DatasetExpression.Ref("wc", "state", path.toList()))
        chType("nested", "exact", "note").assert().isEqualTo("Nullable(String)")
        chType("nested", "exact", "other").assert().isEqualTo("Nullable(Int64)")
        chType("nested", "other", "x").assert().isEqualTo("Nullable(Decimal(76, 38))")
        val compiled = DatasetCompiler.compile(
            DatasetDefinition(
                sources = listOf(DatasetSource("inv", INVOICE_ID)),
                subject = "inv",
                columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
            ),
            mapOf(INVOICE_ID to invoiceSource()),
            "billing",
            "retype_wc_test",
            1,
        ) as DatasetCompilation.Compiled
        DatasetExposure.retyped(
            compiled.artifact.copy(
                sourceColumns = listOf(
                    SourceColumn("$INVOICE_ID/state.nested.exact.note", "Nullable(Int64)"),
                    SourceColumn("$INVOICE_ID/state.nested.exact.other", "String"),
                ),
            ),
            DatasetCompilation.Invalid(
                problems = listOf("absent"),
                absent = true,
                sourceColumns = DatasetTypedReads.allDeclaredPathColumnsOf(INVOICE_ID, wildcardSource),
            ),
        ).joinToString().assert()
            .contains("state.nested.exact.note").contains("was Nullable(Int64)").contains("is Nullable(String) now")
            .contains("state.nested.exact.other").contains("was String").contains("is Nullable(Int64) now")
    }

    @Test
    fun `retyped tracks length on JSON arrays bidirectionally without false positives on plain array reads`() {
        val lenDef = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("items_len", expression = "length(inv.state.items)"),
            ),
            identity = "id",
        )
        val untyped = DatasetCompiler.compile(
            lenDef,
            mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            "billing",
            "len_retype",
            1,
        ) as DatasetCompilation.Compiled
        val typed = DatasetCompiler.compile(
            lenDef,
            mapOf(INVOICE_ID to invoiceSource()),
            "billing",
            "len_retype",
            2,
        ) as DatasetCompilation.Compiled

        DatasetExposure.retyped(untyped.artifact, typed).joinToString()
            .assert().contains("state.items").contains("was Nullable(String)").contains("is Array now")
        DatasetExposure.retyped(typed.artifact, untyped).joinToString()
            .assert().contains("state.items").contains("was Array").contains("is Nullable(String) now")
        val invalidLost = DatasetCompilation.Invalid(
            problems = listOf("enrichment lost"),
            absent = true,
            sourceColumns = listOf(
                SourceColumn("$INVOICE_ID/tenant_id", "String"),
                SourceColumn("$INVOICE_ID/aggregate_id", "String"),
                SourceColumn("$INVOICE_ID/state", "String"),
            ),
        )
        DatasetExposure.retyped(typed.artifact, invalidLost).assert().isEmpty()
        val plainDef = lenDef.copy(
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("raw_items", from = "inv.state.items"),
            ),
        )
        val plainRead = DatasetCompiler.compile(
            plainDef,
            mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            "billing",
            "plain_array",
            1,
        ) as DatasetCompilation.Compiled
        DatasetExposure.retyped(plainRead.artifact, partialCompileWithAbsent(plainDef)).assert().isEmpty()
    }

    @Test
    fun `binder rejects comparing numeric JSON path with non-numeric text or passing to nullIf with string`() {
        val sources = mapOf(INVOICE_ID to invoiceSource())
        val eqEmpty = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items")),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
            filters = listOf("item.amount = ''"),
        )
        (DatasetBinder.bind(eqEmpty, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("compares numeric path item.amount").contains("toDecimal64(item.amount, 2)")

        val nullIfEmpty = eqEmpty.copy(
            filters = emptyList(),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("amt", expression = "nullIf(item.amount, '')"),
            ),
        )
        (DatasetBinder.bind(nullIfEmpty, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("calls nullIf(item.amount, '')").contains("already read as NULL")

        val inAndBetween = eqEmpty.copy(
            filters = listOf("item.amount in ('abc')", "item.amount between 'low' and 'high'"),
        )
        val inProblems = (DatasetBinder.bind(inAndBetween, sources) as DatasetBinder.Result.Invalid).problems
        inProblems.size.assert().isEqualTo(3)
    }

    @Test
    fun `join keys use typed extraction only when both sides are integer and fall back to nullIf text otherwise`() {
        val seqId = DatasetFixtures.id("billing__seq__state")
        val rightInt = typedSource(
            table = "billing__seq__state",
            aggregate = "seq",
            declaredPaths = listOf("state.seqNo"),
            pathTypes = listOf(SourcePathType("state.seqNo", SourcePathType.SCALAR, "integer", "int64", 0)),
            extraCols = listOf(SourceColumn("seq_id", "Int64")),
        )
        val sources = mapOf(INVOICE_ID to invoiceSource(), seqId to rightInt)
        val intJoin = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("sq", seqId)),
            subject = "inv",
            joins = listOf(
                DatasetJoin(
                    alias = "sq",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "sq.tenant_id"),
                        DatasetJoinKey("inv.state.seqNo", "sq.seq_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        val intCompiled = DatasetCompiler.compile(intJoin, sources, "billing", "int_join", 1)
            as DatasetCompilation.Compiled
        intCompiled.artifact.select.assert()
            .contains("JSONExtract(`inv`.`state`, 'seqNo', 'Nullable(Int64)') = `sq`.`seq_id`")

        val mixedJoin = intJoin.copy(
            joins = listOf(
                DatasetJoin(
                    alias = "sq",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "sq.tenant_id"),
                        DatasetJoinKey("inv.state.seqNo", "sq.aggregate_id"),
                    ),
                ),
            ),
        )
        val mixedCompiled = DatasetCompiler.compile(mixedJoin, sources, "billing", "mixed_join", 1)
            as DatasetCompilation.Compiled
        mixedCompiled.artifact.select.assert()
            .contains("nullIf(JSONExtractString(`inv`.`state`, 'seqNo'), '') = `sq`.`aggregate_id`")
    }

    @Test
    fun `join keys wrap JSON-text rollup keys in nullIf`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val rollupJoin = DatasetDefinition(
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
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "cr.orig_item_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("cnt", from = "cr.cnt")),
        )
        val rollupCompiled = DatasetCompiler.compile(rollupJoin, sources, "billing", "rollup_nullif", 1)
            as DatasetCompilation.Compiled
        rollupCompiled.artifact.select.assert()
            .contains("nullIf(JSONExtractString(`item`, 'id'), '') = nullIf(`cr`.`orig_item_id`, '')")
    }

    @Test
    fun `depth guard rejects omitted-unnest paths and non-array unnests while allowing unknown unions`() {
        val sources = mapOf(INVOICE_ID to invoiceSource())
        val omittedUnnest = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("sku", from = "inv.state.items.sku"),
            ),
        )
        (DatasetBinder.bind(omittedUnnest, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("crosses an array without unnesting it")

        val nonArray = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("st", "inv.state.status")),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(nonArray, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("is scalar, not an array")

        val skipParent = nonArray.copy(unnests = listOf(DatasetUnnest("tg", "inv.state.items.tags")))
        (DatasetBinder.bind(skipParent, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("inside an enclosing array that must be unnested first")

        val unknownOk = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("flex", from = "inv.state.flexValue"),
            ),
        )
        (DatasetBinder.bind(unknownOk, sources) is DatasetBinder.Result.Bound).assert().isTrue()
    }

    @Test
    fun `Cartesian guard rejects sibling, duplicate, and unlinked cross-source unnests while allowing linked pairs`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val siblings = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("adj", "inv.state.adjustments"),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(siblings, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("Cartesian product")

        val duplicate = siblings.copy(
            unnests = listOf(DatasetUnnest("a", "inv.state.items"), DatasetUnnest("b", "inv.state.items")),
        )
        (DatasetBinder.bind(duplicate, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("Cartesian product")

        val linkedByFilter = siblings.copy(filters = listOf("item.id = adj.itemId"))
        (DatasetBinder.bind(linkedByFilter, sources) is DatasetBinder.Result.Bound).assert().isTrue()

        val linkedByOr = siblings.copy(filters = listOf("item.id = adj.itemId OR inv.state.status = 'OPEN'"))
        (DatasetBinder.bind(linkedByOr, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("Cartesian product")

        val unlinkedCross = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items"), DatasetUnnest("cl", "cr.state.lines")),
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
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(unlinkedCross, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("Cartesian product")
    }

    @Test
    fun `Cartesian guard checks child unnests under linked parents and allows joined-root links`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val unlinkedChildren = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("itemTag", "item.tags"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "batch.id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")),
        )
        (DatasetBinder.bind(unlinkedChildren, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("Cartesian product").contains("itemTag").contains("bline")

        // B1: item linked to parent batch with bline under batch is valid (no child under item).
        val parentToChildAllowed = unlinkedChildren.copy(
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
            ),
        )
        (DatasetBinder.bind(parentToChildAllowed, sources) is DatasetBinder.Result.Bound).assert().isTrue()

        // B8: linking item.id = cr.aggregate_id allows unnesting cr.state.lines, but sibling cr.state.batches is still rejected.
        val linkedToJoinedRoot = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("cr", CREDIT_ID)),
            subject = "inv",
            unnests = listOf(
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("cl", "cr.state.lines"),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "cr.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("cid", from = "cl.id")),
        )
        (DatasetBinder.bind(linkedToJoinedRoot, sources) is DatasetBinder.Result.Bound).assert().isTrue()

        val siblingOnJoinedRoot = linkedToJoinedRoot.copy(
            unnests = linkedToJoinedRoot.unnests + DatasetUnnest("batch", "cr.state.batches"),
        )
        (DatasetBinder.bind(siblingOnJoinedRoot, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("Cartesian product").contains("cl").contains("batch")
    }

    @Test
    fun `DatasetTypedReads raw-definition and bound-dataset walkers agree across columns, unnests, filters, joins, rollups, and length`() {
        val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            unnests = listOf(DatasetUnnest("item", "inv.state.items"), DatasetUnnest("tag", "item.tags")),
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("cl", "cr.state.lines")),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("orig_id", "cl.originalItemId"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("qty_sum", DatasetRollupFunction.SUM, "cl.qty"),
                        DatasetRollupMetric(
                            "net",
                            DatasetRollupFunction.SUM,
                            expression = "if(cl.kind = 'CREDIT', -cl.amount, cl.amount)",
                        ),
                    ),
                    filters = listOf("cl.qty > 0 AND length(cr.state.lines) > 0"),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "cr.orig_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("id", from = "inv.aggregate_id"),
                DatasetColumn("seq", from = "inv.state.seqNo"),
                DatasetColumn("wallet", from = "inv.state.wallets.usd.balance"),
                DatasetColumn("item_amt", from = "item.amount"),
                DatasetColumn("tag_code", from = "tag.code"),
                DatasetColumn("items_len", expression = "length(inv.state.items)"),
                DatasetColumn("tags_len", expression = "length(item.tags)"),
                DatasetColumn("cr_net", from = "cr.net"),
            ),
            filters = listOf("inv.state.active = true AND item.qty != 0"),
        )
        val bound = (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset
        DatasetTypedReads.of(definition, sources).toSet()
            .assert().isEqualTo(DatasetTypedReads.of(bound).toSet())
    }

    internal companion object {
        val INVOICE_ID: String = DatasetFixtures.id("billing__invoice__state")
        val CREDIT_ID: String = DatasetFixtures.id("billing__credit__state")
        val SHIPMENT_ID: String = DatasetFixtures.id("logistics__shipment__state")

        val INVOICE_DECLARED_PATHS = listOf(
            "state.seqNo",
            "state.bigCounter",
            "state.exchangeRate",
            "state.active",
            "state.status",
            "state.flexValue",
            "state.wallets",
            "state.wallets.{key}",
            "state.wallets.{key}.balance",
            "state.items",
            "state.items.id",
            "state.items.sku",
            "state.items.qty",
            "state.items.amount",
            "state.items.secretCost",
            "state.items.secretNote",
            "state.items.tags",
            "state.items.tags.code",
            "state.adjustments",
            "state.adjustments.itemId",
            "state.adjustments.delta",
        )

        val INVOICE_PATH_TYPES = listOf(
            SourcePathType("state.seqNo", SourcePathType.SCALAR, "integer", "int64", arrayDepth = 0),
            SourcePathType("state.bigCounter", SourcePathType.SCALAR, "integer", arrayDepth = 0),
            SourcePathType("state.exchangeRate", SourcePathType.SCALAR, "number", arrayDepth = 0),
            SourcePathType("state.active", SourcePathType.SCALAR, "boolean", arrayDepth = 0),
            SourcePathType("state.status", SourcePathType.SCALAR, "string", arrayDepth = 0),
            SourcePathType("state.flexValue", SourcePathType.UNKNOWN, arrayDepth = 0),
            SourcePathType("state.wallets", SourcePathType.OBJECT, arrayDepth = 0),
            SourcePathType("state.wallets.{key}", SourcePathType.OBJECT, arrayDepth = 0),
            SourcePathType("state.wallets.{key}.balance", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 0),
            SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
            SourcePathType("state.items.id", SourcePathType.SCALAR, "string", arrayDepth = 1),
            SourcePathType("state.items.sku", SourcePathType.SCALAR, "string", arrayDepth = 1),
            SourcePathType("state.items.qty", SourcePathType.SCALAR, "integer", "int32", arrayDepth = 1),
            SourcePathType("state.items.amount", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 1),
            SourcePathType("state.items.secretCost", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 1),
            SourcePathType("state.items.secretNote", SourcePathType.SCALAR, "string", arrayDepth = 1),
            SourcePathType("state.items.tags", SourcePathType.ARRAY, arrayDepth = 1),
            SourcePathType("state.items.tags.code", SourcePathType.SCALAR, "string", arrayDepth = 2),
            SourcePathType("state.adjustments", SourcePathType.ARRAY, arrayDepth = 0),
            SourcePathType("state.adjustments.itemId", SourcePathType.SCALAR, "string", arrayDepth = 1),
            SourcePathType("state.adjustments.delta", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 1),
        )

        @Suppress("LongParameterList")
        fun typedSource(
            table: String,
            aggregate: String,
            declaredPaths: List<String>,
            pathTypes: List<SourcePathType>,
            sensitive: List<FieldSensitivity> = emptyList(),
            governed: Boolean = false,
            extraCols: List<SourceColumn> = emptyList(),
        ): SourceState = SourceState().apply {
            val cols = buildList {
                add(SourceColumn("tenant_id", "String"))
                add(SourceColumn("aggregate_id", "String"))
                add(SourceColumn("state", "String"))
                addAll(extraCols)
                val region = listOf(SourceColumn("access", "String"), SourceColumn("access_region", "String"))
                addAll(if (governed) region else DatasetFixtures.ACCESS_COLUMNS)
            }
            val claimed = SourceSensitivity.claimed(sensitive, cols)
            onSourcing(
                WowEnrichmentAdopted(
                    connection = FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = FakeCatalog.DATABASE,
                    table = table,
                    tableUuid = "uuid-$aggregate",
                    tableEngine = "ReplacingMergeTree",
                    columns = cols,
                    enrichment = WowEnrichment(
                        service = "billing-service",
                        context = "billing",
                        aggregate = aggregate,
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "fp-$aggregate",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = if (governed) "policy" else "default",
                        accessAttributes = if (governed) {
                            listOf(
                                SourceAccessAttribute("region", "string")
                            )
                        } else {
                            emptyList()
                        },
                    ),
                    tenantColumn = "tenant_id",
                    sensitivity = claimed,
                    claimed = claimed,
                    declaredPaths = declaredPaths,
                    describedColumns = cols,
                    pathTypes = pathTypes,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }

        fun invoiceSource(pathTypes: List<SourcePathType> = INVOICE_PATH_TYPES): SourceState = typedSource(
            table = "billing__invoice__state",
            aggregate = "invoice",
            declaredPaths = INVOICE_DECLARED_PATHS,
            pathTypes = pathTypes,
            sensitive = listOf(
                FieldSensitivity("state.items.secretCost", SensitivityLevel.CONFIDENTIAL),
                FieldSensitivity("state.items.secretNote", SensitivityLevel.DISPLAY, keepPrefix = 2),
            ),
        )

        fun creditSource(governed: Boolean = false, extraCols: List<SourceColumn> = emptyList()): SourceState =
            typedSource(
                table = "billing__credit__state",
                aggregate = "credit",
                declaredPaths = listOf(
                    "state.kind",
                    "state.lines",
                    "state.lines.id",
                    "state.lines.originalItemId",
                    "state.lines.kind",
                    "state.lines.qty",
                    "state.lines.amount",
                    "state.lines.secretTag",
                    "state.batches",
                    "state.batches.id",
                    "state.batches.lines",
                    "state.batches.lines.id",
                    "state.batches.lines.tags",
                    "state.batches.lines.tags.code",
                    "state.batches.lines.amount",
                ),
                pathTypes = listOf(
                    SourcePathType("state.kind", SourcePathType.SCALAR, "string", arrayDepth = 0),
                    SourcePathType("state.lines", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.lines.id", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.lines.originalItemId", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.lines.kind", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.lines.qty", SourcePathType.SCALAR, "integer", "int32", arrayDepth = 1),
                    SourcePathType("state.lines.amount", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 1),
                    SourcePathType("state.lines.secretTag", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.batches", SourcePathType.ARRAY, arrayDepth = 0),
                    SourcePathType("state.batches.id", SourcePathType.SCALAR, "string", arrayDepth = 1),
                    SourcePathType("state.batches.lines", SourcePathType.ARRAY, arrayDepth = 1),
                    SourcePathType("state.batches.lines.id", SourcePathType.SCALAR, "string", arrayDepth = 2),
                    SourcePathType("state.batches.lines.tags", SourcePathType.ARRAY, arrayDepth = 2),
                    SourcePathType("state.batches.lines.tags.code", SourcePathType.SCALAR, "string", arrayDepth = 3),
                    SourcePathType(
                        "state.batches.lines.amount",
                        SourcePathType.SCALAR,
                        "number",
                        "decimal",
                        arrayDepth = 2
                    ),
                ),
                sensitive = listOf(FieldSensitivity("state.lines.secretTag", SensitivityLevel.CONFIDENTIAL)),
                governed = governed,
                extraCols = extraCols,
            )
    }
}
