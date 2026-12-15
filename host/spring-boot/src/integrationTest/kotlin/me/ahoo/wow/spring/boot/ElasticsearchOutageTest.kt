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

package me.ahoo.wow.spring.boot

import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.observability.WowMetrics
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.ServerSocket
import java.util.UUID

/** A meter registry to read, for an outage's counted fallbacks. */
@Configuration(proxyBeanMethods = false)
class OutageMeters {
    @Bean
    fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
}

/**
 * The application's Elasticsearch client, built with the library's defaults (no response timeout of its own): a call to
 * a server that does not answer is bounded by the store's `operation-timeout` alone.
 */
@Configuration(proxyBeanMethods = false)
class OutageElasticsearchClient {
    @Bean(destroyMethod = "close")
    fun elasticsearchClient(): Rest5Client =
        Rest5Client.builder(HttpHost.create("http://" + ElasticsearchOutageTest.address)).build()
}

/**
 * Elasticsearch, the account's only snapshot store, out of service mid-run, the account's log on MongoDB: paused (it
 * answers nothing, so each call waits out the store's `operation-timeout`, the client having no timeout of its own) or
 * stopped and started again (a call is refused at once). A type's own snapshot store is on the write path whatever its
 * type, so the node is not ready once it has kept failing. A command that still reaches the node commits, its load
 * replaying the log (each failed load counted, not logged), but its default wait times out; a state read fails,
 * retryable; and once the store is back the node is ready again and the snapshot subscription catches up by itself.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ElasticsearchOutageTest {
    private val run: String = UUID.randomUUID().toString().take(SUFFIX)

    private fun settings(): Array<Pair<String, Any>> = arrayOf(
        "wow.log.partitions" to 2,
        "wow.state-cache.capacity" to 0,
        "wow.stores.mongo.type" to "mongo",
        "wow.stores.mongo.database" to "outage_log_$run",
        "test.mongo.url" to WowContainers.mongoUrl,
        "wow.log.store" to "mongo",
        "wow.stores.es.type" to "elasticsearch",
        "wow.stores.es.index-prefix" to "outage$run",
        "wow.aggregates.[$BANK.account].snapshot.store" to "es",
        "wow.health.stores.down-after" to "PT2S",
        "wow.node.sample-interval" to "PT1S",
        // Longer than the store's bound: a paused store's load fails, and the command commits, before it ends.
        "wow.wait.default-timeout" to "PT6S",
    )

    /**
     * The host the outage is seen from, its store's requests bounded by 2 s. A host's first start creates the store's
     * indexes and waits for their shards, the slowest requests a start makes, which a loaded runner's Elasticsearch may
     * take longer than that to answer (#7689, #7103): a host bounded by the store's default makes them first. The 2 s
     * bound then holds the outage's requests and the reads the second start makes of indexes already there and active,
     * not their creation.
     */
    private val host: Host by lazy {
        startHost(*settings(), sources = SOURCES).close()
        startHost(*settings(), "wow.stores.es.operation-timeout" to "PT2S", sources = SOURCES)
    }

    @AfterAll
    fun close() {
        host.close()
        elasticsearch.stop()
    }

    @Test
    fun `the only snapshot store paused should take the node out of service until it is back`() {
        outage(
            stop = { elasticsearch.dockerClient.pauseContainerCmd(elasticsearch.containerId).exec() },
            start = { elasticsearch.dockerClient.unpauseContainerCmd(elasticsearch.containerId).exec() },
        )
    }

    @Test
    fun `the only snapshot store stopped and started again should take the node out of service until it is back`() {
        outage(
            stop = { elasticsearch.dockerClient.stopContainerCmd(elasticsearch.containerId).exec() },
            start = { elasticsearch.dockerClient.startContainerCmd(elasticsearch.containerId).exec() },
        )
    }

    /** The outage [stop] begins and [start] ends, seen from a command, the node's health and a state read. */
    private fun outage(stop: () -> Unit, start: () -> Unit) {
        val opened = host.post("/bank/account/open-account", """{"owner":"olga"}""")
        opened.status.assert().isEqualTo(OK)
        val id = checkNotNull(opened.body)["ref"]["id"].asString()
        host.post("/bank/account/$id/deposit", """{"amount":1}""").status.assert().isEqualTo(OK)
        eventually { readiness() == HealthStatus.UP }
        val fallbacks = loadFallbacks()

        stop()
        try {
            // 1. A command still commits: its load replays the log. Its default wait, for the snapshot, times out.
            val deposited = host.post("/bank/account/$id/deposit", """{"amount":2}""")
            deposited.status.assert().describedAs(deposited.body.toString()).isEqualTo(TIMED_OUT)
            checkNotNull(deposited.body)["code"].asString().assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            checkNotNull(
                deposited.body
            )["result"]["version"].asInt().assert().describedAs(deposited.body.toString()).isEqualTo(3)
            checkNotNull(deposited.body)["result"]["hop"]["stage"].asString().assert().isEqualTo("committed")
            // Its load's failure is counted, not logged at every miss.
            loadFallbacks().assert().isGreaterThan(fallbacks)
            // 2. The store is on the write path: once it has kept failing, the node is not ready.
            eventually { readiness() == HealthStatus.DOWN }
            host.context.getBean(NodeHealth::class.java).readiness().components
                .single { it.name == "stores" }.components.single { it.name == "store:es" }.status
                .assert().isEqualTo(HealthStatus.DOWN)
            // 3. A state read fails with the store, retryable.
            val state = host.get("/bank/account/$id/state")
            state.status.assert().isEqualTo(UNAVAILABLE)
            checkNotNull(state.body)["code"].asString().assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
        } finally {
            start()
        }

        // 4. Back, the node is ready again, the snapshot subscription catches up, and the default wait ends there.
        eventually { readiness() == HealthStatus.UP }
        eventually { host.get("/bank/account/$id/state").body?.get("state")?.get("balance")?.asLong() == 3L }
        val after = host.post("/bank/account/$id/deposit", """{"amount":1}""")
        after.status.assert().isEqualTo(OK)
        checkNotNull(after.body)["hop"]["subscription"].asString().assert().isEqualTo("wow.snapshot")
        checkNotNull(host.get("/bank/account/$id/state").body)["state"]["balance"].asLong().assert().isEqualTo(4L)
    }

    private fun loadFallbacks(): Double =
        host.context.getBean(MeterRegistry::class.java).find(WowMetrics.STORE_FALLBACKS.name)
            .tags(WowMetrics.CAPABILITY, ObservedEvent.StoreFellBack.Capability.SNAPSHOT_LOAD.value)
            .counters().sumOf { it.count() }

    private fun readiness(): HealthStatus = host.context.getBean(NodeHealth::class.java).readiness().status

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not reached in time." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    companion object {
        /**
         * The test's own Elasticsearch, its HTTP port bound to a fixed host port so that the client's address holds
         * once the container is started again; the transport port, which nothing here reads, stays Docker's to assign.
         */
        private val elasticsearch = WowContainers.newElasticsearch().apply {
            portBindings = listOf("${ServerSocket(0).use { it.localPort }}:9200")
            start()
        }

        /** The address of the test's own Elasticsearch, which it pauses and stops. */
        val address: String get() = elasticsearch.httpHostAddress
        private val SOURCES = listOf(
            HostTestApp::class.java,
            OutageElasticsearchClient::class.java,
            OutageMeters::class.java,
            MongoClientConfiguration::class.java,
        )
        private const val OK = 200
        private const val UNAVAILABLE = 503
        private const val TIMED_OUT = 504
        private const val SUFFIX = 8
        private const val TIMEOUT_NANOS = 60_000_000_000L
        private const val POLL_MILLIS = 250L
    }
}
