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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.AdvancedTo
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceGap
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TruncatedPartitionException
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.TopicConfig
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Real-broker integration tests for [ReadPosition] seeks, transactional-producer [AdvancedTo] with leader epochs,
 * `EARLIEST` gap skip + restart safety, and real-broker compaction detection.
 */
class KafkaTruncationAndAdvanceTest {
    @Test
    fun `committed Kafka transaction advances reader past commit marker via AdvancedTo on shared and dedicated paths`():
        Unit = runBlocking {
        val topic = KafkaFixture.newTopic(1, "wow.it.commit")
        transactionalProducer("wow-it-commit-${System.nanoTime()}").use { tx ->
            tx.commitSingle(topic, "k0", "committed-0")
            val endAfterFirst = awaitEndAtLeast(topic, 2L)
            endAfterFirst.assert().isEqualTo(2L)

            KafkaPartitionedSource.create(KafkaFixture.options, OffsetGapPolicy.FAIL, admin = admin).use { source ->
                val sharedSignals = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.First.of(0L)).take(2).toList()
                }
                val firstMessage = sharedSignals[0] as SourceMessage
                firstMessage.offset.assert().isEqualTo(0L)
                String(firstMessage.value).assert().isEqualTo("committed-0")
                val firstEpoch = checkNotNull(firstMessage.leaderEpoch)
                sharedSignals[1].assert().isEqualTo(AdvancedTo.of(endAfterFirst, leaderEpoch = firstEpoch))

                val bounded = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.First.of(0L), until = endAfterFirst).toList()
                }
                bounded.size.assert().isEqualTo(2)
                (bounded[0] as SourceMessage).offset.assert().isEqualTo(0L)
                bounded[1].assert().isEqualTo(AdvancedTo.of(endAfterFirst, leaderEpoch = firstEpoch))

                val resumedAtMarker = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.Resume.of(1L, leaderEpoch = firstEpoch)).take(1).toList()
                }
                resumedAtMarker.assert().containsExactly(AdvancedTo.of(endAfterFirst, leaderEpoch = firstEpoch))

                verifyConcurrentDedicatedAdvance(source, topic, endAfterFirst, firstEpoch)
                verifyLiveCommitAdvance(source, tx, topic, endAfterFirst, firstEpoch)
            }
        }
    }

    @Test
    fun `committed Kafka transaction advances via AdvancedTo when record and marker split across polls`():
        Unit = runBlocking {
        val topic = KafkaFixture.newTopic(1, "wow.it.commit.split")
        transactionalProducer("wow-it-commit-split-${System.nanoTime()}").use { tx ->
            tx.commitSingle(topic, "k0", "committed-0")
            tx.commitSingle(topic, "k1", "committed-1")
        }
        val end = awaitEndAtLeast(topic, 4L)
        end.assert().isEqualTo(4L)
        // max.poll.records=1 splits record and trailing commit marker into separate polls: poll 1 delivers offset 0,
        // poll 2 skips marker 1 and delivers offset 2, and poll 3 returns empty records advancing past marker 3 to 4.
        val singleRecordOptions = KafkaOptions(
            KafkaFixture.options.bootstrapServers,
            mapOf(ConsumerConfig.MAX_POLL_RECORDS_CONFIG to "1"),
        )
        KafkaPartitionedSource.create(singleRecordOptions, OffsetGapPolicy.FAIL, admin = admin).use { source ->
            val splitSignals: List<SourceSignal> = withTimeout(30.seconds) {
                source.read(topic, 0, ReadPosition.First.of(0L)).take(3).toList()
            }
            (splitSignals[0] as SourceMessage).offset.assert().isEqualTo(0L)
            (splitSignals[1] as SourceMessage).offset.assert().isEqualTo(2L)
            splitSignals[2].assert().isEqualTo(AdvancedTo.of(end, leaderEpoch = 0))
        }
    }

    private fun transactionalProducer(transactionalId: String): KafkaProducer<String, ByteArray> =
        KafkaProducer<String, ByteArray>(
            mapOf(
                CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG to KafkaFixture.options.bootstrapServers,
                ProducerConfig.TRANSACTIONAL_ID_CONFIG to transactionalId,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to ByteArraySerializer::class.java,
            ),
        ).also { it.initTransactions() }

    private fun KafkaProducer<String, ByteArray>.commitSingle(topic: String, key: String, value: String) {
        beginTransaction()
        send(ProducerRecord(topic, 0, key, value.toByteArray())).get()
        commitTransaction()
    }

    private suspend fun verifyConcurrentDedicatedAdvance(
        source: KafkaPartitionedSource,
        topic: String,
        expectedEnd: Long,
        expectedEpoch: Int,
    ) = coroutineScope {
        val holderReady = CompletableDeferred<Unit>()
        val holder = async {
            source.read(topic, 0, ReadPosition.First.of(0L)).collect { holderReady.complete(Unit) }
        }
        try {
            withTimeout(15.seconds) { holderReady.await() }
            val dedicated = withTimeout(30.seconds) {
                source.read(topic, 0, ReadPosition.First.of(0L)).take(2).toList()
            }
            (dedicated[0] as SourceMessage).offset.assert().isEqualTo(0L)
            dedicated[1].assert().isEqualTo(AdvancedTo.of(expectedEnd, leaderEpoch = expectedEpoch))
        } finally {
            holder.cancel()
        }
    }

    private suspend fun verifyLiveCommitAdvance(
        source: KafkaPartitionedSource,
        tx: KafkaProducer<String, ByteArray>,
        topic: String,
        fromOffset: Long,
        expectedEpoch: Int,
    ) = coroutineScope {
        val live = async {
            withTimeout(30.seconds) {
                source.read(topic, 0, ReadPosition.Resume.of(fromOffset, leaderEpoch = expectedEpoch)).take(2).toList()
            }
        }
        delay(200.milliseconds)
        tx.commitSingle(topic, "k1", "committed-1")
        val endAfterSecond = awaitEndAtLeast(topic, fromOffset + 2L)
        endAfterSecond.assert().isEqualTo(fromOffset + 2L)
        val liveSignals = live.await()
        val secondMessage = liveSignals[0] as SourceMessage
        secondMessage.offset.assert().isEqualTo(fromOffset)
        String(secondMessage.value).assert().isEqualTo("committed-1")
        liveSignals[1].assert().isEqualTo(AdvancedTo.of(endAfterSecond, leaderEpoch = expectedEpoch))
    }

    private suspend fun awaitEndAtLeast(topic: String, target: Long): Long = withTimeout(15.seconds) {
        var observed = admin.offsets(topic, listOf(0)).getValue(0).end
        while (observed < target) {
            delay(25.milliseconds)
            observed = admin.offsets(topic, listOf(0)).getValue(0).end
        }
        observed
    }

    @Test
    fun `aborted Kafka transaction advances reader via AdvancedTo carrying the real leader epoch`(): Unit =
        runBlocking {
            val topic = KafkaFixture.newTopic(1, "wow.it.abort")
            // Produce an aborted transaction (occupies offset 0 + abort marker at offset 1 -> end becomes 2).
            val txProps = mapOf<String, Any>(
                CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG to KafkaFixture.options.bootstrapServers,
                ProducerConfig.TRANSACTIONAL_ID_CONFIG to "wow-it-abort-${System.nanoTime()}",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to ByteArraySerializer::class.java,
            )
            KafkaProducer<String, ByteArray>(txProps).use { tx ->
                tx.initTransactions()
                tx.beginTransaction()
                tx.send(ProducerRecord(topic, 0, "k", "aborted".toByteArray())).get()
                tx.abortTransaction()
            }
            // abortTransaction() returns once the coordinator records PREPARE_ABORT; wait for the async abort marker
            // to land on partition 0 so LSO advances past offset 0 + the control marker (>= 2).
            val end = withTimeout(15.seconds) {
                var observed = admin.offsets(topic, listOf(0)).getValue(0).end
                while (observed < 2L) {
                    delay(25.milliseconds)
                    observed = admin.offsets(topic, listOf(0)).getValue(0).end
                }
                observed
            }
            (end >= 2L).assert().isTrue()

            KafkaPartitionedSource.create(KafkaFixture.options, OffsetGapPolicy.FAIL, admin = admin).use { source ->
                // Shared tail path
                val tailSignal = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.First.of(0L)).take(1).toList().single()
                }
                val advanced = tailSignal as AdvancedTo
                advanced.next.assert().isEqualTo(end)
                advanced.leaderEpoch.assert().isEqualTo(0)

                // Bounded read path also emits AdvancedTo and completes cleanly.
                val bounded = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.Resume.of(0L, leaderEpoch = 0), until = end).toList()
                }
                bounded.assert().containsExactly(AdvancedTo.of(end, leaderEpoch = 0))
            }
        }

    @Test
    fun `EARLIEST retention skip emits SourceGap and a subsequent Resume with the new epoch succeeds`(): Unit =
        runBlocking {
            val topic = KafkaFixture.newTopic(1, "wow.it.earliest")
            producer.send(topic, (0 until 5).map { TopicMessage.of("k", "v-$it".toByteArray(), partition = 0) })
            KafkaFixture.admin.deleteRecords(mapOf(TopicPartition(topic, 0) to RecordsToDelete.beforeOffset(3L)))
                .all().get()

            val gaps = CopyOnWriteArrayList<Int>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.OffsetGap) gaps += event.partition
                }
            }
            KafkaPartitionedSource.create(
                KafkaFixture.options,
                OffsetGapPolicy.EARLIEST,
                observer,
                admin,
            ).use { source ->
                val signals = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.Resume.of(0L, leaderEpoch = 0)).take(3).toList()
                }
                signals[0].assert().isEqualTo(SourceGap.of(0L, 3L))
                val msgs = signals.filterIsInstance<SourceMessage>()
                msgs.map { it.offset }.assert().containsExactly(3L, 4L)
                val epoch = checkNotNull(msgs.last().leaderEpoch)
                gaps.assert().containsExactly(0)

                // Restarting from the saved offset + epoch reads new records cleanly without false truncation.
                producer.send(topic, TopicMessage.of("k", "v-5".toByteArray(), partition = 0))
                val next = withTimeout(30.seconds) {
                    source.read(topic, 0, ReadPosition.Resume.of(5L, leaderEpoch = epoch))
                        .filterIsInstance<SourceMessage>().take(1).toList().single()
                }
                next.offset.assert().isEqualTo(5L)
                String(next.value).assert().isEqualTo("v-5")
            }
        }

    @Test
    fun `real broker topic with cleanup policy compact is detected by KafkaTopicAdmin and refused for commands`():
        Unit = runBlocking {
        val compactingTopic = KafkaFixture.newTopic(
            1,
            "wow.it.compact",
            configs = mapOf(TopicConfig.CLEANUP_POLICY_CONFIG to TopicConfig.CLEANUP_POLICY_COMPACT),
        )
        val deleteTopic = KafkaFixture.newTopic(1, "wow.it.delete")

        val read = admin.durability(setOf(compactingTopic, deleteTopic))
        read.getValue(compactingTopic).compacting.assert().isTrue()
        read.getValue(deleteTopic).compacting.assert().isFalse()

        val advisory = admin.durabilityPerTopic(setOf(compactingTopic, deleteTopic))
        advisory.durability.getValue(compactingTopic).compacting.assert().isTrue()
        advisory.durability.getValue(deleteTopic).compacting.assert().isFalse()

        val durability = KafkaDurability(1, 1, dev = false, allowSingleReplica = true)
        assertThrows<WowConfigurationException> {
            durability.warnings(mapOf(compactingTopic to read.getValue(compactingTopic)))
        }.message.assert().contains(compactingTopic).contains("compact")
        durability.advisoryWarnings(mapOf(compactingTopic to advisory.durability.getValue(compactingTopic)))
            .any { "log compaction" in it }.assert().isTrue()
    }

    @Test
    fun `real broker KIP-320 epoch mismatch fails only the affected partition while healthy sibling keeps delivering`():
        Unit = runBlocking {
        val topic = KafkaFixture.newTopic(2, "wow.it.trunc")
        producer.send(
            topic,
            listOf(
                TopicMessage.of("k0", "p0-0".toByteArray(), partition = 0),
                TopicMessage.of("k0", "p0-1".toByteArray(), partition = 0),
                TopicMessage.of("k1", "p1-0".toByteArray(), partition = 1),
            ),
        )
        KafkaPartitionedSource.create(KafkaFixture.options, OffsetGapPolicy.FAIL, admin = admin).use { source ->
            val bad = async {
                runCatching {
                    withTimeout(15.seconds) {
                        source.read(topic, 0, ReadPosition.Resume.of(1L, leaderEpoch = 99)).take(1).toList()
                    }
                }.exceptionOrNull()
            }
            val firstSeen = CompletableDeferred<Unit>()
            val healthy = async {
                withTimeout(15.seconds) {
                    val received = ArrayList<SourceMessage>()
                    source.read(topic, 1, ReadPosition.First.of(0L)).filterIsInstance<SourceMessage>().take(2)
                        .collect { msg ->
                            received += msg
                            if (received.size == 1) firstSeen.complete(Unit)
                        }
                    received
                }
            }
            withTimeout(15.seconds) { firstSeen.await() }
            // Partition 1 keeps delivering live messages on the same shared consumer while p0 fails epoch validation.
            producer.send(topic, TopicMessage.of("k1", "p1-1".toByteArray(), partition = 1))
            val messages = healthy.await()
            messages.map { it.offset to String(it.value) }.assert().containsExactly(0L to "p1-0", 1L to "p1-1")
            // Real broker KIP-320 validation throws LogTruncationException -> TruncatedPartitionException on p0 alone,
            // leaving healthy sibling partition 1 delivering live records on the same SharedTopicConsumer.
            val failure = bad.await()
            failure.assert().isInstanceOf(TruncatedPartitionException::class.java)
            (failure as TruncatedPartitionException).let {
                it.partition.assert().isEqualTo(0)
                it.offset.assert().isEqualTo(1L)
                it.leaderEpoch.assert().isEqualTo(99)
            }
        }
    }

    companion object {
        private val admin by lazy { KafkaTopicAdmin.create(KafkaFixture.options) }
        private val producer by lazy { KafkaTopicProducer.create(KafkaFixture.options) }

        @JvmStatic
        @AfterAll
        fun close() {
            producer.close()
            admin.close()
        }
    }
}
