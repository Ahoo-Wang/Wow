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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * A Wow envelope that decodes into a state event but not into a stream (its access attributes lack the built-in owner
 * and space, which an event stream requires) is a record that cannot be decoded: the tail hands it as an undecodable
 * entry, which parks its aggregate, rather than failing the partition's read for every subscription of the topic
 * (#7159).
 */
class TopicEnvelopeStreamTest : TopicSubscriptionsFixtures() {
    @Test
    fun `an envelope whose state event is no stream should be an undecodable entry, not a failed read`(): Unit =
        runBlocking {
            val partition = partitionOf("o-1")
            topics.publish(orderRecord("o-1", 1).copyWith(access = mapOf("tier" to "gold")))
            val entry = TopicEntries(ORDER_TOPIC, topics, PARTITIONS)
                .tail(partition, me.ahoo.wow.spi.transport.ReadPosition.First.of()).first()
            UndecodableMessage.isUndecodable(entry).assert().isTrue()
            entry.stream.ref.assert().isEqualTo(order("o-1"))
        }

    @Test
    fun `such an envelope should park its aggregate, and the partition's next records should be handled`(): Unit =
        runBlocking {
            start("node-1")
            val partition = partitionOf("o-1")
            val next = generateSequence(2) { it + 1 }.map { "o-$it" }.first { partitionOf(it) == partition }
            topics.publish(orderRecord("o-1", 1).copyWith(access = mapOf("tier" to "gold")), orderRecord(next, 1))
            eventually { handled.versionsOf(next) == listOf(1) }
            eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
            handled.versionsOf("o-1").assert().isEmpty()
        }

    @Test
    fun `an envelope with a negative event index should park its aggregate and let the next record proceed`(): Unit =
        runBlocking {
            start("node-1")
            val partition = partitionOf("o-1")
            val next = generateSequence(2) { it + 1 }.map { "o-$it" }.first { partitionOf(it) == partition }
            val message = EnvelopeCodec.placed(orderRecord("o-1", 1), PARTITIONS)
            val tree = WowJson.mapper.readTree(message.value) as ObjectNode
            (tree["payload"]["events"][0] as ObjectNode).put("index", -1)
            val invalid = TopicMessage.of(
                message.key,
                WowJson.mapper.writeValueAsBytes(tree),
                message.headers,
                message.partition,
            )
            topics.send(ORDER_TOPIC, listOf(invalid, EnvelopeCodec.placed(orderRecord(next, 1), PARTITIONS)))
            eventually { handled.versionsOf(next) == listOf(1) }
            eventually { ledger.parked(BOARD_ID, order("o-1")) != null }
            handled.versionsOf("o-1").assert().isEmpty()
            undecodable.assert().containsExactly(0L to true)
        }

    @Test
    fun `envelopes with a malformed or falling event index should park their aggregates, not the partition`(): Unit =
        runBlocking {
            start("node-1")
            val partition = partitionOf("o-1")
            val ids = (1..200).map { "o-$it" }.filter { partitionOf(it) == partition }
            // The `index` written into each of the two events of a record; null leaves an event without one.
            val indexes = listOf("-1" to null, "\"1\"" to null, "1.5" to null, "2" to "1", null to "0")
            val refused = ids.take(indexes.size)
            val next = ids[indexes.size]
            val messages = refused.zip(indexes) { id, (first, second) -> indexed(id, first, second) }
            topics.send(ORDER_TOPIC, messages + EnvelopeCodec.placed(orderRecord(next, 1), PARTITIONS))
            eventually { handled.versionsOf(next) == listOf(1) }
            eventually { refused.all { ledger.parked(BOARD_ID, order(it)) != null } }
            refused.forEach { handled.versionsOf(it).assert().isEmpty() }
            undecodable.toSet().assert().isEqualTo(indexes.indices.map { it.toLong() to true }.toSet())
        }

    /** The message of [id]'s commit of two events, each given the `index` of JSON [first] and [second]. */
    private fun indexed(id: String, first: String?, second: String?): TopicMessage {
        val record = orderRecord(id, 1)
        val message = EnvelopeCodec.placed(record.copyWith(events = record.events + record.events), PARTITIONS)
        val tree = WowJson.mapper.readTree(message.value)
        listOf(first, second).forEachIndexed { at, index ->
            if (index != null) {
                (tree["payload"]["events"][at] as ObjectNode).set("index", WowJson.mapper.readTree(index))
            }
        }
        return TopicMessage.of(
            message.key,
            WowJson.mapper.writeValueAsBytes(tree),
            message.headers,
            message.partition,
        )
    }
}
