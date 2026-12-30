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

/**
 * The integer type ClickHouse 25.3 holds an expression over [scope] in, where [ExprTypes] tells the bits its value may
 * need: of the expression as a definition writes it ([written]), or as [DatasetSums] makes it.
 */
internal class HeldTypes(private val scope: RelationScope, private val written: Boolean) {
    private val types = ExprTypes(scope)

    /** Null when [expression] is no integer. A literal past 64 bits counts as the integer it is converted to. */
    fun of(expression: DatasetExpression): ExprType.Whole? = when (expression) {
        is DatasetExpression.Ref -> ofRef(expression)
        is DatasetExpression.Unary -> if (expression.operator == "-") {
            of(expression.operand)?.let { ExprType.Whole(if (it.signed) it.bits else grown(it.bits), signed = true) }
        } else {
            told(expression)
        }
        is DatasetExpression.Binary ->
            ofOperands(expression, expression.operator, expression.left, expression.right)
        is DatasetExpression.Call -> ofCall(expression)
        else -> told(expression)
    }

    private fun ofRef(ref: DatasetExpression.Ref): ExprType.Whole? {
        val resolved = scope[ref]
        val column = DatasetValueTypes.exprTypeOf(resolved.type).whole?.let(::rounded)
        val rollup = (resolved.relation as? Relation.Totals)?.rollup ?: return column
        val metric = rollup.metricByName(ref.column) ?: return column
        if (metric.function == DatasetRollupFunction.COUNT) return column
        val value = metric.expression ?: metric.ref ?: return column
        return ofTotal(value, rollup.innerScope, sum = metric.function == DatasetRollupFunction.SUM)
    }

    /** Of a rollup's total of [value] over [inner]. A [sum] as written has 64 bits at least. */
    private fun ofTotal(value: DatasetExpression, inner: RelationScope, sum: Boolean): ExprType.Whole? {
        val held = HeldTypes(inner, written)
        return when {
            written -> held.of(value)?.let { if (sum) it.copy(bits = maxOf(it.bits, ExprType.NATIVE_BITS)) else it }
            sum -> DatasetSums.totalOf(value, inner)
            else -> held.of(DatasetSums.widened(value, inner))
        }
    }

    /** Of [left] [operator] [right], the operands of [whole]. */
    private fun ofOperands(
        whole: DatasetExpression,
        operator: String,
        left: DatasetExpression,
        right: DatasetExpression,
    ): ExprType.Whole? {
        val first = of(left)
        val second = of(right)
        if (first == null || second == null) return told(whole)
        val bits = grown(maxOf(first.bits, second.bits))
        return when (operator) {
            "+", "*" -> ExprType.Whole(bits, first.signed || second.signed)
            "-" -> ExprType.Whole(bits, signed = true)
            // The sign of the dividend and the bits of the divisor.
            "%" -> ExprType.Whole(if (first.signed) grown(second.bits) else second.bits, first.signed)
            // The bits of the dividend.
            ExprTypes.INT_DIV -> ExprType.Whole(first.bits, first.signed || second.signed)
            else -> told(whole)
        }
    }

    private fun ofCall(call: DatasetExpression.Call): ExprType.Whole? {
        val first = call.arguments.firstOrNull()
        return when (call.function) {
            ExprTypes.INT_DIV -> if (call.arguments.size == 2) {
                ofOperands(call, call.function, call.arguments[0], call.arguments[1])
            } else {
                null
            }
            "abs" -> first?.let(::of)?.copy(signed = false)
            in DatasetValueTypes.ROUNDING, "nullIf" -> first?.let(::of)
            in ExprTypes.CHOOSING -> if (types.taken(call).whole == null) null else chosen(call)
            else -> told(call)
        }
    }

    /** The common type of the values the choice [call] may give, all integers or null. */
    private fun chosen(call: DatasetExpression.Call): ExprType.Whole {
        val held = types.given(call).mapNotNull(::of).distinct()
        held.singleOrNull()?.let { return it }
        // Of two 64-bit integers, one with a sign, `greatest` gives a UInt64 and `least` an Int64.
        if (call.function in COMPARING && call.arguments.size == 2 && held.all { it.bits == ExprType.NATIVE_BITS }) {
            return ExprType.Whole(ExprType.NATIVE_BITS, signed = call.function == "least")
        }
        val signed = held.filter { it.signed }.maxOfOrNull { it.bits } ?: 0
        val unsigned = held.filterNot { it.signed }.maxOfOrNull { it.bits } ?: 0
        return when {
            signed == 0 -> ExprType.Whole(unsigned, signed = false)
            unsigned < signed -> ExprType.Whole(signed, signed = true)
            else -> ExprType.Whole(minOf(unsigned * 2, ExprType.WIDEST_BITS), signed = true)
        }
    }

    /** What [ExprTypes] tells of [expression], in the narrowest type that has as many bits. */
    private fun told(expression: DatasetExpression): ExprType.Whole? = types.taken(expression).whole?.let(::rounded)

    private fun rounded(type: ExprType.Whole): ExprType.Whole =
        type.copy(bits = WIDTHS.firstOrNull { it >= type.bits } ?: ExprType.WIDEST_BITS)

    /** The bits ClickHouse gives the result of `+`, `-` and `*` of operands of [bits]: twice as many, up to 64. */
    private fun grown(bits: Int): Int = if (bits < ExprType.NATIVE_BITS) bits * 2 else bits

    private companion object {
        val WIDTHS = listOf(8, 16, 32, 64, 128, 256)

        /** The functions that choose by comparing what they are given. */
        val COMPARING = setOf("greatest", "least")
    }
}
