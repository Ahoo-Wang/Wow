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
import me.ahoo.wow.query.schema.epochAtOrAfter
import me.ahoo.wow.query.schema.epochOf
import me.ahoo.wow.query.schema.instantOf
import java.time.Instant

/**
 * A [predicate] on the date group's field, and what a PREVIOUS step [moved] it to, that a filter holds a record to or,
 * unless it [holds], holds it not to.
 */
internal class RangeCondition(val predicate: FieldPredicate, val moved: FieldPredicate, val holds: Boolean)

/** The [conditions] of one range of the date group's field: one a filter asks for, or one an `or` has [leftOut]. */
internal class FieldRange(val conditions: List<RangeCondition>, val leftOut: Boolean = false)

/** Whether this is an `or` or a `nor` of conditions on [field] alone. */
internal fun FilterExpression.isSetOn(field: QueryField<*>): Boolean {
    if (this !is OrFilter && this !is NorFilter) return false
    val operands = childFilters()
    return operands.isNotEmpty() && operands.all { it is FieldPredicate && it.field == field }
}

/**
 * The ranges this filter asks of [field], which it conditions only where a PREVIOUS step moves it, each condition by
 * its own in [moved], the filter the step made of this one: the range its AND joins, a `nor`'s conditions among them,
 * and, for each `or`, the range the `or` leaves out and that of each of its conditions.
 */
internal fun FilterExpression.rangesOn(field: QueryField<*>, moved: FilterExpression): List<FieldRange> {
    val joined = mutableListOf<RangeCondition>()
    val ranges = mutableListOf<FieldRange>()
    for ((asked, shifted) in conjuncts().zip(moved.conjuncts())) {
        if (asked is FieldPredicate && asked.field == field) {
            joined += RangeCondition(asked, shifted as FieldPredicate, holds = true)
        } else if (asked.isSetOn(field)) {
            if (asked is OrFilter) {
                ranges += FieldRange(asked.conditionsBeside(shifted, holds = false), leftOut = true)
                ranges += asked.conditionsBeside(shifted, holds = true).map { FieldRange(listOf(it)) }
            } else {
                joined += asked.conditionsBeside(shifted, holds = false)
            }
        }
    }
    return ranges + FieldRange(joined)
}

private fun FilterExpression.conjuncts(): List<FilterExpression> =
    if (this is AndFilter) operands.flatMap { it.conjuncts() } else listOf(this)

/** The conditions of this `or` or `nor`, each beside its own in [moved]. */
private fun FilterExpression.conditionsBeside(moved: FilterExpression, holds: Boolean): List<RangeCondition> =
    childFilters().zip(moved.childFilters()).map { (asked, shifted) ->
        RangeCondition(asked as FieldPredicate, shifted as FieldPredicate, holds)
    }

/**
 * Which ranges a PREVIOUS step may move, on a field that keeps time as [temporal], judged by the bounds they moved to:
 * two bounds that had counts between them may meet, and what a bucket compares with may lie past one of them. The
 * earlier period would silently be empty, all of it or for that bucket.
 */
internal class PreviousRanges(
    temporal: Temporal?,
    /** The window of the relative-time filter a condition was lowered from, by the node of its field. */
    private val windowOf: (QueryField<*>) -> TimeWindow?,
    /** An instant moved back by the step, or null when that leaves the instants a date-time holds. */
    private val movedBack: (Instant) -> Instant?,
    /** Whether an instant is the first of its day that the field may hold. */
    private val startsDay: (Instant) -> Boolean,
    /** An instant and the moments beside it about which the step does not keep the order of time. */
    private val turnsBeside: (Instant) -> List<Instant>,
    /** The start of the bucket the step reaches from an instant's own, and the next one's; null where any will do. */
    private val bucketReached: (Instant) -> Pair<Instant, Instant>?,
) {
    private val unit: Temporal.Epoch = temporal as? Temporal.Epoch ?: EPOCH_MILLIS

    /**
     * Whether the bounds of [range] stay apart moved back, where they were ([stayApart]), and each bucket it holds a
     * count of reaches one the moved range reads ([readsWhatItReaches]). A `BETWEEN` that an `or` or a `nor` holds is
     * refused by the step where its moments cross, whether counts or text.
     */
    fun kept(range: FieldRange): Boolean {
        val (ends, starts) = range.conditions.flatMap(::cutsOf).partition { it.upper }
        return starts.all { start -> ends.all { end -> stayApart(start, end, range.leftOut) } } &&
            (range.leftOut || readsWhatItReaches(starts, ends))
    }

    /**
     * One bound of a range, by the counts it parts: the range begins with the count [at] or, on its [upper] side, ends
     * before it, and [moved] is the same of the bound moved back. An end is [open] when the bound is the first moment
     * past the range, not the last in it. [window] is that of the relative-time filter it bounds, if any.
     */
    private class Cut(val at: Long, val moved: Long, val upper: Boolean, val open: Boolean, val window: TimeWindow?)

    /**
     * Whether [start] and [end] do not meet moved back, unless they did before. Noon of March 29th and noon of the 30th
     * do a month back, both at noon of February 28th, and so do the bounds of an `or` that leaves out March 28th alone,
     * as the day after it moves to February 28th too. An [open][Cut.open] end may move past the last day of the earlier
     * month, which several days of the range then reach. A range that starts within a day holds that last day only in
     * part, so there the end counts by its local time: March 29th from noon to the end of the 30th is refused, and the
     * 29th and the 30th whole are kept. The step has judged the two bounds of one window by their moments.
     */
    private fun stayApart(start: Cut, end: Cut, leftOut: Boolean): Boolean {
        if (start.at >= end.at) return true
        if (start.window != null && start.window === end.window) return true
        if (start.moved >= end.moved) return false
        val wholeDays = unit.instantOf(start.at)?.let(startsDay) != false
        if (leftOut || !end.open || wholeDays) return true
        val earlierEnd = unit.instantOf(end.at)?.let(movedBack) ?: return false
        return unit.instantOf(start.moved)?.isBefore(earlierEnd) == true
    }

    /**
     * Whether each bucket the range from [starts] to [ends] holds a count of reaches one that the moved range reads a
     * count of. A step does not keep the order of time everywhere. By the hour, a range to 06:00 on March 30th moves a
     * month back to one to 06:00 on February 28th, whose later hours those of March 28th and 29th compare with. It
     * strays about the [turnsBeside] a bound, so the counts there tell of all the others.
     */
    private fun readsWhatItReaches(starts: List<Cut>, ends: List<Cut>): Boolean {
        val first = starts.maxOfOrNull { it.at }
        val past = ends.minOfOrNull { it.at }
        val held = (first ?: Long.MIN_VALUE) until (past ?: Long.MAX_VALUE)
        val movedFirst = starts.maxOfOrNull { it.moved } ?: Long.MIN_VALUE
        val movedPast = ends.minOfOrNull { it.moved } ?: Long.MAX_VALUE
        // Only the bounds of one relative window meet here, about a day that holds no count of the field's unit.
        if (movedFirst >= movedPast) return true
        // A range of one count, as each value of a date's `in` is, holds no other for it to stray from.
        val counts = if (held.first == held.last) {
            listOf(held.first)
        } else {
            listOfNotNull(first, past).flatMap(::countsBeside)
        }
        return counts.all { it !in held || reads(movedFirst until movedPast, it) }
    }

    /** The counts on either side of [cut], and of each moment beside it about which the step turns. */
    private fun countsBeside(cut: Long): List<Long> {
        val moments = unit.instantOf(cut)?.let(turnsBeside).orEmpty()
        return moments.mapNotNull { unit.epochAtOrAfter(it) }.flatMap { listOf(it - 1, it) }
    }

    /** Whether [range] holds a count of the bucket the step reaches from that of [count], or that bucket has none. */
    private fun reads(range: LongRange, count: Long): Boolean {
        val (start, next) = unit.instantOf(count)?.let(bucketReached) ?: return true
        val first = unit.epochAtOrAfter(start) ?: return true
        val past = unit.epochAtOrAfter(next) ?: return true
        return first >= past || (first <= range.last && past > range.first)
    }

    /** The bounds [condition] sets its range; none where it is no range, or leaves one out between two bounds. */
    private fun cutsOf(condition: RangeCondition): List<Cut> {
        val asked = condition.predicate
        val moved = condition.moved
        val window = windowOf(asked.field)
        fun cut(at: Long?, movedTo: Long?, upper: Boolean, open: Boolean): List<Cut> =
            if (at == null || movedTo == null) emptyList() else listOf(Cut(at, movedTo, upper, open, window))
        if (asked is BetweenFilter && moved is BetweenFilter) {
            if (!condition.holds) return emptyList()
            return cut(countFrom(asked.lowerBound), countFrom(moved.lowerBound), upper = false, open = false) +
                cut(countPast(asked.upperBound), countPast(moved.upperBound), upper = true, open = window != null)
        }
        val begins = asked is GreaterThanFilter || asked is GreaterThanOrEqualFilter
        val open = asked is GreaterThanOrEqualFilter || asked is LessThanFilter
        return cut(cutOf(asked), cutOf(moved), upper = begins != condition.holds, open = open)
    }

    /** The first count on the later side of [predicate]'s bound; null when it has none. */
    private fun cutOf(predicate: FieldPredicate): Long? = when (predicate) {
        is GreaterThanFilter -> countPast(predicate.value)
        is GreaterThanOrEqualFilter -> countFrom(predicate.value)
        is LessThanFilter -> countFrom(predicate.value)
        is LessThanOrEqualFilter -> countPast(predicate.value)
        else -> null
    }

    /** The first count at [value] or after it. */
    private fun countFrom(value: Any?): Long? = momentOf(value, unit)?.let { unit.epochAtOrAfter(it) }

    /** The first count after [value]. */
    private fun countPast(value: Any?): Long? =
        momentOf(value, unit)?.let { unit.epochOf(it) }?.takeIf { it < Long.MAX_VALUE }?.inc()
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
