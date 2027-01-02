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

package me.ahoo.wow.spi.state

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.DatabindException
import tools.jackson.databind.exc.MismatchedInputException
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A state event's payloads and state made from the codec's text are written as that text: byte for byte the envelope
 * written from their trees, but for the forms a `Double` or a `Float` takes, and read back as the same trees.
 */
class StateEventJsonTest {
    /** The numbers a typed event or state holds, as the codec writes them from their classes. */
    data class Numbers(
        val double: Double = 1.0E20,
        val small: Double = 1.0E-7,
        val plain: Double = 2.5,
        val whole: Double = 3.0,
        val float: Float = 1.5f,
        val negativeZero: Double = -0.0,
        val max: Double = Double.MAX_VALUE,
        val decimal: BigDecimal = BigDecimal("2.50"),
        val precise: BigDecimal = BigDecimal("1234567890.12345678901234567890"),
        val exponent: BigDecimal = BigDecimal("1E+3"),
        val tiny: BigDecimal = BigDecimal("-0.000001"),
        val large: BigInteger = BigInteger("123456789012345678901234567890"),
        val long: Long = Long.MAX_VALUE,
        val beyondDouble: Long = 9_007_199_254_740_993,
    )

    /** Text that must be escaped, and text that need not be. */
    data class Texts(
        val control: String = "\u0000\u0001\u001f\t\n\r\b\u000c",
        val quotes: String = "\"\\/",
        val nonAscii: String = "é ü 中文 😀",
        val separators: String = "  ",
        val markup: String = "<a href='x'>&amp;</a>",
    )

    private val type = AggregateType("shop", "order")

    private fun record(payload: StateEventPayload, state: PublishedState?) = StateEventRecord(
        type.ref("t", "o-1"),
        1,
        "c-1",
        "r-1",
        "shop.order.Place",
        1L,
        listOf(payload),
        state,
        appendId = "append-1",
    )

    /** The envelope's bytes of [text] as the payload and the state: made from the text, and made from its trees. */
    private fun bytes(text: String): Pair<String, String> {
        val tree = WowJson.mapper.readTree(text)
        val raw = record(StateEventPayload.ofText("shop.order.Placed", 1, text), PublishedState.ofText(1, "f", text))
        val trees = record(StateEventPayload("shop.order.Placed", 1, tree), PublishedState(1, "f", tree))
        return String(EnvelopeCodec.placed(raw, 1).value) to String(EnvelopeCodec.placed(trees, 1).value)
    }

    private fun deep(levels: Int): Any = (1..levels).fold<Int, Any>(mapOf("leaf" to listOf(1, "a", null))) { inner, _ ->
        mapOf("n" to inner)
    }

    @Test
    fun `the codec's text should be written byte for byte as its tree, every JSON form a backend keeps exactly`() {
        val corpus = listOf(
            WowJson.mapper.readTree(ExactJson.NUMBERS),
            Texts(),
            deep(DEEP),
            emptyMap<String, Any>(),
            mapOf("emptyObject" to emptyMap<String, Any>(), "emptyArray" to emptyList<Any>(), "nothing" to null),
            mapOf("decimals" to listOf(BigDecimal("2.50"), BigDecimal("0.00"), BigDecimal("1E+3"), BigDecimal.TEN)),
        )
        corpus.forEach { value ->
            val text = StateJson.mapper.writeValueAsString(value)
            val (raw, trees) = bytes(text)
            raw.assert().describedAs(text).isEqualTo(trees)
        }
    }

    @Test
    fun `a double's or a float's form should be the codec's, the same value as the tree's`() {
        val text = StateJson.mapper.writeValueAsString(Numbers())
        val (raw, trees) = bytes(text)
        // The codec writes a double as Java writes it; the tree, read as BigDecimal, writes its exponent with a sign
        // and has no negative zero. Every other number is written alike.
        raw.assert().isEqualTo(
            trees.replace("1.0E+20", "1.0E20")
                .replace("1.7976931348623157E+308", "1.7976931348623157E308")
                .replace("\"negativeZero\":0.0", "\"negativeZero\":-0.0"),
        )
        // Read back, both are the same record, every number exactly the same value and scale.
        val fromRaw = EnvelopeCodec.stateEventOf(raw.toByteArray())
        val fromTrees = EnvelopeCodec.stateEventOf(trees.toByteArray())
        fromRaw.assert().isEqualTo(fromTrees)
        ExactJson.of(fromRaw.events.single().body.toString())
            .assert().isEqualTo(ExactJson.of(fromTrees.events.single().body.toString()))
        ExactJson.of(fromRaw.state!!.state.toString()).assert().isEqualTo(ExactJson.of(text))
    }

    @Test
    fun `made from text, the tree should be parsed on its first read and once, and made from a tree be that tree`() {
        val payload = StateEventPayload.ofText("shop.order.Placed", 1, ExactJson.NUMBERS)
        val state = PublishedState.ofText(1, "f", ExactJson.NUMBERS)
        payload.bodyText.assert().isEqualTo(ExactJson.NUMBERS)
        state.stateText.assert().isEqualTo(ExactJson.NUMBERS)
        payload.body.assert().isSameAs(payload.body)
        state.state.assert().isSameAs(state.state)
        ExactJson.of(payload.body.toString()).assert().isEqualTo(ExactJson.of(ExactJson.NUMBERS))
        val tree = WowJson.mapper.readTree(ExactJson.NUMBERS)
        StateEventPayload.of("shop.order.Placed", 1, tree).also {
            it.body.assert().isSameAs(tree)
            it.bodyText.assert().isNull()
        }
        PublishedState.of(1, "f", tree).also {
            it.state.assert().isSameAs(tree)
            it.stateText.assert().isNull()
        }
        // Equal by their trees, whichever they were made from.
        payload.assert().isEqualTo(StateEventPayload.of("shop.order.Placed", 1, tree))
        state.assert().isEqualTo(PublishedState.of(1, "f", tree))
    }

    @Test
    fun `a record made from text should become the same tree and value as one made from trees`() {
        val text = StateJson.mapper.writeValueAsString(Numbers())
        val tree = WowJson.mapper.readTree(text)
        val raw = record(StateEventPayload.ofText("shop.order.Placed", 1, text), PublishedState.ofText(1, "f", text))
        val trees = record(StateEventPayload("shop.order.Placed", 1, tree), PublishedState(1, "f", tree))
        // A token buffer gets the trees, never the text as an opaque raw value: the payload and the state are objects.
        val asTree = WowJson.mapper.valueToTree<tools.jackson.databind.JsonNode>(raw)
        asTree.assert().isEqualTo(WowJson.mapper.valueToTree<tools.jackson.databind.JsonNode>(trees))
        asTree.get("events").get(0).get("body").isObject.assert().isTrue()
        asTree.get("state").get("state").isObject.assert().isTrue()
        WowJson.mapper.convertValue(raw, Map::class.java)
            .assert().isEqualTo(WowJson.mapper.convertValue(trees, Map::class.java))
        WowJson.mapper.convertValue(raw.events.single(), StateEventPayload::class.java)
            .assert().isEqualTo(trees.events.single())
    }

    @Test
    fun `a state keeps its sensitivity fingerprint in memory without altering the state-event wire format`() {
        val wire = """{"version":3,"schemaFingerprint":"f","state":{"n":1}}"""
        val state = PublishedState.of(3, "f", WowJson.mapper.readTree("""{"n":1}"""), "s")
        state.sensitivityFingerprint.assert().isEqualTo("s")
        WowJson.mapper.writeValueAsString(state).assert().isEqualTo(wire)
        WowJson.mapper.writeValueAsString(PublishedState.ofText(3, "f", """{"n":1}""", "s")).assert().isEqualTo(wire)
        WowJson.mapper.readValue(wire, PublishedState::class.java).sensitivityFingerprint.assert().isNull()
        assertThrownBy<IllegalArgumentException> {
            PublishedState.of(3, "f", WowJson.mapper.createObjectNode(), " ")
        }
    }

    @Test
    fun `read, an event and a state should be made from trees and refuse what they cannot hold`() {
        val event = WowJson.mapper.readValue(
            """{"name":"shop.order.Placed","revision":2,"body":{"amount":2.50},"unknown":1}""",
            StateEventPayload::class.java,
        )
        event.bodyText.assert().isNull()
        event.revision.assert().isEqualTo(2)
        WowJson.mapper.writeValueAsString(event)
            .assert().isEqualTo("""{"name":"shop.order.Placed","revision":2,"body":{"amount":2.50}}""")
        val written = """{"version":3,"schemaFingerprint":"f","state":{}}"""
        val state = WowJson.mapper.readValue(written, PublishedState::class.java)
        state.stateText.assert().isNull()
        WowJson.mapper.writeValueAsString(state).assert().isEqualTo(written)
        assertThrownBy<DatabindException> {
            WowJson.mapper.readValue("""{"name":"shop.order.Placed","revision":1}""", StateEventPayload::class.java)
        }
        // An event's data named `payload`, as a pre-release publisher wrote it, is no body: refused, naming it.
        assertThrownBy<DatabindException> {
            WowJson.mapper.readValue(
                """{"name":"shop.order.Placed","revision":1,"payload":{"amount":1}}""",
                StateEventPayload::class.java,
            )
        }.message().contains("body")
        assertThrownBy<DatabindException> {
            WowJson.mapper.readValue(
                """{"version":1,"schemaFingerprint":"f","state":null}""",
                PublishedState::class.java,
            )
        }
        assertThrownBy<DatabindException> { WowJson.mapper.readValue("[]", PublishedState::class.java) }
    }

    @Test
    fun `an event's stored position should be written after its body, and left out when it has none`() {
        val body = """{"amount":2.50}"""
        val tree = WowJson.mapper.readTree(body)
        val unmoved = """{"name":"shop.order.Placed","revision":1,"body":{"amount":2.50}}"""
        val moved = """{"name":"shop.order.Placed","revision":1,"body":{"amount":2.50},"index":3}"""
        WowJson.mapper.writeValueAsString(StateEventPayload("shop.order.Placed", 1, tree))
            .assert().isEqualTo(unmoved)
        WowJson.mapper.writeValueAsString(StateEventPayload("shop.order.Placed", 1, tree, 3))
            .assert().isEqualTo(moved)
        WowJson.mapper.writeValueAsString(StateEventPayload.ofText("shop.order.Placed", 1, body, 3))
            .assert().isEqualTo(moved)
        WowJson.mapper.readValue(moved, StateEventPayload::class.java)
            .assert().isEqualTo(StateEventPayload("shop.order.Placed", 1, tree, 3))
    }

    @Test
    fun `read, a stored position should be an integer from 0, absent or null for none`() {
        fun read(index: String) = WowJson.mapper.readValue(
            """{"name":"shop.order.Placed","revision":1,"body":{},"index":$index}""",
            StateEventPayload::class.java,
        )
        read("null").index.assert().isNull()
        listOf(0, 3, Int.MAX_VALUE).forEach { read("$it").index.assert().isEqualTo(it) }
        listOf("-1", "\"1\"", "1.5", "1.0", "true", "999999999999", "{}", "[]").forEach { index ->
            assertThrownBy<MismatchedInputException> { read(index) }.message().contains("index")
        }
    }

    @Test
    fun `read, an event and a state should refuse coerced numbers and strings without quoting values`() {
        val canary = "secret-canary"
        assertThrownBy<MismatchedInputException> { WowJson.mapper.readValue("123", StateEventPayload::class.java) }
        listOf("1.9", "1.0", "1e2", "\"2-$canary\"", "true", "999999999999", "{}", "[]").forEach { badInt ->
            assertThrownBy<MismatchedInputException> {
                WowJson.mapper.readValue(
                    """{"name":"shop.order.Placed","revision":$badInt,"body":{}}""",
                    StateEventPayload::class.java,
                )
            }.message().contains("revision").doesNotContain(canary)
            assertThrownBy<MismatchedInputException> {
                WowJson.mapper.readValue(
                    """{"version":$badInt,"schemaFingerprint":"f","state":{}}""",
                    PublishedState::class.java,
                )
            }.message().contains("version").doesNotContain(canary)
        }
        listOf("123", "1.5", "true", "{}", "[]").forEach { badText ->
            assertThrownBy<MismatchedInputException> {
                WowJson.mapper.readValue(
                    """{"name":$badText,"revision":1,"body":{}}""",
                    StateEventPayload::class.java,
                )
            }.message().contains("name")
            assertThrownBy<MismatchedInputException> {
                WowJson.mapper.readValue(
                    """{"version":1,"schemaFingerprint":$badText,"state":{}}""",
                    PublishedState::class.java,
                )
            }.message().contains("schemaFingerprint")
        }
        listOf("\"{}\"", "\"$canary\"", "[]", "[1]", "123", "1.5", "true", "false").forEach { nonObject ->
            assertThrownBy<MismatchedInputException> {
                WowJson.mapper.readValue(
                    """{"version":1,"schemaFingerprint":"f","state":$nonObject}""",
                    PublishedState::class.java,
                )
            }.message().contains("state").doesNotContain(canary)
        }
    }

    @Test
    fun `non-object event bodies such as enum strings round-trip through the envelope codec while null is refused`() {
        listOf("\"PAID\"", "[1,2]", "7", "true", "false").forEach { bodyText ->
            val expected = WowJson.mapper.readTree(bodyText)
            val fromText = record(StateEventPayload.ofText("shop.order.Paid", 1, bodyText), null)
            val fromTree = record(StateEventPayload("shop.order.Paid", 1, expected), null)
            val placed = EnvelopeCodec.placed(fromText, 1).value
            String(placed).assert().describedAs(bodyText)
                .isEqualTo(String(EnvelopeCodec.encode(EnvelopeCodec.stateEvent(fromTree))))
            EnvelopeCodec.stateEventOf(placed).events.single().body.assert().isEqualTo(expected)
        }
        assertThrownBy<MismatchedInputException> {
            WowJson.mapper.readValue(
                """{"name":"shop.order.Paid","revision":1,"body":null}""",
                StateEventPayload::class.java,
            )
        }.message().contains("body")
    }

    @Test
    fun `a token buffer should keep an event's stored position`() {
        val payload = StateEventPayload.ofText("shop.order.Placed", 1, """{"amount":1}""", 2)
        WowJson.mapper.valueToTree<tools.jackson.databind.JsonNode>(payload).get("index").intValue()
            .assert().isEqualTo(2)
        WowJson.mapper.convertValue(payload, StateEventPayload::class.java).assert().isEqualTo(payload)
    }

    private companion object {
        const val DEEP = 64
    }
}
