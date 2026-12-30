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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/**
 * The compiler's SQL, compared with the golden files of `src/test/resources/dataset/`: a change of the SQL a
 * definition compiles to shows in the diff of its golden file.
 */
class DatasetCompilerTest {
    private fun bound(
        definition: DatasetDefinition,
        sources: Map<String, me.ahoo.wow.analytics.catalog.domain.source.SourceState> = SOURCES
    ) =
        (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset

    private fun golden(name: String): String =
        checkNotNull(javaClass.getResource("/dataset/$name.sql")) { "No golden file $name.sql." }.readText().trimEnd()

    /** The golden wide table under [view]'s name, whose digest the scheme's own test holds to values. */
    private fun goldenOrders(view: String): String = golden("orders").replace("{view}", view)

    @Test
    fun `a wide table should compile to one view of its version, reading merged sources through FINAL`() {
        val artifact = DatasetCompiler.compile(bound(DEFINITION), "shop", "orders", 3, title = "Orders")
        artifact.ddl.assert().isEqualTo(goldenOrders(artifact.view))
        artifact.view.assert().isEqualTo(DatasetCompiler.viewOf("shop", "orders", 3, artifact.select))
            .startsWith("ds_shop_orders_").endsWith("_v3")
        artifact.database.assert().isEqualTo(DatasetCompiler.DEFAULT_DATABASE)
        artifact.version.assert().isEqualTo(3)
        artifact.title.assert().isEqualTo("Orders")
        artifact.scope.assert().isEqualTo(DatasetScope(tenant = "tenant_id", owner = "owner_id"))
        artifact.sources.assert().containsExactly(ORDERS_ID, MEMBERS_ID, REGIONS_ID)
        artifact.identity.assert().isEqualTo("order_id")
        artifact.eventTime.assert().isEqualTo("month")
        artifact.approvals.assert().isEmpty()
        artifact.fields.first { it.name == "member_phone" }.assert().isEqualTo(
            DatasetField(
                name = "member_phone",
                sensitivity = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
                inputs = listOf("$MEMBERS_ID/state.customer.phone"),
            ),
        )
        artifact.fields.first { it.name == "month" }.assert()
            .isEqualTo(DatasetField("month", inputs = listOf("$ORDERS_ID/placed_at"), computed = true))
    }

    @Test
    fun `expressions should compile with every name quoted and every text escaped`() {
        val definition = DEFINITION.copy(
            sources = DEFINITION.sources.take(1),
            joins = emptyList(),
            columns = listOf(
                DatasetColumn("label", expression = "concat(o.region, ' \\ it''s `x`', toString(-o.amount % 3))"),
                DatasetColumn("big", expression = "if(o.amount >= 100 and not o.phone is null, true, false)"),
                DatasetColumn(
                    "kind",
                    expression = "multiIf(o.region in ('n', 's'), 1, o.region not in ('e'), 2.5, null)"
                ),
                DatasetColumn("`odd`", from = "o.member_id"),
            ),
            filters = listOf("o.region is not null or o.amount / 2 < 10", "o.phone != ''"),
            identity = null,
            eventTime = null,
        )
        val problems = DatasetBinder.bind(definition, SOURCES) as DatasetBinder.Result.Invalid
        problems.problems.single().assert().contains("`odd` is not a name")
        val artifact = DatasetCompiler.compile(
            bound(definition.copy(columns = definition.columns.dropLast(1))),
            "shop",
            "labels",
            1
        )
        artifact.ddl.assert().isEqualTo(golden("labels"))
        artifact.approvals.assert().containsExactly(
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.COLUMN,
                name = "big",
                values = listOf(DatasetSensitiveValue("o.phone", SensitivityLevel.DISPLAY)),
            ),
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.FILTER,
                name = "2",
                values = listOf(DatasetSensitiveValue("o.phone", SensitivityLevel.DISPLAY)),
            ),
        )
    }

    @Test
    fun `a shared dimension should compile to a tenantless view, without a tenant column`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("r", REGIONS_ID)),
            subject = "r",
            columns = listOf(DatasetColumn("code", from = "r.code"), DatasetColumn("name", from = "r.name")),
        )
        val artifact = DatasetCompiler.compile(bound(definition), "ops", "regions", 1, database = "bi")
        artifact.ddl.assert().isEqualTo(golden("regions"))
        artifact.scope.assert().isEqualTo(DatasetScope(tenantless = true))
    }

    @Test
    fun `a value inside a JSON column should read its subcolumn`() {
        val members = DatasetFixtures.analyst(
            "events",
            listOf(SourceColumn("tenant", "String"), SourceColumn("doc", "JSON")),
            tenant = "tenant",
        )
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("e", "events")),
            subject = "e",
            columns = listOf(DatasetColumn("city", from = "e.doc.address.city")),
        )
        DatasetCompiler.compile(bound(definition, mapOf("events" to members)), "shop", "events", 1).ddl.assert()
            .contains("`e`.`doc`.`address`.`city` AS `city`")
    }

    @Test
    fun `a definition should compile from the catalog's sources, or say why it does not`() {
        val orders = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 3) as DatasetCompilation.Compiled
        orders.artifact.ddl.assert().isEqualTo(goldenOrders(orders.artifact.view))
        (
            DatasetCompiler.compile(
                DEFINITION.copy(subject = "x"),
                SOURCES,
                "shop",
                "orders",
                3
            ) as DatasetCompilation.Invalid
            )
            .problems.assert().containsExactly("The subject x is not an alias of the sources.")
    }

    /** Notes joined, as [kind] says, with a rollup of themselves by their note, and filtered by [filter]. */
    private fun notesFiltered(filter: String, kind: DatasetJoinKind = DatasetJoinKind.INNER): String {
        val notes = DatasetFixtures.analyst(
            "notes",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("a", "Int64"),
                SourceColumn("b", "Nullable(Int64)"),
                SourceColumn("note", "Nullable(String)"),
                SourceColumn("latest", "SimpleAggregateFunction(anyLast, Nullable(String))"),
                SourceColumn("grouped", "SimpleAggregateFunction(anyLast, LowCardinality(Nullable(String)))"),
                SourceColumn("first", "SimpleAggregateFunction(any, String)"),
                SourceColumn("any", "Dynamic"),
                SourceColumn("either", "Variant(Int64, String)"),
                SourceColumn("doc", "JSON"),
            ),
            tenant = "tenant",
        )
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("n", "notes")),
            subject = "n",
            rollups = listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = "notes",
                    groupBy = listOf(
                        DatasetRollupKey("tenant", "r.tenant"),
                        DatasetRollupKey("key", "r.note"),
                        DatasetRollupKey("city", "r.doc.city"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("total", DatasetRollupFunction.SUM, "r.b"),
                        DatasetRollupMetric("least", DatasetRollupFunction.MIN, "r.a"),
                        DatasetRollupMetric("counted", DatasetRollupFunction.COUNT, "r.b"),
                        DatasetRollupMetric("rows", DatasetRollupFunction.COUNT),
                    ),
                ),
            ),
            joins = listOf(DatasetJoin("r", on = listOf(DatasetJoinKey("n.tenant", "r.tenant")), kind = kind)),
            columns = listOf(DatasetColumn("a", from = "n.a")),
            filters = listOf(filter),
        )
        return DatasetCompiler.compile(bound(definition, mapOf("notes" to notes)), "shop", "notes", 1).ddl
    }

    /** Each filter operator of the query protocol, rendered with its semantics there (`ClickHouseFilterCompiler`). */
    @Test
    fun `filters should mean in the view what the query protocol's filters mean`() {
        val table = listOf(
            "n.a = 1" to "(`n`.`a` = 1)",
            "n.note = null" to "`n`.`note` IS NULL",
            "n.note != null" to "`n`.`note` IS NOT NULL",
            "n.a != 1" to "(`n`.`a` != 1)",
            "n.note != 'x'" to "((`n`.`note` != 'x') OR isNull(`n`.`note`))",
            "n.note not in ('x')" to "(`n`.`note` NOT IN ('x') OR isNull(`n`.`note`))",
            "n.a not in (1)" to "`n`.`a` NOT IN (1)",
            "n.a in (1, 2)" to "`n`.`a` IN (1, 2)",
            "n.a between 1 and 2" to "(`n`.`a` BETWEEN 1 AND 2)",
            "contains(n.note, 'x')" to "(position(`n`.`note`, 'x') > 0)",
            "containsIgnoreCase(n.note, 'x')" to "match(`n`.`note`, '[Xx]')",
            "startsWith(n.note, 'x')" to "startsWith(`n`.`note`, 'x')",
            "startsWithIgnoreCase(n.note, 'x')" to "match(`n`.`note`, '^[Xx]')",
            "endsWith(n.note, 'x')" to "endsWith(`n`.`note`, 'x')",
            "endsWithIgnoreCase(n.note, 'x')" to "match(`n`.`note`, '[Xx]$')",
            // not is a NOR of one: what a null leaves undecided does not hold, so not holds (#10444).
            "not (n.note = 'x')" to "(NOT ifNull((`n`.`note` = 'x'), 0))",
            "not n.note in ('x')" to "(NOT ifNull(`n`.`note` IN ('x'), 0))",
            "not n.note between 'x' and 'y'" to "(NOT ifNull((`n`.`note` BETWEEN 'x' AND 'y'), 0))",
            "not contains(n.note, 'x')" to "(NOT ifNull((position(`n`.`note`, 'x') > 0), 0))",
            // In parentheses, since ClickHouse would deny all that follows a bare NOT.
            "(not (n.note = 'x')) * 2 = 1" to "(((NOT ifNull((`n`.`note` = 'x'), 0)) * 2) = 1)",
            "(not (n.note = 'x')) * n.a = 1" to
                "((toInt256((NOT ifNull((`n`.`note` = 'x'), 0))) * toInt256(`n`.`a`)) = 1)",
            "(not (n.note = 'x')) != true" to "((NOT ifNull((`n`.`note` = 'x'), 0)) != true)",
            // What is computed, by a call, arithmetic or a comparison, can be null.
            "lower(n.note) not in ('x')" to "ifNull(lower(`n`.`note`) NOT IN ('x'), 1)",
            "lower(n.note) != 'x'" to "ifNull((lower(`n`.`note`) != 'x'), 1)",
            "'x' != lower(n.note)" to "ifNull(('x' != lower(`n`.`note`)), 1)",
            "n.b + 1 != 2" to "ifNull(((toInt256(`n`.`b`) + toInt256(1)) != 2), 1)",
            "(n.b > 1) != true" to "ifNull(((`n`.`b` > 1) != true), 1)",
            // Written once at each level, not twice.
            "((n.b != 1) != 1) != 1" to
                "ifNull((ifNull((((`n`.`b` != 1) OR isNull(`n`.`b`)) != 1), 1) != 1), 1)",
            "n.a != -1" to "(`n`.`a` != -(1))",
            "-n.b != 1" to "ifNull((-(toInt256(`n`.`b`)) != 1), 1)",
            "n.note != lower(n.note)" to
                "ifNull((`n`.`note` != lower(`n`.`note`)), (isNull(`n`.`note`) != isNull(lower(`n`.`note`))))",
            "null not in ('x')" to "ifNull(NULL NOT IN ('x'), 1)",
            "n.latest != 'x'" to "((`n`.`latest` != 'x') OR isNull(`n`.`latest`))",
            "n.grouped not in ('x')" to "(`n`.`grouped` NOT IN ('x') OR isNull(`n`.`grouped`))",
            "n.any != 'x'" to "((`n`.`any` != 'x') OR isNull(`n`.`any`))",
            "n.either != 'x'" to "((`n`.`either` != 'x') OR isNull(`n`.`either`))",
            "n.first != 'x'" to "(`n`.`first` != 'x')",
            // A rollup's key or metric can be null when the column it reads can; a count never is.
            "r.key != 'x'" to "((`r`.`key` != 'x') OR isNull(`r`.`key`))",
            "r.city != 'x'" to "((`r`.`city` != 'x') OR isNull(`r`.`city`))",
            "r.total not in (0)" to "(`r`.`total` NOT IN (0) OR isNull(`r`.`total`))",
            "r.tenant != 'x'" to "(`r`.`tenant` != 'x')",
            "r.least not in (0)" to "`r`.`least` NOT IN (0)",
            "r.counted != 0" to "(`r`.`counted` != 0)",
            "r.rows != 0" to "(`r`.`rows` != 0)",
        )
        table.forEach { (filter, sql) ->
            notesFiltered(filter).assert().describedAs(filter).endsWith("WHERE ($sql)")
        }
    }

    /**
     * ClickHouse can take a bare `IS NULL` or `IN` apart on the right of a comparison, beside arithmetic and as a bound of
     * `BETWEEN`, so these stand in parentheses there (#10596); `DatasetOperatorsTest` asks ClickHouse of every pair.
     */
    @Test
    fun `is null and in should stand in parentheses where ClickHouse can take them apart, and in none elsewhere`() {
        val table = listOf(
            "n.a != (n.note is null)" to "(`n`.`a` != (`n`.`note` IS NULL))",
            "n.a = (n.note = null)" to "(`n`.`a` = (`n`.`note` IS NULL))",
            "n.a = (null != n.note)" to "(`n`.`a` = (`n`.`note` IS NOT NULL))",
            "1 + (n.a in (1)) = 2" to "((1 + (`n`.`a` IN (1))) = 2)",
            "(n.a not in (1)) * 2 = 2" to "(((`n`.`a` NOT IN (1)) * 2) = 2)",
            "n.a between (n.note is null) and (n.a not in (2))" to
                "(`n`.`a` BETWEEN (`n`.`note` IS NULL) AND (`n`.`a` NOT IN (2)))",
            // What keeps a null row has its own.
            "true = (n.b not in (1))" to "(true = (`n`.`b` NOT IN (1) OR isNull(`n`.`b`)))",
            "n.a = n.b + 1" to "(`n`.`a` = (toInt256(`n`.`b`) + toInt256(1)))",
            // The text of a definition that needs none stays, as a published version's is compared with it.
            "(n.note is not null) = n.a" to "(`n`.`note` IS NOT NULL = `n`.`a`)",
            "(n.a in (1)) in (0)" to "`n`.`a` IN (1) IN (0)",
            "(n.note is null) not in (0)" to "`n`.`note` IS NULL NOT IN (0)",
            "(n.a in (1)) between 0 and 1" to "(`n`.`a` IN (1) BETWEEN 0 AND 1)",
            "n.note is null and n.a in (1)" to "(`n`.`note` IS NULL AND `n`.`a` IN (1))",
            "n.a not in (1) or n.note != null" to "(`n`.`a` NOT IN (1) OR `n`.`note` IS NOT NULL)",
            "(n.a in (1)) is null" to "`n`.`a` IN (1) IS NULL",
            "-(n.a in (1)) = 0" to "(-(`n`.`a` IN (1)) = 0)",
            "n.a in (n.note is null, 2)" to "`n`.`a` IN (`n`.`note` IS NULL, 2)",
            "if(n.note is null, n.a in (1), 0) = 1" to "(if(`n`.`note` IS NULL, `n`.`a` IN (1), 0) = 1)",
        )
        table.forEach { (filter, sql) ->
            notesFiltered(filter).assert().describedAs(filter).endsWith("WHERE ($sql)")
        }
    }

    @Test
    fun `a left joined rollup's values should keep their nulls under != and not in, a count's too`() {
        val table = listOf(
            "r.tenant != 'x'" to "((`r`.`tenant` != 'x') OR isNull(`r`.`tenant`))",
            "r.total not in (0)" to "(`r`.`total` NOT IN (0) OR isNull(`r`.`total`))",
            "r.rows != 0" to "((`r`.`rows` != 0) OR isNull(`r`.`rows`))",
        )
        table.forEach { (filter, sql) ->
            notesFiltered(filter, DatasetJoinKind.LEFT).assert().describedAs(filter).contains("WHERE ($sql)\n")
        }
    }

    /** A Wow table's exact decimal is a `Decimal(76, 38)`, whose product and quotient ClickHouse overflows (#10400). */
    @Test
    fun `an expression should compute with the double of a wide decimal, and a column keep the decimal`() {
        val prices = DatasetFixtures.analyst(
            "prices",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("total", "Decimal(76, 38)"),
                SourceColumn("rate", "Nullable(Decimal(76, 38))"),
                SourceColumn("paid", "Decimal(38, 2)"),
                SourceColumn("sum", "SimpleAggregateFunction(sum, Decimal(76, 38))"),
                SourceColumn("fine", "Decimal(76, 40)"),
            ),
            tenant = "tenant",
        )
        val total = "JSONExtractFloat(concat(toString(`p`.`total`), 'e0'))"
        val rate = "JSONExtractFloat(concat(toString(`p`.`rate`), 'e0'))"
        listOf(
            "p.total * p.rate" to "($total * $rate)",
            "-p.total / p.paid" to "(-($total) / `p`.`paid`)",
            "round(p.total, 2)" to "round($total, 2)",
            "p.rate = 0.1" to "($rate = 0.1)",
            "p.rate != 0.1" to "(($rate != 0.1) OR isNull($rate))",
            "p.total in (0.1, p.rate)" to "$total IN (0.1, $rate)",
            "p.total between 0.1 and p.rate" to "($total BETWEEN 0.1 AND $rate)",
            "p.rate is null" to "`p`.`rate` IS NULL",
            "p.sum * 2" to "(JSONExtractFloat(concat(toString(`p`.`sum`), 'e0')) * 2)",
            // A conversion computes nothing: it reads every digit, where 0.29 as a double is 0.28 of two digits.
            "toDecimal64(p.total, 2)" to "toDecimal64(`p`.`total`, 2)",
            "toString(p.total)" to "toString(`p`.`total`)",
            "toFloat64(p.total)" to "toFloat64($total)",
            "concat(p.total, ' CNY')" to "concat(`p`.`total`, ' CNY')",
            // Nor does a call that gives one of its arguments, each such a decimal, a whole literal or null.
            "ifNull(p.rate, 0)" to "ifNull(`p`.`rate`, 0)",
            "ifNull(p.rate, -1)" to "ifNull(`p`.`rate`, -(1))",
            "coalesce(p.rate, p.total, 0)" to "coalesce(`p`.`rate`, `p`.`total`, 0)",
            "nullIf(p.total, 0)" to "nullIf(`p`.`total`, 0)",
            "greatest(p.total, least(p.rate, 1))" to "greatest(`p`.`total`, least(`p`.`rate`, 1))",
            "if(p.rate > 1, p.total, null)" to "if(($rate > 1), `p`.`total`, NULL)",
            "multiIf(p.rate > 1, p.total, p.rate > 0, p.rate, 0)" to
                "multiIf(($rate > 1), `p`.`total`, ($rate > 0), `p`.`rate`, 0)",
            // What computes with it reads its double all the same.
            "ifNull(p.rate, 0) * 2" to "(JSONExtractFloat(concat(toString(ifNull(`p`.`rate`, 0)), 'e0')) * 2)",
            // ClickHouse has no common type of it and a fraction, a double, a number past 64 bits or another scale.
            "ifNull(p.rate, 0.5)" to "ifNull($rate, 0.5)",
            "if(p.paid > 1, p.total, p.total * p.rate)" to "if((`p`.`paid` > 1), $total, ($total * $rate))",
            "ifNull(p.rate, 1000000000000000000000)" to "ifNull($rate, 1000000000000000000000)",
            "ifNull(p.rate, p.fine)" to "ifNull($rate, JSONExtractFloat(concat(toString(`p`.`fine`), 'e0')))",
        ).forEach { (expression, sql) ->
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("p", "prices")),
                subject = "p",
                columns = listOf(DatasetColumn("total", from = "p.total"), DatasetColumn("v", expression = expression)),
            )
            DatasetCompiler.compile(bound(definition, mapOf("prices" to prices)), "shop", "prices", 1).ddl.assert()
                .describedAs(expression).contains("    `p`.`total` AS `total`,\n    $sql AS `v`\n")
        }
    }

    @Test
    fun `a version should name the columns it reads of its sources, once each, with their types`() {
        val definition = DEFINITION.copy(
            rollups = listOf(
                DatasetRollup(
                    "w",
                    ORDERS_ID,
                    groupBy = listOf(DatasetRollupKey("tenant", "w.tenant"), DatasetRollupKey("member", "w.member_id")),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "w.amount")),
                ),
            ),
            joins = DEFINITION.joins + DatasetJoin(
                "w",
                on = listOf(DatasetJoinKey("o.tenant", "w.tenant"), DatasetJoinKey("o.member_id", "w.member")),
                accessMode = me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode.REFERENCE_ONLY,
            ),
            columns = DEFINITION.columns.filter { it.name != "phone" },
        )
        DatasetCompiler.compile(bound(definition), "shop", "orders", 1).sourceColumns.assert().isEqualTo(
            listOf(
                SourceColumn("$ORDERS_ID/amount", "Decimal(18, 2)"),
                SourceColumn("$ORDERS_ID/member_id", "String"),
                SourceColumn("$ORDERS_ID/owner", "String"),
                SourceColumn("$ORDERS_ID/placed_at", "DateTime64(3, 'UTC')"),
                SourceColumn("$ORDERS_ID/region", "String"),
                SourceColumn("$ORDERS_ID/tenant", "String"),
                SourceColumn("$REGIONS_ID/code", "String"),
                SourceColumn("$REGIONS_ID/name", "String"),
            ) + DatasetFixtures.ACCESS_COLUMNS.map { it.copy(name = "$MEMBERS_ID/${it.name}") } +
                listOf("id", "state", "tenant_id").map { SourceColumn("$MEMBERS_ID/$it", "String") },
        )
    }

    @Test
    fun `a left join's values should keep their nulls under != and not in`() {
        val definition = DatasetFixtures.MEMBERS_RESTRICTED.copy(
            filters = listOf("m.state.customer.name not in ('x')", "m.id != 'y'")
        )
        DatasetCompiler.compile(bound(definition), "shop", "orders", 1).ddl.assert().contains(
            "WHERE ((JSONExtract(`m`.`state`, 'customer', 'name', 'Nullable(String)') NOT IN ('x') OR " +
                "isNull(JSONExtract(`m`.`state`, 'customer', 'name', 'Nullable(String)')))) AND " +
                "(((`m`.`id` != 'y') OR isNull(`m`.`id`)))",
        )
    }

    @Test
    fun `LowCardinality Nullable, right-hand nullable, both-nullable, JSON subcolumn, and left-hand null comparisons should preserve null semantics`() {
        val orders = DatasetFixtures.analyst(
            "orders",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("status", "String"),
                SourceColumn("tag", "LowCardinality(String)"),
                SourceColumn("region", "LowCardinality(Nullable(String))"),
                SourceColumn("note", "Nullable(String)"),
                SourceColumn("doc", "JSON"),
                SourceColumn("payload", "String"),
            ),
            tenant = "tenant",
        )
        val refunds = DatasetFixtures.analyst(
            "refunds",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("order_status", "String"),
            ),
            tenant = "tenant",
        )
        val sources = mapOf("orders" to orders, "refunds" to refunds)

        fun compileFilter(filter: String): String {
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("o", "orders"), DatasetSource("r", "refunds")),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        "r",
                        on = listOf(DatasetJoinKey("o.tenant", "r.tenant")),
                        kind = DatasetJoinKind.LEFT,
                    ),
                ),
                columns = listOf(DatasetColumn("status", from = "o.status")),
                filters = listOf(filter),
            )
            return DatasetCompiler.compile(bound(definition, sources), "shop", "orders", 1).ddl
        }

        val cases = listOf(
            // LowCardinality(Nullable(...)) keeps NULL rows under != and not in; non-nullable LowCardinality does not.
            "o.region != 'EU'" to "((`o`.`region` != 'EU') OR isNull(`o`.`region`))",
            "o.region in ('EU', 'US')" to "`o`.`region` IN ('EU', 'US')",
            "o.region in ('EU', 'null')" to "`o`.`region` IN ('EU', 'null')",
            "o.region in ('EU', 'US') or o.region is null" to "(`o`.`region` IN ('EU', 'US') OR `o`.`region` IS NULL)",
            "o.region not in ('EU', 'US')" to "(`o`.`region` NOT IN ('EU', 'US') OR isNull(`o`.`region`))",
            "o.region not in ('EU', 'US') and o.region is not null" to
                "((`o`.`region` NOT IN ('EU', 'US') OR isNull(`o`.`region`)) AND `o`.`region` IS NOT NULL)",
            "o.tag != 'vip'" to "(`o`.`tag` != 'vip')",
            "o.tag not in ('vip')" to "`o`.`tag` NOT IN ('vip')",
            // Right-hand nullable and left-joined operands under != keep NULL rows.
            "'x' != o.note" to "(('x' != `o`.`note`) OR isNull(`o`.`note`))",
            "o.status != r.order_status" to "((`o`.`status` != `r`.`order_status`) OR isNull(`r`.`order_status`))",
            // Both sides nullable under != uses null-safe inequality so NULL != NULL is false while NULL != 'x' is true.
            "o.region != o.note" to
                "ifNull((`o`.`region` != `o`.`note`), (isNull(`o`.`region`) != isNull(`o`.`note`)))",
            "o.note != r.order_status" to
                "ifNull((`o`.`note` != `r`.`order_status`), (isNull(`o`.`note`) != isNull(`r`.`order_status`)))",
            // A value inside JSON is nullable, read as a JSON subcolumn (Dynamic) or out of a text: it may be missing.
            "o.doc.city != 'Paris'" to "((`o`.`doc`.`city` != 'Paris') OR isNull(`o`.`doc`.`city`))",
            "o.doc.city in ('Paris')" to "arrayExists(__wow_in -> ifNull((__wow_in = 'Paris'), 0), [`o`.`doc`.`city`])",
            "o.doc.city not in ('Paris')" to
                "(NOT arrayExists(__wow_in -> ifNull((__wow_in = 'Paris'), 0), [`o`.`doc`.`city`]))",
            "o.payload.city != 'Paris'" to
                "((JSONExtract(`o`.`payload`, 'city', 'Nullable(String)') != 'Paris') OR " +
                "isNull(JSONExtract(`o`.`payload`, 'city', 'Nullable(String)')))",
            "o.payload.city = 'Paris'" to "(JSONExtract(`o`.`payload`, 'city', 'Nullable(String)') = 'Paris')",
            // Symmetric null literal comparisons on left or right (and both).
            "null = o.note" to "`o`.`note` IS NULL",
            "null != o.note" to "`o`.`note` IS NOT NULL",
            "null <> o.note" to "`o`.`note` IS NOT NULL",
            "null = null" to "NULL IS NULL",
            "null != null" to "NULL IS NOT NULL",
        )
        cases.forEach { (filter, expected) ->
            compileFilter(filter).assert().describedAs(filter).contains("WHERE ($expected)")
        }
    }

    @Test
    fun `a sensitive value that is not text should be shown by its text, so it can be masked`() {
        val definition = DEFINITION.copy(
            columns = listOf(
                DatasetColumn("phone", from = "o.phone"),
                DatasetColumn("member_phone", from = "m.state.customer.phone"),
                DatasetColumn(
                    "amount",
                    from = "o.amount",
                    sensitivity = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
                ),
                DatasetColumn("masked", expression = "concat(o.phone, 'x')"),
                DatasetColumn("plain", from = "o.amount"),
            ),
            identity = null,
            eventTime = null,
        )
        val ddl = DatasetCompiler.compile(bound(definition), "shop", "orders", 1).ddl
        ddl.assert().contains("`o`.`phone` AS `phone`")
            .contains("JSONExtract(`m`.`state`, 'customer', 'phone', 'Nullable(String)') AS `member_phone`")
            .contains("toString(`o`.`amount`) AS `amount`")
            .contains("toString(concat(`o`.`phone`, 'x')) AS `masked`")
            .contains("`o`.`amount` AS `plain`")
        val json = DatasetFixtures.analyst(
            "events",
            listOf(SourceColumn("tenant", "String"), SourceColumn("doc", "JSON")),
            tenant = "tenant",
            sensitivity = listOf(
                FieldSensitivity("doc", SensitivityLevel.DISPLAY)
            ),
        )
        val inside = DatasetDefinition(
            sources = listOf(DatasetSource("e", "events")),
            subject = "e",
            columns = listOf(DatasetColumn("city", from = "e.doc.address.city")),
        )
        DatasetCompiler.compile(bound(inside, mapOf("events" to json)), "shop", "events", 1).ddl.assert()
            .contains("toString(`e`.`doc`.`address`.`city`) AS `city`")
    }

    @Test
    fun `a scope's column should be protected as its source marks it, shown by its text when it is not text`() {
        fun compiled(vararg marks: FieldSensitivity): DatasetArtifact {
            val orders = DatasetFixtures.analyst(
                "orders",
                listOf(SourceColumn("tenant", "String"), SourceColumn("owner", "UInt64"), SourceColumn("id", "String")),
                tenant = "tenant",
                owner = "owner",
                sensitivity = marks.toList(),
            )
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("o", "orders")),
                subject = "o",
                columns = listOf(DatasetColumn("order_id", from = "o.id")),
            )
            return DatasetCompiler.compile(bound(definition, mapOf("orders" to orders)), "shop", "orders", 1)
        }
        val marked = compiled(
            FieldSensitivity("tenant", SensitivityLevel.DISPLAY, keepPrefix = 2),
            FieldSensitivity("owner", SensitivityLevel.CONFIDENTIAL),
        )
        marked.fields.map { it.name to it.sensitivity }.assert().containsExactly(
            "tenant_id" to DatasetSensitivity(SensitivityLevel.DISPLAY, 2),
            // Not text: a mask would tell how long it is.
            "owner_id" to DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, redact = true),
            "order_id" to null,
        )
        marked.fields.first().inputs.assert().containsExactly("orders/tenant")
        marked.ddl.assert().contains("`o`.`tenant` AS `tenant_id`").contains("toString(`o`.`owner`) AS `owner_id`")
        marked.approvals.assert().isEmpty()

        val unmarked = compiled(FieldSensitivity("tenant"), FieldSensitivity("owner"))
        unmarked.fields.map { it.name }.assert().containsExactly("order_id")
        unmarked.ddl.assert().contains("`o`.`owner` AS `owner_id`")
    }

    @Test
    fun `a Wow subject's scope columns should be protected as its reviewed marks say`() {
        val members = DatasetFixtures.members().apply {
            val marks = listOf(
                FieldSensitivity("space_id", SensitivityLevel.DISPLAY, keepSuffix = 2),
                FieldSensitivity("owner_id", SensitivityLevel.CONFIDENTIAL, keepPrefix = 3, strategy = "custom"),
            )
            onSourcing(SourceSensitivityReviewed(marks))
        }
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("m", MEMBERS_ID)),
            subject = "m",
            columns = listOf(DatasetColumn("member_id", from = "m.id")),
        )
        val artifact = DatasetCompiler.compile(bound(definition, mapOf(MEMBERS_ID to members)), "shop", "members", 1)
        artifact.fields.map { it.name to it.sensitivity }.assert().containsExactly(
            // A custom strategy is the source's own: here the whole value is masked.
            "owner_id" to DatasetSensitivity(SensitivityLevel.CONFIDENTIAL),
            "space_id" to DatasetSensitivity(SensitivityLevel.DISPLAY, keepSuffix = 2),
            "member_id" to null,
        )
    }

    @Test
    fun `a view's name should be its readable id, the digest of the exact id and the query, and the version`() {
        // The scheme, held to values: the first 32 hex of the SHA-256 of "shop.orders", a zero byte and the query.
        DatasetCompiler.viewOf("shop", "orders", 1, "SELECT 1").assert()
            .isEqualTo("ds_shop_orders_1779a99800db279355e509c78aa0a79e_v1")
        DatasetCompiler.viewOf("shop", "orders", 1, "SELECT 2").assert()
            .isEqualTo("ds_shop_orders_a4dc2f25fdd84a1d7b55bd229ca9e0f2_v1")
        // Ids that read the same once made safe: by '-' or '_', by case, by where the context ends.
        listOf(
            listOf("shop" to "a-b", "shop" to "a_b", "shop" to "A_b"),
            listOf("a_b" to "c", "a" to "b_c"),
        ).forEach { same ->
            val views = same.map { (context, name) -> DatasetCompiler.viewOf(context, name, 1, "SELECT 1") }
            views.map { it.substringBeforeLast('_').substringBeforeLast('_') }.distinct().assert().hasSize(1)
            views.distinct().assert().hasSize(same.size)
        }
    }

    @Test
    fun `a view's name should be safe and its version positive`() {
        DatasetCompiler.viewOf(
            "shop-ops",
            "Orders",
            12,
            "SELECT 1"
        ).assert().isEqualTo("ds_shop_ops_orders_9ee3860b8093e9608d8193242393b32e_v12")
        assertThrownBy<IllegalArgumentException> { DatasetCompiler.compile(bound(DEFINITION), "shop", "orders", 0) }
        DatasetCompiler.quote("a`b\\c").assert().isEqualTo("`a\\`b\\\\c`")
        DatasetCompiler.literal("it's \\").assert().isEqualTo("'it\\'s \\\\'")
    }

    @Test
    fun `a Distributed source should compile with FINAL when verified, directly when non-merging, and fail closed otherwise`() {
        fun distributedSource(table: String, mode: TableReadMode, problem: String? = null) =
            me.ahoo.wow.analytics.catalog.domain.source.SourceState().apply {
                onSourcing(
                    SourceDrafted(
                        "warehouse",
                        "clickhouse",
                        "analytics",
                        table,
                        "uuid-$table",
                        "Distributed",
                        listOf(SourceColumn("tenant_id", "String"), SourceColumn("quantity", "Int64")),
                        mode,
                        problem,
                    ),
                )
                onSourcing(SourceRevised(tenantColumn = "tenant_id"))
                onSourcing(SourceSensitivityReviewed(listOf(FieldSensitivity("tenant_id"))))
                onSourcing(SourceReviewed)
            }

        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("s", "dist")),
            subject = "s",
            columns = listOf(DatasetColumn("quantity", from = "s.quantity")),
        )
        val finalCompiled = DatasetCompiler.compile(
            definition,
            mapOf("dist" to distributedSource("shop__order__state", TableReadMode.FINAL)),
            "shop",
            "orders_dist",
            1,
        ) as DatasetCompilation.Compiled
        finalCompiled.artifact.ddl.assert()
            .contains("FROM (SELECT `tenant_id`, `quantity` FROM `analytics`.`shop__order__state` FINAL) AS `s`")

        val directCompiled = DatasetCompiler.compile(
            definition,
            mapOf("dist" to distributedSource("shop__events_plain", TableReadMode.DIRECT)),
            "shop",
            "events_dist",
            1,
        ) as DatasetCompilation.Compiled
        directCompiled.artifact.ddl.assert().contains("FROM `analytics`.`shop__events_plain` AS `s`")
            .doesNotContain("FINAL")

        val unsupported = DatasetCompiler.compile(
            definition,
            mapOf("dist" to distributedSource("shop__bad__state", TableReadMode.UNSUPPORTED, "has no sharding key")),
            "shop",
            "bad_dist",
            1,
        ) as DatasetCompilation.Invalid
        unsupported.absent.assert().isFalse()
        unsupported.problems.single().assert().contains("shop__bad__state", "has no sharding key")
    }
}
