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
package me.ahoo.wow.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.backend.compareCodePoints
import me.ahoo.wow.query.backend.compareScalars
import me.ahoo.wow.query.backend.orderOf
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.backend.sortElement
import me.ahoo.wow.query.backend.sortOrderOf
import me.ahoo.wow.query.backend.valueKey
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigInteger
import java.time.Instant
import java.util.Arrays

class ValueOrderTest {
    private val nodes = JsonNodeFactory.instance

    private fun node(text: String): JsonNode = WowJson.mapper.readTree(text)

    @Test
    fun `values of different kinds order by kind, then each kind by value`() {
        orderOf(null, node("1"), null).assert().isNegative()
        orderOf(node("null"), node("1"), null).assert().isNegative()
        orderOf(node("1"), node("\"a\""), null).assert().isNegative()
        orderOf(node("1.5"), node("2"), null).assert().isNegative()
        orderOf(node("\"b\""), node("\"a\""), null).assert().isPositive()
        orderOf(node("true"), node("false"), null).assert().isPositive()
        orderOf(node("[1]"), node("[2]"), null).assert().isNegative()
        // BSON type order (#9038): null < number < string < object < array < boolean.
        orderOf(node("\"z\""), node("{\"a\":1}"), null).assert().isNegative()
        orderOf(node("{\"k\":1}"), node("[1]"), null).assert().isNegative()
        orderOf(node("[1]"), node("true"), null).assert().isNegative()
        orderOf(node("{\"k\":1}"), node("true"), null).assert().isNegative()
        orderOf(null, node("null"), null).assert().isZero()
        orderOf(node("null"), null, null).assert().isZero()
        // Fallback kind (e.g. binary node) sorts past booleans and compares by JSON text.
        orderOf(node("true"), nodes.binaryNode(byteArrayOf(1)), null).assert().isNegative()
        orderOf(nodes.binaryNode(byteArrayOf(1)), nodes.binaryNode(byteArrayOf(2)), null).assert().isNegative()
        compareScalars(node("false"), node("true")).assert().isEqualTo(-1)
        compareScalars(node("\"a\""), node("1")).assert().isNull()
    }

    @Test
    fun `objects compare by key code points then value, and arrays element by element or by sort extremum`() {
        // Object comparison in declaration order (BSON embedded document semantics).
        orderOf(node("{\"a\":1}"), node("{\"b\":0}"), null).assert().isNegative()
        orderOf(node("{\"k\":2}"), node("{\"k\":10}"), null).assert().isNegative()
        orderOf(node("{\"a\":1}"), node("{\"a\":1,\"b\":0}"), null).assert().isNegative()
        orderOf(node("{\"a\":1,\"b\":0}"), node("{\"a\":1}"), null).assert().isPositive()
        orderOf(node("{\"a\":1}"), node("{\"a\":1}"), null).assert().isZero()

        // Nested array comparison: element by element, then shorter first.
        orderOf(node("[1,2]"), node("[1,10]"), null).assert().isNegative()
        orderOf(node("[1]"), node("[1,0]"), null).assert().isNegative()
        orderOf(node("[1,0]"), node("[1]"), null).assert().isPositive()
        orderOf(node("[1]"), node("[1]"), null).assert().isZero()

        // Top-level directed sortOrderOf / sortElement: least element ascending, greatest descending (#9038).
        node("[]").sortElement(ascending = true, temporal = null).assert().isNull()
        (null as JsonNode?).sortElement(ascending = true, temporal = null).assert().isNull()
        node("[2,10]").sortElement(ascending = true, temporal = null).assert().isEqualTo(node("2"))
        node("[2,10]").sortElement(ascending = false, temporal = null).assert().isEqualTo(node("10"))
        node("[10,2]").sortElement(ascending = true, temporal = null).assert().isEqualTo(node("2"))
        node("[10,2]").sortElement(ascending = false, temporal = null).assert().isEqualTo(node("10"))
        // [2, 10] comes BEFORE 5 in BOTH ascending (min=2 < 5) and descending (max=10 > 5).
        sortOrderOf(node("[2,10]"), node("5"), ascending = true, temporal = null).assert().isNegative()
        sortOrderOf(node("[2,10]"), node("5"), ascending = false, temporal = null).assert().isNegative()
        // [true, {"k":1}] puts {"k":1} (object) ascending and true (boolean) descending.
        val mixedArray = node("[true,{\"k\":1}]")
        val objM = node("{\"m\":1}")
        sortOrderOf(mixedArray, objM, ascending = true, temporal = null).assert().isNegative()
        sortOrderOf(mixedArray, objM, ascending = false, temporal = null).assert().isNegative()
        // Object before boolean ascending, boolean before object descending.
        sortOrderOf(node("{\"k\":1}"), node("true"), ascending = true, temporal = null).assert().isNegative()
        sortOrderOf(node("{\"k\":1}"), node("true"), ascending = false, temporal = null).assert().isPositive()
    }

    @Test
    fun `numbers order by their exact value, past a long and past a double`() {
        val maxLong = nodes.numberNode(Long.MAX_VALUE)
        val pastLong = nodes.numberNode(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE))
        orderOf(maxLong, pastLong, null).assert().isNegative()
        orderOf(pastLong, maxLong, null).assert().isPositive()
        orderOf(node("1.00000000000000000001"), node("1"), null).assert().isPositive()
        orderOf(nodes.numberNode(1), nodes.numberNode(1L), null).assert().isZero()
    }

    @Test
    fun `values equal by value share a key, whatever their JSON width`() {
        listOf(nodes.numberNode(1), nodes.numberNode(1L), node("1.0"), nodes.numberNode(BigInteger.ONE))
            .map { it.valueKey(null) }.distinct().assert().hasSize(1)
        nodes.numberNode(10).valueKey(null).assert().isEqualTo(node("10.00").valueKey(null))
        nodes.numberNode(1).valueKey(null).assert().isNotEqualTo(nodes.numberNode(2).valueKey(null))
        nodes.stringNode("1").valueKey(null).assert().isNotEqualTo(nodes.numberNode(1).valueKey(null))
        (null as JsonNode?).valueKey(null).assert().isNull()
    }

    @Test
    fun `a date field's value compares by its instant in every ISO-8601 form, and anything else as it is`() {
        val instant = Instant.parse("2026-01-01T00:00:00Z")
        listOf("2026-01-01T00:00:00Z", "2026-01-01T01:00:00+01:00", "2025-12-31T23:00:00-01:00", "2026-01-01T00:00:00")
            .forEach { parseInstant(it).assert().isEqualTo(instant) }
        // In lower case too, and to the minute, as admission reads them.
        listOf("2026-01-01t00:00:00z", "2026-01-01t01:00:00+01:00", "2026-01-01t00:00:00", "2026-01-01T00:00Z")
            .forEach { parseInstant(it).assert().describedAs(it).isEqualTo(instant) }
        parseInstant("2026-01-01").assert().isEqualTo(instant)
        // A leap second is the last second of its minute.
        listOf("2016-12-31T23:59:60Z", "2016-12-31t23:59:60z")
            .forEach { parseInstant(it).assert().isEqualTo(Instant.parse("2016-12-31T23:59:59Z")) }
        listOf("soon", "sooz", "").forEach { parseInstant(it).assert().describedAs(it).isNull() }
        val midnight = node("\"2026-01-01T00:00:00Z\"").valueKey(Temporal.Date)
        node("\"2026-01-01\"").valueKey(Temporal.Date).assert().isEqualTo(midnight)
        // A number or a text that is no date is itself, as are a missing value and null.
        node("1").valueKey(Temporal.Date).assert().isEqualTo(node("1.0").valueKey(null))
        node("\"soon\"").valueKey(Temporal.Date).assert().isEqualTo(node("\"soon\""))
        orderOf(null, node("\"2026-01-01\""), Temporal.Date).assert().isNegative()
        orderOf(node("\"2026-01-01\""), null, Temporal.Date).assert().isPositive()
        (null as JsonNode?).valueKey(Temporal.Date).assert().isNull()
    }

    @Test
    fun `a day its month does not have is no date, and stays the text it is`() {
        val leapDay = Instant.parse("2024-02-29T00:00:00Z")
        listOf("2024-02-29T00:00:00Z", "2024-02-29t00:00:00z", "2024-02-29T00:00:00", "2024-02-29")
            .forEach { parseInstant(it).assert().describedAs(it).isEqualTo(leapDay) }
        listOf(
            "2026-02-30T00:00:00Z",
            "2026-02-30T01:00:00+01:00",
            "2026-02-30T00:00:00",
            "2026-02-30t00:00:00",
            "2026-02-30",
            "2026-02-30T24:00:00Z",
        ).forEach { text ->
            parseInstant(text).assert().describedAs(text).isNull()
            val stored = nodes.stringNode(text)
            stored.valueKey(Temporal.Date).assert().describedAs(text).isEqualTo(stored)
            // After every date, the month's last day and a later one among them.
            listOf("2026-02-28T00:00:00Z", "2027-01-01").forEach { date ->
                orderOf(stored, nodes.stringNode(date), Temporal.Date).assert().describedAs("$text, $date").isPositive()
            }
        }
    }

    /**
     * Every pair of strings made of the code units where UTF-16 and code point order part (the edges of the surrogates
     * and of U+E000 to U+FFFF, a pair above U+FFFF, and ASCII), one to three of them, compares as their code points do
     * (#6772): by sign against the order of their [String.codePoints], and a string equals only itself.
     */
    @Test
    fun `text compares by code point, wherever a surrogate meets U+E000 to U+FFFF`() {
        val units = listOf("a", "\uD7FF", "\uE000", "\uFF21", "\uFFFF", "\uD800\uDC00", "\uD83D\uDE00", "\uDBFF\uDFFF")
        val texts = units + units.flatMap { first -> units.map { first + it } } +
            units.flatMap { first -> units.flatMap { second -> units.map { first + second + it } } }
        fun byCodePoint(left: String, right: String): Int {
            val lefts = left.codePoints().toArray()
            val rights = right.codePoints().toArray()
            return Arrays.compare(lefts, rights)
        }
        texts.forEach { left ->
            texts.forEach { right ->
                Integer.signum(compareCodePoints(left, right)).assert().describedAs("[$left] against [$right]")
                    .isEqualTo(Integer.signum(byCodePoint(left, right)))
            }
        }
        compareCodePoints("\uFF21", "\uD83D\uDE00").assert().isNegative()
        ("\uFF21" < "\uD83D\uDE00").assert().isFalse()
        compareScalars(node("\"\\uFF21\""), node("\"\\uD83D\\uDE00\""))!!.assert().isNegative()
    }
}
