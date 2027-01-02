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

@file:Suppress("NoWildcardImports", "WildcardImport")

package me.ahoo.wow.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.*
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.filter.predicateField
import me.ahoo.wow.query.resolve.FilterNormalizer
import me.ahoo.wow.query.resolve.QueryResolver
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.instantOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class FilterNormalizerTest {
    private val normalizer = FilterNormalizer()
    private val noon = Instant.parse("2026-08-22T12:00:00Z")
    private val millis = Temporal.Epoch(TimeUnit.MILLISECONDS)

    /**
     * [expression] lowered at [at] as admission's resolution pass lowers it, every field keeping time as [temporal] and
     * named as each predicate names it.
     */
    private fun FilterNormalizer.normalize(
        expression: FilterExpression,
        temporal: Temporal = millis,
        at: Instant = noon,
    ): FilterExpression = when (expression) {
        is AndFilter -> simplifyAnd(expression.operands.map { normalize(it, temporal, at) })
        is OrFilter -> simplifyOr(expression.operands.map { normalize(it, temporal, at) })
        is NorFilter -> simplifyNor(expression.operands.map { normalize(it, temporal, at) })
        is ElementMatchFilter -> ElementMatchFilter(expression.field, normalize(expression.predicate, temporal, at))
        else -> expression.predicateField()?.let { lower(expression, at, temporal, it) } ?: expression
    }

    @Test
    fun `raw normalization must not inject a deletion predicate`() {
        normalizer.normalize(MatchAllFilter).assert().isEqualTo(MatchAllFilter)
        val predicate = EqualFilter(QueryField("field"), "value")
        normalizer.normalize(predicate).assert().isEqualTo(predicate)
    }

    @Test
    fun `shared instant normalizes root and scoped temporal filters without nested deletion defaults`() {
        val epoch = QueryValueSchema(
            QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.INTEGER),
            semanticType = Temporal.Epoch(TimeUnit.SECONDS),
        )
        val item = QueryValueSchema(
            QueryValueKind.OBJECT,
            properties = mapOf("createdAt" to epoch),
        )
        val definition = LogicalQuerySchema(
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = mapOf(
                    "createdAt" to epoch,
                    "orders" to QueryValueSchema(
                        QueryValueKind.ARRAY, items = item,
                    )
                ),
            )
        )
        val schema = boundSchemaFixture(definition.root)
        val instant = Instant.parse("2026-01-01T12:00:00Z")
        val filter = PeriodFilter(QueryField("createdAt"), PeriodUnit.DAY, 0, "UTC")
        // Admission's resolution pass normalizes against one moment, root and element filters alike.
        val root = QueryResolver(schema, instant).filter(filter) as AndFilter
        val scoped = (
            QueryResolver(schema, instant).filter(ElementMatchFilter(QueryField("orders"), filter))
                as ElementMatchFilter
            ).predicate as AndFilter
        root.operands.assert().isEqualTo(scoped.operands)
        (scoped.operands.first() as GreaterThanOrEqualFilter).value.assert()
            .isEqualTo(Instant.parse("2026-01-01T00:00:00Z").epochSecond)
        (scoped.operands.last() as LessThanFilter).value.assert()
            .isEqualTo(Instant.parse("2026-01-02T00:00:00Z").epochSecond)
    }

    @Test
    fun `should expand today without injecting deletion scope`() {
        val normalized = normalizer.normalize(
            PeriodFilter(QueryField("createdAt"), PeriodUnit.DAY, 0, "UTC")
        ) as AndFilter

        normalized.operands.assert().hasSize(2)
        (normalized.operands[0] as GreaterThanOrEqualFilter).value.assert()
            .isEqualTo(Instant.parse("2026-08-22T00:00:00Z").toEpochMilli())
        (normalized.operands[1] as LessThanFilter).value.assert()
            .isEqualTo(Instant.parse("2026-08-23T00:00:00Z").toEpochMilli())
    }

    /** The one range a relative date asks of an element of an array. */
    private fun window(filter: RelativeTimeFilter, temporal: Temporal, at: Instant = noon): FilterExpression =
        normalizer.lower(filter, at, temporal, filter.field, arrayValued = true)

    @Test
    fun `a window on an array is one range, from its first moment to the last before its end`() {
        val times = QueryField("times")
        val start = Instant.parse("2026-08-22T00:00:00Z")
        val end = Instant.parse("2026-08-23T00:00:00Z")
        window(PeriodFilter(times, PeriodUnit.DAY), millis).assert()
            .isEqualTo(BetweenFilter(times, start.toEpochMilli(), end.toEpochMilli() - 1))
        window(PeriodFilter(times, PeriodUnit.DAY), Temporal.Epoch(TimeUnit.SECONDS)).assert()
            .isEqualTo(BetweenFilter(times, start.epochSecond, end.epochSecond - 1))
        window(PeriodFilter(times, PeriodUnit.DAY), Temporal.Formatted("yyyy-MM-dd")).assert()
            .isEqualTo(BetweenFilter(times, "2026-08-22", "2026-08-22"))
        window(PeriodFilter(times, PeriodUnit.MONTH), Temporal.Formatted("yyyy-MM-dd HH:mm")).assert()
            .isEqualTo(BetweenFilter(times, "2026-08-01 00:00", "2026-08-31 23:59"))
        // A date string holds a time to the nanosecond, so its last moment is a text that does too.
        window(PeriodFilter(times, PeriodUnit.DAY), Temporal.Date).assert()
            .isEqualTo(BetweenFilter(times, start.toEpochMilli(), "2026-08-22T23:59:59.999999999Z"))
        // A filter of one bound asks one element already.
        window(EarlierDaysFilter(times, 1), millis).assert().isEqualTo(LessThanFilter(times, start.toEpochMilli()))
        window(AfterNowFilter(times), millis).assert().isEqualTo(GreaterThanFilter(times, noon.toEpochMilli()))
    }

    @Test
    fun `a window on an array holds each value the two comparisons of a single one hold`() {
        val times = QueryField("times")
        // São Paulo's 2018-11-04 began at 01:00, its midnight skipped; an epoch before 1970 counts below zero.
        val moments = listOf("2018-11-04", "1969-12-31", "2026-08-31", "2027-01-01")
            .map { Instant.parse("${it}T12:00:00Z") }
        val patterns = listOf("yyyy", "yyyy-MM", "yyyy-MM-dd", "yyyyMMddHH", "yyyy-MM-dd HH:mm:ss.SSS")
            .map(Temporal::Formatted)
        val filters = listOf("UTC", "Asia/Shanghai", "America/Sao_Paulo").flatMap { zone ->
            listOf(
                PeriodFilter(times, PeriodUnit.DAY, -1, zone),
                PeriodFilter(times, PeriodUnit.DAY, 0, zone),
                PeriodFilter(times, PeriodUnit.DAY, 1, zone),
                PeriodFilter(times, PeriodUnit.WEEK, 0, zone),
                PeriodFilter(times, PeriodUnit.MONTH, -1, zone),
                PeriodFilter(times, PeriodUnit.MONTH, 0, zone),
                PeriodFilter(times, PeriodUnit.YEAR, 1, zone),
                RecentDaysFilter(times, 40, zone),
            )
        }
        for (at in moments) for (filter in filters) for (temporal in TimeUnit.entries.map { Temporal.Epoch(it) } + patterns) {
            val single = normalizer.lower(filter, at, temporal, times) as AndFilter
            val first = checkNotNull((single.operands[0] as GreaterThanOrEqualFilter).value)
            val end = checkNotNull((single.operands[1] as LessThanFilter).value)
            val range = window(filter, temporal, at) as BetweenFilter
            // Every value a field so kept may hold about the window: the counts at its edges, the texts of the days about it.
            val values = if (temporal is Temporal.Formatted) {
                (-800L..800L).flatMap { day ->
                    val from = at.plus(Duration.ofDays(day))
                    listOf(from, from.plusMillis(43_199_999))
                        .map { temporal.format(it.atZone(filter.resolvedTimeZone())) }
                }
            } else {
                listOf(first, end).flatMap { edge -> (-1L..1L).map { edge as Long + it } }
            }
            values.filter { orders(it, first) >= 0 && orders(it, end) < 0 }.assert()
                .describedAs("$filter at $at as $temporal")
                .isEqualTo(
                    values.filter {
                        orders(it, checkNotNull(range.lowerBound)) >= 0 && orders(it, checkNotNull(range.upperBound)) <= 0
                    },
                )
        }
    }

    private fun orders(left: Any, right: Any): Int =
        if (left is String) left.compareTo(right as String) else (left as Long).compareTo(right as Long)

    @Test
    fun `should preserve explicit deletion scope`() {
        normalizer.normalize(DeletionFilter(DeletionState.ALL)).assert()
            .isEqualTo(DeletionFilter(DeletionState.ALL))
    }

    @Test
    fun `should preserve deletion scope nested in conjunctions`() {
        val predicate = EqualFilter(
            QueryField("field"),
            "value",
        )
        val deleted = DeletionFilter(DeletionState.DELETED)
        val tenant = TenantIdFilter("tenant-1")

        val normalized = normalizer.normalize(
            AndFilter(listOf(AndFilter(listOf(deleted, predicate)), tenant)),
        ) as AndFilter

        normalized.operands.assert().containsExactly(deleted, predicate, tenant)
    }

    @Test
    fun `a field kept as text is given its window in its pattern`() {
        val normalized = normalizer.normalize(
            PeriodFilter(QueryField("createdAt"), PeriodUnit.DAY),
            Temporal.Formatted("yyyy-MM-dd HH:mm:ss"),
        ) as AndFilter

        (normalized.operands[0] as GreaterThanOrEqualFilter).value.assert().isEqualTo("2026-08-22 00:00:00")
        (normalized.operands[1] as LessThanFilter).value.assert().isEqualTo("2026-08-23 00:00:00")
    }

    @Test
    fun `a date field is given its window in epoch milliseconds`() {
        val normalized = normalizer.normalize(
            PeriodFilter(QueryField("createdAt"), PeriodUnit.DAY),
            Temporal.Date
        ) as AndFilter

        (normalized.operands[0] as GreaterThanOrEqualFilter).value.assert()
            .isEqualTo(Instant.parse("2026-08-22T00:00:00Z").toEpochMilli())
    }

    @Test
    fun `relative time is lowered only with the field's temporal`() {
        val field = QueryField("createdAt")
        assertThrows<IllegalStateException> { normalizer.lower(PeriodFilter(field, PeriodUnit.DAY), noon, null, field) }
    }

    @Test
    fun `a relative-time filter without a zone reads its days in UTC, whatever the JVM's zone (Q-10)`() {
        val jvmZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        try {
            val defaults = FilterNormalizer()
            val evening = Instant.parse("2026-08-22T20:00:00Z")
            defaults.normalize(PeriodFilter(QueryField("createdAt"), PeriodUnit.DAY), at = evening).assert()
                .isEqualTo(
                    defaults.normalize(PeriodFilter(QueryField("createdAt"), PeriodUnit.DAY, 0, "UTC"), at = evening)
                )
        } finally {
            java.util.TimeZone.setDefault(jvmZone)
        }
    }

    @Test
    fun `should emit numeric boundaries in the field's time unit`() {
        val normalized = normalizer.normalize(
            BeforeTodayFilter(field = QueryField("createdAt"), time = "12:00:00.123456789", timeZone = "UTC"),
            Temporal.Epoch(TimeUnit.NANOSECONDS),
        ) as LessThanFilter

        normalized.value.assert().isEqualTo(1_787_400_000_123_456_789L)
    }

    @Test
    fun `an epoch bound between two counts is the one after it, and for after-now the one before it`() {
        val field = QueryField("startedAt")
        val minutes = Temporal.Epoch(TimeUnit.MINUTES)
        // Noon is minute 29,790,000 of the epoch; ninety seconds later is within minute 29,790,001.
        normalizer.normalize(AfterNowFilter(field, "PT90S"), minutes).assert()
            .isEqualTo(GreaterThanFilter(field, 29_790_001L))
        normalizer.normalize(BeforeNowFilter(field, "PT90S"), minutes).assert()
            .isEqualTo(LessThanFilter(field, 29_790_002L))
        // Before 1970 alike: 30 seconds before the epoch, minute -1 has begun and minute 0 has not.
        normalizer.normalize(BeforeNowFilter(field), minutes, Instant.parse("1969-12-31T23:59:30Z")).assert()
            .isEqualTo(LessThanFilter(field, 0L))
        normalizer.normalize(BeforeNowFilter(field), minutes, Instant.parse("1969-12-31T23:58:30Z")).assert()
            .isEqualTo(LessThanFilter(field, -1L))
        // A moment a count begins at is that count for both.
        normalizer.normalize(BeforeNowFilter(field), minutes).assert().isEqualTo(LessThanFilter(field, 29_790_000L))
        normalizer.normalize(AfterNowFilter(field), minutes).assert().isEqualTo(GreaterThanFilter(field, 29_790_000L))
    }

    @Test
    fun `a date's bound is the millisecond of its moment, at which every comparison on a date holds`() {
        val field = QueryField("startedAt")
        val within = noon.plusNanos(500_000)
        normalizer.normalize(BeforeNowFilter(field), Temporal.Date, within).assert()
            .isEqualTo(LessThanFilter(field, noon.toEpochMilli()))
        normalizer.normalize(AfterNowFilter(field), Temporal.Date, within).assert()
            .isEqualTo(GreaterThanFilter(field, noon.toEpochMilli()))
    }

    @Test
    fun `a count is in a window exactly when its instant is, in every unit and zone, before 1970 too`() {
        val field = QueryField("at")
        val moments = listOf(
            "1969-12-31T23:59:30Z",
            "1970-01-01T00:00:00Z",
            "1901-12-13T20:45:52.5Z",
            "2026-03-08T06:59:59.9985Z",
            "2026-08-22T12:00:00Z",
            "2026-11-01T05:30:00.000000001Z",
        ).map(Instant::parse)
        // Monrovia kept -00:44:30 until 1972; Kolkata's day begins at 18:30 UTC.
        val zones = listOf("UTC", "Asia/Shanghai", "Asia/Kolkata", "America/New_York", "Africa/Monrovia")
        for (unit in TimeUnit.entries) for (zone in zones) for (at in moments) {
            val temporal = Temporal.Epoch(unit)
            val today = at.atZone(ZoneId.of(zone)).toLocalDate()
            fun start(day: LocalDate): Instant = day.atStartOfDay(ZoneId.of(zone)).toInstant()
            val hours = Duration.ofMinutes(-90)
            val windows = mapOf<RelativeTimeFilter, (Instant) -> Boolean>(
                PeriodFilter(field, PeriodUnit.DAY, 0, zone) to { it >= start(today) && it < start(today.plusDays(1)) },
                RecentDaysFilter(field, 3, zone) to
                    { it >= start(today.minusDays(2)) && it < start(today.plusDays(1)) },
                PeriodFilter(field, PeriodUnit.YEAR, 0, zone) to
                    { it >= start(today.withDayOfYear(1)) && it < start(today.withDayOfYear(1).plusYears(1)) },
                EarlierDaysFilter(field, 3, zone) to { it < start(today.minusDays(2)) },
                BeforeTodayFilter(field, "09:30:15", zone) to
                    { it < today.atTime(9, 30, 15).atZone(ZoneId.of(zone)).toInstant() },
                BeforeNowFilter(field, timeZone = zone) to { it < at },
                AfterNowFilter(field, timeZone = zone) to { it > at },
                BeforeNowFilter(field, "$hours", zone) to { it < at + hours },
                AfterNowFilter(field, "$hours", zone) to { it > at + hours },
            )
            for ((filter, inside) in windows) for (arrayValued in listOf(false, true)) {
                val lowered = normalizer.lower(filter, at, temporal, field, arrayValued = arrayValued)
                val counts = bounds(lowered).flatMap { bound -> (-2L..2L).map { bound + it } }.distinct()
                counts.filter { holds(lowered, it) }.assert()
                    .describedAs("$filter at $at in $unit, on an array: $arrayValued, as $lowered")
                    .isEqualTo(counts.filter { inside(checkNotNull(temporal.instantOf(it))) })
            }
        }
    }

    /** The counts [lowered], a window on an epoch, compares with. */
    private fun bounds(lowered: FilterExpression): List<Long> = when (lowered) {
        is AndFilter -> lowered.operands.flatMap(::bounds)
        is GreaterThanOrEqualFilter -> listOf(lowered.value as Long)
        is GreaterThanFilter -> listOf(lowered.value as Long)
        is LessThanFilter -> listOf(lowered.value as Long)
        is BetweenFilter -> listOf(lowered.lowerBound as Long, lowered.upperBound as Long)
        else -> error("No window on an epoch lowers to $lowered.")
    }

    private fun holds(lowered: FilterExpression, count: Long): Boolean = when (lowered) {
        is AndFilter -> lowered.operands.all { holds(it, count) }
        is GreaterThanOrEqualFilter -> count >= lowered.value as Long
        is GreaterThanFilter -> count > lowered.value as Long
        is LessThanFilter -> count < lowered.value as Long
        is BetweenFilter -> count in lowered.lowerBound as Long..lowered.upperBound as Long
        else -> error("No window on an epoch lowers to $lowered.")
    }

    @Test
    fun `should expand extended calendar filters in their local zone across leap year`() {
        val field = QueryField("createdAt")
        val timeZone = "Asia/Shanghai"
        val leapDay = Instant.parse("2024-02-29T12:00:00Z")
        val cases = listOf(
            PeriodFilter(field, PeriodUnit.DAY, -1, timeZone) to
                (Instant.parse("2024-02-27T16:00:00Z") to Instant.parse("2024-02-28T16:00:00Z")),
            PeriodFilter(field, PeriodUnit.MONTH, 1, timeZone) to
                (Instant.parse("2024-02-29T16:00:00Z") to Instant.parse("2024-03-31T16:00:00Z")),
            PeriodFilter(field, PeriodUnit.YEAR, -1, timeZone) to
                (Instant.parse("2022-12-31T16:00:00Z") to Instant.parse("2023-12-31T16:00:00Z")),
            PeriodFilter(field, PeriodUnit.YEAR, 0, timeZone) to
                (Instant.parse("2023-12-31T16:00:00Z") to Instant.parse("2024-12-31T16:00:00Z")),
            PeriodFilter(field, PeriodUnit.YEAR, 1, timeZone) to
                (Instant.parse("2024-12-31T16:00:00Z") to Instant.parse("2025-12-31T16:00:00Z")),
        )

        cases.forEach { (relative, expected) ->
            val normalized = normalizer.normalize(relative, at = leapDay) as AndFilter
            val start = normalized.operands[0] as GreaterThanOrEqualFilter
            val end = normalized.operands[1] as LessThanFilter
            start.field.assert().isEqualTo(field)
            end.field.assert().isEqualTo(field)
            start.value.assert().isEqualTo(expected.first.toEpochMilli())
            end.value.assert().isEqualTo(expected.second.toEpochMilli())
        }
    }

    @Test
    fun `should expand every relative time filter`() {
        val field = QueryField("createdAt")
        (
            PeriodUnit.entries.flatMap { unit ->
                listOf(-2, -1, 0, 1, 2).map { offset -> PeriodFilter(field, unit, offset, "UTC") }
            } + RecentDaysFilter(field, 2, "UTC")
            ).forEach { relative ->
            normalizer.normalize(relative).assert().isInstanceOf(AndFilter::class.java)
        }
        listOf(BeforeTodayFilter(field, "12:00", "UTC"), EarlierDaysFilter(field, 2, "UTC")).forEach { relative ->
            normalizer.normalize(relative).assert().isInstanceOf(LessThanFilter::class.java)
        }
    }

    @Test
    fun `relative-now filters become strict comparisons against one server moment in the field's encoding`() {
        val field = QueryField("timeoutAt")
        val now = Instant.parse("2026-08-22T12:00:00Z")
        normalizer.normalize(BeforeNowFilter(field)).assert()
            .isEqualTo(LessThanFilter(field, now.toEpochMilli()))
        normalizer.normalize(AfterNowFilter(field, "-PT30M")).assert()
            .isEqualTo(
                GreaterThanFilter(field, now.minusSeconds(1800).toEpochMilli())
            )
        normalizer.normalize(BeforeNowFilter(field, "PT1H"), Temporal.Epoch(TimeUnit.SECONDS)).assert()
            .isEqualTo(LessThanFilter(field, now.plusSeconds(3600).epochSecond))
        normalizer.normalize(BeforeNowFilter(field, timeZone = "Asia/Shanghai"), Temporal.Formatted("yyyy-MM-dd HH:mm"))
            .assert()
            .isEqualTo(LessThanFilter(field, "2026-08-22 20:00"))
    }

    @Test
    fun `a now offset no field can hold is the caller's value mismatch, not a server fault`() {
        val field = QueryField("timeoutAt")
        val nanos = Temporal.Epoch(TimeUnit.NANOSECONDS)
        val cases = listOf(
            // Past the instant's range, either way.
            Triple(AfterNowFilter(field, "P400000000000D"), millis, noon),
            Triple(BeforeNowFilter(field, "-P400000000000D"), millis, noon),
            // An instant, but past what a Long of milliseconds holds, whether the moment has a millisecond part or not.
            Triple(AfterNowFilter(field, "P110000000000D"), millis, noon),
            Triple(AfterNowFilter(field, "P110000000000D"), millis, noon.plusMillis(1)),
            // About 301 years on: past a Long of nanoseconds, whether the moment has a nanosecond part or not.
            Triple(AfterNowFilter(field, "P110000D"), nanos, noon),
            Triple(AfterNowFilter(field, "P110000D"), nanos, noon.plusNanos(1)),
            Triple(BeforeNowFilter(field, "-P150000D"), nanos, noon),
        )
        // Each case's answer, so that one failure shows them all.
        val answers = cases.map { (filter, temporal, at) -> answerOf(filter, temporal, at) }
        // Answered as every value a field cannot take: wow.query.invalid, with the field's value mismatch.
        answers.assert().isEqualTo(List(cases.size) { "${QueryErrors.INVALID} ${QueryViolation.ValueMismatch(field)}" })
        // Within the range, the same field takes the window.
        val within = noon.plus(Duration.ofDays(50_000)).epochSecond * 1_000_000_000L
        normalizer.normalize(AfterNowFilter(field, "P50000D"), nanos).assert()
            .isEqualTo(GreaterThanFilter(field, within))
    }

    @Test
    fun `a moment a text field cannot write with a four-digit year is the caller's value mismatch`() {
        val field = QueryField("dueOn")
        val text = Temporal.Formatted("yyyy-MM-dd")
        val proleptic = Temporal.Formatted("uuuu-MM-dd")
        val cases = listOf(
            // Past 9999 the pattern writes a signed year (+10240-05-12), which sorts before every four-digit one.
            Triple(AfterNowFilter(field, "P3000000D"), text, noon),
            Triple(BeforeNowFilter(field), text, Instant.parse("+10000-01-01T00:00:00Z")),
            // Before year 1, yyyy writes the year of its era unsigned: 713 BC as 0713, 1 BC as 0001, year 1's text.
            Triple(BeforeNowFilter(field, "-P1000000D"), text, noon),
            Triple(AfterNowFilter(field), text, Instant.parse("0000-12-31T23:59:59Z")),
            // Three million days back is 6189 BC, which yyyy writes 6189, after every year of ours.
            Triple(RecentDaysFilter(field, 3_000_000), text, noon),
            Triple(EarlierDaysFilter(field, 3_000_000), text, noon),
            // uuuu writes those years signed (-0712) and 1 BC as 0000; year 0 is refused whatever the pattern.
            Triple(BeforeNowFilter(field, "-P1000000D"), proleptic, noon),
            Triple(AfterNowFilter(field), proleptic, Instant.parse("0000-12-31T23:59:59Z")),
        )
        val answers = cases.map { (filter, temporal, at) -> answerOf(filter, temporal, at) }
        answers.assert().isEqualTo(List(cases.size) { "${QueryErrors.INVALID} ${QueryViolation.ValueMismatch(field)}" })
        // The first and the last day of the years 1 to 9999 are written as they always were.
        normalizer.normalize(BeforeNowFilter(field), text, Instant.parse("9999-12-31T23:59:59Z")).assert()
            .isEqualTo(LessThanFilter(field, "9999-12-31"))
        normalizer.normalize(AfterNowFilter(field), text, Instant.parse("0001-01-01T00:00:00Z")).assert()
            .isEqualTo(GreaterThanFilter(field, "0001-01-01"))
    }

    /** [filter] lowered at [at] on a field keeping time as [temporal], or its refusal as code and violation. */
    private fun answerOf(filter: FilterExpression, temporal: Temporal, at: Instant): String =
        runCatching { normalizer.normalize(filter, temporal, at) }.fold(
            { lowered -> "lowered to $lowered" },
            { error ->
                if (error is QuerySchemaValidationException) "${error.errorCode} ${error.violation}" else "$error"
            },
        )

    @Test
    fun `a now offset refused in an element scope names the field by its whole path`() {
        val epoch = QueryValueSchema(
            QueryValueKind.SCALAR,
            valueTypes = setOf(QueryValueType.INTEGER),
            semanticType = Temporal.Epoch(TimeUnit.MILLISECONDS),
        )
        val definition = LogicalQuerySchema(
            QueryValueSchema(
                QueryValueKind.OBJECT,
                properties = mapOf(
                    "orders" to QueryValueSchema(
                        QueryValueKind.ARRAY,
                        items = QueryValueSchema(QueryValueKind.OBJECT, properties = mapOf("createdAt" to epoch)),
                    ),
                ),
            ),
        )
        val past = AfterNowFilter(QueryField("createdAt"), "P400000000000D")
        assertThrows<QuerySchemaValidationException> {
            QueryResolver(boundSchemaFixture(definition.root), noon)
                .filter(ElementMatchFilter(QueryField("orders"), past))
        }.violation.assert().isEqualTo(QueryViolation.ValueMismatch(QueryField("orders.createdAt")))
    }

    @Test
    fun `should normalize nulls and simplify logical filters`() {
        val field = QueryField("field")
        val value = "value"
        val nullValue = null
        val normalized = normalizer.normalize(
            AndFilter(
                listOf(
                    EqualFilter(field, nullValue),
                    NotEqualFilter(field, nullValue),
                    OrFilter(listOf(MatchNoneFilter, EqualFilter(field, value))),
                    NorFilter(listOf(MatchNoneFilter)),
                    ElementMatchFilter(field, EqualFilter(field, nullValue)),
                    MatchAllFilter,
                ),
            ),
        ) as AndFilter

        normalized.operands.assert().hasSize(4)
        normalizer.normalize(AndFilter(listOf(MatchNoneFilter))).assert().isEqualTo(MatchNoneFilter)
        normalizer.normalize(AndFilter(listOf(MatchAllFilter))).assert().isEqualTo(MatchAllFilter)
        normalizer.normalize(AndFilter(listOf(EqualFilter(field, value)))).assert().isEqualTo(EqualFilter(field, value))
        normalizer.normalize(OrFilter(listOf(MatchAllFilter))).assert().isEqualTo(MatchAllFilter)
        normalizer.normalize(OrFilter(listOf(MatchNoneFilter))).assert().isEqualTo(MatchNoneFilter)
        normalizer.normalize(OrFilter(listOf(EqualFilter(field, value)))).assert().isEqualTo(EqualFilter(field, value))
        normalizer.normalize(NorFilter(listOf(MatchAllFilter))).assert().isEqualTo(MatchNoneFilter)
        normalizer.normalize(NorFilter(listOf(MatchNoneFilter))).assert().isEqualTo(MatchAllFilter)
    }

    @Test
    fun `should normalize operand free empty string filters`() {
        val field = QueryField("field")
        val emptyValue = ""
        val empty = IsEmptyStringFilter(field)
        val notEmpty = IsNotEmptyStringFilter(field)

        normalizer.normalize(empty).assert().isEqualTo(EqualFilter(field, emptyValue))
        normalizer.normalize(notEmpty).assert().isEqualTo(
            AndFilter(
                listOf(
                    IsNotNullFilter(field),
                    NotEqualFilter(field, emptyValue),
                ),
            ),
        )
    }

    @Test
    fun `should preserve nested deletion predicates without adding a root scope`() {
        val predicate = EqualFilter(
            QueryField("field"),
            "value",
        )
        listOf(
            OrFilter(listOf(DeletionFilter(DeletionState.DELETED), predicate)),
            NorFilter(listOf(DeletionFilter(DeletionState.DELETED), predicate)),
        ).forEach { expression ->
            normalizer.normalize(expression).assert().isEqualTo(expression)
        }
    }

    @Test
    fun `today in epoch days is the days whose midnight at UTC falls in the local day`() {
        val field = QueryField("day")
        val days = Temporal.Epoch(TimeUnit.DAYS)
        // 2026-08-22 in Asia/Shanghai is [2026-08-21T16:00Z, 2026-08-22T16:00Z): only UTC midnight 2026-08-22 (20687) lies in it.
        val shanghai = normalizer.normalize(PeriodFilter(field, PeriodUnit.DAY, 0, "Asia/Shanghai"), days) as AndFilter
        (shanghai.operands[0] as GreaterThanOrEqualFilter).value.assert().isEqualTo(20687L)
        (shanghai.operands[1] as LessThanFilter).value.assert().isEqualTo(20688L)
        window(
            PeriodFilter(field, PeriodUnit.DAY, 0, "Asia/Shanghai"),
            days
        ).assert().isEqualTo(BetweenFilter(field, 20687L, 20687L))

        // 1970-01-01 in Asia/Shanghai is [1969-12-31T16:00Z, 1970-01-01T16:00Z): contains epoch day 0, never empty [0, 0).
        val epochDay = normalizer.normalize(
            PeriodFilter(field, PeriodUnit.DAY, 0, "Asia/Shanghai"),
            days,
            Instant.parse("1970-01-01T00:00:00Z"),
        ) as AndFilter
        (epochDay.operands[0] as GreaterThanOrEqualFilter).value.assert().isEqualTo(0L)
        (epochDay.operands[1] as LessThanFilter).value.assert().isEqualTo(1L)

        // 2026-08-22 in America/New_York is [2026-08-22T04:00Z, 2026-08-23T04:00Z): only UTC midnight 2026-08-23 (20688).
        val ny = normalizer.normalize(PeriodFilter(field, PeriodUnit.DAY, 0, "America/New_York"), days) as AndFilter
        (ny.operands[0] as GreaterThanOrEqualFilter).value.assert().isEqualTo(20688L)
        (ny.operands[1] as LessThanFilter).value.assert().isEqualTo(20689L)
    }

    @Test
    fun `coarse and fine epoch bounds use exact ceil or floor semantics by operator`() {
        val field = QueryField("startedAt")
        val minutes = Temporal.Epoch(TimeUnit.MINUTES)
        // BeforeNow at 12:00:30 admits minute 29,790,000 (12:00:00Z < 12:00:30Z), so bound is < 29,790,001.
        normalizer.normalize(BeforeNowFilter(field, "PT30S"), minutes).assert()
            .isEqualTo(LessThanFilter(field, 29_790_001L))
        // AfterNow at 1969-12-31T23:59:30Z admits minute 0 (1970-01-01T00:00Z > -30s), so bound is > -1.
        normalizer.normalize(AfterNowFilter(field), minutes, Instant.parse("1969-12-31T23:59:30Z")).assert()
            .isEqualTo(GreaterThanFilter(field, -1L))
        // BeforeNow at -1.5ms admits millisecond -2 (-2ms < -1.5ms), so bound is < -1.
        normalizer.normalize(BeforeNowFilter(field), millis, Instant.parse("1969-12-31T23:59:59.9985Z")).assert()
            .isEqualTo(LessThanFilter(field, -1L))
    }

    @Test
    fun `all 12 calendar DSL helpers compute exact expected time windows in UTC and Asia Shanghai`() {
        val field = QueryField("createdAt")
        val shanghai = ZoneId.of("Asia/Shanghai")
        // 2026-08-22 is Saturday (week Mon 2026-08-17..24); at 20:00Z it is 2026-08-23 (Sunday) in Shanghai.
        val instant = Instant.parse("2026-08-22T20:00:00Z")
        val helpers: List<me.ahoo.wow.api.query.dsl.FilterDsl.(ZoneId?) -> Unit> = listOf(
            { z -> field.yesterday(z) },
            { z -> field.today(z) },
            { z -> field.tomorrow(z) },
            { z -> field.lastWeek(z) },
            { z -> field.thisWeek(z) },
            { z -> field.nextWeek(z) },
            { z -> field.lastMonth(z) },
            { z -> field.thisMonth(z) },
            { z -> field.nextMonth(z) },
            { z -> field.lastYear(z) },
            { z -> field.thisYear(z) },
            { z -> field.nextYear(z) },
        )
        val utcBounds = listOf(
            "2026-08-21T00:00:00Z" to "2026-08-22T00:00:00Z",
            "2026-08-22T00:00:00Z" to "2026-08-23T00:00:00Z",
            "2026-08-23T00:00:00Z" to "2026-08-24T00:00:00Z",
            "2026-08-10T00:00:00Z" to "2026-08-17T00:00:00Z",
            "2026-08-17T00:00:00Z" to "2026-08-24T00:00:00Z",
            "2026-08-24T00:00:00Z" to "2026-08-31T00:00:00Z",
            "2026-07-01T00:00:00Z" to "2026-08-01T00:00:00Z",
            "2026-08-01T00:00:00Z" to "2026-09-01T00:00:00Z",
            "2026-09-01T00:00:00Z" to "2026-10-01T00:00:00Z",
            "2025-01-01T00:00:00Z" to "2026-01-01T00:00:00Z",
            "2026-01-01T00:00:00Z" to "2027-01-01T00:00:00Z",
            "2027-01-01T00:00:00Z" to "2028-01-01T00:00:00Z",
        )
        val shanghaiBounds = listOf(
            "2026-08-21T16:00:00Z" to "2026-08-22T16:00:00Z",
            "2026-08-22T16:00:00Z" to "2026-08-23T16:00:00Z",
            "2026-08-23T16:00:00Z" to "2026-08-24T16:00:00Z",
            "2026-08-09T16:00:00Z" to "2026-08-16T16:00:00Z",
            "2026-08-16T16:00:00Z" to "2026-08-23T16:00:00Z",
            "2026-08-23T16:00:00Z" to "2026-08-30T16:00:00Z",
            "2026-06-30T16:00:00Z" to "2026-07-31T16:00:00Z",
            "2026-07-31T16:00:00Z" to "2026-08-31T16:00:00Z",
            "2026-08-31T16:00:00Z" to "2026-09-30T16:00:00Z",
            "2024-12-31T16:00:00Z" to "2025-12-31T16:00:00Z",
            "2025-12-31T16:00:00Z" to "2026-12-31T16:00:00Z",
            "2026-12-31T16:00:00Z" to "2027-12-31T16:00:00Z",
        )
        listOf(null to utcBounds, shanghai to shanghaiBounds).forEach { (zone, expected) ->
            helpers.zip(expected).forEach { (build, bounds) ->
                val expr = me.ahoo.wow.api.query.dsl.filter { build(zone) }
                expr.assert().isInstanceOf(PeriodFilter::class.java)
                val normalized = normalizer.normalize(expr, millis, instant) as AndFilter
                normalized.operands.assert().containsExactly(
                    GreaterThanOrEqualFilter(field, Instant.parse(bounds.first).toEpochMilli()),
                    LessThanFilter(field, Instant.parse(bounds.second).toEpochMilli()),
                )
            }
        }
    }
}
