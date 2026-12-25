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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import com.clickhouse.client.api.Client
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end ClickHouse + Spring Boot host integration test covering [HostDatasetCatalogSubscriber],
 * [HttpCatalogEventStream], [DatasetCatalogLkgStore] cold-start recovery, [DatasetBffAutoConfiguration] federated
 * directory & proxy routes, and [RemoteDatasetAccessSourceResolver] fail-closed decisions.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetCatalogHostIntegrationTest {
    private val runId = UUID.randomUUID().toString().replace("-", "").take(8)
    private val database = "ds_host_it_$runId"
    private val table = "$database.orders_v1"
    private val clickHouse: Client = Client.Builder()
        .addEndpoint(WowContainers.clickHouse.httpUrl)
        .setUsername(WowContainers.clickHouse.username)
        .setPassword(WowContainers.clickHouse.password)
        .build()

    init {
        execute("DROP DATABASE IF EXISTS $database")
        execute("CREATE DATABASE $database")
        execute(
            """
            CREATE TABLE $table (
                tenant_id String,
                order_id String,
                phone String,
                amount Decimal(18, 2)
            ) ENGINE = MergeTree ORDER BY (tenant_id, order_id)
            """.trimIndent(),
        )
        execute(
            """
            INSERT INTO $table VALUES
            ('t1', 'o1', '13812345678', 120.50),
            ('t2', 'o2', '13987654321', 88.00)
            """.trimIndent(),
        )
    }

    @AfterAll
    fun close() {
        clickHouse.close()
    }

    private fun execute(sql: String) {
        clickHouse.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private fun feedPayload(version: Int, status: String = "PUBLISHED", incremental: Boolean = false): String {
        val desc = """{
            "name":"shop.orders","context":"shop","dataset":"orders","title":"Orders v$version",
            "schema":{"fields":{
                "tenant_id":{"kind":"scalar","types":["string"],"nullable":false},
                "order_id":{"kind":"scalar","types":["string"],"nullable":false},
                "phone":{"kind":"scalar","types":["string"],"nullable":false,
                    "sensitive":{"level":"display","keepPrefix":3,"keepSuffix":4}},
                "amount":{"kind":"scalar","types":["decimal"],"nullable":false}
            }},
            "scope":{"tenant":"tenant_id","tenantless":false},
            "identity":"order_id",
            "storage":{"backend":"clickhouse","table":"$table","deduplicate":"NONE"},
            "accessSources":[],"metrics":[],
            "catalogVersion":$version,"channel":"stable","etag":"$version-tag",
            "status":"$status","tags":["retail"],"updatedAt":${version * 1000L}
        }
        """.trimIndent()
        return """{"channel":"stable","cursor":${version * 1000L},"incremental":$incremental,"datasets":[$desc]}"""
    }

    @Test
    @Suppress("LongMethod")
    fun `host subscribes via HTTP and SSE, persists LKG for cold boot, queries ClickHouse masked, and serves BFF`(
        @TempDir tempDir: Path,
    ) {
        val lkgPath = tempDir.resolve("catalog-lkg.json")
        val feedBody = AtomicReference(feedPayload(version = 1))
        val feedEtag = AtomicReference("\"1-feed\"")
        val sseClients = CopyOnWriteArrayList<OutputStream>()
        val sseClosed = AtomicBoolean(false)
        val server = startCatalogAndUpstreamServer(feedBody, feedEtag, sseClients, sseClosed)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            startHost(
                "wow.log.partitions" to 2,
                "wow.clickhouse.endpoint" to WowContainers.clickHouse.httpUrl,
                "wow.clickhouse.username" to WowContainers.clickHouse.username,
                "wow.clickhouse.password" to WowContainers.clickHouse.password,
                "wow.clickhouse.database" to database,
                "wow.query.dataset.catalog.enabled" to true,
                "wow.query.dataset.catalog.endpoint" to baseUrl,
                "wow.query.dataset.catalog.app" to "retail-web",
                "wow.query.dataset.catalog.tags" to "retail",
                "wow.query.dataset.catalog.channel" to "stable",
                "wow.query.dataset.catalog.poll-interval" to "200ms",
                "wow.query.dataset.catalog.reconcile-interval" to "2s",
                "wow.query.dataset.catalog.request-timeout" to "5s",
                "wow.query.dataset.catalog.lkg-path" to lkgPath.toString(),
                "wow.query.dataset.catalog.headers.X-Catalog-Token" to "it-secret",
                "wow.query.dataset.catalog.sse.enabled" to true,
                "wow.query.dataset.catalog.sse.reconnect-delay" to "50ms",
                "wow.bff.datasets.prefix" to "/bff/datasets",
                "wow.bff.datasets.upstreams.retail" to baseUrl,
                "wow.bff.datasets.timeout" to "10s",
                "wow.bff.datasets.connect-timeout" to "3s",
                "management.endpoints.web.exposure.include" to "health",
                "management.endpoint.health.show-details" to "always",
                sources = listOf(HostTestApp::class.java),
            ).use { host ->
                val t1 = mapOf(DevelopmentHeaders.USER to "reader", DevelopmentHeaders.TENANT to "t1")
                // 1. Initial pull loaded v1, wrote LKG to disk, and serves real ClickHouse query masked
                eventually {
                    val dir = host.get("/wow/dataset?tag=retail", t1)
                    dir.status == OK && dir.body?.get("datasets")?.firstOrNull()?.get("title")?.asString() == "Orders v1"
                }
                val resolvedLkg = DatasetCatalogLkgStore.pathFor(
                    lkgPath,
                    HostDatasetCatalogOptions(
                        endpoint = baseUrl,
                        app = "retail-web",
                        tags = listOf("retail"),
                        channel = "stable",
                        lkgPath = lkgPath,
                    ),
                )
                Files.exists(resolvedLkg).assert().isTrue()

                val queried = host.post(
                    "/wow/dataset/shop/orders/query",
                    """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"order_id","direction":"asc"}]}""",
                    t1,
                )
                queried.status.assert().isEqualTo(OK)
                val rows = queried.body!!["list"].values().toList()
                rows.map { it["order_id"].asString() }.assert().containsExactly("o1")
                rows.single()["phone"].asString().assert()
                    .startsWith("138")
                    .endsWith("5678")
                    .isNotEqualTo("13812345678")

                // 2. SSE notification triggers immediate incremental pull to v2
                eventually { sseClients.isNotEmpty() }
                feedBody.set(feedPayload(version = 2, incremental = true))
                feedEtag.set("\"2-feed\"")
                val sseFrame = "event: publication\ndata: {\"name\":\"shop.orders\",\"channel\":\"stable\"," +
                    "\"catalogVersion\":2,\"status\":\"PUBLISHED\"}\n\n"
                sseClients.forEach { out ->
                    runCatching {
                        out.write(sseFrame.toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    }
                }
                eventually {
                    val dir = host.get("/wow/dataset?tag=retail", t1)
                    dir.status == OK && dir.body?.get("datasets")?.firstOrNull()?.get("title")?.asString() == "Orders v2"
                }

                // 3. Health endpoint reports datasetCatalog UP, and BFF proxies upstream dataset route
                val healthy = host.get("/actuator/health", t1)
                healthy.status.assert().isEqualTo(OK)
                healthy.body!!["components"]["wow"]["components"]["datasetCatalog"]["status"].asString()
                    .assert().isEqualTo("UP")

                val bffProxy = host.get("/bff/datasets/retail/wow/dataset/shop/orders/query", t1)
                bffProxy.status.assert().isEqualTo(OK)
                bffProxy.body!!["proxied"].asBoolean().assert().isTrue()
            }

            // 3b. Dedicated Federated Dataset BFF host aggregates upstream directory via WowClient
            startHost(
                "wow.log.partitions" to 2,
                "wow.bff.datasets.prefix" to "/bff/datasets",
                "wow.bff.datasets.upstreams.retail" to baseUrl,
                "wow.bff.datasets.timeout" to "10s",
                "wow.bff.datasets.connect-timeout" to "3s",
                "management.endpoints.web.exposure.include" to "health",
                "management.endpoint.health.show-details" to "always",
                sources = listOf(HostTestApp::class.java),
            ).use { bffHost ->
                val t1 = mapOf(DevelopmentHeaders.USER to "reader", DevelopmentHeaders.TENANT to "t1")
                val bffDir = bffHost.get("/wow/dataset?tag=retail", t1)
                bffDir.status.assert().isEqualTo(OK)
                bffDir.body!!["datasets"].values().map { it["name"].asString() }.toList()
                    .assert().contains("shop.orders")
                bffDir.body!!["datasets"].first()["path"].asString()
                    .assert().startsWith("/bff/datasets/retail/")
            }

            // 4. Cold-boot recovery from LKG when catalog endpoint is unreachable
            sseClosed.set(true)
            server.stop(0)
            startHost(
                "wow.log.partitions" to 2,
                "wow.clickhouse.endpoint" to WowContainers.clickHouse.httpUrl,
                "wow.clickhouse.username" to WowContainers.clickHouse.username,
                "wow.clickhouse.password" to WowContainers.clickHouse.password,
                "wow.clickhouse.database" to database,
                "wow.query.dataset.catalog.enabled" to true,
                "wow.query.dataset.catalog.endpoint" to baseUrl,
                "wow.query.dataset.catalog.app" to "retail-web",
                "wow.query.dataset.catalog.tags" to "retail",
                "wow.query.dataset.catalog.channel" to "stable",
                "wow.query.dataset.catalog.poll-interval" to "30s",
                "wow.query.dataset.catalog.request-timeout" to "300ms",
                "wow.query.dataset.catalog.lkg-path" to lkgPath.toString(),
                "management.endpoints.web.exposure.include" to "health",
                "management.endpoint.health.show-details" to "always",
                sources = listOf(HostTestApp::class.java),
            ).use { coldHost ->
                val t2 = mapOf(DevelopmentHeaders.USER to "reader", DevelopmentHeaders.TENANT to "t2")
                val dir = coldHost.get("/wow/dataset", t2)
                dir.status.assert().isEqualTo(OK)
                dir.body!!["datasets"].first()["title"].asString().assert().isEqualTo("Orders v2")

                val coldHealth = coldHost.get("/actuator/health", t2)
                coldHealth.status.assert().isEqualTo(OK)
                val catalogHealth = coldHealth.body!!["components"]["wow"]["components"]["datasetCatalog"]
                catalogHealth["details"]["degraded"].asString().assert().isEqualTo("catalog-unreachable")

                val queried = coldHost.post(
                    "/wow/dataset/shop/orders/query",
                    """{"kind":"list","filter":{"op":"match-all"}}""",
                    t2,
                )
                queried.status.assert().isEqualTo(OK)
                queried.body!!["list"].values().map { it["order_id"].asString() }.toList()
                    .assert().containsExactly("o2")
            }
        } finally {
            sseClosed.set(true)
            server.stop(0)
            (server.executor as? ExecutorService)?.shutdownNow()
        }
    }

    @Test
    fun `RemoteDatasetAccessSourceResolver propagates allowed predicates and fails closed on deny, omission, and errors`(): Unit =
        runBlocking {
            val customerType = AggregateType("crm", "customer")
            val source = QueryDatasetAccessSource(
                alias = "cust",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_cust_",
                rawAccessColumn = "__access_cust__raw",
                dependentColumns = setOf("tier"),
            )
            val caller = Caller.of(subject = "alice", tenantId = "t1")
            val nextStatus = AtomicReference(OK)
            val nextBody = AtomicReference("")
            val authServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/wow/internal/access/resolve") { exchange ->
                    val bytes = nextBody.get().toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    exchange.sendResponseHeaders(nextStatus.get(), bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                start()
            }
            try {
                val baseUri = URI.create("http://127.0.0.1:${authServer.address.port}")
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().use { http ->
                    fun newResolver(): RemoteDatasetAccessSourceResolver = RemoteDatasetAccessSourceResolver(
                        AccessResolveClient(
                            service = "host-it",
                            endpoints = { _, _ -> baseUri },
                            identityHeaders = { mapOf(HttpHeaders.AUTHORIZATION to "Bearer it-token") },
                            httpClient = http,
                        ),
                    )

                    nextStatus.set(OK)
                    nextBody.set(
                        """{"results":[{"aggregate":"crm.customer","authorized":true,""" +
                            """"predicate":{"type":"allowed"},"policyVersion":"v1","ttlSeconds":0}]}""",
                    )
                    val allowed = newResolver().resolve(caller, source, QueryType.LIST)
                    allowed.authorized.assert().isTrue()
                    allowed.predicate.assert().isSameAs(AccessPredicate.Allowed)

                    nextBody.set(
                        """{"results":[{"aggregate":"crm.customer","authorized":false,""" +
                            """"policyVersion":"v1","ttlSeconds":0}]}""",
                    )
                    val denied = newResolver().resolve(caller, source, QueryType.COUNT)
                    denied.authorized.assert().isFalse()
                    denied.denyCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    denied.undecided.assert().isFalse()

                    nextBody.set("""{"results":[]}""")
                    val missing = newResolver().resolve(caller, source, QueryType.LIST)
                    missing.authorized.assert().isFalse()
                    missing.denyCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    missing.undecided.assert().isTrue()

                    nextStatus.set(503)
                    nextBody.set("""{"code":"wow.peer.unavailable","title":"down"}""")
                    val failed = newResolver().resolve(caller, source, QueryType.LIST)
                    failed.authorized.assert().isFalse()
                    failed.denyCode.assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
                    failed.undecided.assert().isTrue()
                }
            } finally {
                authServer.stop(0)
            }
        }

    private fun startCatalogAndUpstreamServer(
        feedBody: AtomicReference<String>,
        feedEtag: AtomicReference<String>,
        sseClients: CopyOnWriteArrayList<OutputStream>,
        sseClosed: AtomicBoolean,
    ): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/analytics-catalog/publications/events") { exchange ->
            exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
            exchange.sendResponseHeaders(OK, 0)
            val out = exchange.responseBody
            out.write(": connected\n\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            sseClients += out
            while (!sseClosed.get()) {
                Thread.sleep(50)
            }
            runCatching { exchange.close() }
        }
        createContext("/analytics-catalog/publications") { exchange ->
            exchange.use {
                val ifNoneMatch = it.requestHeaders.getFirst(HttpHeaders.IF_NONE_MATCH)
                val currentEtag = feedEtag.get()
                if (ifNoneMatch != null && ifNoneMatch == currentEtag) {
                    it.responseHeaders.add(HttpHeaders.ETAG, currentEtag)
                    it.sendResponseHeaders(NOT_MODIFIED, -1)
                    return@use
                }
                val bytes = feedBody.get().toByteArray(StandardCharsets.UTF_8)
                it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                it.responseHeaders.add(HttpHeaders.ETAG, currentEtag)
                it.sendResponseHeaders(OK, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        createContext("/wow/dataset") { exchange ->
            exchange.use {
                val path = it.requestURI.rawPath
                val bytes = if (path == "/wow/dataset") {
                    WowJson.mapper.writeValueAsBytes(
                        mapOf(
                            "datasets" to listOf(
                                mapOf(
                                    "name" to "shop.orders",
                                    "context" to "shop",
                                    "dataset" to "orders",
                                    "title" to "Upstream Orders",
                                    "tags" to listOf("retail"),
                                    "path" to "/wow/dataset/shop/orders/query",
                                ),
                            ),
                        ),
                    )
                } else {
                    """{"proxied":true,"path":"$path"}""".toByteArray(StandardCharsets.UTF_8)
                }
                it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                it.sendResponseHeaders(OK, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        start()
    }

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not reached in time." }
            Thread.sleep(50)
        }
    }

    private companion object {
        const val OK = 200
        const val NOT_MODIFIED = 304
    }
}
