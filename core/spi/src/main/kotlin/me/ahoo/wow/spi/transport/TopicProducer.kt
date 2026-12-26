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

package me.ahoo.wow.spi.transport

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * A message to write to a topic: its [key], its [value] bytes, the [partition] it goes to and its [headers].
 *
 * Its sender names the partition of every message: no transport picks one from the key. Wow's come from the log's own
 * partitioner ([me.ahoo.wow.spi.log.Partitioner]) over the partitions of a context's log, not over the topic's, so an
 * aggregate's messages stay in one partition, in order, whatever partitions the topic gains.
 */
@WowSpi
class TopicMessage @InternalWowApi constructor(
    val key: String,
    val value: ByteArray,
    val partition: Int,
    val headers: Map<String, String> = emptyMap(),
) {
    init {
        require(partition >= 0) { "A partition is never negative: $partition." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is TopicMessage && key == other.key && value.contentEquals(other.value) &&
            partition == other.partition && headers == other.headers

    override fun hashCode(): Int = listOf(key, value.contentHashCode(), partition, headers).hashCode()

    override fun toString(): String =
        "TopicMessage(key=$key, partition=$partition, headers=$headers, ${value.size} bytes)"

    companion object {
        /** The message of [value] keyed [key], to [partition], with [headers]. */
        @JvmStatic
        @JvmOverloads
        fun of(
            key: String,
            value: ByteArray,
            partition: Int,
            headers: Map<String, String> = emptyMap(),
        ): TopicMessage = TopicMessage(key, value, partition, headers)
    }
}

/**
 * Writes messages to the topics of a broker: the port of the Kafka transport, which an in-memory
 * transport also implements so the runtime's semantics are tested without a broker.
 *
 * - **Acknowledged on return**: [send] suspends until the broker has acknowledged every message, durable as the
 *   broker is configured to make it (Kafka: `acks=all`); it throws when one is not. A caller moves its checkpoint only
 *   after [send] returns.
 * - **Order**: the messages of one key in one call reach their partition in the order given, and a later call's
 *   after an earlier call's. A message that fails (refused for good, or not acknowledged) stops its key's later
 *   messages of the call: none of them is written, and [send] throws. So a message waits until its key's previous
 *   one of the call was acknowledged: a call with several messages of one key, which only a saga's commands derived
 *   to one aggregate of another context make, takes one acknowledged step for each of them after the first; messages
 *   of distinct keys go at once. A retried call may write some messages again: delivery is at least once.
 * - **Partitions**: every message goes to the partition it names ([TopicMessage.partition]), whatever its key. One the
 *   topic lacks fails the send with a [TransportUnavailableException], that message never written: a topic may still
 *   gain the partition. The topic must exist (or the broker creates it).
 */
@WowSpi
interface TopicProducer {
    suspend fun send(topic: String, messages: List<TopicMessage>)

    /** Sends one [message] to [topic], as [send] does. */
    suspend fun send(topic: String, message: TopicMessage): Unit = send(topic, listOf(message))
}
