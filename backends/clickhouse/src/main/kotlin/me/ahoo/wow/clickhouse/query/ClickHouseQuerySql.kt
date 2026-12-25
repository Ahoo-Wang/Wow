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

import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.schema.QueryViolation
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * One statement and its server-side parameters. Every caller value is bound as a typed parameter (`{p0:String}`);
 * the SQL text holds only identifiers from the compiled schema, function names and finite numeric constants.
 */
internal class ClickHouseStatement(
    val sql: String,
    val parameters: Map<String, Any> = emptyMap(),
    /** The result's columns of a float type: a text one of them holds is a `NaN` or an infinity. */
    val floats: Set<String> = emptySet(),
    /** Per-statement ClickHouse server settings required for correctness. */
    val settings: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = sql
}

/**
 * The aliases of the floats no guard of the statement checks: a group's expression, a percentile, and the value FIRST or
 * LAST picks from a float column, by the [family] of its field. ANY is admitted over no float column.
 */
internal fun AggregationQuery.floats(family: (QueryField<*>) -> ClickHouseTypeFamily): Set<String> = buildSet {
    groupBy.forEach { if (it is AggregationGroup.Terms && it.expression != null) add(it.alias) }
    metrics.forEach { metric ->
        val float = when (metric) {
            is AggregationMetric.Percentile -> true
            is AggregationMetric.Edge -> family(metric.field) == ClickHouseTypeFamily.FLOAT
            else -> false
        }
        if (float) add(metric.alias)
    }
}

/** The bound parameters (`p0`, `p1`, … in binding order) and statement-level server settings of one statement. */
internal class SqlParameters {
    private val values = linkedMapOf<String, Any>()
    private val settings = linkedMapOf<String, String>()

    fun bind(value: Any, type: String): String {
        val name = "p${values.size}"
        values[name] = value
        return "{$name:$type}"
    }

    fun setting(name: String, value: String) {
        settings[name] = value
    }

    /**
     * The statement of [sql] with the parameters bound so far, refused here, before any request, as the storage's
     * limit ([QueryViolation.StorageUnsupported]) where ClickHouse would refuse it unparsed (#7934):
     * - a text of more than [MAX_QUERY_BYTES] bytes ("Max query size exceeded"): a long `in`, each of whose values is
     *   a placeholder of its own;
     * - a parameter of more than [ClickHouseFilterCompiler.MAX_PARAMETER_BYTES] bytes as the client sends it
     *   ("Field value too long"), whichever value it binds;
     * - parameters of more than [MAX_PARAMETERS_URI_BYTES] bytes in all: the client sends each in the request's URI
     *   (`param_p0=…`), which ClickHouse reads up to its `http_max_uri_size`.
     */
    fun statement(sql: String, floats: Set<String> = emptySet()): ClickHouseStatement {
        val bytes = sql.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_QUERY_BYTES) {
            throw QueryViolation.StorageUnsupported(
                "a statement of $bytes bytes, past the $MAX_QUERY_BYTES ClickHouse reads of one",
            ).rejection()
        }
        requireParametersFit()
        return ClickHouseStatement(sql, values.toMap(), floats, settings.toMap())
    }

    private fun requireParametersFit() {
        var uri = 0L
        values.forEach { (name, value) ->
            val length = ClickHouseFilterCompiler.encodedLength(value.toString())
            if (length > ClickHouseFilterCompiler.MAX_PARAMETER_BYTES) {
                throw QueryViolation.StorageUnsupported(
                    "a value of $length bytes as a query parameter, past the " +
                        "${ClickHouseFilterCompiler.MAX_PARAMETER_BYTES} a ClickHouse query parameter holds",
                ).rejection()
            }
            // `param_`, the name, `=`, the value and the `&` before the next.
            uri += PARAMETER_PREFIX.length + name.length + 2 + length
        }
        if (uri > MAX_PARAMETERS_URI_BYTES) {
            throw QueryViolation.StorageUnsupported(
                "query parameters of $uri bytes in the request's URI, past the $MAX_PARAMETERS_URI_BYTES " +
                    "ClickHouse reads of them",
            ).rejection()
        }
    }

    private companion object {
        const val PARAMETER_PREFIX = "param_"
    }
}

/**
 * The longest statement sent, in UTF-8 bytes: ClickHouse's default `max_query_size`. The bound is fixed: a server whose
 * setting is raised does not raise it, since a query is compiled without reading the server's settings.
 */
internal const val MAX_QUERY_BYTES: Int = 262_144

/**
 * The most bytes a statement's parameters take in the request's URI, percent-encoded: ClickHouse's default
 * `http_max_uri_size` (1 MiB), less 16 KiB for the rest of the URI (the endpoint, the query id and the settings).
 * Fixed, as [MAX_QUERY_BYTES] is.
 */
internal const val MAX_PARAMETERS_URI_BYTES: Int = 1_048_576 - 16_384

/**
 * A finite double as SQL text; the query protocol already rejects NaN and the infinities. A subnormal double, a non-zero
 * one below [java.lang.Double.MIN_NORMAL], is refused (`storage-unsupported`): ClickHouse reads it in no form, a plain
 * or an exponent literal being a syntax error and a string `0` (#7009). Normal doubles use compact exponent form
 * (`Double.toString`) rather than plain decimal, since ClickHouse rejects numeric literals longer than 319 characters
 * (`Code: 62 Syntax error`), which small normal doubles (`e-303` to `e-308`) exceed in plain form (#10817).
 */
internal fun Double.sqlLiteral(): String {
    check(isFinite()) { "SQL constant must be finite." }
    if (this != 0.0 && abs(this) < java.lang.Double.MIN_NORMAL) {
        throw QueryViolation.StorageUnsupported(
            "a subnormal double constant: ClickHouse reads no double below ${java.lang.Double.MIN_NORMAL}",
        ).rejection()
    }
    val canonical = if (this == 0.0) 0.0 else this
    return "toFloat64($canonical)"
}

/**
 * [value] ordered in [direction] the way the core orders values: a `NULL` first ascending and last descending, as
 * MongoDB, the canonical storage, does.
 */
internal fun ordered(value: String, direction: Sort.Direction): String =
    if (direction == Sort.Direction.ASC) "$value ASC NULLS FIRST" else "$value DESC NULLS LAST"

/**
 * How ClickHouse applies a validated `ZoneId`:
 * - [Named]: an IANA zone or whole-hour `Etc/GMT±h` name that ClickHouse loads natively;
 * - [FixedOffset]: a fixed offset without an IANA `Etc/GMT` name (such as `+05:30`, `-03:30`, `+18:00`), applied by
 *   shifting the UTC instant by [FixedOffset.totalSeconds].
 */
internal sealed interface ClickHouseTimeZone {
    data class Named(val sqlLiteral: String) : ClickHouseTimeZone
    data class FixedOffset(val totalSeconds: Int) : ClickHouseTimeZone
}

/** Resolves this validated `ZoneId` string into a [ClickHouseTimeZone]. */
internal fun String.clickHouseTimeZone(): ClickHouseTimeZone {
    val zone = ZoneId.of(this).normalized()
    if (zone !is ZoneOffset) {
        return ClickHouseTimeZone.Named("'" + zone.id.replace("\\", "\\\\").replace("'", "\\'") + "'")
    }
    val iana = zone.ianaNameOrNull()
    return if (iana != null) {
        ClickHouseTimeZone.Named("'$iana'")
    } else {
        ClickHouseTimeZone.FixedOffset(zone.totalSeconds)
    }
}

/**
 * The earliest offset change that decides whether a zone's hours and minutes are native truncations
 * ([shiftsByWhole]): 1970. Almost every zone's switch from local mean time moved its offset by minutes and seconds, many
 * after 1900 (Asia/Shanghai's on 1901-01-01). Counting those changes would send nearly every zone to the longer
 * expression, so they are left out. The limit: HOUR and MINUTE buckets of instants before 1970, on the day a zone's
 * offset changed by less than the unit, may start where ClickHouse's truncation puts them, not where the bucket rule
 * does.
 */
private val WHOLE_SHIFTS_SINCE: Instant = Instant.EPOCH

/** Each zone's answer to [shiftsByWhole], by zone and unit: read from its rules once, not per query. */
private val wholeShifts = ConcurrentHashMap<Pair<String, Duration>, Boolean>()

/**
 * Whether every change of the offset of the zone this names, since [WHOLE_SHIFTS_SINCE], moves it by a whole number of
 * [unit]s. ClickHouse's `toStartOfHour` and `toStartOfMinute` truncate by the offset the day starts with. They start a
 * bucket where the bucket rule does (`DateBuckets`) only when an offset change within a day moves the wall clock by
 * whole units, as daylight saving's hour does. A zone whose offset moves by half an hour (Australia/Lord_Howe) needs the
 * longer expression ([ClickHouseAggregationCompiler]). A fixed offset never changes.
 */
internal fun String.shiftsByWhole(unit: Duration): Boolean {
    val zone = ZoneId.of(this).normalized()
    if (zone is ZoneOffset) return true
    return wholeShifts.computeIfAbsent(zone.id to unit) {
        val rules = zone.rules
        val changes = rules.transitions.filter { !it.instant.isBefore(WHOLE_SHIFTS_SINCE) }.map { it.duration } +
            rules.transitionRules.map { Duration.ofSeconds((it.offsetAfter.totalSeconds - it.offsetBefore.totalSeconds).toLong()) }
        changes.all { it.seconds % unit.seconds == 0L }
    }
}

private const val SECONDS_PER_HOUR = 3600
private const val MAX_ETC_EAST = 14
private const val MAX_ETC_WEST = 12

private fun ZoneOffset.ianaNameOrNull(): String? {
    val hours = totalSeconds / SECONDS_PER_HOUR
    val whole = totalSeconds % SECONDS_PER_HOUR == 0 && hours in -MAX_ETC_WEST..MAX_ETC_EAST
    if (!whole) return null
    return when {
        hours == 0 -> "UTC"
        hours > 0 -> "Etc/GMT-$hours"
        else -> "Etc/GMT+${abs(hours)}"
    }
}
