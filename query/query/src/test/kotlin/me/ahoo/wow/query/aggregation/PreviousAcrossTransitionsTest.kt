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
import me.ahoo.wow.api.query.FieldPredicate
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
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.ThisMonthFilter
import me.ahoo.wow.api.query.ThisWeekFilter
import me.ahoo.wow.api.query.ThisYearFilter
import me.ahoo.wow.api.query.TodayFilter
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
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

/**
 * PREVIOUS along an hourly histogram in a zone with daylight saving time (#5482): a step is one bucket of the
 * histogram's own sequence, so it reaches the bucket before across both transitions, never its own, and the range it
 * reads moves with it: a whole window to a whole window, or the query is refused.
 */
class PreviousAcrossTransitionsTest {
    private val at = QueryField("at")
    private val hour = AggregationGroup.DateHistogram(at, "hour", AggregationDateUnit.HOUR, NEW_YORK)
    private val day = AggregationGroup.DateHistogram(at, "day", AggregationDateUnit.DAY, NEW_YORK)
    private val month = AggregationGroup.DateHistogram(at, "month", AggregationDateUnit.MONTH, NEW_YORK)

    private fun epoch(text: String): Long = Instant.parse(text).toEpochMilli()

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
    fun `a bound in epoch days moves to the first day at or after its moved instant`() {
        val step = PreviousStep(day, 1, AggregationDateUnit.MONTH)
        // 2026-11-30T00:00:00Z (day 20787) is 2026-11-29 19:00 EST -> minus 1 month is 2026-10-29 19:00 EDT (2026-10-29T23:00:00Z),
        // so >= must ceiling to 2026-10-30T00:00:00Z (day 20756), not floor to 20755.
        val shifted = step.shift(GreaterThanOrEqualFilter(at, 20787L), epochDays) as GreaterThanOrEqualFilter
        shifted.value.assert().isEqualTo(20756L)
        // Equality on a day whose shifted instant is not a whole UTC day cannot be represented and returns null.
        step.shift(EqualFilter(at, 20787L), epochDays).assert().isNull()
        step.shift(NotEqualFilter(at, 20787L), epochDays).assert().isNull()
        step.shift(InFilter(at, listOf(20786L, 20787L)), epochDays).assert().isNull()
        step.shift(NotInFilter(at, listOf(20787L)), epochDays).assert().isNull()
        // A range within the one day is that equality; a longer one, or one empty as the caller wrote it, moves.
        step.shift(BetweenFilter(at, 20787L, 20787L), epochDays).assert().isNull()
        step.shift(BetweenFilter(at, 20786L, 20787L), epochDays).assert().isEqualTo(BetweenFilter(at, 20755L, 20755L))
        step.shift(BetweenFilter(at, 20787L, 20786L), epochDays).assert().isEqualTo(BetweenFilter(at, 20756L, 20754L))
        // A step that crosses no transition lands on a whole day, and an equality moves with it.
        step.shift(EqualFilter(at, 20680L), epochDays).assert().isEqualTo(EqualFilter(at, 20649L))
    }

    @Test
    fun `a count is in a moved range exactly when its instant is, in every unit`() {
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
            for (bound in checkNotNull(epoch.epochOf(Instant.parse(moment))).let { it - 1..it + 1 }) {
                val moved = checkNotNull(epoch.instantOf(bound)).atZone(ZoneId.of(zone)).toLocalDateTime()
                    .minusMonths(1).atZone(ZoneId.of(zone)).toInstant()
                val counts = checkNotNull(epoch.epochOf(moved)).let { it - 2..it + 2 }
                fun compare(filter: FieldPredicate, value: (FieldPredicate) -> Any?, holds: (Int) -> Boolean) {
                    val end = value(step.shift(filter, epoch) as FieldPredicate) as Long
                    counts.filter { holds(it.compareTo(end)) }.assert().describedAs("$filter in $unit, $zone")
                        .isEqualTo(counts.filter { holds(checkNotNull(epoch.instantOf(it)).compareTo(moved)) })
                }
                compare(GreaterThanOrEqualFilter(at, bound), { (it as GreaterThanOrEqualFilter).value }) { it >= 0 }
                compare(GreaterThanFilter(at, bound), { (it as GreaterThanFilter).value }) { it > 0 }
                compare(LessThanFilter(at, bound), { (it as LessThanFilter).value }) { it < 0 }
                compare(LessThanOrEqualFilter(at, bound), { (it as LessThanOrEqualFilter).value }) { it <= 0 }
                val equal = step.shift(EqualFilter(at, bound), epoch) as EqualFilter?
                (equal?.value as Long?)?.let(epoch::instantOf).assert().describedAs("eq $bound in $unit, $zone")
                    .isEqualTo(moved.takeIf { instant -> counts.any { epoch.instantOf(it) == instant } })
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
        val today = previousAlong(day, TodayFilter(at, NEW_YORK), period = null)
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
            val thisMonth = previousAlong(month, ThisMonthFilter(at, NEW_YORK), period)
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
        Triple(TodayFilter(at, zone), AggregationDateUnit.DAY, ChronoUnit.DAYS),
        Triple(RecentDaysFilter(at, 7, zone), AggregationDateUnit.DAY, ChronoUnit.DAYS),
        Triple(ThisWeekFilter(at, zone), AggregationDateUnit.WEEK, ChronoUnit.WEEKS),
        Triple(ThisMonthFilter(at, zone), AggregationDateUnit.MONTH, ChronoUnit.MONTHS),
        Triple(ThisYearFilter(at, zone), AggregationDateUnit.YEAR, ChronoUnit.YEARS),
    )

    @Test
    fun `a relative window moves in a metric's filter, open on one side, and beside a bound the caller wrote`() {
        val now = Instant.parse("2026-03-08T16:00:00Z")
        val counted = previousAlong(day).copy(
            metrics = listOf(
                AggregationMetric.Count("amount", TodayFilter(at, NEW_YORK)),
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
    fun `a window in epoch days the caller wrote is refused where a bound lands between two counts`() {
        // March 8th in New York, as TODAY has it: which moments these counts were rounded from is not known.
        val from = GreaterThanOrEqualFilter(at, 20521L)
        val until = LessThanFilter(at, 20522L)
        refuse(previousAlong(day, AndFilter(listOf(from, until))))
        refuse(
            previousAlong(month, AndFilter(listOf(GreaterThanOrEqualFilter(at, 20545L), LessThanFilter(at, 20575L))))
        )
        val step = PreviousStep(day, 1, null)
        listOf(
            AndFilter(listOf(from, until)),
            AndFilter(listOf(until, AndFilter(listOf(from)))),
            AndFilter(listOf(GreaterThanFilter(at, 20520L), LessThanOrEqualFilter(at, 20521L))),
            // Neither before nor after the window, and either: a day's `ne`.
            NorFilter(listOf(LessThanFilter(at, 20521L), GreaterThanOrEqualFilter(at, 20522L))),
            OrFilter(listOf(LessThanFilter(at, 20521L), GreaterThanOrEqualFilter(at, 20522L))),
        ).forEach { step.shift(it, epochDays).assert().describedAs(it.toString()).isNull() }
        // One bound alone is rounded: every count beyond it is in the range still.
        step.shift(from, epochDays).assert().isEqualTo(from)
        // Where the step crosses no transition both land on counts.
        step.shift(
            AndFilter(listOf(GreaterThanOrEqualFilter(at, 20560L), LessThanFilter(at, 20561L))),
            epochDays
        ).assert()
            .isEqualTo(AndFilter(listOf(GreaterThanOrEqualFilter(at, 20559L), LessThanFilter(at, 20560L))))
        // A bound that equals the relative window's own is the caller's still, on either side of it.
        val now = Instant.parse("2026-03-08T16:00:00Z")
        val today = TodayFilter(at, NEW_YORK)
        refuse(previousAlong(day, AndFilter(listOf(today, from))), now)
        refuse(previousAlong(day, AndFilter(listOf(from, today))), now)
    }

    @Test
    fun `a window whose ends meet once moved back is refused in every unit`() {
        // A month before both March 30th and 31st is February 28th.
        val now = Instant.parse("2026-03-30T16:00:00Z")
        refuse(previousAlong(day, TodayFilter(at, NEW_YORK), AggregationDateUnit.MONTH), now)
        val step = PreviousStep(day, 1, AggregationDateUnit.MONTH)
        val from = GreaterThanOrEqualFilter(at, epoch("2026-03-30T04:00:00Z"))
        val next = epoch("2026-03-31T04:00:00Z")
        step.shift(AndFilter(listOf(from, LessThanFilter(at, next))), null).assert().isNull()
        // Its last millisecond moves to that of the 28th, so the day is one still.
        val moved = listOf(epoch("2026-02-28T05:00:00Z"), epoch("2026-03-01T05:00:00Z") - 1)
        step.shift(AndFilter(listOf(from, LessThanOrEqualFilter(at, next - 1))), null).assert()
            .isEqualTo(AndFilter(listOf(GreaterThanOrEqualFilter(at, moved[0]), LessThanOrEqualFilter(at, moved[1]))))
        // A range the caller wrote empty stays so.
        val empty = AndFilter(listOf(LessThanFilter(at, next), GreaterThanOrEqualFilter(at, next)))
        step.shift(empty, null).assert().isNotNull()
    }

    private fun refuse(query: AggregationQuery, now: Instant = Instant.now()) {
        assertThrows<QuerySchemaValidationException> { epochDayRecords.answer(query, now) }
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

    /** A dataset whose `at` counts a unit since the epoch. */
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
            fun of(unit: TimeUnit, amounts: List<Pair<Long, Int>>): Records {
                val storage = InMemoryDatasetStorage()
                val rows = amounts.mapIndexed { index, (count, amount) ->
                    WowJson.mapper.createObjectNode().put("id", "r$index").put("tenant", "t")
                        .put("at", count).put("amount", amount) as ObjectNode
                }
                val dataset = QueryDataset.of(DatasetName.of("dst", "previous")) {
                    tenant("tenant")
                    identity("id")
                    storage(storage.put("previous", rows))
                    field("id") { types(QueryValueType.STRING) }
                    field("tenant") { types(QueryValueType.STRING) }
                    field("at") {
                        types(QueryValueType.INTEGER)
                        temporalEpoch(unit)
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
    }
}
