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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.TransportConfig
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.Config
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.admin.DescribeClusterResult
import org.apache.kafka.clients.admin.DescribeConfigsResult
import org.apache.kafka.clients.admin.DescribeFeaturesResult
import org.apache.kafka.clients.admin.FeatureMetadata
import org.apache.kafka.clients.admin.FinalizedVersionRange
import org.apache.kafka.clients.admin.SupportedVersionRange
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.errors.ClusterAuthorizationException
import org.apache.kafka.common.errors.DisconnectException
import org.apache.kafka.common.errors.UnsupportedVersionException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

class KafkaServerVersionTest {
    private fun captureLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(KafkaServerVersion::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            runBlocking { block() }
            appender.list.toList()
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
    }

    private fun <T> failedFuture(cause: Throwable): KafkaFuture<T> = mockk {
        every { get() } throws ExecutionException(cause)
    }

    @Test
    fun `parse and fromMetadataVersionLevel handle IBP strings, feature levels, and invalid inputs`() {
        KafkaServerVersion.parse("3.4").assert().isEqualTo(KafkaServerVersion.Parsed(3, 4))
        KafkaServerVersion.parse("3.4-IV0").assert().isEqualTo(KafkaServerVersion.Parsed(3, 4))
        KafkaServerVersion.parse("2.8").assert().isEqualTo(KafkaServerVersion.Parsed(2, 8))
        KafkaServerVersion.parse("2.8-IV1").assert().isEqualTo(KafkaServerVersion.Parsed(2, 8))
        KafkaServerVersion.parse("2.7-IV2").assert().isEqualTo(KafkaServerVersion.Parsed(2, 7))
        KafkaServerVersion.parse("2.8.2-rc1").assert().isEqualTo(KafkaServerVersion.Parsed(2, 8))
        KafkaServerVersion.parse("4.0+").assert().isEqualTo(KafkaServerVersion.Parsed(4, 0))

        KafkaServerVersion.parse(null).assert().isNull()
        KafkaServerVersion.parse("").assert().isNull()
        KafkaServerVersion.parse("   ").assert().isNull()
        KafkaServerVersion.parse("3").assert().isNull()
        KafkaServerVersion.parse("unknown").assert().isNull()
        KafkaServerVersion.parse("99999999999999999999.0").assert().isNull()
        KafkaServerVersion.parse("2.99999999999999999999").assert().isNull()

        KafkaServerVersion.fromMetadataVersionLevel(0).assert().isNull()
        KafkaServerVersion.fromMetadataVersionLevel(-1).assert().isNull()
        KafkaServerVersion.fromMetadataVersionLevel(1).assert().isEqualTo("3.0")
        KafkaServerVersion.fromMetadataVersionLevel(2).assert().isEqualTo("3.1")
        KafkaServerVersion.fromMetadataVersionLevel(4).assert().isEqualTo("3.2")
        KafkaServerVersion.fromMetadataVersionLevel(7).assert().isEqualTo("3.3")
        KafkaServerVersion.fromMetadataVersionLevel(8).assert().isEqualTo("3.4")
        KafkaServerVersion.fromMetadataVersionLevel(10).assert().isEqualTo("3.5")
        KafkaServerVersion.fromMetadataVersionLevel(14).assert().isEqualTo("3.6")
        KafkaServerVersion.fromMetadataVersionLevel(19).assert().isEqualTo("3.7")
        KafkaServerVersion.fromMetadataVersionLevel(20).assert().isEqualTo("3.8")
        KafkaServerVersion.fromMetadataVersionLevel(21).assert().isEqualTo("3.9")
        KafkaServerVersion.fromMetadataVersionLevel(22).assert().isEqualTo("4.0+")
    }

    @Test
    fun `isSupported checks documented minimum Kafka 3_4`() {
        KafkaServerVersion.isSupported(KafkaServerVersion.Parsed(2, 8)).assert().isFalse()
        KafkaServerVersion.isSupported(KafkaServerVersion.Parsed(3, 0)).assert().isFalse()
        KafkaServerVersion.isSupported(KafkaServerVersion.Parsed(3, 3)).assert().isFalse()
        KafkaServerVersion.isSupported(KafkaServerVersion.Parsed(3, 4)).assert().isTrue()
        KafkaServerVersion.isSupported(KafkaServerVersion.Parsed(3, 5)).assert().isTrue()
        KafkaServerVersion.isSupported(KafkaServerVersion.Parsed(4, 0)).assert().isTrue()
    }

    @Test
    fun `check warns below minimum, returns null for supported or degraded reads, and rethrows cancellation`() {
        runBlocking {
            val warning = KafkaServerVersion.check { "3.3-IV3" }
            warning.assert().isNotNull()
            checkNotNull(warning).assert().contains("Kafka").contains("3.3-IV3").contains("3.4")
                .contains("older brokers are not tested")
        }

        val supportedEvents = captureLogs {
            KafkaServerVersion.check { "3.4" }.assert().isNull()
            KafkaServerVersion.check { "3.4-IV0" }.assert().isNull()
            KafkaServerVersion.check { "4.0+" }.assert().isNull()
        }
        supportedEvents.count { it.level == Level.DEBUG && "supported version" in it.formattedMessage }
            .assert().isEqualTo(3)

        val degradedEvents = captureLogs {
            KafkaServerVersion.check { "unrecognized" }.assert().isNull()
            KafkaServerVersion.check { null }.assert().isNull()
            KafkaServerVersion.check { throw ClusterAuthorizationException("denied") }.assert().isNull()
            KafkaServerVersion.check(timeout = 50.milliseconds) { awaitCancellation() }.assert().isNull()
        }
        degradedEvents.count { it.level == Level.DEBUG }.assert().isEqualTo(4)

        assertThrows<CancellationException> {
            runBlocking { KafkaServerVersion.check { throw CancellationException("shutdown") } }
        }.message.assert().isEqualTo("shutdown")
    }

    @Test
    fun `KafkaTopicAdmin brokerVersion reads finalized and supported metadata_version features`(): Unit = runBlocking {
        val finalizedMeta = mockk<FeatureMetadata> {
            every { finalizedFeatures() } returns mapOf(
                KafkaServerVersion.METADATA_VERSION_FEATURE to FinalizedVersionRange(8, 8),
            )
        }
        val finalizedFeaturesResult = mockk<DescribeFeaturesResult> {
            every { featureMetadata() } returns KafkaFuture.completedFuture(finalizedMeta)
        }
        val kraftAdmin = mockk<Admin> {
            every { describeFeatures() } returns finalizedFeaturesResult
        }
        KafkaTopicAdmin(kraftAdmin, dispatcher = Dispatchers.Unconfined).brokerVersion().assert().isEqualTo("3.4")

        val supportedMeta = mockk<FeatureMetadata> {
            every { finalizedFeatures() } returns emptyMap()
            every { supportedFeatures() } returns mapOf(
                KafkaServerVersion.METADATA_VERSION_FEATURE to SupportedVersionRange(1, 19),
            )
        }
        val supportedFeaturesResult = mockk<DescribeFeaturesResult> {
            every { featureMetadata() } returns KafkaFuture.completedFuture(supportedMeta)
        }
        val supportedAdmin = mockk<Admin> {
            every { describeFeatures() } returns supportedFeaturesResult
        }
        KafkaTopicAdmin(supportedAdmin, dispatcher = Dispatchers.Unconfined).brokerVersion()
            .assert().isEqualTo("3.7")
    }

    @Test
    fun `KafkaTopicAdmin brokerVersion falls back to broker IBP config and translates failures`(): Unit = runBlocking {
        val node = Node(1, "broker-1", 9092)
        val resource = ConfigResource(ConfigResource.Type.BROKER, "1")
        val clusterResult = mockk<DescribeClusterResult> {
            every { nodes() } returns KafkaFuture.completedFuture(listOf(node))
        }
        val configsResult = mockk<DescribeConfigsResult> {
            every { all() } returns KafkaFuture.completedFuture(
                mapOf(
                    resource to Config(
                        listOf(ConfigEntry(KafkaServerVersion.INTER_BROKER_PROTOCOL_VERSION, "2.7-IV2")),
                    ),
                ),
            )
        }
        val unsupportedFeaturesResult = mockk<DescribeFeaturesResult> {
            every { featureMetadata() } returns failedFuture(UnsupportedVersionException("old broker"))
        }
        val zkAdmin = mockk<Admin> {
            every { describeFeatures() } returns unsupportedFeaturesResult
            every { describeCluster() } returns clusterResult
            every { describeConfigs(listOf(resource)) } returns configsResult
        }
        KafkaTopicAdmin(zkAdmin, dispatcher = Dispatchers.Unconfined).brokerVersion().assert().isEqualTo("2.7-IV2")

        val emptyMeta = mockk<FeatureMetadata> {
            every { finalizedFeatures() } returns emptyMap()
            every { supportedFeatures() } returns emptyMap()
        }
        val emptyAdmin = mockk<Admin> {
            every { describeFeatures() } returns mockk {
                every { featureMetadata() } returns KafkaFuture.completedFuture(emptyMeta)
            }
            every { describeCluster() } returns mockk {
                every { nodes() } returns KafkaFuture.completedFuture(emptyList())
            }
        }
        KafkaTopicAdmin(emptyAdmin, dispatcher = Dispatchers.Unconfined).brokerVersion().assert().isNull()

        val failingClusterAdmin = mockk<Admin> {
            every { describeFeatures() } returns unsupportedFeaturesResult
            every { describeCluster() } returns mockk {
                every { nodes() } returns failedFuture(DisconnectException("lost"))
            }
        }
        assertThrows<TransportUnavailableException> {
            KafkaTopicAdmin(failingClusterAdmin, dispatcher = Dispatchers.Unconfined).brokerVersion()
        }

        val failingConfigsAdmin = mockk<Admin> {
            every { describeFeatures() } returns unsupportedFeaturesResult
            every { describeCluster() } returns clusterResult
            every { describeConfigs(listOf(resource)) } returns mockk {
                every { all() } returns failedFuture(DisconnectException("lost"))
            }
        }
        assertThrows<TransportUnavailableException> {
            KafkaTopicAdmin(failingConfigsAdmin, dispatcher = Dispatchers.Unconfined).brokerVersion()
        }
    }

    @Test
    fun `a failed describeFeatures is thrown and reported when the fallback names no version`(): Unit = runBlocking {
        val resource = ConfigResource(ConfigResource.Type.BROKER, "1")
        val refusedFeatures = mockk<DescribeFeaturesResult> {
            every { featureMetadata() } returns failedFuture(ClusterAuthorizationException("secret-broker-acl"))
        }
        val withoutBrokers = mockk<Admin> {
            every { describeFeatures() } returns refusedFeatures
            every { describeCluster() } returns mockk {
                every { nodes() } returns KafkaFuture.completedFuture(emptyList())
            }
        }
        val withoutProtocolVersion = mockk<Admin> {
            every { describeFeatures() } returns refusedFeatures
            every { describeCluster() } returns mockk {
                every { nodes() } returns KafkaFuture.completedFuture(listOf(Node(1, "broker-1", 9092)))
            }
            every { describeConfigs(listOf(resource)) } returns mockk {
                every { all() } returns KafkaFuture.completedFuture(mapOf(resource to Config(emptyList())))
            }
        }
        listOf(withoutBrokers, withoutProtocolVersion).forEach { client ->
            val admin = KafkaTopicAdmin(client, dispatcher = Dispatchers.Unconfined)
            assertThrows<TransportUnavailableException> { admin.brokerVersion() }

            val seen = mutableListOf<ObservedEvent>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    seen += event
                }
            }
            KafkaServerVersion.check(observer = observer) { admin.brokerVersion() }.assert().isNull()
            seen.assert().containsExactly(
                NodeStepFailed(
                    NodeStepFailed.Step.SERVER_VERSION,
                    KafkaTransportProvider.TYPE,
                    TransportUnavailableException::class.java.name,
                ),
            )
        }
    }

    @Test
    fun `KafkaTopicTransport warnings probes broker version once and warns even in development`(): Unit = runBlocking {
        val provider = KafkaTransportProvider()
        val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
            coEvery { brokerVersion() } returns "3.3-IV0"
        }
        val config = TransportConfig.of(
            name = KafkaTransportProvider.TYPE,
            type = KafkaTransportProvider.TYPE,
            options = mapOf("bootstrap-servers" to "localhost:9092"),
            development = true,
        )
        val transport = provider.open(
            config = config,
            producerOf = { _, _ -> mockk(relaxed = true) },
            adminOf = { _, _, _ -> admin },
            sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
        )
        val first = transport.warnings(emptySet(), emptySet(), emptySet())
        first.size.assert().isEqualTo(1)
        first.single().assert().contains("3.3-IV0").contains("3.4")

        // Second call does not re-probe or repeat the version warning.
        val second = transport.warnings(emptySet(), emptySet(), emptySet())
        second.assert().isEmpty()
        coVerify(exactly = 1) { admin.brokerVersion() }
        transport.close()

        val guard = AtomicBoolean(false)
        KafkaServerVersion.checkOnce(guard) { "3.3" }.assert().isNotNull()
        KafkaServerVersion.checkOnce(guard) { "3.2" }.assert().isNull()
    }

    @Test
    fun `failing broker version probe via KafkaTransportProvider emits NodeStepFailed with class name only`(): Unit =
        runBlocking {
            val seen = mutableListOf<NodeStepFailed>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is NodeStepFailed) seen += event
                }
            }
            val admin = mockk<KafkaTopicAdmin>(relaxed = true) {
                coEvery { brokerVersion() } throws ClusterAuthorizationException("secret-broker-acl")
            }
            val config = TransportConfig.of(
                name = KafkaTransportProvider.TYPE,
                type = KafkaTransportProvider.TYPE,
                options = mapOf("bootstrap-servers" to "localhost:9092"),
                development = true,
                observer = observer,
            )
            val transport = KafkaTransportProvider().open(
                config = config,
                producerOf = { _, _ -> mockk(relaxed = true) },
                adminOf = { _, _, _ -> admin },
                sourceOf = { _, _, _, _ -> mockk(relaxed = true) },
            )
            try {
                transport.warnings(emptySet(), emptySet(), emptySet()).assert().isEmpty()
            } finally {
                transport.close()
            }
            seen.assert().containsExactly(
                NodeStepFailed(
                    NodeStepFailed.Step.SERVER_VERSION,
                    KafkaTransportProvider.TYPE,
                    ClusterAuthorizationException::class.java.name,
                ),
            )
        }
}
