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

import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.api.query.fields
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.resolve.TimeWindow
import me.ahoo.wow.query.resolve.integralLong
import me.ahoo.wow.query.resolve.leaves
import me.ahoo.wow.query.schema.EPOCH_MILLIS
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.epochAtOrAfter
import me.ahoo.wow.query.schema.epochOf
import me.ahoo.wow.query.schema.instantOf
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.time.temporal.TemporalUnit
import java.time.zone.ZoneOffsetTransition
import java.util.concurrent.TimeUnit

/*
 * The earlier periods PREVIOUS windows read: each distinct step moves the bucket keys and the range of its date group,
 * in the query's filter and in those of the metrics it reads, back together. A step along the buckets walks the histogram's own sequence of buckets ([DateBuckets]),
 * so across a daylight-saving transition it reaches the bucket before, never its own; a step of a period moves back on
 * the local wall clock (the same hour of the day before).
 */

/** One distinct step of the PREVIOUS windows of a query: the date group it steps along, and how far. */
internal data class PreviousStep(
    val along: AggregationGroup.DateHistogram,
    val shift: Int,
    val period: AggregationDateUnit?,
) {
    private val zone: ZoneId = ZoneId.of(along.effectiveTimeZone())
    private val buckets = DateBuckets(along.unit, zone)
    private val unit: TemporalUnit = (period ?: along.unit).temporalUnit()

    val field: QueryField<*>
        get() = checkNotNull(along.field)

    /**
     * The key of the bucket this step reaches from the bucket [key]: [shift] buckets before it, or the bucket that
     * holds the same local time [shift] [period]s before.
     */
    fun previousKey(key: Long): Long = bucketBefore(Instant.ofEpochMilli(key)).toEpochMilli()

    /** The start of the bucket this step reaches from the one that starts at [start]. */
    private fun bucketBefore(start: Instant): Instant =
        if (period == null) walkBack(start) else buckets.start(back(start))

    /** The start of the bucket [shift] buckets before the bucket that starts at [start]. */
    private fun walkBack(start: Instant): Instant = (1..shift).fold(start) { at, _ -> buckets.previous(at) }

    /** [instant] moved back by this step; `null` when that leaves the instants a date-time holds. */
    fun movedBack(instant: Instant): Instant? = heldOrNull { back(instant) }

    /**
     * The start of the bucket this step reaches from the one that holds [moment], and that of the next one; `null`
     * where that leaves the instants a date-time holds.
     */
    fun bucketReached(moment: Instant): Pair<Instant, Instant>? =
        heldOrNull { bucketFrom(bucketBefore(buckets.start(moment))) }

    /** The bucket that holds [moment], the one before it and the one after it, each as [bucketReached] gives one. */
    fun bucketsBeside(moment: Instant): List<Pair<Instant, Instant>> = heldOrNull {
        val own = buckets.start(moment)
        listOf(buckets.previous(own), own, buckets.next(own)).map { bucketFrom(it) }
    }.orEmpty()

    private fun bucketFrom(start: Instant): Pair<Instant, Instant> = start to buckets.next(start)

    /**
     * [at], and the moments about which this step may move a later moment before an earlier one, or both to one: those
     * beside it and beside its local time on each other day that reaches the same day, as noon of March 28th to 31st
     * reaches noon of February 28th. What a bucket longer than a day turns about, its own ends, [bucketsBeside] gives
     * for each: by the month, March 29th reaches the end of February, and March's bucket tells that it reads none of it.
     */
    fun turnsBeside(at: Instant): Set<Instant> =
        heldOrNull { daysAlike(at).flatMapTo(hashSetOf<Instant>()) { turnsOfDay(it) } }.orEmpty()

    /** [at], and its local time on each other day that this step moves to the day it moves [at]'s to. */
    private fun daysAlike(at: Instant): List<Instant> {
        if (period == null) return listOf(at)
        val own = at.atZone(zone).toLocalDateTime()
        val reached = dayBefore(own.toLocalDate())
        // The longest month has three days more than the shortest.
        return listOf(-3L, -2L, -1L, 1L, 2L, 3L).map { own.plusDays(it) }
            .filter { dayBefore(it.toLocalDate()) == reached }
            .map { it.atZone(zone).toInstant() } + at
    }

    /**
     * [at], and the moments beside it: the midnights around it, as March 29th starts over on the February 28th that the
     * 28th reaches; the zone's own transitions, one of which repeats an hour; and those of the day it reaches, where a
     * skipped hour moves on into the next.
     */
    private fun turnsOfDay(at: Instant): List<Instant> {
        val own = at.atZone(zone).toLocalDateTime()
        val moved = back(at)
        val reached = moved.atZone(zone).toLocalDateTime()
        val midnights = listOf(own.toLocalDate(), own.toLocalDate().plusDays(1))
            .map { it.atStartOfDay(zone).toInstant() }
        val skips = transitionsBeside(moved).filter { it.isGap }
            .map { own.plus(Duration.between(reached, it.dateTimeAfter)).atZone(zone).toInstant() }
        return midnights + skips + transitionsBeside(at).map { it.instant } + at
    }

    /** The last transition of the zone until [moment], and the first after it, where there are any. */
    private fun transitionsBeside(moment: Instant): List<ZoneOffsetTransition> =
        listOfNotNull(zone.rules.previousTransition(moment.plusNanos(1)), zone.rules.nextTransition(moment))

    /**
     * [instant] moved back by this step. Along the buckets: to the same wall-clock distance from the start of the bucket
     * [shift] buckets before its own, so a range bound moves as the bucket keys do, and no further than that bucket's
     * end: by the month, March 29th to 31st, which February lacks, reach its end, and no day of March, which April's
     * compare with ([stopsAtEnd]). By a [period]: to the same local time [shift] periods before (a time a transition
     * skips resolves forward, a repeated one to its earlier offset).
     */
    private fun back(instant: Instant): Instant {
        if (period != null) {
            return instant.atZone(zone).toLocalDateTime().minus(shift.toLong(), unit).atZone(zone).toInstant()
        }
        val own = buckets.start(instant)
        val reached = walkBack(own)
        val start = reached.atZone(zone)
        val distance = Duration.between(own.atZone(zone).toLocalDateTime(), instant.atZone(zone).toLocalDateTime())
        val moved = ZonedDateTime.ofLocal(start.toLocalDateTime().plus(distance), zone, start.offset).toInstant()
        return minOf(moved, buckets.next(reached))
    }

    /**
     * Whether [at], which [back] moves to [moved], has no counterpart: the bucket it reaches ends before, so [moved] is
     * that end, the first moment of the bucket after. By a [period] every moment has one.
     */
    private fun stopsAtEnd(at: Instant, moved: Instant): Boolean =
        period == null && bucketReached(at)?.second == moved

    /**
     * [at], an end of a relative-time filter's window, moved back by this step. By a [period], the start of a day moves
     * to the start of one, even of a day whose midnight a transition skips: the window holds whole days there too.
     */
    private fun back(at: ZonedDateTime): ZonedDateTime {
        val day = at.withZoneSameInstant(zone).toLocalDate()
        val startsDay = day.atStartOfDay(zone).toInstant() == at.toInstant()
        val moved = if (period != null && startsDay) {
            day.atStartOfDay().minus(shift.toLong(), unit).atZone(zone).toInstant()
        } else {
            back(at.toInstant())
        }
        return moved.atZone(at.zone)
    }

    /**
     * The end of the month [end] moves to, when [end] begins a day that month lacks; `null` when it does not.
     * March 29th, 30th and 31st all move to February 28th, which the range's own last day, the one before [end], then
     * reaches too ([previousKey]): the range leaves out the day of [end], not the 28th. Along weeks, an [end] that begins
     * one moves on to the end of the week its last one reaches, which that month may end within. An [end] within a day is
     * no such edge. It moves to the same local time, also of a 28th that whole days of the range reach.
     */
    private fun pastMonth(end: Instant, counts: Temporal.Epoch): Instant? {
        if (period == null || !startsDay(end, counts)) return null
        val day = end.atZone(zone).toLocalDate()
        // Every month has a first day.
        if (day.dayOfMonth == 1) return null
        val reached = dayBefore(day)
        if (reached != dayBefore(day.minusDays(1))) return null
        val monthEnd = reached.plusDays(1)
        val past = if (along.unit == AggregationDateUnit.WEEK && day.dayOfWeek == DayOfWeek.MONDAY) {
            maxOf(monthEnd, dayBefore(day.minusWeeks(1)).with(TemporalAdjusters.next(DayOfWeek.MONDAY)))
        } else {
            monthEnd
        }
        return past.atStartOfDay(zone).toInstant()
    }

    /** The day [shift] [period]s before [day], as [back] reaches it: the last of a month that has no such day. */
    private fun dayBefore(day: LocalDate): LocalDate = day.atStartOfDay().minus(shift.toLong(), unit).toLocalDate()

    /** Whether [at] is the first moment of its day that a field of [counts] may hold. */
    fun startsDay(at: Instant, counts: Temporal.Epoch): Boolean {
        val start = at.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant()
        return counts.epochAtOrAfter(start) == counts.epochAtOrAfter(at)
    }

    /**
     * Whether [window] moves back by its moments on a field of [counts], to be rounded where they land. In a unit longer
     * than a second only one in the group's own zone does: one of another zone's days, moved across a change of the
     * group zone's offset, may come to hold no count or one more. Its bounds then move as those the caller wrote.
     */
    private fun movesByMoments(window: TimeWindow, counts: Temporal.Epoch): Boolean =
        counts.timeUnit <= TimeUnit.SECONDS || window.zone.rules == zone.rules

    /**
     * [filter], the query's own or a metric's, with every condition on the date group's field moved back by this step, or `null` when
     * it cannot be: the field is conditioned outside the top-level AND (inside an `ELEMENT_MATCH` too), or by a value
     * that is not an instant [temporal] encodes or that moved back is none it can encode, as one is that lands between
     * two counts of its unit, or by one it equals or leaves out that the earlier bucket has no counterpart of
     * ([stopsAtEnd]), or by a range whose two bounds meet once moved back, or so that it holds a bucket whose earlier
     * one it then reads nothing of, past a bound or left out by a `ne`, a `not-in`, an `or` or a `nor`
     * ([PreviousRanges]). Admission refuses such a query ([QueryViolation.PreviousUnshiftable]).
     * [field] is the group's field as [filter] names it, from the root: of a group inside an expanded element its
     * absolute path, not the relative one the group names it by. [windowOf] answers the window of the relative-time
     * filter a condition was lowered from, by the node of its field: that window moves, not the bound rounded from it,
     * where it can ([movesByMoments]).
     */
    fun shift(
        filter: FilterExpression,
        temporal: Temporal?,
        field: QueryField<*> = this.field,
        windowOf: (QueryField<*>) -> TimeWindow? = { null },
    ): FilterExpression? {
        val moving = movingWindow(temporal, windowOf)
        val shifted = moved(filter, temporal, field, moving) ?: return null
        return shifted.takeIf { PreviousRanges(this, field, temporal, moving).kept(filter, it) }
    }

    /** The windows of [windowOf] that move by their moments ([movesByMoments]), on a field that is [temporal]. */
    private fun movingWindow(
        temporal: Temporal?,
        windowOf: (QueryField<*>) -> TimeWindow?,
    ): (QueryField<*>) -> TimeWindow? =
        { bound -> windowOf(bound)?.takeIf { movesByMoments(it, temporal.counts()) } }

    private fun moved(
        filter: FilterExpression,
        temporal: Temporal?,
        field: QueryField<*>,
        windowOf: (QueryField<*>) -> TimeWindow?,
    ): FilterExpression? {
        val operands = if (filter is AndFilter) filter.operands else listOf(filter)
        val shifted = operands.map { operand ->
            when {
                operand is FieldPredicate && operand.field == field ->
                    moved(operand, temporal, windowOf(operand.field), holds = true) ?: return null
                // An AND within the AND is the same one: the events model holds each body condition in its own.
                operand is AndFilter -> moved(operand, temporal, field, windowOf) ?: return null
                // A date's `in`, `ne` and `not-in`, lowered to its milliseconds' ranges (#10166).
                operand.isSetOn(field) -> movedSet(operand, temporal, windowOf) ?: return null
                operand.conditions(field) -> return null
                else -> operand
            }
        }
        return if (filter is AndFilter) AndFilter(shifted) else shifted.single()
    }

    /** [set], an `or` or a `nor` of conditions on the field, with each moved back; `null` when one cannot be. */
    private fun movedSet(
        set: FilterExpression,
        temporal: Temporal?,
        windowOf: (QueryField<*>) -> TimeWindow?,
    ): FilterExpression? {
        val shifted = set.childFilters().map {
            moved(it as FieldPredicate, temporal, windowOf(it.field), holds = set is OrFilter) ?: return null
        }
        return if (set is OrFilter) OrFilter(shifted) else NorFilter(shifted)
    }

    /**
     * The own filters of the metrics this step's windows of [query] read, by the metric's alias, each with its conditions
     * on the date group's field moved back as [shift] moves the query's; `null` when one cannot be. A metric names its
     * fields as the group does, in the innermost element, or at the root without one; a group of the root beside
     * elements has a field no metric's filter reaches. Another metric's filter is no concern of the earlier period's.
     *
     * A metric counts what meets its own filter and [root], the query's as the caller wrote it, so the two are judged
     * together as well, as one AND of them would be: each may move alone where nothing meets both a period before. Not
     * beside elements, of which [root] holds a record to any one, and the metric's filter counts each by its own.
     */
    fun shiftMetrics(
        query: AggregationQuery,
        temporal: Temporal?,
        windowOf: (QueryField<*>) -> TimeWindow? = { null },
        root: FilterExpression = MatchAllFilter,
    ): Map<String, FilterExpression>? {
        if (along.scope == AggregationGroupScope.ROOT && query.elements.isNotEmpty()) return emptyMap()
        val read = query.windows.filterIsInstance<DerivedExpression.Previous>().filter { of(query, it) == this }
            .mapTo(hashSetOf()) { it.metric }
        val joins = query.elements.isEmpty() && root.conditions(field)
        return query.metrics.filter { it.alias in read }.associate { metric ->
            val shifted = shift(metric.filter, temporal, windowOf = windowOf) ?: return null
            if (joins && metric.filter.conditions(field)) {
                val both = AndFilter(listOf(root, metric.filter))
                if (shift(both, temporal, windowOf = windowOf) == null) return null
            }
            metric.alias to shifted
        }
    }

    /**
     * [predicate], a bound of [window], as that of the window moved back: rounded where it lands, not before. `null` when
     * the window's ends meet there, as those of March 30th do a month back in a `nor`.
     */
    private fun movedBound(
        predicate: FieldPredicate,
        temporal: Temporal,
        window: TimeWindow,
        holds: Boolean,
    ): FilterExpression? = try {
        val start = window.start?.let { at ->
            val moved = back(at)
            // A window without an end leaves its start out, but none of the bucket past the one it stops at the end of.
            if (window.end == null && stopsAtEnd(at.toInstant(), moved.toInstant())) moved.minusNanos(1) else moved
        }
        val end = window.end?.let { at ->
            // A `nor` holds what lies past the window: its end is where that range begins.
            val past = if (holds) pastMonth(at.toInstant(), temporal.counts()) else null
            past?.atZone(at.zone) ?: back(at)
        }
        if (start != null && end != null && !start.isBefore(end)) {
            null
        } else {
            TimeWindow(start, end).on(predicate.field, temporal, arrayValued = predicate is BetweenFilter).leaves()
                .single { it.operator == predicate.operator }
        }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    /**
     * [predicate] moved back, by its [window] where it bounds one; `null` when it cannot be. The range [holds] what meets
     * it, or, in a `nor`, what does not: there `>=` ends the range, and `<` begins it.
     *
     * A range the caller begins past a value moves by the first one it holds, as `>=` that, or `<` that in a `nor`: one
     * past March 28th begins with the 29th, which a month back is February 28th, not the day past it.
     */
    @Suppress("CyclomaticComplexMethod") // One exhaustive table: each operator either moves its values or keeps none.
    private fun moved(
        predicate: FieldPredicate,
        temporal: Temporal?,
        window: TimeWindow?,
        holds: Boolean,
    ): FilterExpression? {
        if (window != null && temporal != null) return movedBound(predicate, temporal, window, holds)
        fun Any?.earlier(bound: Bound = Bound.VALUE): Any? = shiftValue(this, temporal, bound)
        fun List<Any?>.eachEarlier(): List<Any?>? = map { it.earlier() ?: return null }
        return when (predicate) {
            is EqualFilter -> predicate.value.earlier()?.let { predicate.copy(value = it) }
            is NotEqualFilter -> predicate.value.earlier()?.let { predicate.copy(value = it) }
            is GreaterThanFilter -> if (holds) {
                predicate.value.earlier(Bound.AFTER)?.let { GreaterThanOrEqualFilter(predicate.field, it) }
            } else {
                predicate.value.earlier(Bound.LAST)?.let { predicate.copy(value = it) }
            }
            is GreaterThanOrEqualFilter ->
                predicate.value.earlier(if (holds) Bound.FIRST else Bound.END)?.let { predicate.copy(value = it) }
            is LessThanFilter ->
                predicate.value.earlier(if (holds) Bound.END else Bound.FIRST)?.let { predicate.copy(value = it) }
            is LessThanOrEqualFilter -> if (holds) {
                predicate.value.earlier(Bound.LAST)?.let { predicate.copy(value = it) }
            } else {
                predicate.value.earlier(Bound.AFTER)?.let { LessThanFilter(predicate.field, it) }
            }
            is InFilter -> predicate.values.eachEarlier()?.let { predicate.copy(values = it) }
            is NotInFilter -> predicate.values.eachEarlier()?.let { predicate.copy(values = it) }
            is BetweenFilter -> {
                val lower = predicate.lowerBound.earlier(Bound.FIRST) ?: return null
                val upper = predicate.upperBound.earlier(Bound.LAST) ?: return null
                val counts = temporal.counts()
                // Its ends may cross on the way, as noon of March 29th and the morning of the 30th do a month back.
                predicate.copy(lowerBound = lower, upperBound = upper)
                    .takeUnless { it.holdsNoMoment(counts) && !predicate.holdsNoMoment(counts) }
            }
            // Presence holds in every period alike.
            is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter -> predicate
            else -> null
        }
    }

    /**
     * [value] moved back by this step, in its own encoding; `null` when it is not an instant, or moved back is no
     * instant (before [Instant.MIN]) or no epoch of its unit: below a Long, or between two counts. A step across a change
     * of the zone's offset lands there in a unit longer than the change, such as a day, and which moment the caller meant
     * by the count is not known, so neither count beside it is taken. [bound] says what [value] is to its condition: the
     * count, or a date's millisecond, [AFTER][Bound.AFTER] it is to move, the last of which has none; the
     * [END][Bound.END] of a range that begins a day the earlier month lacks moves to the end of that month
     * ([pastMonth]); and one the earlier bucket has no counterpart of moves to that bucket's end, or not at all
     * ([Bound.atEnd]).
     */
    private fun shiftValue(value: Any?, temporal: Temporal?, bound: Bound): Any? {
        val own = value.integralLong() ?: return value?.let(DateOperands::textOf)?.let { shiftText(it, bound) }
        return shiftCount(own, temporal.counts(), bound)
    }

    private fun shiftCount(own: Long, counts: Temporal.Epoch, bound: Bound): Long? {
        if (bound == Bound.AFTER && own == Long.MAX_VALUE) return null
        val at = counts.instantOf(if (bound == Bound.AFTER) own + 1 else own) ?: return null
        val moved = movedBack(at) ?: return null
        // A bucket or a month may end between two counts, as it does where no local day begins at one: the next is past
        // its end, and the one before that its last.
        if (stopsAtEnd(at, moved)) return counts.epochAtOrAfter(moved)?.let { bound.atEnd(it, last = it - 1) }
        val earlier = counts.epochOf(moved)?.takeIf { counts.instantOf(it) == moved } ?: return null
        val monthEnd = if (bound == Bound.END) pastMonth(at, counts) else null
        return monthEnd?.let { counts.epochAtOrAfter(it) } ?: earlier
    }

    /**
     * An ISO-8601 instant, offset date-time, local date-time or date moved back as the instant every reader reads it
     * as ([parseInstant]: one without an offset at UTC), so its spellings of one instant move alike (#6390). It keeps
     * the form it came in: an offset date-time its offset, one without an offset its UTC wall clock, and a date stays
     * a date while the instant it reaches is a midnight at UTC, else becomes that instant's date-time. In a form that only
     * admission reads ([DateOperands]), it becomes the instant's text at UTC. [bound] is as [shiftValue] has it: a date
     * compares at its millisecond, and the last moment before a bucket's end is written as admission writes a
     * millisecond's last, a nanosecond before the next.
     */
    private fun shiftText(text: String, bound: Bound): String? {
        // Admission gives a metric's operand in a form read here; a filter that was not admitted may hold another.
        val instant = parseInstant(text)
            ?: return DateOperands.instantOf(text)?.let { earlierText(it, bound) }?.toString()
        val moved = earlierText(instant, bound) ?: return null
        val time = text.indexOf('T')
        return try {
            when {
                text.endsWith("Z") && time >= 0 -> moved.toString()
                time >= 0 && (text.lastIndexOf('+') > time || text.lastIndexOf('-') > time) ->
                    moved.atOffset(OffsetDateTime.parse(text).offset).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                else -> {
                    val wallClock = LocalDateTime.ofInstant(moved, ZoneOffset.UTC)
                    if (time < 0 && wallClock.toLocalTime() == LocalTime.MIDNIGHT) {
                        wallClock.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
                    } else {
                        wallClock.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    }
                }
            }
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun earlierText(at: Instant, bound: Bound): Instant? {
        val own = heldOrNull { if (bound == Bound.AFTER) at.truncatedTo(ChronoUnit.MILLIS).plusMillis(1) else at }
            ?: return null
        val moved = movedBack(own) ?: return null
        if (stopsAtEnd(own, moved)) return bound.atEnd(moved, last = moved.minusNanos(1))
        val monthEnd = if (bound == Bound.END) pastMonth(own, EPOCH_MILLIS) else null
        return monthEnd ?: moved
    }

    companion object {
        /** The step of [window], a PREVIOUS window of [query]. */
        fun of(query: AggregationQuery, window: DerivedExpression.Previous): PreviousStep = PreviousStep(
            query.groupBy.first { it.alias == window.along } as AggregationGroup.DateHistogram,
            window.shift,
            window.period,
        )

        /** The distinct steps of the PREVIOUS windows of [query]. */
        fun of(query: AggregationQuery): List<PreviousStep> =
            query.windows.filterIsInstance<DerivedExpression.Previous>().map { of(query, it) }.distinct()
    }
}

/** What a value is to the condition it is written in, which says which moment moves for it, and where to. */
private enum class Bound {
    /** One the condition compares for equality, to hold it or to leave it out. */
    VALUE,

    /** The first a range holds. */
    FIRST,

    /** The one a range begins after: the next one moves, the first the range holds. */
    AFTER,

    /** The last a range holds. */
    LAST,

    /** The first past a range. */
    END;

    /**
     * Where a value without a counterpart moves, its earlier bucket ending before: a bound to that [end], where the next
     * bucket begins, or, where the range holds its bound, to the [last] before it. A [VALUE] has nowhere: `null`.
     */
    fun <T : Any> atEnd(end: T, last: T): T? = when (this) {
        VALUE -> null
        LAST -> last
        FIRST, AFTER, END -> end
    }
}

/** What [answer] gives; `null` where it leaves the instants a date-time holds. */
private inline fun <T : Any> heldOrNull(answer: () -> T): T? = try {
    answer()
} catch (_: DateTimeException) {
    null
}

/** The counts of a field that keeps time so: an epoch's own, else milliseconds, at which a date is compared. */
private fun Temporal?.counts(): Temporal.Epoch = this as? Temporal.Epoch ?: EPOCH_MILLIS

/**
 * Whether this filter conditions the value of [field] anywhere, inside an ELEMENT_MATCH over a container of it included;
 * both are named from the same scope. Its presence is no condition on its value: it holds in every period alike.
 */
internal fun FilterExpression.conditions(field: QueryField<*>): Boolean = when (this) {
    is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter -> false
    is ElementMatchFilter -> this.field == field || field.relativeTo(this.field)?.let(predicate::conditions) == true
    is FieldPredicate -> this.field == field
    is ExpressionFilter -> field in expression.fields
    is SearchFilter -> field in fields
    else -> childFilters().any { it.conditions(field) }
}

/** This metric with [filter] as its own; a derived one has none. */
internal fun AggregationMetric.withFilter(filter: FilterExpression): AggregationMetric = when (this) {
    is AggregationMetric.Count -> copy(filter = filter)
    is AggregationMetric.Any -> copy(filter = filter)
    is AggregationMetric.Numeric -> copy(filter = filter)
    is AggregationMetric.Percentile -> copy(filter = filter)
    is AggregationMetric.DistinctCount -> copy(filter = filter)
    is AggregationMetric.First -> copy(filter = filter)
    is AggregationMetric.Last -> copy(filter = filter)
    is AggregationMetric.Derived -> this
}

private fun AggregationDateUnit.temporalUnit(): TemporalUnit = when (this) {
    AggregationDateUnit.YEAR -> ChronoUnit.YEARS
    AggregationDateUnit.QUARTER -> IsoFields.QUARTER_YEARS
    AggregationDateUnit.MONTH -> ChronoUnit.MONTHS
    AggregationDateUnit.WEEK -> ChronoUnit.WEEKS
    AggregationDateUnit.DAY -> ChronoUnit.DAYS
    AggregationDateUnit.HOUR -> ChronoUnit.HOURS
    AggregationDateUnit.MINUTE -> ChronoUnit.MINUTES
    AggregationDateUnit.SECOND -> ChronoUnit.SECONDS
}
