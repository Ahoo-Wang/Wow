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
 * turns negative. So what may need more than 64 bits is computed in 256 ([widened]), and a rollup's `SUM` adds up in 128
 * or 256 ([summed]). Integers stay exact: 256 bits are ClickHouse's widest, a value past them wraps around, and none is
 * computed as a double, which would round every one past 2^53.
 *
 * An integer of more than 64 bits is converted only where ClickHouse takes none: beside a double and in a choice with
 * one to a double, in a choice with a decimal to a decimal, and where a time or a number of days goes to 64 bits.
 */
internal object DatasetSums {
    /** The widest integers ClickHouse computes with as they are. */
    private const val NATIVE_BITS = 64

    private const val WIDE_BITS = 128

    /** A flag as an operand of `+`, `-` and `*`: 0 or 1. */
    private const val FLAG_BITS = 1

    /** The most bits a value may need for an `Int256` to hold a sum of 2^64 of them. */
    private const val EXACT_BITS = 191

    private const val NATIVE = "toInt64"
    private const val EXACT = "toInt256"
    private const val DOUBLE = "toFloat64"
    private const val DECIMAL = "toDecimal256"

    /** The operators whose result may need more bits than their operands have. */
    private val GROWING = setOf("+", "-", "*")

    /** The functions that give one of their arguments, and so one type for them all. */
    private val CHOOSING = setOf("if", "multiIf", "coalesce", "ifNull", "greatest", "least")

    /** The bits of the functions that give an integer of a type of their own. */
    private val FUNCTION_BITS = mapOf(
        "toInt32" to 32, "toUInt32" to 32, "toInt64" to 64, "toUInt64" to 64, EXACT to 256,
        "toYear" to 16, "toQuarter" to 8, "toMonth" to 8, "toDayOfMonth" to 8, "toDayOfWeek" to 8,
        "toHour" to 8, "toMinute" to 8, "toYYYYMM" to 32, "toYYYYMMDD" to 32,
        "dateDiff" to 64, "length" to 64, "position" to 64,
    )

    /**
     * The functions that take no integer of more than 64 bits: a time, a number of days, a place in a text. None of
     * these means anything past 64 bits, so their integers are computed in 64.
     */
    private val NATIVE_ARGUMENTS = setOf(
        "toDate", "toDateTime", "toDateTime64", "addDays", "addMonths", "addHours",
        "substring", "leftPad", "rightPad", "position",
    )

    /**
     * The bits the value of [expression] may need: of a column its type's, of a literal its own, of `+` and `-` one more
     * than the wider operand's, of `*` both operands' together, of a choice (`if`, `coalesce`) its widest branch's. Null
     * when it is no integer: a decimal, a double (`/` gives one), a text, a date, a flag that nothing computes with.
     */
    fun integerBits(expression: DatasetExpression, scope: RelationScope): Int? =
        bitsOf(expression, scope, operand = false)

    /**
     * [integerBits] of [expression], where a flag counts as the number ClickHouse computes with ([FLAG_BITS]) when
     * [operand] says that a `+`, `-` or `*` takes the value.
     */
    private fun bitsOf(expression: DatasetExpression, scope: RelationScope, operand: Boolean): Int? = when {
        operand && DatasetValueTypes.isFlag(expression, scope) -> FLAG_BITS
        expression is DatasetExpression.Ref -> DatasetValueTypes.integerBits(scope[expression].type)
        expression is DatasetExpression.Literal -> literalBits(expression)
        expression is DatasetExpression.Call ->
            FUNCTION_BITS[expression.function] ?: computedBits(expression, scope, operand)
        else -> computedBits(expression, scope, operand)
    }

    /** Whether [expression] is an integer of more than 64 bits, computed or a column's: a rollup's total is one. */
    private fun isWide(expression: DatasetExpression, scope: RelationScope): Boolean =
        (integerBits(expression, scope) ?: 0) > NATIVE_BITS

    private fun literalBits(literal: DatasetExpression.Literal): Int? = literal.text
        .takeIf { literal.kind == DatasetExpression.Literal.Kind.NUMBER && it.all(Char::isDigit) }
        ?.let { BigInteger(it).bitLength().coerceAtLeast(1) }

    private fun computedBits(expression: DatasetExpression, scope: RelationScope, operand: Boolean): Int? {
        val grows = grows(expression)
        val bits = valuesOf(expression).map { bitsOf(it, scope, operand || grows) ?: return null }
        val widest = bits.maxOrNull() ?: return null
        return when {
            !grows -> widest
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
            in DatasetValueTypes.ROUNDING, "nullIf" -> expression.arguments.take(1)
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
     * [expression] with every integer arithmetic in it that may need more than 64 bits computed in 256: each operand of
     * its `+`, `-` and `*` is converted before they compute. An integer that wide is converted in turn where what it
     * stands beside, or what takes it, has no use for one ([besides], [alike], [native]).
     */
    fun widened(expression: DatasetExpression, scope: RelationScope): DatasetExpression {
        if (grows(expression) && isWide(expression, scope)) return exact(expression, scope)
        return when (expression) {
            is DatasetExpression.Ref, is DatasetExpression.Literal -> expression
            is DatasetExpression.Unary -> expression.copy(operand = widened(expression.operand, scope))
            is DatasetExpression.Binary -> expression.copy(
                left = besides(expression.left, expression.right, expression.operator, scope),
                right = besides(expression.right, expression.left, expression.operator, scope),
            )
            is DatasetExpression.Call -> alike(
                expression.copy(
                    arguments = expression.arguments.map {
                        if (expression.function in NATIVE_ARGUMENTS) native(it, scope) else widened(it, scope)
                    },
                ),
                scope,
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

    /**
     * [operand] of [operator] with [other] on its other side. ClickHouse adds, subtracts and multiplies no integer of
     * more than 64 bits with a double or a time (`Code: 43`): beside a double it computes as one, beside a time in 64
     * bits. Beside a decimal it stays as it is, and the result is an exact decimal.
     */
    private fun besides(
        operand: DatasetExpression,
        other: DatasetExpression,
        operator: String,
        scope: RelationScope,
    ): DatasetExpression = when {
        operator !in GROWING -> widened(operand, scope)
        DatasetValueTypes.isTime(other, scope) -> native(operand, scope)
        DatasetValueTypes.isFloat(other, scope) -> asDouble(widened(operand, scope), scope)
        // Beside a value whose type only its row tells (`Dynamic`), an integer stays as its column holds it: a total
        // cut to 64 bits would be another number, where ClickHouse refuses what it cannot add.
        integerBits(operand, scope) != null && !isNumber(other, scope) -> operand
        else -> widened(operand, scope)
    }

    /** Whether [expression] is a number to a `+`, `-` or `*` that takes it, as a flag is. */
    private fun isNumber(expression: DatasetExpression, scope: RelationScope): Boolean =
        DatasetValueTypes.isNumericExpression(expression, scope) || bitsOf(expression, scope, operand = true) != null

    /**
     * [expression] where no integer of more than 64 bits is taken: [widened] first, as what it computes on the way may
     * need more bits than its result, and then in 64 bits when its result may need more all the same.
     */
    private fun native(expression: DatasetExpression, scope: RelationScope): DatasetExpression {
        val widened = widened(expression, scope)
        return if (isWide(expression, scope)) DatasetExpression.Call(NATIVE, listOf(widened)) else widened
    }

    /** [expression] as a double where it is an integer of more than 64 bits; ClickHouse reads a literal of one so already. */
    private fun asDouble(expression: DatasetExpression, scope: RelationScope): DatasetExpression =
        if (expression is DatasetExpression.Literal || !isWide(expression, scope)) {
            expression
        } else {
            DatasetExpression.Call(DOUBLE, listOf(expression))
        }

    /**
     * [call] with branches of types ClickHouse has a common one of when it chooses among them: it has none of an integer
     * of more than 64 bits and a double or a decimal (`Code: 386`), so beside a double such an integer is one too, and
     * beside decimals a decimal of the most fraction digits among them. Any other call as it is.
     */
    private fun alike(call: DatasetExpression.Call, scope: RelationScope): DatasetExpression.Call {
        if (call.function !in CHOOSING) return call
        val branches = call.choices.filterNot { it.isNull }
        if (branches.none { isWide(it, scope) }) return call
        val float = branches.any { DatasetValueTypes.isFloat(it, scope) }
        val scale = branches.mapNotNull { DatasetValueTypes.decimalScale(it, scope) }.maxOrNull()
        return call.copy(
            arguments = call.arguments.map { argument ->
                when {
                    branches.none { it === argument } || !isWide(argument, scope) -> argument
                    float -> asDouble(argument, scope)
                    scale != null -> DatasetExpression.Call(DECIMAL, listOf(exactly(argument), digits(scale)))
                    else -> argument
                }
            },
        )
    }

    private fun digits(count: Int): DatasetExpression =
        DatasetExpression.Literal(DatasetExpression.Literal.Kind.NUMBER, count.toString())

    /** [expression], integer arithmetic, computed in 256 bits: every operand its operators compute with is converted. */
    private fun exact(expression: DatasetExpression, scope: RelationScope): DatasetExpression = when {
        expression is DatasetExpression.Binary && grows(expression) ->
            expression.copy(left = exact(expression.left, scope), right = exact(expression.right, scope))
        expression is DatasetExpression.Unary && grows(expression) ->
            expression.copy(operand = exact(expression.operand, scope))
        expression is DatasetExpression.Ref && DatasetValueTypes.isInt256(scope[expression].type) -> expression
        else -> DatasetExpression.Call(EXACT, listOf(exactly(widened(expression, scope))))
    }

    /** What a conversion takes for [expression]: ClickHouse reads a literal past 64 bits as a double, but not its text. */
    private fun exactly(expression: DatasetExpression): DatasetExpression =
        if (expression is DatasetExpression.Literal && (literalBits(expression) ?: 0) > NATIVE_BITS) {
            expression.copy(kind = DatasetExpression.Literal.Kind.STRING)
        } else {
            expression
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
            bits <= NATIVE_BITS -> if (sum) "Int128" else "Int64"
            bits <= WIDE_BITS && !sum -> "Int128"
            else -> "Int256"
        }
        return if (DatasetValueTypes.isNullable(expression, scope)) "Nullable($type)" else type
    }
}
