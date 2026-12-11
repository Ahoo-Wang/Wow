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

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.transport.TransportConfig
import org.apache.kafka.clients.admin.Admin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The Kafka transport refuses settings that break its guarantees, naming the option's key (#7032, #7807). */
class KafkaOptionRefusalTest {
    private fun config(vararg options: Pair<String, String>) = TransportConfig.of(
        "kafka",
        "kafka",
        mapOf("bootstrap-servers" to "localhost:9092") + options.toMap(),
    )

    @Test
    fun `a poll timeout that is not positive should be refused naming its key`() {
        val failure = assertThrows<WowConfigurationException> {
            KafkaTransportProvider.options(config("poll-timeout" to "0s"))
        }
        failure.key.assert().endsWith("poll-timeout")
    }

    @Test
    fun `a custom partitioner or ignoring keys should be refused naming its key`() {
        val partitioner = assertThrows<WowConfigurationException> {
            KafkaTransportProvider.options(
                config("properties.partitioner.class" to "org.apache.kafka.clients.producer.RoundRobinPartitioner"),
            )
        }
        partitioner.key.assert().isEqualTo("wow.kafka.properties.partitioner.class")
        assertThrows<IllegalArgumentException> {
            KafkaOptions("localhost:9092", mapOf("partitioner.class" to "com.example.Custom"))
        }

        val ignoreKeys = assertThrows<WowConfigurationException> {
            KafkaTransportProvider.options(config("properties.partitioner.ignore.keys" to "true"))
        }
        ignoreKeys.key.assert().isEqualTo("wow.kafka.properties.partitioner.ignore.keys")
        assertThrows<IllegalArgumentException> {
            KafkaOptions("localhost:9092", mapOf("partitioner.ignore.keys" to "true"))
        }

        // Explicitly setting partitioner.ignore.keys=false keeps default key-based partitioning.
        KafkaTransportProvider.options(config("properties.partitioner.ignore.keys" to "false"))
            .properties["partitioner.ignore.keys"].assert().isEqualTo("false")
    }

    @Test
    fun `a transactional id should be refused naming its key`() {
        val failure = assertThrows<WowConfigurationException> {
            KafkaTransportProvider.options(config("properties.transactional.id" to "tx-1"))
        }
        failure.key.assert().isEqualTo("wow.kafka.properties.transactional.id")
        assertThrows<IllegalArgumentException> {
            KafkaOptions("localhost:9092", mapOf("transactional.id" to "tx-1"))
        }
    }

    @Test
    fun `a compacting cleanup policy in topics configs should be refused naming its key`() {
        for (policy in listOf("compact", "COMPACT", "delete,compact", "compact, delete")) {
            val failure = assertThrows<WowConfigurationException> {
                KafkaTransportProvider.creationConfigs(config("topics.configs.cleanup.policy" to policy))
            }
            failure.key.assert().isEqualTo("wow.kafka.topics.configs.cleanup.policy")
            failure.value.assert().isEqualTo(policy)
        }
        assertThrows<IllegalArgumentException> {
            KafkaTopicAdmin(mockk<Admin>(relaxed = true), configs = mapOf("cleanup.policy" to "compact"))
        }

        // delete alone does not compact command or receipts topics.
        KafkaTransportProvider.creationConfigs(config("topics.configs.cleanup.policy" to "delete"))["cleanup.policy"]
            .assert().isEqualTo("delete")
    }

    @Test
    fun `min-insync-replicas of zero or less should be refused naming its key`() {
        for (value in listOf("0", "-1")) {
            val failure = assertThrows<WowConfigurationException> {
                KafkaTransportProvider.durability(config("topics.min-insync-replicas" to value))
            }
            failure.key.assert().isEqualTo("wow.kafka.topics.min-insync-replicas")
        }
        for (value in listOf("0", "-2")) {
            val failure = assertThrows<WowConfigurationException> {
                KafkaTransportProvider.durability(config("topics.configs.min.insync.replicas" to value))
            }
            failure.key.assert().isEqualTo("wow.kafka.topics.configs.min.insync.replicas")
            failure.value.assert().isEqualTo(value.toInt())
        }
        val secret = "s3cret-credential-value"
        val unparseable = assertThrows<WowConfigurationException> {
            KafkaTransportProvider.durability(config("topics.configs.min.insync.replicas" to secret))
        }
        unparseable.key.assert().isEqualTo("wow.kafka.topics.configs.min.insync.replicas")
        unparseable.value.assert().isNull()
        unparseable.message.assert()
            .contains("cannot be parsed as a positive integer; the value is not shown, as it may hold a credential.")
            .doesNotContain(secret)
    }

    @Test
    fun `offset-gap description should cover command and receipts topics as well`() {
        KafkaTransportProvider.OFFSET_GAP.description.assert()
            .contains("command")
            .contains("receipts")
    }
}
