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

package me.ahoo.wow.test.server

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.annotation.Revision
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

@Name("ParcelDispatched")
@Revision(3)
private data class RenamedParcelEvent(val carrier: String, val fee: BigDecimal)

private data object ParcelDelivered

private data class PeerParcelState(val status: String, val fee: BigDecimal)

class PublishStateEventTest {
    private val parcelType = AggregateType("shipping", "parcel")
    private val parcelRef = parcelType.ref(Caller.DEFAULT_TENANT, "parcel-42")

    @Test
    fun `publishStateEvent with StateEventRecord should write envelope headers and place in log partition`() {
        val topics = InMemoryTopics(4)
        val record = StateEventRecord.of(
            ref = parcelRef,
            version = 2,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "shipping.parcel.DispatchParcel",
            commitTime = 1_700_000_000_000L,
            events = listOf(
                StateEventPayload.of("shipping.parcel.ParcelDispatched", 1, WowJson.mapper.createObjectNode())
            ),
            state = PublishedState.of(2, "fp-1", WowJson.mapper.readTree("""{"status":"SHIPPED"}""")),
        )

        topics.publishStateEvent(record)

        val topic = "wow.shipping.parcel.state"
        val expectedPartition = Partitioner.partitionOf(parcelRef, 4)
        val stored =
            runBlocking { topics.read(topic, expectedPartition, ReadPosition.First.of()).first() as SourceMessage }
        stored.key.assert().isEqualTo(parcelRef.toString())
        stored.headers[EnvelopeHeaders.FORMAT].assert().isEqualTo(Envelope.FORMAT.toString())
        stored.headers[EnvelopeHeaders.KIND].assert().isEqualTo(EnvelopeKind.STATE_EVENT.wire)
        stored.headers[EnvelopeHeaders.TYPE].assert().isEqualTo("shipping.parcel")
        stored.headers[EnvelopeHeaders.PARTITIONS].assert().isEqualTo("4")
        EnvelopeCodec.stateEventOf(stored.value).assert().isEqualTo(record)
        topics.messages(topic).size.assert().isEqualTo(1)
    }

    @Test
    fun `publishStateEvent should honor topicPrefix, custom topic, and explicit partitions smaller than topic`() {
        val topics = InMemoryTopics(8)
        topics.create("dev.custom.parcel.state", 8)
        val record = StateEventRecord.of(
            ref = parcelRef,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shipping.parcel.ShipParcel",
            commitTime = 1_700_000_000_000L,
            events = listOf(
                StateEventPayload.of("shipping.parcel.ParcelDelivered", 1, WowJson.mapper.createObjectNode())
            ),
        )

        topics.publishStateEvent(record, topicPrefix = "dev.")
        topics.messages("dev.wow.shipping.parcel.state").single().headers[EnvelopeHeaders.PARTITIONS]
            .assert().isEqualTo("8")

        topics.publishStateEvent(record, topic = "custom.parcel.state", topicPrefix = "dev.", partitions = 2)
        val expectedPartition = Partitioner.partitionOf(parcelRef, 2)
        val stored = runBlocking {
            topics.read("dev.custom.parcel.state", expectedPartition, ReadPosition.First.of()).first() as SourceMessage
        }
        stored.headers[EnvelopeHeaders.PARTITIONS].assert().isEqualTo("2")
        EnvelopeCodec.stateEventOf(stored.value).assert().isEqualTo(record)
    }

    @Test
    fun `publishStateEvent should reject blank topic, non-power-of-two partitions, or partitions exceeding topic`() {
        val record = StateEventRecord.of(
            ref = parcelRef,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shipping.parcel.ShipParcel",
            commitTime = 1_700_000_000_000L,
            events = emptyList(),
        )

        assertThrows<IllegalArgumentException> {
            InMemoryTopics(1).publishStateEvent(record, topic = "  ")
        }
        assertThrows<IllegalArgumentException> {
            InMemoryTopics(3).publishStateEvent(record)
        }
        assertThrows<IllegalArgumentException> {
            InMemoryTopics(4).publishStateEvent(record, partitions = 3)
        }
        assertThrows<IllegalArgumentException> {
            InMemoryTopics(2).publishStateEvent(record, partitions = 4)
        }.message.assert().contains("fewer than the 4")
    }

    @Test
    fun `typed publishStateEvent should encode domain events, annotations, lifecycle, PublishedEvent and state`() {
        val topics = InMemoryTopics(4)
        val scope = Scope(ownerId = "alice", spaceId = "warehouse-1")
        val causation = Causation("corr-1", "cause-1")
        val operator = Operator.of("alice", Caller.DEFAULT_TENANT)

        topics.publishStateEvent(
            ref = parcelRef,
            events = listOf(
                RenamedParcelEvent("fast-post", BigDecimal("12.50")),
                ParcelDelivered,
                AggregateDeleted(),
                PublishedEvent.of("shipping.parcel.LegacyNotified", 2, """{"channel":"sms"}"""),
                StateEventPayload.of("shipping.parcel.RawEvent", 1, WowJson.mapper.readTree("""{"ok":true}""")),
            ),
            state = PeerParcelState("DELIVERED", BigDecimal("12.50")),
            version = 5,
            commandType = "shipping.parcel.DeliverParcel",
            commandId = "cmd-5",
            requestId = "req-5",
            commitTime = 1_700_000_005_000L,
            scope = scope,
            deleted = true,
            causation = causation,
            headers = mapOf("x-origin" to "peer"),
            operator = operator,
            schemaFingerprint = "fp-parcel",
        )

        val stored = topics.messages("wow.shipping.parcel.state").single()
        stored.headers[EnvelopeHeaders.PARTITIONS].assert().isEqualTo("4")
        val decoded = EnvelopeCodec.stateEventOf(stored.value)
        decoded.ref.assert().isEqualTo(parcelRef)
        decoded.version.assert().isEqualTo(5)
        decoded.commandType.assert().isEqualTo("shipping.parcel.DeliverParcel")
        decoded.commandId.assert().isEqualTo("cmd-5")
        decoded.requestId.assert().isEqualTo("req-5")
        decoded.commitTime.assert().isEqualTo(1_700_000_005_000L)
        decoded.scope.assert().isEqualTo(scope)
        decoded.deleted.assert().isTrue()
        decoded.causation.assert().isEqualTo(causation)
        decoded.headers.assert().isEqualTo(mapOf("x-origin" to "peer"))
        decoded.operator.assert().isEqualTo(operator)

        decoded.events.map { it.name to it.revision }.assert().containsExactly(
            "shipping.parcel.ParcelDispatched" to 3,
            "shipping.parcel.ParcelDelivered" to 1,
            Lifecycle.AGGREGATE_DELETED to 1,
            "shipping.parcel.LegacyNotified" to 2,
            "shipping.parcel.RawEvent" to 1,
        )
        decoded.events[0].body["carrier"].asString().assert().isEqualTo("fast-post")
        decoded.events[0].body["fee"].decimalValue().assert().isEqualTo(BigDecimal("12.50"))
        decoded.events[1].body.isObject.assert().isTrue()
        decoded.events[3].body["channel"].asString().assert().isEqualTo("sms")
        decoded.events[4].body["ok"].asBoolean().assert().isTrue()

        val state = decoded.state!!
        state.version.assert().isEqualTo(5)
        state.schemaFingerprint.assert().isEqualTo("fp-parcel")
        state.state["status"].asString().assert().isEqualTo("DELIVERED")
        state.state["fee"].decimalValue().assert().isEqualTo(BigDecimal("12.50"))
    }

    @Test
    fun `single-event publishStateEvent should handle data object, null state, JsonNode state, and PublishedState`() {
        val topics = InMemoryTopics(1)

        topics.publishStateEvent(parcelRef, ParcelDelivered, version = 1)
        topics.publishStateEvent(
            ref = parcelRef,
            event = ParcelDelivered,
            state = WowJson.mapper.readTree("""{"status":"DONE"}"""),
            version = 2,
        )
        topics.publishStateEvent(
            ref = parcelRef,
            event = ParcelDelivered,
            state = PublishedState.of(3, "custom-fp", WowJson.mapper.readTree("""{"status":"ARCHIVED"}""")),
            version = 3,
        )
        topics.publishStateEvent(ref = parcelRef, events = emptyList(), version = 4)

        val records = topics.messages("wow.shipping.parcel.state").map { EnvelopeCodec.stateEventOf(it.value) }
        records.size.assert().isEqualTo(4)
        records[0].state.assert().isNull()
        records[0].commandType.assert().isEqualTo("shipping.parcel.Command")
        records[0].commandId.assert().isEqualTo("command-1")
        records[0].requestId.assert().isEqualTo("request-1")
        records[1].state!!.state["status"].asString().assert().isEqualTo("DONE")
        records[1].state!!.schemaFingerprint.assert().isEqualTo("test")
        records[2].state!!.schemaFingerprint.assert().isEqualTo("custom-fp")
        records[2].state!!.state["status"].asString().assert().isEqualTo("ARCHIVED")
        records[3].events.assert().isEmpty()
    }

    @Test
    fun `publishStateEvent should refuse a collection passed as an event`() {
        val topics = InMemoryTopics(1)
        assertThrows<IllegalArgumentException> {
            topics.publishStateEvent(ref = parcelRef, event = listOf(ParcelDelivered))
        }.message.assert().contains("events: List<Any>")
        assertThrows<IllegalArgumentException> {
            topics.publishStateEvent(ref = parcelRef, events = listOf(listOf(ParcelDelivered)))
        }.message.assert().contains("events: List<Any>")
    }
}
