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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.FormatShapes
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WireTypes
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.Date
import java.util.Optional
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** An enumeration of a class-wide format: Jackson writes each value as its index. */
@JsonFormat(shape = JsonFormat.Shape.NUMBER)
enum class NumberedLevel { LOW, HIGH }

enum class NamedLevel { LOW, HIGH }

/** An enumeration of no constant: no value of it is ever written. */
enum class Unvalued

/** One property of each shape a `@JsonFormat` writes otherwise than its schema describes. */
data class OtherwiseWritten(
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantNumber: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER_INT) val dateNumber: Date,
    @field:JsonFormat(shape = JsonFormat.Shape.STRING) val decimalText: BigDecimal,
    @field:JsonFormat(shape = JsonFormat.Shape.STRING) val longText: Long,
    @field:JsonFormat(pattern = "yyyy/MM/dd") val datePattern: LocalDate,
    @field:JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss") val localPattern: LocalDateTime,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val levelNumber: NamedLevel,
    val numberedLevel: NumberedLevel,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instants: List<Instant>,
)

data class InstantOnly(@field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val at: Instant)

/** A bean Jackson writes as the array of its properties' values. */
@JsonFormat(shape = JsonFormat.Shape.ARRAY)
data class Point(val x: Int, val y: Int)

/** A format on an interface, which Jackson's view of a class that implements it merges in. */
@JsonFormat(shape = JsonFormat.Shape.ARRAY)
interface Shaped

data class ShapedPoint(val x: Int, val y: Int) : Shaped

/**
 * The other shapes and patterns, each as Jackson writes it: a shape it writes as another type than it names (an
 * `Instant` of `ARRAY` as a number), an enumeration's shape it refuses, a pattern on each kind of formatted value, a
 * class's shape from an interface, and a reference whose content Jackson writes in the property's format.
 */
data class OtherShapes(
    @field:JsonFormat(shape = JsonFormat.Shape.ARRAY) val instantArray: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantArrayItems: Array<Instant>,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val flag: Boolean,
    @field:JsonFormat(shape = JsonFormat.Shape.OBJECT) val levelObject: NamedLevel,
    @field:JsonFormat(pattern = "yyyy") val datePattern: Date,
    @field:JsonFormat(pattern = "yyyy") val calendarPattern: java.util.Calendar,
    @field:JsonFormat(pattern = "yyyy-MM-dd HH:mm") val offsetMinutes: OffsetDateTime,
    val point: Point,
    val shaped: ShapedPoint,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantOptional: Optional<Instant>,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantReference: AtomicReference<Instant>,
)

/**
 * A `@JsonFormat` that writes what the schema describes: a string as a string, a pattern on text, a time zone, an ISO
 * pattern that writes the text Wow's JSON writes, and the shapes and patterns Jackson does not apply to a value's class
 * (a boolean shape on a `String`, an object shape on an `Instant`, a pattern on a `Double` or a `UUID`).
 */
data class WrittenAsDescribed(
    @field:JsonFormat(shape = JsonFormat.Shape.STRING) val instant: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.OBJECT) val instantObject: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.POJO) val instantPojo: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.BOOLEAN) val textBoolean: String,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER_FLOAT) val textFloat: String,
    @field:JsonFormat(pattern = "#.00") val doublePattern: Double,
    @field:JsonFormat(pattern = "x") val uuidPattern: UUID,
    @field:JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ssXXX") val offsetIso: OffsetDateTime,
    @field:JsonFormat(pattern = "yyyy-MM-dd") val dateIso: LocalDate,
    @field:JsonFormat(pattern = "any") val text: String,
    @field:JsonFormat(timezone = "UTC") val date: Date,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val count: Int,
    @field:JsonFormat(shape = JsonFormat.Shape.STRING) val level: NamedLevel,
    @field:JsonFormat(shape = JsonFormat.Shape.OBJECT) val item: Item,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val counts: Map<String, Int>,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val maybe: java.util.Optional<Int>,
    @field:JsonFormat(pattern = "x") val patterned: Item,
    val lenient: Lenient,
    val texted: Texted,
)

/** A class whose format sets a pattern alone, which a bean's properties take nothing from. */
@JsonFormat(pattern = "x")
data class Texted(val note: String)

/** A class whose format only reads leniently: it writes as its schema describes. */
@JsonFormat(lenient = com.fasterxml.jackson.annotation.OptBoolean.TRUE)
data class Lenient(val note: String)

data class Item(val sku: String)

/**
 * A `@JsonFormat` whose shape or pattern writes a value otherwise than its schema describes it (#7524): a `Date` as
 * epoch milliseconds under `date-time`, a `BigDecimal` as text under `decimal`, an enumeration as its index under its
 * names, a `LocalDate` in a pattern under `date`. The schema is the contract the views, the clients and the queries read,
 * so the generation refuses such a property, naming it, as it refuses the other shapes it cannot describe.
 */
class FormatShapesTest {
    private fun complete(state: Class<*>) = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(state))

    @Test
    fun `a value a @JsonFormat writes otherwise than its schema describes should fail the generation, named`() {
        val owner = OtherwiseWritten::class.java.name
        assertThrows<IllegalStateException> { complete(OtherwiseWritten::class.java) }.message.assert().contains(
            "$owner.instantNumber (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number, which its " +
                "schema describes as a string",
            "$owner.dateNumber (java.util.Date): @JsonFormat(shape = NUMBER_INT) writes it as a number",
            "$owner.decimalText (java.math.BigDecimal): @JsonFormat(shape = STRING) writes it as a string, which its " +
                "schema describes as a number",
            "$owner.longText (long): @JsonFormat(shape = STRING) writes it as a string",
            "$owner.datePattern (java.time.LocalDate): @JsonFormat(pattern = \"yyyy/MM/dd\") writes it in its own " +
                "text (\"2026/01/02\", where Wow's JSON writes \"2026-01-02\"), which its schema does not describe",
            "$owner.localPattern (java.time.LocalDateTime): @JsonFormat(pattern = \"yyyy-MM-dd HH:mm:ss\")",
            "$owner.levelNumber (${NamedLevel::class.java.name}): @JsonFormat(shape = NUMBER) writes it as a number, " +
                "which its schema describes by its names",
            "$owner.numberedLevel (${NumberedLevel::class.java.name}): @JsonFormat(shape = NUMBER)",
            "$owner.instants[] (java.time.Instant): @JsonFormat(shape = NUMBER)",
            "declare the property's schema",
        )
    }

    @Test
    fun `each JSON type a shape writes, and a pattern on each formatted value, should fail the generation`() {
        val owner = OtherShapes::class.java.name
        val refusal = assertThrows<IllegalStateException> { complete(OtherShapes::class.java) }.message
        refusal.assert().contains(
            "$owner.instantArray (java.time.Instant): @JsonFormat(shape = ARRAY) writes it as a number",
            "$owner.instantArrayItems[] (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number",
            "$owner.flag (boolean): @JsonFormat(shape = NUMBER) writes it as a number, which its schema describes as " +
                "a boolean",
            "$owner.levelObject (${NamedLevel::class.java.name}): @JsonFormat(shape = OBJECT) is one Jackson refuses " +
                "to write it in",
            "$owner.datePattern (java.util.Date): @JsonFormat(pattern = \"yyyy\") writes it in its own text (\"2026\"",
            "$owner.calendarPattern (java.util.Calendar): @JsonFormat(pattern = \"yyyy\")",
            "$owner.offsetMinutes (java.time.OffsetDateTime): @JsonFormat(pattern = \"yyyy-MM-dd HH:mm\")",
            "$owner.point (${Point::class.java.name}): @JsonFormat(shape = ARRAY) writes it as an array, which its " +
                "schema describes as an object",
            "$owner.shaped (${ShapedPoint::class.java.name}): @JsonFormat(shape = ARRAY) writes it as an array",
            "$owner.instantOptional (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number",
            "$owner.instantReference (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number",
        )
    }

    @Test
    fun `a property whose schema the module declares should not be looked into`() {
        val declared = mapOf("${InstantOnly::class.java.name}#at" to """{"type":"number"}""")
        SchemaIntrospector(javaClass.classLoader, declared).complete(stateFragment(InstantOnly::class.java)).defs
            .assert().containsKey("shop.plan")
    }

    @Test
    fun `a @JsonFormat that writes what the schema describes should be generated`() {
        complete(WrittenAsDescribed::class.java).defs.assert().containsKey("shop.plan")
    }

    @Test
    fun `every class the generator describes as a scalar should have a value, written as its schema's JSON type`() {
        WireTypes.SCALARS.keys.forEach { type ->
            FormatShapes.SAMPLES.assert().describedAs(type.name).containsKey(type.kotlin.javaObjectType)
            FormatShapes.problemOf(type, JsonFormat.Value.empty()).assert().describedAs(type.name).isNull()
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("table")
    fun `a format should be refused exactly where Wow's JSON writes the value otherwise than its schema states`(
        type: Class<*>,
        format: JsonFormat.Value,
        refused: String?,
    ) {
        val problem = FormatShapes.problemOf(type, format)
        if (refused == null) problem.assert().isNull() else problem.assert().contains(refused)
    }

    companion object {
        private fun shape(shape: JsonFormat.Shape) = JsonFormat.Value.forShape(shape)

        private fun pattern(pattern: String) = JsonFormat.Value.forPattern(pattern)

        /**
         * One rule (#7524): a format whose shape writes another JSON type than the value's schema states, or whose
         * pattern writes a value of whole seconds, or a number, in another text than Wow's JSON does, is refused; one
         * that changes nothing the schema states passes, and so does one Jackson does not apply to the value's class.
         */
        @JvmStatic
        fun table(): List<Arguments> = listOf(
            Arguments.of(Instant::class.java, shape(JsonFormat.Shape.NUMBER), "writes it as a number"),
            Arguments.of(Instant::class.java, shape(JsonFormat.Shape.ARRAY), "writes it as a number"),
            Arguments.of(Instant::class.java, shape(JsonFormat.Shape.STRING), null),
            Arguments.of(Instant::class.java, shape(JsonFormat.Shape.OBJECT), null),
            Arguments.of(Date::class.java, shape(JsonFormat.Shape.NUMBER_INT), "writes it as a number"),
            Arguments.of(Date::class.java, pattern("yyyy"), "writes it in its own text (\"2026\""),
            Arguments.of(BigDecimal::class.java, shape(JsonFormat.Shape.STRING), "describes as a number"),
            Arguments.of(java.lang.Long::class.java, shape(JsonFormat.Shape.STRING), "writes it as a string"),
            Arguments.of(Int::class.javaPrimitiveType, shape(JsonFormat.Shape.STRING), "writes it as a string"),
            Arguments.of(Int::class.javaPrimitiveType, shape(JsonFormat.Shape.NUMBER), null),
            Arguments.of(java.lang.Boolean::class.java, shape(JsonFormat.Shape.NUMBER), "describes as a boolean"),
            Arguments.of(String::class.java, shape(JsonFormat.Shape.BOOLEAN), null),
            Arguments.of(LocalDate::class.java, pattern("yyyy/MM/dd"), "(\"2026/01/02\", where Wow's JSON writes"),
            Arguments.of(LocalDate::class.java, pattern("yyyy-MM-dd"), null),
            Arguments.of(LocalDate::class.java, shape(JsonFormat.Shape.ARRAY), "writes it as an array"),
            Arguments.of(LocalDateTime::class.java, pattern("yyyy-MM-dd HH:mm:ss"), "writes it in its own text"),
            Arguments.of(LocalDateTime::class.java, pattern("yyyy-MM-dd'T'HH:mm:ss"), null),
            Arguments.of(OffsetDateTime::class.java, pattern("yyyy-MM-dd'T'HH:mm:ssXXX"), null),
            Arguments.of(OffsetDateTime::class.java, pattern("yyyy-MM-dd HH:mm"), "writes it in its own text"),
            Arguments.of(java.lang.Double::class.java, pattern("#.00"), null),
            Arguments.of(BigDecimal::class.java, pattern("#.00"), null),
            Arguments.of(UUID::class.java, pattern("x"), null),
            Arguments.of(NamedLevel::class.java, shape(JsonFormat.Shape.NUMBER), "describes by its names"),
            Arguments.of(NamedLevel::class.java, shape(JsonFormat.Shape.OBJECT), "Jackson refuses to write it in"),
            Arguments.of(NamedLevel::class.java, shape(JsonFormat.Shape.STRING), null),
            Arguments.of(Unvalued::class.java, shape(JsonFormat.Shape.NUMBER), null),
        )
    }
}
