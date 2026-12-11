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

package me.ahoo.wow.tck.containers

import com.github.dockerjava.api.DockerClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.testcontainers.containers.ContainerLaunchException
import org.testcontainers.containers.GenericContainer
import org.testcontainers.kafka.ConfluentKafkaContainer
import org.testcontainers.utility.ResourceReaper

class WowContainersTest {
    @Test
    fun `mongo image tag should match the configured MongoDB 8 release`() {
        WowContainers.MONGO_IMAGE.assert().isEqualTo("mongo:8.0.38")
    }

    @Test
    fun `shared container image tags should be non-blank`() {
        listOf(
            WowContainers.POSTGRES_IMAGE,
            WowContainers.MONGO_IMAGE,
            WowContainers.KAFKA_IMAGE,
            WowContainers.CLICKHOUSE_IMAGE,
            WowContainers.ELASTICSEARCH_IMAGE,
        ).assert().allMatch { it.isNotBlank() && ':' in it }
    }

    @Test
    fun `newKafka should configure startup retries for transient exit 126`() {
        val kafka = WowContainers.newKafka()
        val field = GenericContainer::class.java.getDeclaredField("startupAttempts")
        field.isAccessible = true
        field.getInt(kafka).assert().isEqualTo(3)
    }

    @Test
    fun `formatFailedStartupLogs should format non-empty attempts and keep the tail when truncated`() {
        WowContainers.formatFailedStartupLogs(listOf("", "   ")).assert().isEmpty()

        val formatted =
            WowContainers.formatFailedStartupLogs(
                listOf("sh: 1: /tmp/testcontainers_start.sh: Text file busy", "   ", "attempt 2 error"),
            )
        formatted.assert().contains("Kafka container logs (attempt 1):")
        formatted.assert().contains("Text file busy")
        formatted.assert().contains("Kafka container logs (attempt 2):")
        formatted.assert().contains("attempt 2 error")

        val longLog = "a".repeat(20) + "TAIL_ERROR"
        val truncated = WowContainers.formatFailedStartupLogs(listOf(longLog), maxCharsPerAttempt = 10)
        truncated.assert().contains("...(truncated)")
        truncated.assert().endsWith("TAIL_ERROR")
    }

    @Test
    fun `newKafka start should capture logs from failed attempts and attach them to ContainerLaunchException`() {
        withMockedResourceReaper { reaper ->
            val kafka = spiedKafka()
            every { kafka.logs } returnsMany
                listOf(
                    "  sh: 1: /tmp/testcontainers_start.sh: Text file busy\n",
                    "broker boot failed on attempt 2",
                )
            val rootCause = ContainerLaunchException("Container startup failed for image ${WowContainers.KAFKA_IMAGE}")
            every { kafka["doStart"]() } answers {
                setField(kafka, "containerId", "kafka-attempt-1")
                kafka.stop()
                setField(kafka, "containerId", "kafka-attempt-2")
                kafka.stop()
                throw rootCause
            }

            val thrown = runCatching { kafka.start() }.exceptionOrNull()
            thrown.assert()
                .isInstanceOf(ContainerLaunchException::class.java)
                .isNotSameAs(rootCause)
                .hasCause(rootCause)
                .hasMessageContaining("Container startup failed for image ${WowContainers.KAFKA_IMAGE}")
                .hasMessageContaining(
                    "Kafka container logs (attempt 1):\nsh: 1: /tmp/testcontainers_start.sh: Text file busy",
                )
                .hasMessageContaining("Kafka container logs (attempt 2):\nbroker boot failed on attempt 2")
            kafka.containerId.assert().isNull()
            verifyStopped(reaper, "kafka-attempt-1")
            verifyStopped(reaper, "kafka-attempt-2")

            setField(kafka, "containerId", "kafka-after-failure")
            kafka.stop()
            kafka.containerId.assert().isNull()
            verify(exactly = 2) { kafka.logs }
            verifyStopped(reaper, "kafka-after-failure")
        }
    }

    @Test
    fun `newKafka start should rethrow original exception when failed attempts yield no usable logs`() {
        withMockedResourceReaper { reaper ->
            val kafka = spiedKafka()
            every { kafka.logs } returns "   \n\t  " andThenThrows IllegalStateException("docker logs unavailable")
            val original = ContainerLaunchException("Container startup failed without logs")
            every { kafka["doStart"]() } answers {
                kafka.stop()
                setField(kafka, "containerId", "kafka-blank")
                kafka.stop()
                setField(kafka, "containerId", "kafka-log-error")
                kafka.stop()
                throw original
            }

            val thrown = runCatching { kafka.start() }.exceptionOrNull()
            thrown.assert().isSameAs(original)
            kafka.containerId.assert().isNull()
            verify(exactly = 2) { kafka.logs }
            verifyStopped(reaper, "kafka-blank")
            verifyStopped(reaper, "kafka-log-error")
        }
    }

    @Test
    fun `newKafka start should recover after a failed retry and clear captured logs for subsequent starts`() {
        withMockedResourceReaper { reaper ->
            val kafka = spiedKafka()
            every { kafka.logs } returns "transient exit 126 on attempt 1"
            val subsequentFailure = ContainerLaunchException("Container startup failed on second start")
            var invocations = 0
            every { kafka["doStart"]() } answers {
                invocations += 1
                if (invocations == 1) {
                    setField(kafka, "containerId", "kafka-retry-1")
                    kafka.stop()
                    setField(kafka, "containerId", "kafka-running")
                } else {
                    throw subsequentFailure
                }
            }

            kafka.start()
            kafka.containerId.assert().isEqualTo("kafka-running")
            verifyStopped(reaper, "kafka-retry-1")

            kafka.stop()
            kafka.containerId.assert().isNull()
            verifyStopped(reaper, "kafka-running")
            verify(exactly = 1) { kafka.logs }

            val thrown = runCatching { kafka.start() }.exceptionOrNull()
            thrown.assert().isSameAs(subsequentFailure)
        }
    }

    @Suppress("DEPRECATION") // GenericContainer.stop() delegates to the deprecated two-arg ResourceReaper overload.
    private fun verifyStopped(
        reaper: ResourceReaper,
        containerId: String,
    ) {
        verify(exactly = 1) { reaper.stopAndRemoveContainer(containerId, WowContainers.KAFKA_IMAGE) }
    }

    private fun spiedKafka(dockerClient: DockerClient = mockk(relaxed = true)): ConfluentKafkaContainer {
        val kafka = spyk(WowContainers.newKafka(), recordPrivateCalls = true)
        setField(kafka, "dockerClient", dockerClient)
        every { kafka.dockerImageName } returns WowContainers.KAFKA_IMAGE
        return kafka
    }

    private fun setField(
        target: Any,
        name: String,
        value: Any?,
    ) {
        val field = GenericContainer::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private inline fun withMockedResourceReaper(block: (ResourceReaper) -> Unit) {
        val reaper = mockk<ResourceReaper>(relaxed = true)
        mockkStatic(ResourceReaper::class)
        try {
            every { ResourceReaper.instance() } returns reaper
            block(reaper)
        } finally {
            unmockkStatic(ResourceReaper::class)
        }
    }
}
