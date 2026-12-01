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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Date
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/** An enumeration of a class-wide format: Jackson writes each value as its index. */
@JsonFormat(shape = JsonFormat.Shape.NUMBER)
enum class NumberedLevel { LOW, HIGH }

enum class NamedLevel { LOW, HIGH }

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

/**
 * The other shapes and patterns: each type a shape writes, a pattern on each kind of formatted value, and a reference
 * whose content Jackson writes in the property's format.
 */
data class OtherShapes(
    @field:JsonFormat(shape = JsonFormat.Shape.ARRAY) val instantArray: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.OBJECT) val instantObject: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.POJO) val instantPojo: Instant,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantArrayItems: Array<Instant>,
    @field:JsonFormat(shape = JsonFormat.Shape.BOOLEAN) val textBoolean: String,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER_FLOAT) val textFloat: String,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val flag: Boolean,
    @field:JsonFormat(shape = JsonFormat.Shape.OBJECT) val levelObject: NamedLevel,
    @field:JsonFormat(pattern = "yyyy") val datePattern: Date,
    @field:JsonFormat(pattern = "yyyy") val calendarPattern: java.util.Calendar,
    @field:JsonFormat(pattern = "#.00") val doublePattern: Double,
    @field:JsonFormat(pattern = "x") val uuidPattern: java.util.UUID,
    val point: Point,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantOptional: Optional<Instant>,
    @field:JsonFormat(shape = JsonFormat.Shape.NUMBER) val instantReference: AtomicReference<Instant>,
)

/** A `@JsonFormat` that writes what the schema describes: a string as a string, a pattern on text, a time zone. */
data class WrittenAsDescribed(
    @field:JsonFormat(shape = JsonFormat.Shape.STRING) val instant: Instant,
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
                "text, which its schema does not describe",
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
        assertThrows<IllegalStateException> { complete(OtherShapes::class.java) }.message.assert().contains(
            "$owner.instantArray (java.time.Instant): @JsonFormat(shape = ARRAY) writes it as an array",
            "$owner.instantObject (java.time.Instant): @JsonFormat(shape = OBJECT) writes it as an object",
            "$owner.instantPojo (java.time.Instant): @JsonFormat(shape = POJO) writes it as an object",
            "$owner.instantArrayItems[] (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number",
            "$owner.textBoolean (java.lang.String): @JsonFormat(shape = BOOLEAN) writes it as a boolean",
            "$owner.textFloat (java.lang.String): @JsonFormat(shape = NUMBER_FLOAT) writes it as a number",
            "$owner.flag (boolean): @JsonFormat(shape = NUMBER) writes it as a number, which its schema describes as " +
                "a boolean",
            "$owner.levelObject (${NamedLevel::class.java.name}): @JsonFormat(shape = OBJECT) writes it as an object",
            "$owner.datePattern (java.util.Date): @JsonFormat(pattern = \"yyyy\")",
            "$owner.calendarPattern (java.util.Calendar): @JsonFormat(pattern = \"yyyy\")",
            "$owner.doublePattern (double): @JsonFormat(pattern = \"#.00\")",
            "$owner.uuidPattern (java.util.UUID): @JsonFormat(pattern = \"x\")",
            "$owner.point (${Point::class.java.name}): @JsonFormat(shape = ARRAY) writes it as an array, which its " +
                "schema describes as an object",
            "$owner.instantOptional (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number",
            "$owner.instantReference (java.time.Instant): @JsonFormat(shape = NUMBER) writes it as a number",
        )
    }

    @Test
    fun `a property whose schema the module declares should not be looked into`() {
        val declared = mapOf("${InstantOnly::class.java.name}#at" to """{"type":"number"}""")
        SchemaIntrospector(javaClass.classLoader, declared).complete(stateFragment(InstantOnly::class.java)).defs
            .assert().containsKey(InstantOnly::class.java.name)
    }

    @Test
    fun `a @JsonFormat that writes what the schema describes should be generated`() {
        complete(WrittenAsDescribed::class.java).defs.assert().containsKey(WrittenAsDescribed::class.java.name)
    }
}
