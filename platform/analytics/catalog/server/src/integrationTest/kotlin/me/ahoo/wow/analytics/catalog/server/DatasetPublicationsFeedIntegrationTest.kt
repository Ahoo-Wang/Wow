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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.api.wire.DevelopmentHeaders.ROLES
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import me.ahoo.wow.api.wire.DevelopmentHeaders.USER
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.http.HttpHeaders
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * End-to-end ClickHouse integration test covering the incremental publications feed
 * (`GET /analytics-catalog/publications`), SSE notification stream (`GET /analytics-catalog/publications/events`),
 * rich ClickHouse column type mapping, channel promotion & app overrides, `ETag`/`304`, incremental `since` cursors
 * with retirement tombstones, and tag-filtered `/wow/dataset?tag=...` discovery.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetPublicationsFeedIntegrationTest {
    private val container = WowContainers.clickHouse
    private val client: Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    init {
        listOf(DATABASE, VIEWS).forEach { execute("DROP DATABASE IF EXISTS $it") }
        execute("CREATE DATABASE $DATABASE")
        execute(
            """
            CREATE TABLE $DATABASE.rich_orders (
                tenant String,
                order_id String,
                qty Int32,
                seq UInt64,
                amount Decimal(18, 2),
                ratio Float64,
                paid Bool,
                order_date Date,
                created_at DateTime64(3, 'UTC'),
                phone Nullable(String),
                channel LowCardinality(String),
                tags Array(LowCardinality(String))
            ) ENGINE = MergeTree ORDER BY (tenant, order_id)
            """.trimIndent(),
        )
        execute(
            """
            INSERT INTO $DATABASE.rich_orders VALUES
            ('t1', 'o1', 3, 1001, 199.50, 0.85, true, '2026-09-25', '2026-09-25 10:15:30.123', '13812345678', 'online', ['vip', 'east']),
            ('t2', 'o2', 1, 1002, 49.00, 0.50, false, '2026-09-26', '2026-09-26 11:00:00.000', NULL, 'store', ['west'])
            """.trimIndent(),
        )
    }

    @AfterAll
    fun close() {
        client.close()
    }

    private fun execute(sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    @Test
    @Suppress("LongMethod")
    fun `publications feed, SSE notifications, typed descriptors, channels, and tag discovery work end to end on ClickHouse`() {
        startCatalog(
            "wow.clickhouse.endpoint" to container.httpUrl,
            "wow.clickhouse.username" to container.username,
            "wow.clickhouse.password" to container.password,
            "wow.clickhouse.database" to DATABASE,
            "wow.analytics.catalog.databases" to DATABASE,
            "wow.analytics.catalog.connection" to "warehouse",
            "wow.analytics.catalog.watch.enabled" to false,
            "wow.analytics.catalog.datasets.database" to VIEWS,
            "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
        ).use { node ->
            // Auth & parameter guards on publications feed and SSE stream
            assertFeedAndSseGuards(node)

            val sourceId = prepareRichOrdersSource(node)
            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "rich_orders")
            val defV1 = richOrdersDefinition(sourceId, includeRatio = true)
            val defV2 = richOrdersDefinition(sourceId, includeRatio = false)

            node.datasetCommand(
                datasetId,
                "draft-dataset",
                """{"context":"shop","name":"rich_orders","title":"Rich Orders","definition":$defV1}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
            node.datasetCommand(
                datasetId,
                "revise-dataset",
                """{"title":"Rich Orders V2","definition":$defV2}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()

            // Subscribe to live SSE stream before configuring distribution and promoting channel
            val sseLines = readFirstSseEvent(node) {
                node.datasetCommand(
                    datasetId,
                    "configure-dataset-distribution",
                    """{"distribution":{"targets":{"apps":["retail-app","pilot-app"],"contexts":["ordering"],"tags":["crm","insights"],"catalogHosted":true},"channels":{"stable":1,"canary":2},"appOverrides":{"pilot-app":2},"servingMode":"APP_EMBEDDED"}}""",
                    Who.EDITOR,
                ).assertOk()
            }
            sseLines.any { it.startsWith("event:") && it.contains("publication") }.assert().isTrue()
            sseLines.any { it.contains("shop.rich_orders") }.assert().isTrue()

            // Full feed + ETag / 304 Not Modified + storage-neutral typed descriptor verification
            val stableResp = node.get(
                "/analytics-catalog/publications?app=retail-app&channel=stable",
                Who.VIEWER,
            ).assertOk()
            stableResp.header(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
            val etag = checkNotNull(stableResp.header(HttpHeaders.ETAG))
            val stableFeed = stableResp.json
            stableFeed["incremental"].asBoolean().assert().isFalse()
            val desc = stableFeed["datasets"][0]
            assertRichTypedDescriptor(datasetId, desc, stableResp.text)

            val notModified = node.get(
                "/analytics-catalog/publications?app=retail-app&channel=stable",
                Who(
                    mapOf(
                        USER to "viewer",
                        TENANT to "(platform)",
                        ROLES to AnalyticsCatalogRoles.VIEWER,
                        HttpHeaders.IF_NONE_MATCH to etag,
                    ),
                ),
            )
            notModified.status.assert().isEqualTo(NOT_MODIFIED)

            // Channel resolution & OR target filters
            node.get("/analytics-catalog/publications?app=retail-app&channel=canary", Who.VIEWER)
                .assertOk().json["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)
            node.get("/analytics-catalog/publications?app=pilot-app&channel=stable", Who.VIEWER)
                .assertOk().json["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)
            node.get("/analytics-catalog/publications?contexts=ordering", Who.VIEWER)
                .assertOk().json["datasets"].size().assert().isEqualTo(1)
            node.get("/analytics-catalog/publications?app=other&tags=crm", Who.VIEWER)
                .assertOk().json["datasets"].size().assert().isEqualTo(1)
            node.get("/analytics-catalog/publications?app=other&tags=unknown", Who.VIEWER)
                .assertOk().json["datasets"].size().assert().isEqualTo(0)

            // Catalog-hosted tag-filtered discovery, reference actions & query on real ClickHouse
            val reader = Who(mapOf(USER to "reader", TENANT to "t1"))
            eventually("catalog-hosted dataset served with crm tag") {
                val res = node.get("/wow/dataset?tag=crm", reader)
                res.status == OK && res.json["datasets"].values().any { it["name"].asString() == "shop.rich_orders" }
            }
            val refActions = node.get(
                "/analytics-catalog/datasets/$datasetId/reference-actions",
                reader,
            ).assertOk().json
            refActions["dataset"].asString().assert().isEqualTo(datasetId)
            refActions["fields"].values().map { it["field"].asString() }.toList().assert().contains("order_id")
            node.get("/analytics-catalog/datasets/shop.missing/reference-actions", reader)
                .assertProblem(NOT_FOUND, "analytics-catalog.dataset.not-served")
            node.post("/analytics-catalog/datasets/$datasetId/rows/channel/o1/cancel", "{}", reader)
                .assertProblem(NOT_FOUND, "analytics-catalog.dataset.not-a-reference")
            val queried = node.post(
                "/wow/dataset/shop/rich_orders/query",
                """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"order_id","direction":"asc"}]}""",
                reader,
            ).assertOk().json["list"].values().toList()
            queried.map { it["order_id"].asString() }.assert().containsExactly("o1")
            queried.single()["phone"].asString().assert().startsWith("138").isNotEqualTo("13812345678")

            // Promote stable channel to v2, then retire and check incremental cursor tombstone
            val cursorBeforeRetire = stableFeed["cursor"].asLong()
            node.datasetCommand(
                datasetId,
                "promote-dataset-channel",
                """{"channel":"stable","version":2}""",
                Who.EDITOR,
            ).assertOk()
            node.get("/analytics-catalog/publications?app=retail-app&channel=stable", Who.VIEWER)
                .assertOk().json["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)

            node.datasetCommand(datasetId, "retire-dataset", "{}", Who.EDITOR).assertOk()
            val inc = node.get(
                "/analytics-catalog/publications?app=retail-app&since=$cursorBeforeRetire",
                Who.VIEWER,
            ).assertOk().json
            inc["incremental"].asBoolean().assert().isTrue()
            inc["datasets"][0]["status"].asString().assert().isEqualTo("RETIRED")
        }
    }

    private fun assertFeedAndSseGuards(node: CatalogNode) {
        node.get("/analytics-catalog/publications", Who(emptyMap()))
            .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        node.get("/analytics-catalog/publications", Who.NOBODY_IN_PARTICULAR)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.get("/analytics-catalog/publications?since=-1", Who.VIEWER)
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
        node.get("/analytics-catalog/publications?channel=bad+chan", Who.VIEWER)
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
        node.get("/analytics-catalog/publications/events", Who(emptyMap()))
            .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        node.get("/analytics-catalog/publications/events", Who.NOBODY_IN_PARTICULAR)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.get("/analytics-catalog/publications/events?channel=bad+chan", Who.VIEWER)
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
    }

    private fun prepareRichOrdersSource(node: CatalogNode): String {
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "rich_orders")
        node.command(sourceId, "draft-source", """{"database":"$DATABASE","table":"rich_orders"}""").assertOk()
        node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        node.command(
            sourceId,
            "review-source-sensitivity",
            """{"fields":[""" +
                """{"path":"tenant"},{"path":"order_id"},{"path":"qty"},{"path":"seq"},""" +
                """{"path":"amount"},{"path":"ratio"},{"path":"paid"},{"path":"order_date"},""" +
                """{"path":"created_at"},{"path":"phone","level":"display","keepPrefix":3},""" +
                """{"path":"channel"},{"path":"tags"}]}""",
        ).assertOk()
        node.command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER).assertOk()
        return sourceId
    }

    private fun richOrdersDefinition(sourceId: String, includeRatio: Boolean): String {
        val ratioCol = if (includeRatio) """{"name":"ratio","from":"o.ratio"},""" else ""
        return """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"eventTime":"created_at","columns":[""" +
            """{"name":"order_id","from":"o.order_id",""" +
            """"semantic":{"type":"REFERENCE","contextName":"shop","aggregateName":"order"}},""" +
            """{"name":"qty","from":"o.qty","semantic":{"type":"DECIMAL","scale":0}},""" +
            """{"name":"seq","from":"o.seq","semantic":{"type":"DURATION","timeUnit":"seconds"}},""" +
            """{"name":"amount","from":"o.amount","group":"financial","exactNumber":true,""" +
            """"description":"Order gross amount","semantic":{"type":"MONEY","currency":"CNY","scale":2}},""" +
            ratioCol +
            """{"name":"paid","from":"o.paid"},""" +
            """{"name":"order_date","from":"o.order_date"},""" +
            """{"name":"created_at","from":"o.created_at"},""" +
            """{"name":"phone","from":"o.phone","title":"Customer Phone"},""" +
            """{"name":"channel","from":"o.channel","group":"dimensions",""" +
            """"enumValues":[{"value":"web","description":"Web store"},{"value":"app","description":"Mobile app"}]},""" +
            """{"name":"tags","from":"o.tags"}],"metrics":[""" +
            """{"name":"gmv","kind":"SUM","field":"amount","title":"GMV","group":"kpi",""" +
            """"filter":{"field":"channel","value":"web"},""" +
            """"semantic":{"type":"MONEY","currency":"CNY","scale":2}},""" +
            """{"name":"order_cnt","kind":"COUNT","filter":{"field":"channel","values":["web","app"]}},""" +
            """{"name":"unique_orders","kind":"DISTINCT_COUNT","field":"order_id"},""" +
            """{"name":"p95_amount","kind":"PERCENTILE","field":"amount","quantile":0.95}]}"""
    }

    private fun assertRichTypedDescriptor(
        datasetId: String,
        desc: tools.jackson.databind.JsonNode,
        rawBody: String,
    ) {
        desc["name"].asString().assert().isEqualTo(datasetId)
        desc["catalogVersion"].asInt().assert().isEqualTo(1)
        desc["servingMode"].asString().assert().isEqualTo("APP_EMBEDDED")
        val fields = desc["schema"]["fields"]
        fields["qty"]["types"][0].asString().assert().isEqualTo("integer")
        fields["seq"]["types"][0].asString().assert().isEqualTo("integer")
        fields["amount"]["types"][0].asString().assert().isEqualTo("decimal")
        fields["ratio"]["types"][0].asString().assert().isEqualTo("decimal")
        fields["paid"]["types"][0].asString().assert().isEqualTo("boolean")
        fields["order_date"]["semantic"]["type"].asString().assert().isEqualTo("TEMPORAL_DATE")
        fields["created_at"]["semantic"]["type"].asString().assert().isEqualTo("TEMPORAL_DATE")
        fields["phone"]["nullable"].asBoolean().assert().isTrue()
        fields["phone"]["sensitive"]["level"].asString().assert().isEqualTo("display")
        fields["channel"]["types"][0].asString().assert().isEqualTo("string")
        fields["channel"]["enumValues"].size().assert().isEqualTo(2)
        fields["amount"]["semantic"]["type"].asString().assert().isEqualTo("MONEY")
        fields["order_id"]["semantic"]["type"].asString().assert().isEqualTo("REFERENCE")
        desc["metrics"].size().assert().isEqualTo(4)
        fields["tags"]["kind"].asString().assert().isEqualTo("array")
        rawBody.assert().doesNotContain("CREATE OR REPLACE VIEW").doesNotContain("LowCardinality")
    }

    private fun readFirstSseEvent(node: CatalogNode, trigger: () -> Unit): List<String> {
        val request = HttpRequest.newBuilder(
            URI.create(
                "http://127.0.0.1:${node.server.publicPort}/analytics-catalog/publications/events?channel=*&tags=crm",
            ),
        )
            .GET()
            .header(HttpHeaders.ACCEPT, "text/event-stream")
            .header(USER, "viewer")
            .header(TENANT, "(platform)")
            .header(ROLES, AnalyticsCatalogRoles.VIEWER)
            .build()
        val executor = Executors.newSingleThreadExecutor()
        val connected = CountDownLatch(1)
        try {
            return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().use { http ->
                val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                response.statusCode().assert().isEqualTo(OK)
                val future = executor.submit<List<String>> {
                    BufferedReader(InputStreamReader(response.body(), StandardCharsets.UTF_8)).use { reader ->
                        val collected = mutableListOf<String>()
                        var line = reader.readLine()
                        while (line != null) {
                            collected += line
                            if (line.startsWith(":")) {
                                connected.countDown()
                            }
                            if (line.startsWith("data:") && line.contains("shop.rich_orders")) {
                                break
                            }
                            line = reader.readLine()
                        }
                        collected
                    }
                }
                connected.await(10, TimeUnit.SECONDS).assert().isTrue()
                trigger()
                future.get(15, TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        const val DATABASE = "wow_dataset_pub_feed_it"
        const val VIEWS = "wow_datasets_feed_it"
        const val OK = 200
        const val NOT_MODIFIED = 304
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
    }
}
