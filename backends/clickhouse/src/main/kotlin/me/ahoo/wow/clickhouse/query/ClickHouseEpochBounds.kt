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

package me.ahoo.wow.clickhouse.query

import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.schema.Temporal
import java.math.BigInteger
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * Guards epoch-integer columns against silent ClickHouse `DateTime64`/`Date32` clamping and integer multiplication
 * overflow before date-bucketing functions (`toStartOf*`, `toMonday`, `toTimeZone`, `addSeconds`, `toDayOfWeek`,
 * `toDayOfMonth`, `toHour`, `toMonth`). ClickHouse's extended date functions represent local wall-clock instants in
 * `[1900-01-01 00:00:00.000, 2299-12-31 23:59:59.999]`; any raw epoch outside the timezone-adjusted inclusive range
 * fails explicitly via a gated `throwIf` instead of silently clamping into 1900 or 2299.
 */
internal object ClickHouseEpochBounds {
    private val LOCAL_MIN: LocalDateTime = LocalDateTime.of(1900, 1, 1, 0, 0, 0, 0)
    private val LOCAL_MAX: LocalDateTime = LocalDateTime.of(2299, 12, 31, 23, 59, 59, 999_000_000)

    /** `1900-01-01T00:00:00.000Z` in epoch milliseconds. */
    private const val UTC_MIN_MILLI: Long = -2_208_988_800_000L

    /** `2299-12-31T23:59:59.999Z` in epoch milliseconds. */
    private const val UTC_MAX_MILLI: Long = 10_413_791_999_999L

    private const val NANOS_PER_MILLI: Long = 1_000_000L
    private const val MILLIS_PER_SECOND: Long = 1_000L
    private const val UINT256: String = "UInt256"

    /**
     * Returns `(outOfRangeSql, errorMessage)` pairs for every `DateHistogram` or `DatePart` group over an epoch integer
     * column, evaluated inside the gated inner `WHERE` so filtered-out and `NULL` rows never trigger a refusal.
     */
    fun dateGroupGuards(
        query: AggregationQuery,
        admitted: AdmittedQuery<AggregationQuery>,
        compiler: ClickHouseFilterCompiler,
    ): List<Pair<String, String>> = query.groupBy.mapNotNull { group ->
        when (group) {
            is AggregationGroup.DateHistogram -> groupGuard(
                group.field,
                group.alias,
                group.effectiveTimeZone(),
                wallClockMarginSeconds(group),
                admitted,
                compiler,
            )
            is AggregationGroup.DatePart -> groupGuard(
                group.field,
                group.alias,
                group.effectiveTimeZone(),
                0L,
                admitted,
                compiler,
            )
            is AggregationGroup.Terms, is AggregationGroup.Histogram -> null
        }
    }

    private fun wallClockMarginSeconds(group: AggregationGroup.DateHistogram): Long {
        val zone = group.effectiveTimeZone()
        val unitDuration = when (group.unit) {
            AggregationDateUnit.HOUR -> Duration.ofHours(1)
            AggregationDateUnit.MINUTE -> Duration.ofMinutes(1)
            else -> return 0L
        }
        return if (zone.shiftsByWhole(unitDuration)) 0L else unitDuration.seconds
    }

    private fun groupGuard(
        field: QueryField<*>,
        alias: String,
        timeZone: String,
        lowerMarginSeconds: Long,
        admitted: AdmittedQuery<AggregationQuery>,
        compiler: ClickHouseFilterCompiler,
    ): Pair<String, String>? {
        val typed = compiler.columnOf(field)
        if (typed.temporal) return null
        val epoch = admitted.field(field).temporal as? Temporal.Epoch ?: return null
        val (minRaw, maxRaw) = rawRange(epoch.timeUnit, ZoneId.of(timeZone), lowerMarginSeconds)
        val col = compiler.column(field)
        val check = if (typed.baseType == UINT256) {
            if (minRaw > BigInteger.ZERO) {
                "(toUInt256($col) < toUInt256('$minRaw') OR toUInt256($col) > toUInt256('$maxRaw'))"
            } else {
                "toUInt256($col) > toUInt256('$maxRaw')"
            }
        } else {
            "(toInt256($col) < toInt256('$minRaw') OR toInt256($col) > toInt256('$maxRaw'))"
        }
        val message = "Aggregation group [$alias] epoch value is outside ClickHouse date range [1900-01-01, 2299-12-31]."
        return check to message
    }

    internal fun rawRange(unit: TimeUnit, zone: ZoneId, lowerMarginSeconds: Long = 0L): Pair<BigInteger, BigInteger> {
        val localMinMilli = ZonedDateTime.of(LOCAL_MIN, zone).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        val localMaxMilli = ZonedDateTime.of(LOCAL_MAX, zone).withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
        val minMilli = maxOf(UTC_MIN_MILLI, localMinMilli) + lowerMarginSeconds * MILLIS_PER_SECOND
        val maxMilli = minOf(UTC_MAX_MILLI, localMaxMilli)
        val perUnitNanos = unit.toNanos(1)
        return when {
            unit == TimeUnit.MILLISECONDS -> BigInteger.valueOf(minMilli) to BigInteger.valueOf(maxMilli)
            perUnitNanos > NANOS_PER_MILLI -> {
                val multiplier = perUnitNanos / NANOS_PER_MILLI
                BigInteger.valueOf(ceilDiv(minMilli, multiplier)) to
                    BigInteger.valueOf(Math.floorDiv(maxMilli, multiplier))
            }
            else -> {
                val divisor = BigInteger.valueOf(NANOS_PER_MILLI / perUnitNanos)
                val minRaw = BigInteger.valueOf(minMilli).multiply(divisor)
                val maxRaw = BigInteger.valueOf(maxMilli).multiply(divisor).add(divisor.subtract(BigInteger.ONE))
                minRaw to maxRaw
            }
        }
    }

    private fun ceilDiv(dividend: Long, divisor: Long): Long = -Math.floorDiv(-dividend, divisor)
}
