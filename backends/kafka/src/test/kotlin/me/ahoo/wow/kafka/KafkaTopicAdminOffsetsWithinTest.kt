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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * How far a topic's partitions reach, as far as they tell it in time ([KafkaTopicAdmin.offsetsWithin]): one that has no
 * leader, or that the broker refuses, is left out and hides none of the others (#10558).
 */
class KafkaTopicAdminOffsetsWithinTest {
    /** One `listOffsets` request: the [partitions] asked, in order, whether for their [ends], and its [options]. */
    private class Request(val partitions: List<Int>, val ends: Boolean, val options: ListOffsetsOptions)

    private val requests = CopyOnWriteArrayList<Request>()

    /** The partitions of each request made, by whether it asked for their ends. */
    private val asked: List<Pair<Boolean, List<Int>>> get() = requests.map { it.ends to it.partitions }

    /** A [KafkaTopicAdmin] whose broker answers for a partition with [answer], given whether its end is asked. */
    private fun admin(answer: (Int, Boolean) -> KafkaFuture<ListOffsetsResultInfo>): KafkaTopicAdmin {
        val client = mockk<Admin> {
            every { listOffsets(any(), any()) } answers {
                val specs = firstArg<Map<TopicPartition, OffsetSpec>>()
                val ends = specs.values.all { it is OffsetSpec.LatestSpec }
                requests += Request(specs.keys.map { it.partition() }, ends, secondArg())
                ListOffsetsResult(specs.mapValues { answer(it.key.partition(), ends) })
            }
        }
        return KafkaTopicAdmin(client, dispatcher = Dispatchers.IO)
    }

    /** The offset of [partition] the broker tells at once: it starts at ten times its number, and holds five. */
    private fun told(partition: Int, end: Boolean): KafkaFuture<ListOffsetsResultInfo> = KafkaFuture.completedFuture(
        ListOffsetsResultInfo(partition * 10L + if (end) 5 else 0, -1, Optional.empty()),
    )

    private fun held(partition: Int) = PartitionOffsets.of(partition * 10L, partition * 10L + 5)

    private fun failed(cause: Throwable): KafkaFuture<ListOffsetsResultInfo> =
        KafkaFutureImpl<ListOffsetsResultInfo>().apply { completeExceptionally(cause) }

    /** What a partition without a leader answers: nothing, ever. */
    private fun silent(): KafkaFuture<ListOffsetsResultInfo> = KafkaFutureImpl()

    @Test
    fun `partitions that all answer take one request for their starts, then one for their ends`(): Unit = runBlocking {
        val answer = admin(::told).offsetsWithin(TOPIC, listOf(0, 1, 2), 1.minutes)

        answer.offsets.assert().isEqualTo((0..2).associateWith(::held))
        answer.failure.assert().isNull()
        asked.assert().containsExactly(false to listOf(0, 1, 2), true to listOf(0, 1, 2))
        requests.forEach { it.options.isolationLevel().assert().isEqualTo(IsolationLevel.READ_COMMITTED) }
        // The client gives up on a request when its caller does: the starts have half of the time.
        val bounds = requests.map { it.options.timeoutMs().toLong() }
        bounds[0].assert().isBetween(1L, 30.seconds.inWholeMilliseconds)
        bounds[1].assert().isBetween(30.seconds.inWholeMilliseconds, 1.minutes.inWholeMilliseconds)
    }

    @Test
    fun `a partition without a leader is left out alone, those asked before and after it read`(): Unit = runBlocking {
        val admin = admin { partition, end -> if (partition == 1) silent() else told(partition, end) }

        val (answer, took) = measureTimedValue { admin.offsetsWithin(TOPIC, listOf(0, 1, 2), SHORT) }

        answer.offsets.assert().isEqualTo(listOf(0, 2).associateWith(::held))
        // It did not answer: no failure of its own.
        answer.failure.assert().isNull()
        asked.assert().containsExactly(false to listOf(0, 1, 2), true to listOf(0, 2))
        took.assert().isLessThan(PATIENCE)
    }

    @Test
    fun `a partition that loses its leader between its start and its end is left out alone`(): Unit = runBlocking {
        val admin = admin { partition, end -> if (partition == 0 && end) silent() else told(partition, end) }

        val answer = admin.offsetsWithin(TOPIC, listOf(0, 1), SHORT)

        answer.offsets.assert().isEqualTo(mapOf(1 to held(1)))
        answer.failure.assert().isNull()
        asked.assert().containsExactly(false to listOf(0, 1), true to listOf(0, 1))
    }

    @Test
    fun `a partition the broker does not know is left out with its failure, and not asked for its end`(): Unit =
        runBlocking {
            val unknown = UnknownTopicOrPartitionException("metadata lagging")
            val admin = admin { partition, end -> if (partition == 0) failed(unknown) else told(partition, end) }

            val answer = admin.offsetsWithin(TOPIC, listOf(0, 1), 1.minutes)

            answer.offsets.assert().isEqualTo(mapOf(1 to held(1)))
            answer.failure.assert().isInstanceOf(TransportUnavailableException::class.java).hasCause(unknown)
            asked.assert().containsExactly(false to listOf(0, 1), true to listOf(1))
        }

    @Test
    fun `a partition refused only for its end is left out, the first failure told`(): Unit = runBlocking {
        val refused = TopicAuthorizationException(setOf(TOPIC))
        val admin = admin { partition, end ->
            when {
                !end || partition == 2 -> told(partition, end)
                partition == 0 -> failed(refused)
                else -> failed(TimeoutException("Partition 1 took too long."))
            }
        }

        val answer = admin.offsetsWithin(TOPIC, listOf(0, 1, 2), 1.minutes)

        answer.offsets.assert().isEqualTo(mapOf(2 to held(2)))
        answer.failure.assert().isInstanceOf(TransportUnavailableException::class.java).hasCause(refused)
    }

    @Test
    fun `partitions that all fail, or none of which answers, are not asked for their ends`(): Unit = runBlocking {
        val refused = admin { _, _ -> failed(TopicAuthorizationException(setOf(TOPIC))) }
            .offsetsWithin(TOPIC, listOf(0, 1), 1.minutes)
        refused.offsets.assert().isEmpty()
        refused.failure.assert().isInstanceOf(TransportUnavailableException::class.java)

        val unanswered = admin { _, _ -> silent() }.offsetsWithin(TOPIC, listOf(0, 1), SHORT)
        unanswered.offsets.assert().isEmpty()
        unanswered.failure.assert().isNull()

        asked.assert().containsExactly(false to listOf(0, 1), false to listOf(0, 1))
    }

    @Test
    fun `no partitions ask the broker nothing`(): Unit = runBlocking {
        val admin = admin(::told)
        admin.offsetsWithin(TOPIC, emptyList(), 1.minutes).offsets.assert().isEmpty()
        admin.offsets(TOPIC, emptyList()).assert().isEmpty()
        requests.assert().isEmpty()
    }

    @Test
    fun `an error of the JVM ends the call, also after a partition's failure`() {
        val admin = admin { partition, _ ->
            failed(if (partition == 0) UnknownTopicOrPartitionException("away") else NoClassDefFoundError("Broken"))
        }
        assertThrownBy<NoClassDefFoundError> {
            runBlocking { admin.offsetsWithin(TOPIC, listOf(0, 1), 1.minutes) }
        }
    }

    @Test
    fun `a call that waits for a partition ends with its caller`(): Unit = runBlocking {
        val admin = admin { _, _ -> silent() }
        val (answer, took) = measureTimedValue {
            withTimeoutOrNull(100.milliseconds) { admin.offsetsWithin(TOPIC, listOf(0), 5.minutes) }
        }
        answer.assert().isNull()
        took.assert().isLessThan(PATIENCE)
    }

    @Test
    fun `a source with an admin asks it, and refuses once closed`(): Unit = runBlocking {
        val admin = admin { partition, end -> if (partition == 1) silent() else told(partition, end) }
        val source = KafkaPartitionedSource({ error("No consumer is asked.") }, admin = admin)

        source.offsetsWithin(TOPIC, listOf(0, 1), SHORT).offsets.assert().isEqualTo(mapOf(0 to held(0)))
        val made = requests.size
        source.offsetsWithin(TOPIC, emptyList(), SHORT).offsets.assert().isEmpty()
        requests.size.assert().isEqualTo(made)

        source.close()
        assertThrownBy<IllegalStateException> { runBlocking { source.offsetsWithin(TOPIC, listOf(0), SHORT) } }
    }

    /** The fallback consumer of three partitions, each start of which is looked up through [onStart]. */
    private fun consumer(onStart: (Int) -> Unit) = object : MockConsumer<String, ByteArray>("earliest") {
        override fun beginningOffsets(partitions: Collection<TopicPartition>): Map<TopicPartition, Long> {
            onStart(partitions.single().partition())
            return super.beginningOffsets(partitions)
        }
    }.apply {
        val partitions = (0..2).map { TopicPartition(TOPIC, it) }
        updateBeginningOffsets(partitions.associateWith { it.partition() * 10L })
        updateEndOffsets(partitions.associateWith { it.partition() * 10L + 5 })
    }

    @Test
    fun `a source without an admin leaves out a partition its consumer fails for`(): Unit = runBlocking {
        val timedOut = TimeoutException("Partition 1 has no leader.")
        val source = KafkaPartitionedSource({ consumer { if (it == 1) throw timedOut } })

        val answer = source.offsetsWithin(TOPIC, listOf(0, 1, 2), 1.minutes)

        answer.offsets.assert().isEqualTo(listOf(0, 2).associateWith(::held))
        answer.failure.assert().isInstanceOf(TransportUnavailableException::class.java)
        source.close()
    }

    @Test
    fun `a source without an admin leaves a partition that does not answer its share of the time alone`(): Unit =
        runBlocking {
            val source = KafkaPartitionedSource(
                { consumer { if (it == 1) Thread.sleep(5.minutes.inWholeMilliseconds) } },
            )

            val (answer, took) = measureTimedValue { source.offsetsWithin(TOPIC, listOf(0, 1, 2), 3.seconds) }

            answer.offsets.assert().isEqualTo(listOf(0, 2).associateWith(::held))
            answer.failure.assert().isNull()
            took.assert().isLessThan(PATIENCE)
            source.close()
        }

    @Test
    fun `a partition whose end is below its start is omitted alone with its own failure`(): Unit = runBlocking {
        val admin = admin { partition, end ->
            val offset = if (partition == 1 && end) 5L else if (end) partition * 10L + 5 else partition * 10L
            KafkaFutureImpl<ListOffsetsResultInfo>().apply {
                complete(ListOffsetsResultInfo(offset, 0L, Optional.empty()))
            }
        }

        val answer = admin.offsetsWithin(TOPIC, listOf(0, 1, 2), 1.minutes)

        answer.offsets.assert().isEqualTo(listOf(0, 2).associateWith(::held))
        answer.failures.keys.assert().containsExactly(1)
        answer.failures.getValue(1).assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a silent partition and a refused partition keep their own causes apart`(): Unit = runBlocking {
        val admin = admin { partition, end ->
            when (partition) {
                1 -> silent()
                2 -> failed(UnknownTopicOrPartitionException("Partition 2 is missing."))
                else -> told(partition, end)
            }
        }

        val answer = admin.offsetsWithin(TOPIC, listOf(0, 1, 2), SHORT)

        answer.offsets.assert().isEqualTo(mapOf(0 to held(0)))
        answer.failures.keys.assert().containsExactly(2)
        answer.failures.getValue(2).assert().isInstanceOf(TransportUnavailableException::class.java)
        answer.failures[1].assert().isNull()
    }

    private companion object {
        const val TOPIC = "wow.sales.order.state"

        /** The time a call that waits it out has. */
        val SHORT: Duration = 400.milliseconds

        /** Far more than a call that keeps its bound takes, also on a busy machine. */
        val PATIENCE: Duration = 30.seconds
    }
}
