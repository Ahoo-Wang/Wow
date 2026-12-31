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

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.admin.NewPartitions
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.ConfigResource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/** Describing and creating topics on a real broker (decision D168). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaTopicAdminTest {
    private val admin = KafkaTopicAdmin.create(KafkaFixture.options, 1, mapOf("retention.ms" to "3600000"))

    @AfterAll
    fun close() {
        admin.close()
    }

    @Test
    fun `missing topics should be created with their partitions and configs, existing ones left as they are`(): Unit =
        runBlocking {
            val existing = KafkaFixture.newTopic(2, "wow.it.admin")
            val created = "wow.it.admin.created.commands"
            admin.partitions(setOf(existing, created)).assert().isEqualTo(mapOf(existing to 2))
            admin.partitions(emptySet()).assert().isEmpty()
            admin.create(emptyMap())

            admin.create(mapOf(existing to 6, created to 3))

            admin.partitions(setOf(existing, created)).assert().isEqualTo(mapOf(existing to 2, created to 3))
            KafkaFixture.admin.describeConfigs(listOf(ConfigResource(ConfigResource.Type.TOPIC, created)))
                .all().get().values.single()
                .get("retention.ms").value().assert().isEqualTo("3600000")
        }

    @Test
    fun `a topic's id is the broker's, the same at each ask, and a topic the broker does not know fails`():
        Unit = runBlocking {
        val topic = KafkaFixture.newTopic(1, "wow.it.admin")
        val first = admin.topicId(topic)
        first.assert().isNotNull()
        admin.topicId(topic).assert().isEqualTo(first)

        val failure = runCatching { admin.topicId("wow.it.admin.never.created.state") }.exceptionOrNull()
        failure.assert().isNotNull()
    }

    @Test
    fun `the offsets of a topic's partitions start at the first record retained, and a missing topic's fail`(): Unit =
        runBlocking {
            val topic = KafkaFixture.newTopic(2, "wow.it.admin")
            KafkaTopicProducer.create(KafkaFixture.options).use { producer ->
                producer.send(topic, (0 until 3).map { TopicMessage.of("k", byteArrayOf(1), partition = 1) })
            }
            val deleted = mapOf(TopicPartition(topic, 1) to RecordsToDelete.beforeOffset(2))
            KafkaFixture.admin.deleteRecords(deleted).all().get()

            admin.offsets(topic, listOf(0, 1)).assert()
                .isEqualTo(mapOf(0 to PartitionOffsets.of(0, 0), 1 to PartitionOffsets.of(2, 3)))

            // A client may ask for a missing topic's leaders until its own timeout: the caller's ends it before.
            val missing = withTimeoutOrNull(1.seconds) {
                runCatching { admin.offsets("wow.it.admin.never.created.state", listOf(0)) }
            }
            (missing == null || missing.isFailure).assert().isTrue()
        }

    @Test
    fun `asking a source about a topic should not create it, and partitions added later should be seen`(): Unit =
        runBlocking {
            val options = KafkaOptions(
                KafkaFixture.options.bootstrapServers,
                mapOf("metadata.max.age.ms" to "500"),
            )
            KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL).use { source ->
                val missing = "wow.it.admin.missing.state"
                source.partitions(missing).assert().isEmpty()
                admin.partitions(setOf(missing)).assert().isEmpty()

                val topic = KafkaFixture.newTopic(2, "wow.it.admin")
                source.partitions(topic).assert().containsExactly(0, 1)
                KafkaFixture.admin.createPartitions(mapOf(topic to NewPartitions.increaseTo(4))).all().get()
                withTimeout(30.seconds) {
                    while (source.partitions(topic).size != 4) {
                        delay(100)
                    }
                }
                admin.partitions(setOf(topic)).assert().isEqualTo(mapOf(topic to 4))
            }
        }

    @Test
    fun `partitions added to a topic should be seen by a source that was asked for its offsets before`(): Unit =
        runBlocking {
            // A client keeps the metadata of a topic whose offsets it read, and answers with it for minutes.
            val topic = KafkaFixture.newTopic(2, "wow.it.admin")
            KafkaPartitionedSource.create(KafkaFixture.options, OffsetGapPolicy.FAIL, admin = admin).use { source ->
                source.offsets(topic, 0).assert().isEqualTo(PartitionOffsets.of(0, 0))
                KafkaFixture.admin.createPartitions(mapOf(topic to NewPartitions.increaseTo(4))).all().get()
                withTimeout(30.seconds) {
                    while (source.partitions(topic) != listOf(0, 1, 2, 3)) {
                        delay(100)
                    }
                }
            }
        }

    @Test
    fun `the durability of a topic should be its replication factor and min insync replicas`(): Unit = runBlocking {
        // Review A3-15: a single broker gives one replica; the topic's own config is read, else the broker's 1.
        val durable = "wow.it.admin.durable.commands"
        KafkaTopicAdmin.create(KafkaFixture.options, 1, mapOf(KafkaTopicAdmin.MIN_INSYNC_REPLICAS to "1")).use {
            it.create(mapOf(durable to 1))
        }
        val plain = KafkaFixture.newTopic(2, "wow.it.admin")
        val read = admin.durabilityPerTopic(setOf(durable, plain, "wow.it.admin.missing.commands"), 30.seconds)
        read.failures.assert().isEmpty()
        read.durability.assert().isEqualTo(mapOf(durable to TopicDurability(1, 1), plain to TopicDurability(1, 1)))
        read.durability.getValue(durable).survivesOneBroker.assert().isFalse()
        val none = admin.durabilityPerTopic(emptySet(), 30.seconds)
        none.durability.assert().isEmpty()
        none.failures.assert().isEmpty()
    }

    @Test
    fun `a replication factor below one should be refused`() {
        runCatching { KafkaTopicAdmin(KafkaFixture.admin, 0) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `provider transport refuses sending to a missing topic without auto-creating it and reads broker auto-create`():
        Unit = runBlocking {
        val missing = "wow.it.provider.never-created.commands"
        val config = TransportConfig.of(
            "kafka",
            "kafka",
            mapOf("bootstrap-servers" to KafkaFixture.options.bootstrapServers),
        )
        KafkaTransportProvider().open(config).use { transport ->
            val failure = assertThrows<TransportUnavailableException> {
                transport.producer.send(missing, TopicMessage.of("k", byteArrayOf(1), 0))
            }
            failure.message.assert().contains(missing).contains("does not exist")
            // Confirm on the real broker that the topic was NOT auto-created.
            admin.partitions(setOf(missing)).assert().isEmpty()

            // Verify broker auto.create.topics.enable check succeeds cleanly against the real broker.
            val brokerAutoCreate = (transport.admin as KafkaTopicAdmin).autoCreateTopicsEnabled()
            val expected = KafkaFixture.admin.describeCluster().nodes().get().any { node ->
                val resource = ConfigResource(ConfigResource.Type.BROKER, node.idString())
                KafkaFixture.admin.describeConfigs(listOf(resource)).all().get()[resource]
                    ?.get(KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE)?.value()?.trim()
                    .equals("true", ignoreCase = true)
            }
            brokerAutoCreate.assert().isEqualTo(expected)

            // On a single-broker cluster outside dev, checking an existing single-replica command topic refuses startup
            // unless topics.allow-single-replica=true is set (#9261).
            val singleReplicaTopic = KafkaFixture.newTopic(1, "wow.it.provider.commands")
            assertThrows<WowConfigurationException> {
                transport.warnings(setOf(singleReplicaTopic), emptySet(), emptySet())
            }.also { refused ->
                refused.key.assert().isEqualTo("wow.kafka.topics.allow-single-replica")
                refused.message.assert().contains(singleReplicaTopic)
            }
            // Existing single-replica receipts and published state topics warn without refusing startup (#10639).
            val singleReplicaReceipts = KafkaFixture.newTopic(1, "wow.it.provider.receipts")
            val singleReplicaState = KafkaFixture.newTopic(1, "wow.it.provider.order.state")
            val advisoryWarnings = transport.warnings(
                emptySet(),
                setOf(singleReplicaReceipts),
                setOf(singleReplicaState),
            )
            advisoryWarnings.any { singleReplicaReceipts in it }.assert().isTrue()
            advisoryWarnings.any { singleReplicaState in it }.assert().isTrue()
        }
        val overrideConfig = TransportConfig.of(
            "kafka",
            "kafka",
            mapOf(
                "bootstrap-servers" to KafkaFixture.options.bootstrapServers,
                "topics.allow-single-replica" to "true",
            ),
        )
        KafkaTransportProvider().open(overrideConfig).use { transport ->
            val singleReplicaTopic = KafkaFixture.newTopic(1, "wow.it.provider.override.commands")
            val warnings = transport.warnings(setOf(singleReplicaTopic), emptySet(), emptySet())
            warnings.any { singleReplicaTopic in it }.assert().isTrue()
        }
    }
}
