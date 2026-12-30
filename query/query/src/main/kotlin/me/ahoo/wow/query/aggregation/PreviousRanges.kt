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
 * Which ranges between two bounds a PREVIOUS step may move, on a field that keeps time as [temporal], once the step moved
 * each bound: two that had records between them may meet, and the earlier period would silently be empty.
 */
internal class PreviousRanges(
    temporal: Temporal?,
    /** The window of the relative-time filter a condition was lowered from, by the node of its field. */
    private val windowOf: (QueryField<*>) -> TimeWindow?,
    /** An instant moved back by the step, or null when that leaves the instants a date-time holds. */
    private val movedBack: (Instant) -> Instant?,
    /** The end of a range, which the range leaves out, moved back by the step, or null as [movedBack] is. */
    private val movedEnd: (Instant) -> Instant?,
    /** Whether an instant is the first of its day that the field may hold. */
    private val startsDay: (Instant) -> Boolean,
) {
    private val unit: Temporal.Epoch = temporal as? Temporal.Epoch ?: EPOCH_MILLIS

    /**
     * Whether the two bounds of the range of [conditions] stay apart moved back, where they were: noon of March 29th and
     * noon of the 30th do not a month back, both at noon of February 28th. A range with one bound is always kept, and a
     * `BETWEEN` that an `or` or a `nor` holds is refused by the step where its moments cross, whether counts or text.
     */
    fun kept(conditions: List<RangeCondition>): Boolean {
        val (ends, starts) = conditions.flatMap(::boundsOf).partition { it.upper }
        return starts.all { start -> ends.all { end -> stayApart(start, end) } }
    }

    /** One bound of a range: its moment, [at], which is in the range unless it is [open], and the side it is on. */
    private class Bound(val at: Instant, val upper: Boolean, val open: Boolean) {
        /** Whether a moment lies between this bound and [end]. */
        fun reaches(end: Bound): Boolean = at < end.at || at == end.at && !open && !end.open
    }

    /**
     * Whether [start] and [end] do not meet moved back, unless they did before. An [end] left out may move past the last
     * day of the earlier month ([movedEnd]), which several days of the range then reach. A range that starts within a day
     * holds that last day only in part, so there [end] counts by its local time: March 29th from noon to the end of the
     * 30th is refused, and the 29th and the 30th whole are kept.
     */
    private fun stayApart(start: Bound, end: Bound): Boolean {
        if (!start.reaches(end)) return true
        val earlierStart = movedBack(start.at) ?: return false
        val wholeDays = end.open && !start.open && startsDay(start.at)
        val earlierEnd = (if (wholeDays) movedEnd(end.at) else movedBack(end.at)) ?: return false
        return Bound(earlierStart, start.upper, start.open).reaches(Bound(earlierEnd, end.upper, end.open))
    }

    private fun boundsOf(condition: RangeCondition): List<Bound> {
        val holds = condition.holds
        val window = windowOf(condition.predicate.field)
        fun bound(moment: ZonedDateTime?, value: Any?, upper: Boolean, open: Boolean): List<Bound> =
            listOfNotNull((moment?.toInstant() ?: momentOf(value, unit))?.let { Bound(it, upper, open) })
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
}

/** The moment [value], a count of [unit] or a date's text, stands for; null when it is none. */
private fun momentOf(value: Any?, unit: Temporal.Epoch): Instant? {
    val count = value.integralLong() ?: return value?.let(DateOperands::textOf)
        ?.let { parseInstant(it) ?: DateOperands.instantOf(it) }
    return unit.instantOf(count)
}

/** Whether this range, its bounds counts of [unit] or a date's text, begins past its end, so that it holds no moment. */
internal fun BetweenFilter.holdsNoMoment(unit: Temporal.Epoch): Boolean {
    val lower = momentOf(lowerBound, unit) ?: return false
    val upper = momentOf(upperBound, unit) ?: return false
    return lower > upper
}
