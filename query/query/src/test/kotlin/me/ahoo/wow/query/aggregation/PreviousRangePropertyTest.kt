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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.schema.EPOCH_MILLIS
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.epochAtOrAfter
import me.ahoo.wow.query.schema.epochOf
import me.ahoo.wow.query.schema.instantOf
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * What a PREVIOUS step promises of a range it moves, over the units a field counts in, zones, ends of months and
 * transitions: the range is refused, or each bucket it holds a count of reaches one the moved range reads a count of,
 * so no earlier period is silently empty; and what an `or` leaves out stays left out. So it is of a filter that leaves
 * counts out, by a `ne`, a `not-in`, a `nor` or an `or`, alone or beside a bound. Along months, quarters and years
 * without a period, the moved range also reads of each earlier bucket just what the range asks of the one that compares
 * with it: no bound that a shorter bucket has no counterpart of cuts into the days of the next.
 */
class PreviousRangePropertyTest {
    private val dayByMonth = step(AggregationDateUnit.DAY, AggregationDateUnit.MONTH)

    @Test
    fun `each bucket a range holds reads its earlier one, or the range is refused`() {
        val (moved, refused) = sweep(STEPS) { it.cases() }
        // Neither answer is given for want of the other: each comparison, on each field, was moved and was refused.
        moved.assert().hasSize(COMPARISONS * FIELDS.size)
        refused.assert().isEqualTo(moved)
    }

    @Test
    fun `each bucket a filter that leaves some out holds reads its earlier one, or the filter is refused`() {
        val (moved, refused) = sweep(STEPS - LONG_STEPS.toSet()) { it.casesLeftOut() }
        moved.assert().hasSize(COMPARISONS_LEFT_OUT * FIELDS.size)
        // One count or two are all that a bucket holds only in a unit as long as a bucket: in a shorter one the bucket
        // that compares with them has others to read.
        val neverAll = listOf("NE", "NOT_IN").flatMap { name ->
            FIELDS.filter { it.unit.timeUnit < TimeUnit.HOURS }.map { "$name on $it" }
        }
        refused.assert().isEqualTo(moved - neverAll.toSet())
        // By the month, one count is refused in every unit where the earlier month has no counterpart of it.
        val (movedByMonths, refusedByMonths) = sweep(LONG_STEPS) { it.casesLeftOut() }
        movedByMonths.assert().isEqualTo(moved)
        refusedByMonths.assert().isEqualTo(moved)
    }

    /** Moves each of [cases] in every cell of [steps], none of which may fail; names those moved and those refused. */
    private fun sweep(steps: List<Stepping>, cases: (Cell) -> List<Case>): Pair<Set<String>, Set<String>> {
        val failures = mutableListOf<String>()
        val moved = hashSetOf<String>()
        val refused = hashSetOf<String>()
        for (cell in cells(steps)) for (case in cases(cell)) {
            val field = cell.field
            val shifted = cell.step.shift(case.filter, field.temporal)
            val failure = when {
                case.same != null && cell.step.shift(case.same, field.temporal) != shifted ->
                    "moves unlike the same range from its first count"
                shifted == null -> null
                else -> cell.failure(case.filter, shifted)
            }
            if (failure != null) {
                val earlier = shifted?.let { field.kept(it) }
                failures += "${case.name} of ${field.kept(case.filter)}, moved to $earlier, $cell: $failure"
            }
            val outcome = if (shifted == null) refused else moved
            outcome.add("${case.name} on $field")
        }
        failures.take(REPORTED).assert().describedAs("${failures.size} ranges").isEmpty()
        return moved to refused
    }

    @Test
    fun `a range past March 28th moves a month back as the one from the 29th does`() {
        // In epoch days: March 28th is 20540, February 28th is 20512, and April 1st, 20544, moves to March 1st, 20513.
        fun moved(filter: FilterExpression) = dayByMonth.shift(filter, Temporal.Epoch(TimeUnit.DAYS))
        moved(GreaterThanFilter(at, 20540L)).assert().isEqualTo(GreaterThanOrEqualFilter(at, 20512L))
        moved(and(GreaterThanFilter(at, 20540L), LessThanFilter(at, 20544L))).assert()
            .isEqualTo(and(GreaterThanOrEqualFilter(at, 20512L), LessThanFilter(at, 20513L)))
        moved(and(GreaterThanFilter(at, 20540L), LessThanOrEqualFilter(at, 20543L))).assert()
            .isEqualTo(and(GreaterThanOrEqualFilter(at, 20512L), LessThanOrEqualFilter(at, 20512L)))
        moved(nor(LessThanOrEqualFilter(at, 20540L))).assert().isEqualTo(nor(LessThanFilter(at, 20512L)))
        // In every unit, and as a date's text.
        for (field in FIELDS) {
            val from = field.first("2026-03-29")
            val until = field.first("2026-04-01")
            val earlier = field.first("2026-02-28")
            val end = field.first("2026-03-01")
            val expected = listOf(
                field.gt(from - 1) to field.gte(earlier),
                and(field.gt(from - 1), field.lt(until)) to and(field.gte(earlier), field.lt(end)),
                and(field.gte(from), field.lt(until)) to and(field.gte(earlier), field.lt(end)),
                and(field.gt(from - 1), field.lte(until - 1)) to and(field.gte(earlier), field.lte(end - 1)),
                nor(field.lte(from - 1)) to nor(field.lt(earlier)),
                nor(field.lte(from - 1), field.gte(until)) to nor(field.lt(earlier), field.gte(end)),
            )
            for ((filter, shifted) in expected) {
                dayByMonth.shift(filter, field.temporal).assert().describedAs("${field.kept(filter)} on $field")
                    .isEqualTo(shifted)
            }
        }
    }

    @Test
    fun `along months a bound stops at the end of a shorter month, in every unit`() {
        for (field in FIELDS) {
            fun day(date: String): Long = field.first("2026-$date")
            fun range(from: String, until: String) = and(field.gte(day(from)), field.lt(day(until)))
            fun kept(filter: FilterExpression?) = filter?.let { field.kept(it).toString() } ?: "refused"
            val allButTheLast = or(field.lt(day("02-28")), field.gte(day("03-01")))
            // How many months back, the filter, and one that keeps what it moves to, or none where it is refused.
            val expected = listOf<Triple<Int, FilterExpression, FilterExpression?>>(
                // The last 30 days on April 28th and on the 29th: of March, only days that February lacks.
                Triple(1, range("03-30", "04-29"), null),
                Triple(1, range("03-31", "04-30"), null),
                Triple(1, field.gte(day("03-29")), null),
                Triple(1, field.gt(day("03-29") - 1), null),
                Triple(1, nor(field.lt(day("03-29"))), null),
                Triple(1, field.gte(day("03-28")), field.gte(day("02-28"))),
                Triple(1, range("03-01", "03-31"), range("02-01", "03-01")),
                Triple(1, field.between(day("03-01"), day("04-01") - 1), range("02-01", "03-01")),
                Triple(1, and(field.gte(day("03-01")), field.lte(day("03-31"))), range("02-01", "03-01")),
                Triple(1, nor(field.lt(day("03-01")), field.gt(day("03-31"))), range("02-01", "03-01")),
                Triple(1, nor(field.lt(day("03-01")), field.gte(day("03-31"))), range("02-01", "03-01")),
                Triple(1, field.between(day("03-29"), day("03-31")), null),
                Triple(1, range("03-15", "04-30"), range("02-15", "03-30")),
                Triple(1, field.ne(day("03-31")), null),
                Triple(1, field.notIn(day("03-05"), day("03-31")), null),
                Triple(1, field.lt(day("03-31")), field.lt(day("03-01"))),
                // All but March 28th to 30th, of which February has the 28th alone.
                Triple(1, nor(field.between(day("03-28"), day("03-31") - 1)), allButTheLast),
                Triple(2, field.gte(day("04-30")), null),
                Triple(2, field.gte(day("04-28")), field.gte(day("02-28"))),
                Triple(2, field.lt(day("04-30")), field.lt(day("03-01"))),
            )
            for ((shift, filter, earlier) in expected) {
                val moved = step(AggregationDateUnit.MONTH, null, shift = shift).shift(filter, field.temporal)
                kept(moved).assert().describedAs("${kept(filter)} on $field, $shift back").isEqualTo(kept(earlier))
            }
        }
    }

    @Test
    fun `a metric's own filter moves as the query's does`() {
        val window = MONTH_ENDS.take(1)
        val steps = listOf(
            Stepping(AggregationDateUnit.DAY, AggregationDateUnit.MONTH, windows = window),
            Stepping(AggregationDateUnit.HOUR, AggregationDateUnit.MONTH, windows = window),
            Stepping(AggregationDateUnit.MONTH, AggregationDateUnit.YEAR, windows = window),
        )
        for (cell in cells(steps)) for ((from, until) in cell.ranges()) {
            val field = cell.field
            val fromNext = cell.step.shift(and(field.gte(from), field.lt(until)), field.temporal)
            val query = counted(cell.step, and(field.gt(from - 1), field.lt(until)))
            cell.step.shiftMetrics(query, field.temporal).assert().describedAs("$from until $until, $cell")
                .isEqualTo(fromNext?.let { mapOf("counted" to it) })
        }
        dayByMonth.shiftMetrics(counted(dayByMonth, GreaterThanFilter(at, 20540L)), Temporal.Epoch(TimeUnit.DAYS))
            .assert().isEqualTo(mapOf("counted" to GreaterThanOrEqualFilter(at, 20512L)))
    }

    @Test
    fun `an or that leaves out one day keeps it out a month back, or is refused`() {
        for (field in FIELDS) {
            // March 28th alone: it moves to February 28th, and so does the 29th, from which the later range begins.
            val day = field.first("2026-03-28")
            val next = field.first("2026-03-29")
            val filters = listOf(
                or(field.gt(next - 1), field.lt(day)),
                or(field.gte(next), field.lt(day)),
                or(field.lt(day), field.gte(next)),
            )
            for (filter in filters) dayByMonth.shift(filter, field.temporal).assert().describedAs("$field").isNull()
        }
        // March 18th to 22nd, in epoch days: February 18th to 22nd.
        val days = Temporal.Epoch(TimeUnit.DAYS)
        val earlier = or(GreaterThanOrEqualFilter(at, 20507L), LessThanFilter(at, 20502L))
        dayByMonth.shift(or(GreaterThanFilter(at, 20534L), LessThanFilter(at, 20530L)), days).assert()
            .isEqualTo(earlier)
        dayByMonth.shift(or(GreaterThanOrEqualFilter(at, 20535L), LessThanFilter(at, 20530L)), days).assert()
            .isEqualTo(earlier)
    }

    @Test
    fun `a date's text past a moment moves by the next millisecond, in its own form`() {
        val expected = mapOf(
            "2026-03-28T23:59:59.999Z" to "2026-02-28T00:00:00Z",
            // A date compares at its millisecond.
            "2026-03-28T23:59:59.9995Z" to "2026-02-28T00:00:00Z",
            "2026-03-29T01:59:59.999+02:00" to "2026-02-28T02:00:00+02:00",
            "2026-03-28T23:59:59.999" to "2026-02-28T00:00:00",
            "2026-03-28" to "2026-02-28T00:00:00.001",
        )
        for ((past, from) in expected) {
            dayByMonth.shift(GreaterThanFilter(at, past), Temporal.Date).assert().describedAs(past)
                .isEqualTo(GreaterThanOrEqualFilter(at, from))
            dayByMonth.shift(nor(LessThanOrEqualFilter(at, past)), Temporal.Date).assert().describedAs(past)
                .isEqualTo(nor(LessThanFilter(at, from)))
        }
    }

    @Test
    fun `a range past the last count of a unit is refused`() {
        val past = listOf(GreaterThanFilter(at, Long.MAX_VALUE), nor(LessThanOrEqualFilter(at, Long.MAX_VALUE)))
        for (unit in TimeUnit.entries) for (filter in past) {
            dayByMonth.shift(filter, Temporal.Epoch(unit)).assert().describedAs("$unit").isNull()
        }
    }

    @Test
    fun `a range that ends before what one of its buckets compares with is refused`() {
        // By the hour until 06:00 on March 30th: 10:00 on the 29th compares with 10:00 on February 28th, past the 06:00
        // the range moves to. By the day, the 29th compares with a day the range reads until 06:00.
        val hourByMonth = step(AggregationDateUnit.HOUR, AggregationDateUnit.MONTH)
        val until = LessThanFilter(at, "2026-03-30T06:00:00Z")
        hourByMonth.shift(until, Temporal.Date).assert().isNull()
        dayByMonth.shift(until, Temporal.Date).assert().isEqualTo(LessThanFilter(at, "2026-02-28T06:00:00Z"))
        hourByMonth.shift(LessThanFilter(at, "2026-03-30T00:00:00Z"), Temporal.Date).assert()
            .isEqualTo(LessThanFilter(at, "2026-03-01T00:00:00Z"))
        // Chatham goes back from 03:45 to 02:45 at 14:00Z on 2026-04-04, epoch hour 493142. The 02:00 bucket goes
        // on there for a quarter of an hour, and the one count it holds before, 13:00Z, compares with 12:00Z, 493140.
        val chathamHour = step(AggregationDateUnit.HOUR, null, "Pacific/Chatham")
        val hours = Temporal.Epoch(TimeUnit.HOURS)
        chathamHour.shift(LessThanFilter(at, 493142L), hours).assert().isNull()
        chathamHour.shift(LessThanFilter(at, 493141L), hours).assert().isEqualTo(LessThanFilter(at, 493140L))
        chathamHour.shift(LessThanFilter(at, 493143L), hours).assert().isEqualTo(LessThanFilter(at, 493141L))
    }

    /** A field that keeps time as [temporal]: in counts of a unit, or as the text of a date, which has a millisecond. */
    private class DateField(val temporal: Temporal) {
        val unit: Temporal.Epoch = temporal as? Temporal.Epoch ?: EPOCH_MILLIS

        /** The count of each text a filter of this field held. */
        private val read = hashMapOf<String, Long>()

        private fun value(count: Long): Any =
            if (temporal is Temporal.Epoch) count else checkNotNull(unit.instantOf(count)).toString()

        private fun countOf(value: Any?): Long {
            if (value is Long) return value
            val text = value as String
            return read.getOrPut(text) { checkNotNull(unit.epochOf(Instant.parse(text))) }
        }

        /** The first count at [instant] or after it. */
        fun countAt(instant: Instant): Long = checkNotNull(unit.epochAtOrAfter(instant))

        /** The first count of [date] at UTC. */
        fun first(date: String): Long = countAt(Instant.parse("${date}T00:00:00Z"))

        fun gt(count: Long): FilterExpression = GreaterThanFilter(at, value(count))

        fun gte(count: Long): FilterExpression = GreaterThanOrEqualFilter(at, value(count))

        fun lt(count: Long): FilterExpression = LessThanFilter(at, value(count))

        fun lte(count: Long): FilterExpression = LessThanOrEqualFilter(at, value(count))

        fun between(first: Long, last: Long): FilterExpression = BetweenFilter(at, value(first), value(last))

        fun ne(count: Long): FilterExpression = admitted(NotEqualFilter(at, value(count)))

        fun notIn(vararg counts: Long): FilterExpression = admitted(NotInFilter(at, counts.map { value(it) }))

        /** [filter] as a step is given it: admission makes the milliseconds a date's comparison names its ranges. */
        private fun admitted(filter: FilterExpression): FilterExpression =
            if (temporal is Temporal.Epoch) filter else DateOperands.lower(filter)

        /** The counts [filter] keeps. */
        fun kept(filter: FilterExpression): List<LongRange> = when (filter) {
            is AndFilter -> filter.operands.map { kept(it) }.reduce { one, other -> meet(one, other) }
            is OrFilter -> filter.operands.flatMap { kept(it) }
            is NorFilter -> outside(filter.operands.flatMap { kept(it) })
            is GreaterThanFilter -> listOf(countOf(filter.value) + 1..Long.MAX_VALUE)
            is GreaterThanOrEqualFilter -> listOf(countOf(filter.value)..Long.MAX_VALUE)
            is LessThanFilter -> listOf(Long.MIN_VALUE until countOf(filter.value))
            is LessThanOrEqualFilter -> listOf(Long.MIN_VALUE..countOf(filter.value))
            is BetweenFilter -> listOf(countOf(filter.lowerBound)..countOf(filter.upperBound))
            is NotEqualFilter -> outside(listOf(countOf(filter.value)..countOf(filter.value)))
            is NotInFilter -> outside(filter.values.map { countOf(it)..countOf(it) })
            else -> error("No range: $filter")
        }

        override fun toString(): String = if (temporal is Temporal.Epoch) temporal.timeUnit.name else "DATE"
    }

    /** A range by the [name] of its comparisons, as [filter] writes it and, begun with `>=`, as [same] does. */
    private class Case(val name: String, val filter: FilterExpression, val same: FilterExpression? = null)

    /** A bucket a step reaches: the [counts] it holds, and those beside the range whose buckets compare with it. */
    private class Reached(val counts: LongRange, val from: List<Long>)

    /** Steps of [shift] buckets [along] back, or of [shift] [period]s, over [windows], or over those of each zone. */
    private class Stepping(
        val along: AggregationDateUnit,
        val period: AggregationDateUnit?,
        val shift: Int = 1,
        val windows: List<Pair<String, String>>? = null,
    )

    /** The ranges on [field] about the days from [first] to [last] in the zone of [step], which moves them. */
    private class Cell(val step: PreviousStep, val field: DateField, first: LocalDate, last: LocalDate) {
        private val zone = ZoneId.of(step.along.effectiveTimeZone())
        private val begins = first.atStartOfDay(zone).toInstant()

        /** The days ranges begin and end at: each of a few, and of those of whole months the ones about their ends. */
        private val days: List<LocalDate> = first.datesUntil(last.plusDays(1)).toList().let { all ->
            if (all.size <= FEW_DAYS) all else all.filter { it.dayOfMonth !in 2..28 || it == first || it == last }
        }

        /** The first counts of the ranges: at each midnight, at noon of two days, and at each transition between. */
        private val cuts: List<Long> = run {
            val midnights = days.map { it.atStartOfDay(zone).toInstant() }
            val noons = listOf(days.first(), days[days.size - 2]).map { it.atTime(12, 0).atZone(zone).toInstant() }
            val transitions = generateSequence(zone.rules.nextTransition(begins)) {
                zone.rules.nextTransition(it.instant)
            }.map { it.instant }.takeWhile { it < midnights.last() }.toList()
            (midnights + noons + transitions).map { field.countAt(it) }.distinct().sorted()
        }

        /** The buckets reached from the counts at each hour of the days, and of the one before, and beside each cut. */
        private val reached: List<Reached> = run {
            val buckets = DateBuckets(step.along.unit, zone)
            val hours = (listOf(days.first().minusDays(1)) + days).flatMap { day ->
                val start = day.atStartOfDay(zone).toInstant()
                (0..HOURS_A_DAY).map { field.countAt(start.plus(Duration.ofHours(it))) }
            }
            val reachedBy = (hours + cuts + cuts.map { it - 1 }).distinct().groupBy { count ->
                val instant = checkNotNull(field.unit.instantOf(count))
                step.previousKey(buckets.start(instant).toEpochMilli())
            }
            // One that holds no count of the field's unit, as most hours hold no day's, has no record to read.
            reachedBy.map { (key, from) ->
                val start = Instant.ofEpochMilli(key)
                Reached(field.countAt(start) until field.countAt(buckets.next(start)), from)
            }.filterNot { it.counts.isEmpty() }
        }

        /** The counts at noon of each day and beside each cut, each with its counterpart, where it has one. */
        private val counterparts: List<Pair<Long, Long>> = run {
            val noons = days.map { field.countAt(it.atTime(12, 0).atZone(zone).toInstant()) }
            (noons + cuts + cuts.map { it - 1 }).distinct()
                .mapNotNull { count -> counterpartOf(count)?.let { count to it } }
        }

        /**
         * Along months, quarters or years without a period, the count as far from the start of the earlier bucket as
         * [count] is from that of its own; none where that bucket ends before, or no count of the unit falls there. Nor
         * where either day has a transition, on which a local time may come twice or not at all.
         */
        private fun counterpartOf(count: Long): Long? {
            if (step.period != null) return null
            val months = when (step.along.unit) {
                AggregationDateUnit.MONTH -> 1L
                AggregationDateUnit.QUARTER -> 3L
                AggregationDateUnit.YEAR -> 12L
                else -> return null
            }
            val own = checkNotNull(field.unit.instantOf(count)).atZone(zone).toLocalDateTime()
            val month = own.toLocalDate().withDayOfMonth(1)
            val start = month.minusMonths((month.monthValue - 1) % months)
            val reached = start.minusMonths(step.shift * months)
            val earlier = reached.atStartOfDay().plus(Duration.between(start.atStartOfDay(), own))
            if (earlier >= reached.plusMonths(months).atStartOfDay()) return null
            if (!lastsADay(own.toLocalDate()) || !lastsADay(earlier.toLocalDate())) return null
            val at = earlier.atZone(zone).toInstant()
            return field.unit.epochOf(at)?.takeIf { field.unit.instantOf(it) == at }
        }

        private fun lastsADay(day: LocalDate): Boolean =
            Duration.between(day.atStartOfDay(zone), day.plusDays(1).atStartOfDay(zone)) == Duration.ofDays(1)

        /** From each cut until the next one, the second and the fourth after it. */
        fun ranges(): List<Pair<Long, Long>> = cuts.indices.flatMap { index ->
            listOf(1, 2, 4).mapNotNull { cuts.getOrNull(index + it) }.map { cuts[index] to it }
        }

        /** Each comparison a caller may write a range with: open at a cut, between two, or all but what is between. */
        fun cases(): List<Case> =
            cuts.flatMap { openAt(it) } + ranges().flatMap { (from, until) -> between(from, until) }

        /** Each way a caller may leave counts out: one, two, all between two, and all between two beside a bound. */
        fun casesLeftOut(): List<Case> = cuts.map { Case("NE", field.ne(it)) } + ranges().flatMap { (from, until) ->
            val either = or(field.gte(until), field.lt(from))
            val single = listOf(
                Case("NOT_IN", field.notIn(from, until)),
                Case("NOR(BETWEEN)", nor(field.between(from, until - 1))),
            )
            val begun = cuts.filter { it < from }.map { Case("AND(OR,GTE)", and(either, field.gte(it))) }
            val ended = cuts.filter { it > until }.flatMap {
                listOf(
                    Case("AND(OR,LT)", and(either, field.lt(it))),
                    Case("AND(LTE,OR)", and(field.lte(it - 1), either)),
                )
            }
            single + begun + ended
        }

        private fun openAt(cut: Long): List<Case> = listOf(
            Case("GT", field.gt(cut - 1), same = field.gte(cut)),
            Case("GTE", field.gte(cut)),
            Case("LT", field.lt(cut)),
            Case("LTE", field.lte(cut - 1)),
            Case("NOR(LTE)", nor(field.lte(cut - 1)), same = nor(field.lt(cut))),
            Case("NOR(LT)", nor(field.lt(cut))),
            Case("NOR(GTE)", nor(field.gte(cut))),
            Case("NOR(GT)", nor(field.gt(cut - 1))),
        )

        private fun between(from: Long, until: Long): List<Case> {
            val gt = field.gt(from - 1)
            val gte = field.gte(from)
            val lt = field.lt(until)
            val lte = field.lte(until - 1)
            val before = field.lt(from)
            val upTo = field.lte(from - 1)
            val after = field.gte(until)
            return listOf(
                Case("BETWEEN", field.between(from, until - 1)),
                Case("AND(GT,LT)", and(gt, lt), same = and(gte, lt)),
                Case("AND(GT,LTE)", and(gt, lte), same = and(gte, lte)),
                Case("AND(GTE,LT)", and(gte, lt)),
                Case("AND(GTE,LTE)", and(gte, lte)),
                Case("NOR(LTE,GTE)", nor(upTo, after), same = nor(before, after)),
                Case("OR(GT,LT)", or(field.gt(until - 1), before), same = or(after, before)),
                Case("OR(GTE,LT)", or(after, before)),
                Case("OR(GTE,LTE)", or(after, upTo)),
            )
        }

        /** What [filter] loses once moved to [shifted]; `null` for nothing. */
        fun failure(filter: FilterExpression, shifted: FilterExpression): String? {
            val asked = field.kept(filter)
            val read = field.kept(shifted)
            val empty = reached.firstOrNull { bucket ->
                bucket.from.any { count -> asked.any { count in it } } && meet(read, listOf(bucket.counts)).isEmpty()
            }
            val strayed = counterparts.firstOrNull { (count, earlier) ->
                asked.any { count in it } != read.any { earlier in it }
            }
            return when {
                empty != null -> "reads nothing of the bucket of ${empty.counts}, which ${empty.from} compare with"
                filter is OrFilter && outside(read).isEmpty() -> "leaves nothing out"
                strayed != null -> "holds one of ${strayed.first} and its counterpart ${strayed.second}, not both"
                else -> null
            }
        }

        override fun toString(): String {
            val back = "${step.shift} ${step.period ?: "buckets"} back"
            return "in $field by ${step.along.unit}, $back, from ${days.first()} in $zone"
        }
    }

    private companion object {
        val at = QueryField("at")

        const val HOURS_A_DAY = 24L

        /** How many days a window may have for a range to begin and end at each. */
        const val FEW_DAYS = 10

        /** How many failures a sweep lists. */
        const val REPORTED = 20

        /** The names of [Cell.cases]. */
        const val COMPARISONS = 17

        /** The names of [Cell.casesLeftOut]. */
        const val COMPARISONS_LEFT_OUT = 6

        val FIELDS: List<DateField> = listOf(
            TimeUnit.DAYS,
            TimeUnit.HOURS,
            TimeUnit.MINUTES,
            TimeUnit.SECONDS,
            TimeUnit.MILLISECONDS,
        ).map { DateField(Temporal.Epoch(it)) } + DateField(Temporal.Date)

        /** About the ends of months and of a year, those of a leap year among them. */
        val YEAR_END: Pair<String, String> = "2024-12-30" to "2025-01-02"
        val LEAP_MONTHS: Pair<String, String> = "2024-02-28" to "2024-04-02"

        /**
         * One and two buckets back along those that differ in length by days, over the ends of longer ones and of the
         * shorter ones they compare with: a February, and the first quarter and the year of 365 days.
         */
        val LONG_STEPS: List<Stepping> = listOf(
            AggregationDateUnit.MONTH to listOf("2026-03-28" to "2026-05-02", LEAP_MONTHS, YEAR_END),
            AggregationDateUnit.QUARTER to listOf("2026-03-30" to "2026-07-02", "2026-09-29" to "2026-10-01", YEAR_END),
            AggregationDateUnit.YEAR to listOf(LEAP_MONTHS, YEAR_END),
        ).flatMap { (along, windows) ->
            listOf(1, 2).map { Stepping(along, period = null, shift = it, windows = windows) }
        }

        /** The buckets, and the period a step goes back: without one, one of them. */
        val STEPS: List<Stepping> = listOf(
            Stepping(AggregationDateUnit.DAY, null),
            Stepping(AggregationDateUnit.DAY, AggregationDateUnit.WEEK),
            Stepping(AggregationDateUnit.DAY, AggregationDateUnit.MONTH),
            Stepping(AggregationDateUnit.DAY, AggregationDateUnit.YEAR),
            Stepping(AggregationDateUnit.HOUR, null),
            Stepping(AggregationDateUnit.HOUR, AggregationDateUnit.DAY),
            Stepping(AggregationDateUnit.HOUR, AggregationDateUnit.MONTH),
            Stepping(AggregationDateUnit.MONTH, AggregationDateUnit.YEAR),
        ) + LONG_STEPS

        /** Days a month before which there are fewer, in a leap year too. */
        val MONTH_ENDS: List<Pair<String, String>> = listOf(
            "2026-03-28" to "2026-04-01",
            "2026-05-30" to "2026-06-01",
            "2024-03-28" to "2024-04-01",
        )

        /** Each zone, with the days about its transitions, and about a month after some, where a step lands on them. */
        val ZONES: Map<String, List<Pair<String, String>>> = mapOf(
            "UTC" to emptyList(),
            "America/New_York" to listOf(
                "2026-03-07" to "2026-03-10",
                "2026-10-31" to "2026-11-02",
                "2026-04-07" to "2026-04-10",
            ),
            // Its clocks go forward on 2026-03-29, among the ends of months.
            "Europe/Berlin" to listOf("2026-10-24" to "2026-10-26", "2026-04-28" to "2026-04-30"),
            "Asia/Kolkata" to emptyList(),
            "Pacific/Chatham" to listOf("2026-04-04" to "2026-04-06", "2026-09-26" to "2026-09-28"),
            // Its clocks go forward at midnight on 2026-03-29, among the ends of months: that day begins at 01:00.
            "Asia/Beirut" to listOf("2026-04-28" to "2026-04-30"),
        )

        fun and(vararg operands: FilterExpression): FilterExpression = AndFilter(operands.toList())

        fun or(vararg operands: FilterExpression): FilterExpression = OrFilter(operands.toList())

        fun nor(vararg operands: FilterExpression): FilterExpression = NorFilter(operands.toList())

        fun step(
            along: AggregationDateUnit,
            period: AggregationDateUnit?,
            zone: String = "UTC",
            shift: Int = 1,
        ): PreviousStep = PreviousStep(AggregationGroup.DateHistogram(at, "bucket", along, zone), shift, period)

        /** Each of [steps] on every field in every zone, over its windows, or the ends of months and the transitions. */
        fun cells(steps: List<Stepping>): Sequence<Cell> = sequence {
            for ((zone, transitions) in ZONES) for (stepping in steps) for (field in FIELDS) {
                val step = step(stepping.along, stepping.period, zone, stepping.shift)
                for ((first, last) in stepping.windows ?: (MONTH_ENDS + transitions)) {
                    yield(Cell(step, field, LocalDate.parse(first), LocalDate.parse(last)))
                }
            }
        }

        /** The records [filter] keeps, counted along [step], each count beside that of the bucket it compares with. */
        fun counted(step: PreviousStep, filter: FilterExpression): AggregationQuery = AggregationQuery(
            groupBy = listOf(step.along),
            metrics = listOf(
                AggregationMetric.Count("counted", filter),
                AggregationMetric.Derived(
                    "previous",
                    DerivedExpression.Previous("counted", step.along.alias, period = step.period),
                ),
            ),
        )

        /** The counts both [one] and [other] hold. */
        fun meet(one: List<LongRange>, other: List<LongRange>): List<LongRange> = one.flatMap { range ->
            other.map { maxOf(range.first, it.first)..minOf(range.last, it.last) }
        }.filterNot { it.isEmpty() }

        /** The counts none of [ranges] holds. */
        fun outside(ranges: List<LongRange>): List<LongRange> = ranges.map { range ->
            val after = if (range.last < Long.MAX_VALUE) range.last + 1..Long.MAX_VALUE else LongRange.EMPTY
            listOf(Long.MIN_VALUE until range.first, after).filterNot { it.isEmpty() }
        }.reduce { one, other -> meet(one, other) }
    }
}
