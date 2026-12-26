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
import com.github.dockerjava.api.command.InspectContainerResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.Container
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
    fun `imageOverride should fall back to default when unset or blank and trim configured values`() {
        val property = "wow-test.unit.image.override"
        System.clearProperty(property)
        try {
            WowContainers.imageOverride(property, "postgres:17-alpine").assert().isEqualTo("postgres:17-alpine")
            System.setProperty(property, "   ")
            WowContainers.imageOverride(property, "postgres:17-alpine").assert().isEqualTo("postgres:17-alpine")
            System.setProperty(property, " postgres:15-alpine ")
            WowContainers.imageOverride(property, "postgres:17-alpine").assert().isEqualTo("postgres:15-alpine")
        } finally {
            System.clearProperty(property)
        }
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

    @Test
    fun `nonDirectReplicaSetUrl accepts only non-direct replica-set URLs (#8909)`() {
        WowContainers.nonDirectReplicaSetUrl(null).assert().isNull()
        WowContainers.nonDirectReplicaSetUrl("   ").assert().isNull()
        WowContainers.nonDirectReplicaSetUrl("mongodb://localhost:27017/test").assert().isNull()
        WowContainers.nonDirectReplicaSetUrl("mongodb://localhost:27017/?replicaSet=rs0&directConnection=true")
            .assert().isNull()
        WowContainers.nonDirectReplicaSetUrl("mongodb://localhost:27101,localhost:27102/?replicaSet=rs0")
            .assert().isEqualTo("mongodb://localhost:27101,localhost:27102/?replicaSet=rs0")
    }

    @Test
    fun `startMongoReplicaSet retries transient failures, stops failed containers, and fails after max attempts (#8909)`() {
        val ports = ArrayDeque(listOf(31001, 31002))
        val first = mockk<WowContainers.MongoReplicaSetContainer>(relaxed = true)
        val second = mockk<WowContainers.MongoReplicaSetContainer>(relaxed = true)
        every { first.start() } throws RuntimeException("port collision")
        every { second.start() } returns Unit

        val started = WowContainers.startMongoReplicaSet(
            pickPort = { ports.removeFirst() },
            create = { port -> if (port == 31001) first else second },
        )
        started.container.assert().isSameAs(second)
        started.url.assert().isEqualTo("mongodb://localhost:31002/?replicaSet=rs0")
        verify(exactly = 1) { first.stop() }
        verify(exactly = 0) { second.stop() }

        // Default port picker allocates an available local port.
        val picked = mutableListOf<Int>()
        val ok = mockk<WowContainers.MongoReplicaSetContainer>(relaxed = true)
        val withDefaultPort = WowContainers.startMongoReplicaSet(
            create = { port ->
                picked += port
                ok
            },
        )
        picked.single().assert().isGreaterThan(0)
        withDefaultPort.url.assert().isEqualTo("mongodb://localhost:${picked.single()}/?replicaSet=rs0")

        val failing = mockk<WowContainers.MongoReplicaSetContainer>(relaxed = true)
        val cause = RuntimeException("docker down")
        every { failing.start() } throws cause
        val error = assertThrows<IllegalStateException> {
            WowContainers.startMongoReplicaSet(pickPort = { 31003 }, create = { failing })
        }
        error.cause.assert().isSameAs(cause)
        verify(exactly = 3) { failing.stop() }
    }

    @Test
    fun `MongoReplicaSetContainer initiates rs0 on startup and fails cleanly when mongosh exits non-zero (#8909)`() {
        val container = spyk(WowContainers.MongoReplicaSetContainer(WowContainers.MONGO_IMAGE, 31004))
        val info = mockk<InspectContainerResponse>()
        val ok = mockk<Container.ExecResult>()
        every { ok.exitCode } returns 0
        every { container.execInContainer("mongosh", "--quiet", "--port", "31004", "--eval", any()) } returns ok

        container.containerIsStarted(info)
        verify(exactly = 1) { container.execInContainer("mongosh", "--quiet", "--port", "31004", "--eval", any()) }

        val failed = mockk<Container.ExecResult>()
        every { failed.exitCode } returns 1
        every { failed.stdout } returns "out"
        every { failed.stderr } returns "err"
        every { container.execInContainer("mongosh", "--quiet", "--port", "31004", "--eval", any()) } returns failed

        assertThrows<ContainerLaunchException> {
            container.containerIsStarted(info)
        }.message.assert().contains("31004").contains("exit=1").contains("out").contains("err")
    }

    @Test
    fun `ClickHouseCluster defines two_shards and one_shard XML and awaits cluster readiness`() {
        val xml = ClickHouseCluster.clusterXml("user&1", "p<a>s")
        xml.assert()
            .contains("<two_shards>")
            .contains("<host>ch1</host>")
            .contains("<host>ch2</host>")
            .contains("<one_shard><shard><replica><host>ch2</host>")
            .contains("<user>user&amp;1</user><password>p&lt;a&gt;s</password>")

        val first = mockk<org.testcontainers.clickhouse.ClickHouseContainer>(relaxed = true)
        val second = mockk<org.testcontainers.clickhouse.ClickHouseContainer>(relaxed = true)
        val network = mockk<org.testcontainers.containers.Network>(relaxed = true)
        val seenAliases = mutableListOf<String>()
        var attempts = 0
        val cluster = ClickHouseCluster.start(
            createNetwork = { network },
            createNode = { _, alias ->
                seenAliases += alias
                if (alias == "ch1") first else second
            },
            startBoth = { _, _ -> },
            query = { _, sql ->
                if ("cluster('two_shards'" in sql) {
                    attempts += 1
                    if (attempts == 1) "1\n" else "2\n"
                } else {
                    ""
                }
            },
            sleep = {},
        )
        seenAliases.assert().containsExactly("ch1", "ch2")
        cluster.first.assert().isSameAs(first)
        cluster.second.assert().isSameAs(second)
        cluster.network.assert().isSameAs(network)
        attempts.assert().isEqualTo(2)
    }

    @Test
    fun `ClickHouseCluster default node factory configures ch1 and ch2 and cleans up on startup failure`() {
        val defaultConfigured = ClickHouseCluster.start(
            startBoth = { _, _ -> },
            query = { _, sql -> if ("cluster('two_shards'" in sql) "2\n" else "" },
        )
        defaultConfigured.first.networkAliases.assert().contains("ch1")
        defaultConfigured.second.networkAliases.assert().contains("ch2")
        defaultConfigured.first.network.assert().isSameAs(defaultConfigured.network)

        assertThrows<IllegalStateException> {
            ClickHouseCluster.awaitReady(
                first = defaultConfigured.first,
                second = defaultConfigured.second,
                query = { _, _ -> error("dns not ready") },
                maxAttempts = 2,
            )
        }.message.assert().contains("did not become ready after 2 attempts")

        val failFirst = mockk<org.testcontainers.clickhouse.ClickHouseContainer>(relaxed = true)
        val failSecond = mockk<org.testcontainers.clickhouse.ClickHouseContainer>(relaxed = true)
        val failNetwork = mockk<org.testcontainers.containers.Network>(relaxed = true)
        assertThrows<IllegalStateException> {
            ClickHouseCluster.start(
                createNetwork = { failNetwork },
                createNode = { _, alias -> if (alias == "ch1") failFirst else failSecond },
                startBoth = { _, _ -> error("container boot failed") },
                query = { _, _ -> "2\n" },
                sleep = {},
            )
        }
        verify(exactly = 1) { failFirst.stop() }
        verify(exactly = 1) { failSecond.stop() }
        verify(exactly = 1) { failNetwork.close() }
    }

    @Test
    fun `ClickHouseCluster queryHttp posts authenticated SQL and fails on non-200 status`() {
        var status = 200
        var body = "2\n"
        var seenUser: String? = null
        var seenKey: String? = null
        var seenSql: String? = null
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seenUser = exchange.requestHeaders.getFirst("X-ClickHouse-User")
            seenKey = exchange.requestHeaders.getFirst("X-ClickHouse-Key")
            seenSql = exchange.requestBody.bufferedReader().readText()
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val container = object : org.testcontainers.clickhouse.ClickHouseContainer(WowContainers.CLICKHOUSE_IMAGE) {
                override fun getHttpUrl(): String = "http://127.0.0.1:${server.address.port}/"
                override fun getUsername(): String = "ch_user"
                override fun getPassword(): String = "ch_secret"
            }

            ClickHouseCluster.queryHttp(container, "SELECT 2").assert().isEqualTo("2\n")
            seenUser.assert().isEqualTo("ch_user")
            seenKey.assert().isEqualTo("ch_secret")
            seenSql.assert().isEqualTo("SELECT 2")

            status = 500
            body = "Code: 60. Unknown table"
            assertThrows<IllegalStateException> {
                ClickHouseCluster.queryHttp(container, "SELECT * FROM missing")
            }.message.assert().contains("ClickHouse query failed (500): Code: 60. Unknown table")
        } finally {
            server.stop(0)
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
