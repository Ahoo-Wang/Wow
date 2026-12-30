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
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.CREDIT_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.creditSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.invoiceSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.typedSource
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import org.junit.jupiter.api.Test

/**
 * No `SELECT` of a view has two `ARRAY JOIN`s (#11664): the unnests one would expand are expanded by a subquery each,
 * and an unnest that is the only one of its `SELECT` stays where it was.
 */
class DatasetNestedUnnestTest {
    private val sources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource(governed = true))

    private fun compile(
        definition: DatasetDefinition,
        from: Map<String, SourceState> = sources,
        version: Int = 1,
    ): DatasetCompilation = DatasetCompiler.compile(definition, from, "billing", "nested", version)

    private fun sqlOf(definition: DatasetDefinition, from: Map<String, SourceState> = sources): String =
        when (val result = compile(definition, from)) {
            is DatasetCompilation.Compiled -> result.artifact.select
            is DatasetCompilation.Invalid -> error("Compilation failed: ${result.problems.joinToString("; ")}")
        }

    /** The invoice's id identifies a row only while no unnest repeats it (#11665). */
    private fun invoices(vararg unnests: DatasetUnnest, columns: List<DatasetColumn>) = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        unnests = unnests.toList(),
        columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")) + columns,
        identity = "id".takeIf { unnests.isEmpty() },
    )

    /** Invoices joined to their credits, each with the arrays its [unnests] expand. */
    private fun joined(
        kind: DatasetJoinKind,
        on: DatasetJoinKey,
        vararg unnests: DatasetUnnest,
        columns: List<DatasetColumn>,
    ): DatasetDefinition = invoices(*unnests, columns = columns).let {
        it.copy(
            sources = it.sources + DatasetSource("cr", CREDIT_ID),
            joins = listOf(DatasetJoin("cr", listOf(DatasetJoinKey("inv.tenant_id", "cr.tenant_id"), on), kind)),
        )
    }

    /** Invoices beside what their credits add up to, over the arrays [unnests] expand of a credit. */
    private fun rolledUp(vararg unnests: DatasetUnnest, filters: List<String> = emptyList()): DatasetDefinition =
        invoices(columns = listOf(DatasetColumn("amount", from = "cr.amount"))).copy(
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = unnests.toList(),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("item_id", "cl.originalItemId"),
                    ),
                    metrics = listOf(DatasetRollupMetric("amount", DatasetRollupFunction.SUM, from = "cl.amount")),
                    filters = filters,
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "cr.item_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
        )

    private fun linkedSiblings(): DatasetDefinition = invoices(
        DatasetUnnest("item", "inv.state.items"),
        DatasetUnnest("adj", "inv.state.adjustments"),
        columns = listOf(DatasetColumn("sku", from = "item.sku"), DatasetColumn("delta", from = "adj.delta")),
    ).copy(filters = listOf("item.id = adj.itemId"))

    @Test
    fun `linked sibling unnests of the subject are expanded by a subquery each, which drops the state after the last`() {
        val sql = sqlOf(linkedSiblings())
        sql.assert()
            .contains(
                "\nFROM (SELECT `inv`.`tenant_id` AS `tenant_id`, `inv`.`aggregate_id` AS `aggregate_id`, " +
                    "`inv`.`__unnest_v_0` AS `__unnest_v_0`, `inv`.`__unnest_v_2` AS `__unnest_v_2`, " +
                    "toDecimal256OrNull(JSONExtractString(`adj`, 'delta'), 38) AS `__unnest_v_1`, " +
                    "JSONExtract(`adj`, 'itemId', 'Nullable(String)') AS `__unnest_v_3` " +
                    "FROM (SELECT `inv`.`tenant_id` AS `tenant_id`, `inv`.`aggregate_id` AS `aggregate_id`, " +
                    "`inv`.`state` AS `state`, JSONExtract(`item`, 'sku', 'Nullable(String)') AS `__unnest_v_0`, " +
                    "JSONExtract(`item`, 'id', 'Nullable(String)') AS `__unnest_v_2` " +
                    "FROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv` " +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`) AS `inv` " +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'adjustments') AS `adj`) AS `inv`\n" +
                    "WHERE ((`inv`.`__unnest_v_2` = `inv`.`__unnest_v_3`))",
            )
            .contains("    `inv`.`__unnest_v_0` AS `sku`")
            .contains("    `inv`.`__unnest_v_1` AS `delta`")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `linked sibling unnests of a rollup are expanded by a subquery each, which keeps the access of its rows`() {
        val sql = sqlOf(
            rolledUp(
                DatasetUnnest("cl", "cr.state.lines"),
                DatasetUnnest("batch", "cr.state.batches"),
                filters = listOf("cl.id = batch.id"),
            ),
        )
        val kept = "`cr`.`access` AS `access`, `cr`.`access_region` AS `access_region`"
        sql.assert().contains(
            "sum(`cr`.`__unnest_v_1`) AS `amount`, " +
                "CAST(groupUniqArray(tuple(`cr`.`access`, `cr`.`access_region`)), " +
                "'Array(Tuple(`access` String, `access_region` String))') AS `__access_cr__records` " +
                "FROM (SELECT `cr`.`tenant_id` AS `tenant_id`, $kept, `cr`.`__unnest_v_0` AS `__unnest_v_0`, " +
                "`cr`.`__unnest_v_1` AS `__unnest_v_1`, `cr`.`__unnest_v_2` AS `__unnest_v_2`, " +
                "JSONExtract(`batch`, 'id', 'Nullable(String)') AS `__unnest_v_3` " +
                "FROM (SELECT `cr`.`tenant_id` AS `tenant_id`, `cr`.`state` AS `state`, $kept, " +
                "JSONExtract(`cl`, 'originalItemId', 'Nullable(String)') AS `__unnest_v_0`, " +
                "toDecimal256OrNull(JSONExtractString(`cl`, 'amount'), 38) AS `__unnest_v_1`, " +
                "JSONExtract(`cl`, 'id', 'Nullable(String)') AS `__unnest_v_2` " +
                "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl`) AS `cr` " +
                "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'batches') AS `batch`) AS `cr` " +
                "WHERE ((`cr`.`__unnest_v_2` = `cr`.`__unnest_v_3`)) " +
                "GROUP BY `cr`.`tenant_id`, `cr`.`__unnest_v_0`) AS `cr` ON ",
        )
        sql.assert().doesNotContain("LEFT ARRAY JOIN")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `an unnest of a joined source beside one of the subject is expanded before the join and keeps empty arrays`() {
        val left = "(SELECT `inv`.`tenant_id` AS `tenant_id`, `inv`.`aggregate_id` AS `aggregate_id`, " +
            "JSONExtract(`item`, 'sku', 'Nullable(String)') AS `__unnest_v_0`, JSONExtract(`item`, 'id', 'Nullable(String)') AS `__unnest_v_1` " +
            "FROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv` " +
            "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`) AS `inv`"
        val right = "(SELECT `cr`.`tenant_id` AS `tenant_id`, `cr`.`aggregate_id` AS `aggregate_id`, " +
            "`cr`.`access` AS `access`, `cr`.`access_region` AS `access_region`, " +
            "JSONExtract(`cl`, 'id', 'Nullable(String)') AS `__unnest_v_0` " +
            "FROM (SELECT `tenant_id`, `aggregate_id`, `state`, `access`, `access_region` " +
            "FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
            "LEFT ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl`) AS `cr` " +
            "ON `inv`.`tenant_id` = `cr`.`tenant_id` AND nullIf(`inv`.`__unnest_v_1`, '') = `cr`.`aggregate_id`"
        listOf(DatasetJoinKind.INNER, DatasetJoinKind.LEFT).forEach { kind ->
            val sql = sqlOf(
                joined(
                    kind,
                    DatasetJoinKey("item.id", "cr.aggregate_id"),
                    DatasetUnnest("item", "inv.state.items"),
                    DatasetUnnest("cl", "cr.state.lines"),
                    columns = listOf(DatasetColumn("sku", from = "item.sku"), DatasetColumn("line_id", from = "cl.id")),
                ),
            )
            sql.assert()
                .contains("\nFROM $left\nGLOBAL $kind JOIN $right")
                .contains("    `inv`.`__unnest_v_0` AS `sku`")
                // A line without an id, or an invoice without a credit, has no id: not an empty one.
                .contains("    `cr`.`__unnest_v_0` AS `line_id`")
            maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
        }
    }

    @Test
    fun `an expanded joined source extracts outer JSON state paths and drops raw state before GLOBAL JOIN`() {
        val sql = sqlOf(
            joined(
                DatasetJoinKind.LEFT,
                DatasetJoinKey("item.id", "cr.aggregate_id"),
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("cl", "cr.state.lines"),
                columns = listOf(
                    DatasetColumn("line_id", from = "cl.id"),
                    DatasetColumn("credit_kind", from = "cr.state.kind"),
                    DatasetColumn("line_count", expression = "length(cr.state.lines)"),
                ),
            ),
        )
        val joinLine = sql.lines().first { it.startsWith("GLOBAL LEFT JOIN ") }
        joinLine.assert()
            .doesNotContain("`cr`.`state` AS `state`")
            .doesNotContain("AS `__unnest_cl`")
            .contains("JSONExtract(`cr`.`state`, 'kind', 'Nullable(String)') AS `__unnest_v_1`")
            .contains("JSONLength(`cr`.`state`, 'lines') AS `__unnest_v_2`")
            .contains("JSONExtract(`cl`, 'id', 'Nullable(String)') AS `__unnest_v_0`")
        sql.assert()
            .contains("    `cr`.`__unnest_v_0` AS `line_id`")
            .contains("    `cr`.`__unnest_v_1` AS `credit_kind`")
            .contains("    toString(`cr`.`__unnest_v_2`) AS `line_count`")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `chained unnests of a joined source extract parent fields early and drop parent elements before GLOBAL JOIN`() {
        val sql = sqlOf(
            joined(
                DatasetJoinKind.LEFT,
                DatasetJoinKey("inv.aggregate_id", "bline.id"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
                columns = listOf(
                    DatasetColumn("credit_kind", from = "cr.state.kind"),
                    DatasetColumn("batch_id", from = "batch.id"),
                    DatasetColumn("amount", from = "bline.amount"),
                ),
            ),
        )
        val joinLine = sql.lines().first { it.startsWith("GLOBAL LEFT JOIN ") }
        val outerProjection = joinLine.substringAfter("GLOBAL LEFT JOIN (SELECT ").substringBefore(" FROM ")
        outerProjection.assert()
            .doesNotContain("`state`")
            .doesNotContain("`__unnest_batch`")
            .doesNotContain("`__unnest_bline`")
            .contains("`cr`.`__unnest_v_0` AS `__unnest_v_0`")
            .contains("`cr`.`__unnest_v_1` AS `__unnest_v_1`")
            .contains("toDecimal256OrNull(JSONExtractString(`bline`, 'amount'), 38) AS `__unnest_v_2`")
            .contains("JSONExtract(`bline`, 'id', 'Nullable(String)') AS `__unnest_v_3`")
        joinLine.assert()
            .contains("JSONExtract(`cr`.`state`, 'kind', 'Nullable(String)') AS `__unnest_v_0`")
            .contains("JSONExtract(`batch`, 'id', 'Nullable(String)') AS `__unnest_v_1`")
        sql.assert()
            .contains("    `cr`.`__unnest_v_0` AS `credit_kind`")
            .contains("    `cr`.`__unnest_v_1` AS `batch_id`")
            .contains("    `cr`.`__unnest_v_2` AS `amount`")
            .contains(
                "ON `inv`.`tenant_id` = `cr`.`tenant_id` AND `inv`.`aggregate_id` = nullIf(`cr`.`__unnest_v_3`, '')",
            )
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `extracted scalar column names skip colliding physical columns on the expanded source`() {
        val taken = creditSource(governed = true, extraCols = listOf(SourceColumn("__unnest_v_0", "String")))
        val definition = joined(
            DatasetJoinKind.LEFT,
            DatasetJoinKey("item.id", "cr.aggregate_id"),
            DatasetUnnest("item", "inv.state.items"),
            DatasetUnnest("cl", "cr.state.lines"),
            columns = listOf(
                DatasetColumn("line_id", from = "cl.id"),
                DatasetColumn("credit_kind", from = "cr.state.kind"),
            ),
        )
        val compiled = compile(definition, sources + (CREDIT_ID to taken)) as DatasetCompilation.Compiled
        val joinLine = compiled.artifact.select.lines().first { it.startsWith("GLOBAL LEFT JOIN ") }
        joinLine.assert()
            .doesNotContain("AS `__unnest_v_0`")
            .contains("AS `__unnest_v_1`")
            .contains("AS `__unnest_v_2`")
    }

    @Test
    fun `an unnest of what a join keys on is expanded after the join while it is the only one there`() {
        val sql = sqlOf(
            joined(
                DatasetJoinKind.LEFT,
                DatasetJoinKey("inv.aggregate_id", "batch.id"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("bline", "batch.lines"),
                columns = listOf(DatasetColumn("line_id", from = "bline.id")),
            ),
        )
        sql.assert()
            .contains(
                "\nGLOBAL LEFT JOIN (SELECT `cr`.`tenant_id` AS `tenant_id`, `cr`.`access` AS `access`, " +
                    "`cr`.`access_region` AS `access_region`, `batch` AS `__unnest_batch` " +
                    "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                    "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'batches') AS `batch`) AS `cr` " +
                    "ON `inv`.`tenant_id` = `cr`.`tenant_id` AND " +
                    "`inv`.`aggregate_id` = nullIf(JSONExtractString(`cr`.`__unnest_batch`, 'id'), '')\n" +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(ifNull(`cr`.`__unnest_batch`, ''), 'lines') AS `bline`\n",
            )
            .contains("    JSONExtract(`bline`, 'id', 'Nullable(String)') AS `line_id`")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `the only unnest of a SELECT is expanded where it always was`() {
        sqlOf(
            invoices(
                DatasetUnnest("item", "inv.state.items"),
                columns = listOf(DatasetColumn("sku", from = "item.sku")),
            ),
        ).assert().isEqualTo(
            """
            SELECT
                `inv`.`tenant_id` AS `tenant_id`,
                `inv`.`aggregate_id` AS `id`,
                JSONExtract(`item`, 'sku', 'Nullable(String)') AS `sku`
            FROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv`
            LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`
            """.trimIndent(),
        )
        sqlOf(rolledUp(DatasetUnnest("cl", "cr.state.lines"))).assert().contains(
            "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl` " +
                "GROUP BY `cr`.`tenant_id`, JSONExtract(`cl`, 'originalItemId', 'Nullable(String)')) AS `cr` ON ",
        )
    }

    @Test
    fun `the only unnest a joined source expands is projected as it always was, beside one of the subject too`() {
        val sql = sqlOf(
            joined(
                DatasetJoinKind.LEFT,
                DatasetJoinKey("item.id", "cl.originalItemId"),
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("cl", "cr.state.lines"),
                columns = listOf(
                    DatasetColumn("line_id", from = "cl.id"),
                    DatasetColumn("amount", from = "cl.amount"),
                    DatasetColumn("credit_kind", from = "cr.state.kind"),
                ),
            ),
        )
        sql.assert()
            .contains(
                "\nFROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv`\n" +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`\n" +
                    "GLOBAL LEFT JOIN (SELECT `cr`.`tenant_id` AS `tenant_id`, `cr`.`state` AS `state`, " +
                    "`cr`.`access` AS `access`, `cr`.`access_region` AS `access_region`, `cl` AS `__unnest_cl` " +
                    "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                    "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl`) AS `cr` " +
                    "ON `inv`.`tenant_id` = `cr`.`tenant_id` AND " +
                    "nullIf(JSONExtractString(`item`, 'id'), '') = nullIf(JSONExtractString(`cr`.`__unnest_cl`, 'originalItemId'), '')",
            )
            .contains("    JSONExtract(`cr`.`__unnest_cl`, 'id', 'Nullable(String)') AS `line_id`")
            .contains("    toDecimal256OrNull(JSONExtractString(`cr`.`__unnest_cl`, 'amount'), 38) AS `amount`")
            .contains("    JSONExtract(`cr`.`state`, 'kind', 'Nullable(String)') AS `credit_kind`")
            .doesNotContain("__unnest_v_")
    }

    @Test
    fun `a view with nested subqueries is held to what its sources ask today as any other`() {
        val definition = rolledUp(DatasetUnnest("cl", "cr.state.lines")).let {
            val siblings = linkedSiblings()
            it.copy(
                unnests = siblings.unnests,
                filters = siblings.filters,
                columns = it.columns + siblings.columns.drop(1),
                identity = siblings.identity,
            )
        }
        val before = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val published = (compile(definition, before) as DatasetCompilation.Compiled).artifact
        val today = compile(definition, before, version = 2)
        DatasetExposure.of(published, today).assert().isEmpty()

        // A credit without its lines is absent: what is still bound is compared by the text of the view's sources.
        val withoutLines = typedSource(
            table = "billing__credit__state",
            aggregate = "credit",
            declaredPaths = listOf("state.kind"),
            pathTypes = listOf(SourcePathType("state.kind", SourcePathType.SCALAR, "string", arrayDepth = 0)),
        )
        val absent = compile(
            definition,
            before + (CREDIT_ID to withoutLines),
            version = 2
        ) as DatasetCompilation.Invalid
        absent.absent.assert().describedAs(absent.problems.joinToString()).isTrue()
        DatasetExposure.exposed(published, absent).assert().isFalse()

        val invoices = "`analytics`.`billing__invoice__state`"
        val unmerged = published.copy(ddl = published.ddl.replace("$invoices FINAL)", "$invoices)"))
        unmerged.ddl.assert().isNotEqualTo(published.ddl)
        listOf(today, absent).forEach { DatasetExposure.exposed(unmerged, it).assert().isTrue() }
    }

    @Test
    fun `a version published with two ARRAY JOINs in a SELECT reads otherwise than its definition compiles to now`() {
        val today = compile(linkedSiblings(), version = 2) as DatasetCompilation.Compiled
        val former = today.artifact.copy(
            version = 1,
            ddl = today.artifact.ddl.substringBefore("\nFROM ") +
                "\nFROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv`" +
                "\nLEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`" +
                "\nLEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'adjustments') AS `adj`" +
                "\nWHERE ((JSONExtractString(`item`, 'id') = JSONExtractString(`adj`, 'itemId')))",
        )
        DatasetExposure.of(former, today).assert().containsExactly("Its view reads its sources otherwise now.")
    }

    @Test
    fun `an unnest whose projected name is a physical column is refused wherever a subquery projects it`() {
        fun problemsOf(definition: DatasetDefinition, column: String): String {
            val taken = creditSource(governed = true, extraCols = listOf(SourceColumn(column, "String")))
            return (
                compile(
                    definition,
                    sources + (CREDIT_ID to taken),
                ) as DatasetCompilation.Invalid
                ).problems.joinToString()
        }
        val batches = arrayOf(DatasetUnnest("batch", "cr.state.batches"), DatasetUnnest("bline", "batch.lines"))
        val credits = DatasetDefinition(
            sources = listOf(DatasetSource("cr", CREDIT_ID)),
            subject = "cr",
            unnests = batches.toList(),
            columns = listOf(DatasetColumn("id", from = "cr.aggregate_id")),
        )
        val siblingSources = joined(
            DatasetJoinKind.INNER,
            DatasetJoinKey("item.id", "cr.aggregate_id"),
            DatasetUnnest("item", "inv.state.items"),
            DatasetUnnest("cl", "cr.state.lines"),
            columns = emptyList(),
        )
        val siblingArrays = rolledUp(
            DatasetUnnest("cl", "cr.state.lines"),
            DatasetUnnest("batch", "cr.state.batches"),
            filters = listOf("cl.id = batch.id"),
        )
        fun refusal(alias: String) = "The unnest $alias of cr collides with physical column __unnest_$alias " +
            "on analytics.billing__credit__state; choose a different unnest alias."
        problemsOf(credits, "__unnest_bline").assert().contains(refusal("bline"))
        problemsOf(siblingSources, "__unnest_cl").assert().contains(refusal("cl"))
        problemsOf(siblingArrays, "__unnest_batch").assert().contains(refusal("batch"))

        // The only unnest of its SELECT is projected nowhere, so its name takes no column.
        val taken = creditSource(governed = true, extraCols = listOf(SourceColumn("__unnest_batch", "String")))
        val only = credits.copy(unnests = batches.take(1))
        compile(only, sources + (CREDIT_ID to taken)).assert().isInstanceOf(DatasetCompilation.Compiled::class.java)
    }

    @Test
    fun `outer unary, in, between, is-null, function call, and nested length expressions are extracted on LEFT JOIN`() {
        val definition = joined(
            DatasetJoinKind.LEFT,
            DatasetJoinKey("item.id", "cr.aggregate_id"),
            DatasetUnnest("item", "inv.state.items"),
            DatasetUnnest("batch", "cr.state.batches"),
            DatasetUnnest("cl", "cr.state.lines"),
            columns = listOf(
                DatasetColumn("neg_qty", expression = "-cl.qty"),
                DatasetColumn("batch_lines", expression = "length(batch.lines)"),
                DatasetColumn("lower_kind", expression = "lower(cl.kind)"),
                DatasetColumn("total_credits", from = "cr_tot.amount"),
            ),
        ).copy(
            rollups = listOf(
                DatasetRollup(
                    alias = "cr_tot",
                    sourceId = CREDIT_ID,
                    unnests = listOf(DatasetUnnest("rl", "cr_tot.state.lines")),
                    groupBy = listOf(DatasetRollupKey("tenant_id", "cr_tot.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("amount", DatasetRollupFunction.SUM, from = "rl.amount")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    "cr",
                    listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("item.id", "cr.aggregate_id"),
                    ),
                    DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.RESTRICT,
                ),
                DatasetJoin(
                    "cr_tot",
                    listOf(DatasetJoinKey("inv.tenant_id", "cr_tot.tenant_id")),
                    DatasetJoinKind.LEFT,
                ),
            ),
            filters = listOf(
                "cl.id = batch.id",
                "cl.kind in ('A', 'B')",
                "cl.qty between 1 and 10",
                "cl.kind is null or cl.kind != ''",
            ),
        )
        val sql = sqlOf(definition)
        sql.assert()
            .contains("JSONLength(`batch`, 'lines') AS `__unnest_v_")
            .contains("ifNull(`cr`.`__unnest_v_")
            .contains("toUInt64(0)) AS `batch_lines`")
            .contains("-(toInt256(`cr`.`__unnest_v_")
            .contains("lower(`cr`.`__unnest_v_")
            .contains(" IN ('A', 'B')")
            .contains(" BETWEEN 1 AND 10")
            .contains(" IS NULL")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `expanded join keys use VALUE extraction for integer pairs and TEXT extraction for mixed types`() {
        fun restrictedLeft(on: DatasetJoinKey, columns: List<DatasetColumn>): DatasetDefinition =
            joined(
                DatasetJoinKind.LEFT,
                on,
                DatasetUnnest("item", "inv.state.items"),
                DatasetUnnest("batch", "cr.state.batches"),
                DatasetUnnest("cl", "cr.state.lines"),
                columns = columns,
            ).let { def ->
                def.copy(
                    joins = def.joins.map { it.copy(accessMode = JoinAccessMode.RESTRICT) },
                    filters = listOf("cl.id = batch.id"),
                )
            }

        val intJoinSql = sqlOf(
            restrictedLeft(
                DatasetJoinKey("item.qty", "cl.qty"),
                columns = listOf(
                    DatasetColumn("sku", from = "item.sku"),
                    DatasetColumn("batch_id", from = "batch.id"),
                ),
            ),
        )
        intJoinSql.assert()
            .contains("JSONExtract(`cl`, 'qty', 'Nullable(Int64)') AS `__unnest_v_")
            .doesNotContain("nullIf(`cr`.`__unnest_v_")
        maxArrayJoinsPerSelect(intJoinSql).assert().describedAs(intJoinSql).isEqualTo(1)

        val mixedJoinSql = sqlOf(
            restrictedLeft(
                DatasetJoinKey("item.sku", "cl.qty"),
                columns = listOf(
                    DatasetColumn("sku", from = "item.sku"),
                    DatasetColumn("qty_num", from = "cl.qty"),
                ),
            ),
        )
        mixedJoinSql.assert()
            .contains("JSONExtract(`cl`, 'qty', 'Nullable(Int64)') AS `__unnest_v_")
            .contains("JSONExtractString(`cl`, 'qty') AS `__unnest_v_")
            .contains("nullIf(`cr`.`__unnest_v_")
        maxArrayJoinsPerSelect(mixedJoinSql).assert().describedAs(mixedJoinSql).isEqualTo(1)
    }

    @Test
    fun `planExtractions returns an empty plan for empty steps and keeps native JSON columns raw`() {
        val boundSource = BoundSource("inv", INVOICE_ID, invoiceSource())
        val scope = RelationScope.of(
            invoices(columns = emptyList()),
            mapOf("inv" to boundSource),
            emptyMap(),
            emptyMap(),
        )
        val plans = DatasetUnnestPlan.planExtractions(
            sources = mapOf("inv" to boundSource),
            expansions = mapOf("inv" to emptyList()),
            scope = scope,
            expressions = emptyList(),
            joinKeys = emptyList(),
            ownUnnests = emptyList(),
        )
        plans.getValue("inv").assert().isEqualTo(SourceExpansionPlan())

        val jsonInvoice = typedSource(
            table = "billing__invoice__state",
            aggregate = "invoice",
            declaredPaths = DatasetTypedJsonTest.INVOICE_DECLARED_PATHS + "meta.tag",
            pathTypes = DatasetTypedJsonTest.INVOICE_PATH_TYPES,
            extraCols = listOf(SourceColumn("meta", "JSON")),
        )
        val jsonDef = invoices(
            DatasetUnnest("item", "inv.state.items"),
            DatasetUnnest("adj", "inv.state.adjustments"),
            columns = listOf(
                DatasetColumn("sku", from = "item.sku"),
                DatasetColumn("delta", from = "adj.delta"),
                DatasetColumn("meta_tag", from = "inv.meta.tag"),
            ),
        ).copy(filters = listOf("item.id = adj.itemId"))
        val compiled = compile(jsonDef, sources + (INVOICE_ID to jsonInvoice)) as DatasetCompilation.Compiled
        compiled.artifact.select.assert()
            .contains("`inv`.`meta` AS `meta`")
            .contains("`inv`.`meta`.`tag` AS `meta_tag`")
        maxArrayJoinsPerSelect(compiled.artifact.select).assert().isEqualTo(1)
    }
}
