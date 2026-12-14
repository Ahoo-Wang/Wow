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

package me.ahoo.wow.spring.boot.node

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spring.boot.WowProperties
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Regression tests for #9298: redacting credentials, queries, and fragments in [TopologySyncer]. */
@OptIn(InternalWowApi::class)
class TopologySyncerLogRedactionTest {
    private val manifest = Manifest(contexts = listOf(ContextManifest(name = "eshop-ordering")))

    @Test
    fun `stripUserInfo, shownEndpoint, and endpointOf redact credentials and preserve valid sync paths`() {
        val withCredsAndQuery = URI.create("http://ops-user:top-secret@ops-service:9098/prefix/?token=q-secret#frag")
        TopologySyncer.stripUserInfo(withCredsAndQuery)
            .assert().isEqualTo(URI.create("http://ops-service:9098/prefix/?token=q-secret#frag"))
        TopologySyncer.shownEndpoint(withCredsAndQuery)
            .assert().isEqualTo("http://ops-service:9098/prefix/")
        TopologySyncer.endpointOf(withCredsAndQuery, "ops", "demo")
            .assert().isEqualTo(URI.create("http://ops-service:9098/prefix/ops/topology/demo/sync-topology"))

        // Registry-style authority (host containing an underscore leaves rawUserInfo null).
        val registryStyle = URI.create("http://ops-user:top-secret@ops_svc:9098?token=q-secret#frag")
        TopologySyncer.stripUserInfo(registryStyle)
            .assert().isEqualTo(URI.create("http://ops_svc:9098?token=q-secret#frag"))
        TopologySyncer.shownEndpoint(registryStyle)
            .assert().isEqualTo("http://ops_svc:9098")
        TopologySyncer.endpointOf(registryStyle, "ops", "demo")
            .assert().isEqualTo(URI.create("http://ops_svc:9098/ops/topology/demo/sync-topology"))

        // Query/fragment without userinfo must not corrupt the appended sync path.
        TopologySyncer.endpointOf(URI.create("http://127.0.0.1:9098?token=q-secret#frag"), "ops", "demo")
            .assert().isEqualTo(URI.create("http://127.0.0.1:9098/ops/topology/demo/sync-topology"))
        TopologySyncer.endpointOf(URI.create("http://ops-user:top-secret@[::1]:9098/?token=q-secret"), "ops", "demo")
            .assert().isEqualTo(URI.create("http://[::1]:9098/ops/topology/demo/sync-topology"))
        // An '@' in the path is preserved when authority has no userinfo.
        TopologySyncer.stripUserInfo(URI.create("http://127.0.0.1:9098/@ops/v1"))
            .assert().isEqualTo(URI.create("http://127.0.0.1:9098/@ops/v1"))
        // Authority-less (opaque) and scheme-less URIs are handled safely without leaking query/fragment/userinfo.
        TopologySyncer.stripUserInfo(URI.create("urn:ops:service"))
            .assert().isEqualTo(URI.create("urn:ops:service"))
        TopologySyncer.shownEndpoint(URI.create("urn:ops:service?token=q-secret#frag"))
            .assert().isEqualTo("urn:ops:service")
        TopologySyncer.stripUserInfo(URI.create("//ops-user:top-secret@ops-service:9098/prefix"))
            .assert().isEqualTo(URI.create("//ops-service:9098/prefix"))
        TopologySyncer.shownEndpoint(URI.create("//ops-user:top-secret@ops-service:9098/prefix?k=v#f"))
            .assert().isEqualTo("//ops-service:9098/prefix")
    }

    @Test
    fun `INFO and DEBUG logs redact explicit wow ops topology url credentials and query`() {
        val attempts = AtomicInteger(0)
        val synced = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        val server = startServer { exchange ->
            paths += requestPathWithQuery(exchange)
            if (attempts.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            } else {
                respondOk(exchange)
                synced.countDown()
            }
        }
        withCapturedLogs { appender ->
            try {
                val dirtyUrl = URI.create(
                    "http://ops-user:$SECRET@127.0.0.1:${server.address.port}?token=$QUERY_TOKEN#$FRAGMENT",
                )
                val syncer = nodeServiceSyncer(explicitUrl = dirtyUrl, endpoints = unreachingEndpoints())
                syncer.start()
                try {
                    synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                    awaitLog(appender) {
                        it.level == Level.INFO && it.formattedMessage.contains("Synced static topology")
                    }
                } finally {
                    syncer.stop()
                }
                val expected = "http://127.0.0.1:${server.address.port}/ops/topology/eshop-ordering/sync-topology"
                paths.assert().containsOnly("/ops/topology/eshop-ordering/sync-topology")
                assertRedacted(appender, expected, Level.DEBUG, Level.INFO)
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `WARN log redacts explicit wow ops topology url credentials on 4xx rejection`() {
        val rejected = CountDownLatch(1)
        val server = startServer { exchange ->
            val body = """{"code":"wow.auth.forbidden"}""".toByteArray()
            exchange.sendResponseHeaders(403, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            rejected.countDown()
        }
        withCapturedLogs { appender ->
            try {
                val dirtyUrl = URI.create(
                    "http://ops-user:$SECRET@127.0.0.1:${server.address.port}?token=$QUERY_TOKEN#$FRAGMENT",
                )
                val syncer = nodeServiceSyncer(explicitUrl = dirtyUrl, endpoints = unreachingEndpoints())
                syncer.start()
                try {
                    rejected.await(5, TimeUnit.SECONDS).assert().isTrue()
                    awaitLog(appender) {
                        it.level == Level.WARN && it.formattedMessage.contains("Ops rejected static topology")
                    }
                } finally {
                    syncer.stop()
                }
                val expected = "http://127.0.0.1:${server.address.port}/ops/topology/eshop-ordering/sync-topology"
                assertRedacted(appender, expected, Level.WARN)
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `WARN log does not split a UTF-16 surrogate pair across MAX_ERROR_BODY on 4xx rejection (#9313)`() {
        val rejected = CountDownLatch(1)
        val server = startServer { exchange ->
            val body = ("b".repeat(255) + "\uD83D\uDE00tail").toByteArray()
            exchange.sendResponseHeaders(400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            rejected.countDown()
        }
        withCapturedLogs { appender ->
            try {
                val url = URI.create("http://127.0.0.1:${server.address.port}")
                val syncer = nodeServiceSyncer(explicitUrl = url, endpoints = unreachingEndpoints())
                syncer.start()
                try {
                    rejected.await(5, TimeUnit.SECONDS).assert().isTrue()
                    awaitLog(appender) {
                        it.level == Level.WARN && it.formattedMessage.contains("Ops rejected static topology")
                    }
                } finally {
                    syncer.stop()
                }
                val warnMessage = synchronized(appender) {
                    appender.list.first {
                        it.level == Level.WARN && it.formattedMessage.contains("Ops rejected static topology")
                    }.formattedMessage
                }
                warnMessage.assert().endsWith("(status=400): ${"b".repeat(255)}").doesNotContain("tail")
                runCatching { warnMessage.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `custom EndpointResolver returning credentialed URI is redacted in runtime logs`() {
        val synced = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        val server = startServer { exchange ->
            paths += requestPathWithQuery(exchange)
            respondOk(exchange)
            synced.countDown()
        }
        withCapturedLogs { appender ->
            try {
                val resolverUrl = URI.create(
                    "http://resolver-user:$SECRET@127.0.0.1:${server.address.port}?key=$QUERY_TOKEN#$FRAGMENT",
                )
                val endpoints = mockk<EndpointResolver>(relaxed = true) {
                    coEvery { reaches("ops", Port.INTERNAL) } returns true
                    coEvery { resolveAll("ops", Port.INTERNAL) } returns listOf(resolverUrl)
                }
                val syncer = nodeServiceSyncer(explicitUrl = null, endpoints = endpoints)
                syncer.start()
                try {
                    synced.await(5, TimeUnit.SECONDS).assert().isTrue()
                    awaitLog(appender) {
                        it.level == Level.INFO && it.formattedMessage.contains("Synced static topology")
                    }
                } finally {
                    syncer.stop()
                }
                val expected = "http://127.0.0.1:${server.address.port}/ops/topology/eshop-ordering/sync-topology"
                paths.assert().containsOnly("/ops/topology/eshop-ordering/sync-topology")
                assertRedacted(appender, expected, Level.INFO)
            } finally {
                server.stop(0)
            }
        }
    }

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.requestBody.readBytes()
                handler(exchange)
            }
            start()
        }

    private fun respondOk(exchange: HttpExchange) {
        val ok = """{"status":"COMMITTED"}""".toByteArray()
        exchange.sendResponseHeaders(200, ok.size.toLong())
        exchange.responseBody.use { it.write(ok) }
    }

    private fun requestPathWithQuery(exchange: HttpExchange): String =
        exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")

    private fun unreachingEndpoints(): EndpointResolver = mockk(relaxed = true) {
        coEvery { reaches("ops", Port.INTERNAL) } returns false
    }

    private fun nodeServiceSyncer(explicitUrl: URI?, endpoints: EndpointResolver): TopologySyncer {
        val props = WowProperties().apply {
            ops.topology.url = explicitUrl
            ops.topology.initialBackoff = Duration.ofMillis(20)
            ops.topology.maxBackoff = Duration.ofMillis(40)
        }
        val node = mockk<ServiceNode> {
            every { hostedContexts } returns emptySet()
            every { address } returns "127.0.0.1:9099"
        }
        return NodeService().wowTopologySyncer(
            props,
            NodeIdentity("eshop-ordering-service", "node-1", "127.0.0.1:9099", "127.0.0.1", "127.0.0.1"),
            node,
            manifest,
            endpoints,
            HttpClient.newHttpClient(),
            Clock.systemUTC(),
            GlobalIdGenerator.UUID_V7,
        )
    }

    private fun withCapturedLogs(block: (ListAppender<ILoggingEvent>) -> Unit) {
        val log = LoggerFactory.getLogger(TopologySyncer::class.java) as Logger
        val previousLevel = log.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        log.level = Level.DEBUG
        log.addAppender(appender)
        try {
            block(appender)
        } finally {
            log.detachAppender(appender)
            log.level = previousLevel
        }
    }

    private fun awaitLog(appender: ListAppender<ILoggingEvent>, predicate: (ILoggingEvent) -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (synchronized(appender) { appender.list.none(predicate) } && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        synchronized(appender) { appender.list.any(predicate) }
            .assert().describedAs("expected matching log entry within 5s").isTrue()
    }

    private fun assertRedacted(
        appender: ListAppender<ILoggingEvent>,
        expectedEndpoint: String,
        vararg expectedLevels: Level,
    ) {
        val events = synchronized(appender) { appender.list.toList() }
        expectedLevels.forEach { level ->
            events.any { it.level == level && it.formattedMessage.contains(expectedEndpoint) }
                .assert().describedAs("expected $level log mentioning $expectedEndpoint").isTrue()
        }
        val allLogs = events.joinToString("\n") { "${it.level}: ${it.formattedMessage}" }
        allLogs.assert().doesNotContain(SECRET, QUERY_TOKEN, FRAGMENT, "ops-user", "resolver-user")
    }

    private companion object {
        const val SECRET = "top-s3cret-token"
        const val QUERY_TOKEN = "query-s3cret-key"
        const val FRAGMENT = "frag-s3cret"
    }
}
