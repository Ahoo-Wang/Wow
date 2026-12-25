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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * ClickHouse reads a compiled expression with the operands its definition gives each operator, whatever binds tighter
 * in ClickHouse: `o.paid != (o.paid_at is not null)` asks of `paid_at` alone whether it is null (#10596).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetOperatorsTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    init {
        execute("DROP DATABASE IF EXISTS $DATABASE")
        execute("CREATE DATABASE $DATABASE")
        execute(
            "CREATE TABLE $DATABASE.payments (tenant String, id String, a Int64, n Nullable(Int64), s String) " +
                "ENGINE = MergeTree ORDER BY (tenant, id)",
        )
        execute(
            "INSERT INTO $DATABASE.payments VALUES ('t', 'paid', 1, 5, 'x'), ('t', 'unpaid', 0, NULL, 'x'), " +
                "('t', 'flag only', 1, NULL, 'x'), ('t', 'time only', 0, 5, 'x')",
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    /** The payments with [expressions] as the columns `c0`, `c1`, …, under [filters]. */
    private fun compiled(expressions: List<String>, filters: List<String> = emptyList()): DatasetArtifact {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", PAYMENTS_ID)),
            subject = "o",
            columns = listOf(DatasetColumn("payment_id", from = "o.id")) +
                expressions.mapIndexed { index, expression -> DatasetColumn("c$index", expression = expression) },
            filters = filters,
        )
        val compiled = DatasetCompiler.compile(definition, mapOf(PAYMENTS_ID to PAYMENTS), "shop", "operators", 1)
        check(compiled is DatasetCompilation.Compiled) { "$compiled" }
        return compiled.artifact
    }

    /** The tree ClickHouse parses each column `c0`, `c1`, … of [select] into, in their order. */
    private fun trees(select: String): List<String> {
        val columns = client.queryAll("EXPLAIN AST $select").map { it.getString("explain") }
            .dropWhile { !it.startsWith("   ExpressionList") }.drop(1).takeWhile { it.startsWith("    ") }
        val trees = mutableListOf<StringBuilder>()
        columns.forEach { line ->
            if (line.startsWith("     ")) trees.last().append('\n').append(line) else trees += StringBuilder(line)
        }
        return trees.map { "$it" }.filter { COLUMN.containsMatchIn(it.lineSequence().first()) }
    }

    @Test
    fun `every operator keeps the operands its definition gives it, whichever form each has`() {
        val pairs = OPERATORS.flatMap { operator -> OPERANDS.map { operator.of(it) } }
        val misread = pairs.chunked(CHUNK).flatMap { chunk ->
            val read = trees(compiled(chunk.map { it.text }).select)
            val meant = trees("SELECT " + chunk.mapIndexed { index, pair -> "${pair.calls} AS c$index" }.joinToString())
            read.assert().hasSameSizeAs(chunk)
            meant.assert().hasSameSizeAs(chunk)
            chunk.filterIndexed { index, _ -> read[index] != meant[index] }.map { it.text }
        }
        misread.assert().isEmpty()
    }

    @Test
    fun `a filter that compares a flag with is not null finds the rows where the two disagree`() {
        val select = compiled(listOf("(o.a in (1)) + 10"), listOf("o.a != (o.n is not null)")).select
        client.queryAll("SELECT payment_id, c0 FROM ($select) ORDER BY payment_id")
            .map { it.getString("payment_id") to it.getInteger("c0") }
            .assert().containsExactly("flag only" to 11, "time only" to 10)
    }

    /**
     * An expression as a definition writes it, and as calls alone, which leave ClickHouse no operator to bind: `in` is
     * quoted, or it would be one.
     */
    private class Form(val text: String, val calls: String, val canBeNull: Boolean = true)

    /** An operator round an operand, `%s` in both. */
    private class Operator(val text: String, val calls: String, val keepsNull: Boolean = false) {
        fun of(operand: Form): Form {
            val called = calls.replace("%s", operand.calls)
            val kept = if (keepsNull && operand.canBeNull) "ifNull($called, 1)" else called
            return Form(text.replace("%s", "(${operand.text})"), kept)
        }
    }

    private companion object {
        const val DATABASE = "wow_dataset_operators"
        const val CHUNK = 200
        val COLUMN = Regex("\\(alias c\\d+\\)")

        val OPERANDS = listOf(
            Form("o.a", "o.a", canBeNull = false),
            Form("-o.a", "negate(o.a)", canBeNull = false),
            Form("-1", "negate(1)", canBeNull = false),
            Form("o.a + 1", "plus(o.a, 1)"),
            Form("o.a - 1", "minus(o.a, 1)"),
            Form("o.a * 2", "multiply(o.a, 2)"),
            Form("o.a / 2", "divide(o.a, 2)"),
            Form("o.a % 2", "modulo(o.a, 2)"),
            Form("o.a = 1", "equals(o.a, 1)"),
            Form("o.a != 1", "notEquals(o.a, 1)"),
            Form("o.n != 1", "or(notEquals(o.n, 1), isNull(o.n))"),
            Form("o.a < 1", "less(o.a, 1)"),
            Form("o.a >= 1", "greaterOrEquals(o.a, 1)"),
            Form("o.n is null", "isNull(o.n)", canBeNull = false),
            Form("o.n is not null", "isNotNull(o.n)", canBeNull = false),
            Form("o.n = null", "isNull(o.n)"),
            Form("null != o.n", "isNotNull(o.n)"),
            Form("o.a in (1)", "`in`(o.a, (1))"),
            Form("o.a in (1, 2)", "`in`(o.a, (1, 2))"),
            Form("o.a not in (1, 2)", "notIn(o.a, (1, 2))"),
            Form("o.n not in (1, 2)", "or(notIn(o.n, (1, 2)), isNull(o.n))"),
            Form("o.a + 1 not in (1, 2)", "ifNull(notIn(plus(o.a, 1), (1, 2)), 1)"),
            Form("o.a between 1 and 2", "and(greaterOrEquals(o.a, 1), lessOrEquals(o.a, 2))"),
            Form("not o.a = 1", "not(ifNull(equals(o.a, 1), 0))", canBeNull = false),
            Form("o.a = 1 and o.n is null", "and(equals(o.a, 1), isNull(o.n))"),
            Form("o.n is null or o.a in (1)", "or(isNull(o.n), `in`(o.a, (1)))"),
            Form("(o.n is null) is not null", "isNotNull(isNull(o.n))", canBeNull = false),
            Form("contains(o.s, 'x')", "greater(position(o.s, 'x'), 0)"),
            Form("startsWith(o.s, 'x')", "startsWith(o.s, 'x')"),
            Form("endsWithIgnoreCase(o.s, '1')", "match(o.s, '1$')"),
            Form("if(o.a = 1, 2, 3)", "if(equals(o.a, 1), 2, 3)"),
        )

        val OPERATORS = listOf(
            Operator("%s", "%s"),
            Operator("-%s", "negate(%s)"),
            Operator("not %s", "not(ifNull(%s, 0))"),
            Operator("%s is null", "isNull(%s)"),
            Operator("%s is not null", "isNotNull(%s)"),
            Operator("%s = null", "isNull(%s)"),
            Operator("null != %s", "isNotNull(%s)"),
            Operator("%s in (1, 2)", "`in`(%s, (1, 2))"),
            Operator("o.a in (%s)", "`in`(o.a, %s)"),
            Operator("o.a in (3, %s)", "`in`(o.a, (3, %s))"),
            Operator("%s not in (1, 2)", "notIn(%s, (1, 2))", keepsNull = true),
            Operator("o.a not in (%s, 3)", "notIn(o.a, (%s, 3))"),
            Operator("%s between 1 and 2", "and(greaterOrEquals(%s, 1), lessOrEquals(%s, 2))"),
            Operator("o.a between %s and 2", "and(greaterOrEquals(o.a, %s), lessOrEquals(o.a, 2))"),
            Operator("o.a between 1 and %s", "and(greaterOrEquals(o.a, 1), lessOrEquals(o.a, %s))"),
            // Not the first operand of contains or position, which is a text: ClickHouse takes `position(x IN` for the
            // start of its `position(needle IN haystack)`, and refuses a comma after it.
            Operator("contains(o.s, %s)", "greater(position(o.s, %s), 0)"),
            Operator("startsWith(%s, 'x')", "startsWith(%s, 'x')"),
            Operator("endsWith(o.s, %s)", "endsWith(o.s, %s)"),
            Operator("containsIgnoreCase(%s, '1')", "match(%s, '1')"),
            Operator("if(%s, 1, 2)", "if(%s, 1, 2)"),
            Operator("if(o.a = 1, %s, %s)", "if(equals(o.a, 1), %s, %s)"),
            Operator("multiIf(%s, 1, %s, 2, %s)", "multiIf(%s, 1, %s, 2, %s)"),
            Operator("coalesce(%s, 1)", "coalesce(%s, 1)"),
            Operator("trim(%s)", "trim(%s)"),
            Operator("substring(%s, 1, 2)", "substring(%s, 1, 2)"),
            Operator("dateDiff('day', %s, %s)", "dateDiff('day', %s, %s)"),
        ) + mapOf(
            "=" to "equals", "<" to "less", "<=" to "lessOrEquals", ">" to "greater", ">=" to "greaterOrEquals",
            "!=" to "notEquals", "+" to "plus", "-" to "minus", "*" to "multiply", "/" to "divide", "%" to "modulo",
            "and" to "and", "or" to "or",
        ).flatMap { (operator, function) ->
            listOf(
                Operator("%s $operator o.a", "$function(%s, o.a)", keepsNull = operator == "!="),
                Operator("o.a $operator %s", "$function(o.a, %s)", keepsNull = operator == "!="),
            )
        }

        val PAYMENTS_ID = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "payments")
        val PAYMENTS: SourceState = SourceState().apply {
            val columns = listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("id", "String"),
                SourceColumn("a", "Int64"),
                SourceColumn("n", "Nullable(Int64)"),
                SourceColumn("s", "String"),
            )
            onSourcing(
                SourceDrafted(
                    "warehouse",
                    "clickhouse",
                    DATABASE,
                    "payments",
                    "u",
                    "MergeTree",
                    columns,
                    TableReadMode.DIRECT
                ),
            )
            onSourcing(SourceRevised("tenant", tenantless = false))
            onSourcing(SourceSensitivityReviewed(columns.map { FieldSensitivity(it.name) }))
            onSourcing(SourceReviewed)
        }
    }
}
