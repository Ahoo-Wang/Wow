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

    private fun sqlOf(definition: DatasetDefinition): String =
        (compile(definition) as DatasetCompilation.Compiled).artifact.select

    private fun invoices(vararg unnests: DatasetUnnest, columns: List<DatasetColumn>) = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID)),
        subject = "inv",
        unnests = unnests.toList(),
        columns = listOf(DatasetColumn("id", from = "inv.aggregate_id")) + columns,
        identity = "id",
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
                    "`inv`.`__unnest_item` AS `__unnest_item`, `adj` AS `__unnest_adj` " +
                    "FROM (SELECT `inv`.`tenant_id` AS `tenant_id`, `inv`.`aggregate_id` AS `aggregate_id`, " +
                    "`inv`.`state` AS `state`, `item` AS `__unnest_item` " +
                    "FROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv` " +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`) AS `inv` " +
                    "LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'adjustments') AS `adj`) AS `inv`\n" +
                    "WHERE ((JSONExtractString(`inv`.`__unnest_item`, 'id') = JSONExtractString(`inv`.`__unnest_adj`, 'itemId')))",
            )
            .contains("    JSONExtractString(`inv`.`__unnest_item`, 'sku') AS `sku`")
            .contains("    toDecimal256OrNull(JSONExtractString(`inv`.`__unnest_adj`, 'delta'), 38) AS `delta`")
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
            "sum(toDecimal256OrNull(JSONExtractString(`cr`.`__unnest_cl`, 'amount'), 38)) AS `amount`, " +
                "CAST(groupUniqArray(tuple(`cr`.`access`, `cr`.`access_region`)), " +
                "'Array(Tuple(`access` String, `access_region` String))') AS `__access_cr__records` " +
                "FROM (SELECT `cr`.`tenant_id` AS `tenant_id`, $kept, `cr`.`__unnest_cl` AS `__unnest_cl`, `batch` AS `__unnest_batch` " +
                "FROM (SELECT `cr`.`tenant_id` AS `tenant_id`, `cr`.`state` AS `state`, $kept, `cl` AS `__unnest_cl` " +
                "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl`) AS `cr` " +
                "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'batches') AS `batch`) AS `cr` " +
                "WHERE ((JSONExtractString(`cr`.`__unnest_cl`, 'id') = JSONExtractString(`cr`.`__unnest_batch`, 'id'))) " +
                "GROUP BY `cr`.`tenant_id`, JSONExtractString(`cr`.`__unnest_cl`, 'originalItemId')) AS `cr` ON ",
        )
        sql.assert().doesNotContain("LEFT ARRAY JOIN")
        maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
    }

    @Test
    fun `an unnest of a joined source beside one of the subject is expanded before the join and keeps empty arrays`() {
        val right = "(SELECT `cr`.`tenant_id` AS `tenant_id`, `cr`.`aggregate_id` AS `aggregate_id`, " +
            "`cr`.`access` AS `access`, `cr`.`access_region` AS `access_region`, `cl` AS `__unnest_cl` " +
            "FROM (SELECT `tenant_id`, `aggregate_id`, `state`, `access`, `access_region` " +
            "FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
            "LEFT ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl`) AS `cr` " +
            "ON `inv`.`tenant_id` = `cr`.`tenant_id` AND nullIf(JSONExtractString(`item`, 'id'), '') = `cr`.`aggregate_id`"
        val element = mapOf(
            DatasetJoinKind.INNER to "`cr`.`__unnest_cl`",
            DatasetJoinKind.LEFT to "ifNull(`cr`.`__unnest_cl`, '')",
        )
        element.forEach { (kind, read) ->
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
                .contains(
                    "\nLEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`\nGLOBAL $kind JOIN $right"
                )
                .contains("    JSONExtractString(`item`, 'sku') AS `sku`")
                .contains("    JSONExtractString($read, 'id') AS `line_id`")
            maxArrayJoinsPerSelect(sql).assert().describedAs(sql).isEqualTo(1)
        }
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
            .contains("    JSONExtractString(`bline`, 'id') AS `line_id`")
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
                JSONExtractString(`item`, 'sku') AS `sku`
            FROM (SELECT `tenant_id`, `aggregate_id`, `state` FROM `analytics`.`billing__invoice__state` FINAL) AS `inv`
            LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `item`
            """.trimIndent(),
        )
        sqlOf(rolledUp(DatasetUnnest("cl", "cr.state.lines"))).assert().contains(
            "FROM (SELECT `tenant_id`, `state`, `access`, `access_region` FROM `analytics`.`billing__credit__state` FINAL) AS `cr` " +
                "ARRAY JOIN JSONExtractArrayRaw(`cr`.`state`, 'lines') AS `cl` " +
                "GROUP BY `cr`.`tenant_id`, JSONExtractString(`cl`, 'originalItemId')) AS `cr` ON ",
        )
    }

    @Test
    fun `a view with nested subqueries is held to what its sources ask today as any other`() {
        val definition = rolledUp(DatasetUnnest("cl", "cr.state.lines")).let {
            val siblings = linkedSiblings()
            it.copy(
                unnests = siblings.unnests,
                filters = siblings.filters,
                columns = it.columns + siblings.columns.drop(1)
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
}
