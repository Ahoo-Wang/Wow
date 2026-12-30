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

package me.ahoo.wow.postgres.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.postgres.query.PostgresFilterCompiler.Companion.holdsNul
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

class PostgresSqlPredicatesTest {
    private val field = QueryField("name")

    @Test
    fun `norSql, expressionFilterSql and epochMillisSql format shared SQL`() {
        val params = SqlParameters()
        norSql(listOf(EqualFilter(field, "a"), EqualFilter(field, "b"))) { "x" }
            .assert().isEqualTo("NOT coalesce((x OR x), false)")
        expressionFilterSql("a", ComparisonOperator.GTE, 2.5, params)
            .assert().isEqualTo("(a >= ?::float8)")
        epochMillisSql("ts", TimeUnit.MILLISECONDS).assert().isEqualTo("ts")
        epochMillisSql("ts", TimeUnit.SECONDS).assert().isEqualTo("(ts * 1000::bigint)")
        epochMillisSql("ts", TimeUnit.MICROSECONDS).assert().isEqualTo("floor(ts / 1000.0)")
    }

    @Test
    fun `compileComputedExpression covers all arithmetic operators and DateDiff`() {
        val params = SqlParameters()
        val f1 = AggregationExpression.Field(QueryField("a"))
        val f2 = AggregationExpression.Constant(2.0)
        val expr = AggregationExpression.Binary(
            AggregationExpressionOperator.DIVIDE,
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Binary(AggregationExpressionOperator.ADD, f1, f2),
                AggregationExpression.Binary(AggregationExpressionOperator.SUBTRACT, f1, f2),
            ),
            AggregationExpression.DateDiff(QueryField("start"), QueryField("end"), DateDiffUnit.SECOND),
        )
        val sql = compileComputedExpression(
            parameters = params,
            expression = expr,
            fieldAsFloat8 = { "${it.path}::float8" },
            epochMillis = { "${it.path}_ms" },
        )
        sql.assert().isEqualTo(
            "(((a::float8 + ?::float8) * (a::float8 - ?::float8)) / " +
                "NULLIF((((end_ms - start_ms))::float8 / 1000), 0))",
        )
    }

    @Test
    fun `literalMatchSql handles case-sensitive, case-insensitive and max pattern bytes`() {
        val params = SqlParameters()
        literalMatchSql("col", field, "a%_\\", StringComparison.CASE_SENSITIVE, true, true, params)
            .assert().isEqualTo("col LIKE ? ESCAPE '\\'")
        literalMatchSql("col", field, "ab", StringComparison.CASE_INSENSITIVE, false, false, params)
            .assert().isEqualTo("col ~ ?")
        val huge = "a".repeat(PostgresFilterCompiler.MAX_PATTERN_BYTES)
        assertThrows<QuerySchemaValidationException> {
            literalMatchSql("col", field, huge, StringComparison.CASE_INSENSITIVE, true, true, params)
        }
    }

    @Test
    fun `compileNulPredicate resolves all NUL filter branches`() {
        fun run(filter: FieldPredicate): String? = compileNulPredicate(
            filter = filter,
            toOperand = { it as? String },
            hasNul = { it?.holdsNul() == true },
            nulTextPrefix = { it?.takeIf { s -> s.holdsNul() }?.substringBefore(POSTGRES_NUL) },
            compileIn = { held -> "IN(${held.joinToString(",")})" },
            compileRange = { op, value -> "col $op '$value'" },
            compilePrefixRange = { op, prefix -> "col $op '$prefix'" },
        )

        run(EqualFilter(field, "a\u0000b")).assert().isEqualTo("FALSE")
        run(NotEqualFilter(field, "a\u0000b")).assert().isEqualTo("TRUE")
        run(InFilter(field, listOf("a\u0000b"))).assert().isEqualTo("FALSE")
        run(InFilter(field, listOf("ok", "a\u0000b"))).assert().isEqualTo("IN(ok)")
        run(NotInFilter(field, listOf("a\u0000b"))).assert().isEqualTo("TRUE")
        run(NotInFilter(field, listOf("ok", "a\u0000b"))).assert().isEqualTo("(IN(ok)) IS NOT TRUE")
        run(ContainsAllFilter(field, listOf("a\u0000b"))).assert().isEqualTo("FALSE")
        run(GreaterThanFilter(field, "a\u0000b")).assert().isEqualTo("col > 'a'")
        run(GreaterThanOrEqualFilter(field, "a\u0000b")).assert().isEqualTo("col > 'a'")
        run(LessThanFilter(field, "a\u0000b")).assert().isEqualTo("col <= 'a'")
        run(LessThanOrEqualFilter(field, "a\u0000b")).assert().isEqualTo("col <= 'a'")
        run(BetweenFilter(field, "a\u0000b", "z")).assert().isEqualTo("(col > 'a' AND col <= 'z')")
        run(BetweenFilter(field, "a", "z\u0000b")).assert().isEqualTo("(col >= 'a' AND col <= 'z')")
        run(BetweenFilter(field, "a", "z")).assert().isNull()
        run(ContainsFilter(field, "a\u0000b")).assert().isEqualTo("FALSE")
        run(StartsWithFilter(field, "a\u0000b")).assert().isEqualTo("FALSE")
        run(EndsWithFilter(field, "a\u0000b")).assert().isEqualTo("FALSE")
        run(IsNullFilter(field)).assert().isNull()
    }
}
