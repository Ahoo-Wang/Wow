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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicProducer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The aggregate another context publishes, and its topic. */
val ORDER = AggregateType("sales", "order")
const val ORDER_TOPIC = "wow.sales.order.state"

fun order(id: String): AggregateRef = ORDER.ref("t", id)

/**
 * The record of [id]'s commit at [version], committed at `1000 × version`, with the state `{"total": version}`
 * unless [withState] is false (decision D140).
 */
fun orderRecord(id: String, version: Int, withState: Boolean = true): StateEventRecord = StateEventRecord(
    ref = order(id),
    version = version,
    commandId = "c-$id-$version",
    requestId = "r-$id-$version",
    commandType = "sales.order.Place",
    commitTime = 1_000L * version,
    events = listOf(StateEventPayload("sales.order.Placed", 1, WowJson.mapper.readTree("""{"n":$version}"""))),
    state = if (withState) PublishedState(version, "fp", WowJson.mapper.readTree("""{"total":$version}""")) else null,
    appendId = "append-$id-$version",
)

/**
 * A state event as a 9.x service writes it to its state topic `wow.sales.order.state`, the name of the sales
 * context's published stream: its event stream (the shape the 9.x event store keeps) with the state after it, keyed by
 * the bare aggregate id, without headers.
 */
const val NINE_X_STATE_EVENT: String =
    """{"id":"0VY3Gwb94OmV00H","contextName":"sales","aggregateName":"order","header":{"command_operator":"user-1",""" +
        """"trace_id":"0VY3Gwaw4OmV00F","upstream_id":"0VY3Gwaw4OmV00F","upstream_name":"place"},""" +
        """"aggregateId":"o-1","tenantId":"t","ownerId":"","spaceId":"","commandId":"0VY3Gwaw4OmV00F",""" +
        """"requestId":"0VY3Gwaw4OmV00F","version":1,"body":[{"id":"0VY3Gwb94OmV00I","name":"order_placed",""" +
        """"revision":"0.0.1","bodyType":"com.example.sales.api.OrderPlaced","body":{"total":1}}],""" +
        """"createTime":1792004186903,"firstOperator":"user-1","firstEventTime":1792004186903,""" +
        """"state":{"id":"o-1","total":1},"deleted":false}"""

/**
 * Publishes [records] to [topic] as the transport sink does ([me.ahoo.wow.runtime.sink.TopicSink]): each keyed by its
 * aggregate, in the partition its log gives it, and naming the log's count in `wow-partitions`. The log's count is the
 * topic's partitions.
 */
suspend fun <T> T.publish(vararg records: StateEventRecord, topic: String = ORDER_TOPIC)
    where T : TopicProducer, T : PartitionedSource {
    val partitions = partitions(topic).size
    send(topic, records.map { EnvelopeCodec.placed(it, partitions) })
}

/**
 * Fault-injecting and gap-recording spy over [topics]: every gap check runs natively in [InMemoryTopics] (which
 * defaults to [me.ahoo.wow.spi.transport.OffsetGapPolicy.FAIL]), and any [OffsetGapException] thrown is recorded in
 * [gaps] before being rethrown.
 */
class TopicFaultSource(private val topics: InMemoryTopics) : PartitionedSource by topics {
    /** The offsets the reads that met a gap were to start from. */
    val gaps = CopyOnWriteArrayList<Long>()

    /** While set, every read fails, as with a broker that is away. */
    @Volatile
    var down = false

    /** What asking how far partitions reach comes to, when set. */
    @Volatile
    var undescribed: (suspend () -> Nothing)? = null

    /** How often it was asked how far partitions reach. */
    val asked = AtomicInteger()

    override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
        asked.incrementAndGet()
        undescribed?.invoke()
        return topics.offsets(topic, partitions)
    }

    /** Whether one partition's offsets are told all the same, as Kafka's source asks another client for them. */
    @Volatile
    var oneDescribed = false

    override suspend fun offsets(topic: String, partition: Int): PartitionOffsets =
        if (oneDescribed) topics.offsets(topic, partition) else offsets(topic, listOf(partition)).getValue(partition)

    override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> = flow {
        check(!down) { "The broker is away." }
        try {
            emitAll(topics.read(topic, partition, from, until))
        } catch (gap: OffsetGapException) {
            gaps += gap.offset
            throw gap
        }
    }
}
