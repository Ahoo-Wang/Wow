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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test

class StateEventEnvelopeEncoderTest {
    private val orderType = AggregateType("shop", "order")
    private val cartType = AggregateType("shop", "cart")
    private val partitions = 64
    private val encoder = StateEventEnvelopeEncoder(partitions)

    private fun assertParity(record: StateEventRecord) {
        val expected = EnvelopeCodec.placed(record, partitions)
        val actual = encoder.placed(record)
        actual.key.assert().isEqualTo(expected.key)
        actual.partition.assert().isEqualTo(expected.partition)
        actual.headers.assert().isEqualTo(expected.headers)
        actual.value.decodeToString().assert().isEqualTo(expected.value.decodeToString())
        EnvelopeCodec.stateEventOf(actual.value).assert().isEqualTo(EnvelopeCodec.stateEventOf(expected.value))
    }

    @Test
    fun `streaming encoder should match EnvelopeCodec byte-for-byte for text-backed records`() {
        val record = StateEventRecord.of(
            ref = orderType.ref("t-1", "o-1"),
            version = 3,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.order.PlaceOrder",
            commitTime = 1_700_000_000_000L,
            events = listOf(
                StateEventPayload.ofText("shop.order.OrderPlaced", 2, """{"amount":12.50,"note":"你好 🚀"}"""),
                StateEventPayload.ofText("shop.order.ItemAdded", 1, """{"sku":"A-1","qty":2}"""),
            ),
            state = PublishedState.ofText(3, "0123456789abcdef", """{"total":12.50,"status":"OPEN"}"""),
            scope = Scope(ownerId = "owner-1", spaceId = "space-1"),
            deleted = false,
            access = linkedMapOf(
                "owner" to "owner-1",
                "space" to "space-1",
                "flag" to true,
                "rank" to 7L,
                "absent" to null,
                "tags" to listOf("vip", 42L, false),
                "other" to 9,
            ),
            causation = Causation("corr-1", "cause-1"),
            headers = linkedMapOf("x-app" to "web", "x-locale" to "zh-CN"),
            operator = Operator.of("op-1", "t-1", actedElsewhere = true),
            transport = Transport(
                wait = WaitContext(
                    waitId = "w-1",
                    origin = Origin.of("shop", "node-1"),
                    remaining = listOf(Hop(Stage.HANDLED, "billing", "invoice")),
                    deadline = 1_700_000_010_000L,
                ),
                trace = linkedMapOf("traceparent" to "00-abc-def-01"),
            ),
            imported = true,
            accessVersion = 3,
        )
        assertParity(record)
    }

    @Test
    fun `streaming encoder should match EnvelopeCodec for tree-backed, null-optional, and empty-transport records`() {
        val bodyTree = WowJson.mapper.readTree("""{"masked":null,"price":9.90}""")
        val stateTree = WowJson.mapper.readTree("""{"items":["a","b"],"total":9.90}""")
        val withTrees = StateEventRecord.of(
            ref = orderType.ref("t-1", "o-2"),
            version = 1,
            commandId = "cmd-2",
            requestId = "req-2",
            commandType = "shop.order.Create",
            commitTime = 1_700_000_000_100L,
            events = listOf(StateEventPayload.of("shop.order.Created", 1, bodyTree)),
            state = PublishedState.of(1, "fedcba9876543210", stateTree),
            scope = Scope.NONE,
            deleted = true,
            access = null,
            causation = null,
            headers = emptyMap(),
            operator = null,
            transport = Transport(),
            imported = false,
            accessVersion = null,
        )
        assertParity(withTrees)

        val withoutStateOrTransport = StateEventRecord.of(
            ref = cartType.ref("t-2", "c-1"),
            version = 2,
            commandId = "cmd-3",
            requestId = "req-3",
            commandType = "shop.cart.Clear",
            commitTime = 1_700_000_000_200L,
            events = emptyList(),
            state = null,
            transport = null,
        )
        assertParity(withoutStateOrTransport)
        // Second call hits cached extraMeta/primaryMeta paths cleanly.
        assertParity(withoutStateOrTransport)
    }

    @Test
    fun `streaming encoder should match EnvelopeCodec for events carrying their stored positions`() {
        val body = """{"amount":12.50}"""
        val tree = WowJson.mapper.readTree(body)
        fun text(index: Int?) = StateEventPayload.ofText("shop.order.OrderPlaced", 1, body, index)
        fun trees(index: Int?) = StateEventPayload.of("shop.order.OrderPlaced", 1, tree, index)
        listOf(
            listOf(text(1)),
            listOf(trees(1)),
            listOf(text(null), text(2)),
            listOf(trees(1), text(3)),
            // An explicit position equal to its place is written as given.
            listOf(text(0)),
            listOf(trees(0)),
        ).forEach { events ->
            val record = StateEventRecord.of(
                ref = orderType.ref("t-1", "o-1"),
                version = 1,
                commandId = "cmd-1",
                requestId = "req-1",
                commandType = "shop.order.PlaceOrder",
                commitTime = 1L,
                events = events,
            )
            assertParity(record)
            val written = WowJson.mapper.readTree(encoder.placed(record).value)["payload"]["events"]
            events.indices.map { written[it]["index"]?.intValue() }.assert().isEqualTo(events.map { it.index })
        }
    }

    @Test
    fun `topic sink should send empty, single, and multi-record batches with exact envelope parity`(): Unit =
        runBlocking {
            val sent = mutableListOf<List<TopicMessage>>()
            val producer = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>) {
                    sent += messages
                }
            }
            val sink = TopicSink(producer, "shop.order.state", partitions)

            sink.write(emptyList())
            sent.assert().isEmpty()

            val first = StateEventRecord.of(
                ref = orderType.ref("t", "o-1"),
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.Create",
                commitTime = 100L,
                events = listOf(StateEventPayload.ofText("shop.order.Created", 1, """{"id":"o-1"}""")),
                state = PublishedState.ofText(1, "0123456789abcdef", """{"id":"o-1"}"""),
            )
            val second = StateEventRecord.of(
                ref = orderType.ref("t", "o-2"),
                version = 1,
                commandId = "c-2",
                requestId = "r-2",
                commandType = "shop.order.Create",
                commitTime = 200L,
                events = listOf(StateEventPayload.ofText("shop.order.Created", 1, """{"id":"o-2"}""")),
                state = PublishedState.ofText(1, "0123456789abcdef", """{"id":"o-2"}"""),
            )

            sink.write(listOf(first))
            sink.write(listOf(first, second))

            sent.size.assert().isEqualTo(2)
            sent[0].single().value.decodeToString().assert()
                .isEqualTo(EnvelopeCodec.placed(first, partitions).value.decodeToString())
            sent[1].map { it.value.decodeToString() }.assert().containsExactly(
                EnvelopeCodec.placed(first, partitions).value.decodeToString(),
                EnvelopeCodec.placed(second, partitions).value.decodeToString(),
            )
        }
}
