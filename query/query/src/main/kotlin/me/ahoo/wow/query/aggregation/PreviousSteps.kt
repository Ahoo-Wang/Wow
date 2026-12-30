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
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.time.temporal.TemporalUnit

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
    fun previousKey(key: Long): Long {
        val start = Instant.ofEpochMilli(key)
        val reached = if (period == null) walkBack(start) else buckets.start(back(start))
        return reached.toEpochMilli()
    }

    /** The start of the bucket [shift] buckets before the bucket that starts at [start]. */
    private fun walkBack(start: Instant): Instant = (1..shift).fold(start) { at, _ -> buckets.previous(at) }

    /** [instant] moved back by this step; `null` when that leaves the instants a date-time holds. */
    private fun movedBack(instant: Instant): Instant? = try {
        back(instant)
    } catch (_: DateTimeException) {
        null
    }

    /**
     * [instant] moved back by this step. Along the buckets: to the same wall-clock distance from the start of the bucket
     * [shift] buckets before its own, so a range bound moves as the bucket keys do; by a [period]: to the same local
     * time [shift] periods before (a time a transition skips resolves forward, a repeated one to its earlier offset).
     */
    private fun back(instant: Instant): Instant {
        if (period != null) {
            return instant.atZone(zone).toLocalDateTime().minus(shift.toLong(), unit).atZone(zone).toInstant()
        }
        val own = buckets.start(instant)
        val reached = walkBack(own).atZone(zone)
        val distance = Duration.between(own.atZone(zone).toLocalDateTime(), instant.atZone(zone).toLocalDateTime())
        return ZonedDateTime.ofLocal(reached.toLocalDateTime().plus(distance), zone, reached.offset).toInstant()
    }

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
     * [filter], the query's own or a metric's, with every condition on the date group's field moved back by this step, or `null` when
     * it cannot be: the field is conditioned outside the top-level AND (inside an `ELEMENT_MATCH` too), or by a value
     * that is not an instant [temporal] encodes or that moved back leaves the instants it can encode, as an equality does
     * that lands between two counts of its unit, or by a range between two bounds that moved back is no longer that
     * range ([PreviousRanges]). Admission refuses such a query ([QueryViolation.PreviousUnshiftable]).
     * [field] is the group's field as [filter] names it, from the root: of a group inside an expanded element its
     * absolute path, not the relative one the group names it by. [windowOf] answers the window of the relative-time
     * filter a condition was lowered from, by the node of its field: that window moves, not the bound rounded from it.
     */
    fun shift(
        filter: FilterExpression,
        temporal: Temporal?,
        field: QueryField<*> = this.field,
        windowOf: (QueryField<*>) -> TimeWindow? = { null },
    ): FilterExpression? {
        val shifted = moved(filter, temporal, field, windowOf) ?: return null
        val ranges = PreviousRanges(
            temporal = temporal,
            windowOf = windowOf,
            movedBack = { movedBack(it) },
            landsOnCount = { shiftValue(it, temporal, Rounding.EXACT) != null },
        )
        return shifted.takeIf { filter.rangesOn(field).all(ranges::kept) }
    }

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
                    moved(operand, temporal, windowOf(operand.field)) ?: return null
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
            moved(it as FieldPredicate, temporal, windowOf(it.field)) ?: return null
        }
        return if (set is OrFilter) OrFilter(shifted) else NorFilter(shifted)
    }

    /**
     * The own filters of the metrics this step's windows of [query] read, by the metric's alias, each with its conditions
     * on the date group's field moved back as [shift] moves the query's; `null` when one cannot be. A metric names its
     * fields as the group does, in the innermost element, or at the root without one; a group of the root beside
     * elements has a field no metric's filter reaches. Another metric's filter is no concern of the earlier period's.
     */
    fun shiftMetrics(
        query: AggregationQuery,
        temporal: Temporal?,
        windowOf: (QueryField<*>) -> TimeWindow? = { null },
    ): Map<String, FilterExpression>? {
        if (along.scope == AggregationGroupScope.ROOT && query.elements.isNotEmpty()) return emptyMap()
        val read = query.windows.filterIsInstance<DerivedExpression.Previous>().filter { of(query, it) == this }
            .mapTo(hashSetOf()) { it.metric }
        return query.metrics.filter { it.alias in read }
            .associate { it.alias to (shift(it.filter, temporal, windowOf = windowOf) ?: return null) }
    }

    /** [predicate], a bound of [window], as that of the window moved back: rounded where it lands, not before. */
    private fun movedBound(predicate: FieldPredicate, temporal: Temporal, window: TimeWindow): FilterExpression? = try {
        TimeWindow(window.start?.let { back(it) }, window.end?.let { back(it) })
            .on(predicate.field, temporal, arrayValued = predicate is BetweenFilter).leaves()
            .single { it.operator == predicate.operator }
    } catch (_: DateTimeException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    @Suppress("CyclomaticComplexMethod") // One exhaustive table: each operator either moves its values or keeps none.
    private fun moved(predicate: FieldPredicate, temporal: Temporal?, window: TimeWindow?): FilterExpression? {
        if (window != null && temporal != null) return movedBound(predicate, temporal, window)
        fun Any?.equal(): Any? = shiftValue(this, temporal, Rounding.EXACT)
        fun Any?.atOrAfter(): Any? = shiftValue(this, temporal, Rounding.UP)
        fun Any?.atOrBefore(): Any? = shiftValue(this, temporal, Rounding.DOWN)
        fun List<Any?>.equal(): List<Any?>? = map { it.equal() ?: return null }
        return when (predicate) {
            is EqualFilter -> predicate.value.equal()?.let { predicate.copy(value = it) }
            is NotEqualFilter -> predicate.value.equal()?.let { predicate.copy(value = it) }
            is GreaterThanFilter -> predicate.value.atOrBefore()?.let { predicate.copy(value = it) }
            is GreaterThanOrEqualFilter -> predicate.value.atOrAfter()?.let { predicate.copy(value = it) }
            is LessThanFilter -> predicate.value.atOrAfter()?.let { predicate.copy(value = it) }
            is LessThanOrEqualFilter -> predicate.value.atOrBefore()?.let { predicate.copy(value = it) }
            is InFilter -> predicate.values.equal()?.let { predicate.copy(values = it) }
            is NotInFilter -> predicate.values.equal()?.let { predicate.copy(values = it) }
            is BetweenFilter -> {
                val lower = predicate.lowerBound.atOrAfter() ?: return null
                val upper = predicate.upperBound.atOrBefore() ?: return null
                predicate.copy(lowerBound = lower, upperBound = upper)
                    .takeUnless { it.holdsNoCount() && !predicate.holdsNoCount() }
            }
            // Presence holds in every period alike.
            is IsNullFilter, is IsNotNullFilter, is ExistsFilter, is NotExistsFilter -> predicate
            else -> null
        }
    }

    /**
     * Whether this is a range of counts from one past its upper. One that was not, and is once moved back, had both its
     * ends land between the same two counts: as an equality there, it cannot be moved.
     */
    private fun BetweenFilter.holdsNoCount(): Boolean {
        val lower = lowerBound.integralLong() ?: return false
        val upper = upperBound.integralLong() ?: return false
        return lower > upper
    }

    /**
     * [value] moved back by this step, in its own encoding; `null` when it is not an instant, or moved back is no
     * instant (before [Instant.MIN]) or no epoch of its unit (below a Long). A step across a change of the zone's offset
     * lands within a unit longer than the change, such as a day: [rounding] says which count of the unit, if any, is
     * then the bound.
     */
    private fun shiftValue(value: Any?, temporal: Temporal?, rounding: Rounding): Any? {
        val epoch = value.integralLong()
        return when {
            epoch != null -> {
                val unit = temporal as? Temporal.Epoch ?: EPOCH_MILLIS
                val moved = unit.instantOf(epoch)?.let(::movedBack) ?: return null
                when (rounding) {
                    Rounding.UP -> unit.epochAtOrAfter(moved)
                    Rounding.DOWN -> unit.epochOf(moved)
                    Rounding.EXACT -> unit.epochOf(moved)?.takeIf { unit.instantOf(it) == moved }
                }
            }
            else -> value?.let(DateOperands::textOf)?.let(::shiftText)
        }
    }

    /**
     * An ISO-8601 instant, offset date-time, local date-time or date moved back as the instant every reader reads it
     * as ([parseInstant]: one without an offset at UTC), so its spellings of one instant move alike (#6390). It keeps
     * the form it came in: an offset date-time its offset, one without an offset its UTC wall clock, and a date stays
     * a date while the instant it reaches is a midnight at UTC, else becomes that instant's date-time. In a form that only
     * admission reads ([DateOperands]), it becomes the instant's text at UTC.
     */
    private fun shiftText(text: String): String? {
        // Admission gives a metric's operand in a form read here; a filter that was not admitted may hold another.
        val instant = parseInstant(text) ?: return DateOperands.instantOf(text)?.let(::movedBack)?.toString()
        val time = text.indexOf('T')
        return try {
            val moved = back(instant)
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

/** Which count of an epoch's unit bounds a comparison with an instant that lies between two. */
private enum class Rounding {
    /** The one after it: the least count `>=` it, which is also the bound of `<`. */
    UP,

    /** The one before it: the greatest count `<=` it, which is also the bound of `>`. */
    DOWN,

    /** Neither: no count equals it. */
    EXACT,
}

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
