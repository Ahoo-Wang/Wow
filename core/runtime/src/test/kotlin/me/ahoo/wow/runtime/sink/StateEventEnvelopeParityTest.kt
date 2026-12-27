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

package me.ahoo.wow.runtime.sink

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.GOLDEN_DIR
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleStateEventRecord
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import kotlin.io.path.readText

/**
 * A state event has two writers: [StateEventEnvelopeEncoder], which the transport sink streams its messages with, and
 * [EnvelopeCodec.placed], which says what the message is (#10570). Whatever a record holds, both write the same bytes,
 * under the same key and headers, to the same partition, or both refuse it: a reader never sees which one wrote.
 */
class StateEventEnvelopeParityTest {
    private val encoder = StateEventEnvelopeEncoder(PARTITIONS)

    /** Holds what [by] writes of [record] to what the codec writes of it, and returns it. */
    private fun assertParity(
        label: String,
        record: StateEventRecord,
        by: StateEventEnvelopeEncoder = encoder,
        partitions: Int = PARTITIONS,
    ): TopicMessage {
        val expected = EnvelopeCodec.placed(record, partitions)
        val actual = by.placed(record)
        // The text first: it shows what differs, where the bytes only say that something does.
        actual.value.decodeToString().assert().describedAs(label).isEqualTo(expected.value.decodeToString())
        actual.value.contentEquals(expected.value).assert().describedAs("$label bytes").isTrue()
        actual.key.assert().describedAs("$label key").isEqualTo(expected.key)
        actual.partition.assert().describedAs("$label partition").isEqualTo(expected.partition)
        actual.headers.assert().describedAs("$label headers").isEqualTo(expected.headers)
        EnvelopeCodec.stateEventOf(actual.value).assert().describedAs("$label read back")
            .isEqualTo(EnvelopeCodec.stateEventOf(expected.value))
        return actual
    }

    private fun recordOf(
        type: AggregateType = ORDER,
        events: List<StateEventPayload> = listOf(StateEventPayload.ofText("shop.order.Placed", 1, "{}")),
        state: PublishedState? = null,
        scope: Scope = Scope.NONE,
        access: Map<String, Any?>? = null,
        accessEpoch: Int = 0,
        causation: Causation? = null,
        headers: Map<String, String> = emptyMap(),
        operator: Operator? = null,
        transport: Transport? = null,
        imported: Boolean = false,
    ): StateEventRecord = StateEventRecord(
        ref = type.ref("t-1", "o-1"),
        version = 3,
        commandId = "cmd-3",
        requestId = "req-3",
        commandType = "shop.order.PlaceOrder",
        commitTime = 1_767_225_600_000L,
        events = events,
        state = state,
        scope = scope,
        access = access,
        causation = causation,
        headers = headers,
        operator = operator,
        transport = transport,
        imported = imported,
        accessEpoch = accessEpoch,
    )

    @Test
    fun `the frozen state event should be written byte for byte by the encoder too`() {
        val message = assertParity("sample", sampleStateEventRecord(), StateEventEnvelopeEncoder(8), partitions = 8)
        val written = WowJson.mapper.readTree(message.value)

        // Today's sample is printed over many lines, its fields in their order: written compact, it is the message.
        val today = frozenStateEvent("runtime-wire.json")
        message.value.decodeToString().assert().isEqualTo(WowJson.mapper.writeValueAsString(today.get("value")))
        // A release's holds the fields it had, each as it was: a later minor may add some, and change none.
        listOf(today, frozenStateEvent("10.0.0/runtime-wire.json")).forEach { frozen ->
            assertHolds(frozen.get("value"), written, "value")
            message.key.assert().isEqualTo(frozen.get("key").stringValue())
            message.partition.assert().isEqualTo(frozen.get("partition").intValue())
            frozen.get("headers").properties().forEach { (name, value) ->
                message.headers[name].assert().describedAs(name).isEqualTo(value.stringValue())
            }
        }
    }

    private fun frozenStateEvent(file: String): JsonNode =
        WowJson.mapper.readTree(GOLDEN_DIR.resolve(file).readText()).get("state_event_with_access_message")

    /** Fails unless [written] has every field of [frozen], at every level, with its value. */
    private fun assertHolds(frozen: JsonNode, written: JsonNode?, path: String) {
        if (frozen.isObject && written != null && written.isObject) {
            frozen.properties().forEach { (name, value) -> assertHolds(value, written.get(name), "$path.$name") }
        } else {
            (written == frozen).assert().describedAs("$path is $written, frozen as $frozen").isTrue()
        }
    }

    @Test
    fun `a commit without events and one whose events were retired should keep the stored positions of the others`() {
        assertParity("no events", recordOf(events = emptyList()))
        fun event(index: Int?) = StateEventPayload.ofText("shop.order.Noted", 1, """{"note":"kept"}""", index)
        val sparse = assertParity("retired in between", recordOf(events = listOf(event(0), event(2), event(5))))
        EnvelopeCodec.stateEventOf(sparse.value).events.map { it.index }.assert().containsExactly(0, 2, 5)
        assertParity("implied, then explicit", recordOf(events = listOf(event(null), event(3))))
    }

    @Test
    fun `text of any script, and what JSON escapes, should be written alike from text and from a tree`() {
        TEXTS.forEach { (label, text) ->
            val json = WowJson.mapper.writeValueAsString(mapOf("value" to text, text to "as a name"))
            val tree = WowJson.mapper.readTree(json)
            listOf(
                "$label, from text" to recordOf(
                    events = listOf(StateEventPayload.ofText("shop.order.Noted", 1, json)),
                    state = PublishedState.ofText(3, "fingerprint", json),
                ),
                "$label, from trees" to recordOf(
                    events = listOf(StateEventPayload.of("shop.order.Noted", 1, tree)),
                    state = PublishedState.of(3, "fingerprint", tree),
                ),
                // Where the encoder writes the text itself: a value of each map, and its names.
                "$label, in the record's own members" to recordOf(
                    access = linkedMapOf("owner" to text, "labels" to listOf(text), text to true),
                    causation = Causation("correlation $text", "cause $text"),
                    headers = linkedMapOf("X-Note" to text, text to "as a name"),
                    operator = Operator("operator $text", "tenant $text"),
                    scope = Scope("owner $text", "space $text"),
                    transport = Transport(trace = linkedMapOf("baggage" to text)),
                ),
            ).forEach { (each, record) -> assertParity(each, record) }
        }
    }

    @Test
    fun `an identity whose names are escaped in the key should be written alike`() {
        val record = StateEventRecord(
            ref = ORDER.ref("tenant/50%", "订单 \"1\"/2"),
            version = 1,
            commandId = "cmd \"1\"",
            requestId = "req\n1",
            commandType = "shop.order.PlaceOrder",
            commitTime = 1L,
            events = emptyList(),
        )
        assertParity("escaped identity", record)
    }

    @Test
    fun `numbers should keep the same exact text from text and from a tree`() {
        NUMBERS.forEach { number ->
            val json = """{"value":$number,"list":[$number,{"nested":$number}]}"""
            val tree = WowJson.mapper.readTree(json)
            val fromText = assertParity(
                "$number, from text",
                recordOf(
                    events = listOf(StateEventPayload.ofText("shop.order.Priced", 1, json)),
                    state = PublishedState.ofText(3, "fingerprint", json),
                ),
            )
            // The codec's own text is written as it is, not read and written again.
            fromText.value.decodeToString().assert().describedAs(number).contains("\"body\":$json", "\"state\":$json")
            assertParity(
                "$number, from trees",
                recordOf(
                    events = listOf(StateEventPayload.of("shop.order.Priced", 1, tree)),
                    state = PublishedState.of(3, "fingerprint", tree),
                ),
            )
        }
    }

    @Test
    fun `text and trees may stand side by side in one record`() {
        val json = """{"total":12.30}"""
        val tree = WowJson.mapper.readTree(json)
        val events = listOf(
            StateEventPayload.ofText("shop.order.Placed", 1, json),
            StateEventPayload.of("shop.order.Noted", 2, tree),
        )
        assertParity("state from a tree", recordOf(events = events, state = PublishedState.of(3, "f", tree)))
        assertParity("state from text", recordOf(events = events, state = PublishedState.ofText(3, "f", json)))
        // A text whose tree was read meanwhile is written as the text still.
        val read = StateEventPayload.ofText("shop.order.Placed", 1, json).also { it.body }
        assertParity("text read as a tree", recordOf(events = listOf(read)))
    }

    @Test
    fun `each optional member should be written alike when it is there and when it is not`() {
        assertParity("nothing optional", recordOf())
        listOf(
            "no scope" to Scope.NONE,
            "owner only" to Scope("owner-1", null),
            "space only" to Scope(null, "space-1"),
            "owner and space" to Scope("owner-1", "space-1"),
        ).forEach { (label, scope) -> assertParity(label, recordOf(scope = scope)) }

        val access = linkedMapOf("owner" to "owner-1", "space" to null, "rank" to Long.MAX_VALUE, "vip" to false)
        listOf(0, 1, Int.MAX_VALUE).forEach { epoch ->
            assertParity("access of epoch $epoch", recordOf(access = access, accessEpoch = epoch))
        }
        assertParity("empty access", recordOf(access = emptyMap()))
        assertParity("empty and mixed lists", recordOf(access = mapOf("none" to emptyList<Any>(), "all" to MIXED)))
        assertParity("access of a later version", recordOf(access = access).copyWith(accessVersion = 7))

        val imported = assertParity("imported", recordOf(imported = true)).value.decodeToString()
        imported.assert().contains("\"imported\":true")
        val made = assertParity("not imported", recordOf(imported = false)).value.decodeToString()
        made.assert().doesNotContain("imported")
        assertParity("deleted", recordOf().copyWith(deleted = true))
    }

    @Test
    fun `a transport of a wait, a trace, both, neither, or none at all should be written alike`() {
        val trace = linkedMapOf("traceparent" to "00-abc-def-01", "tracestate" to "vendor=1")
        listOf(
            "wait only" to Transport(wait = WAIT),
            "a wait of no remaining hop" to Transport(wait = WAIT.copyWith(remaining = emptyList())),
            "trace only" to Transport(trace = trace),
            "wait and trace" to Transport(wait = WAIT, trace = trace),
            "empty" to Transport(),
            "none" to null,
        ).forEach { (label, transport) -> assertParity(label, recordOf(transport = transport)) }
    }

    @Test
    fun `one encoder should write each of many aggregate types under its own names`() {
        val types = listOf(
            ORDER,
            AggregateType("shop", "cart"),
            AggregateType("billing", "order"),
            AggregateType("shop.eu", "order"),
        )
        // Twice around and back: the first type is kept apart from the others, each made once and then found again.
        (types + types.asReversed() + types).forEachIndexed { at, type ->
            val message = assertParity("$type at $at", recordOf(type = type))
            EnvelopeCodec.stateEventOf(message.value).ref.type.assert().isEqualTo(type)
        }
        listOf(1, 4, 1024).forEach { partitions ->
            assertParity("$partitions partitions", recordOf(), StateEventEnvelopeEncoder(partitions), partitions)
        }
    }

    @Test
    fun `an access list with a value of another class should be refused by both, saying which`() {
        listOf<Any?>(7, 1.5, null, listOf("nested"), mapOf("nested" to 1)).forEach { element ->
            val record = recordOf(access = mapOf("labels" to listOf("vip", element)))
            val byCodec = assertThrows<IllegalArgumentException> { EnvelopeCodec.placed(record, PARTITIONS) }
            val byEncoder = assertThrows<IllegalArgumentException> { encoder.placed(record) }
            byEncoder.message.assert().describedAs("$element").isEqualTo(byCodec.message)
        }
        // A refused record leaves nothing behind in the buffers the next one is written with.
        assertParity("after a refusal", recordOf())
    }

    private companion object {
        const val PARTITIONS = 64
        val ORDER = AggregateType("shop", "order")
        val MIXED = listOf("vip", 42L, true)
        val WAIT = WaitContext(
            waitId = "w-1",
            origin = Origin("shop-service", "shop-1"),
            remaining = listOf(Hop.snapshot("shop")),
            deadline = 1_767_225_610_000L,
        )
        val TEXTS = linkedMapOf(
            "quote and backslash" to "a \"quoted\" \\ path/",
            "control characters" to "line\nfeed\r\ttab\b\u000c\u0000\u001f\u007f",
            "CJK" to "订单已支付 注文 주문",
            "emoji" to "\uD83D\uDE80 \uD83D\uDC69\u200D\uD83D\uDCBB",
            "separators and HTML" to "\u2028\u2029<a href='x'>&</a>",
            "accents" to "é ü ß",
        )
        val NUMBERS = listOf(
            "0", "-1", "9223372036854775807", "9223372036854775808", "12.30", "0.10", "1E-7", "1.0E20", "-1.5e-10",
            "123456789012345678901234567.123456789",
        )
    }
}
