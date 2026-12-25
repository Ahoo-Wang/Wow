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

package me.ahoo.wow.spi.json

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.core.exc.StreamConstraintsException
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A decimal of negative scale is written and read as the integer it is ([WholeDecimals], #10418), as PostgreSQL's
 * `jsonb` gives it back, within the digits a literal may have.
 */
class WholeDecimalsTest {
    @JvmInline
    value class Money(val amount: BigDecimal)

    data class Held(
        val price: BigDecimal,
        val maybe: BigDecimal?,
        val money: Money,
        val maybeMoney: Money?,
        val lines: List<BigDecimal>,
        val rates: Map<String, BigDecimal>,
        val number: Number,
        val anything: Any?,
    )

    private val thousand = BigDecimal("1000")
    private val request = JsonReadFailures(WowJson.mapper).requestReader

    @Test
    fun `a negative scale should be written as its digits, wherever the decimal stands`() {
        val e3 = BigDecimal("1E+3")
        val held = Held(e3, e3, Money(e3), Money(e3), listOf(e3), mapOf("vat" to e3), e3, listOf(e3))
        for (mapper in listOf(WowJson.mapper, WowJson.reader, StateJson.mapper)) {
            mapper.writeValueAsString(held).assert().isEqualTo(
                """{"price":1000,"maybe":1000,"money":1000,"maybeMoney":1000,"lines":[1000],"rates":{"vat":1000},""" +
                    """"number":1000,"anything":[1000]}""",
            )
        }
    }

    @Test
    fun `a negative scale should be read as its integer, wherever the decimal stands`() {
        val json = """{"price":1e3,"maybe":1E+3,"money":1e3,"maybeMoney":10e2,"lines":[1e3],"rates":{"vat":1e3},""" +
            """"number":1e3,"anything":{"deep":[1e3,1e10,1e20,2.50]}}"""
        val anything = mapOf(
            "deep" to listOf(1000, 10_000_000_000, BigInteger("100000000000000000000"), BigDecimal("2.50")),
        )
        val held = Held(
            thousand,
            thousand,
            Money(thousand),
            Money(thousand),
            listOf(thousand),
            mapOf("vat" to thousand),
            1000,
            anything,
        )
        for (mapper in listOf(WowJson.mapper, WowJson.reader, StateJson.mapper)) {
            mapper.readValue(json, Held::class.java).assert().isEqualTo(held)
        }
    }

    @Test
    fun `every other scale, and zero's sign and digits, should be kept`() {
        for (text in listOf("2.50", "0.00", "0", "-7", "1E-7", "0.000001", "100", "-0.000001")) {
            val decimal = BigDecimal(text)
            WowJson.mapper.writeValueAsString(decimal).assert().isEqualTo(decimal.toString())
            WowJson.mapper.readValue(text, BigDecimal::class.java).assert().isEqualTo(decimal)
        }
        WowJson.mapper.writeValueAsString(BigDecimal("0E+2147483647")).assert().isEqualTo("0")
        WowJson.mapper.readValue("0e2147483647", BigDecimal::class.java).assert().isEqualTo(BigDecimal("0"))
        WowJson.mapper.readValue("0e2147483647", Any::class.java).assert().isEqualTo(0)
    }

    @Test
    fun `where no decimal is meant, a number without digits after its point should be read as its integer`() {
        // Written `15`, `0`, `10` and `12345678901234568`, each of which reads as an integer.
        val whole = mapOf<String, Any>(
            "1.5e1" to 15,
            "-1.5e1" to -15,
            "1.0e1" to 10,
            "0e0" to 0,
            "0.0e1" to 0,
            "1.2345678901234568e+16" to 12_345_678_901_234_568L,
            "1.2345678901234567890123e22" to BigInteger("12345678901234567890123"),
        )
        for ((text, integer) in whole) {
            for (mapper in listOf(WowJson.mapper, WowJson.reader, StateJson.mapper)) {
                mapper.readValue(text, Number::class.java).assert().describedAs(text).isEqualTo(integer)
                mapper.readValue("""{"a":[$text]}""", Any::class.java).assert().describedAs(text)
                    .isEqualTo(mapOf("a" to listOf(integer)))
                // What it writes back reads as the same value.
                mapper.readValue(mapper.writeValueAsString(integer), Any::class.java).assert().isEqualTo(integer)
            }
            // A decimal of scale 0 is what it was.
            WowJson.mapper.readValue(text, BigDecimal::class.java).assert().describedAs(text)
                .isEqualTo(BigDecimal(text)).isEqualTo(BigDecimal(integer.toString()))
        }
        // One digit after the point, a zero too, is a decimal's.
        for (text in listOf("1.0", "2.50", "0.0", "1.50e1", "1e-1")) {
            WowJson.mapper.readValue(text, Number::class.java).assert().isEqualTo(BigDecimal(text))
            WowJson.mapper.readValue(text, Any::class.java).assert().isEqualTo(BigDecimal(text))
        }
    }

    /** A store gives an average as a decimal, a whole one too: its class does not go by its value. */
    @Test
    fun `a tree's decimal without digits after its point should stay a decimal, its integer an integer`() {
        val row = JsonNodeFactory.instance.objectNode()
            .put("mean", BigDecimal("2")).put("other", BigDecimal("2.5")).put("count", 2).put("sum", BigDecimal("2E+3"))
        WowJson.mapper.treeToValue(row, Map::class.java).assert().isEqualTo(
            mapOf("mean" to BigDecimal("2"), "other" to BigDecimal("2.5"), "count" to 2, "sum" to 2000),
        )
    }

    @Test
    fun `an exponent past the widest stored number should be refused, its digits never made`() {
        val widest = "1e131071"
        WowJson.mapper.readValue(widest, BigDecimal::class.java).precision().assert().isEqualTo(131_072)
        WowJson.mapper.writeValueAsString(BigDecimal(widest)).length.assert().isEqualTo(131_072)
        for (huge in listOf("1e131072", "1E+1000000", "12e2147483640", "1e2147483647")) {
            assertThrows<JacksonException> { WowJson.mapper.writeValueAsString(BigDecimal(huge)) }
            assertThrows<JacksonException> { WowJson.mapper.writeValueAsString(mapOf("a" to listOf(BigDecimal(huge)))) }
        }
        for (huge in listOf("1e200000", "1E+1000000", "12e2147483640", "1e2147483647")) {
            assertThrows<StreamConstraintsException> { WowJson.mapper.readValue(huge, BigDecimal::class.java) }
            assertThrows<StreamConstraintsException> { WowJson.mapper.readValue(huge, Number::class.java) }
            assertThrows<StreamConstraintsException> { WowJson.mapper.readValue("[$huge]", Any::class.java) }
        }
    }

    @Test
    fun `a request's exponent should give no more digits than its literal may have`() {
        request.forType(BigDecimal::class.java).readValue<BigDecimal>("1e999").precision().assert().isEqualTo(1_000)
        for (type in listOf(BigDecimal::class.java, Number::class.java, Any::class.java)) {
            assertThrows<StreamConstraintsException> { request.forType(type).readValue<Any>("1e1000") }
            assertThrows<StreamConstraintsException> { request.forType(type).readValue<Any>("1e10000") }
        }
    }

    @Test
    fun `the fingerprint of a state's decimals should be what it was`() {
        StateJson.shape(Held::class.java).assert().isEqualTo(
            "{anything:java.lang.Object,lines:java.util.List<java.math.BigDecimal>,maybe:java.math.BigDecimal," +
                "maybeMoney:java.math.BigDecimal,money:java.math.BigDecimal,number:java.lang.Number," +
                "price:java.math.BigDecimal,rates:java.util.Map<java.lang.String,java.math.BigDecimal>}",
        )
    }
}
