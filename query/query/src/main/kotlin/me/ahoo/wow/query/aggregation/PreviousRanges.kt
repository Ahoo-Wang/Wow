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
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.resolve.TimeWindow
import me.ahoo.wow.query.resolve.integralLong
import me.ahoo.wow.query.resolve.leaves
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
 * its own in [moved], the filter the step made of this one: for each `or`, the range the `or` leaves out and that of
 * each of its conditions, and, last, the range its AND joins, a `nor`'s conditions among them.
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
 * A set of a field's counts, as the [ranges] that hold them: in order, none of them empty, and between any two of them
 * a count the set does not hold.
 */
internal class Counts private constructor(val ranges: List<LongRange>) {
    /** The counts this set does not hold. */
    operator fun not(): Counts {
        val left = mutableListOf<LongRange>()
        var from = Long.MIN_VALUE
        for (range in ranges) {
            if (range.first > from) left += from until range.first
            if (range.last == Long.MAX_VALUE) return Counts(left)
            from = range.last + 1
        }
        left += from..Long.MAX_VALUE
        return Counts(left)
    }

    /** The first count of [range] this set holds; `null` when it holds none. */
    fun firstIn(range: LongRange): Long? {
        // Where the first of the ranges that does not end before [range] begins would be, as none compares as equal.
        val index = ranges.binarySearch { held -> if (held.last < range.first) -1 else 1 }.inv()
        val held = ranges.getOrNull(index) ?: return null
        return maxOf(held.first, range.first).takeIf { it <= range.last }
    }

    operator fun contains(count: Long): Boolean = firstIn(count..count) != null

    companion object {
        val NONE: Counts = Counts(emptyList())
        val EVERY: Counts = !NONE

        /** The counts of [ranges], given in any order. */
        fun of(ranges: List<LongRange>): Counts {
            val held = mutableListOf<LongRange>()
            for (range in ranges.filterNot { it.isEmpty() }.sortedBy { it.first }) {
                val last = held.lastOrNull()
                if (last == null || (last.last < Long.MAX_VALUE && last.last + 1 < range.first)) {
                    held += range
                } else {
                    held[held.lastIndex] = last.first..maxOf(last.last, range.last)
                }
            }
            return Counts(held)
        }

        /** The counts any of [sets] holds. */
        fun any(sets: List<Counts>): Counts = of(sets.flatMap { it.ranges })

        /** The counts every one of [sets] holds. */
        fun all(sets: List<Counts>): Counts = !any(sets.map { !it })
    }
}

/**
 * Which filters a PREVIOUS [step] may move, on its date group's [field], as the filter names it, which keeps time as
 * `temporal`. A filter, and the one it moved to, is judged as the set of the counts it holds a record to ([Counts]),
 * whatever conditions write it. A bucket may compare with one that the moved filter leaves out or ends before, and two
 * bounds that had counts between them may meet: the earlier period would silently be empty, all of it or for a bucket.
 */
internal class PreviousRanges(
    private val step: PreviousStep,
    private val field: QueryField<*>,
    temporal: Temporal?,
    /** The window of the relative-time filter a condition was lowered from, by the node of its field. */
    private val windowOf: (QueryField<*>) -> TimeWindow?,
) {
    private val unit: Temporal.Epoch = temporal as? Temporal.Epoch ?: EPOCH_MILLIS

    /**
     * Whether [filter], which the step moved to [moved], reads its earlier period: the bounds of what it asks for stay
     * apart ([staysApart], [boundsStayApart]), and each bucket it holds a count of reaches one that [moved] reads a
     * count of ([readsWhatItReaches]). A `BETWEEN` that an `or` or a `nor` holds is refused by the step where its
     * moments cross, whether counts or text.
     */
    fun kept(filter: FilterExpression, moved: FilterExpression): Boolean {
        val ranges = filter.rangesOn(field, moved)
        if (!ranges.all { staysApart(it) }) return false
        // The last range is the one the AND joins, so a window that asks for no count a period before leaves it none.
        if (losesItsWindow(ranges.last())) return true
        val asked = countsOf(filter)
        val bounds = ranges.filterNot { it.leftOut }.flatMap { cutsOf(it) }
        return boundsStayApart(asked, bounds) && readsWhatItReaches(filter, asked, countsOf(moved))
    }

    /**
     * One bound of a range, by the counts it parts: the range begins with the count [at] or, on its [upper] side, ends
     * before it, and [moved] is the same of the bound moved back. An end is [open] when the bound is the first moment
     * past the range, not the last in it. [window] is that of the relative-time filter it bounds, if any.
     */
    private class Cut(val at: Long, val moved: Long, val upper: Boolean, val open: Boolean, val window: TimeWindow?)

    /** Whether the bounds of [range] stay apart moved back, where they were ([stayApart]). */
    private fun staysApart(range: FieldRange): Boolean {
        val (ends, starts) = cutsOf(range).partition { it.upper }
        return starts.all { start -> ends.all { end -> stayApart(start, end, range.leftOut) } }
    }

    /**
     * Whether those of [bounds] that one range of [asked] lies between stay apart, though an `or` holds one of them and
     * the AND beside it the other. Until March 28th or from noon of the 29th, and before 06:00 on the 30th, asks for a
     * range from the 29th to the 30th whose ends cross a month back.
     */
    private fun boundsStayApart(asked: Counts, bounds: List<Cut>): Boolean {
        val (ends, starts) = bounds.partition { it.upper }
        val startsAt = starts.groupBy { it.at }
        // By the last count before the end, as a range names it.
        val endsAt = ends.groupBy { it.at - 1 }
        return asked.ranges.all { range ->
            val until = endsAt[range.last].orEmpty()
            startsAt[range.first].orEmpty().all { start -> until.all { end -> stayApart(start, end, leftOut = false) } }
        }
    }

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
        val wholeDays = unit.instantOf(start.at)?.let { step.startsDay(it, unit) } != false
        if (leftOut || !end.open || wholeDays) return true
        val earlierEnd = unit.instantOf(end.at)?.let { step.movedBack(it) } ?: return false
        return unit.instantOf(start.moved)?.isBefore(earlierEnd) == true
    }

    /** Whether a relative window bounds [range] and holds no count moved back, as a day may hold none of the unit. */
    private fun losesItsWindow(range: FieldRange): Boolean {
        val (ends, starts) = cutsOf(range).filter { it.window != null }.partition { it.upper }
        return starts.any { start -> ends.any { end -> start.window === end.window && start.moved >= end.moved } }
    }

    /**
     * Whether each bucket that [asked], the counts of [filter], holds a count of reaches one that [read], those of the
     * moved filter, holds a count of. A step does not keep the order of time everywhere. By the hour, a range to 06:00
     * on March 30th moves a month back to one to 06:00 on February 28th, whose later hours those of March 28th and 29th
     * compare with; and all but March 28th moves to all but February 28th, which the 29th, 30th and 31st compare with.
     * Along months, a range from March 29th moves to one from the end of February, of which March then reads nothing.
     *
     * A bucket strays only about the [turns][PreviousStep.turnsBeside] beside a count at which a condition begins or
     * ends to hold, so those there tell of all the others. Each is judged by a count it holds, not by its start: where
     * clocks go back within an hour, that hour's bucket goes on after the next one's.
     */
    private fun readsWhatItReaches(filter: FilterExpression, asked: Counts, read: Counts): Boolean {
        val turns = hashSetOf<Instant>()
        for (edge in edgesOf(filter)) unit.instantOf(edge)?.let { turns += step.turnsBeside(it) }
        val counts = hashSetOf<Long>()
        for (count in turns.mapNotNull { unit.epochAtOrAfter(it) }) {
            counts += listOf(count - 1, count).filter { it in asked }
        }
        for (bucket in turns.flatMap { step.bucketsBeside(it) }.distinct()) {
            countsIn(bucket)?.let { asked.firstIn(it) }?.let { counts += it }
        }
        return counts.all { count -> readsWhatReaches(count, read) }
    }

    /** Whether [read] holds a count of the bucket the step reaches from that of [count], or that bucket has none. */
    private fun readsWhatReaches(count: Long, read: Counts): Boolean {
        val reached = unit.instantOf(count)?.let { step.bucketReached(it) }?.let { countsIn(it) } ?: return true
        return reached.isEmpty() || read.firstIn(reached) != null
    }

    /** The counts of [bucket], from its start until the next one's; `null` where a Long does not hold them. */
    private fun countsIn(bucket: Pair<Instant, Instant>): LongRange? {
        val first = unit.epochAtOrAfter(bucket.first) ?: return null
        val past = unit.epochAtOrAfter(bucket.second) ?: return null
        return first until past
    }

    /** The counts [filter] holds a record's field to. A condition on another field leaves none of them out. */
    private fun countsOf(filter: FilterExpression): Counts = when {
        filter is AndFilter -> Counts.all(filter.operands.map { countsOf(it) })
        filter.isSetOn(field) -> {
            val held = Counts.any(filter.childFilters().map { countsOf(it) })
            if (filter is NorFilter) !held else held
        }
        filter is FieldPredicate && filter.field == field -> countsMeeting(filter)
        else -> Counts.EVERY
    }

    /** The counts that meet [predicate]. A record without a value is in no bucket: none of them meets its absence. */
    private fun countsMeeting(predicate: FieldPredicate): Counts = when (predicate) {
        is EqualFilter, is InFilter -> countsAt(predicate.comparedValues())
        is NotEqualFilter, is NotInFilter -> !countsAt(predicate.comparedValues())
        is GreaterThanFilter, is GreaterThanOrEqualFilter -> countsFrom(cutOf(predicate))
        is LessThanFilter, is LessThanOrEqualFilter -> !countsFrom(cutOf(predicate))
        is BetweenFilter -> Counts.all(
            listOf(countsFrom(countFrom(predicate.lowerBound)), !countsFrom(countPast(predicate.upperBound))),
        )
        is IsNullFilter, is NotExistsFilter -> Counts.NONE
        else -> Counts.EVERY
    }

    private fun countsAt(values: List<Any?>): Counts =
        Counts.of(values.mapNotNull { countAt(it) }.map { it..it })

    private fun countsFrom(first: Long?): Counts =
        if (first == null) Counts.NONE else Counts.of(listOf(first..Long.MAX_VALUE))

    /** The counts at which a condition of [filter] on the field begins or ends to hold. */
    private fun edgesOf(filter: FilterExpression): Set<Long> {
        val edges = hashSetOf<Long>()
        for (predicate in filter.leaves()) {
            if (predicate !is FieldPredicate || predicate.field != field) continue
            if (predicate is BetweenFilter) {
                edges += listOfNotNull(countFrom(predicate.lowerBound), countPast(predicate.upperBound))
            } else {
                edges += listOfNotNull(cutOf(predicate))
                edges += predicate.comparedValues().flatMap { listOfNotNull(countAt(it), countPast(it)) }
            }
        }
        return edges
    }

    private fun cutsOf(range: FieldRange): List<Cut> = range.conditions.flatMap { cutsOf(it) }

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

    /** The count [value] compares at. */
    private fun countAt(value: Any?): Long? = momentOf(value, unit)?.let { unit.epochOf(it) }

    /** The first count at [value] or after it. */
    private fun countFrom(value: Any?): Long? = momentOf(value, unit)?.let { unit.epochAtOrAfter(it) }

    /** The first count after [value]. */
    private fun countPast(value: Any?): Long? = countAt(value)?.takeIf { it < Long.MAX_VALUE }?.inc()
}

/** The values this predicate compares a field with for equality; none where it asks for a range, or for presence. */
private fun FieldPredicate.comparedValues(): List<Any?> = when (this) {
    is EqualFilter -> listOf(value)
    is NotEqualFilter -> listOf(value)
    is InFilter -> values
    is NotInFilter -> values
    else -> emptyList()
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
