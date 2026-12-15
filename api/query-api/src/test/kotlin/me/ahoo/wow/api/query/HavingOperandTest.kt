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

package me.ahoo.wow.api.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.dsl.aggregationQuery
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger

/** A HAVING operand is the number its text spells (#9037), and a double operand its shortest decimal text. */
class HavingOperandTest {
    private val past = BigDecimal("9007199254740993")

    private fun query(having: HavingExpression) = AggregationQuery(
        groupBy = listOf(AggregationGroup.Terms(QueryField("status"), "status")),
        metrics = listOf(AggregationMetric.Count("paid")),
        having = having,
    )

    @Test
    fun `an operand is equal by its value, whatever its trailing zeros`() {
        listOf(
            HavingExpression.Condition.of("paid", ComparisonOperator.GT, BigDecimal("2.50")) to
                HavingExpression.Condition.of("paid", ComparisonOperator.GT, 2.5),
            HavingExpression.Between.of("paid", BigDecimal("1.0"), BigDecimal("2.50")) to
                HavingExpression.Between.of("paid", 1.0, 2.5),
            HavingExpression.In.of("paid", listOf(BigDecimal("2.50"), BigDecimal("1E+1"))) to
                HavingExpression.In.of("paid", listOf(2.5, 10.0)),
        ).forEach { (text, double) ->
            text.assert().isEqualTo(double)
            text.hashCode().assert().isEqualTo(double.hashCode())
        }
        HavingExpression.Condition.of("paid", ComparisonOperator.GT, past).assert()
            .isNotEqualTo(HavingExpression.Condition.of("paid", ComparisonOperator.GT, 9007199254740992.0))
    }

    @Test
    fun `a double operand is its shortest decimal text, and a NaN or an infinity is refused at once`() {
        HavingExpression.Condition.of("paid", ComparisonOperator.GT, 0.1).value.toString().assert().isEqualTo("0.1")
        HavingExpression.Between.of("paid", 0.1, 0.2).upper.toString().assert().isEqualTo("0.2")
        HavingExpression.In.of("paid", listOf(1e20)).values.single().toString().assert().isEqualTo("1.0E+20")
        assertThrows<IllegalArgumentException> {
            HavingExpression.Condition.of("paid", ComparisonOperator.GT, Double.NaN)
        }.message.assert().isEqualTo("having condition [paid] value must be finite.")
        assertThrows<IllegalArgumentException> {
            HavingExpression.Between.of("paid", 0.0, Double.POSITIVE_INFINITY)
        }.message.assert().isEqualTo("having between [paid] bounds must be finite.")
        assertThrows<IllegalArgumentException> {
            HavingExpression.In.of("paid", listOf(Double.NEGATIVE_INFINITY))
        }.message.assert().isEqualTo("having in [paid] values must be finite.")
    }

    @Test
    fun `admission refuses an operand past a double's range and orders a range in doubles`() {
        val huge = BigDecimal("1E+400")
        assertThrows<IllegalArgumentException> {
            query(HavingExpression.Condition.of("paid", ComparisonOperator.GT, huge))
        }.message.assert().isEqualTo("having condition [paid] value must be finite.")
        listOf(BigDecimal.ZERO to huge, huge.negate() to BigDecimal.ZERO).forEach { (lower, upper) ->
            assertThrows<IllegalArgumentException> { query(HavingExpression.Between.of("paid", lower, upper)) }
                .message.assert().isEqualTo("having between [paid] bounds must be finite.")
        }
        assertThrows<IllegalArgumentException> { query(HavingExpression.In.of("paid", listOf(huge))) }
            .message.assert().isEqualTo("having in [paid] values must be finite.")
        // 2^53 + 1 to 2^53 is one double: admitted, as it was, and it matches nothing.
        query(HavingExpression.Between.of("paid", past, BigDecimal("9007199254740992"))).having.assert().isNotNull()
        assertThrows<IllegalArgumentException> {
            query(HavingExpression.Between.of("paid", BigDecimal("2"), BigDecimal.ONE))
        }.message.assert().isEqualTo("having between [paid] lower bound must not exceed upper bound.")
    }

    @Test
    fun `the DSL takes an operand as the number its text spells`() {
        val query = aggregationQuery {
            terms("state.status", "status")
            count("c")
            having {
                ("c" eq past) and ("c" ne past) and ("c" gt past) and ("c" gte past) and ("c" lt past) and
                    ("c" lte past) and "c".between(past, past) and "c".isIn(listOf(past))
            }
        }
        query.having.assert().isEqualTo(
            listOf(
                HavingExpression.Condition.of("c", ComparisonOperator.EQ, past),
                HavingExpression.Condition.of("c", ComparisonOperator.NE, past),
                HavingExpression.Condition.of("c", ComparisonOperator.GT, past),
                HavingExpression.Condition.of("c", ComparisonOperator.GTE, past),
                HavingExpression.Condition.of("c", ComparisonOperator.LT, past),
                HavingExpression.Condition.of("c", ComparisonOperator.LTE, past),
                HavingExpression.Between.of("c", past, past),
                HavingExpression.In.of("c", listOf(past)),
            ).reduce { left, right -> HavingExpression.And(listOf(left, right)) },
        )
    }

    @Test
    fun `the DSL accepts Int, Long, Float, BigInteger and vararg values with exact integer fidelity`() {
        val pastLong = 9_007_199_254_740_993L
        val pastBigInt = BigInteger("9007199254740993")
        val query = aggregationQuery {
            terms("state.status", "status")
            count("c")
            having {
                (("c" eq 1) and ("c" ne 2L) and ("c" gt pastLong) and ("c" gte pastBigInt)) and
                    (("c" lt 0.5f) and ("c" lte 10) and "c".between(1, 10.5)) and
                    (("c" isIn listOf(1, 2L, pastLong)) and "c".isIn(3, 4L, 5.5))
            }
        }
        fun HavingExpression.leaves(): List<HavingExpression> = when (this) {
            is HavingExpression.And -> operands.flatMap { it.leaves() }
            else -> listOf(this)
        }
        requireNotNull(query.having).leaves().assert().containsExactly(
            HavingExpression.Condition.of("c", ComparisonOperator.EQ, 1L),
            HavingExpression.Condition.of("c", ComparisonOperator.NE, 2L),
            HavingExpression.Condition.of("c", ComparisonOperator.GT, pastLong),
            HavingExpression.Condition.of("c", ComparisonOperator.GTE, past),
            HavingExpression.Condition.of("c", ComparisonOperator.LT, BigDecimal("0.5")),
            HavingExpression.Condition.of("c", ComparisonOperator.LTE, 10L),
            HavingExpression.Between.of("c", BigDecimal.ONE, BigDecimal("10.5")),
            HavingExpression.In.of("c", listOf(BigDecimal.ONE, BigDecimal.valueOf(2L), past)),
            HavingExpression.In.of("c", listOf(BigDecimal.valueOf(3L), BigDecimal.valueOf(4L), BigDecimal("5.5"))),
        )
        assertThrows<IllegalArgumentException> {
            aggregationQuery {
                terms("state.status", "status")
                count("c")
                having { "c" gt Float.NaN }
            }
        }.message.assert().isEqualTo("having condition [c] value must be finite.")
    }
}
