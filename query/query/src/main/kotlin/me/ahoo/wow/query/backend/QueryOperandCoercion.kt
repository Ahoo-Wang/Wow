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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.QueryViolation
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Parses an ISO-8601 date-time (with or without offset/zone; naive timestamps are interpreted at UTC) or calendar date
 * (`YYYY-MM-DD`, at start of day UTC) into an [Instant], or `null` when [text] is neither.
 */
@InternalWowApi
fun parseIsoInstantOrNull(text: String): Instant? = try {
    when (
        val parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(
            text,
            ZonedDateTime::from,
            LocalDateTime::from,
        )
    ) {
        is ZonedDateTime -> parsed.toInstant()
        else -> (parsed as LocalDateTime).toInstant(ZoneOffset.UTC)
    }
} catch (_: DateTimeParseException) {
    try {
        LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant()
    } catch (_: DateTimeParseException) {
        null
    }
}

/**
 * Parses [text] as an ISO-8601 date or date-time via [parseIsoInstantOrNull], throwing a `STORAGE_UNSUPPORTED`
 * rejection referencing [field] when [text] cannot be parsed.
 */
@InternalWowApi
fun parseIsoInstant(text: String, field: QueryField<*>): Instant =
    parseIsoInstantOrNull(text) ?: throw QueryViolation.StorageUnsupported(
        "a date operand that is not an ISO-8601 date or date-time",
        field,
    ).rejection()

/**
 * Coerces a temporal query [operand] ([Instant], [OffsetDateTime], epoch-millisecond [Number], or ISO-8601 [String])
 * into an [Instant], throwing a `STORAGE_UNSUPPORTED` rejection referencing [field] for unsupported values.
 */
@InternalWowApi
fun parseInstantOperand(operand: Any, field: QueryField<*>): Instant = when (operand) {
    is Instant -> operand
    is OffsetDateTime -> operand.toInstant()
    is Number -> Instant.ofEpochMilli(operand.toLong())
    is String -> parseIsoInstant(operand, field)
    else -> throw QueryViolation.StorageUnsupported(
        "a [${operand.javaClass.simpleName}] operand for a date field",
        field,
    ).rejection()
}

/**
 * Converts a finite numeric [value] into a [BigDecimal], returning `null` for non-numeric or non-finite values.
 */
@InternalWowApi
fun toBigDecimalOrNull(value: Any?): BigDecimal? = when (value) {
    is BigDecimal -> value
    is BigInteger -> BigDecimal(value)
    is Double -> if (value.isFinite()) BigDecimal.valueOf(value) else null
    is Float -> if (value.isFinite()) BigDecimal(value.toString()) else null
    is Number -> BigDecimal.valueOf(value.toLong())
    else -> null
}

/**
 * Converts this [BigDecimal] to an exact [Long] if it has no fractional part and fits in 64-bit signed range, or `null`.
 */
@InternalWowApi
fun BigDecimal.toLongExactOrNull(): Long? = try {
    longValueExact()
} catch (_: ArithmeticException) {
    null
}
