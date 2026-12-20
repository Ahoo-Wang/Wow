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

package me.ahoo.wow.manifest.tools.probe

import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.MonthDay
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.Period
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Calendar
import java.util.Currency
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

/**
 * The scalar values the snapshot probes ([StateSnapshotProbe]) assign to a member to see whether a snapshot holds
 * them: for each scalar class Wow's JSON writes, a value other than the one a member holds, which Wow's JSON reads back
 * as itself.
 */
internal object ProbeScalars {
    private const val SHIFT = 7
    private const val PROBE_TEXT = "-wow-probe"

    private val GENERATORS: Map<Class<*>, (Any?) -> Any> = mapOf(
        String::class.java to { current -> "${current ?: ""}$PROBE_TEXT" },
        Any::class.java to { current -> if (current == PROBE_TEXT) "$PROBE_TEXT-2" else PROBE_TEXT },
        Boolean::class.javaPrimitiveType!! to { current -> !((current as? Boolean) ?: false) },
        Boolean::class.javaObjectType to { current -> !((current as? Boolean) ?: false) },
        Int::class.javaPrimitiveType!! to { current -> ((current as? Int) ?: 0) + SHIFT },
        Int::class.javaObjectType to { current -> ((current as? Int) ?: 0) + SHIFT },
        Long::class.javaPrimitiveType!! to { current -> ((current as? Long) ?: 0L) + SHIFT },
        Long::class.javaObjectType to { current -> ((current as? Long) ?: 0L) + SHIFT },
        Double::class.javaPrimitiveType!! to { current -> ((current as? Double) ?: 0.0) + SHIFT },
        Double::class.javaObjectType to { current -> ((current as? Double) ?: 0.0) + SHIFT },
        Float::class.javaPrimitiveType!! to { current -> ((current as? Float) ?: 0.0f) + SHIFT },
        Float::class.javaObjectType to { current -> ((current as? Float) ?: 0.0f) + SHIFT },
        Short::class.javaPrimitiveType!! to { current -> (((current as? Short)?.toInt() ?: 0) + SHIFT).toShort() },
        Short::class.javaObjectType to { current -> (((current as? Short)?.toInt() ?: 0) + SHIFT).toShort() },
        Byte::class.javaPrimitiveType!! to { current -> (((current as? Byte)?.toInt() ?: 0) + SHIFT).toByte() },
        Byte::class.javaObjectType to { current -> (((current as? Byte)?.toInt() ?: 0) + SHIFT).toByte() },
        Char::class.javaPrimitiveType!! to { current -> if (current == 'a') 'b' else 'a' },
        Char::class.javaObjectType to { current -> if (current == 'a') 'b' else 'a' },
        BigDecimal::class.java to { current -> ((current as? BigDecimal) ?: BigDecimal.ZERO).add(BigDecimal.ONE) },
        BigInteger::class.java to { current -> ((current as? BigInteger) ?: BigInteger.ZERO).add(BigInteger.ONE) },
        UUID::class.java to { current -> if (current == UUID(0L, 1L)) UUID(0L, 2L) else UUID(0L, 1L) },
        Instant::class.java to { current ->
            val first = Instant.ofEpochSecond(1)
            if (current == first) Instant.ofEpochSecond(2) else first
        },
        LocalDate::class.java to { current ->
            val first = LocalDate.ofEpochDay(1)
            if (current == first) LocalDate.ofEpochDay(2) else first
        },
        LocalDateTime::class.java to { current ->
            val first = LocalDateTime.of(2025, 1, 2, 3, 4)
            if (current == first) LocalDateTime.of(2025, 1, 3, 3, 4) else first
        },
        OffsetDateTime::class.java to { current ->
            val first = OffsetDateTime.parse("2025-01-02T03:04:05Z")
            if (current == first) OffsetDateTime.parse("2025-01-03T03:04:05Z") else first
        },
        ZonedDateTime::class.java to { current ->
            val first = ZonedDateTime.parse("2025-01-02T03:04:05Z")
            if (current == first) ZonedDateTime.parse("2025-01-03T03:04:05Z") else first
        },
        Date::class.java to { current ->
            val first = Date(1000L)
            if (current == first) Date(2000L) else first
        },
        Duration::class.java to { current -> ((current as? Duration) ?: Duration.ZERO).plusSeconds(1) },
        KotlinDuration::class.java to { current -> ((current as? KotlinDuration) ?: KotlinDuration.ZERO) + 1.seconds },
        // The other scalars Wow's JSON writes ([WireTypes.SCALARS]), each of two values that read back as themselves.
        UByte::class.java to two(1.toUByte(), 2.toUByte()),
        UShort::class.java to two(1.toUShort(), 2.toUShort()),
        UInt::class.java to two(1u, 2u),
        ULong::class.java to two(1uL, 2uL),
        Number::class.java to two(BigDecimal("1.5"), BigDecimal("2.5")),
        Year::class.java to two(Year.of(2025), Year.of(2026)),
        YearMonth::class.java to two(YearMonth.of(2025, 1), YearMonth.of(2025, 2)),
        MonthDay::class.java to two(MonthDay.of(1, 2), MonthDay.of(1, 3)),
        LocalTime::class.java to two(LocalTime.of(3, 4, 5), LocalTime.of(3, 4, 6)),
        OffsetTime::class.java to two(
            OffsetTime.of(3, 4, 5, 0, ZoneOffset.UTC),
            OffsetTime.of(3, 4, 6, 0, ZoneOffset.UTC),
        ),
        Period::class.java to two(Period.ofDays(1), Period.ofDays(2)),
        Calendar::class.java to two(calendarAt(1000L), calendarAt(2000L)),
        ZoneId::class.java to two(ZoneId.of("Asia/Shanghai"), ZoneId.of("Europe/Paris")),
        ZoneOffset::class.java to two(ZoneOffset.ofHours(1), ZoneOffset.ofHours(2)),
        TimeZone::class.java to two(TimeZone.getTimeZone("Asia/Shanghai"), TimeZone.getTimeZone("Europe/Paris")),
        Locale::class.java to two(Locale.CHINA, Locale.FRANCE),
        Currency::class.java to two(Currency.getInstance("CNY"), Currency.getInstance("EUR")),
        URI::class.java to two(URI.create("https://example.com/a"), URI.create("https://example.com/b")),
        URL::class.java to two(
            URI.create("https://example.com/a").toURL(),
            URI.create("https://example.com/b").toURL(),
        ),
    )

    /** A value of [type] other than [current], or none where the probe has no sample of [type]. */
    fun distinct(type: Class<*>, current: Any?): Any? = GENERATORS[type]?.invoke(current)

    /** The classes the probe has samples of. */
    val sampled: Set<Class<*>> get() = GENERATORS.keys

    /** [first], unless [current] is it, then [second]. */
    private fun two(first: Any, second: Any): (Any?) -> Any = { current -> if (current == first) second else first }

    private fun calendarAt(millis: Long): Calendar =
        GregorianCalendar(TimeZone.getTimeZone("UTC")).apply { timeInMillis = millis }
}
