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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.TransportConfig
import org.apache.kafka.common.errors.ClusterAuthorizationException
import org.apache.kafka.common.errors.TopicAuthorizationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

/** Verifies [KafkaDurability] reports quiet metadata check failures via [NodeStepFailed] with class name only. */
class KafkaDurabilityStepFailureTest {
    private val seen = mutableListOf<NodeStepFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) seen += event
        }
    }
    private val topicChecks = KafkaDurability(
        replicationFactor = null,
        minInsyncReplicas = null,
        dev = false,
        observer = observer,
    )

    @Test
    fun `KafkaTransportProvider warnings should report TOPIC_DURABILITY failures through TransportConfig observer`(): Unit =
        runBlocking {
            val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
                coEvery { brokerVersion() } returns "3.7"
                coEvery { durabilityPerTopic(setOf("wow.shop.commands"), any()) } throws
                    IOException("secret-broker-ip:9092")
                coEvery { durabilityPerTopic(setOf("wow.shop.order"), any()) } returns PartialDurability(
                    durability = emptyMap(),
                    failures = mapOf("wow.shop.order" to TopicAuthorizationException("secret-topic-acl")),
                )
                coEvery { autoCreateTopicsEnabled() } throws ClusterAuthorizationException("secret-cluster-acl")
            }
            val config = TransportConfig.of(
                name = KafkaTransportProvider.TYPE,
                type = KafkaTransportProvider.TYPE,
                options = mapOf("bootstrap-servers" to "localhost:9092"),
                development = false,
                observer = observer,
            )
            val transport = KafkaTransportProvider().open(
                config = config,
                producerOf = { _, _ -> mockk(relaxed = true) },
                adminOf = { _, _, _ -> admin },
                sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
            )
            try {
                transport.warnings(
                    commandTopics = setOf("wow.shop.commands"),
                    receiptsTopics = emptySet(),
                    publishedTopics = setOf("wow.shop.order"),
                ).assert().isEmpty()
            } finally {
                transport.close()
            }
            seen.assert().containsExactlyInAnyOrder(
                notVerified("wow.shop.commands", IOException::class.java),
                notVerified("wow.shop.order", TopicAuthorizationException::class.java),
                notVerified(KafkaTopicAdmin.AUTO_CREATE_TOPICS_ENABLE, ClusterAuthorizationException::class.java),
            )
        }

    @Test
    fun `KafkaDurability runQuietly should report TimeoutCancellationException with class name only`(): Unit =
        runBlocking {
            topicChecks.checkCommands(setOf("wow.shop.commands"), timeout = 30.milliseconds) { _, _ ->
                awaitCancellation()
            }.assert().isEmpty()
            seen.assert().containsExactly(notVerified("wow.shop.commands", TimeoutCancellationException::class.java))
        }

    @Test
    fun `a failed check of several topics should report each topic by itself`(): Unit = runBlocking {
        val topics = setOf("wow.b.commands", "wow.a.commands")
        topicChecks.checkCommands(topics) { _, _ -> throw IOException("secret-broker-ip:9092") }.assert().isEmpty()
        topicChecks.checkAdvisory(topics, timeout = 30.milliseconds) { _, _ -> awaitCancellation() }.assert().isEmpty()
        seen.assert().containsExactly(
            notVerified("wow.a.commands", IOException::class.java),
            notVerified("wow.b.commands", IOException::class.java),
            notVerified("wow.a.commands", TimeoutCancellationException::class.java),
            notVerified("wow.b.commands", TimeoutCancellationException::class.java),
        )
    }

    @Test
    fun `the caller's own timeout should pass, unreported`() {
        var answered = false
        assertThrows<TimeoutCancellationException> {
            runBlocking {
                withTimeout(30.milliseconds) {
                    topicChecks.checkCommands(setOf("wow.shop.commands")) { _, _ -> awaitCancellation() }
                    answered = true
                }
            }
        }
        answered.assert().isFalse()
        seen.assert().isEmpty()
    }

    @Test
    fun `an error fatal to the JVM should pass, unreported, when an exception wraps it`() {
        assertThrows<OutOfMemoryError> {
            runBlocking {
                topicChecks.checkCommands(setOf("wow.shop.commands")) { _, _ ->
                    throw IOException("boom", OutOfMemoryError("oom"))
                }
            }
        }.message.assert().isEqualTo("oom")
        seen.assert().isEmpty()
    }

    private fun notVerified(target: String, error: Class<out Throwable>): NodeStepFailed =
        NodeStepFailed(NodeStepFailed.Step.TOPIC_DURABILITY, target, error.name)
}
