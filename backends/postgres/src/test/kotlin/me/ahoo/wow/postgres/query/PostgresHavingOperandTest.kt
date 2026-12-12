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
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** The parameters a HAVING operand binds (#9037): the number its text spells, or what a double operand bound before. */
class PostgresHavingOperandTest {
    private val aggregations = PostgresAggregationCompiler(QueryTestSchemas.TABLE)

    private fun parameters(having: HavingExpression): List<SqlParameter> = aggregations.compile(
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("state.amount")),
                        "total",
                    ),
                ),
                having = having,
            ),
            QueryTestSchemas.SCHEMA,
        ),
        GroupWindow.All,
    ).parameters.filter { it is SqlParameter.Numeric || it is SqlParameter.Array }

    private fun condition(value: BigDecimal) = HavingExpression.Condition.of("total", ComparisonOperator.EQ, value)

    @Test
    fun `an operand past a double binds the number its text spells`() {
        val past = BigDecimal("9007199254740993")
        parameters(condition(past)).assert().containsExactly(SqlParameter.Numeric(past))
        parameters(HavingExpression.Between.of("total", past, past)).assert()
            .containsExactly(SqlParameter.Numeric(past), SqlParameter.Numeric(past))
        parameters(HavingExpression.In.of("total", listOf(past))).assert()
            .containsExactly(SqlParameter.Array("numeric", listOf(past)))
    }

    @Test
    fun `an operand a double holds binds the double's shortest text, as a double operand did`() {
        val bound = SqlParameter.Numeric(BigDecimal.valueOf(0.1))
        parameters(HavingExpression.Condition.of("total", ComparisonOperator.EQ, 0.1)).assert().containsExactly(bound)
        parameters(condition(BigDecimal("0.100"))).assert().containsExactly(bound)
        parameters(HavingExpression.In.of("total", listOf(BigDecimal("1E+1")))).assert()
            .containsExactly(SqlParameter.Array("numeric", listOf(BigDecimal.valueOf(10.0))))
    }

    @Test
    fun `an operand past numeric's digits, or one a double cannot tell from 0, binds its double, as before`() {
        // `1E-400` fits `numeric`, but a float8 metric casts it to a double, which PostgreSQL refuses below 4.9E-324.
        listOf("1E-20000", "1E-400", "-1E-400").forEach { text ->
            parameters(condition(BigDecimal(text))).assert()
                .containsExactly(SqlParameter.Numeric(BigDecimal.valueOf(0.0)))
        }
        // Past numeric's 16,383 fractional digits, its double 1: a value no JSON body carries, but the API builds.
        parameters(condition(BigDecimal("1." + "0".repeat(19_999) + "1"))).assert()
            .containsExactly(SqlParameter.Numeric(BigDecimal.valueOf(1.0)))
    }
}
