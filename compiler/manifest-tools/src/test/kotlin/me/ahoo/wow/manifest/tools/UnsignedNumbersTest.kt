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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.codegen.StateViewSources
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger

/** One property of each unsigned Kotlin number, a `Number`, and the signed numbers they are compared with. */
@Suppress("unused")
class UnsignedNumbers(
    val uByte: UByte,
    val uShort: UShort,
    val uInt: UInt,
    val uLong: ULong,
    val number: Number,
    val short: Short,
    val int: Int,
    val long: Long,
    val bigInteger: BigInteger,
    val float: Float,
    val double: Double,
    val bigDecimal: BigDecimal,
)

/** Unsigned numbers held as their boxed classes: nullable, a list's items and a map's values. */
@Suppress("unused")
class HeldUnsigned(val maybe: UInt?, val many: List<UInt>, val byKey: Map<String, ULong>)

/** A value class over an unsigned number, which Jackson writes as its value. */
@JvmInline
value class Quantity(val value: UInt)

/** A value class over an unsigned number as a property. */
class Basket(val quantity: Quantity)

/** A value class over an unsigned number, nullable. */
@Suppress("unused")
class HeldQuantity(val quantity: Quantity?)

/** A value class over an unsigned number, a list's items. */
@Suppress("unused")
class ListedQuantities(val quantities: List<Quantity>)

/**
 * A number's schema says the range Wow's JSON reads and writes of its declared type (#7679): an unsigned Kotlin
 * number, which the JVM erases to its signed primitive, is its own range, the narrowest signed format that holds it
 * with its class and its bounds; a `Number`, which Wow's JSON reads exactly, is a `decimal`. The gate compares each as
 * its range.
 */
class UnsignedNumbersTest {
    private val mapper = JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build()

    @Suppress("UNCHECKED_CAST")
    private fun propertiesOf(type: Class<*>): Map<String, Map<String, Any?>> {
        val completed = SchemaIntrospector(type.classLoader).complete(QueryKeywordsTest.fragment(type))
        return SchemaIntrospectorFixtures.defOf(completed, type)["properties"] as Map<String, Map<String, Any?>>
    }

    private fun text(value: Any?): String = mapper.writeValueAsString(value)

    private fun range(format: String, type: String, maximum: Any) =
        mapOf("type" to "integer", "format" to format, "x-wow-class" to type, "minimum" to 0, "maximum" to maximum)

    @Test
    fun `each unsigned number is its own range, its narrowest signed format with its class and bounds`() {
        val properties = propertiesOf(UnsignedNumbers::class.java)
        text(properties["uByte"]).assert().isEqualTo(text(range("int32", "kotlin.UByte", 255)))
        text(properties["uShort"]).assert().isEqualTo(text(range("int32", "kotlin.UShort", 65535)))
        text(properties["uInt"]).assert().isEqualTo(text(range("int64", "kotlin.UInt", 4294967295L)))
        text(properties["uLong"]).assert()
            .isEqualTo(text(range("bigint", "kotlin.ULong", BigInteger("18446744073709551615"))))
        text(properties["number"]).assert()
            .isEqualTo(text(mapOf("type" to "number", "format" to "decimal", "x-wow-class" to "java.lang.Number")))
    }

    @Test
    fun `a nullable unsigned number, a list's items and a map's values are described by their class too`() {
        val properties = propertiesOf(HeldUnsigned::class.java)
        text(properties["maybe"]).assert()
            .isEqualTo(text(range("int64", "kotlin.UInt", 4294967295L) + ("type" to listOf("integer", "null"))))
        text(properties.getValue("many")["items"]).assert().isEqualTo(text(range("int64", "kotlin.UInt", 4294967295L)))
        text(properties.getValue("byKey")["additionalProperties"]).assert()
            .isEqualTo(text(range("bigint", "kotlin.ULong", BigInteger("18446744073709551615"))))
    }

    @Test
    fun `the gate compares each as its range, as an input, a stored record and an output`() {
        val schemas = propertiesOf(UnsignedNumbers::class.java)
        fun changes(old: String, new: String): List<String> = DIRECTIONS.map { direction ->
            SchemaCompatibility(mapOf("t" to schemas.getValue(old)), mapOf("t" to schemas.getValue(new)))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction)
                .single { it.description.startsWith("range changed") }.kind.name
        }
        mapOf(
            // The issue's: a narrowing in a command, a negative refused, a decimal rounded, and an output widened.
            ("uShort" to "short") to listOf(BREAKING, UNREADABLE, BREAKING),
            ("int" to "uInt") to listOf(BREAKING, UNREADABLE, BREAKING),
            ("number" to "double") to listOf(BREAKING, UNREADABLE, BREAKING),
            ("uInt" to "long") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("long" to "uInt") to listOf(BREAKING, UNREADABLE, ADDITIVE),
            // And each unsigned range within the ranges that hold it, and out of those that do not.
            ("uByte" to "short") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uByte" to "uShort") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uShort" to "float") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uInt" to "double") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uInt" to "float") to listOf(BREAKING, UNREADABLE, BREAKING),
            ("uLong" to "bigInteger") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uLong" to "long") to listOf(BREAKING, UNREADABLE, BREAKING),
            ("uLong" to "bigDecimal") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("int" to "number") to listOf(ADDITIVE, ADDITIVE, BREAKING),
        ).forEach { (pair, expected) ->
            changes(pair.first, pair.second).assert().describedAs("${pair.first} to ${pair.second}").isEqualTo(expected)
        }
        SchemaCompatibility(mapOf("t" to schemas.getValue("int")), mapOf("t" to schemas.getValue("uInt")))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.INPUT)
            .single { it.description.startsWith("range changed") }.description.assert()
            .isEqualTo("range changed from int32 (an Int) to int64 (a UInt): a UInt cannot hold every Int")
    }

    @Test
    fun `the gate names the bounds an unsigned range imposes, moves or lifts beside its range`() {
        val schemas = propertiesOf(UnsignedNumbers::class.java)
        fun entries(old: String, new: String, direction: SchemaDirection): List<String> =
            SchemaCompatibility(mapOf("t" to schemas.getValue(old)), mapOf("t" to schemas.getValue(new)))
                .compare("s", "#/\$defs/t", "#/\$defs/t", direction = direction)
                .filterNot { it.description.startsWith("range changed") }
                .map { "${it.kind.name} ${it.description}" }
        val imposed = listOf("maximum 4294967295 imposed", "minimum 0 imposed")
        val lifted = listOf("maximum 4294967295 lifted", "minimum 0 lifted")
        val liftedLong = listOf("maximum 18446744073709551615 lifted", "minimum 0 lifted")
        fun all(kind: String, descriptions: List<String>) = descriptions.map { "$kind $it" }
        mapOf(
            // A bound a command's body is checked against, imposed: an old client's value out of it is refused; a
            // stored record is not checked against it, and an output's readers take what is within it.
            ("int" to "uInt") to listOf(all(BREAKING, imposed), all(ADDITIVE, imposed), all(ADDITIVE, imposed)),
            ("uInt" to "long") to listOf(all(ADDITIVE, lifted), all(ADDITIVE, lifted), all(BREAKING, lifted)),
            ("uByte" to "uShort") to listOf(
                listOf("$ADDITIVE maximum raised from 255 to 65535"),
                listOf("$ADDITIVE maximum raised from 255 to 65535"),
                listOf("$BREAKING maximum raised from 255 to 65535"),
            ),
            ("uLong" to "bigInteger") to
                listOf(all(ADDITIVE, liftedLong), all(ADDITIVE, liftedLong), all(BREAKING, liftedLong)),
        ).forEach { (pair, expected) ->
            DIRECTIONS.map { entries(pair.first, pair.second, it) }.assert()
                .describedAs("${pair.first} to ${pair.second}").isEqualTo(expected)
        }
    }

    @Test
    fun `a value class over an unsigned number, which Wow's JSON writes as its signed int, is refused`() {
        // Wow's JSON writes the value class as the JVM's int that holds its UInt, signed, and reads that back, so a
        // reader outside Wow reads -1: the generation refuses it (#7724), nullable or a list's items too.
        WowJson.mapper.writeValueAsString(Basket(Quantity(UInt.MAX_VALUE))).assert().isEqualTo("""{"quantity":-1}""")
        WowJson.mapper.readValue("""{"quantity":-1}""", Basket::class.java).quantity.assert()
            .isEqualTo(Quantity(UInt.MAX_VALUE))
        mapOf(
            Basket::class.java to "quantity, a value class over UInt",
            HeldQuantity::class.java to "quantity, a value class over UInt",
            ListedQuantities::class.java to
                "quantities, a value class over UInt in its type kotlin.collections.List<${Quantity::class.java.name}>",
        ).forEach { (type, problem) ->
            assertThrows<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type))
            }.message.assert().isEqualTo(
                "Properties whose type is a value class over an unsigned number, which Wow's JSON writes as its " +
                    "signed carrier (UInt.MAX_VALUE as -1) and whose nullable form does not read back: " +
                    "${type.name}#$problem. Hold the unsigned number itself, or a value class over a Long or a " +
                    "String; no schema override lets it through."
            )
        }
    }

    @Test
    fun `a state view reads each back as the class its schema names`() {
        fun viewOf(state: Class<*>): String {
            val contract = SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(state))
            val sources = StateViewSources(contract.defs, mapOf("shop" to "shop.contract")) { false }
            return sources.of(contract.contexts.single()).single().text
        }
        viewOf(HeldUnsigned::class.java).assert()
            .contains("val maybe: kotlin.UInt?", "kotlin.collections.List<kotlin.UInt>", "kotlin.ULong>")
        viewOf(UnsignedNumbers::class.java).assert()
            .contains("val uByte: kotlin.UByte", "val uLong: kotlin.ULong", "val number: kotlin.Number")
    }

    private companion object {
        val DIRECTIONS = listOf(SchemaDirection.INPUT, SchemaDirection.STORED, SchemaDirection.OUTPUT)
        const val ADDITIVE = "ADDITIVE"
        const val BREAKING = "BREAKING"
        const val UNREADABLE = "UNREADABLE"
    }
}
