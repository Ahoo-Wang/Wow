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

package me.ahoo.wow.query.resolve

import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BeforeNowFilter
import me.ahoo.wow.api.query.BeforeTodayFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.EarlierDaysFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.PeriodUnit
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.query.schema.EPOCH_MILLIS
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.epochAtOrAfter
import me.ahoo.wow.query.schema.epochOf
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/**
 * The time a relative-time filter asks for: from [start] until [end], [end] left out, either of them null where the
 * filter leaves that side open (`AFTER_NOW`, open to the future, leaves [start] out too).
 *
 * A field seldom holds these moments as they are: a local day begins between two epoch days. [on] rounds them to what
 * the field holds, so what moves a window to another period, a PREVIOUS window, moves the moments and rounds them there.
 */
internal class TimeWindow(val start: ZonedDateTime?, val end: ZonedDateTime?) {
    /** The zone of the filter's days. */
    val zone: ZoneId
        get() = checkNotNull(start ?: end).zone

    /**
     * This window as a condition on [field], its bounds written as [temporal] stores time. Two comparisons on an array
     * may each hold on an element of its own, a day before the window and one after it, so an [arrayValued] field, one
     * that may hold an array, is asked for one element between the window's first value and its [last]. A bound the field
     * cannot hold throws [DateTimeException] or [ArithmeticException].
     */
    fun on(field: QueryField<*>, temporal: Temporal, arrayValued: Boolean): FilterExpression = when {
        start == null -> LessThanFilter(field, from(checkNotNull(end), temporal))
        end == null -> GreaterThanFilter(field, until(start, temporal))
        arrayValued -> BetweenFilter(field, from(start, temporal), last(end, temporal))
        else -> AndFilter(
            listOf(
                GreaterThanOrEqualFilter(field, from(start, temporal)),
                LessThanFilter(field, from(end, temporal)),
            ),
        )
    }

    /**
     * The greatest value the field may hold before [end]: the count before its own, or, in a pattern, the text before
     * its own. A date string holds a time to the nanosecond, so its last is written as one ([DateOperands]).
     */
    private fun last(end: ZonedDateTime, temporal: Temporal): Any = when (temporal) {
        is Temporal.Epoch -> Math.subtractExact(count(temporal.epochAtOrAfter(end.toInstant())), 1L)
        is Temporal.Formatted -> textBefore(end, temporal)
        Temporal.Date -> end.toInstant().minusNanos(1).toString()
    }

    /**
     * The text [temporal] writes before [end]'s own. A pattern that stops at the month or the year writes [end]'s for
     * every day since that began, so the text before it is that of the moment before the month or the year.
     */
    private fun textBefore(end: ZonedDateTime, temporal: Temporal.Formatted): String {
        val own = text(end, temporal)
        val day = end.toLocalDate()
        return sequenceOf(day, day.withDayOfMonth(1), day.withDayOfYear(1))
            .map { text(it.atStartOfDay(end.zone).minusNanos(1), temporal) }
            .first { it < own }
    }

    /**
     * The least value the field may hold at or after [moment], the bound of `>=` and of `<`. A count stands for the
     * instant its unit begins at, so of the unit [moment] lies within it is the next one: the local day that begins
     * at 16:00 UTC does not hold the epoch day it begins in.
     */
    private fun from(moment: ZonedDateTime, temporal: Temporal): Any = when (temporal) {
        is Temporal.Epoch -> count(temporal.epochAtOrAfter(moment.toInstant()))
        else -> until(moment, temporal)
    }

    /**
     * The greatest value the field may hold at or before [moment], the bound of `>`: a count of the epoch's unit, a
     * date's millisecond, at which every comparison on a date holds ([DateOperands]), or text in the field's pattern.
     */
    private fun until(moment: ZonedDateTime, temporal: Temporal): Any = when (temporal) {
        is Temporal.Epoch -> count(temporal.epochOf(moment.toInstant()))
        is Temporal.Formatted -> text(moment, temporal)
        Temporal.Date -> count(EPOCH_MILLIS.epochOf(moment.toInstant()))
    }

    /** [value], a count of an epoch's unit; one a `Long` cannot hold is `null` and throws [ArithmeticException]. */
    private fun count(value: Long?): Long = value ?: throw ArithmeticException("A bound past the counts a Long holds.")

    /**
     * [moment] in [temporal]'s pattern. Text sorts as time only while its year is written with four digits: past
     * 9999 a pattern writes the year signed (`+10240`), and before year 1 `yyyy` writes the year of its era
     * unsigned (713 BC as `0713`, 1 BC as `0001`, year 1's text) and `uuuu` a signed year. A moment outside the
     * years 1 to 9999 throws [DateTimeException].
     */
    private fun text(moment: ZonedDateTime, temporal: Temporal.Formatted): String {
        if (moment.year !in FOUR_DIGIT_YEARS) {
            throw DateTimeException("Year [${moment.year}] is not written with four digits.")
        }
        return temporal.format(moment)
    }

    companion object {
        /** The window of [filter] at [now], its days those of its [zone][RelativeTimeFilter.resolvedTimeZone]. */
        fun of(filter: RelativeTimeFilter, now: Instant): TimeWindow {
            val zone = filter.resolvedTimeZone()
            val today = now.atZone(zone).toLocalDate()

            fun startOf(day: LocalDate): ZonedDateTime = day.atStartOfDay().atZone(zone)
            return when (filter) {
                is PeriodFilter -> periodWindow(today, zone, filter.unit, filter.offset.toLong())
                is BeforeNowFilter -> TimeWindow(null, (now + filter.offsetDuration).atZone(zone))
                is AfterNowFilter -> TimeWindow((now + filter.offsetDuration).atZone(zone), null)
                is BeforeTodayFilter -> TimeWindow(null, today.atTime(LocalTime.parse(filter.time)).atZone(zone))
                is RecentDaysFilter -> {
                    val count = filter.days.toLong()
                    TimeWindow(startOf(today.plusDays(1L - count)), startOf(today.plusDays(1L)))
                }
                is EarlierDaysFilter -> TimeWindow(null, startOf(today.minusDays(filter.days.toLong() - 1)))
            }
        }

        private fun periodWindow(today: LocalDate, zone: ZoneId, unit: PeriodUnit, offset: Long): TimeWindow {
            val (start, end) = when (unit) {
                PeriodUnit.DAY -> today.plusDays(offset).let { it to it.plusDays(1) }
                PeriodUnit.WEEK -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .plusWeeks(offset).let { it to it.plusWeeks(1) }
                PeriodUnit.MONTH -> today.withDayOfMonth(1).plusMonths(offset).let { it to it.plusMonths(1) }
                PeriodUnit.YEAR -> today.withDayOfYear(1).plusYears(offset).let { it to it.plusYears(1) }
            }
            return TimeWindow(start.atStartOfDay().atZone(zone), end.atStartOfDay().atZone(zone))
        }
    }
}

/** The years a date pattern writes with four digits and no sign or era, so that its text sorts as time. */
private val FOUR_DIGIT_YEARS = 1..9999
