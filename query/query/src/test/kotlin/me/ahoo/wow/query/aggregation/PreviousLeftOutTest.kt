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
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.DerivedExpression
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
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.resolve.TimeWindow
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * What a filter leaves out of the earlier period a PREVIOUS step reads. A month back, March 28th to 31st all compare
 * with February 28th, so a filter that holds one of them and leaves out February 28th once moved is refused, whichever
 * of its conditions leave it out: that day's earlier value would silently be missing.
 *
 * By the month without a period, March 28th compares with February 28th alone, and the 29th to the 31st with no day: a
 * range that holds March to those days only is refused too, and no bound among them cuts into the days April compares
 * with.
 *
 * In epoch days February 1st is 20485, the 28th 20512, March 28th 20540, and April 1st 20544.
 */
class PreviousLeftOutTest {
    private val at = QueryField("at")
    private val days = Temporal.Epoch(TimeUnit.DAYS)
    private val hours = Temporal.Epoch(TimeUnit.HOURS)
    private val millis = Temporal.Epoch(TimeUnit.MILLISECONDS)
    private val dayByMonth = step(AggregationDateUnit.DAY, AggregationDateUnit.MONTH)
    private val hourByMonth = step(AggregationDateUnit.HOUR, AggregationDateUnit.MONTH)

    private val monthBefore = step(AggregationDateUnit.MONTH, null)
    private val twoMonthsBefore = step(AggregationDateUnit.MONTH, null, shift = 2)

    private fun step(
        along: AggregationDateUnit,
        period: AggregationDateUnit?,
        zone: String = "UTC",
        shift: Int = 1,
    ): PreviousStep = PreviousStep(AggregationGroup.DateHistogram(at, "bucket", along, zone), shift, period)

    private fun from(bound: Any): FilterExpression = GreaterThanOrEqualFilter(at, bound)

    private fun until(bound: Any): FilterExpression = LessThanFilter(at, bound)

    private fun or(vararg operands: FilterExpression): FilterExpression = OrFilter(operands.toList())

    private fun and(vararg operands: FilterExpression): FilterExpression = AndFilter(operands.toList())

    private fun allBut(first: Any, last: Any): FilterExpression = NorFilter(listOf(BetweenFilter(at, first, last)))

    @Test
    fun `an NE that leaves out the day others compare with is refused`() {
        for (day in 20540L..20543L) {
            dayByMonth.shift(NotEqualFilter(at, day), days).assert().describedAs("$day").isNull()
        }
        // March 27th and April 1st are the only days that compare with February 27th and March 1st.
        dayByMonth.shift(NotEqualFilter(at, 20539L), days).assert().isEqualTo(NotEqualFilter(at, 20511L))
        dayByMonth.shift(NotEqualFilter(at, 20544L), days).assert().isEqualTo(NotEqualFilter(at, 20513L))
        // A bucket back, each day compares with one of its own.
        step(AggregationDateUnit.DAY, null).shift(NotEqualFilter(at, 20541L), days).assert()
            .isEqualTo(NotEqualFilter(at, 20540L))
        // 10:00 on March 28th: by the hour, that of the 29th compares with what is left out; by the day, with the rest.
        hourByMonth.shift(NotEqualFilter(at, 492970L), hours).assert().isNull()
        dayByMonth.shift(NotEqualFilter(at, 492970L), hours).assert().isEqualTo(NotEqualFilter(at, 492298L))
    }

    @Test
    fun `a NOT_IN that leaves out the day others compare with is refused`() {
        dayByMonth.shift(NotInFilter(at, listOf(20530L, 20541L)), days).assert().isNull()
        dayByMonth.shift(NotInFilter(at, listOf(20530L, 20531L)), days).assert()
            .isEqualTo(NotInFilter(at, listOf(20502L, 20503L)))
    }

    @Test
    fun `a NOR of a BETWEEN that leaves out what a bucket compares with is refused`() {
        dayByMonth.shift(allBut(20534L, 20540L), days).assert().isNull()
        dayByMonth.shift(allBut(20530L, 20534L), days).assert().isEqualTo(allBut(20502L, 20506L))
        // By the hour, no bucket beside the hour left out compares with it, but the same hour of the next day does.
        val anHour = allBut("2026-03-28T10:00:00Z", "2026-03-28T10:59:59.999Z")
        hourByMonth.shift(anHour, Temporal.Date).assert().isNull()
        dayByMonth.shift(anHour, Temporal.Date).assert()
            .isEqualTo(allBut("2026-02-28T10:00:00Z", "2026-02-28T10:59:59.999Z"))
    }

    @Test
    fun `an hour that goes on after the next one is judged by each count it holds`() {
        // Chatham's clocks go back within an hour, at 14:00Z on 2026-04-04, epoch hour 493142: 02:00 goes on there, and
        // compares with 01:00, whose one count is 493140.
        val hourBefore = step(AggregationDateUnit.HOUR, null, "Pacific/Chatham")
        hourBefore.shift(allBut(493139L, 493141L), hours).assert().isNull()
        hourBefore.shift(allBut(493139L, 493140L), hours).assert().isEqualTo(allBut(493138L, 493139L))
    }

    @Test
    fun `an OR and a bound beside it that each move alone are refused where they leave nothing together`() {
        // Not March 28th, nor the 29th before noon; and before 06:00 on the 30th. From noon of the 29th to that morning
        // is from noon of February 28th to the morning before it.
        val either = or(until("2026-03-28T00:00:00Z"), from("2026-03-29T12:00:00Z"))
        val movedEither = or(until("2026-02-28T00:00:00Z"), from("2026-02-28T12:00:00Z"))
        val morning = until("2026-03-30T06:00:00Z")
        dayByMonth.shift(either, Temporal.Date).assert().isEqualTo(movedEither)
        dayByMonth.shift(morning, Temporal.Date).assert().isEqualTo(until("2026-02-28T06:00:00Z"))
        dayByMonth.shift(and(either, morning), Temporal.Date).assert().isNull()
        dayByMonth.shift(and(morning, either), Temporal.Date).assert().isNull()
        // So they are where the OR holds the first hours of the 28th, which are no counterpart of that range either.
        val firstHours = or(until("2026-03-28T06:00:00Z"), from("2026-03-29T12:00:00Z"))
        dayByMonth.shift(firstHours, Temporal.Date).assert().isNotNull()
        dayByMonth.shift(and(firstHours, morning), Temporal.Date).assert().isNull()
        // Until the evening the range is one still.
        dayByMonth.shift(and(either, until("2026-03-30T18:00:00Z")), Temporal.Date).assert()
            .isEqualTo(and(movedEither, until("2026-02-28T18:00:00Z")))
    }

    @Test
    fun `the query's filter and the metric's that each move alone are refused where they leave nothing together`() {
        val either = or(until(epoch("2026-03-28T00:00:00Z")), from(epoch("2026-03-29T12:00:00Z")))
        val noon = from(epoch("2026-03-29T12:00:00Z"))
        val morning = until(epoch("2026-03-30T06:00:00Z"))
        for (begins in listOf(either, noon)) for ((root, own) in listOf(begins to morning, morning to begins)) {
            assertThrows<QuerySchemaValidationException> { admit(counted(root, own)) }
                .violation.assert().isEqualTo(QueryViolation.PreviousUnshiftable(at))
            admit(counted(root, MatchAllFilter))
            admit(counted(MatchAllFilter, own))
            // A metric no window reads is none of the earlier period's concern.
            admit(counted(root, MatchAllFilter, AggregationMetric.Count("unread", own)))
        }
        // Until the evening the range is one still.
        admit(counted(either, until(epoch("2026-03-30T18:00:00Z"))))
    }

    @Test
    fun `the query's filter and an element metric's are not judged together`() {
        // The query's holds a record to any one of its elements, so it does not bound those the metric counts.
        val root = from(epoch("2026-03-29T12:00:00Z"))
        val own = until(epoch("2026-03-30T06:00:00Z"))
        val query = counted(root, own)
        dayByMonth.shiftMetrics(query, millis, root = root).assert().isNull()
        dayByMonth.shiftMetrics(query, millis).assert().isNotNull()
        val expanded = query.copy(elements = listOf(AggregationElement(QueryField("lines"))))
        dayByMonth.shiftMetrics(expanded, millis, root = root).assert()
            .isEqualTo(mapOf("counted" to until(epoch("2026-02-28T06:00:00Z"))))
    }

    @Test
    fun `by the month, a range that begins past the last day of the earlier month is refused`() {
        monthBefore.shift(from("2026-03-29T00:00:00Z"), Temporal.Date).assert().isNull()
        monthBefore.shift(from(epoch("2026-03-29T00:00:00Z")), millis).assert().isNull()
        monthBefore.shift(from(20541L), days).assert().isNull()
        monthBefore.shift(GreaterThanFilter(at, 20540L), days).assert().isNull()
        monthBefore.shift(BetweenFilter(at, 20541L, 20543L), days).assert().isNull()
        // From the 28th, March reads February's.
        monthBefore.shift(from("2026-03-28T00:00:00Z"), Temporal.Date).assert().isEqualTo(from("2026-02-28T00:00:00Z"))
        // Two months back, February has no counterpart of April 30th either, and May's days compare with all of March.
        twoMonthsBefore.shift(from(20573L), days).assert().isNull()
        twoMonthsBefore.shift(from(20571L), days).assert().isEqualTo(from(20512L))
        // A month asked whole, and the next: April 1st on compares with March 1st on.
        monthBefore.shift(from(20544L), days).assert().isEqualTo(from(20513L))
    }

    @Test
    fun `by the month, the last 30 days are refused where they hold March to days February lacks`() {
        // On April 29th they begin with March 31st, and on the 28th with the 30th.
        for (now in listOf("2026-04-29T12:00:00Z", "2026-04-28T12:00:00Z")) {
            for (field in listOf(days, millis, Temporal.Date)) {
                recent(monthBefore, 30, now, field).assert().describedAs("$now on $field").isNull()
            }
        }
        // On April 26th they begin with the 28th, and read February 28th until March 27th.
        recent(monthBefore, 30, "2026-04-26T12:00:00Z", days).assert().isEqualTo(and(from(20512L), until(20539L)))
    }

    @Test
    fun `by the month, a day the earlier month lacks is refused where a filter equals it or leaves it out`() {
        for (day in 20541L..20543L) {
            val filters = listOf(
                NotEqualFilter(at, day),
                NotInFilter(at, listOf(20520L, day)),
                EqualFilter(at, day),
                InFilter(at, listOf(20520L, day)),
            )
            for (filter in filters) monthBefore.shift(filter, days).assert().describedAs("$filter").isNull()
        }
        // As admission lowers a date's `ne`.
        val lowered = allBut("2026-03-31T00:00:00Z", "2026-03-31T00:00:00.000999999Z")
        monthBefore.shift(lowered, Temporal.Date).assert().isNull()
        // February 28th is no other day's: all but March 28th is all but that.
        monthBefore.shift(NotEqualFilter(at, 20540L), days).assert().isEqualTo(NotEqualFilter(at, 20512L))
        // What a longer range leaves out stops at the end of February too.
        monthBefore.shift(allBut(20540L, 20543L), days).assert().isEqualTo(allBut(20512L, 20512L))
    }

    @Test
    fun `by the month, a range to a day the earlier month lacks reads to its end, and no day of the next`() {
        // March 1st to 30th, and to the 31st: all of February.
        monthBefore.shift(and(from(20513L), until(20543L)), days).assert().isEqualTo(and(from(20485L), until(20513L)))
        monthBefore.shift(BetweenFilter(at, 20513L, 20543L), days).assert().isEqualTo(BetweenFilter(at, 20485L, 20512L))
        monthBefore.shift(and(from(20513L), LessThanOrEqualFilter(at, 20543L)), days).assert()
            .isEqualTo(and(from(20485L), LessThanOrEqualFilter(at, 20512L)))
        monthBefore.shift(BetweenFilter(at, "2026-03-01T00:00:00Z", "2026-03-31T00:00:00Z"), Temporal.Date).assert()
            .isEqualTo(BetweenFilter(at, "2026-02-01T00:00:00Z", "2026-02-28T23:59:59.999999999Z"))
        // March 15th to April 29th: February 15th to March 29th, April's as they were.
        monthBefore.shift(and(from(20527L), until(20573L)), days).assert().isEqualTo(and(from(20499L), until(20542L)))
        // In New York a month ends between two epoch days: day 20513 is still February there, and 20514 is not.
        step(AggregationDateUnit.MONTH, null, "America/New_York").shift(until(20543L), days).assert()
            .isEqualTo(until(20514L))
    }

    @Test
    fun `by the month, a window open to the future keeps the first day of the month it stops before`() {
        val noon = TimeWindow(ZonedDateTime.parse("2026-03-31T12:00:00Z[UTC]"), null)
        // Past noon of March 31st the next epoch day is April 1st, and all of March compares with April.
        monthBefore.shift(GreaterThanFilter(at, 20543L), days) { noon }.assert()
            .isEqualTo(GreaterThanFilter(at, 20512L))
        // In milliseconds it holds March's last hours, which nothing of February compares with.
        val asked = GreaterThanFilter(at, epoch("2026-03-31T12:00:00Z"))
        monthBefore.shift(asked, millis) { noon }.assert().isNull()
    }

    @Test
    fun `a set of counts is the ranges that hold them, joined where nothing lies between`() {
        val counts = Counts.of(listOf(5L..7L, 1L..3L, 4L..4L, 12L..14L, 13L..20L, LongRange.EMPTY))
        counts.ranges.assert().isEqualTo(listOf(1L..7L, 12L..20L))
        (!counts).ranges.assert().isEqualTo(listOf(Long.MIN_VALUE..0L, 8L..11L, 21L..Long.MAX_VALUE))
        (!Counts.EVERY).ranges.assert().isEmpty()
        counts.not().not().ranges.assert().isEqualTo(counts.ranges)
        Counts.all(listOf(counts, Counts.of(listOf(6L..12L)))).ranges.assert().isEqualTo(listOf(6L..7L, 12L..12L))
        Counts.any(listOf(counts, Counts.NONE)).ranges.assert().isEqualTo(counts.ranges)
        counts.firstIn(3L..30L).assert().isEqualTo(3L)
        counts.firstIn(8L..30L).assert().isEqualTo(12L)
        counts.firstIn(8L..11L).assert().isNull()
        counts.firstIn(21L..Long.MAX_VALUE).assert().isNull()
        (7L in counts).assert().isTrue()
        (8L in counts).assert().isFalse()
    }

    /** The last [count] days at [now], as they are asked of a field of [temporal], moved back by [step]. */
    private fun recent(step: PreviousStep, count: Int, now: String, temporal: Temporal): FilterExpression? {
        val window = TimeWindow.of(RecentDaysFilter(at, count, "UTC"), Instant.parse(now))
        return step.shift(window.on(at, temporal, arrayValued = false), temporal) { window }
    }

    private fun epoch(text: String): Long = Instant.parse(text).toEpochMilli()

    /** The records [root] keeps, by the day; those of them [own] keeps, counted beside the count of a month before. */
    private fun counted(root: FilterExpression, own: FilterExpression, vararg others: AggregationMetric) =
        AggregationQuery(
            filter = root,
            groupBy = listOf(dayByMonth.along),
            metrics = listOf(
                AggregationMetric.Count("counted", own),
                AggregationMetric.Derived(
                    "previous",
                    DerivedExpression.Previous("counted", dayByMonth.along.alias, period = dayByMonth.period),
                ),
            ) + others,
        )

    private fun admit(query: AggregationQuery) {
        QueryAdmission.Trusted.aggregate(query, schema)
    }

    private val schema = boundSchemaFixture(
        objectFixture(
            "aggregateId" to scalarFixture(),
            "deleted" to scalarFixture(QueryValueType.BOOLEAN),
            "at" to scalarFixture(QueryValueType.INTEGER, millis),
        ),
    )
}
