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

package me.ahoo.wow.query.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.NumericArithmetic
import me.ahoo.wow.query.schema.QueryModelSchema
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.MathContext

/**
 * Bidirectional contract assertion for plain-field numeric aggregation precision (#10333):
 * - When a backend declares a rounding arithmetic that [separates] on [function], the answered value must differ from
 *   [exact] and stay within 2 ulp of [exact] in that arithmetic (a stale declaration fails here).
 * - Otherwise, the answered value must equal [exact] (an undeclared deviation fails here).
 */
internal object RoundingContract {
    val PLAIN_FUNCTIONS: List<AggregationFunction> = listOf(
        AggregationFunction.SUM,
        AggregationFunction.AVG,
        AggregationFunction.MIN,
        AggregationFunction.MAX,
    )

    val WIDE_DECIMAL_EXACT: Map<AggregationFunction, BigDecimal> = mapOf(
        AggregationFunction.SUM to BigDecimal("19999999999999999.96"),
        AggregationFunction.AVG to BigDecimal("9999999999999999.98"),
        AggregationFunction.MIN to BigDecimal("9999999999999999.97"),
        AggregationFunction.MAX to BigDecimal("9999999999999999.99"),
    )

    val WIDE_INTEGER_EXACT: Map<AggregationFunction, BigDecimal> = mapOf(
        AggregationFunction.SUM to BigDecimal("18014398509481990"),
        AggregationFunction.AVG to BigDecimal("9007199254740995"),
        AggregationFunction.MIN to BigDecimal("9007199254740993"),
        AggregationFunction.MAX to BigDecimal("9007199254740997"),
    )

    val DECIMAL128_EXACT: Map<AggregationFunction, BigDecimal> = mapOf(
        AggregationFunction.SUM to BigDecimal("19999999999999999999999999999999997"),
        AggregationFunction.AVG to BigDecimal("9999999999999999999999999999999998.5"),
        AggregationFunction.MIN to BigDecimal("9999999999999999999999999999999998"),
        AggregationFunction.MAX to BigDecimal("9999999999999999999999999999999999"),
    )

    val INT32_EXACT: Map<AggregationFunction, BigDecimal> = mapOf(
        AggregationFunction.SUM to BigDecimal("2000000004"),
        AggregationFunction.AVG to BigDecimal("1000000002"),
        AggregationFunction.MIN to BigDecimal("1000000001"),
        AggregationFunction.MAX to BigDecimal("1000000003"),
    )

    val FLOAT_EXACT: Map<AggregationFunction, BigDecimal> = mapOf(
        AggregationFunction.SUM to BigDecimal("0.3"),
        AggregationFunction.AVG to BigDecimal("0.15"),
        AggregationFunction.MIN to BigDecimal("0.1"),
        AggregationFunction.MAX to BigDecimal("0.2"),
    )

    private val TWO = BigDecimal.valueOf(2)

    fun assertRounding(
        schema: QueryModelSchema,
        field: QueryField<*>,
        row: JsonNode,
        exact: Map<AggregationFunction, BigDecimal>,
        separates: Set<NumericArithmetic>,
    ) {
        val declared = schema.field(field)?.rounding.orEmpty()
        PLAIN_FUNCTIONS.forEach { function ->
            val actual = row.path(function.name.lowercase()).decimalValue()
            val wanted = exact.getValue(function)
            val arithmetic = declared[function]
            val label = "${field.path} $function (declared=$arithmetic, actual=$actual, exact=$wanted, row=$row)"
            if (arithmetic != null && arithmetic in separates) {
                (actual.compareTo(wanted) != 0).assert()
                    .describedAs("Declared rounding $arithmetic did not differ from exact on $label")
                    .isTrue()
                val (rounded, tolerance) = toleranceFor(wanted, arithmetic)
                ((actual - rounded).abs() <= tolerance).assert()
                    .describedAs("Rounded answer outside 2 ulp of $rounded (tol=$tolerance) on $label")
                    .isTrue()
            } else {
                actual.assert()
                    .describedAs("Undeclared rounding deviation on $label")
                    .isEqualByComparingTo(wanted)
            }
        }
    }

    fun assertOverlongFlag(schema: QueryModelSchema, field: QueryField<*>, expected: Boolean) {
        (schema.field(field)?.skipsOverlong == true).assert()
            .describedAs("${field.path} skipsOverlong must match OVERLONG_KEYWORD_SKIPPED")
            .isEqualTo(expected)
    }

    fun derivedOverflowQuery(
        amount: QueryField<*>,
        operand: DerivedExpression,
        groupBy: List<AggregationGroup> = emptyList(),
        factor: Double = 1.0E308,
    ): AggregationQuery = AggregationQuery(
        MatchAllFilter,
        groupBy = groupBy,
        metrics = listOf(
            AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(amount), "total"),
            AggregationMetric.Derived(
                "scaled",
                DerivedExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    operand,
                    DerivedExpression.Constant(factor),
                ),
            ),
        ),
    )

    private fun toleranceFor(exact: BigDecimal, arithmetic: NumericArithmetic): Pair<BigDecimal, BigDecimal> =
        when (arithmetic) {
            NumericArithmetic.DOUBLE -> {
                val target = exact.toDouble()
                BigDecimal(target) to BigDecimal.valueOf(Math.ulp(target)).multiply(TWO)
            }
            NumericArithmetic.DECIMAL128 -> {
                val target = exact.round(MathContext.DECIMAL128)
                target to target.ulp().multiply(TWO)
            }
        }
}
