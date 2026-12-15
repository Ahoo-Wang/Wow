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

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A condition on an aggregation's groups, read after their metrics are computed.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@ExperimentalWowApi
sealed interface HavingExpression {
    /** Both this expression and [other] hold. */
    infix fun and(other: HavingExpression): HavingExpression = And(listOf(this, other))

    /** Either this expression or [other] holds. */
    infix fun or(other: HavingExpression): HavingExpression = Or(listOf(this, other))

    companion object {
        @JvmStatic
        fun eq(metric: String, value: BigDecimal): Condition = Condition(metric, ComparisonOperator.EQ, value)

        @JvmStatic
        fun eq(metric: String, value: Double): Condition = Condition.of(metric, ComparisonOperator.EQ, value)

        @JvmStatic
        fun eq(metric: String, value: Long): Condition = Condition.of(metric, ComparisonOperator.EQ, value)

        @JvmStatic
        fun ne(metric: String, value: BigDecimal): Condition = Condition(metric, ComparisonOperator.NE, value)

        @JvmStatic
        fun ne(metric: String, value: Double): Condition = Condition.of(metric, ComparisonOperator.NE, value)

        @JvmStatic
        fun ne(metric: String, value: Long): Condition = Condition.of(metric, ComparisonOperator.NE, value)

        @JvmStatic
        fun gt(metric: String, value: BigDecimal): Condition = Condition(metric, ComparisonOperator.GT, value)

        @JvmStatic
        fun gt(metric: String, value: Double): Condition = Condition.of(metric, ComparisonOperator.GT, value)

        @JvmStatic
        fun gt(metric: String, value: Long): Condition = Condition.of(metric, ComparisonOperator.GT, value)

        @JvmStatic
        fun gte(metric: String, value: BigDecimal): Condition = Condition(metric, ComparisonOperator.GTE, value)

        @JvmStatic
        fun gte(metric: String, value: Double): Condition = Condition.of(metric, ComparisonOperator.GTE, value)

        @JvmStatic
        fun gte(metric: String, value: Long): Condition = Condition.of(metric, ComparisonOperator.GTE, value)

        @JvmStatic
        fun lt(metric: String, value: BigDecimal): Condition = Condition(metric, ComparisonOperator.LT, value)

        @JvmStatic
        fun lt(metric: String, value: Double): Condition = Condition.of(metric, ComparisonOperator.LT, value)

        @JvmStatic
        fun lt(metric: String, value: Long): Condition = Condition.of(metric, ComparisonOperator.LT, value)

        @JvmStatic
        fun lte(metric: String, value: BigDecimal): Condition = Condition(metric, ComparisonOperator.LTE, value)

        @JvmStatic
        fun lte(metric: String, value: Double): Condition = Condition.of(metric, ComparisonOperator.LTE, value)

        @JvmStatic
        fun lte(metric: String, value: Long): Condition = Condition.of(metric, ComparisonOperator.LTE, value)

        @JvmStatic
        fun between(metric: String, lower: BigDecimal, upper: BigDecimal): Between = Between(metric, lower, upper)

        @JvmStatic
        fun between(metric: String, lower: Double, upper: Double): Between = Between.of(metric, lower, upper)

        @JvmStatic
        fun between(metric: String, lower: Long, upper: Long): Between = Between.of(metric, lower, upper)

        @JvmStatic
        fun isIn(metric: String, vararg values: BigDecimal): In = In(metric, values.toList())

        @JvmStatic
        fun isIn(metric: String, vararg values: Double): In = In.of(metric, values.toList())

        @JvmStatic
        fun isIn(metric: String, vararg values: Long): In = In(metric, values.map(BigDecimal::valueOf))

        @JvmStatic
        fun isNull(metric: String): IsNull = IsNull(metric)

        @JvmStatic
        fun isNotNull(metric: String): IsNull = IsNull(metric, negated = true)

        @JvmStatic
        fun and(vararg operands: HavingExpression): And = And(operands.toList())

        @JvmStatic
        fun or(vararg operands: HavingExpression): Or = Or(operands.toList())
    }

    /**
     * [metric] [operator] [value]. The operand is the number its text spells: a metric its store computes exactly meets
     * it exactly, so a sum of 2^53 + 1 equals `9007199254740993`; a metric computed in doubles meets its double.
     */
    class Condition @InternalWowApi constructor(
        val metric: String,
        val operator: ComparisonOperator,
        val value: BigDecimal
    ) : HavingExpression {
        override fun equals(other: kotlin.Any?): Boolean =
            this === other || other is Condition && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Condition(metric=$metric, operator=$operator)"

        private fun valueFields(): List<kotlin.Any?> = listOf(metric, operator, value.byValue())

        companion object {
            /** A [Condition] of the given values. */
            @JvmStatic
            fun of(
                metric: String,
                operator: ComparisonOperator,
                value: BigDecimal,
            ): Condition = Condition(metric, operator, value)

            /** A [Condition] whose operand is [value]'s shortest decimal text. */
            @JvmStatic
            fun of(
                metric: String,
                operator: ComparisonOperator,
                value: Double,
            ): Condition = Condition(metric, operator, value.operand { conditionNotFinite(metric) })

            /** A [Condition] whose operand is the exact integer [value]. */
            @JvmStatic
            fun of(
                metric: String,
                operator: ComparisonOperator,
                value: Long,
            ): Condition = Condition(metric, operator, BigDecimal.valueOf(value))
        }
    }

    /** [lower] ≤ [metric] ≤ [upper], each bound the number its text spells, as [Condition]'s operand is. */
    class Between @InternalWowApi constructor(
        val metric: String,
        val lower: BigDecimal,
        val upper: BigDecimal
    ) : HavingExpression {
        override fun equals(other: kotlin.Any?): Boolean =
            this === other || other is Between && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Between(metric=$metric)"

        private fun valueFields(): List<kotlin.Any?> = listOf(metric, lower.byValue(), upper.byValue())

        companion object {
            /** A [Between] of the given values. */
            @JvmStatic
            fun of(metric: String, lower: BigDecimal, upper: BigDecimal): Between = Between(metric, lower, upper)

            /** A [Between] whose bounds are [lower]'s and [upper]'s shortest decimal texts. */
            @JvmStatic
            fun of(metric: String, lower: Double, upper: Double): Between = Between(
                metric,
                lower.operand { betweenNotFinite(metric) },
                upper.operand { betweenNotFinite(metric) },
            )

            /** A [Between] whose bounds are the exact integers [lower] and [upper]. */
            @JvmStatic
            fun of(metric: String, lower: Long, upper: Long): Between = Between(
                metric,
                BigDecimal.valueOf(lower),
                BigDecimal.valueOf(upper),
            )
        }
    }

    /** [metric] equals one of [values], each the number its text spells, as [Condition]'s operand is. */
    class In @InternalWowApi constructor(
        val metric: String,
        values: List<BigDecimal>,
    ) : HavingExpression {
        /** Its values, copied: a collection its caller changes later changes neither this expression nor its hash. */
        val values: List<BigDecimal> = values.copied()

        override fun equals(other: kotlin.Any?): Boolean =
            this === other || other is In && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "In(metric=$metric, size=${values.size})"

        private fun valueFields(): List<kotlin.Any?> = listOf(metric, values.map { it.byValue() })

        companion object {
            /** A [In] of the given values. */
            @JvmStatic
            @JvmName("ofDecimals")
            fun of(metric: String, values: List<BigDecimal>): In = In(metric, values)

            /** A [In] whose values are the shortest decimal texts of [values]. */
            @JvmStatic
            fun of(metric: String, values: List<Double>): In =
                In(metric, values.map { value -> value.operand { inNotFinite(metric) } })
        }
    }

    class IsNull @InternalWowApi constructor(val metric: String, val negated: Boolean = false) : HavingExpression {
        override fun equals(other: kotlin.Any?): Boolean =
            this === other || other is IsNull && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "IsNull(metric=$metric, negated=$negated)"

        private fun valueFields(): List<kotlin.Any?> = listOf(metric, negated)

        companion object {
            /** A [IsNull] of the given values. */
            @JvmStatic
            @JvmOverloads
            fun of(metric: String, negated: Boolean = false): IsNull = IsNull(metric, negated)
        }
    }

    class And @InternalWowApi constructor(
        operands: List<HavingExpression>,
    ) : HavingExpression {
        /** Its operands, copied: a collection its caller changes later changes neither this expression nor its hash. */
        val operands: List<HavingExpression> = operands.copied()

        override fun equals(other: kotlin.Any?): Boolean =
            this === other || other is And && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "And(operands=$operands)"

        private fun valueFields(): List<kotlin.Any?> = listOf(operands)

        companion object {
            /** A [And] of the given values. */
            @JvmStatic
            fun of(operands: List<HavingExpression>): And = And(operands)
        }
    }

    class Or @InternalWowApi constructor(
        operands: List<HavingExpression>,
    ) : HavingExpression {
        /** Its operands, copied: a collection its caller changes later changes neither this expression nor its hash. */
        val operands: List<HavingExpression> = operands.copied()

        override fun equals(other: kotlin.Any?): Boolean =
            this === other || other is Or && valueFields() == other.valueFields()

        override fun hashCode(): Int = valueFields().hashCode()

        override fun toString(): String = "Or(operands=$operands)"

        private fun valueFields(): List<kotlin.Any?> = listOf(operands)

        companion object {
            /** A [Or] of the given values. */
            @JvmStatic
            fun of(operands: List<HavingExpression>): Or = Or(operands)
        }
    }
}

/** [this] with no trailing zeros: `2.5` and `2.50` are one operand, equal and of one hash. */
private fun BigDecimal.byValue(): BigDecimal = stripTrailingZeros()

/** A double operand's shortest decimal text; a NaN or an infinity, which no store orders, is refused with [message]. */
private inline fun Double.operand(message: () -> String): BigDecimal {
    require(isFinite(), message)
    return BigDecimal.valueOf(this)
}

/**
 * Converts a numeric operand to [BigDecimal], preserving exact integer fidelity for [Byte], [Short], [Int], [Long],
 * [BigInteger] and [BigDecimal], and using shortest decimal text for finite [Float] and [Double] values.
 */
internal inline fun Number.havingOperand(message: () -> String): BigDecimal = when (this) {
    is BigDecimal -> this
    is BigInteger -> BigDecimal(this)
    is Byte, is Short, is Int, is Long -> BigDecimal.valueOf(toLong())
    is Float -> {
        require(isFinite(), message)
        BigDecimal(toString())
    }
    else -> toDouble().operand(message)
}

internal fun conditionNotFinite(metric: String): String = "having condition [$metric] value must be finite."

internal fun betweenNotFinite(metric: String): String = "having between [$metric] bounds must be finite."

internal fun inNotFinite(metric: String): String = "having in [$metric] values must be finite."
