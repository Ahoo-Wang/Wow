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

package me.ahoo.wow.query.resolve

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.spec.Lowering
import me.ahoo.wow.query.spec.spec
import java.time.DateTimeException
import java.time.Instant

/**
 * Lowers relative time and derived operators. A relative-time filter reads its days in its
 * [resolved zone][RelativeTimeFilter.resolvedTimeZone], UTC when it names none: never the JVM's zone, so nodes in
 * different zones answer a filter alike. Its window's bounds are written as the field stores time, its [Temporal]: the
 * filter carries no encoding of its own. A bound the field cannot hold, past the instant's range, past a `Long` of its
 * epoch unit, or outside the years 1 to 9999 on a field kept as text, is the caller's value mismatch on the field,
 * never a server fault, a bound saturated to the end of the range or text that sorts as another year.
 */
@InternalWowApi
class FilterNormalizer {
    /**
     * Lowers one predicate to the operators backends implement, as its operator's
     * [lowering][me.ahoo.wow.query.spec.FilterOperatorSpec.lowering] states: a rewrite (`EQ`/`NE` of `null` to
     * `IS_NULL`/`IS_NOT_NULL`, the empty-string predicates to equality), or relative time to a range at [now], encoded
     * as [temporal], the field's encoding, stores time. Admission calls this with the encoding it resolved, so
     * lowering never looks a field up again; a relative-time filter is admitted only on a field that keeps time. On a
     * [date] field, a date or date-time string, a comparison is then compared at its millisecond ([DateOperands]). On
     * an [arrayValued] field, one that may hold an array, a window is one range, which one element lies in. A
     * window bound the field cannot hold is refused as a value mismatch on [logical], the field as the caller names it
     * (in an element scope, its whole path, where [expression] names it within the scope).
     */
    internal fun lower(
        expression: FilterExpression,
        now: Instant,
        temporal: Temporal?,
        logical: QueryField<*>,
        date: Boolean = false,
        arrayValued: Boolean = false,
    ): FilterExpression = when (val lowering = expression.spec.lowering) {
        null -> expression
        is Lowering.Rewrite -> lowering.lower(expression)
        Lowering.RelativeTime -> {
            val relative = expression as RelativeTimeFilter
            val resolved = checkNotNull(temporal) {
                "Admission resolves the temporal of a relative-time filter on [${relative.field.path}]."
            }
            try {
                TimeWindow.of(relative, now).on(relative.field, resolved, arrayValued)
            } catch (_: DateTimeException) {
                throw QueryViolation.ValueMismatch(logical).rejection()
            } catch (_: ArithmeticException) {
                throw QueryViolation.ValueMismatch(logical).rejection()
            }
        }
    }.let { if (date) DateOperands.lower(it) else it }

    private fun FilterExpression.isConstant(): Boolean = this === MatchAllFilter || this === MatchNoneFilter

    internal fun simplifyAnd(operands: List<FilterExpression>): FilterExpression {
        // Already simple (no constant, no nested AND): the common case keeps the list it was given.
        if (operands.size > 1 && operands.none { it.isConstant() || it is AndFilter }) {
            return AndFilter(operands)
        }
        val flattened = ArrayList<FilterExpression>(operands.size)
        operands.forEach { operand ->
            when {
                operand === MatchNoneFilter -> return MatchNoneFilter
                operand === MatchAllFilter -> Unit
                operand is AndFilter -> flattened.addAll(operand.operands)
                else -> flattened += operand
            }
        }
        return when (flattened.size) {
            0 -> MatchAllFilter
            1 -> flattened.first()
            else -> AndFilter(flattened)
        }
    }

    internal fun simplifyOr(operands: List<FilterExpression>): FilterExpression {
        if (operands.size > 1 && operands.none { it.isConstant() || it is OrFilter }) {
            return OrFilter(operands)
        }
        val flattened = ArrayList<FilterExpression>(operands.size)
        operands.forEach { operand ->
            when {
                operand === MatchAllFilter -> return MatchAllFilter
                operand === MatchNoneFilter -> Unit
                operand is OrFilter -> flattened.addAll(operand.operands)
                else -> flattened += operand
            }
        }
        return when (flattened.size) {
            0 -> MatchNoneFilter
            1 -> flattened.first()
            else -> OrFilter(flattened)
        }
    }

    internal fun simplifyNor(operands: List<FilterExpression>): FilterExpression {
        val filtered = ArrayList<FilterExpression>(operands.size)
        operands.forEach { operand ->
            when {
                operand === MatchAllFilter -> return MatchNoneFilter
                operand !== MatchNoneFilter -> filtered += operand
            }
        }
        return if (filtered.isEmpty()) MatchAllFilter else NorFilter(filtered)
    }
}

/** A logical filter of this one's kind over its operands, each mapped by [map]; null for a filter of another kind. */
internal inline fun FilterExpression.mapLogical(map: (FilterExpression) -> FilterExpression): FilterExpression? =
    when (this) {
        is AndFilter -> AndFilter(operands.map(map))
        is OrFilter -> OrFilter(operands.map(map))
        is NorFilter -> NorFilter(operands.map(map))
        else -> null
    }

/** The conditions this filter joins by `AND`, `OR` and `NOR`, in order: only itself when it is none of the three. */
internal fun FilterExpression.leaves(): List<FilterExpression> = when (this) {
    is AndFilter -> operands.flatMap { it.leaves() }
    is OrFilter -> operands.flatMap { it.leaves() }
    is NorFilter -> operands.flatMap { it.leaves() }
    else -> listOf(this)
}
