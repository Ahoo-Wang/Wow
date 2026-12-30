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

package me.ahoo.wow.query.aggregation

import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.resolve.TimeWindow
import me.ahoo.wow.query.resolve.integralLong
import me.ahoo.wow.query.schema.EPOCH_MILLIS
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.instantOf
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** A [predicate] on the date group's field that a filter holds a record to or, unless it [holds], holds it not to. */
internal class RangeCondition(val predicate: FieldPredicate, val holds: Boolean)

/** Whether this is an `or` or a `nor` of conditions on [field] alone. */
internal fun FilterExpression.isSetOn(field: QueryField<*>): Boolean {
    if (this !is OrFilter && this !is NorFilter) return false
    val operands = childFilters()
    return operands.isNotEmpty() && operands.all { it is FieldPredicate && it.field == field }
}

/**
 * The conditions that make up each range this filter asks of [field], which it conditions only where a PREVIOUS step
 * moves it: those its AND joins, a `nor`'s among them, and, for each `or`, those of the range the `or` leaves out.
 */
internal fun FilterExpression.rangesOn(field: QueryField<*>): List<List<RangeCondition>> {
    val conjuncts = conjuncts()
    val (either, neither) = conjuncts.filter { it.isSetOn(field) }.partition { it is OrFilter }
    val joined = conjuncts.filterIsInstance<FieldPredicate>().filter { it.field == field }.map {
        RangeCondition(
            it,
            true
        )
    }
    return either.map { it.excluded() } + listOf(joined + neither.flatMap { it.excluded() })
}

private fun FilterExpression.conjuncts(): List<FilterExpression> =
    if (this is AndFilter) operands.flatMap { it.conjuncts() } else listOf(this)

private fun FilterExpression.excluded(): List<RangeCondition> =
    childFilters().filterIsInstance<FieldPredicate>().map { RangeCondition(it, false) }

/**
 * Which ranges between two bounds a PREVIOUS step may move, on a field that keeps time as [temporal]. One bound alone
 * may be rounded to a count: every count beyond it is still in the range. Between two, a rounded bound silently adds a
 * count to the earlier period or takes one from it, up to the only one it had.
 */
internal class PreviousRanges(
    temporal: Temporal?,
    /** The window of the relative-time filter a condition was lowered from, by the node of its field. */
    private val windowOf: (QueryField<*>) -> TimeWindow?,
    /** An instant moved back by the step, or null when that leaves the instants a date-time holds. */
    private val movedBack: (Instant) -> Instant?,
    /** Whether a bound's value moved back is a count of the field's unit still. */
    private val landsOnCount: (Any?) -> Boolean,
) {
    private val unit: Temporal.Epoch = temporal as? Temporal.Epoch ?: EPOCH_MILLIS

    /**
     * Whether the range of [conditions] moved back is that range still. Its two bounds may not meet where they had not,
     * as the 30th's do a month back, both on February 28th. And in a unit longer than a second, on which a local day does
     * not begin, each bound the caller wrote must land on a count: which moment it was rounded from is not known. A
     * relative-time filter's is, so its bounds are those the filter would have had. A `BETWEEN` is refused by the step
     * where it would come to hold no count.
     */
    fun kept(conditions: List<RangeCondition>): Boolean {
        val (ends, starts) = conditions.flatMap(::boundsOf).partition { it.upper }
        if (starts.isEmpty() || ends.isEmpty()) return true
        return starts.all { start -> ends.all { end -> stayApart(start, end) } } &&
            (unit.timeUnit <= TimeUnit.SECONDS || conditions.all(::landsExactly))
    }

    /** One bound of a range: its moment, [at], which is in the range unless it is [open], and the side it is on. */
    private class Bound(val at: Instant, val upper: Boolean, val open: Boolean) {
        /** Whether a moment lies between this bound and [end]. */
        fun reaches(end: Bound): Boolean = at < end.at || at == end.at && !open && !end.open
    }

    private fun stayApart(start: Bound, end: Bound): Boolean {
        if (!start.reaches(end)) return true
        val movedStart = movedBack(start.at) ?: return false
        val movedEnd = movedBack(end.at) ?: return false
        return Bound(movedStart, start.upper, start.open).reaches(Bound(movedEnd, end.upper, end.open))
    }

    private fun boundsOf(condition: RangeCondition): List<Bound> {
        val holds = condition.holds
        val window = windowOf(condition.predicate.field)
        fun bound(moment: ZonedDateTime?, value: Any?, upper: Boolean, open: Boolean): List<Bound> =
            listOfNotNull((moment?.toInstant() ?: momentOf(value))?.let { Bound(it, upper, open) })
        return when (val predicate = condition.predicate) {
            is GreaterThanFilter -> bound(window?.start, predicate.value, upper = !holds, open = holds)
            is GreaterThanOrEqualFilter -> bound(window?.start, predicate.value, upper = !holds, open = !holds)
            is LessThanFilter -> bound(window?.end, predicate.value, upper = holds, open = holds)
            is LessThanOrEqualFilter -> bound(window?.end, predicate.value, upper = holds, open = !holds)
            is BetweenFilter -> if (holds) {
                bound(window?.start, predicate.lowerBound, upper = false, open = false) +
                    bound(window?.end, predicate.upperBound, upper = true, open = window != null)
            } else {
                emptyList()
            }
            else -> emptyList()
        }
    }

    /** The moment [value] stands for; null when it is none. */
    private fun momentOf(value: Any?): Instant? {
        val count = value.integralLong() ?: return value?.let(DateOperands::textOf)
            ?.let { parseInstant(it) ?: DateOperands.instantOf(it) }
        return unit.instantOf(count)
    }

    private fun landsExactly(condition: RangeCondition): Boolean {
        val value = when (val predicate = condition.predicate) {
            is GreaterThanFilter -> predicate.value
            is GreaterThanOrEqualFilter -> predicate.value
            is LessThanFilter -> predicate.value
            is LessThanOrEqualFilter -> predicate.value
            else -> return true
        }
        return windowOf(condition.predicate.field) != null || landsOnCount(value)
    }
}
