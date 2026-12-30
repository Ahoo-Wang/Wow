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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/** Verifies rollup integer SUM widening, exact integers beside doubles and past 2^255, and nullable JSON string extraction. */
class DatasetRollupAndJsonRegressionTest {
    private val ledgerSource = DatasetFixtures.analyst(
        "ledger",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("order_id", "String"),
            SourceColumn("cents", "Int64"),
            SourceColumn("units", "UInt64"),
        ),
        tenant = "tenant",
        sensitivity = listOf(FieldSensitivity("tenant"), FieldSensitivity("order_id")),
    )

    private val jsonOrdersSource = SourceState().apply {
        val columns = listOf(
            SourceColumn("id", "String"),
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("state", "String"),
        ) + DatasetFixtures.ACCESS_COLUMNS
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__json_order__state",
                tableUuid = "uuid-json-order",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                describedColumns = columns,
                tenantColumn = "tenant_id",
                sensitivity = emptyList(),
                references = emptyList(),
                enrichment = WowEnrichment(
                    service = "shop",
                    context = "shop",
                    aggregate = "json_order",
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-json-1",
                    writer = "wow_sink",
                    writtenAt = "2026-12-01 00:00:00.000",
                    access = "default",
                ),
                declaredPaths = listOf("state.note", "state.amount"),
                tableReadMode = TableReadMode.FINAL,
                pathTypes = listOf(
                    SourcePathType("state.note", SourcePathType.SCALAR, "string"),
                    SourcePathType("state.amount", SourcePathType.SCALAR, "integer", format = "int64"),
                ),
            ),
        )
    }

    @Test
    fun `rollup SUM over Int64 and JSON int64 paths widens with toInt128, and over UInt64 with toUInt128`() {
        val ledgerId = DatasetFixtures.id("ledger")
        val jsonOrdersId = DatasetFixtures.id("shop__json_order__state")
        val definition = rollupSumDefinition(ledgerId, jsonOrdersId)
        val sources = DatasetFixtures.SOURCES + mapOf(ledgerId to ledgerSource, jsonOrdersId to jsonOrdersSource)
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "rollup_sums",
            version = 1,
            database = "bi",
            definition = definition,
            sources = sources,
        )
        compiled.assert().describedAs(compiled.toString()).isInstanceOf(DatasetCompilation.Compiled::class.java)
        (compiled as DatasetCompilation.Compiled).artifact.select.assert()
            .contains("sum(toInt128(`l`.`cents`))")
            .contains("sum(toUInt128(`l`.`units`))")
            .contains("sum(toInt128(JSONExtract(`j`.`state`, 'amount', 'Nullable(Int64)')))")
    }

    private fun rollupSumDefinition(ledgerId: String, jsonOrdersId: String): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("o", DatasetFixtures.ORDERS_ID)),
        subject = "o",
        rollups = listOf(
            DatasetRollup(
                alias = "l",
                sourceId = ledgerId,
                groupBy = listOf(DatasetRollupKey("tenant", "l.tenant"), DatasetRollupKey("order_id", "l.order_id")),
                metrics = listOf(
                    DatasetRollupMetric("total_cents", DatasetRollupFunction.SUM, from = "l.cents"),
                    DatasetRollupMetric("total_units", DatasetRollupFunction.SUM, from = "l.units"),
                ),
            ),
            DatasetRollup(
                alias = "j",
                sourceId = jsonOrdersId,
                groupBy = listOf(DatasetRollupKey("tenant_id", "j.tenant_id"), DatasetRollupKey("id", "j.id")),
                metrics = listOf(
                    DatasetRollupMetric("total_json_amount", DatasetRollupFunction.SUM, from = "j.state.amount"),
                ),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "l",
                kind = DatasetJoinKind.LEFT,
                on = listOf(DatasetJoinKey("o.tenant", "l.tenant"), DatasetJoinKey("o.member_id", "l.order_id")),
            ),
            DatasetJoin(
                alias = "j",
                kind = DatasetJoinKind.LEFT,
                on = listOf(DatasetJoinKey("o.tenant", "j.tenant_id"), DatasetJoinKey("o.member_id", "j.id")),
            ),
        ),
        columns = listOf(
            DatasetColumn("total_cents", from = "l.total_cents"),
            DatasetColumn("total_units", from = "l.total_units"),
            DatasetColumn("total_json_amount", from = "j.total_json_amount"),
        ),
    )

    @Test
    fun `nullable JSON string path extracts as Nullable String instead of JSONExtractString`() {
        val jsonOrdersId = DatasetFixtures.id("shop__json_order__state")
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("j", jsonOrdersId)),
            subject = "j",
            columns = listOf(
                DatasetColumn("note", from = "j.state.note"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "json_strings",
            version = 1,
            database = "bi",
            definition = definition,
            sources = mapOf(jsonOrdersId to jsonOrdersSource),
        ) as DatasetCompilation.Compiled
        compiled.artifact.select.assert()
            .contains("JSONExtract(`j`.`state`, 'note', 'Nullable(String)')")
            .doesNotContain("JSONExtractString(`j`.`state`, 'note')")
    }

    private fun nonNullChoiceDefinition(countedId: String) = DatasetDefinition(
        sources = listOf(DatasetSource("c", countedId)),
        subject = "c",
        rollups = listOf(
            DatasetRollup(
                alias = "r",
                sourceId = countedId,
                groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                metrics = listOf(
                    DatasetRollupMetric(
                        "exact_total",
                        DatasetRollupFunction.SUM,
                        expression = "ifNull(r.i64 * r.i64, 0.0)",
                    ),
                ),
            ),
        ),
        joins = listOf(
            DatasetJoin("r", listOf(DatasetJoinKey("c.tenant", "r.tenant")), DatasetJoinKind.LEFT),
        ),
        columns = listOf(
            DatasetColumn("non_null_mul", expression = "ifNull(c.i64 * c.i64, c.f)"),
            DatasetColumn("non_null_add", expression = "coalesce(c.i64 + 1, 0.0)"),
            DatasetColumn("fallback_non_null", expression = "coalesce(c.n64, c.i64 + 1, 0.0)"),
            DatasetColumn("nested_non_null", expression = "ifNull(ifNull(c.n64, 0) + 1, c.f)"),
            DatasetColumn("nullable_mul", expression = "ifNull(c.n64 * c.i64, c.f)"),
            DatasetColumn("null_if_wide", expression = "ifNull(nullIf(c.i64 + 1, 0), c.f)"),
            DatasetColumn("exact_total", from = "r.exact_total"),
        ),
    )

    @Test
    fun `ifNull and coalesce over non-null computed integers beside doubles should stay exact`() {
        val countedId = DatasetFixtures.id("counted")
        val countedSource = DatasetFixtures.analyst(
            "counted",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("i64", "Int64"),
                SourceColumn("n64", "Nullable(Int64)"),
                SourceColumn("f", "Float64"),
            ),
            tenant = "tenant",
        )
        val definition = nonNullChoiceDefinition(countedId)
        val sources = mapOf(countedId to countedSource)
        val bound = (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset
        val types = ExprTypes(bound.scope)
        types.of(DatasetExpression.parse("ifNull(c.i64 * c.i64, c.f)"))
            .assert().isEqualTo(ExprType.Whole(128, signed = true))
        types.of(DatasetExpression.parse("coalesce(c.i64 + 1, 0.0)"))
            .assert().isEqualTo(ExprType.Whole(65, signed = true))
        types.of(DatasetExpression.parse("ifNull(c.n64 * c.i64, c.f)"))
            .assert().isEqualTo(ExprType.Float)
        bound.scope[DatasetExpression.Ref("r", "exact_total")].type.assert().isEqualTo("Nullable(Int256)")

        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "non_null_choices",
            version = 1,
            database = "bi",
            definition = definition,
            sources = sources,
        ) as DatasetCompilation.Compiled
        val i64 = "toInt256(`c`.`i64`)"
        val next = "($i64 + toInt256(1))"
        compiled.artifact.select.assert()
            .contains("ifNull(($i64 * $i64), `c`.`f`) AS `non_null_mul`")
            .contains("coalesce($next, 0.0) AS `non_null_add`")
            .contains("coalesce(`c`.`n64`, $next, 0.0) AS `fallback_non_null`")
            .contains("ifNull((toInt256(ifNull(`c`.`n64`, 0)) + toInt256(1)), `c`.`f`) AS `nested_non_null`")
            .contains("ifNull(toFloat64((toInt256(`c`.`n64`) * $i64)), `c`.`f`) AS `nullable_mul`")
            .contains("ifNull(toFloat64(nullIf($next, 0)), `c`.`f`) AS `null_if_wide`")
            .contains("sum(ifNull((toInt256(`r`.`i64`) * toInt256(`r`.`i64`)), 0.0)) AS `exact_total`")
    }

    /** Numbers of 64 and 256 bits, and what may be null beside what may not. */
    private val measuresId = DatasetFixtures.id("measures")
    private val measures = DatasetFixtures.analyst(
        "measures",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("tag", "String"),
            SourceColumn("nullable_tag", "Nullable(String)"),
            SourceColumn("other_tag", "Nullable(String)"),
            SourceColumn("any", "Dynamic"),
            SourceColumn("i8", "Int8"),
            SourceColumn("i64", "Int64"),
            SourceColumn("n64", "Nullable(Int64)"),
            SourceColumn("u64", "UInt64"),
            SourceColumn("u256", "UInt256"),
            SourceColumn("bytes", "Array(UInt8)"),
        ),
        tenant = "tenant",
    )

    /** The totals of the measures by tenant, under [alias]. */
    private fun totals(alias: String) = DatasetRollup(
        alias = alias,
        sourceId = measuresId,
        groupBy = listOf(DatasetRollupKey("tenant", "$alias.tenant")),
        metrics = listOf(
            DatasetRollupMetric("total", DatasetRollupFunction.SUM, expression = "$alias.i64 * $alias.i64"),
            DatasetRollupMetric("open_total", DatasetRollupFunction.SUM, expression = "$alias.n64 * $alias.i64"),
            DatasetRollupMetric("u256_total", DatasetRollupFunction.SUM, from = "$alias.u256"),
            DatasetRollupMetric("u256_next", DatasetRollupFunction.MAX, expression = "$alias.u256 + 1"),
        ),
    )

    /**
     * The select of a column for each of [expressions], `v0` first, over the measures `c`, the measures `t` of a
     * `LEFT JOIN`, and their totals: `r` of an `INNER JOIN`, `l` of a `LEFT JOIN`.
     */
    private fun selectOf(expressions: List<String>): String {
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "measures",
            version = 1,
            database = "bi",
            definition = DatasetDefinition(
                sources = listOf(DatasetSource("c", measuresId), DatasetSource("t", measuresId)),
                subject = "c",
                rollups = listOf(totals("r"), totals("l")),
                joins = listOf(
                    DatasetJoin("r", listOf(DatasetJoinKey("c.tenant", "r.tenant")), DatasetJoinKind.INNER),
                    DatasetJoin("l", listOf(DatasetJoinKey("c.tenant", "l.tenant")), DatasetJoinKind.LEFT),
                    DatasetJoin("t", listOf(DatasetJoinKey("c.tenant", "t.tenant")), DatasetJoinKind.LEFT),
                ),
                columns = expressions.mapIndexed { index, value -> DatasetColumn("v$index", expression = value) },
            ),
            sources = mapOf(measuresId to measures),
        )
        compiled.assert().describedAs(compiled.toString()).isInstanceOf(DatasetCompilation.Compiled::class.java)
        return (compiled as DatasetCompilation.Compiled).artifact.select
    }

    /** Expects each expression of [table] to compile to the text beside it, and to nothing around that. */
    private fun columnsAs(table: List<Pair<String, String>>) {
        val select = selectOf(table.map { it.first })
        table.forEachIndexed { index, (value, sql) ->
            select.assert().describedAs(value).contains("    $sql AS `v$index`")
        }
    }

    @Test
    fun `a rollup's total of what is never null should stay exact before a double, but where a join may find none`() {
        columnsAs(
            listOf(
                "coalesce(r.total, 0.0)" to "coalesce(`r`.`total`, 0.0)",
                "ifNull(r.total + 1, 0.0)" to "ifNull((`r`.`total` + toInt256(1)), 0.0)",
                "coalesce(l.total, 0.0)" to "coalesce(toFloat64(`l`.`total`), 0.0)",
                "coalesce(r.open_total, 0.0)" to "coalesce(toFloat64(`r`.`open_total`), 0.0)",
            ),
        )
    }

    /** The flags and choices ClickHouse gives a type that holds no null, whatever they take. */
    @Test
    fun `an integer computed with what is never null should stay exact before a double`() {
        val i64 = "toInt256(`c`.`i64`)"
        val square = "($i64 * $i64)"
        val flags = listOf(
            "(c.tag in ('paid'))" to "`c`.`tag` IN ('paid')",
            "(c.tag not in ('paid'))" to "`c`.`tag` NOT IN ('paid')",
            // The values of an `IN` make a set: a null among their types is none of the flag's.
            "(c.tag in (nullIf('a', 'b')))" to "`c`.`tag` IN (nullIf('a', 'b'))",
            "(not c.n64)" to "(NOT ifNull(`c`.`n64`, 0))",
            "(c.i64 between 1 and 10)" to "(`c`.`i64` BETWEEN 1 AND 10)",
            "empty(c.tag)" to "empty(`c`.`tag`)",
            "(c.nullable_tag = null)" to "`c`.`nullable_tag` IS NULL",
            "(c.nullable_tag != null)" to "`c`.`nullable_tag` IS NOT NULL",
            // What keeps the rows of a null gives a flag for it, where it asks an `ifNull`.
            "(lower(c.nullable_tag) != 'paid')" to "ifNull((lower(`c`.`nullable_tag`) != 'paid'), 1)",
            "(lower(c.nullable_tag) not in ('paid'))" to "ifNull(lower(`c`.`nullable_tag`) NOT IN ('paid'), 1)",
            "(c.nullable_tag != c.other_tag)" to
                "ifNull((`c`.`nullable_tag` != `c`.`other_tag`), " +
                "(isNull(`c`.`nullable_tag`) != isNull(`c`.`other_tag`)))",
            "(c.any in (1))" to "arrayExists(__wow_in -> ifNull((__wow_in = 1), 0), [`c`.`any`])",
        )
        columnsAs(
            flags.map { (flag, sql) ->
                "ifNull($flag * c.i64 * c.i64, 0.0)" to "ifNull(((toInt256($sql) * $i64) * $i64), 0.0)"
            },
        )
        columnsAs(
            listOf(
                "ifNull(if(c.tag in ('paid'), c.i64 * c.i64, 0), 0.0)" to
                    "ifNull(if(`c`.`tag` IN ('paid'), $square, 0), 0.0)",
                // A condition that is null does not hold, and is no value of the choice.
                "ifNull(if(c.nullable_tag = 'paid', c.i64 * c.i64, 0), 0.0)" to
                    "ifNull(if((`c`.`nullable_tag` = 'paid'), $square, 0), 0.0)",
                "ifNull(multiIf(c.nullable_tag = 'paid', c.i64 * c.i64, 0), 0.0)" to
                    "ifNull(multiIf((`c`.`nullable_tag` = 'paid'), $square, 0), 0.0)",
                "ifNull(if(c.tag = 'paid', c.n64 * c.i64, 0), 0.0)" to
                    "ifNull(toFloat64(if((`c`.`tag` = 'paid'), (toInt256(`c`.`n64`) * $i64), 0)), 0.0)",
            ),
        )
    }

    /** ClickHouse 25.3 types these `Nullable(UInt8)`, a null or not, and has no common type of that product and a double. */
    @Test
    fun `an integer computed with a flag of a nullable type should be a double before one`() {
        val i64 = "toInt256(`c`.`i64`)"
        val tag = "`c`.`nullable_tag`"
        columnsAs(
            listOf(
                "empty(c.nullable_tag)" to "empty($tag)",
                "notEmpty(c.nullable_tag)" to "notEmpty($tag)",
                "(c.nullable_tag in ('paid'))" to "$tag IN ('paid')",
                "(c.n64 between 1 and 10)" to "(`c`.`n64` BETWEEN 1 AND 10)",
                // The `ifNull` of a `Dynamic` is one still, and may hold a null to what negates it.
                "(not c.any)" to "(NOT ifNull(`c`.`any`, 0))",
                // Of a reference alone these ask an `OR`, which has the type of its operands.
                "(c.nullable_tag != 'paid')" to "(($tag != 'paid') OR isNull($tag))",
                "(c.nullable_tag not in ('paid'))" to "($tag NOT IN ('paid') OR isNull($tag))",
            ).map { (flag, sql) ->
                "ifNull($flag * c.i64 * c.i64, 0.0)" to "ifNull(toFloat64(((toInt256($sql) * $i64) * $i64)), 0.0)"
            },
        )
    }

    /** ClickHouse 25.3 has no `Nullable(Array(…))`: a `LEFT JOIN` without a match gives an empty array. */
    @Test
    fun `an integer computed with an array a join may not find should stay exact before a double`() {
        val i64 = "toInt256(`c`.`i64`)"
        columnsAs(
            listOf(
                "ifNull(length(t.bytes) * c.i64, 0.0)" to "ifNull((toInt256(length(`t`.`bytes`)) * $i64), 0.0)",
                "ifNull(length(t.tag) * c.i64, 0.0)" to "ifNull(toFloat64((toInt256(length(`t`.`tag`)) * $i64)), 0.0)",
            ),
        )
        listOf("Array(String)", "Array(Nullable(Int64))", "Map(String, Int64)", "Tuple(a Int64, b String)")
            .filterNot(DatasetValueTypes::isContainer).assert().isEmpty()
        listOf("String", "Nullable(Int64)", "LowCardinality(String)", "Dynamic", "JSON")
            .filter(DatasetValueTypes::isContainer).assert().isEmpty()
    }

    /** The select of the squared length of each of [arrays] before a double, over an invoice `inv` and a credit `cr`. */
    private fun squaresOf(arrays: List<String>, creditKey: DatasetJoinKey, vararg unnests: DatasetUnnest): String {
        val invoice = DatasetTypedJsonTest.typedSource(
            table = "billing__invoice__state",
            aggregate = "invoice",
            declaredPaths = DatasetTypedJsonTest.INVOICE_DECLARED_PATHS + "doc.items",
            pathTypes = DatasetTypedJsonTest.INVOICE_PATH_TYPES +
                SourcePathType("doc.items", SourcePathType.ARRAY, arrayDepth = 0),
            extraCols = listOf(SourceColumn("doc", "Nullable(String)")),
        )
        val compiled = DatasetCompiler.compile(
            context = "billing",
            name = "lengths",
            version = 1,
            database = "bi",
            definition = DatasetDefinition(
                sources = listOf(
                    DatasetSource("inv", DatasetTypedJsonTest.INVOICE_ID),
                    DatasetSource("cr", DatasetTypedJsonTest.CREDIT_ID),
                ),
                subject = "inv",
                unnests = unnests.toList(),
                joins = listOf(
                    DatasetJoin(
                        "cr",
                        listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id"), creditKey),
                        DatasetJoinKind.LEFT,
                    ),
                ),
                columns = arrays.mapIndexed { index, array ->
                    DatasetColumn("v$index", expression = "ifNull(length($array) * length($array), 0.0)")
                },
            ),
            sources = mapOf(
                DatasetTypedJsonTest.INVOICE_ID to invoice,
                DatasetTypedJsonTest.CREDIT_ID to DatasetTypedJsonTest.creditSource(),
            ),
        )
        compiled.assert().describedAs(compiled.toString()).isInstanceOf(DatasetCompilation.Compiled::class.java)
        return (compiled as DatasetCompilation.Compiled).artifact.select
    }

    /** ClickHouse 25.3 types the `JSONLength` of a text `UInt64`, and of a `Nullable` one `Nullable(UInt64)`. */
    @Test
    fun `a length of a JSON array should stay exact before a double, but where its container may be null`() {
        fun exact(length: String) = "ifNull((toInt256($length) * toInt256($length)), 0.0)"
        fun rounded(length: String) = "ifNull(toFloat64((toInt256($length) * toInt256($length))), 0.0)"
        val item = DatasetUnnest("item", "inv.state.items")
        val batch = DatasetUnnest("batch", "cr.state.batches")
        val itemKey = DatasetJoinKey("item.id", "cr.aggregate_id")

        squaresOf(listOf("inv.state.items", "item.tags", "inv.doc.items", "cr.state.lines"), itemKey, item).assert()
            .contains(exact("JSONLength(`inv`.`state`, 'items')"))
            .contains(exact("JSONLength(`item`, 'tags')"))
            .contains(rounded("JSONLength(`inv`.`doc`, 'items')"))
            .contains(rounded("JSONLength(`cr`.`state`, 'lines')"))

        // Of an element that a subquery expands and keeps empty arrays for, an `ifNull` reads the length.
        squaresOf(listOf("item.tags", "batch.lines", "cr.state.lines"), itemKey, item, batch).assert()
            .contains(exact("`inv`.`__unnest_v_0`"))
            .contains(exact("ifNull(`cr`.`__unnest_v_0`, toUInt64(0))"))
            .contains(rounded("`cr`.`__unnest_v_1`"))

        // The element a join keys on is null where the join finds none.
        squaresOf(listOf("batch.lines"), DatasetJoinKey("inv.aggregate_id", "batch.id"), batch).assert()
            .contains(rounded("JSONLength(`cr`.`__unnest_batch`, 'lines')"))
    }

    /** ClickHouse 25.3 gives `toInt256(toUInt256(…))` of 2^255 and more a sign, without an error. */
    @Test
    fun `an unsigned integer of 256 bits should never be converted to one with a sign`() {
        val u256 = "`c`.`u256`"
        val u64 = "`c`.`u64`"
        val next = "($u256 + toUInt256(1))"
        val past = "18446744073709551616"
        val table = listOf(
            "c.u256 + 1" to next,
            "c.u256 * 1" to "($u256 * toUInt256(1))",
            "c.u256 + c.u64 * 2" to "($u256 + (toUInt256($u64) * toUInt256(2)))",
            // A difference and a negation have a sign to ClickHouse, as written too: an `Int256` holds what is left.
            "c.u256 - 1" to "($u256 - toInt256(1))",
            "-c.u256" to "-($u256)",
            "c.u256 + 1 - c.i64" to "(($u256 + toInt256(1)) - toInt256(`c`.`i64`))",
            // ClickHouse gives a rest the type of its divisor, so it is converted before it computes: without a sign.
            "c.u256 % c.u64 * c.u64" to "(toUInt256(($u256 % $u64)) * toUInt256($u64))",
            "c.u256 % c.u64 - 1" to "(toUInt256(($u256 % $u64)) - toInt256(1))",
            // Beside an `Int256` ClickHouse would take the other for one too.
            "intDiv(c.u256, c.u64 * c.u64)" to "intDiv($u256, (toUInt256($u64) * toUInt256($u64)))",
            "c.u256 % $past" to "($u256 % toUInt256('$past'))",
            "if(c.i8 = 1, c.u256, c.u256 + 1)" to "if((`c`.`i8` = 1), $u256, $next)",
            "if(c.i8 = 1, c.u256 + 1, $past)" to "if((`c`.`i8` = 1), $next, toUInt256('$past'))",
            // So is a total, of the column or of an expression.
            "r.u256_total + 1" to "(`r`.`u256_total` + toUInt256(1))",
            "r.u256_next + 1" to "(`r`.`u256_next` + toUInt256(1))",
        )
        columnsAs(table)
        selectOf(table.map { it.first }).assert()
            .contains("max((`r`.`u256` + toUInt256(1))) AS `u256_next`")
            .doesNotContain("toInt256(`c`.`u256`)", "toInt256(`r`.`u256`)", "toInt256(($u256 % $u64))")
    }

    @Test
    fun `a redacted value lowered to a level that keeps nothing should stay redacted, and take an approver`() {
        val ordersId = DatasetFixtures.id("orders")
        val display = DatasetSensitivity(SensitivityLevel.DISPLAY)
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId)),
            subject = "o",
            columns = listOf(DatasetColumn("phone_again", from = "o.phone", sensitivity = display)),
        )
        val sources = mapOf(
            ordersId to DatasetFixtures.analyst(
                "orders",
                DatasetFixtures.ORDERS.columns,
                tenant = "tenant",
                sensitivity = listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL, redact = true)),
            ),
        )
        val lowered = (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset
        lowered.columns.single().sensitivity.assert().isEqualTo(display.copy(redact = true))
        lowered.approvals.assert().containsExactly(
            DatasetApproval.ProtectionLowered(
                column = "phone_again",
                given = display.copy(redact = true),
                lineage = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, redact = true),
            ),
        )
    }
}
