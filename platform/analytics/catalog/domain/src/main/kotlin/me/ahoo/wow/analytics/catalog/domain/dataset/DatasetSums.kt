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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import java.math.BigInteger

/**
 * How wide the whole numbers of a definition are computed. ClickHouse adds up an `Int64` in 64 bits, and adds, subtracts
 * and multiplies two in 64 bits, and wraps around without an error where the result needs more: a total of large amounts
 * turns negative. So what may need more than 64 bits is computed in 256 ([widened]), or as a double where even these
 * could run out, and a rollup's `SUM` adds up in 128 or 256 ([summed]).
 */
internal object DatasetSums {
    /** The widest integers ClickHouse computes with as they are. */
    private const val NATIVE_BITS = 64

    private const val WIDE_BITS = 128

    /** The most bits computed exactly: an `Int256` holds a sum of 2^64 such values. */
    private const val EXACT_BITS = 191

    private const val EXACT = "toInt256"
    private const val DOUBLE = "toFloat64"

    /** The operators whose result may need more bits than their operands have. */
    private val GROWING = setOf("+", "-", "*")

    /** The functions whose result is as wide as their first operand at most. */
    private val ROUNDING = setOf("abs", "round", "floor", "ceil")

    /** The bits of the functions that give an integer of a type of their own. */
    private val FUNCTION_BITS = mapOf(
        "toInt32" to 32, "toUInt32" to 32, "toInt64" to 64, "toUInt64" to 64,
        "toYear" to 16, "toQuarter" to 8, "toMonth" to 8, "toDayOfMonth" to 8, "toDayOfWeek" to 8,
        "toHour" to 8, "toMinute" to 8, "toYYYYMM" to 32, "toYYYYMMDD" to 32,
        "dateDiff" to 64, "length" to 64, "position" to 64,
    )

    /**
     * The functions that take no integer of more than 64 bits: a time, a number of days, a place in a text. None of
     * these means anything past 64 bits, so their integers are computed as they are.
     */
    private val NATIVE_ARGUMENTS = setOf(
        "toDate", "toDateTime", "toDateTime64", "addDays", "addMonths", "addHours",
        "substring", "leftPad", "rightPad", "position",
    )

    /**
     * The bits the value of [expression] may need: of a column its type's, of a literal its own, of `+` and `-` one more
     * than the wider operand's, of `*` both operands' together, of a choice (`if`, `coalesce`) its widest branch's. Null
     * when it is no integer: a decimal, a double (`/` gives one), a text, a date.
     */
    fun integerBits(expression: DatasetExpression, scope: RelationScope): Int? = when (expression) {
        is DatasetExpression.Ref -> DatasetValueTypes.integerBits(scope[expression].type)
        is DatasetExpression.Literal -> literalBits(expression)
        is DatasetExpression.Call -> FUNCTION_BITS[expression.function] ?: computedBits(expression, scope)
        is DatasetExpression.Unary, is DatasetExpression.Binary -> computedBits(expression, scope)
        is DatasetExpression.In, is DatasetExpression.IsNull, is DatasetExpression.Between -> null
    }

    private fun literalBits(literal: DatasetExpression.Literal): Int? = literal.text
        .takeIf { literal.kind == DatasetExpression.Literal.Kind.NUMBER && it.all(Char::isDigit) }
        ?.let { BigInteger(it).bitLength().coerceAtLeast(1) }

    private fun computedBits(expression: DatasetExpression, scope: RelationScope): Int? {
        val bits = valuesOf(expression).map { integerBits(it, scope) ?: return null }
        val widest = bits.maxOrNull() ?: return null
        return when {
            !grows(expression) -> widest
            expression is DatasetExpression.Binary && expression.operator == "*" -> bits.sum()
            else -> widest + 1
        }
    }

    /** The operands whose values the value of [expression] is computed from, or is one of. */
    private fun valuesOf(expression: DatasetExpression): List<DatasetExpression> = when {
        expression is DatasetExpression.Unary && grows(expression) -> listOf(expression.operand)
        expression is DatasetExpression.Binary && (grows(expression) || expression.operator == "%") ->
            listOf(expression.left, expression.right)
        expression is DatasetExpression.Call -> when (expression.function) {
            // The second operand of `nullIf` is only compared with, that of `round` only a number of digits.
            in ROUNDING, "nullIf" -> expression.arguments.take(1)
            "intDiv" -> expression.arguments
            else -> expression.choices.filterNot { it.isNull }
        }
        else -> emptyList()
    }

    private fun grows(expression: DatasetExpression): Boolean = when (expression) {
        is DatasetExpression.Unary -> expression.operator == "-"
        is DatasetExpression.Binary -> expression.operator in GROWING
        else -> false
    }

    /**
     * [expression] with every integer arithmetic in it that may need more than 64 bits computed in 256, or as doubles
     * where it may need more than [EXACT_BITS]: each operand of its `+`, `-` and `*` is converted before they compute.
     */
    fun widened(expression: DatasetExpression, scope: RelationScope): DatasetExpression {
        val bits = if (grows(expression)) integerBits(expression, scope) else null
        if (bits != null && bits > NATIVE_BITS) {
            return converted(expression, if (bits <= EXACT_BITS) EXACT else DOUBLE, scope)
        }
        return when (expression) {
            is DatasetExpression.Ref, is DatasetExpression.Literal -> expression
            is DatasetExpression.Unary -> expression.copy(operand = widened(expression.operand, scope))
            is DatasetExpression.Binary -> expression.copy(
                left = besides(expression.left, expression.right, expression.operator, scope),
                right = besides(expression.right, expression.left, expression.operator, scope),
            )
            is DatasetExpression.Call -> expression.copy(
                arguments = expression.arguments.map {
                    if (expression.function in NATIVE_ARGUMENTS) native(it, scope) else widened(it, scope)
                },
            )
            is DatasetExpression.In -> expression.copy(
                operand = widened(expression.operand, scope),
                values = expression.values.map { widened(it, scope) },
            )
            is DatasetExpression.IsNull -> expression.copy(operand = widened(expression.operand, scope))
            is DatasetExpression.Between -> expression.copy(
                operand = widened(expression.operand, scope),
                lower = widened(expression.lower, scope),
                upper = widened(expression.upper, scope),
            )
        }
    }

    /** [operand] of [operator] with [other] on its other side: a date and time takes no wide integer added to it. */
    private fun besides(
        operand: DatasetExpression,
        other: DatasetExpression,
        operator: String,
        scope: RelationScope,
    ): DatasetExpression =
        if (operator in GROWING && !DatasetValueTypes.isNumericExpression(other, scope)) {
            native(operand, scope)
        } else {
            widened(operand, scope)
        }

    /** [expression] where no integer of more than 64 bits is taken: an integer as it is, any other value [widened]. */
    private fun native(expression: DatasetExpression, scope: RelationScope): DatasetExpression =
        if (integerBits(expression, scope) != null) expression else widened(expression, scope)

    /** [expression], integer arithmetic, with [conversion] of every operand its operators compute with. */
    private fun converted(
        expression: DatasetExpression,
        conversion: String,
        scope: RelationScope,
    ): DatasetExpression = when {
        !grows(expression) -> DatasetExpression.Call(conversion, listOf(operandOf(expression, conversion, scope)))
        expression is DatasetExpression.Binary -> expression.copy(
            left = converted(expression.left, conversion, scope),
            right = converted(expression.right, conversion, scope),
        )
        expression is DatasetExpression.Unary ->
            expression.copy(operand = converted(expression.operand, conversion, scope))
        else -> expression
    }

    /** What [conversion] takes for [expression]: ClickHouse reads a literal past 64 bits as a double, but not its text. */
    private fun operandOf(expression: DatasetExpression, conversion: String, scope: RelationScope): DatasetExpression =
        if (expression is DatasetExpression.Literal && conversion == EXACT &&
            (literalBits(expression) ?: 0) > NATIVE_BITS
        ) {
            expression.copy(kind = DatasetExpression.Literal.Kind.STRING)
        } else {
            widened(expression, scope)
        }

    /**
     * What a rollup's `SUM` of [expression] adds up, [sql] being its text: an integer converted to one 64 bits wider at
     * least, so no number of rows a warehouse holds overflows its total. An integer that has 256 already, and what is no
     * integer, as it is.
     */
    fun summed(expression: DatasetExpression, sql: String, scope: RelationScope): String {
        val bits = integerBits(expression, scope) ?: return sql
        return when {
            bits <= NATIVE_BITS -> "toInt128($sql)"
            bits <= EXACT_BITS -> "$EXACT($sql)"
            else -> sql
        }
    }

    /**
     * The ClickHouse type of [function] over [expression], an integer, `Nullable` when the integer is: of a `SUM` the
     * type it adds up in ([summed]), of `MIN` and `MAX` the narrowest that holds the integer. Null when [expression] is
     * no integer, or a column whose own type it is.
     */
    fun typeOf(function: DatasetRollupFunction, expression: DatasetExpression, scope: RelationScope): String? {
        val bits = integerBits(expression, scope) ?: return null
        val sum = function == DatasetRollupFunction.SUM
        val own = expression is DatasetExpression.Ref
        val type = when {
            own && (!sum || bits > EXACT_BITS) -> return null
            isDouble(expression, scope) -> "Float64"
            bits <= NATIVE_BITS -> if (sum) "Int128" else "Int64"
            bits <= WIDE_BITS && !sum -> "Int128"
            else -> "Int256"
        }
        return if (DatasetValueTypes.isNullable(expression, scope)) "Nullable($type)" else type
    }

    /** Whether [expression], an integer's, is computed as a double: arithmetic its value comes from outgrows [EXACT_BITS]. */
    private fun isDouble(expression: DatasetExpression, scope: RelationScope): Boolean =
        if (grows(expression)) {
            (integerBits(expression, scope) ?: 0) > EXACT_BITS
        } else {
            valuesOf(expression).any { isDouble(it, scope) }
        }
}
