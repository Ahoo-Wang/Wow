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

package me.ahoo.wow.analytics.catalog.client

import com.clickhouse.client.api.Client
import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A node with this module against a real ClickHouse and a catalog's feed over HTTP: it serves what is published,
 * masked, keeps a saved copy, and starts from that copy while the catalog is unreachable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetCatalogIntegrationTest {
    private val runId = UUID.randomUUID().toString().replace("-", "").take(8)
    private val database = "ds_catalog_it_$runId"
    private val table = "$database.orders_v1"
    private val clickHouse: Client = Client.Builder()
        .addEndpoint(WowContainers.clickHouse.httpUrl)
        .setUsername(WowContainers.clickHouse.username)
        .setPassword(WowContainers.clickHouse.password)
        .build()
    private val http = HttpClient.newHttpClient()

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
        http.close()
        clickHouse.close()
    }

    private fun execute(sql: String) {
        clickHouse.execute(sql).get(30, TimeUnit.SECONDS).close()
    }

    private fun feedPayload(version: Int, incremental: Boolean = false): String {
        val publication = """{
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
            "catalogVersion":$version,"channel":"stable",
            "status":"PUBLISHED","tags":["retail"],"updatedAt":${version * 1000L}
        }
        """.trimIndent()
        val cursor = version * 1000L
        return """{"channel":"stable","cursor":$cursor,"incremental":$incremental,"datasets":[$publication],"next":null}"""
    }

    private fun properties(endpoint: String, lkgPath: Path): Array<Pair<String, Any>> = arrayOf(
        "wow.clickhouse.endpoint" to WowContainers.clickHouse.httpUrl,
        "wow.clickhouse.username" to WowContainers.clickHouse.username,
        "wow.clickhouse.password" to WowContainers.clickHouse.password,
        "wow.clickhouse.database" to database,
        "wow.query.dataset.catalog.enabled" to true,
        "wow.query.dataset.catalog.endpoint" to endpoint,
        "wow.query.dataset.catalog.app" to "retail-web",
        "wow.query.dataset.catalog.tags" to "retail",
        "wow.query.dataset.catalog.lkg-path" to lkgPath.toString(),
        "management.endpoints.web.exposure.include" to "health",
        "management.endpoint.health.show-details" to "always",
    )

    @Test
    fun `a node serves what is published, masked, and starts from its saved copy without the catalog`(
        @TempDir tempDir: Path,
    ) {
        val lkgPath = tempDir.resolve("catalog-lkg.json")
        val feedVersion = AtomicInteger(1)
        val requestedPaths = CopyOnWriteArrayList<String>()
        val sawPollAfterV2Full = AtomicBoolean(false)
        val server = startCatalogServer(feedVersion, requestedPaths, sawPollAfterV2Full)
        val endpoint = "http://127.0.0.1:${server.address.port}"
        try {
            startHost(
                *properties(endpoint, lkgPath),
                "wow.query.dataset.catalog.poll-interval" to "200ms",
                "wow.query.dataset.catalog.reconcile-interval" to "2s",
                "wow.query.dataset.catalog.request-timeout" to "5s",
            ).use { host ->
                eventually { host.titles("t1") == listOf("Orders v1") }
                val options = DatasetCatalogOptions(endpoint = endpoint, app = "retail-web", tags = listOf("retail"))
                Files.exists(DatasetCatalogLkgStore.pathFor(lkgPath, options)).assert().isTrue()

                val row = host.rows("t1").single()
                row["order_id"].asString().assert().isEqualTo("o1")
                row["phone"].asString().assert().startsWith("138").endsWith("5678").isNotEqualTo("13812345678")

                feedVersion.set(2)
                eventually { host.titles("t1") == listOf("Orders v2") }
                eventually { sawPollAfterV2Full.get() }
                requestedPaths.toSet().assert().containsExactly("/analytics-catalog/publications")

                host.catalogHealth()["status"].asString().assert().isEqualTo("UP")
            }

            server.stop(0)
            startHost(
                *properties(endpoint, lkgPath),
                "wow.query.dataset.catalog.request-timeout" to "300ms",
            ).use { coldHost ->
                coldHost.titles("t2").assert().containsExactly("Orders v2")
                eventually {
                    coldHost.catalogHealth()["details"]?.get("degraded")?.asString() == "catalog-unreachable"
                }
                coldHost.rows("t2").single()["order_id"].asString().assert().isEqualTo("o2")
            }
        } finally {
            server.stop(0)
        }
    }

    private fun Host.titles(tenant: String): List<String> =
        answer(request("/wow/dataset?tag=retail", tenant).GET())["datasets"].values().map { it["title"].asString() }

    private fun Host.rows(tenant: String): List<JsonNode> = answer(
        request("/wow/dataset/shop/orders/query", tenant)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"kind":"list","filter":{"op":"match-all"}}""")),
    )["list"].values().toList()

    private fun Host.catalogHealth(): JsonNode =
        answer(request("/actuator/health", "t1").GET())["components"]["wowDatasetCatalog"]

    private fun Host.request(path: String, tenant: String): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$publicPort$path"))
            .timeout(Duration.ofSeconds(30))
            .header(DevelopmentHeaders.USER, "reader")
            .header(DevelopmentHeaders.TENANT, tenant)

    private fun answer(request: HttpRequest.Builder): JsonNode {
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == OK) { "${response.statusCode()}: ${response.body()}" }
        return WowJson.mapper.readTree(response.body())
    }

    private fun startCatalogServer(
        feedVersion: AtomicInteger,
        requestedPaths: MutableList<String>,
        sawPollAfterV2Full: AtomicBoolean,
    ): HttpServer {
        val sawV2FullPoll = AtomicBoolean(false)
        return HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/analytics-catalog/publications") { exchange ->
                exchange.use {
                    requestedPaths += it.requestURI.rawPath
                    val version = feedVersion.get()
                    val incremental = hasSinceParameter(it.requestURI.rawQuery)
                    if (version >= 2) {
                        if (sawV2FullPoll.get()) {
                            sawPollAfterV2Full.set(true)
                        } else if (!incremental) {
                            sawV2FullPoll.set(true)
                        }
                    }
                    val bytes = feedPayload(version = version, incremental = incremental)
                        .toByteArray(StandardCharsets.UTF_8)
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(OK, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            start()
        }
    }

    private fun hasSinceParameter(rawQuery: String?): Boolean =
        rawQuery?.split('&')?.any { it.startsWith("since=") && it.length > "since=".length } == true

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not reached in time." }
            Thread.sleep(50)
        }
    }

    private companion object {
        const val OK = 200
    }
}
