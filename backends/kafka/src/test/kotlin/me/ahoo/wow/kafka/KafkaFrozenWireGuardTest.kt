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

package me.ahoo.wow.kafka

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.MockProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Golden fail-on-change guard for Kafka wire shapes (#8631):
 * - Header constants (`wow-format`, `wow-kind`, `wow-type`, `wow-partitions`) and `EnvelopeKind` wire names.
 * - Actual `ProducerRecord` key, partition, UTF-8 headers, and UTF-8 JSON value sent by [KafkaTopicProducer] for
 *   state-event (with non-null `access` values & `accessVersion`), command, and receipt envelopes.
 * - `Transport` JSON: the wait context and the trace.
 * - Round-trip through [sourceMessageOf] / [KafkaHeaders].
 *
 * Run with `-Dwow-test.snapshot.update=true` to intentionally rewrite the golden file after a deliberate format change.
 */
class KafkaFrozenWireGuardTest {
    @Test
    fun `Kafka producer records, headers, envelope kinds, and transport JSON should match the frozen golden wire`() {
        val mockProducer = MockProducer(true, null, StringSerializer(), ByteArraySerializer())
        val topicProducer = KafkaTopicProducer(mockProducer, dispatcher = Dispatchers.Unconfined)
        val ref = AggregateType("shop", "order").ref("t1", "ord-1")
        val wait = sampleWait()
        val stateRecord = sampleStateRecord(ref, wait)
        val stateMessage = EnvelopeCodec.placed(stateRecord, partitions = 8)
        val commandEnvelope = Envelope.of(
            kind = EnvelopeKind.COMMAND,
            id = "cmd-3",
            type = "shop.order.Cancel",
            payload = WowJson.mapper.readTree("""{"id":"cmd-3","type":"shop.order.Cancel"}"""),
            transport = Transport(wait = wait, trace = linkedMapOf("traceparent" to "00-cmd-01")),
        )
        val receiptEnvelope = Envelope.of(
            kind = EnvelopeKind.COMMAND_RECEIPT,
            id = "cmd-3",
            type = "shop.order.Cancel",
            payload = WowJson.mapper.readTree("""{"commandId":"cmd-3","outcome":"committed"}"""),
        )
        runBlocking {
            topicProducer.send("wow.shop.order", stateMessage)
            topicProducer.send("wow.shop.commands", EnvelopeCodec.placed(ref, commandEnvelope, 8))
            topicProducer.send("wow.shop.receipts", EnvelopeCodec.placed(ref, receiptEnvelope, 8))
        }

        val sent = mockProducer.history()
        sent.assert().hasSize(3)
        assertRoundTrip(sent[0], stateMessage.headers, stateMessage.value)

        val snapshot = linkedMapOf<String, Any?>(
            "header_names" to linkedMapOf(
                "format" to EnvelopeHeaders.FORMAT,
                "kind" to EnvelopeHeaders.KIND,
                "type" to EnvelopeHeaders.TYPE,
                "partitions" to EnvelopeHeaders.PARTITIONS,
            ),
            "envelope_format" to Envelope.FORMAT,
            "envelope_kinds" to EnvelopeKind.entries.associate { it.name to it.wire },
            "transport_json" to WowJson.mapper.readTree(TransportCodec.encode(stateRecord.transport!!)),
            "records" to sent.map(::describeRecord),
        )
        val rendered = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot) + "\n"
        assertGolden(rendered, GOLDEN_DIR.resolve("kafka-wire.json"))
    }

    /** #11093: an event a retired one precedes carries its stored position; the golden records above carry none. */
    @Test
    fun `a state event record carrying a stored position should round-trip with index after the body`() {
        val mockProducer = MockProducer(true, null, StringSerializer(), ByteArraySerializer())
        val topicProducer = KafkaTopicProducer(mockProducer, dispatcher = Dispatchers.Unconfined)
        val ref = AggregateType("shop", "order").ref("t1", "ord-1")
        val body = WowJson.mapper.readTree("""{"amount":19.50}""")
        val record = sampleStateRecord(ref, sampleWait())
            .copyWith(events = listOf(StateEventPayload("shop.order.Paid", 1, body, 1)))
        val message = EnvelopeCodec.placed(record, partitions = 8)

        runBlocking { topicProducer.send("wow.shop.order", message) }

        val sent = mockProducer.history().single()
        assertRoundTrip(sent, message.headers, message.value)
        val event = WowJson.mapper.readTree(sent.value())["payload"]["events"][0]
        event.properties().map { it.key }.assert().containsExactly("name", "revision", "body", "index")
        event["index"].intValue().assert().isEqualTo(1)
        val decoded = EnvelopeCodec.stateEventOf(sent.value())
        decoded.events.assert().isEqualTo(record.events)
        decoded.storedPositions().assert().isEqualTo(listOf(1))
    }

    private fun sampleWait(): WaitContext = WaitContext(
        waitId = "w-7",
        origin = Origin("shop-service", "shop-1"),
        remaining = listOf(Hop.handled("shop.projector", "shop")),
        deadline = 1_760_950_810_000L,
    )

    private fun sampleStateRecord(ref: me.ahoo.wow.api.aggregate.AggregateRef, wait: WaitContext): StateEventRecord =
        StateEventRecord(
            ref = ref,
            version = 2,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "shop.order.Pay",
            commitTime = 1_760_950_800_000L,
            events = listOf(
                StateEventPayload(
                    "shop.order.Paid",
                    1,
                    WowJson.mapper.readTree("""{"amount":19.50,"currency":"USD"}"""),
                ),
            ),
            state = PublishedState(
                2,
                "43bfa906ccc015f9",
                WowJson.mapper.readTree("""{"total":19.50,"paid":true}"""),
            ),
            scope = Scope("u-owner", "sp-1"),
            deleted = false,
            access = linkedMapOf("region" to "eu", "tags" to listOf("vip", "gold"), "empty" to null),
            causation = Causation("corr-1", "shop.cart/t1/c-1@1"),
            headers = linkedMapOf("app_id" to "checkout-web"),
            operator = Operator("u-op", "t1", actedElsewhere = true),
            transport = Transport(
                wait = wait,
                trace = linkedMapOf("traceparent" to "00-abc-def-01"),
            ),
            imported = false,
            accessVersion = 2,
            accessEpoch = 3,
            appendId = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07",
        )

    private fun assertRoundTrip(
        record: ProducerRecord<String, ByteArray>,
        expectedHeaders: Map<String, String>,
        expectedValue: ByteArray,
    ) {
        val consumed = sourceMessageOf(
            ConsumerRecord(
                record.topic(),
                record.partition() ?: 0,
                10L,
                0L,
                org.apache.kafka.common.record.TimestampType.CREATE_TIME,
                ConsumerRecord.NULL_SIZE,
                ConsumerRecord.NULL_SIZE,
                record.key(),
                record.value(),
                record.headers(),
                java.util.Optional.empty(),
            ),
        )
        consumed.headers.assert().isEqualTo(expectedHeaders)
        consumed.value.assert().isEqualTo(expectedValue)
    }

    private fun describeRecord(record: ProducerRecord<String, ByteArray>): Map<String, Any?> = linkedMapOf(
        "topic" to record.topic(),
        "partition" to record.partition(),
        "key" to record.key(),
        "headers" to KafkaHeaders.of(record.headers()).toSortedMap(),
        "value" to WowJson.mapper.readTree(record.value()),
    )

    private fun assertGolden(actual: String, file: Path) {
        if (UPDATE) {
            file.parent.createDirectories()
            file.writeText(actual)
            return
        }
        if (!file.exists()) {
            throw AssertionError("Missing golden file $file: run with -D$UPDATE_PROP=true to write it.")
        }
        actual.assert().describedAs("Frozen Kafka wire guard $file (rewrite with -D$UPDATE_PROP=true)")
            .isEqualTo(file.readText())
    }

    private companion object {
        const val UPDATE_PROP = "wow-test.snapshot.update"
        val UPDATE = System.getProperty(UPDATE_PROP).equals("true", ignoreCase = true)
        val GOLDEN_DIR: Path = Path.of("src/test/resources/frozen")
    }
}
