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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeTopicsResult
import org.apache.kafka.clients.admin.TopicDescription
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.common.InvalidRecordException
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.TopicPartitionInfo
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.errors.BrokerNotAvailableException
import org.apache.kafka.common.errors.CoordinatorNotAvailableException
import org.apache.kafka.common.errors.DisconnectException
import org.apache.kafka.common.errors.InvalidTopicException
import org.apache.kafka.common.errors.KafkaStorageException
import org.apache.kafka.common.errors.LeaderNotAvailableException
import org.apache.kafka.common.errors.NetworkException
import org.apache.kafka.common.errors.NotEnoughReplicasAfterAppendException
import org.apache.kafka.common.errors.NotEnoughReplicasException
import org.apache.kafka.common.errors.NotLeaderOrFollowerException
import org.apache.kafka.common.errors.RecordBatchTooLargeException
import org.apache.kafka.common.errors.RecordTooLargeException
import org.apache.kafka.common.errors.SaslAuthenticationException
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.apache.kafka.common.errors.UnknownTopicIdException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.ServiceLoader
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies [KafkaFailureClassifier] SPI registration and [KafkaFailures.translate] coverage across consumer paths and
 * [KafkaTopicAdmin.durabilityPerTopic] `describeConfigs` (#8345).
 */
class KafkaFailureClassifierTest {
    /** The classifier a subscription finds: the one registered under `META-INF/services`. */
    private val classifier: FailureClassifier =
        ServiceLoader.load(FailureClassifier::class.java).filterIsInstance<KafkaFailureClassifier>().single()

    private fun classifiedAs(expected: FailureClass?, vararg failures: Throwable) = failures.forEach { failure ->
        classifier.classify(failure).assert().describedAs(failure.toString()).isEqualTo(expected)
    }

    @Test
    fun `brokers, coordinators and replicas not available are systemic`() {
        classifiedAs(
            FailureClass.SYSTEMIC,
            BrokerNotAvailableException("down"),
            CoordinatorNotAvailableException("down"),
            DisconnectException("gone"),
            TimeoutException("timed out"),
            NotEnoughReplicasException("1 of 2"),
            NotEnoughReplicasAfterAppendException("1 of 2"),
        )
    }

    @Test
    fun `what the client answers with fresh metadata is systemic, a topic the broker does not know included`() {
        classifiedAs(
            FailureClass.SYSTEMIC,
            LeaderNotAvailableException("electing"),
            NotLeaderOrFollowerException("moved"),
            NetworkException("reset"),
            KafkaStorageException("disk error"),
            UnknownTopicOrPartitionException("missing"),
            UnknownTopicIdException("unknown id"),
        )
    }

    @Test
    fun `credentials and permissions refused are systemic`() {
        classifiedAs(
            FailureClass.SYSTEMIC,
            SaslAuthenticationException("bad auth"),
            TopicAuthorizationException("denied"),
        )
    }

    @Test
    fun `what the broker will never take is unrecoverable`() {
        classifiedAs(
            FailureClass.UNRECOVERABLE,
            RecordTooLargeException("too large"),
            RecordBatchTooLargeException("too large"),
            InvalidRecordException("no key"),
            InvalidTopicException("bad topic"),
        )
    }

    @Test
    fun `any other failure is left to the remaining classifiers`() {
        classifiedAs(null, IllegalStateException("other"))
    }

    @Test
    fun `consumer metadata, bounded poll, readAt, and shared tail translate Kafka failures`(): Unit = runBlocking {
        val disconnect = DisconnectException("broker down")
        val authFailure = SaslAuthenticationException("bad credentials")
        val target = TopicPartition("orders", 0)

        // 1. Metadata path (partitions)
        val metadataConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true) {
            every { partitionsFor("orders") } throws disconnect
        }
        KafkaPartitionedSource({ metadataConsumer }, 50.milliseconds, Dispatchers.Unconfined).use { source ->
            val error = assertThrows<TransportUnavailableException> { source.partitions("orders") }
            error.cause.assert().isSameAs(disconnect)
        }

        // 2. Bounded poll path
        val pollConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true) {
            every { beginningOffsets(listOf(target)) } returns mapOf(target to 0L)
            every { endOffsets(listOf(target)) } returns mapOf(target to 5L)
            every { poll(any<Duration>()) } throws authFailure
        }
        KafkaPartitionedSource({ pollConsumer }, 50.milliseconds, Dispatchers.Unconfined).use { source ->
            val error = assertThrows<TransportUnavailableException> {
                source.read("orders", 0, ReadPosition.First.of(), 5L).toList()
            }
            error.cause.assert().isSameAs(authFailure)
        }

        // 3. SharedTopicConsumer path (unbounded read)
        val sharedConsumer = mockk<Consumer<String, ByteArray>>(relaxed = true) {
            every { beginningOffsets(any()) } throws authFailure
            every { poll(any<Duration>()) } throws authFailure
        }
        KafkaPartitionedSource({ sharedConsumer }, 50.milliseconds, Dispatchers.Default).use { source ->
            val error = assertThrows<TransportUnavailableException> {
                source.read("orders", 0, ReadPosition.First.of()).toList()
            }
            error.message.assert().contains("SaslAuthenticationException")
        }
    }

    @Test
    fun `KafkaTopicAdmin durabilityPerTopic translates ExecutionException from describeConfigs`(): Unit = runBlocking {
        val node = Node(1, "localhost", 9092)
        val description = TopicDescription(
            "orders",
            false,
            listOf(TopicPartitionInfo(0, node, listOf(node), listOf(node))),
        )
        val topicFuture = KafkaFuture.completedFuture(description)
        val describeTopicsResult = mockk<DescribeTopicsResult> {
            every { topicNameValues() } returns mapOf("orders" to topicFuture)
        }
        val resource = ConfigResource(ConfigResource.Type.TOPIC, "orders")
        val authError = TopicAuthorizationException("cannot describe configs")
        val failedConfig = KafkaFutureImpl<Config>().apply { completeExceptionally(authError) }
        val describeConfigsResult = mockk<DescribeConfigsResult> {
            every { values() } returns mapOf(resource to failedConfig)
        }
        val admin = mockk<Admin>(relaxed = true) {
            every { describeTopics(setOf("orders")) } returns describeTopicsResult
            every { describeConfigs(any()) } returns describeConfigsResult
        }

        val topicAdmin = KafkaTopicAdmin(admin, dispatcher = Dispatchers.Unconfined)
        val refused = topicAdmin.durabilityPerTopic(setOf("orders"), KafkaDurability.CHECK_TIMEOUT)
        refused.durability.assert().isEmpty()
        refused.failures.getValue("orders").assert().isInstanceOf(TransportUnavailableException::class.java)
        refused.failures.getValue("orders").cause.assert().isSameAs(authError)

        // ExecutionException with null cause falls back to translating the ExecutionException itself.
        val nullCauseExec = java.util.concurrent.ExecutionException(null)
        val nullCauseFuture = mockk<KafkaFuture<Config>> {
            every { get() } throws nullCauseExec
            every { get(any(), any()) } throws nullCauseExec
        }
        every { admin.describeConfigs(any()) } returns mockk {
            every { values() } returns mapOf(resource to nullCauseFuture)
        }
        val causeless = topicAdmin.durabilityPerTopic(setOf("orders"), KafkaDurability.CHECK_TIMEOUT)
        causeless.durability.assert().isEmpty()
        causeless.failures.getValue("orders").assert().isSameAs(nullCauseExec)

        // Successful describeConfigs and unknown topic (empty resources) paths.
        val okConfigs = mockk<DescribeConfigsResult> {
            every { values() } returns mapOf(resource to KafkaFuture.completedFuture(Config(emptyList())))
        }
        every { admin.describeConfigs(any()) } returns okConfigs
        val read = topicAdmin.durabilityPerTopic(setOf("orders"), KafkaDurability.CHECK_TIMEOUT)
        read.durability.getValue("orders").replicationFactor.assert().isEqualTo(1)
        read.failures.assert().isEmpty()

        val unknownFuture = KafkaFutureImpl<TopicDescription>().apply {
            completeExceptionally(UnknownTopicOrPartitionException("missing"))
        }
        every { admin.describeTopics(setOf("missing")) } returns mockk {
            every { topicNameValues() } returns mapOf("missing" to unknownFuture)
        }
        val missing = topicAdmin.durabilityPerTopic(setOf("missing"), KafkaDurability.CHECK_TIMEOUT)
        missing.durability.assert().isEmpty()
        missing.failures.assert().isEmpty()
    }
}
