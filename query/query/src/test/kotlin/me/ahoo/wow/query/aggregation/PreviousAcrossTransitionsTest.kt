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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EarlierDaysFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.PeriodUnit
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.resolve.TimeWindow
import me.ahoo.wow.query.resolve.leaves
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.epochOf
import me.ahoo.wow.query.schema.instantOf
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

/**
 * PREVIOUS across the changes of a zone's offset (#5482) and the ends of months of different lengths. A step along the
 * buckets is one of the histogram's own sequence, so it reaches the bucket before across both transitions, never its own.
 * The range it reads moves with it: a whole window to a whole window, a bound the caller wrote to the count at its own
 * moment, or the query is refused.
 */
class PreviousAcrossTransitionsTest {
    private val at = QueryField("at")
    private val hour = AggregationGroup.DateHistogram(at, "hour", AggregationDateUnit.HOUR, NEW_YORK)
    private val day = AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, NEW_YORK)
    private val month = AggregationGroup.DateHistogram(at, "month", AggregationDateUnit.MONTH, NEW_YORK)
    private val utcDay = AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY)

    /** Every comparison a caller may write with one count that moves by it. `>` moves by the next one, as `>=` that. */
    private val comparisons: List<(Long) -> FilterExpression> = listOf(
        { EqualFilter(at, it) },
        { NotEqualFilter(at, it) },
        { GreaterThanOrEqualFilter(at, it) },
        { LessThanFilter(at, it) },
        { LessThanOrEqualFilter(at, it) },
        { InFilter(at, listOf(it)) },
        { NotInFilter(at, listOf(it)) },
        { BetweenFilter(at, it, it) },
        { OrFilter(listOf(BetweenFilter(at, it, it))) },
        { NorFilter(listOf(BetweenFilter(at, it, it))) },
    )

    private fun epoch(text: String): Long = Instant.parse(text).toEpochMilli()

    private fun from(bound: Any): FilterExpression = GreaterThanOrEqualFilter(at, bound)

    private fun until(bound: Any): FilterExpression = LessThanFilter(at, bound)

    @Test
    fun `a step reaches the bucket before across a spring gap and a repeated hour`() {
        val step = PreviousStep(hour, 1, null)
        // 03:00 EDT follows 01:00 EST: 02:00 never happened.
        step.previousKey(epoch("2025-03-09T07:00:00Z")).assert().isEqualTo(epoch("2025-03-09T06:00:00Z"))
        // The second 01:00 (EST) follows the first (EDT).
        step.previousKey(epoch("2025-11-02T06:00:00Z")).assert().isEqualTo(epoch("2025-11-02T05:00:00Z"))
        step.previousKey(epoch("2025-11-02T07:00:00Z")).assert().isEqualTo(epoch("2025-11-02T06:00:00Z"))
        PreviousStep(hour, 2, null).previousKey(epoch("2025-11-02T07:00:00Z")).assert()
            .isEqualTo(epoch("2025-11-02T05:00:00Z"))
        // A step of a period keeps the local time: 01:30 the day before is in that day's 01:00.
        PreviousStep(hour, 1, AggregationDateUnit.DAY).previousKey(epoch("2025-11-03T06:00:00Z")).assert()
            .isEqualTo(epoch("2025-11-02T05:00:00Z"))
    }

    @Test
    fun `a step from a key a store placed off the core's sequence reaches an earlier bucket and ends`() {
        // Africa/Monrovia, 1972-01-07: keys at :00 where the core's -00:44:30 minutes start at :30 (a store whose
        // offsets are whole minutes). Each step lands on the core's bucket before the key, strictly earlier.
        val minute = AggregationGroup.DateHistogram(at, "minute", AggregationDateUnit.MINUTE, "Africa/Monrovia")
        val step = PreviousStep(minute, 1, null)
        step.previousKey(epoch("1972-01-07T00:44:00Z")).assert().isEqualTo(epoch("1972-01-07T00:43:30Z"))
        step.previousKey(epoch("1972-01-07T00:43:00Z")).assert().isEqualTo(epoch("1972-01-07T00:42:30Z"))
        // Three steps from 00:46: 00:45, the transition's 30-second minute, then 23:59 -00:44:30.
        PreviousStep(minute, 3, null).previousKey(epoch("1972-01-07T00:46:00Z")).assert()
            .isEqualTo(epoch("1972-01-07T00:43:30Z"))
    }

    @Test
    fun `the range a step reads moves with its buckets`() {
        val step = PreviousStep(hour, 1, null)
        // The 03:00 EDT hour of 2025-03-09, and its own half hour: back by one bucket is the 01:00 EST hour.
        val range = AndFilter(
            listOf(
                GreaterThanOrEqualFilter(at, epoch("2025-03-09T07:00:00Z")),
                LessThanFilter(at, epoch("2025-03-09T07:30:00Z")),
            ),
        )
        val shifted = step.shift(range, null) as AndFilter
        (shifted.operands[0] as GreaterThanOrEqualFilter).value.assert().isEqualTo(epoch("2025-03-09T06:00:00Z"))
        (shifted.operands[1] as LessThanFilter).value.assert().isEqualTo(epoch("2025-03-09T06:30:00Z"))
        // ISO text moves alike and keeps its form.
        (step.shift(GreaterThanOrEqualFilter(at, "2025-11-02T06:00:00Z"), null) as GreaterThanOrEqualFilter).value
            .assert().isEqualTo("2025-11-02T05:00:00Z")
    }

    @Test
    fun `a bound in epoch days moves to the count at its moved instant or is refused`() {
        val step = PreviousStep(day, 1, AggregationDateUnit.MONTH)
        // 2026-11-30T00:00:00Z (day 20787) is 2026-11-29 19:00 EST, and a month before is 2026-10-29 19:00 EDT, which is
        // 2026-10-29T23:00:00Z: between days 20755 and 20756.
        for (compared in comparisons) {
            step.shift(compared(20787L), epochDays).assert().describedAs(compared(20787L).toString()).isNull()
        }
        listOf(
            InFilter(at, listOf(20680L, 20787L)),
            BetweenFilter(at, 20786L, 20787L),
            BetweenFilter(at, 20680L, 20787L),
            BetweenFilter(at, 20787L, 20800L),
            BetweenFilter(at, 20787L, 20786L),
        ).forEach { step.shift(it, epochDays).assert().describedAs(it.toString()).isNull() }
        // A step that crosses no transition lands on a whole day: 2026-08-15 on 2026-07-15.
        for (compared in comparisons) {
            step.shift(compared(20680L), epochDays).assert().isEqualTo(compared(20649L))
        }
        // `>` moves as `>=` the next day: 20788 lands between two counts as well, and 20681 on 2026-07-16.
        step.shift(GreaterThanFilter(at, 20787L), epochDays).assert().isNull()
        step.shift(GreaterThanFilter(at, 20680L), epochDays).assert().isEqualTo(from(20650L))
        // A range the caller wrote empty stays so.
        step.shift(BetweenFilter(at, 20680L, 20679L), epochDays).assert().isEqualTo(BetweenFilter(at, 20649L, 20648L))
    }

    @Test
    fun `a bound moves to the count of its moved instant exactly when there is one, in every unit`() {
        // Bounds on both sides of the transitions of 2026, and of Monrovia's of 1972 (-00:44:30 to 0).
        val zones = mapOf(
            "America/New_York" to listOf("2026-03-08T12:00:00Z", "2026-11-30T00:00:00Z", "2026-08-22T00:00:00Z"),
            "Africa/Monrovia" to listOf("1972-01-07T12:00:00Z", "1972-02-01T00:00:00Z"),
        )
        for ((zone, moments) in zones) for (unit in TimeUnit.entries) for (moment in moments) {
            val epoch = Temporal.Epoch(unit)
            val step = PreviousStep(
                AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, zone),
                1,
                AggregationDateUnit.MONTH,
            )
            fun monthBefore(bound: Long): Long? {
                val moved = checkNotNull(epoch.instantOf(bound)).atZone(ZoneId.of(zone)).toLocalDateTime()
                    .minusMonths(1).atZone(ZoneId.of(zone)).toInstant()
                return epoch.epochOf(moved)?.takeIf { epoch.instantOf(it) == moved }
            }
            for (bound in checkNotNull(epoch.epochOf(Instant.parse(moment))).let { it - 1..it + 1 }) {
                for (compared in comparisons) {
                    step.shift(compared(bound), epoch).assert().describedAs("${compared(bound)} in $unit, $zone")
                        .isEqualTo(monthBefore(bound)?.let(compared))
                }
                step.shift(GreaterThanFilter(at, bound), epoch).assert().describedAs("past $bound in $unit, $zone")
                    .isEqualTo(monthBefore(bound + 1)?.let { from(it) })
            }
        }
    }

    @Test
    fun `an hourly PREVIOUS reads the earlier hour across both transitions`() {
        val spring = previous(listOf("2025-03-09T06:30:00Z" to 10, "2025-03-09T07:30:00Z" to 20))
        spring.getValue(epoch("2025-03-09T07:00:00Z")).assert().isEqualTo(10.0)
        val fall = previous(listOf("2025-11-02T05:30:00Z" to 10, "2025-11-02T06:30:00Z" to 20))
        fall.getValue(epoch("2025-11-02T06:00:00Z")).assert().isEqualTo(10.0)
    }

    @Test
    fun `TODAY in epoch days reads the whole day before across a spring transition`() {
        val today = previousAlong(day, PeriodFilter(at, PeriodUnit.DAY, 0, NEW_YORK), period = null)
        // March 8th in New York holds one midnight at UTC, day 20521, and the 7th holds day 20520.
        val answer = epochDayRecords.answer(today, Instant.parse("2026-03-08T16:00:00Z"))
        answer.ranges().assert().containsExactly(listOf(">= 20521", "< 20522"), listOf(">= 20520", "< 20521"))
        answer.previous.values.toList().assert().containsExactly(20520.0)
        // The earlier range is the one TODAY asks for on the 7th.
        epochDayRecords.answer(today, Instant.parse("2026-03-07T16:00:00Z")).ranges().first().assert()
            .isEqualTo(answer.ranges().last())
    }

    @Test
    fun `THIS_MONTH in epoch days reads the whole month before across a spring transition`() {
        for (period in listOf(null, AggregationDateUnit.MONTH)) {
            val thisMonth = previousAlong(month, PeriodFilter(at, PeriodUnit.MONTH, 0, NEW_YORK), period)
            val answer = epochDayRecords.answer(thisMonth, Instant.parse("2026-04-15T16:00:00Z"))
            answer.ranges().assert().containsExactly(listOf(">= 20545", "< 20575"), listOf(">= 20514", "< 20545"))
            // All 31 days of March.
            answer.previous.values.toList().assert().containsExactly((20514..20544).sum().toDouble())
            epochDayRecords.answer(thisMonth, Instant.parse("2026-03-15T16:00:00Z")).ranges().first().assert()
                .isEqualTo(answer.ranges().last())
        }
    }

    @Test
    fun `a relative window moved back one period is the one asked for a period before`() {
        val transitions = mapOf(
            NEW_YORK to listOf("2026-03-08", "2026-11-01"),
            // Both fall on midnight: one day begins at 01:00, and the other's 23:00 comes twice.
            "America/Sao_Paulo" to listOf("2017-10-15", "2017-02-19"),
        )
        for (unit in listOf(TimeUnit.DAYS, TimeUnit.HOURS, TimeUnit.MILLISECONDS)) {
            val records = Records.of(unit, listOf(0L to 1))
            for ((zone, days) in transitions) for ((window, bucket, step) in windows(zone)) {
                val along = AggregationGroup.DateHistogram(at, "bucket", bucket, zone)
                val periods = if (bucket == AggregationDateUnit.DAY) listOf(null) else listOf(null, bucket)
                for (date in days.flatMap(::around)) for (period in periods) {
                    val now = date.atTime(12, 0).atZone(ZoneId.of(zone))
                    val query = previousAlong(along, window, period)
                    val earlier = records.answer(query, now.toInstant()).ranges().last()
                    earlier.assert().describedAs("${window.operator} on $date in $unit, $zone, by $period")
                        .isEqualTo(records.answer(query, now.minus(1, step).toInstant()).ranges().first())
                }
            }
        }
    }

    /** The days beside [date], and those whose week, month or year holds it or follows the one that does. */
    private fun around(date: String): List<LocalDate> =
        listOf(-1L, 0L, 1L, 7L, 30L).map { LocalDate.parse(date).plusDays(it) }

    private fun windows(zone: String): List<Triple<RelativeTimeFilter, AggregationDateUnit, ChronoUnit>> = listOf(
        Triple(PeriodFilter(at, PeriodUnit.DAY, 0, zone), AggregationDateUnit.DAY, ChronoUnit.DAYS),
        Triple(RecentDaysFilter(at, 7, zone), AggregationDateUnit.DAY, ChronoUnit.DAYS),
        Triple(PeriodFilter(at, PeriodUnit.WEEK, 0, zone), AggregationDateUnit.WEEK, ChronoUnit.WEEKS),
        Triple(PeriodFilter(at, PeriodUnit.MONTH, 0, zone), AggregationDateUnit.MONTH, ChronoUnit.MONTHS),
        Triple(PeriodFilter(at, PeriodUnit.YEAR, 0, zone), AggregationDateUnit.YEAR, ChronoUnit.YEARS),
    )

    @Test
    fun `a relative window moves in a metric's filter, open on one side, and beside a bound the caller wrote`() {
        val now = Instant.parse("2026-03-08T16:00:00Z")
        val counted = previousAlong(day).copy(
            metrics = listOf(
                AggregationMetric.Count("amount", PeriodFilter(at, PeriodUnit.DAY, 0, NEW_YORK)),
                AggregationMetric.Derived("previous", DerivedExpression.Previous("amount", "day")),
            ),
            limit = 200,
        )
        epochDayRecords.answer(counted, now).ranges { it.metrics.first().filter }.assert()
            .containsExactly(listOf(">= 20521", "< 20522"), listOf(">= 20520", "< 20521"))
        // Until the 8th began, then until the 7th did.
        epochDayRecords.answer(previousAlong(day, EarlierDaysFilter(at, 1, NEW_YORK)), now).ranges().assert()
            .containsExactly(listOf("< 20521"), listOf("< 20520"))
        // Day 20520 began on the 7th, before the transition, so a day before it a day begins too.
        val beside = AndFilter(listOf(RecentDaysFilter(at, 7, NEW_YORK), LessThanFilter(at, 20520L)))
        epochDayRecords.answer(previousAlong(day, beside), now).ranges().assert()
            .containsExactly(listOf(">= 20515", "< 20522", "< 20520"), listOf(">= 20514", "< 20521", "< 20519"))
    }

    @Test
    fun `a bound in epoch days the caller wrote is refused where it lands between two counts`() {
        // March 8th in New York, as TODAY has it: which moments these counts were rounded from is not known.
        refuse(previousAlong(day, AndFilter(listOf(from(20521L), until(20522L)))))
        refuse(previousAlong(month, AndFilter(listOf(from(20545L), until(20575L)))))
        // One bound alone is refused as well, and is moved where the step crosses no transition.
        refuse(previousAlong(day, from(20521L)))
        epochDayRecords.answer(previousAlong(day, from(20560L)), Instant.now()).ranges().assert()
            .containsExactly(listOf(">= 20560"), listOf(">= 20559"))
        val step = PreviousStep(day, 1, null)
        // From day 20521, in spring, the step lands an hour past a midnight at UTC; from 20759, in fall, an hour before one.
        for (compared in comparisons) for (bound in listOf(20521L, 20759L)) {
            step.shift(compared(bound), epochDays).assert().describedAs(compared(bound).toString()).isNull()
        }
        for (compared in comparisons) for (bound in listOf(20520L, 20522L, 20560L, 20758L, 20760L)) {
            step.shift(compared(bound), epochDays).assert().isEqualTo(compared(bound - 1))
        }
        // `>` moves as `>=` the next day, so it is refused a day earlier: past 20520 and 20758.
        for (bound in listOf(20520L, 20758L)) step.shift(GreaterThanFilter(at, bound), epochDays).assert().isNull()
        for (bound in listOf(20521L, 20522L, 20560L, 20759L, 20760L)) {
            step.shift(GreaterThanFilter(at, bound), epochDays).assert().isEqualTo(from(bound))
        }
        val between = listOf(20520L to 20521L, 20521L to 20522L, 20758L to 20759L, 20759L to 20760L)
            .map { (lower, upper) -> BetweenFilter(at, lower, upper) }
            .flatMap { listOf<FilterExpression>(it, OrFilter(listOf(it)), NorFilter(listOf(it))) }
        val windows = listOf<FilterExpression>(
            AndFilter(listOf(until(20522L), AndFilter(listOf(from(20521L))))),
            AndFilter(listOf(GreaterThanFilter(at, 20520L), LessThanOrEqualFilter(at, 20521L))),
            // Neither before nor after the window, and either: a day's `ne`.
            NorFilter(listOf(until(20521L), from(20522L))),
            OrFilter(listOf(until(20521L), from(20522L))),
        )
        (between + windows).forEach { step.shift(it, epochDays).assert().describedAs(it.toString()).isNull() }
        step.shift(AndFilter(listOf(from(20560L), until(20561L))), epochDays).assert()
            .isEqualTo(AndFilter(listOf(from(20559L), until(20560L))))
        // A bound that equals the relative window's own is the caller's still, on either side of it.
        val now = Instant.parse("2026-03-08T16:00:00Z")
        val today = PeriodFilter(at, PeriodUnit.DAY, 0, NEW_YORK)
        refuse(previousAlong(day, AndFilter(listOf(today, from(20521L)))), now)
        refuse(previousAlong(day, AndFilter(listOf(from(20521L), today))), now)
    }

    @Test
    fun `a relative window of another zone than the group's moves in epoch days as bounds the caller wrote`() {
        // March 9th at UTC is New York's from 20:00 EDT on the 8th, a day before which is 01:00 at UTC on the 8th: rounded
        // there, both of its ends would be day 20521, and the earlier period silently empty.
        val today = previousAlong(day, PeriodFilter(at, PeriodUnit.DAY))
        refuse(today, Instant.parse("2026-03-09T12:00:00Z"))
        epochDayRecords.answer(today, Instant.parse("2026-04-15T12:00:00Z")).ranges().assert()
            .containsExactly(listOf(">= 20558", "< 20559"), listOf(">= 20557", "< 20558"))
        // Milliseconds hold the moments it moves to.
        Records.of(TimeUnit.MILLISECONDS, listOf(0L to 1)).answer(today, Instant.parse("2026-03-09T12:00:00Z"))
            .ranges().last().assert()
            .containsExactly(">= ${epoch("2026-03-08T01:00:00Z")}", "< ${epoch("2026-03-09T00:00:00Z")}")
    }

    @Test
    fun `days the earlier month lacks compare with its last day`() {
        val last = (20506..20512).map(Int::toDouble)
        // By PREVIOUS, one month back: the seven days until March 28th, the 30th, and December 30th.
        val expected = mapOf(
            "2026-03-28" to last,
            // The 24th to the 28th, then the 29th and the 30th: February 24th to 28th, and the 28th twice more.
            "2026-03-30" to last.drop(2) + listOf(20512.0, 20512.0),
            // November 24th to 30th.
            "2026-12-30" to (20781..20787).map(Int::toDouble),
        )
        for (unit in listOf(TimeUnit.DAYS, TimeUnit.HOURS, TimeUnit.MILLISECONDS)) {
            val records = Records.of(unit, (20454..20818).map { unit.convert(it.toLong(), TimeUnit.DAYS) to it })
            fun previousOn(date: String, filter: FilterExpression): List<Double?> =
                records.answer(previousAlong(utcDay, filter, AggregationDateUnit.MONTH), noonOf(date))
                    .previous.values.toList()
            for ((date, amounts) in expected) {
                previousOn(date, RecentDaysFilter(at, 7)).assert().describedAs("RECENT_DAYS on $date in $unit")
                    .isEqualTo(amounts)
            }
            for (date in listOf("2026-03-28", "2026-03-29", "2026-03-30", "2026-03-31")) {
                previousOn(date, PeriodFilter(at, PeriodUnit.DAY)).assert().describedAs("PERIOD(DAY) on $date in $unit")
                    .isEqualTo(listOf(20512.0))
            }
        }
    }

    @Test
    fun `a range past a day reads by PREVIOUS what the one from the next day does`() {
        // March 29th to 31st in epoch days: each compares with February 28th.
        val past = LessThanOrEqualFilter(at, 20540L)
        for (begins in listOf(GreaterThanFilter(at, 20540L), NorFilter(listOf(past)), from(20541L))) {
            val query = previousAlong(utcDay, AndFilter(listOf(begins, until(20544L))), AggregationDateUnit.MONTH)
            epochDayRecords.answer(query, noonOf("2026-04-15")).previous.values.toList().assert()
                .describedAs("${begins.operator}").isEqualTo(listOf(20512.0, 20512.0, 20512.0))
        }
    }

    @Test
    fun `the end of a range that begins a day the earlier month lacks moves to the end of that month`() {
        // RECENT_DAYS and TODAY, in epoch days: the earlier range ends with February, or November.
        fun rangeOn(date: String, filter: FilterExpression, along: AggregationGroup.DateHistogram = utcDay) =
            epochDayRecords.answer(previousAlong(along, filter, AggregationDateUnit.MONTH), noonOf(date))
                .ranges().last()
        rangeOn("2026-03-28", RecentDaysFilter(at, 7)).assert().containsExactly(">= 20506", "< 20513")
        rangeOn("2026-03-30", RecentDaysFilter(at, 7)).assert().containsExactly(">= 20508", "< 20513")
        rangeOn("2026-12-30", RecentDaysFilter(at, 7)).assert().containsExactly(">= 20781", "< 20788")
        rangeOn(
            "2026-03-30",
            PeriodFilter(at, PeriodUnit.DAY, 0, NEW_YORK),
            day
        ).assert().containsExactly(">= 20513", "< 20514")

        // The same end as the caller writes it.
        val step = PreviousStep(utcDay, 1, AggregationDateUnit.MONTH)
        val march = epoch("2026-03-01T00:00:00Z")
        for (end in listOf("2026-03-29", "2026-03-30", "2026-03-31")) {
            step.shift(until(epoch("${end}T00:00:00Z")), null).assert().describedAs(end).isEqualTo(until(march))
            step.shift(until(end), Temporal.Date).assert().isEqualTo(until("2026-03-01"))
            step.shift(until("${end}T00:00:00Z"), Temporal.Date).assert().isEqualTo(until("2026-03-01T00:00:00Z"))
        }
        // March 28th has its day in February: a range until it leaves February 28th out.
        step.shift(until(20540L), epochDays).assert().isEqualTo(until(20512L))
        // An end within a day moves to the same local time, and a bound that is in the range is no end past it.
        step.shift(until(epoch("2026-03-30T12:00:00Z")), null).assert()
            .isEqualTo(until(epoch("2026-02-28T12:00:00Z")))
        step.shift(LessThanOrEqualFilter(at, 20542L), epochDays).assert().isEqualTo(LessThanOrEqualFilter(at, 20512L))
        step.shift(BetweenFilter(at, 20536L, 20542L), epochDays).assert().isEqualTo(BetweenFilter(at, 20508L, 20512L))
        step.shift(from(20542L), epochDays).assert().isEqualTo(from(20512L))
        // In a `nor` the end is `>=`, and `<` is where the range begins.
        step.shift(NorFilter(listOf(from(20543L))), epochDays).assert().isEqualTo(NorFilter(listOf(from(20513L))))
        step.shift(NorFilter(listOf(until(20542L))), epochDays).assert().isEqualTo(NorFilter(listOf(until(20512L))))
        // Along any buckets, and in a zone whose days begin between two counts.
        val utcMonth = AggregationGroup.DateHistogram(at, "month", AggregationDateUnit.MONTH)
        PreviousStep(utcMonth, 1, AggregationDateUnit.MONTH).shift(until(20543L), epochDays).assert()
            .isEqualTo(until(20513L))
        val shanghai = PreviousStep(
            AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, "Asia/Shanghai"),
            1,
            AggregationDateUnit.MONTH,
        )
        shanghai.shift(AndFilter(listOf(from(20542L), until(20543L))), epochDays).assert()
            .isEqualTo(AndFilter(listOf(from(20512L), until(20513L))))
        // One bucket back is no calendar step: the end moves by a day.
        PreviousStep(utcDay, 1, null).shift(until(20543L), epochDays).assert().isEqualTo(until(20542L))
    }

    @Test
    fun `by every period a query may step by, whole buckets shift to whole buckets`() {
        val units = AggregationDateUnit.entries
        val admitted = units.associateWith { unit -> units.filter { admits(unit, it) } }
        // A month may end within a week, and a range up to a day it lacks moves to its end: weeks step by weeks alone.
        admitted.getValue(AggregationDateUnit.WEEK).assert().containsExactly(AggregationDateUnit.WEEK)
        // Two years, of which 2028 has a February 29th.
        val days = generateSequence(LocalDate.parse("2027-01-01")) { it.plusDays(1) }
            .takeWhile { it.year < 2029 }.map { it.atStartOfDay(ZoneOffset.UTC).toInstant() }.toList()
        for ((unit, periods) in admitted) for (period in periods) {
            val buckets = DateBuckets(unit, ZoneOffset.UTC)
            val step = PreviousStep(AggregationGroup.DateHistogram(at, "bucket", unit), 1, period)
            for (end in days.filter { buckets.start(it) == it }) {
                val moved = step.shift(until(end.toEpochMilli()), null) as LessThanFilter
                val earlier = Instant.ofEpochMilli(moved.value as Long)
                buckets.start(earlier).assert().describedAs("$unit until $end by $period").isEqualTo(earlier)
            }
        }
    }

    /** Whether a query may group by [unit] and step back by [period]. */
    private fun admits(unit: AggregationDateUnit, period: AggregationDateUnit): Boolean = try {
        previousAlong(AggregationGroup.DateHistogram(at, "bucket", unit), period = period)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    @Test
    fun `a day the earlier month lacks moves to its last day, and a range within such days is refused`() {
        // TODAY in New York on March 30th, by month: February 28th.
        val answer = epochDayRecords.answer(
            previousAlong(day, PeriodFilter(at, PeriodUnit.DAY, 0, NEW_YORK), AggregationDateUnit.MONTH),
            Instant.parse("2026-03-30T16:00:00Z"),
        )
        answer.ranges().assert().containsExactly(listOf(">= 20543", "< 20544"), listOf(">= 20513", "< 20514"))
        answer.previous.values.toList().assert().containsExactly(20513.0)
        // The same day as the caller writes it, until the next one or until its last millisecond.
        val step = PreviousStep(day, 1, AggregationDateUnit.MONTH)
        val start = from(epoch("2026-03-30T04:00:00Z"))
        val next = epoch("2026-03-31T04:00:00Z")
        val earlier = from(epoch("2026-02-28T05:00:00Z"))
        val march = epoch("2026-03-01T05:00:00Z")
        step.shift(AndFilter(listOf(start, until(next))), null).assert()
            .isEqualTo(AndFilter(listOf(earlier, until(march))))
        step.shift(AndFilter(listOf(start, LessThanOrEqualFilter(at, next - 1))), null).assert()
            .isEqualTo(AndFilter(listOf(earlier, LessThanOrEqualFilter(at, march - 1))))
        // From noon of the 29th: to noon of the 30th, and to its end, both of which hold a part of the 28th alone.
        val noon = from(epoch("2026-03-29T16:00:00Z"))
        step.shift(AndFilter(listOf(noon, until(epoch("2026-03-30T16:00:00Z")))), null).assert().isNull()
        step.shift(AndFilter(listOf(noon, until(next))), null).assert().isNull()
        step.shift(BetweenFilter(at, epoch("2026-03-29T16:00:00Z"), epoch("2026-03-30T15:00:00Z")), null)
            .assert().isNull()
        // A range the caller wrote empty is not refused: it has no bucket to compare.
        step.shift(AndFilter(listOf(until(next), from(next))), null).assert().isNotNull()
    }

    @Test
    fun `a BETWEEN of an or or a nor whose ends cross moved back is refused, whether it holds text or counts`() {
        val kept = BetweenFilter(at, "2026-03-10T00:00:00Z", "2026-03-11T00:00:00Z")
        // Noon of March 29th and the morning of the 30th: noon of February 28th and the morning before it.
        val crossing = BetweenFilter(at, "2026-03-29T12:00:00Z", "2026-03-30T06:00:00Z")
        for (filter in listOf(OrFilter(listOf(crossing, kept)), NorFilter(listOf(kept, crossing)))) {
            refuse(previousAlong(utcDay, filter, AggregationDateUnit.MONTH), records = dateRecords)
        }
        val step = PreviousStep(utcDay, 1, AggregationDateUnit.MONTH)
        val london = PreviousStep(
            AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, "Europe/London"),
            1,
            AggregationDateUnit.MONTH,
        )
        fun assertRefused(range: BetweenFilter, temporal: Temporal, previous: PreviousStep = step) {
            for (filter in listOf(OrFilter(listOf(range)), NorFilter(listOf(range)))) {
                previous.shift(filter, temporal).assert()
                    .describedAs("${filter.operator} of ${range.lowerBound} to ${range.upperBound}").isNull()
            }
        }
        // In each form a date is written in, and in counts.
        assertRefused(BetweenFilter(at, "2026-03-29T14:00:00+02:00", "2026-03-30T08:00:00+02:00"), Temporal.Date)
        assertRefused(BetweenFilter(at, "2026-03-29T12:00:00", "2026-03-30T06:00:00"), Temporal.Date)
        assertRefused(BetweenFilter(at, "2026-03-29t12:00:00z", "2026-03-30T06:00:00Z"), Temporal.Date)
        assertRefused(
            BetweenFilter(at, epoch("2026-03-29T12:00:00Z"), epoch("2026-03-30T06:00:00Z")),
            Temporal.Epoch(TimeUnit.MILLISECONDS),
        )
        // A date alone is midnight at UTC: 01:00 in London on October 30th, whose clocks then go back, 00:00 on the 31st.
        assertRefused(BetweenFilter(at, "2022-10-30", "2022-10-31"), Temporal.Date, london)
        // From the morning until noon, the same two days stay a range.
        val untilNoon = BetweenFilter(at, "2026-03-29T06:00:00Z", "2026-03-30T12:00:00Z")
        val movedKept = BetweenFilter(at, "2026-02-10T00:00:00Z", "2026-02-11T00:00:00Z")
        val movedUntilNoon = BetweenFilter(at, "2026-02-28T06:00:00Z", "2026-02-28T12:00:00Z")
        step.shift(OrFilter(listOf(kept, untilNoon)), Temporal.Date).assert()
            .isEqualTo(OrFilter(listOf(movedKept, movedUntilNoon)))
        step.shift(NorFilter(listOf(kept, untilNoon)), Temporal.Date).assert()
            .isEqualTo(NorFilter(listOf(movedKept, movedUntilNoon)))
    }

    @Test
    fun `a relative window as a BETWEEN moves whole in an or, and is refused in a nor where its ends meet`() {
        val step = PreviousStep(utcDay, 1, AggregationDateUnit.MONTH)
        // March 30th: February 28th whole. A `nor` holds what lies past the window, so its end moves to the 28th too.
        val window = TimeWindow.of(PeriodFilter(at, PeriodUnit.DAY), noonOf("2026-03-30"))
        val lastDay = listOf<Pair<Temporal, BetweenFilter>>(
            epochDays to BetweenFilter(at, 20512L, 20512L),
            Temporal.Date to BetweenFilter(at, epoch("2026-02-28T00:00:00Z"), "2026-02-28T23:59:59.999999999Z"),
        )
        for ((temporal, moved) in lastDay) {
            val today = window.on(at, temporal, arrayValued = true)
            step.shift(OrFilter(listOf(today)), temporal) { window }.assert().isEqualTo(OrFilter(listOf(moved)))
            step.shift(NorFilter(listOf(today)), temporal) { window }.assert().describedAs("$temporal").isNull()
        }
    }

    @Test
    fun `the millisecond a date's IN, NE and NOT_IN compare at moves whole to the last day of the earlier month`() {
        val lastDay = "2026-03-30T12:00:00Z"
        val other = "2026-03-10T12:00:00Z"
        val movedLastDay = BetweenFilter(at, "2026-02-28T12:00:00Z", "2026-02-28T12:00:00.000999999Z")
        val movedOther = BetweenFilter(at, "2026-02-10T12:00:00Z", "2026-02-10T12:00:00.000999999Z")
        val step = PreviousStep(utcDay, 1, AggregationDateUnit.MONTH)
        val expected = listOf<Pair<FilterExpression, FilterExpression>>(
            InFilter(at, listOf(lastDay, other)) to OrFilter(listOf(movedLastDay, movedOther)),
            // One value is its range alone.
            InFilter(at, listOf(lastDay)) to movedLastDay,
            NotEqualFilter(at, lastDay) to NorFilter(listOf(movedLastDay)),
            NotInFilter(at, listOf(lastDay, other)) to NorFilter(listOf(movedLastDay, movedOther)),
        )
        for ((filter, moved) in expected) {
            step.shift(DateOperands.lower(filter), Temporal.Date).assert().isEqualTo(moved)
            // Admitted, and sent so for the earlier period.
            val query = previousAlong(utcDay, filter, AggregationDateUnit.MONTH)
            dateRecords.answer(query, noonOf("2026-03-31")).sent.last().filter.leaves().assert()
                .isEqualTo(moved.leaves())
        }
    }

    private fun noonOf(date: String): Instant = Instant.parse("${date}T12:00:00Z")

    private fun refuse(query: AggregationQuery, now: Instant = Instant.now(), records: Records = epochDayRecords) {
        assertThrows<QuerySchemaValidationException> { records.answer(query, now) }
            .violation.assert().isEqualTo(QueryViolation.PreviousUnshiftable(at))
    }

    /** Each hour's PREVIOUS amount, by bucket key, over records of [amounts] at their instants. */
    private fun previous(amounts: List<Pair<String, Int>>): Map<Long, Double?> =
        Records.of(TimeUnit.MILLISECONDS, amounts.map { (instant, amount) -> epoch(instant) to amount })
            .answer(previousAlong(hour), Instant.now()).previous

    /** The amounts [filter] keeps, summed in the buckets of [along], each beside the sum one bucket or [period] before. */
    private fun previousAlong(
        along: AggregationGroup.DateHistogram,
        filter: FilterExpression = MatchAllFilter,
        period: AggregationDateUnit? = null,
    ) = AggregationQuery(
        filter = filter,
        groupBy = listOf(along),
        metrics = listOf(
            AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("amount")),
                "amount",
            ),
            AggregationMetric.Derived("previous", DerivedExpression.Previous("amount", along.alias, period = period)),
        ),
        sort = listOf(Sort(QueryField(along.alias), Sort.Direction.ASC)),
    )

    /** What a query answered: each bucket's PREVIOUS value by its key, and the queries its storage was sent. */
    private class Answer(val previous: Map<Long, Double?>, val sent: List<AggregationQuery>) {
        /** The bounds of the filter each query sent holds, in their order. */
        fun ranges(filter: (AggregationQuery) -> FilterExpression = { it.filter }): List<List<String>> =
            sent.map { query -> filter(query).leaves().map(::text) }

        private fun text(bound: FilterExpression): String = when (bound) {
            is GreaterThanOrEqualFilter -> ">= ${bound.value}"
            is LessThanFilter -> "< ${bound.value}"
            else -> bound.toString()
        }
    }

    private class SentQueries(private val backend: QueryBackend) : QueryBackend by backend {
        val sent = mutableListOf<AggregationQuery>()

        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
            sent += query.query
            return backend.aggregate(query, window)
        }
    }

    /** A dataset whose `at` counts a unit since the epoch, or is a date's text. */
    private class Records(private val backend: QueryBackend, private val schema: QueryModelSchema) {
        fun answer(query: AggregationQuery, now: Instant): Answer {
            val admitted = QueryAdmission.Trusted.aggregate(query, schema, now = now)
            val recorded = SentQueries(backend)
            val rows = runBlocking { recorded.aggregate(admitted).toList() }
            val key = query.groupBy.single().alias
            val previous = rows.associate { row ->
                row.path(key).longValue() to row.path("previous").takeUnless { it.isNull }?.doubleValue()
            }
            return Answer(previous, recorded.sent)
        }

        companion object {
            /** A record of each of [amounts], at its count of [unit]. */
            fun of(unit: TimeUnit, amounts: List<Pair<Long, Int>>): Records = of(
                amounts.map { (count, amount) -> record(amount).put("at", count) },
                QueryValueType.INTEGER,
                Temporal.Epoch(unit),
            )

            /** A record of each of [amounts], at its date-time. */
            fun ofDates(amounts: List<Pair<String, Int>>): Records = of(
                amounts.map { (date, amount) -> record(amount).put("at", date) },
                QueryValueType.STRING,
                Temporal.Date,
            )

            private fun record(amount: Int): ObjectNode =
                WowJson.mapper.createObjectNode().put("tenant", "t").put("amount", amount)

            private fun of(records: List<ObjectNode>, type: QueryValueType, temporal: Temporal): Records {
                val storage = InMemoryDatasetStorage()
                val rows = records.mapIndexed { index, record -> record.put("id", "r$index") }
                val dataset = QueryDataset.of(DatasetName.of("dst", "previous")) {
                    tenant("tenant")
                    identity("id")
                    storage(storage.put("previous", rows))
                    field("id") { types(QueryValueType.STRING) }
                    field("tenant") { types(QueryValueType.STRING) }
                    field("at") {
                        types(type)
                        semantic(temporal)
                    }
                    field("amount") { types(QueryValueType.INTEGER) }
                }
                val datasets = QueryDatasets(listOf(dataset))
                val catalog = QuerySchemaCatalog(
                    storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
                    compiler = QueryModelCompiler.of(datasets = datasets),
                    datasets = datasets,
                )
                val schema = runBlocking { catalog.schema(QueryModelRef.Dataset(dataset.name)) }
                return Records(checkNotNull(storage.binding(dataset)).backend, schema)
            }
        }
    }

    private companion object {
        const val NEW_YORK = "America/New_York"

        val epochDays = Temporal.Epoch(TimeUnit.DAYS)

        /** A record on each day from 2026-02-01 to 2026-05-31, whose amount is the day's count. */
        val epochDayRecords: Records = Records.of(TimeUnit.DAYS, (20485..20604).map { it.toLong() to it })

        /** A record on the last day of February 2026, and on the 29th of March. */
        val dateRecords: Records = Records.ofDates(listOf("2026-02-28T09:00:00Z" to 1, "2026-03-29T18:00:00Z" to 2))
    }
}
