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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.OffsetGapException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.RecreatedTopicException
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.LogTruncationException
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.errors.SaslAuthenticationException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.header.internals.RecordHeaders
import org.apache.kafka.common.record.TimestampType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies typed [ReadPosition] seeks, [LogTruncationException] isolation, [AdvancedTo] with leader epochs,
 * [SourceGap] behavior, log-compaction durability checks, and wrapped auth failure translation.
 */
class KafkaPositionAndTruncationTest {
    private val topic = "wow.shop.order.state"
    private val zero = TopicPartition(topic, 0)
    private val one = TopicPartition(topic, 1)

    private fun record(partition: Int, offset: Long, epoch: Int?) = ConsumerRecord<String, ByteArray>(
        topic,
        partition,
        offset,
        0L,
        TimestampType.CREATE_TIME,
        0,
        0,
        "shop.order/t/o-$offset",
        "v-$offset".toByteArray(),
        RecordHeaders(),
        Optional.ofNullable(epoch),
    )

    private suspend fun eventually(condition: () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(2)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(OffsetGapPolicy::class)
    fun `LogTruncationException in shared consumer fails only the named partition under either policy`(
        policy: OffsetGapPolicy,
    ): Unit = runBlocking {
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val mock = MockConsumer<String, ByteArray>("none").apply {
            updateBeginningOffsets(mapOf(zero to 0L, one to 0L))
            updateEndOffsets(mapOf(zero to 20L, one to 5L))
        }
        val source = KafkaPartitionedSource({ mock }, 1.milliseconds, Dispatchers.IO, policy, observer)
        val truncatedRead = async(Dispatchers.Default) {
            runCatching { source.read(topic, 0, ReadPosition.Resume.of(15L, leaderEpoch = 0)).toList() }
                .exceptionOrNull()
        }
        val healthyRead = async(Dispatchers.Default) {
            source.read(topic, 1, ReadPosition.Resume.of(0L, leaderEpoch = 1))
                .filterIsInstance<SourceMessage>().take(1).toList()
        }
        eventually { mock.assignment() == setOf(zero, one) }

        mock.schedulePollTask {
            mock.setPollException(
                LogTruncationException(
                    "diverged",
                    mapOf(zero to 15L),
                    mapOf(zero to OffsetAndMetadata(10L, Optional.of(0), "")),
                ),
            )
        }
        val failure = withTimeout(10.seconds) { truncatedRead.await() }
        failure.assert().isInstanceOf(TruncatedPartitionException::class.java)
        (failure as TruncatedPartitionException).let {
            it.topic.assert().isEqualTo(topic)
            it.partition.assert().isEqualTo(0)
            it.offset.assert().isEqualTo(15L)
            it.leaderEpoch.assert().isEqualTo(0)
            it.divergedAt.assert().isEqualTo(10L)
        }
        eventually { mock.assignment() == setOf(one) }

        mock.addRecord(record(1, 0L, epoch = 1))
        withTimeout(10.seconds) { healthyRead.await() }.single().offset.assert().isEqualTo(0L)
        source.offsetGaps.assert().isEqualTo(1L)
        observed.map { it as ObservedEvent.OffsetGap }.map { it.topic to it.partition }
            .assert().containsExactly(topic to 0)
        source.close()
    }

    @ParameterizedTest
    @EnumSource(OffsetGapPolicy::class)
    fun `LogTruncationException in dedicated read fails with TruncatedPartitionException under either policy`(
        policy: OffsetGapPolicy,
    ): Unit = runBlocking {
        val mock = MockConsumer<String, ByteArray>("none").apply {
            updateBeginningOffsets(mapOf(zero to 0L))
            updateEndOffsets(mapOf(zero to 20L))
            schedulePollTask {
                setPollException(
                    LogTruncationException(
                        "diverged",
                        mapOf(zero to 15L),
                        mapOf(zero to OffsetAndMetadata(10L, Optional.of(2), "")),
                    ),
                )
            }
        }
        val source = KafkaPartitionedSource({ mock }, 1.milliseconds, Dispatchers.IO, policy)
        val failure = assertThrows<TruncatedPartitionException> {
            withTimeout(10.seconds) {
                source.read(topic, 0, ReadPosition.Resume.of(15L, leaderEpoch = 2), until = 20L).toList()
            }
        }
        failure.offset.assert().isEqualTo(15L)
        failure.leaderEpoch.assert().isEqualTo(2)
        failure.divergedAt.assert().isEqualTo(10L)
        source.offsetGaps.assert().isEqualTo(1L)
        source.close()
    }

    @Test
    fun `Resume with leaderEpoch seeks with OffsetAndMetadata while First and null-epoch Resume use bare seek`(): Unit =
        runBlocking {
            val bareSeeks = CopyOnWriteArrayList<Pair<Int, Long>>()
            val epochSeeks = CopyOnWriteArrayList<Triple<Int, Long, Int?>>()
            val consumer = object : MockConsumer<String, ByteArray>("none") {
                override fun seek(partition: TopicPartition, offset: Long) {
                    super.seek(partition, offset)
                    bareSeeks += partition.partition() to offset
                }

                override fun seek(partition: TopicPartition, offsetAndMetadata: OffsetAndMetadata) {
                    super.seek(partition, offsetAndMetadata)
                    epochSeeks += Triple(
                        partition.partition(),
                        offsetAndMetadata.offset(),
                        offsetAndMetadata.leaderEpoch().orElse(null),
                    )
                }
            }.apply {
                updateBeginningOffsets(mapOf(zero to 0L, one to 0L))
                updateEndOffsets(mapOf(zero to 10L, one to 10L))
            }
            val source = KafkaPartitionedSource({ consumer }, 1.milliseconds, Dispatchers.IO)
            val withEpoch = async(Dispatchers.Default) {
                source.read(topic, 0, ReadPosition.Resume.of(4L, leaderEpoch = 3))
                    .filterIsInstance<SourceMessage>().take(1).toList()
            }
            val firstRead = async(Dispatchers.Default) {
                source.read(topic, 1, ReadPosition.First.of(2L))
                    .filterIsInstance<SourceMessage>().take(1).toList()
            }
            // SharedTopicConsumer assigns partitions before seeking them in place(), so wait for both seeks to settle.
            eventually {
                consumer.assignment() == setOf(zero, one) &&
                    setOf(0, 1).all { partition ->
                        epochSeeks.any { it.first == partition } || bareSeeks.any { it.first == partition }
                    }
            }
            epochSeeks.assert().containsExactly(Triple(0, 4L, 3))
            bareSeeks.assert().containsExactly(1 to 2L)
            consumer.addRecord(record(0, 4L, 3))
            consumer.addRecord(record(1, 2L, 0))
            withTimeout(10.seconds) {
                withEpoch.await().single().offset.assert().isEqualTo(4L)
                firstRead.await().single().offset.assert().isEqualTo(2L)
            }
            source.close()
        }

    @Test
    fun `EARLIEST gap skip clears seek epoch to bare seek and still detects recreated topic epoch regression`(): Unit =
        runBlocking {
            val bareSeeks = CopyOnWriteArrayList<Long>()
            val epochSeeks = CopyOnWriteArrayList<OffsetAndMetadata>()
            val mock = object : MockConsumer<String, ByteArray>("none") {
                override fun seek(partition: TopicPartition, offset: Long) {
                    bareSeeks += offset
                    super.seek(partition, offset)
                }

                override fun seek(partition: TopicPartition, offsetAndMetadata: OffsetAndMetadata) {
                    epochSeeks += offsetAndMetadata
                    super.seek(partition, offsetAndMetadata)
                }
            }.apply {
                updateBeginningOffsets(mapOf(zero to 10L))
                updateEndOffsets(mapOf(zero to 20L))
                schedulePollTask { addRecord(record(0, 10L, epoch = 1)) }
            }
            val source = KafkaPartitionedSource({ mock }, 1.milliseconds, Dispatchers.IO, OffsetGapPolicy.EARLIEST)
            val signals = CopyOnWriteArrayList<Any>()
            val failure = runCatching {
                withTimeout(10.seconds) {
                    source.read(topic, 0, ReadPosition.Resume.of(5L, leaderEpoch = 3)).collect { signals += it }
                }
            }.exceptionOrNull()
            // Bare seek to 10 (no stale epoch 3 passed to seek), SourceGap emitted first, then recreated epoch 1 < 3 caught.
            epochSeeks.assert().isEmpty()
            bareSeeks.assert().containsExactly(10L)
            signals.assert().containsExactly(SourceGap.of(5L, 10L))
            failure.assert().isInstanceOf(RecreatedTopicException::class.java)
            (failure as RecreatedTopicException).let {
                it.epoch.assert().isEqualTo(1)
                it.previous.assert().isEqualTo(3)
            }
            source.close()
        }

    @Test
    fun `First read behind start emits SourceGap without counting a gap, then enforces FAIL on later gap`(): Unit =
        runBlocking {
            val mock = MockConsumer<String, ByteArray>("none").apply {
                updateBeginningOffsets(mapOf(zero to 5L))
                updateEndOffsets(mapOf(zero to 10L))
            }
            val source = KafkaPartitionedSource({ mock }, 1.milliseconds, Dispatchers.IO, OffsetGapPolicy.FAIL)
            val received = CopyOnWriteArrayList<Any>()
            val reading = async(Dispatchers.Default) {
                runCatching {
                    source.read(topic, 0, ReadPosition.First.of(0L)).collect { received += it }
                }.exceptionOrNull()
            }
            eventually { received.isNotEmpty() }
            received.assert().containsExactly(SourceGap.of(0L, 5L))
            source.offsetGaps.assert().isZero()

            // Now reader has transitioned to Resume; a later retention jump past 5 fails under FAIL.
            mock.schedulePollTask {
                mock.updateBeginningOffsets(mapOf(zero to 9L))
                mock.setPollException(OffsetOutOfRangeException("trimmed", mapOf(zero to 5L)))
            }
            withTimeout(10.seconds) { reading.await() }.assert().isInstanceOf(OffsetGapException::class.java)
            source.offsetGaps.assert().isEqualTo(1L)
            source.close()
        }

    @Test
    fun `shared and dedicated reads emit AdvancedTo carrying the real leaderEpoch from nextOffsets`(): Unit =
        runBlocking {
            val sharedConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
            every { sharedConsumer.assignment() } returns setOf(zero)
            every { sharedConsumer.beginningOffsets(listOf(zero)) } returns mapOf(zero to 0L)
            every { sharedConsumer.endOffsets(listOf(zero)) } returns mapOf(zero to 5L)
            every { sharedConsumer.position(zero) } returns 5L
            val advancedRecords = ConsumerRecords(
                mapOf(zero to listOf(record(0, 0L, epoch = 4))),
                mapOf(zero to OffsetAndMetadata(5L, Optional.of(4), "")),
            )
            every { sharedConsumer.poll(any<Duration>()) } returnsMany listOf(advancedRecords, ConsumerRecords.empty())

            KafkaPartitionedSource({ sharedConsumer }, 1.milliseconds, Dispatchers.IO).use { source ->
                val signals = withTimeout(10.seconds) {
                    source.read(topic, 0, ReadPosition.First.of(0L)).take(2).toList()
                }
                (signals[0] as SourceMessage).offset.assert().isEqualTo(0L)
                signals[1].assert().isEqualTo(AdvancedTo.of(5L, leaderEpoch = 4))
            }
            // SharedTopicConsumer must never call consumer.position(tp) in deliverAdvances (avoids AWAIT_VALIDATION stall).
            io.mockk.verify(exactly = 0) { sharedConsumer.position(any()) }

            val dedicatedConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true)
            every { dedicatedConsumer.beginningOffsets(listOf(zero)) } returns mapOf(zero to 0L)
            every { dedicatedConsumer.endOffsets(listOf(zero)) } returns mapOf(zero to 5L)
            every { dedicatedConsumer.poll(any<Duration>()) } returns ConsumerRecords(
                emptyMap(),
                mapOf(zero to OffsetAndMetadata(5L, Optional.of(6), "")),
            )
            KafkaPartitionedSource({ dedicatedConsumer }, 1.milliseconds, Dispatchers.IO).use { source ->
                val signal = withTimeout(10.seconds) {
                    source.read(topic, 0, ReadPosition.Resume.of(2L, leaderEpoch = 6), until = 5L).first()
                }
                signal.assert().isEqualTo(AdvancedTo.of(5L, leaderEpoch = 6))
            }
            io.mockk.verify(exactly = 0) { dedicatedConsumer.position(any()) }
        }

    @Test
    fun `KafkaTopicAdmin reads compacting cleanup policy and KafkaDurability refuses compacting command topics`():
        Unit = runBlocking {
        val node = Node(1, "localhost", 9092)
        val cmdTopic = "wow.shop.commands"
        val stateTopic = "wow.shop.order.state"
        val cmdResource = ConfigResource(ConfigResource.Type.TOPIC, cmdTopic)
        val admin = mockk<Admin>(relaxed = true)
        every { admin.describeTopics(any<Collection<String>>()) } answers {
            val map = firstArg<Collection<String>>().associateWith { name ->
                val info = TopicPartitionInfo(0, node, listOf(node, node, node), listOf(node, node, node))
                KafkaFuture.completedFuture(TopicDescription(name, false, listOf(info)))
            }
            mockk<DescribeTopicsResult> {
                every { allTopicNames() } returns KafkaFuture.completedFuture(map.mapValues { it.value.get() })
                every { topicNameValues() } returns map
            }
        }
        val cmdConfig = Config(
            listOf(
                ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "2"),
                ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, "delete,compact"),
            ),
        )
        val stateConfig = Config(
            listOf(
                ConfigEntry(KafkaTopicAdmin.MIN_INSYNC_REPLICAS, "2"),
                ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, "compact"),
            ),
        )
        every { admin.describeConfigs(any<Collection<ConfigResource>>()) } answers {
            val map = firstArg<Collection<ConfigResource>>().associateWith { r ->
                KafkaFuture.completedFuture(if (r == cmdResource) cmdConfig else stateConfig)
            }
            mockk<DescribeConfigsResult> {
                every { all() } returns KafkaFuture.completedFuture(map.mapValues { it.value.get() })
                every { values() } returns map
            }
        }
        val topicAdmin = KafkaTopicAdmin(admin)
        val cmdDurability = topicAdmin.durability(setOf(cmdTopic))
        cmdDurability.getValue(cmdTopic).assert().isEqualTo(TopicDurability.of(3, 2, compacting = true))
        val advisory = topicAdmin.durabilityPerTopic(setOf(stateTopic))
        advisory.durability.getValue(stateTopic).assert().isEqualTo(TopicDurability.of(3, 2, compacting = true))

        // Compacting command topic refuses startup even when allowSingleReplica = true.
        val durability = KafkaDurability(3, 2, dev = false, allowSingleReplica = true)
        assertThrows<WowConfigurationException> { durability.warnings(cmdDurability) }.message.assert()
            .contains(cmdTopic).contains(TopicConfig.CLEANUP_POLICY_CONFIG).contains("compact")

        // Compacting state/receipts topic emits an advisory warning without refusing startup.
        val warnings = durability.advisoryWarnings(advisory.durability)
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(stateTopic).contains("log compaction")
    }

    @Test
    fun `KafkaFailures translate unwraps wrapped AuthenticationException and AuthorizationException causes`() {
        val authz = KafkaException("producer entered fatal state", TopicAuthorizationException("write denied"))
        val translatedAuthz = KafkaFailures.translate(authz)
        translatedAuthz.assert().isInstanceOf(TransportUnavailableException::class.java)
        translatedAuthz.cause.assert().isSameAs(authz)
        translatedAuthz.message.assert().contains("TopicAuthorizationException")

        val authn = RuntimeException("outer", SaslAuthenticationException("bad sasl"))
        val translatedAuthn = KafkaFailures.translate(authn)
        translatedAuthn.assert().isInstanceOf(TransportUnavailableException::class.java)
        translatedAuthn.cause.assert().isSameAs(authn)
        translatedAuthn.message.assert().contains("SaslAuthenticationException")
    }

    @Test
    fun `bounded dedicated read emits SourceGap on initial trimmed placement and completes cleanly`(): Unit =
        runBlocking {
            val mock = MockConsumer<String, ByteArray>("none").apply {
                updateBeginningOffsets(mapOf(zero to 3L))
                updateEndOffsets(mapOf(zero to 5L))
                schedulePollTask {
                    addRecord(record(0, 3L, epoch = 2))
                    addRecord(record(0, 4L, epoch = 2))
                }
            }
            val source = KafkaPartitionedSource({ mock }, 1.milliseconds, Dispatchers.IO, OffsetGapPolicy.EARLIEST)
            val signals = withTimeout(10.seconds) {
                source.read(topic, 0, ReadPosition.Resume.of(0L, leaderEpoch = 1), until = 5L).toList()
            }
            signals[0].assert().isEqualTo(SourceGap.of(0L, 3L))
            signals.filterIsInstance<SourceMessage>().map { it.offset }.assert().containsExactly(3L, 4L)
            source.offsetGaps.assert().isEqualTo(1L)
            source.close()
        }

    @Test
    fun `unassigned or mismatched-offset LogTruncationException leaves healthy sibling partitions running`(): Unit =
        runBlocking {
            val mock = MockConsumer<String, ByteArray>("none").apply {
                updateBeginningOffsets(mapOf(zero to 0L, one to 0L))
                updateEndOffsets(mapOf(zero to 10L, one to 10L))
            }
            val source = KafkaPartitionedSource({ mock }, 1.milliseconds, Dispatchers.IO, OffsetGapPolicy.FAIL)
            val receivedOne = CopyOnWriteArrayList<SourceMessage>()
            val readerOne = async(Dispatchers.Default) {
                source.read(topic, 1, ReadPosition.First.of(0L)).collect {
                    if (it is SourceMessage) receivedOne += it
                }
            }
            eventually { mock.assignment() == setOf(one) }
            // Partition 0 is not assigned; a stale LogTruncationException for partition 0 must NOT fail partition 1.
            mock.setPollException(
                LogTruncationException(
                    "stale truncation on unassigned partition 0",
                    mapOf(zero to 5L),
                    mapOf(zero to OffsetAndMetadata(2L)),
                ),
            )
            mock.schedulePollTask { mock.addRecord(record(1, 0L, epoch = 0)) }
            eventually { receivedOne.size == 1 }
            receivedOne.single().offset.assert().isEqualTo(0L)
            // Mismatched fetch offset on assigned partition 1 (fetch offset 99 != reader.next 1) is also ignored.
            mock.setPollException(
                LogTruncationException(
                    "stale truncation at mismatched offset",
                    mapOf(one to 99L),
                    mapOf(one to OffsetAndMetadata(50L)),
                ),
            )
            mock.schedulePollTask { mock.addRecord(record(1, 1L, epoch = 0)) }
            eventually { receivedOne.size == 2 }
            receivedOne.map { it.offset }.assert().containsExactly(0L, 1L)
            readerOne.cancel()
            source.close()
        }
}
