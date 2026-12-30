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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import org.junit.jupiter.api.Test

/**
 * Compilation of `in` / `not in` over `Dynamic`, native `JSON` (typed and untyped paths), and
 * `Dynamic`-propagating expressions (#10597).
 */
class DatasetDynamicInCompilerTest {
    private val events = DatasetFixtures.analyst(
        "events",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("a", "Int64"),
            SourceColumn("status", "String"),
            SourceColumn("note", "Nullable(String)"),
            SourceColumn("any", "Dynamic"),
            SourceColumn("bounded", "Dynamic(max_types=16)"),
            SourceColumn("saf_any", "SimpleAggregateFunction(anyLast, Dynamic)"),
            SourceColumn("saf_doc", "SimpleAggregateFunction(anyLast, JSON)"),
            SourceColumn("either", "Variant(Int64, String)"),
            SourceColumn("doc", "JSON"),
            SourceColumn(
                "typed_doc",
                "JSON(max_dynamic_paths=100, city Nullable(String), code String, " +
                    "`nested.x` Int64, amount Nullable(Decimal(18, 2)), raw Dynamic, SKIP `a.b`, SKIP REGEXP '^tmp')",
            ),
            SourceColumn(
                "nullable_typed_doc",
                "Nullable(JSON(code String, city Nullable(String), sub JSON))",
            ),
        ),
        tenant = "tenant",
    )

    private fun compileFilter(filter: String, rollupFilters: List<String> = emptyList()): String {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("e", "events")),
            subject = "e",
            rollups = listOf(
                DatasetRollup(
                    alias = "r",
                    sourceId = "events",
                    groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                    metrics = listOf(DatasetRollupMetric("rows", DatasetRollupFunction.COUNT)),
                    filters = rollupFilters,
                ),
            ),
            joins = listOf(DatasetJoin("r", on = listOf(DatasetJoinKey("e.tenant", "r.tenant")))),
            columns = listOf(DatasetColumn("status", from = "e.status")),
            filters = listOf(filter),
        )
        val bound = (DatasetBinder.bind(definition, mapOf("events" to events)) as DatasetBinder.Result.Bound).dataset
        return DatasetCompiler.compile(bound, "shop", "events", 1).ddl
    }

    private fun arrayExistsSql(operandSql: String, vararg valuesSql: String, param: String = "__wow_in"): String {
        val checks = valuesSql.map { "ifNull(($param = $it), 0)" }
        val predicate = if (checks.size == 1) checks.single() else "(${checks.joinToString(" OR ")})"
        return "arrayExists($param -> $predicate, [$operandSql])"
    }

    @Test
    fun `in and not in over untyped JSON paths, whole JSON, and Dynamic columns should compile via arrayExists`() {
        val cases = listOf(
            "e.doc.city in ('Paris')" to arrayExistsSql("`e`.`doc`.`city`", "'Paris'"),
            "e.doc.city in ('Paris', 'Lyon', 'Rome')" to
                arrayExistsSql("`e`.`doc`.`city`", "'Paris'", "'Lyon'", "'Rome'"),
            "e.doc.city not in ('Paris')" to "(NOT ${arrayExistsSql("`e`.`doc`.`city`", "'Paris'")})",
            "e.doc.city not in ('Paris', 'Lyon', 'Rome')" to
                "(NOT ${arrayExistsSql("`e`.`doc`.`city`", "'Paris'", "'Lyon'", "'Rome'")})",
            "e.doc.address.city not in ('Paris', 'Lyon', 'Rome')" to
                "(NOT ${arrayExistsSql("`e`.`doc`.`address`.`city`", "'Paris'", "'Lyon'", "'Rome'")})",
            "e.typed_doc.extra in ('vip', 'pro', 'std')" to
                arrayExistsSql("`e`.`typed_doc`.`extra`", "'vip'", "'pro'", "'std'"),
            "e.typed_doc.raw in ('a', 'b', 'c')" to
                arrayExistsSql("`e`.`typed_doc`.`raw`", "'a'", "'b'", "'c'"),
            "e.typed_doc.a.b in ('x')" to arrayExistsSql("`e`.`typed_doc`.`a`.`b`", "'x'"),
            "e.doc in ('{}')" to arrayExistsSql("`e`.`doc`", "'{}'"),
            "e.saf_doc in ('{}')" to arrayExistsSql("`e`.`saf_doc`", "'{}'"),
            "e.any in ('Paris', 'Lyon', 'Rome')" to arrayExistsSql("`e`.`any`", "'Paris'", "'Lyon'", "'Rome'"),
            "e.any not in ('Paris')" to "(NOT ${arrayExistsSql("`e`.`any`", "'Paris'")})",
            "e.bounded not in ('Paris', 'Lyon', 'Rome')" to
                "(NOT ${arrayExistsSql("`e`.`bounded`", "'Paris'", "'Lyon'", "'Rome'")})",
            "e.saf_any in ('Paris')" to arrayExistsSql("`e`.`saf_any`", "'Paris'"),
        )
        cases.forEach { (filter, expected) ->
            compileFilter(filter).assert().describedAs(filter).endsWith("WHERE ($expected)")
        }
        compileFilter("e.a > 0", rollupFilters = listOf("r.doc.city not in ('Paris', 'Lyon', 'Rome')")).assert()
            .contains("WHERE ((NOT ${arrayExistsSql("`r`.`doc`.`city`", "'Paris'", "'Lyon'", "'Rome'")}))")
    }

    @Test
    fun `typed paths inside JSON columns should keep native IN and NOT IN`() {
        val cases = listOf(
            "e.typed_doc.city in ('Paris', 'Lyon', 'Rome')" to
                "`e`.`typed_doc`.`city` IN ('Paris', 'Lyon', 'Rome')",
            "e.typed_doc.city not in ('Paris', 'Lyon', 'Rome')" to
                "(`e`.`typed_doc`.`city` NOT IN ('Paris', 'Lyon', 'Rome') OR isNull(`e`.`typed_doc`.`city`))",
            "e.typed_doc.code not in ('FR', 'DE', 'IT')" to
                "`e`.`typed_doc`.`code` NOT IN ('FR', 'DE', 'IT')",
            "e.typed_doc.nested.x in (1, 2, 3)" to "`e`.`typed_doc`.`nested`.`x` IN (1, 2, 3)",
            "e.typed_doc.amount in (1, 2, 3)" to "`e`.`typed_doc`.`amount` IN (1, 2, 3)",
            // Outer Nullable(JSON(...)) propagates nullability to declared non-nullable sub-paths.
            "e.nullable_typed_doc.code not in ('FR', 'DE', 'IT')" to
                "(`e`.`nullable_typed_doc`.`code` NOT IN ('FR', 'DE', 'IT') OR isNull(`e`.`nullable_typed_doc`.`code`))",
            "e.nullable_typed_doc.code != 'FR'" to
                "((`e`.`nullable_typed_doc`.`code` != 'FR') OR isNull(`e`.`nullable_typed_doc`.`code`))",
            "e.nullable_typed_doc.city not in ('Paris')" to
                "(`e`.`nullable_typed_doc`.`city` NOT IN ('Paris') OR isNull(`e`.`nullable_typed_doc`.`city`))",
            "e.nullable_typed_doc.sub in ('{}')" to arrayExistsSql("`e`.`nullable_typed_doc`.`sub`", "'{}'"),
        )
        cases.forEach { (filter, expected) ->
            compileFilter(filter).assert().describedAs(filter).endsWith("WHERE ($expected)")
        }
        DatasetValueTypes.jsonPathType("JSON", listOf("city")).assert().isNull()
        DatasetValueTypes.jsonPathType(
            "SimpleAggregateFunction(anyLast, Nullable(JSON(code String)))",
            listOf("code"),
        ).assert().isEqualTo("Nullable(String)")
        DatasetValueTypes.jsonPathType("JSON(max_dynamic_paths = 100, `my city` Nullable(String))", listOf("my city"))
            .assert().isEqualTo("Nullable(String)")
        DatasetValueTypes.jsonPathType("JSON(max_dynamic_paths = 100)", listOf("max_dynamic_paths")).assert().isNull()
        DatasetValueTypes.jsonPathType("JSON(unclosed", listOf("unclosed")).assert().isNull()
        DatasetValueTypes.jsonPathType("JSON(`unclosed)", listOf("unclosed")).assert().isNull()
        DatasetValueTypes.jsonPathType("JSON(`onlyname`)", listOf("onlyname")).assert().isNull()
    }

    @Test
    fun `in and not in over Dynamic-propagating expressions should compile via arrayExists`() {
        val cases = listOf(
            "if(e.a > 0, e.doc.city, 'x') not in ('Paris', 'Lyon', 'x')" to
                "(NOT ${arrayExistsSql("if((`e`.`a` > 0), `e`.`doc`.`city`, 'x')", "'Paris'", "'Lyon'", "'x'")})",
            "multiIf(e.a = 1, e.any, 'x') in ('Paris')" to
                arrayExistsSql("multiIf((`e`.`a` = 1), `e`.`any`, 'x')", "'Paris'"),
            "coalesce(e.doc.city, 'x') in ('Paris', 'x')" to
                arrayExistsSql("coalesce(`e`.`doc`.`city`, 'x')", "'Paris'", "'x'"),
            "coalesce(e.note, e.any) in ('Paris')" to
                arrayExistsSql("coalesce(`e`.`note`, `e`.`any`)", "'Paris'"),
            "ifNull(e.any, 'x') not in ('Paris')" to
                "(NOT ${arrayExistsSql("ifNull(`e`.`any`, 'x')", "'Paris'")})",
            "greatest(e.any, 'a') in ('Paris')" to arrayExistsSql("greatest(`e`.`any`, 'a')", "'Paris'"),
            "trim(e.doc.city) not in ('Paris')" to "(NOT ${arrayExistsSql("trim(`e`.`doc`.`city`)", "'Paris'")})",
            "e.any + 1 in (11, 21, 31)" to arrayExistsSql("(`e`.`any` + 1)", "11", "21", "31"),
            "1 + e.any not in (11)" to "(NOT ${arrayExistsSql("(1 + `e`.`any`)", "11")})",
            "-e.any in (-10)" to arrayExistsSql("-(`e`.`any`)", "-(10)"),
            "abs(e.any) in (10)" to arrayExistsSql("abs(`e`.`any`)", "10"),
            "addDays(e.any, 1) in ('2025-01-02')" to arrayExistsSql("addDays(`e`.`any`, 1)", "'2025-01-02'"),
        )
        cases.forEach { (filter, expected) ->
            compileFilter(filter).assert().describedAs(filter).endsWith("WHERE ($expected)")
        }
    }

    @Test
    fun `concrete-type expressions over Dynamic should keep native IN and arrayExists should need no extra parens`() {
        val cases = listOf(
            "lower(e.doc.city) not in ('paris')" to "ifNull(lower(`e`.`doc`.`city`) NOT IN ('paris'), 1)",
            "toString(e.any) in ('Paris', 'Lyon')" to "toString(`e`.`any`) IN ('Paris', 'Lyon')",
            "if(e.doc.city = 'Paris', 'a', 'b') in ('a')" to "if((`e`.`doc`.`city` = 'Paris'), 'a', 'b') IN ('a')",
            "nullIf(e.status, e.any) not in ('a')" to "ifNull(nullIf(`e`.`status`, `e`.`any`) NOT IN ('a'), 1)",
            "coalesce(e.status, e.any) in ('a', 'b', 'c')" to "coalesce(`e`.`status`, `e`.`any`) IN ('a', 'b', 'c')",
            "coalesce('x', e.any) in ('x')" to "coalesce('x', `e`.`any`) IN ('x')",
            "ifNull(e.status, e.any) in ('a')" to "ifNull(`e`.`status`, `e`.`any`) IN ('a')",
            "coalesce(e.note, e.note) in ('x')" to "coalesce(`e`.`note`, `e`.`note`) IN ('x')",
            "e.either not in ('x')" to "(`e`.`either` NOT IN ('x') OR isNull(`e`.`either`))",
            "(e.doc.city in ('Paris')) in (1)" to "${arrayExistsSql("`e`.`doc`.`city`", "'Paris'")} IN (1)",
            "(e.a between 1 and 2) in (1)" to "(`e`.`a` BETWEEN 1 AND 2) IN (1)",
            "(e.doc.city is null) in (1)" to "`e`.`doc`.`city` IS NULL IN (1)",
            "(not (e.doc.city = 'Paris')) in (1)" to "(NOT ifNull((`e`.`doc`.`city` = 'Paris'), 0)) IN (1)",
            "-e.a in (-1)" to "-(toInt256(`e`.`a`)) IN (-(1))",
            "e.a + 1 in (2)" to "(toInt256(`e`.`a`) + toInt256(1)) IN (2)",
            "1 in (1, 2)" to "1 IN (1, 2)",
            "1 + (e.doc.city in ('Paris')) = 2" to "((1 + ${arrayExistsSql("`e`.`doc`.`city`", "'Paris'")}) = 2)",
            "e.a = (e.doc.city not in ('Paris', 'Lyon'))" to
                "(`e`.`a` = (NOT ${arrayExistsSql("`e`.`doc`.`city`", "'Paris'", "'Lyon'")}))",
            "e.doc.city in (e.note is null)" to arrayExistsSql("`e`.`doc`.`city`", "(`e`.`note` IS NULL)"),
        )
        cases.forEach { (filter, expected) ->
            compileFilter(filter).assert().describedAs(filter).endsWith("WHERE ($expected)")
        }
    }

    @Test
    fun `operand should be emitted once even with many values and nested in expressions should use unique lambda params`() {
        val fiveValues = compileFilter("coalesce(e.doc.city, 'x') not in ('a', 'b', 'c', 'd', 'e')")
        Regex("coalesce\\(`e`\\.`doc`\\.`city`, 'x'\\)").findAll(fiveValues).count().assert().isEqualTo(1)

        val nestedOperand = compileFilter(
            "if(e.any in ('Paris', 'Lyon', 'Rome'), e.doc.city, 'Other') in ('Paris', 'Lyon', 'Rome', 'Other')",
        )
        val inner = arrayExistsSql("`e`.`any`", "'Paris'", "'Lyon'", "'Rome'", param = "__wow_in_1")
        val outer = arrayExistsSql(
            "if($inner, `e`.`doc`.`city`, 'Other')",
            "'Paris'",
            "'Lyon'",
            "'Rome'",
            "'Other'",
            param = "__wow_in",
        )
        nestedOperand.assert().endsWith("WHERE ($outer)")
        Regex("`e`\\.`any`").findAll(nestedOperand).count().assert().isEqualTo(1)
        Regex("`e`\\.`doc`\\.`city`").findAll(nestedOperand).count().assert().isEqualTo(1)

        val nestedRhs = compileFilter("e.doc.city in (e.any in ('Paris', 'Lyon', 'Rome'), 1, 2)")
        val expectedRhs = arrayExistsSql("`e`.`doc`.`city`", inner, "1", "2", param = "__wow_in")
        nestedRhs.assert().endsWith("WHERE ($expectedRhs)")

        val siblings = compileFilter("e.doc.city in ('a', 'b', 'c') and e.any not in ('x', 'y', 'z')")
        val expectedSiblings =
            "(${arrayExistsSql("`e`.`doc`.`city`", "'a'", "'b'", "'c'")} AND " +
                "(NOT ${arrayExistsSql("`e`.`any`", "'x'", "'y'", "'z'")}))"
        siblings.assert().endsWith("WHERE ($expectedSiblings)")
    }
}
