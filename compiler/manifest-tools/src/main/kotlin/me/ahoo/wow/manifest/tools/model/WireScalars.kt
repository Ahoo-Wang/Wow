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

package me.ahoo.wow.manifest.tools.model

/**
 * The platform classes Wow's JSON writes as scalars, with each scalar's JSON type and optional format: shared by the
 * model walk ([WrittenModelWalkHelpers]) and schema generation (`WireTypes`).
 */
internal object WireScalars {
    const val INT32 = "int32"
    const val INT64 = "int64"
    const val FLOAT = "float"
    const val BIGINT = "bigint"
    const val DECIMAL = "decimal"
    const val DATE_TIME = "date-time"
    const val DATE = "date"
    const val TIME = "time"
    const val DURATION = "duration"
    const val UUID = "uuid"
    const val URI = "uri"
    const val BYTE = "byte"

    /** A schema's JSON type of a scalar value. */
    enum class JsonType(val keyword: String) {
        STRING("string"),
        INTEGER("integer"),
        NUMBER("number"),
        BOOLEAN("boolean"),
    }

    /** How Wow's JSON writes a value of a platform class: a scalar of [type], told apart by its [format] if any. */
    data class Scalar(val type: JsonType, val format: String? = null)

    private val INT32_SCALAR = Scalar(JsonType.INTEGER, INT32)
    private val INT64_SCALAR = Scalar(JsonType.INTEGER, INT64)
    private val BIGINT_SCALAR = Scalar(JsonType.INTEGER, BIGINT)
    private val STRING_SCALAR = Scalar(JsonType.STRING)
    private val BOOLEAN_SCALAR = Scalar(JsonType.BOOLEAN)

    /**
     * The platform classes a state, a command or an event holds as a scalar, as Wow's JSON (`WowJson`) writes them,
     * with their schema's type and format: the one place both come from. A class matches by itself, not by a subclass.
     * `WireScalarsTest` writes a value of each with `WowJson` and compares, so an entry without a value there fails it,
     * and so does a class written otherwise.
     */
    val SCALARS: Map<Class<*>, Scalar> = mapOf(
        Boolean::class.javaPrimitiveType!! to BOOLEAN_SCALAR,
        java.lang.Boolean::class.java to BOOLEAN_SCALAR,
        Int::class.javaPrimitiveType!! to INT32_SCALAR,
        java.lang.Integer::class.java to INT32_SCALAR,
        Short::class.javaPrimitiveType!! to INT32_SCALAR,
        java.lang.Short::class.java to INT32_SCALAR,
        Byte::class.javaPrimitiveType!! to INT32_SCALAR,
        java.lang.Byte::class.java to INT32_SCALAR,
        java.time.Year::class.java to INT32_SCALAR,
        Long::class.javaPrimitiveType!! to INT64_SCALAR,
        java.lang.Long::class.java to INT64_SCALAR,
        java.math.BigInteger::class.java to BIGINT_SCALAR,
        // Kotlin's unsigned numbers, as Wow's JSON writes and reads them: unsigned, each its range.
        UByte::class.java to INT32_SCALAR,
        UShort::class.java to INT32_SCALAR,
        UInt::class.java to INT64_SCALAR,
        ULong::class.java to BIGINT_SCALAR,
        Float::class.javaPrimitiveType!! to Scalar(JsonType.NUMBER, FLOAT),
        java.lang.Float::class.java to Scalar(JsonType.NUMBER, FLOAT),
        Double::class.javaPrimitiveType!! to Scalar(JsonType.NUMBER),
        java.lang.Double::class.java to Scalar(JsonType.NUMBER),
        java.math.BigDecimal::class.java to Scalar(JsonType.NUMBER, DECIMAL),
        // A Number, which Wow's JSON reads exactly (a Long, a BigInteger or a BigDecimal), as a BigDecimal holds it.
        Number::class.java to Scalar(JsonType.NUMBER, DECIMAL),
        java.time.Instant::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.time.OffsetDateTime::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.time.ZonedDateTime::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.util.Date::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.util.Calendar::class.java to Scalar(JsonType.STRING, DATE_TIME),
        java.time.LocalDate::class.java to Scalar(JsonType.STRING, DATE),
        java.time.LocalTime::class.java to Scalar(JsonType.STRING, TIME),
        java.time.OffsetTime::class.java to Scalar(JsonType.STRING, TIME),
        java.time.Duration::class.java to Scalar(JsonType.STRING, DURATION),
        java.time.Period::class.java to Scalar(JsonType.STRING, DURATION),
        // As a `java.time.Duration` is, held as a class: nullable, an element, a map's value.
        kotlin.time.Duration::class.java to Scalar(JsonType.STRING, DURATION),
        java.util.UUID::class.java to Scalar(JsonType.STRING, UUID),
        java.net.URI::class.java to Scalar(JsonType.STRING, URI),
        java.net.URL::class.java to Scalar(JsonType.STRING, URI),
        // A byte array is written as its Base64 text.
        ByteArray::class.java to Scalar(JsonType.STRING, BYTE),
    ) + listOf(
        String::class.java,
        Char::class.javaPrimitiveType!!,
        java.lang.Character::class.java,
        java.time.LocalDateTime::class.java,
        java.time.YearMonth::class.java,
        java.time.MonthDay::class.java,
        java.time.ZoneId::class.java,
        java.time.ZoneOffset::class.java,
        java.util.TimeZone::class.java,
        java.util.Locale::class.java,
        java.util.Currency::class.java,
    ).associateWith { STRING_SCALAR }
}
