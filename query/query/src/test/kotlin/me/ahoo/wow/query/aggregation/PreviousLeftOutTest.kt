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
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.QueryAdmission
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
import java.util.concurrent.TimeUnit

/**
 * What a filter leaves out of the earlier period a PREVIOUS step reads. A month back, March 28th to 31st all compare
 * with February 28th, so a filter that holds one of them and leaves out February 28th once moved is refused, whichever
 * of its conditions leave it out: that day's earlier value would silently be missing.
 *
 * In epoch days March 28th is 20540 and February 28th 20512.
 */
class PreviousLeftOutTest {
    private val at = QueryField("at")
    private val days = Temporal.Epoch(TimeUnit.DAYS)
    private val hours = Temporal.Epoch(TimeUnit.HOURS)
    private val millis = Temporal.Epoch(TimeUnit.MILLISECONDS)
    private val dayByMonth = step(AggregationDateUnit.DAY, AggregationDateUnit.MONTH)
    private val hourByMonth = step(AggregationDateUnit.HOUR, AggregationDateUnit.MONTH)

    private fun step(along: AggregationDateUnit, period: AggregationDateUnit?, zone: String = "UTC"): PreviousStep =
        PreviousStep(AggregationGroup.DateHistogram(at, "bucket", along, zone), 1, period)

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
