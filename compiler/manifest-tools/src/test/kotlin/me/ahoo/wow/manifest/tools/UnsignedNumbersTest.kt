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
import org.junit.jupiter.api.Test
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
        val defs = SchemaIntrospector(type.classLoader).complete(QueryKeywordsTest.fragment(type)).defs
        return (defs.getValue(type.name) as Map<*, *>)["properties"] as Map<String, Map<String, Any?>>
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
            ("uShort" to "short") to listOf(BREAKING, BREAKING, BREAKING),
            ("int" to "uInt") to listOf(BREAKING, BREAKING, BREAKING),
            ("number" to "double") to listOf(BREAKING, BREAKING, BREAKING),
            ("uInt" to "long") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("long" to "uInt") to listOf(BREAKING, BREAKING, ADDITIVE),
            // And each unsigned range within the ranges that hold it, and out of those that do not.
            ("uByte" to "short") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uByte" to "uShort") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uShort" to "float") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uInt" to "double") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uInt" to "float") to listOf(BREAKING, BREAKING, BREAKING),
            ("uLong" to "bigInteger") to listOf(ADDITIVE, ADDITIVE, BREAKING),
            ("uLong" to "long") to listOf(BREAKING, BREAKING, BREAKING),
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
    fun `a state view reads each back as the class its schema names`() {
        val contract = SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(HeldUnsigned::class.java))
        val view = StateViewSources(contract.defs, mapOf("shop" to "shop.contract")) { false }
            .of(contract.contexts.single()).single().text
        view.assert().contains("val maybe: kotlin.UInt?", "kotlin.collections.List<kotlin.UInt>", "kotlin.ULong>")
        val numbers = SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(UnsignedNumbers::class.java))
        StateViewSources(numbers.defs, mapOf("shop" to "shop.contract")) { false }.of(numbers.contexts.single()).single()
            .text.assert().contains("val uByte: kotlin.UByte", "val uLong: kotlin.ULong", "val number: kotlin.Number")
    }

    private companion object {
        val DIRECTIONS = listOf(SchemaDirection.INPUT, SchemaDirection.STORED, SchemaDirection.OUTPUT)
        const val ADDITIVE = "ADDITIVE"
        const val BREAKING = "BREAKING"
    }
}
