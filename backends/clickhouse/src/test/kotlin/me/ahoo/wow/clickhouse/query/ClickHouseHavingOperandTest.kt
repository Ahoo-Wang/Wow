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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** The SQL a HAVING operand compiles to (#9037): the number its text spells, or what a double operand compiled to. */
class ClickHouseHavingOperandTest {
    private fun having(having: HavingExpression): String = ClickHouseAggregationCompiler(
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("city"), "city")),
                metrics = listOf(
                    AggregationMetric.Count("orders"),
                    AggregationMetric.Numeric(
                        AggregationFunction.AVG,
                        AggregationExpression.Field(QueryField("quantity")),
                        "mean",
                    ),
                ),
                having = having,
            ),
            SCHEMA,
        ),
        TABLE,
        TABLE.qualifiedName,
    ).compile(GroupWindow.All).sql.substringAfterLast(") WHERE ")

    @Test
    fun `an exact metric meets an operand past a double as the number its text spells`() {
        val past = BigDecimal("9007199254740993")
        having(HavingExpression.Condition.of("orders", ComparisonOperator.EQ, past)).assert()
            .startsWith("ifNull(`orders` = toInt256('9007199254740993'), 0)")
        having(HavingExpression.Between.of("orders", past, past)).assert().startsWith(
            "ifNull(`orders` >= toInt256('9007199254740993') AND `orders` <= toInt256('9007199254740993'), 0)",
        )
        having(HavingExpression.In.of("orders", listOf(past))).assert()
            .startsWith("ifNull(`orders` = toInt256('9007199254740993'), 0)")
    }

    @Test
    fun `an operand a double holds compiles as the double operand did`() {
        listOf("orders" to ComparisonOperator.GTE, "mean" to ComparisonOperator.EQ).forEach { (metric, operator) ->
            having(HavingExpression.Condition.of(metric, operator, BigDecimal("1.50"))).assert()
                .isEqualTo(having(HavingExpression.Condition.of(metric, operator, 1.5)))
        }
        // A floating metric meets the operand's double, whatever digits past it the text carries.
        having(HavingExpression.Condition.of("mean", ComparisonOperator.EQ, BigDecimal("90.333333333333333"))).assert()
            .startsWith("ifNull(`mean` = toFloat64(90.33333333333333), 0)")
    }

    @Test
    fun `an operand past every store's digits compiles as its double did`() {
        having(HavingExpression.Condition.of("orders", ComparisonOperator.GTE, BigDecimal("1E-20000"))).assert()
            .startsWith("ifNull(`orders` >= toInt256('0'), 0)")
    }
}
