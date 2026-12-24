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

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.ListOffsetsOptions
import org.apache.kafka.clients.admin.ListOffsetsResult
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.common.IsolationLevel
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How far a topic's partitions reach, as a node asks of every topic it reads every few seconds
 * ([KafkaPartitionedSource.offsets] of several partitions): two requests a topic, whatever its partitions, none waiting
 * for a topic that does not answer (#10404).
 */
class KafkaTopicOffsetsTest {
    /** The requests made: what each partition was asked for. */
    private val requests = CopyOnWriteArrayList<Map<TopicPartition, OffsetSpec>>()

    /** The options passed to `listOffsets` (null when the 1-arg overload was called). */
    private val options = CopyOnWriteArrayList<ListOffsetsOptions?>()

    /** An [Admin] that answers each partition's offset with [answer], given whether its end is asked. */
    private fun admin(answer: (TopicPartition, Boolean) -> KafkaFuture<ListOffsetsResultInfo>): KafkaTopicAdmin =
        KafkaTopicAdmin(
            Proxy.newProxyInstance(Admin::class.java.classLoader, arrayOf(Admin::class.java)) { _, method, args ->
                check(method.name == "listOffsets") { "Unexpected Admin.${method.name} call." }
                @Suppress("UNCHECKED_CAST")
                val asked = args[0] as Map<TopicPartition, OffsetSpec>
                requests += asked
                options += if (args.size > 1) args[1] as ListOffsetsOptions else null
                ListOffsetsResult(asked.mapValues { answer(it.key, it.value is OffsetSpec.LatestSpec) })
            } as Admin,
            dispatcher = Dispatchers.IO,
        )

    private fun source(admin: KafkaTopicAdmin) =
        KafkaPartitionedSource({ error("No consumer is asked.") }, admin = admin)

    private fun at(offset: Long): KafkaFuture<ListOffsetsResultInfo> =
        KafkaFuture.completedFuture(ListOffsetsResultInfo(offset, -1, Optional.empty()))

    @Test
    fun `the offsets of a topic's partitions take one request for their starts, then one for their ends`(): Unit =
        runBlocking {
            val source = source(admin { partition, end -> at(partition.partition() * 10L + if (end) 5 else 0) })

            source.offsets(TOPIC, listOf(0, 1, 2)).assert()
                .isEqualTo((0..2).associateWith { PartitionOffsets.of(it * 10L, it * 10L + 5) })

            requests.map { asked -> asked.keys.map { it.partition() }.toSet() }.assert()
                .containsExactly(setOf(0, 1, 2), setOf(0, 1, 2))
            requests.map { asked -> asked.values.all { it is OffsetSpec.LatestSpec } }
                .assert().containsExactly(false, true)
            options.map { it?.isolationLevel() }.assert()
                .containsExactly(IsolationLevel.READ_COMMITTED, IsolationLevel.READ_COMMITTED)
            source.close()
            assertThrownBy<IllegalStateException> { runBlocking { source.offsets(TOPIC, listOf(0)) } }
        }

    @Test
    fun `single-partition offsets uses admin with read_committed and never holds up another topic (#10555)`(): Unit =
        runBlocking {
            val source = source(
                admin { partition, end ->
                    if (partition.topic() == TOPIC) KafkaFutureImpl() else at(if (end) 7 else 2)
                },
            )
            withTimeout(10.seconds) {
                val stuck = async(Dispatchers.Default) { source.offsets(TOPIC, 0) }
                source.offsets("wow.stock.item.state", 0).assert().isEqualTo(PartitionOffsets.of(2, 7))
                stuck.isActive.assert().isTrue()
                stuck.cancel()
                withTimeoutOrNull(100.milliseconds) { source.offsets(TOPIC, 0) }.assert().isNull()
            }
            options.all { it?.isolationLevel() == IsolationLevel.READ_COMMITTED }.assert().isTrue()
            source.close()
            assertThrownBy<IllegalStateException> { runBlocking { source.offsets(TOPIC, 0) } }
        }

    @Test
    fun `a topic that does not answer ends with its caller's timeout, and holds up no other's`(): Unit = runBlocking {
        val source = source(admin { partition, _ -> if (partition.topic() == TOPIC) KafkaFutureImpl() else at(3) })
        withTimeout(10.seconds) {
            val stuck = async(Dispatchers.Default) { source.offsets(TOPIC, listOf(0)) }
            source.offsets("wow.stock.item.state", listOf(0)).assert().isEqualTo(mapOf(0 to PartitionOffsets.of(3, 3)))
            stuck.isActive.assert().isTrue()
            stuck.cancel()
            withTimeoutOrNull(100.milliseconds) { source.offsets(TOPIC, listOf(0)) }.assert().isNull()
        }
        source.close()
    }

    @Test
    fun `a partition the broker refuses fails the topic's as the transport's failure`() {
        val refused = KafkaFutureImpl<ListOffsetsResultInfo>()
        refused.completeExceptionally(TopicAuthorizationException(setOf(TOPIC)))
        val source = source(admin { partition, _ -> if (partition.partition() == 0) at(0) else refused })
        assertThrownBy<TransportUnavailableException> { runBlocking { source.offsets(TOPIC, listOf(0, 1)) } }
        source.close()

        val unknown = KafkaFutureImpl<ListOffsetsResultInfo>()
        unknown.completeExceptionally(UnknownTopicOrPartitionException("metadata lagging"))
        val unknownSource = source(admin { _, _ -> unknown })
        assertThrownBy<TransportUnavailableException> { runBlocking { unknownSource.offsets(TOPIC, 0) } }
        unknownSource.close()
    }

    @Test
    fun `a topic's partitions are those its admin tells, none for a topic the broker does not know`(): Unit =
        runBlocking {
            val admin = mockk<KafkaTopicAdmin> {
                coEvery { partitions(any()) } answers { firstArg<Set<String>>().filter { it == TOPIC }.associateWith { 2 } }
            }
            val source = source(admin)
            source.partitions(TOPIC).assert().containsExactly(0, 1)
            source.partitions("wow.stock.item.state").assert().isEmpty()
            source.close()
            assertThrownBy<IllegalStateException> { runBlocking { source.partitions(TOPIC) } }
        }

    @Test
    fun `a source without an admin asks its consumer for one partition after the other`(): Unit = runBlocking {
        val consumer = MockConsumer<String, ByteArray>("earliest")
        val partitions = listOf(0, 1).map { TopicPartition(TOPIC, it) }
        consumer.updateBeginningOffsets(partitions.associateWith { 1L })
        consumer.updateEndOffsets(partitions.associateWith { 4L + it.partition() })
        val source = KafkaPartitionedSource({ consumer })
        source.offsets(TOPIC, listOf(0, 1)).assert()
            .isEqualTo(mapOf(0 to PartitionOffsets.of(1, 4), 1 to PartitionOffsets.of(1, 5)))
        source.close()
    }

    private companion object {
        const val TOPIC = "wow.sales.order.state"
    }
}
