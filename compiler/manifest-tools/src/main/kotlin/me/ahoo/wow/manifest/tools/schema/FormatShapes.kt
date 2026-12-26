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

package me.ahoo.wow.manifest.tools.schema

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenPlaces
import me.ahoo.wow.manifest.tools.schema.WireTypes.JsonType
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * The values a `@JsonFormat` makes Wow's JSON write otherwise than their schemas describe them (#7524): the generator
 * describes a platform value by its class ([WireTypes.SCALARS]) and an enumeration by its names, and reads no
 * `@JsonFormat`, so the schema, which the views, the clients and the queries read, would state what no writer writes.
 *
 * One rule decides it, as Jackson applies the format: a format whose shape writes another JSON type than the value's
 * schema states, or whose pattern writes a value in another text than Wow's JSON writes it without one, is refused,
 * naming the path. The format is the one Jackson resolves for the value ([formatOf]): its class's (an interface's or a
 * mix-in's merged in, with the mapper's configured override) with the property's own over it. A value of each class
 * the generator describes ([SAMPLES], of whole seconds) is written in that format by Wow's state mapper and compared,
 * so a shape or a pattern Jackson does not apply to the class (a boolean shape on a `String`, a pattern on a `Double`)
 * passes, and so does a pattern that writes the text Wow's JSON does (an ISO pattern on an `OffsetDateTime`). A bean,
 * which the schema describes as an object, is refused a shape that writes it otherwise (`ARRAY`).
 */
internal object FormatShapes {
    /**
     * A value of each class [WireTypes.SCALARS] describes, by the class Jackson's serializer handles (a primitive's
     * box): the dates and times of whole seconds, so a pattern that only leaves out a fraction Wow's JSON writes none
     * of for them writes the same text.
     */
    val SAMPLES: Map<Class<*>, Any> = mapOf(
        java.lang.Boolean::class.java to true,
        java.lang.Integer::class.java to 1234,
        java.lang.Short::class.java to 1234.toShort(),
        java.lang.Byte::class.java to 12.toByte(),
        Year::class.java to Year.of(2026),
        java.lang.Long::class.java to 1234L,
        BigInteger::class.java to BigInteger.valueOf(1234),
        java.lang.Float::class.java to 1234.5f,
        java.lang.Double::class.java to 1234.5,
        BigDecimal::class.java to BigDecimal("1234.50"),
        UByte::class.java to 12.toUByte(),
        UShort::class.java to 1234.toUShort(),
        UInt::class.java to 1234u,
        ULong::class.java to 1234uL,
        Number::class.java to 1234.5,
        Instant::class.java to Instant.parse("2026-01-02T03:04:05Z"),
        OffsetDateTime::class.java to OffsetDateTime.parse("2026-01-02T03:04:05+08:00"),
        ZonedDateTime::class.java to ZonedDateTime.parse("2026-01-02T03:04:05+08:00[Asia/Shanghai]"),
        Date::class.java to Date.from(Instant.parse("2026-01-02T03:04:05Z")),
        Calendar::class.java to GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            time = Date.from(Instant.parse("2026-01-02T03:04:05Z"))
        },
        LocalDate::class.java to LocalDate.of(2026, 1, 2),
        LocalTime::class.java to LocalTime.of(3, 4, 5),
        OffsetTime::class.java to OffsetTime.of(3, 4, 5, 0, ZoneOffset.ofHours(8)),
        Duration::class.java to Duration.ofSeconds(3725),
        Period::class.java to Period.of(1, 2, 3),
        kotlin.time.Duration::class.java to 3725.seconds,
        UUID::class.java to UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"),
        URI::class.java to URI.create("https://example.com/a"),
        java.net.URL::class.java to URI.create("https://example.com/a").toURL(),
        ByteArray::class.java to byteArrayOf(1, 2, 3),
        String::class.java to "text",
        java.lang.Character::class.java to 'c',
        LocalDateTime::class.java to LocalDateTime.of(2026, 1, 2, 3, 4, 5),
        YearMonth::class.java to YearMonth.of(2026, 1),
        MonthDay::class.java to MonthDay.of(1, 2),
        ZoneId::class.java to ZoneId.of("Asia/Shanghai"),
        ZoneOffset::class.java to ZoneOffset.ofHours(8),
        TimeZone::class.java to TimeZone.getTimeZone("UTC"),
        Locale::class.java to Locale.CHINA,
        Currency::class.java to Currency.getInstance("CNY"),
    )

    /** The state mapper with a value class's format set, as Jackson applies a property's: one per class and format. */
    private val mappers = ConcurrentHashMap<Pair<Class<*>, JsonFormat.Value>, JsonMapper>()

    /** The format Jackson gives a class's values wherever they are held, by the class. */
    private val classFormats = ConcurrentHashMap<Class<*>, JsonFormat.Value>()

    /**
     * The format Jackson writes a value of [type] in: its class's own, as Jackson's introspection finds it (from the
     * class, an interface or a mix-in, with the mapper's configured override for the class), with the property's [own]
     * format over it; null when it sets neither a shape nor a pattern.
     */
    fun formatOf(type: Class<*>, own: JsonFormat.Value?): JsonFormat.Value? =
        classFormats.computeIfAbsent(type) {
            val config = StateJson.mapper.serializationConfig()
            val annotated = config.classIntrospectorInstance().forOperation(config)
                .introspectClassAnnotations(config.constructType(type))
            val own = config.annotationIntrospector.findFormat(config, annotated)
            config.getDefaultPropertyFormat(type).withOverrides(own)
        }.withOverrides(own).takeIf { it.shape != JsonFormat.Shape.ANY || it.hasPattern() }

    /** Why Wow's JSON writes a value of [type] in [format] otherwise than its schema describes it; null when it does not. */
    fun problemOf(type: Class<*>, format: JsonFormat.Value): String? = if (type.isEnum) {
        // An enumeration of no constant holds no value to write.
        type.enumConstants.firstOrNull()?.let { problemOf(type, format, it, JsonType.STRING, "by its names") }
    } else {
        WireTypes.SCALARS[type]?.let { scalar ->
            val sample = SAMPLES.getValue(type.kotlin.javaObjectType)
            problemOf(type, format, sample, scalar.type, "as ${describedAs(scalar.type)}")
        } ?: objectProblemOf(type, format.shape)
    }

    /** Why [sample], a value of [type] whose schema states [expected], [described] so, is written otherwise in [format]. */
    private fun problemOf(
        type: Class<*>,
        format: JsonFormat.Value,
        sample: Any,
        expected: JsonType,
        described: String,
    ): String? {
        val handled = type.kotlin.javaObjectType
        val shaped = format.shape != JsonFormat.Shape.ANY
        val attribute = if (shaped) "@JsonFormat(shape = ${format.shape})" else patterned(format)
        val written = runCatching { written(handled, sample, format) }
            .getOrElse { return "$attribute is one Jackson refuses to write it in" }
        val node = StateJson.mapper.readTree(written)
        if (!holds(expected, node)) {
            return "$attribute writes it as ${kindOf(node)}, which its schema describes $described"
        }
        val plain = written(handled, sample, format.withPattern(""))
        return if (format.hasPattern() && written != plain) {
            "${patterned(format)} writes it in its own text ($written, where Wow's JSON writes $plain), which its " +
                "schema does not describe"
        } else {
            null
        }
    }

    private fun patterned(format: JsonFormat.Value) = "@JsonFormat(pattern = \"${format.pattern}\")"

    /** The JSON text Wow's state mapper writes [value], of the class [handled], in [format]. */
    private fun written(handled: Class<*>, value: Any, format: JsonFormat.Value): String =
        mappers.computeIfAbsent(handled to format) {
            StateJson.mapper.rebuild().withConfigOverride(handled) { it.setFormat(format) }.build()
        }.writeValueAsString(value)

    /** Whether [node] is a value of the JSON [type] a schema states. */
    private fun holds(type: JsonType, node: JsonNode): Boolean = when (type) {
        JsonType.INTEGER -> node.isIntegralNumber
        JsonType.NUMBER -> node.isNumber
        JsonType.STRING -> node.isString
        JsonType.BOOLEAN -> node.isBoolean
    }

    /** The JSON [node] is, in a message: `a number`, `an array`. */
    private fun kindOf(node: JsonNode): String =
        node.nodeType.name.lowercase().let { if (it.first() in "aeiou") "an $it" else "a $it" }

    /** What the schema of a scalar of the JSON [type] describes it as, in a message. */
    private fun describedAs(type: JsonType): String = when (type) {
        JsonType.INTEGER, JsonType.NUMBER -> "a number"
        JsonType.STRING -> "a string"
        JsonType.BOOLEAN -> "a boolean"
    }

    /**
     * Why a value of the class [type], which its schema describes as an object, is written otherwise in [shape]: a
     * bean of `shape = ARRAY`, its properties' values in an array. A container is its elements' (a list's
     * `@JsonFormat` is its elements'), and a platform class's own schema is its own.
     */
    private fun objectProblemOf(type: Class<*>, shape: JsonFormat.Shape): String? {
        val described = !type.isArray && !Collection::class.java.isAssignableFrom(type) &&
            !Map::class.java.isAssignableFrom(type) && !WireTypes.isPlatform(type)
        return if (described && shape == JsonFormat.Shape.ARRAY) {
            "@JsonFormat(shape = $shape) writes it as an array, which its schema describes as an object"
        } else {
            null
        }
    }

    /**
     * Where the [roots], the classes a fragment refers to, hold a value a `@JsonFormat` writes otherwise than its schema
     * describes it ([problemOf]), each named by its path and its class; a class or a property whose schema the module
     * declares ([declared], the keys of `wow { schemaOverrides }`) is not looked into.
     */
    fun problems(
        roots: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
    ): List<String> = buildList {
        val walk = WrittenPlaces(models) { step ->
            (step.type.name in declared || step.property in declared).also { skipped ->
                val problem = formatOf(step.type, step.format)?.takeUnless { skipped }?.let { problemOf(step.type, it) }
                problem?.let { add("${step.path} (${step.type.name}): $it") }
            }
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The failure of [problems], naming each and the two ways out. */
    fun problem(problems: List<String>): String =
        "Values a @JsonFormat writes otherwise than their schemas describe them: ${problems.joinToString("; ")}. " +
            "Remove the @JsonFormat, so Wow's JSON writes the value as its schema says, or declare the property's " +
            "schema as it is written in wow { schemaOverrides.put(\"<the class's binary name>#<the property>\", " +
            "\"<JSON Schema>\") } and give it a reader."
}
