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
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Finite normal double constants render in compact exponent form so small normals (`e-303`..`e-308`) stay well under
 * ClickHouse's 319-character number literal limit (#10817), while subnormals remain refused (#7009).
 */
class ClickHouseDoubleLiteralTest {
    @Test
    fun `finite normal doubles render in compact SQL form and canonicalize negative zero`() {
        val cases = mapOf(
            0.0 to "toFloat64(0.0)",
            -0.0 to "toFloat64(0.0)",
            1.0 to "toFloat64(1.0)",
            -1.0 to "toFloat64(-1.0)",
            1.5 to "toFloat64(1.5)",
            1.234567890123456e-303 to "toFloat64(1.234567890123456E-303)",
            1.234567890123456e-306 to "toFloat64(1.234567890123456E-306)",
            -1.234567890123456e-306 to "toFloat64(-1.234567890123456E-306)",
            java.lang.Double.MIN_NORMAL to "toFloat64(2.2250738585072014E-308)",
            -java.lang.Double.MIN_NORMAL to "toFloat64(-2.2250738585072014E-308)",
            1.0e308 to "toFloat64(1.0E308)",
            Double.MAX_VALUE to "toFloat64(1.7976931348623157E308)",
            -Double.MAX_VALUE to "toFloat64(-1.7976931348623157E308)",
        )
        cases.forEach { (value, expected) ->
            val literal = value.sqlLiteral()
            literal.assert().describedAs(value.toString()).isEqualTo(expected)
            literal.length.assert().isLessThan(MAX_CLICKHOUSE_NUMBER_LITERAL)
        }
    }

    @Test
    fun `non-finite and subnormal doubles are still rejected`() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { nonFinite ->
            assertThrows<IllegalStateException> { nonFinite.sqlLiteral() }
        }
        listOf(
            Double.MIN_VALUE,
            -Double.MIN_VALUE,
            java.lang.Double.MIN_NORMAL / 2,
            Math.nextDown(java.lang.Double.MIN_NORMAL),
            -Math.nextDown(java.lang.Double.MIN_NORMAL),
        ).forEach { subnormal ->
            val refused = assertThrows<QuerySchemaValidationException> { subnormal.sqlLiteral() }
            refused.violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
            refused.violation!!.code.assert().isEqualTo(QueryErrorCodes.STORAGE_UNSUPPORTED)
            refused.violation!!.message.assert()
                .contains("a subnormal double constant")
                .doesNotContain(subnormal.toString())
        }
    }

    @Test
    fun `expression filters, HAVING over float metrics, and derived constants emit compact literals`() {
        val tiny = 1.234567890123456e-306
        val minNormal = java.lang.Double.MIN_NORMAL

        val scaled = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(RATE),
            AggregationExpression.Constant(tiny),
        )
        val filter = ExpressionFilter(scaled, ComparisonOperator.EQ, minNormal)
        val admittedCount = QueryAdmission.Trusted.count(CountQuery(filter), SCHEMA)
        val parameters = SqlParameters()
        val where = ClickHouseFilterCompiler(admittedCount, TABLE, parameters).compile(admittedCount.query.filter)
        where.assert()
            .contains("toFloat64(1.234567890123456E-306)")
            .contains("= toFloat64(2.2250738585072014E-308)")

        val aggregation = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(RATE), "rated"),
                AggregationMetric.Derived(
                    "shifted",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.ADD,
                        DerivedExpression.MetricRef("rated"),
                        DerivedExpression.Constant(tiny),
                    ),
                ),
            ),
            having = HavingExpression.And(
                listOf(
                    HavingExpression.Condition.of("rated", ComparisonOperator.EQ, tiny),
                    HavingExpression.Condition.of("shifted", ComparisonOperator.GTE, minNormal),
                ),
            ),
        )
        val sql = ClickHouseAggregationCompiler(
            QueryAdmission.Trusted.aggregate(aggregation, SCHEMA),
            TABLE,
            TABLE.qualifiedName,
        ).compile(GroupWindow.All).sql
        sql.assert()
            .contains("+ toFloat64(1.234567890123456E-306)")
            .contains("`rated` = toFloat64(1.234567890123456E-306)")
            .contains("`shifted` >= toFloat64(2.2250738585072014E-308)")
    }

    private companion object {
        const val MAX_CLICKHOUSE_NUMBER_LITERAL = 319
        val CITY = QueryField("city")
        val RATE = QueryField("rate")
    }
}
