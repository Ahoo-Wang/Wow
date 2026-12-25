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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.PublicCallers
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * Contract tests for the incremental publications HTTP feed (`GET /analytics-catalog/publications`):
 * authentication/authorization, OR target filtering, channel & `appOverrides` resolution, storage-neutral JSON
 * without ClickHouse DDL/SQL leakage, `ETag`/`If-None-Match` (`304 Not Modified`), `Cache-Control`, and `since`
 * incremental cursors including `RETIRED` tombstones.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetPublicationsServerTest {
    private val node = startCatalog(
        "wow.analytics.catalog.watch.enabled" to false,
        "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
        sources = listOf(MemoryWarehouseConfiguration::class.java, DatasetBindingsConfiguration::class.java),
    )

    class DatasetBindingsConfiguration {
        @Bean
        @OptIn(WowSpi::class)
        fun datasetBindings(): QueryBindings<QueryDataset> = QueryBindings { dataset ->
            val backend = mockk<QueryBackend>(relaxed = true) {
                every { aggregateType } returns dataset.name
            }
            mockk<QueryBackendBinding<QueryBackend>>(relaxed = true) {
                every { this@mockk.backend } returns backend
            }
        }
    }
    private val warehouse = node.context.getBean(MemoryWarehouse::class.java)
    private val views = node.context.getBean(MemoryDatasetWarehouse::class.java)

    @AfterAll
    fun close() {
        node.close()
    }

    private fun prepareSource(tableName: String): String {
        val table = WarehouseTable(
            database = MemoryWarehouse.DATABASE,
            name = tableName,
            tableEngine = "MergeTree",
            uuid = "u-$tableName",
            columns = listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("order_id", "String"),
                SourceColumn("phone", "Nullable(String)"),
                SourceColumn("total", "Decimal(18, 2)"),
                SourceColumn("created_on", "Date"),
                SourceColumn("tags", "Array(LowCardinality(String))"),
            ),
        )
        warehouse.put(table)
        views.columnTypes["phone"] = "Nullable(String)"
        views.columnTypes["total"] = "Decimal(18, 2)"
        views.columnTypes["created_on"] = "Date"
        views.columnTypes["tags"] = "Array(LowCardinality(String))"
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, tableName)
        node.command(sourceId, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"$tableName"}""")
            .assertOk()
        node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        node.command(
            sourceId,
            "review-source-sensitivity",
            """{"fields":[{"path":"tenant"},{"path":"order_id"},{"path":"phone","level":"display","keepPrefix":3},{"path":"tags"}]}""",
        ).assertOk()
        node.command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER).assertOk()
        return sourceId
    }

    @Test
    fun `publications feed should enforce authentication, reader role, and parameter validation`() {
        node.get("/analytics-catalog/publications", Who(emptyMap()))
            .assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        node.get("/analytics-catalog/publications", Who.NOBODY_IN_PARTICULAR)
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.get(
            "/analytics-catalog/publications",
            Who(
                mapOf(
                    "Wow-User" to "mallory",
                    "Wow-Roles" to AnalyticsCatalogRoles.VIEWER,
                    "Wow-Tenant" to "(0)",
                ),
            ),
        ).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        node.get("/analytics-catalog/publications?since=not-a-number", Who.VIEWER)
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
        node.get("/analytics-catalog/publications?since=-5", Who.VIEWER)
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
        node.get("/analytics-catalog/publications?channel=bad+channel", Who.VIEWER)
            .assertProblem(BAD_REQUEST, "wow.request.malformed")
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `publications feed enforces public-port guardrails for reserved subject, space mismatch, and service identity`() {
        node.get(
            "/analytics-catalog/publications",
            Who(
                mapOf(
                    "Wow-User" to "system:probe",
                    "Wow-Roles" to AnalyticsCatalogRoles.VIEWER,
                    "Wow-Tenant" to AnalyticsCatalogContext.TENANT_ID,
                ),
            ),
        ).assertProblem(FORBIDDEN, "wow.auth.forbidden")

        node.get(
            "/analytics-catalog/publications",
            Who(
                mapOf(
                    "Wow-User" to "viewer",
                    "Wow-Roles" to AnalyticsCatalogRoles.VIEWER,
                    "Wow-Tenant" to AnalyticsCatalogContext.TENANT_ID,
                    WowHeaders.SPACE to "space-other",
                ),
            ),
        ).assertProblem(FORBIDDEN, "wow.auth.forbidden")

        val options = WowHttpOptions()
        val callers = PublicCallers({ CallerResolver { Caller.ofService("peer") } }, { options }, { Manifest() })
        val route = DatasetPublicationsRoute({ mockk() }, callers)
        val request = mockk<ServerRequest>(relaxed = true) {
            every { headers().firstHeader(any()) } returns null
        }
        val failure = runCatching { runBlocking { route.handle(request) } }.exceptionOrNull()
        failure.assert().isInstanceOf(WowProblemException::class.java)
        (failure as WowProblemException).also { refused ->
            refused.status.assert().isEqualTo(FORBIDDEN)
            refused.code.assert().isEqualTo("wow.auth.forbidden")
        }
    }

    private fun publishDistributedOrders(): Pair<String, Int> {
        val sourceId = prepareSource("dist_orders")
        val draftOnlyId = AnalyticsCatalogContext.datasetIdOf("shop", "draft_only")
        val ordersId = AnalyticsCatalogContext.datasetIdOf("shop", "dist_orders")
        val defV1 = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"eventTime":"created_on","columns":[""" +
            """{"name":"order_id","from":"o.order_id"},""" +
            """{"name":"phone","from":"o.phone","title":"Phone"},""" +
            """{"name":"total","from":"o.total"},""" +
            """{"name":"created_on","from":"o.created_on"},""" +
            """{"name":"tags","from":"o.tags"}]}"""
        val defV2 = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"columns":[{"name":"order_id","from":"o.order_id"},{"name":"total","from":"o.total"}]}"""

        node.datasetCommand(
            draftOnlyId,
            "draft-dataset",
            """{"context":"shop","name":"draft_only","definition":$defV1}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(
            ordersId,
            "draft-dataset",
            """{"context":"shop","name":"dist_orders","definition":$defV1,"title":"Orders"}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(ordersId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        node.datasetCommand(ordersId, "revise-dataset", """{"definition":$defV2,"title":"Orders V2"}""", Who.EDITOR)
            .assertOk()
        node.datasetCommand(ordersId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        val createdViewsBefore = views.created.size
        node.datasetCommand(
            ordersId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"apps":["eshop-web","pilot-app"],"contexts":["ordering"],"tags":["retail"],"catalogHosted":true},"channels":{"stable":1,"canary":2},"appOverrides":{"pilot-app":2}}}""",
            Who.EDITOR,
        ).assertOk()
        views.created.size.assert().isEqualTo(createdViewsBefore)
        return ordersId to createdViewsBefore
    }

    private fun assertStorageNeutralDescriptor(
        ordersId: String,
        desc: tools.jackson.databind.JsonNode,
        rawBody: String,
    ) {
        desc["name"].asString().assert().isEqualTo(ordersId)
        desc["context"].asString().assert().isEqualTo("shop")
        desc["dataset"].asString().assert().isEqualTo("dist_orders")
        desc["catalogVersion"].asInt().assert().isEqualTo(1)
        desc["channel"].asString().assert().isEqualTo("stable")
        desc["status"].asString().assert().isEqualTo("PUBLISHED")
        desc["etag"].asString().assert().startsWith("1-")
        desc["storage"]["backend"].asString().assert().isEqualTo("clickhouse")
        desc["storage"]["table"].asString().assert().contains("ds_shop_dist_orders_").endsWith("_v1")
        desc["storage"]["deduplicate"].asString().assert().isEqualTo("NONE")
        desc["scope"]["tenant"].asString().assert().isEqualTo("tenant_id")
        desc["identity"].asString().assert().isEqualTo("order_id")
        desc["eventTime"].asString().assert().isEqualTo("created_on")
        desc["accessSources"].isArray.assert().isTrue()
        desc["metrics"].isArray.assert().isTrue()
        val fields = desc["schema"]["fields"]
        fields["phone"]["types"][0].asString().assert().isEqualTo("string")
        fields["phone"]["nullable"].asBoolean().assert().isTrue()
        fields["phone"]["sensitive"]["level"].asString().assert().isEqualTo("display")
        fields["phone"]["sensitive"]["keepPrefix"].asInt().assert().isEqualTo(3)
        fields["total"]["types"][0].asString().assert().isEqualTo("decimal")
        fields["created_on"]["semantic"]["type"].asString().assert().isEqualTo("TEMPORAL_DATE")
        fields["tags"]["kind"].asString().assert().isEqualTo("array")
        fields["tags"]["items"]["types"][0].asString().assert().isEqualTo("string")
        rawBody.assert()
            .doesNotContain("CREATE OR REPLACE VIEW")
            .doesNotContain("\"ddl\"")
            .doesNotContain("\"select\"")
            .doesNotContain("\"versions\"")
            .doesNotContain("LowCardinality")
            .doesNotContain("Nullable(")
            .doesNotContain("Decimal(")
    }

    private fun assertOrFilteringAndChannels() {
        val canary = node.get("/analytics-catalog/publications?app=eshop-web&channel=canary", Who.VIEWER).assertOk()
        canary.json["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)
        val override = node.get("/analytics-catalog/publications?app=pilot-app&channel=stable", Who.VIEWER).assertOk()
        override.json["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)
        node.get("/analytics-catalog/publications?contexts=ordering", Who.VIEWER)
            .assertOk().json["datasets"].size().assert().isEqualTo(1)
        node.get("/analytics-catalog/publications?app=unmatched&tags=retail", Who.VIEWER)
            .assertOk().json["datasets"].size().assert().isEqualTo(1)
        node.get("/analytics-catalog/publications?app=unmatched&contexts=billing&tags=finance", Who.VIEWER)
            .assertOk().json["datasets"].size().assert().isEqualTo(0)
    }

    @Test
    fun `publications feed should filter by OR targets, resolve channels and overrides, emit storage-neutral JSON, and support ETag 304 and incremental since`() {
        val (ordersId, createdViewsBefore) = publishDistributedOrders()

        val stableResp = node.get("/analytics-catalog/publications?app=eshop-web&channel=stable", Who.VIEWER).assertOk()
        stableResp.header(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
        val etag = stableResp.header(HttpHeaders.ETAG)!!
        val stableJson = stableResp.json
        stableJson["channel"].asString().assert().isEqualTo("stable")
        stableJson["incremental"].asBoolean().assert().isFalse()
        val cursor1 = stableJson["cursor"].asLong()
        cursor1.assert().isGreaterThan(0L)
        assertStorageNeutralDescriptor(ordersId, stableJson["datasets"].values().single(), stableResp.text)

        val notModified = node.server.http.get(
            "/analytics-catalog/publications?app=eshop-web&channel=stable",
            Who.VIEWER.headers + (HttpHeaders.IF_NONE_MATCH to etag),
        )
        notModified.status.assert().isEqualTo(NOT_MODIFIED)
        notModified.header(HttpHeaders.ETAG).assert().isEqualTo(etag)
        notModified.header(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
        node.server.http.get(
            "/analytics-catalog/publications?app=eshop-web&channel=stable",
            Who.VIEWER.headers + (HttpHeaders.IF_NONE_MATCH to "W/$etag"),
        ).status.assert().isEqualTo(NOT_MODIFIED)

        assertOrFilteringAndChannels()

        val unchanged = node.get("/analytics-catalog/publications?app=eshop-web&since=$cursor1", Who.VIEWER)
            .assertOk().json
        unchanged["incremental"].asBoolean().assert().isTrue()
        // The last changes are answered again, with the same entity tag at each poll.
        unchanged["datasets"].values().single()["catalogVersion"].asInt().assert().isEqualTo(1)
        unchanged["cursor"].asLong().assert().isEqualTo(cursor1)
        val poll = "/analytics-catalog/publications?app=eshop-web&since=$cursor1"
        val polled = node.get(poll, Who.VIEWER).assertOk().header(HttpHeaders.ETAG)!!
        node.server.http.get(poll, Who.VIEWER.headers + (HttpHeaders.IF_NONE_MATCH to polled)).status.assert()
            .isEqualTo(NOT_MODIFIED)

        Thread.sleep(5)
        node.datasetCommand(ordersId, "promote-dataset-channel", """{"channel":"stable","version":2}""", Who.EDITOR)
            .assertOk()
        views.created.size.assert().isEqualTo(createdViewsBefore)
        val promotedResp = node.server.http.get(
            "/analytics-catalog/publications?app=eshop-web&channel=stable",
            Who.VIEWER.headers + (HttpHeaders.IF_NONE_MATCH to etag),
        ).assertOk()
        promotedResp.header(HttpHeaders.ETAG).assert().isNotEqualTo(etag)
        promotedResp.json["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)

        val delta = node.get("/analytics-catalog/publications?app=eshop-web&since=$cursor1", Who.VIEWER).assertOk().json
        delta["datasets"].size().assert().isEqualTo(1)
        delta["datasets"][0]["catalogVersion"].asInt().assert().isEqualTo(2)
        val cursor2 = delta["cursor"].asLong()

        Thread.sleep(5)
        node.datasetCommand(ordersId, "retire-dataset", "{}", Who.EDITOR).assertOk()
        val retiredDelta = node.get("/analytics-catalog/publications?app=eshop-web&since=$cursor2", Who.VIEWER)
            .assertOk().json
        retiredDelta["datasets"].size().assert().isEqualTo(1)
        retiredDelta["datasets"][0]["status"].asString().assert().isEqualTo("RETIRED")
        node.get("/analytics-catalog/publications?app=eshop-web", Who.VIEWER).assertOk().json["datasets"].size()
            .assert().isEqualTo(0)
    }

    @Test
    fun `hosted dataset endpoint exposes distribution tags and reflects post-publish distribution updates`() {
        val watcher = node.context.getBean(DatasetPublicationWatcher::class.java)
        val sourceId = prepareSource("tagged_orders")
        val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "tagged_orders")
        val definition = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"columns":[{"name":"order_id","from":"o.order_id"},{"name":"total","from":"o.total"}]}"""
        node.datasetCommand(
            datasetId,
            "draft-dataset",
            """{"context":"shop","name":"tagged_orders","definition":$definition,"title":"Tagged Orders"}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        runBlocking { watcher.sync() }
        node.get("/wow/dataset?tag=crm", Who.VIEWER).assertOk().json["datasets"].size().assert().isEqualTo(0)

        // Post-publish distribution-only update adds tags -> /wow/dataset?tag=crm immediately returns it.
        node.datasetCommand(
            datasetId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"tags":["crm","insights"],"catalogHosted":true}}}""",
            Who.EDITOR,
        ).assertOk()
        runBlocking { watcher.sync() }
        val crmDatasets = node.get("/wow/dataset?tag=crm", Who.VIEWER).assertOk().json["datasets"]
        crmDatasets.size().assert().isEqualTo(1)
        crmDatasets[0]["tags"].values().map { it.asString() }.assert().containsExactly("crm", "insights")

        // Replacing tags on the same published version updates /wow/dataset immediately.
        node.datasetCommand(
            datasetId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"tags":["finance"],"catalogHosted":true}}}""",
            Who.EDITOR,
        ).assertOk()
        runBlocking { watcher.sync() }
        node.get("/wow/dataset?tag=crm", Who.VIEWER).assertOk().json["datasets"].size().assert().isEqualTo(0)
        val financeDatasets = node.get("/wow/dataset?tag=finance", Who.VIEWER).assertOk().json["datasets"]
        financeDatasets.size().assert().isEqualTo(1)
        financeDatasets[0]["tags"].values().map { it.asString() }.assert().containsExactly("finance")

        // Toggling catalogHosted to false unhosts the dataset from /wow/dataset.
        node.datasetCommand(
            datasetId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"tags":["finance"],"catalogHosted":false}}}""",
            Who.EDITOR,
        ).assertOk()
        runBlocking { watcher.sync() }
        node.get("/wow/dataset?tag=finance", Who.VIEWER).assertOk().json["datasets"].size().assert().isEqualTo(0)
    }

    private companion object {
        const val NOT_MODIFIED = 304
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
    }
}
