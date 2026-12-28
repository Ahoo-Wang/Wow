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

package me.ahoo.wow.elasticsearch

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.apache.hc.core5.http.HttpHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class ElasticsearchServerVersionTest {
    private fun captureLogs(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ElasticsearchServerVersion::class.java) as Logger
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

    private fun withInfoServer(versionNumber: String, block: (Rest5Client, AtomicInteger) -> Unit) {
        val infoHits = AtomicInteger(0)
        val body = """
            {
              "name": "node-1",
              "cluster_name": "test-cluster",
              "cluster_uuid": "abc123",
              "version": {
                "number": "$versionNumber",
                "build_flavor": "default",
                "build_type": "tar",
                "build_hash": "deadbeef",
                "build_date": "2026-01-01T00:00:00.000000Z",
                "build_snapshot": false,
                "lucene_version": "10.0.0",
                "minimum_wire_compatibility_version": "8.19.0",
                "minimum_index_compatibility_version": "8.0.0"
              },
              "tagline": "You Know, for Search"
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val emptyJson = "{}".toByteArray(Charsets.UTF_8)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val payload = if (exchange.requestURI.path == "/") {
                infoHits.incrementAndGet()
                body
            } else {
                emptyJson
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("X-Elastic-Product", "Elasticsearch")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        val client = Rest5Client.builder(HttpHost("http", "127.0.0.1", server.address.port)).build()
        try {
            block(client, infoHits)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    fun `parse handles standard, prerelease, snapshot, and invalid strings`() {
        ElasticsearchServerVersion.parse("9.5.6").assert().isEqualTo(ElasticsearchServerVersion.Parsed(9, 5))
        ElasticsearchServerVersion.parse("9.5.0").assert().isEqualTo(ElasticsearchServerVersion.Parsed(9, 5))
        ElasticsearchServerVersion.parse("9.5.0-rc1").assert().isEqualTo(ElasticsearchServerVersion.Parsed(9, 5))
        ElasticsearchServerVersion.parse("9.5.0-SNAPSHOT").assert().isEqualTo(ElasticsearchServerVersion.Parsed(9, 5))
        ElasticsearchServerVersion.parse("9.4.9").assert().isEqualTo(ElasticsearchServerVersion.Parsed(9, 4))
        ElasticsearchServerVersion.parse("8.17.2").assert().isEqualTo(ElasticsearchServerVersion.Parsed(8, 17))
        ElasticsearchServerVersion.parse("10.0.0").assert().isEqualTo(ElasticsearchServerVersion.Parsed(10, 0))

        ElasticsearchServerVersion.parse(null).assert().isNull()
        ElasticsearchServerVersion.parse("").assert().isNull()
        ElasticsearchServerVersion.parse("   ").assert().isNull()
        ElasticsearchServerVersion.parse("9").assert().isNull()
        ElasticsearchServerVersion.parse("unknown").assert().isNull()
        ElasticsearchServerVersion.parse("99999999999999999999.5").assert().isNull()
        ElasticsearchServerVersion.parse("9.99999999999999999999").assert().isNull()
    }

    @Test
    fun `isSupported checks documented minimum Elasticsearch 9_5`() {
        ElasticsearchServerVersion.isSupported(ElasticsearchServerVersion.Parsed(8, 17)).assert().isFalse()
        ElasticsearchServerVersion.isSupported(ElasticsearchServerVersion.Parsed(9, 4)).assert().isFalse()
        ElasticsearchServerVersion.isSupported(ElasticsearchServerVersion.Parsed(9, 5)).assert().isTrue()
        ElasticsearchServerVersion.isSupported(ElasticsearchServerVersion.Parsed(9, 6)).assert().isTrue()
        ElasticsearchServerVersion.isSupported(ElasticsearchServerVersion.Parsed(10, 0)).assert().isTrue()
    }

    @Test
    fun `check warns below minimum, logs debug at or above minimum, degrades on timeout or error, and rethrows cancellation`() {
        val belowEvents = captureLogs {
            ElasticsearchServerVersion.check("search") { "9.4.2" }
        }
        val warnings = belowEvents.filter { it.level == Level.WARN }
        warnings.size.assert().isEqualTo(1)
        warnings.single().formattedMessage.assert()
            .contains("Elasticsearch")
            .contains("search")
            .contains("9.4.2")
            .contains("9.5")

        val supportedEvents = captureLogs {
            ElasticsearchServerVersion.check("search") { "9.5.0" }
            ElasticsearchServerVersion.check("search") { "9.5.6" }
            ElasticsearchServerVersion.check("search") { "9.5.0-rc1" }
        }
        supportedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        supportedEvents.count { it.level == Level.DEBUG && "supported version" in it.formattedMessage }
            .assert().isEqualTo(3)

        val degradedEvents = captureLogs {
            ElasticsearchServerVersion.check("search") { "unrecognized" }
            ElasticsearchServerVersion.check("search") { null }
            ElasticsearchServerVersion.check("search") { throw IOException("connection refused") }
            ElasticsearchServerVersion.check("search", timeout = 50.milliseconds) { awaitCancellation() }
        }
        degradedEvents.filter { it.level == Level.WARN }.assert().isEmpty()
        degradedEvents.count { it.level == Level.DEBUG }.assert().isEqualTo(4)

        assertThrows<CancellationException> {
            runBlocking { ElasticsearchServerVersion.check("search") { throw CancellationException("shutdown") } }
        }.message.assert().isEqualTo("shutdown")
    }

    @Test
    fun `ElasticsearchStore createSchemas, probe, and ElasticsearchEventSink share a single version check`() {
        withInfoServer("9.4.1") { restClient, infoHits ->
            val store = ElasticsearchStore(
                StoreConfig("search", ElasticsearchStoreProvider.TYPE, ddl = Ddl.NONE),
                restClient,
                ElasticsearchNames(),
            )
            store.snapshots("shop")
            store.snapshots("inventory")
            val sink = ElasticsearchEventSinks.of(store).sinkOf("shop", "order")

            val events = captureLogs {
                store.createSchemas()
                sink.prepare()
                store.probe()
            }
            val warnings = events.filter { it.level == Level.WARN }
            warnings.size.assert().isEqualTo(1)
            warnings.single().formattedMessage.assert()
                .contains("search")
                .contains("9.4.1")
                .contains("9.5")
            // 1 hit from createSchemas() (version probe) + 1 hit from explicit probe(); sink.prepare() made 0 extra info calls.
            infoHits.get().assert().isEqualTo(2)
        }

        // Event sink alone (without snapshot createSchemas) also probes version once.
        withInfoServer("9.4.3") { restClient, infoHits ->
            val store = ElasticsearchStore(
                StoreConfig("sink-only", ElasticsearchStoreProvider.TYPE, ddl = Ddl.NONE),
                restClient,
                ElasticsearchNames(),
            )
            val sink = ElasticsearchEventSinks.of(store).sinkOf("shop", "order")
            val events = captureLogs {
                sink.prepare()
                sink.prepare()
            }
            events.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
            events.single { it.level == Level.WARN }.formattedMessage.assert().contains("sink-only").contains("9.4.3")
            infoHits.get().assert().isEqualTo(1)
        }

        // Probe alone also triggers the version check once without extra round trips.
        withInfoServer("9.4.0") { restClient, infoHits ->
            val store = ElasticsearchStore(
                StoreConfig("probe-only", ElasticsearchStoreProvider.TYPE, ddl = Ddl.NONE),
                restClient,
                ElasticsearchNames(),
            )
            val events = captureLogs {
                store.probe()
                store.probe()
            }
            events.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
            infoHits.get().assert().isEqualTo(2)
        }

        val guard = AtomicBoolean(false)
        captureLogs {
            ElasticsearchServerVersion.checkOnce(guard, "search") { "9.3.0" }
            ElasticsearchServerVersion.checkOnce(guard, "search") { "9.2.0" }
        }.filter { it.level == Level.WARN }.size.assert().isEqualTo(1)
    }

    @Test
    fun `failing ElasticsearchStore version probe emits NodeStepFailed with class name only`() {
        val seen = mutableListOf<NodeStepFailed>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is NodeStepFailed) seen += event
            }
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.stop(0)
        val restClient = Rest5Client.builder(HttpHost("http", "127.0.0.1", port)).build()
        try {
            val store = ElasticsearchStore(
                StoreConfig.of("search", ElasticsearchStoreProvider.TYPE, ddl = Ddl.NONE, observer = observer),
                restClient,
                ElasticsearchNames(),
            )
            runBlocking { store.checkServerVersionOnce() }
        } finally {
            restClient.close()
        }
        seen.size.assert().isEqualTo(1)
        val event = seen.single()
        event.step.assert().isEqualTo(NodeStepFailed.Step.SERVER_VERSION)
        event.target.assert().isEqualTo("search")
        event.error.assert().doesNotContain("127.0.0.1").doesNotContain(port.toString())
    }
}
