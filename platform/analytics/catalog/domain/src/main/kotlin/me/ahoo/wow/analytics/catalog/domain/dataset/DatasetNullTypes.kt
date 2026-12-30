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
 * Which expressions over [scope] ClickHouse gives a type that holds no null, as [DatasetCompiler] renders them.
 * [DatasetValueTypes.isNullable] takes whatever is computed for one that may be null, so that a predicate keeps its
 * rows; asked by [ExprTypes.given], it would have an exact integer converted to a double no row is given.
 *
 * It is the type that counts, not whether a row has a null: ClickHouse takes what comes after a value of a type that
 * holds one, and has no common type of an integer of more than 64 bits and a double (`Code: 386`).
 */
internal class DatasetNullTypes(private val scope: RelationScope) {
    /** Whether the type of [expression] holds no null. */
    fun neverNull(expression: DatasetExpression): Boolean = when (expression) {
        is DatasetExpression.Ref -> ofRef(expression)
        is DatasetExpression.Literal -> !expression.isNull
        is DatasetExpression.IsNull -> true
        is DatasetExpression.Unary -> expression.operator == "NOT" || neverNull(expression.operand)
        is DatasetExpression.Binary -> ofBinary(expression)
        is DatasetExpression.In -> ofIn(expression)
        is DatasetExpression.Between ->
            neverNull(expression.operand) && neverNull(expression.lower) && neverNull(expression.upper)
        is DatasetExpression.Call -> ofCall(expression)
    }

    /** A rollup's total of an expression holds a null where the expression does, or where a `LEFT JOIN` finds no group. */
    private fun ofRef(ref: DatasetExpression.Ref): Boolean {
        val resolved = scope[ref]
        val totals = resolved.relation as? Relation.Totals ?: return !resolved.nullable
        val metric = totals.rollup.metricByName(ref.column)?.takeIf { it.function != DatasetRollupFunction.COUNT }
        val value = metric?.expression ?: return !resolved.nullable
        return !scope.isLeftJoined(ref.alias) && DatasetNullTypes(totals.rollup.innerScope).neverNull(value)
    }

    /** `= null` and `!= null` ask `IS NULL`, and `!=` keeps the rows of a null ([keepsNull]). */
    private fun ofBinary(binary: DatasetExpression.Binary): Boolean =
        binary.asIsNull() != null ||
            neverNull(binary.left) && neverNull(binary.right) ||
            binary.operator == "!=" && keepsNull(listOf(binary.left, binary.right))

    /** A `Dynamic` is looked for by `arrayExists`, and `not in` keeps the rows of a null ([keepsNull]). */
    private fun ofIn(expression: DatasetExpression.In): Boolean =
        DatasetValueTypes.isDynamic(expression.operand, scope) ||
            neverNull(expression.operand) && expression.values.all(::neverNull) ||
            expression.negated && keepsNull(listOf(expression.operand))

    /**
     * Whether a predicate that keeps the rows where one of [operands] is null does so by an `ifNull`, whose type holds
     * none. Of a reference alone it is `(predicate OR isNull(reference))`: true or false in every row, and still
     * `Nullable(UInt8)`, as ClickHouse types an `OR` by its operands.
     */
    private fun keepsNull(operands: List<DatasetExpression>): Boolean {
        val nullable = operands.filter { DatasetValueTypes.isNullable(it, scope) }
        return nullable.isNotEmpty() && nullable.singleOrNull() !is DatasetExpression.Ref
    }

    private fun ofCall(call: DatasetExpression.Call): Boolean = when (call.function) {
        "nullIf" -> false
        "isNull", "isNotNull" -> true
        "ifNull", "coalesce" -> call.arguments.any(::neverNull)
        // A condition that is null does not hold: it chooses, and gives the choice no null.
        "if", "multiIf" -> call.choices.all(::neverNull)
        else -> call.arguments.all(::neverNull)
    }
}
