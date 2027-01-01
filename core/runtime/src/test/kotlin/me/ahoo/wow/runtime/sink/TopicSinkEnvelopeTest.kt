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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.GOLDEN_DIR
import me.ahoo.wow.runtime.command.FrozenWireShapesGuardTest.Companion.sampleStateEventRecord
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import kotlin.io.path.readText

/**
 * What [TopicSink.write] hands the producer is what [EnvelopeCodec.placed] says a state event's message is, field for
 * field and byte for byte (#10570), and the frozen samples are what it writes.
 */
class TopicSinkEnvelopeTest {
    private class CapturingProducer : TopicProducer {
        val topics = mutableListOf<String>()
        val batches = mutableListOf<List<TopicMessage>>()

        override suspend fun send(topic: String, messages: List<TopicMessage>) {
            topics += topic
            batches += messages
        }
    }

    private fun batchesOf(partitions: Int, vararg writes: List<StateEventRecord>): List<List<TopicMessage>> {
        val producer = CapturingProducer()
        val sink = TopicSink(producer, TOPIC, partitions)
        runBlocking { writes.forEach { sink.write(it) } }
        producer.topics.assert().allMatch { it == TOPIC }
        return producer.batches
    }

    private fun sent(record: StateEventRecord, partitions: Int = PARTITIONS): TopicMessage =
        batchesOf(partitions, listOf(record)).single().single()

    private fun assertPlaced(message: TopicMessage, record: StateEventRecord) {
        val expected = EnvelopeCodec.placed(record, PARTITIONS)
        message.key.assert().isEqualTo(expected.key)
        message.partition.assert().isEqualTo(expected.partition)
        message.headers.assert().isEqualTo(expected.headers)
        message.value.decodeToString().assert().isEqualTo(expected.value.decodeToString())
    }

    private fun recordOf(
        id: String = "o-1",
        events: List<StateEventPayload> = listOf(StateEventPayload.ofText("shop.order.Placed", 1, "{}")),
        state: PublishedState? = null,
        access: Map<String, Any?>? = null,
    ): StateEventRecord = StateEventRecord(
        ref = ORDER.ref("t-1", id),
        version = 3,
        commandId = "cmd-3",
        requestId = "req-3",
        commandType = "shop.order.PlaceOrder",
        commitTime = 1_767_225_600_000L,
        events = events,
        state = state,
        access = access,
        appendId = "append-3",
    )

    @Test
    fun `the frozen state event should be what the sink sends`() {
        val message = sent(sampleStateEventRecord(), partitions = 8)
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
    fun `a number should keep the text its event and state were stored with`() {
        NUMBERS.forEach { number ->
            val json = """{"value":$number,"list":[$number,{"nested":$number}]}"""
            val message = sent(
                recordOf(
                    events = listOf(StateEventPayload.ofText("shop.order.Priced", 1, json)),
                    state = PublishedState.ofText(3, "fingerprint", json),
                ),
            )
            message.value.decodeToString().assert().describedAs(number)
                .contains("\"body\":$json", "\"state\":$json")
        }
    }

    @Test
    fun `events should keep their stored positions when others of the commit were retired`() {
        fun event(index: Int?) = StateEventPayload.ofText("shop.order.Noted", 1, """{"note":"kept"}""", index)
        listOf(listOf(0, 2, 5), listOf(null, 3), listOf(null)).forEach { positions ->
            val message = sent(recordOf(events = positions.map { event(it) }))
            val written = WowJson.mapper.readTree(message.value)["payload"]["events"]
            positions.indices.map { written[it]["index"]?.intValue() }.assert().isEqualTo(positions)
        }

        val sparse = sent(recordOf(events = listOf(event(0), event(2), event(5))))
        EnvelopeCodec.stateEventOf(sparse.value).events.map { it.index }.assert().containsExactly(0, 2, 5)
    }

    @Test
    fun `an access list with a value of another class should be refused before anything is sent`() {
        listOf<Any?>(7, 1.5, null, listOf("nested"), mapOf("nested" to 1)).forEach { element ->
            val producer = CapturingProducer()
            val sink = TopicSink(producer, TOPIC, PARTITIONS)
            val refused = recordOf(id = "o-2", access = mapOf("labels" to listOf("vip", element)))

            assertThrows<IllegalArgumentException>("$element") {
                runBlocking { sink.write(listOf(recordOf(), refused)) }
            }
            producer.batches.assert().describedAs("$element").isEmpty()
        }
    }

    @Test
    fun `an empty batch should send nothing, and any other one message per record in order`() {
        val first = recordOf(
            id = "o-1",
            state = PublishedState.ofText(3, "0123456789abcdef", """{"id":"o-1"}"""),
            access = linkedMapOf("owner" to "owner-1", "rank" to 7L, "labels" to listOf("vip", 42L, true)),
        )
        val tree = WowJson.mapper.readTree("""{"masked":null,"price":9.90}""")
        val second = recordOf(
            id = "o-2",
            events = listOf(StateEventPayload.of("shop.order.Created", 1, tree)),
            state = PublishedState.of(3, "fedcba9876543210", tree),
        )

        batchesOf(PARTITIONS, emptyList()).assert().isEmpty()

        val batches = batchesOf(PARTITIONS, listOf(first), listOf(first, second, first))
        batches.map { it.size }.assert().containsExactly(1, 3)
        assertPlaced(batches[0].single(), first)
        listOf(first, second, first).forEachIndexed { at, record -> assertPlaced(batches[1][at], record) }
    }

    private companion object {
        const val TOPIC = "shop.order.state"
        const val PARTITIONS = 64
        val ORDER = AggregateType("shop", "order")
        val NUMBERS = listOf(
            "0", "-1", "9223372036854775807", "9223372036854775808", "12.30", "0.10", "1E-7", "1.0E20", "-1.5e-10",
            "123456789012345678901234567.123456789",
        )
    }
}
