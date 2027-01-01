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
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryModelRef
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpHeaders

/**
 * Contract tests for the incremental publications HTTP feed (`GET /analytics-catalog/publications`), a service route of
 * the Manifest: authentication and authorization before the parameters are read, OR target filtering, channel &
 * `appOverrides` resolution, storage-neutral JSON without ClickHouse DDL/SQL leakage, `Cache-Control`, polling-only
 * responses without `ETag`/304 or SSE, and `since` incremental cursors including `RETIRED` tombstones.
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
        @OptIn(ExperimentalWowApi::class, WowSpi::class)
        fun datasetBindings(): QueryBindings<QueryDataset> = QueryBindings { dataset ->
            val backend = mockk<QueryBackend>(relaxed = true) {
                every { ref } returns QueryModelRef.Dataset(dataset.name)
            }
            mockk<QueryBackendBinding<QueryBackend>>(relaxed = true) {
                every { this@mockk.backend } returns backend
            }
        }
    }

    /** The callers of an application that takes every request for a service's: the public port takes none. */
    class ServiceIdentityConfiguration {
        @Bean
        fun serviceIdentityCallers(): CallerResolver =
            CallerResolver { Caller.ofService("peer", AnalyticsCatalogContext.TENANT_ID) }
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
            readMode = TableReadMode.DIRECT,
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
        node.command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(sourceId))
            .assertOk()
        return sourceId
    }

    @Test
    fun `the feed should be a service route of the Manifest, the only one kept to the catalog's readers`() {
        val routes = node.context.getBean(Manifest::class.java).contexts
            .single { it.name == AnalyticsCatalogContext.NAME }.routes
        // A route added is the readers' alone: open it in CatalogRouteAuthorizer.OPEN, or name it beside the feed here.
        routes.map { it.name }.toSet().assert().isEqualTo(CatalogRouteAuthorizer.OPEN + "publications")
        val feed = routes.single { it.name == "publications" }
        feed.route.method.assert().isEqualTo("GET")
        feed.route.path.assert().isEqualTo(FEED)
        feed.parameters.map { it.name }.toSet().assert()
            .isEqualTo(setOf("app", "contexts", "tags", "channel", "since", "limit", "after"))
        feed.parameters.none { it.required }.assert().isTrue()
    }

    @Test
    fun `the feed should be refused to anyone but a reader of the platform tenant, whatever the parameters`() {
        val reader = Who.VIEWER.headers
        val refused = mapOf(
            "no reader role" to Who.NOBODY_IN_PARTICULAR,
            "a reader role in another tenant" to Who(reader + (DevelopmentHeaders.TENANT to Caller.DEFAULT_TENANT)),
            "a reserved subject" to Who(reader + (DevelopmentHeaders.USER to "system:probe")),
            "a space it does not act in" to Who(reader + (WowHeaders.SPACE to "space-other")),
        )
        // A parameter that would be refused 400 is not read before the caller is authorized.
        listOf("", "?since=abc", "?since=1&since=2", "?channel=bad+channel", "?unknown=1").forEach { query ->
            node.get(FEED + query, Who(emptyMap())).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
            refused.forEach { (why, who) ->
                val problem = node.get(FEED + query, who)
                problem.status.assert().describedAs("$why, $query").isEqualTo(FORBIDDEN)
                problem.assertProblem(FORBIDDEN, "wow.auth.forbidden")
            }
        }
        val forbidden = node.get(FEED, Who.NOBODY_IN_PARTICULAR)
        forbidden.json["type"].asString().assert().isEqualTo("urn:wow:error:wow.auth.forbidden")
        forbidden.json["title"].asString().assert().isEqualTo("Forbidden")
        forbidden.json["detail"].asString().assert().contains("may not call analytics-catalog.publications")
        node.get(FEED, refused.getValue("a reader role in another tenant"))
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
            .json["detail"].asString().assert().contains("a platform role")
    }

    @Test
    fun `the feed should refuse a service identity on the public port`() {
        startCatalog(
            "wow.analytics.catalog.watch.enabled" to false,
            sources = listOf(ServiceIdentityConfiguration::class.java),
        ).use { catalog ->
            catalog.get(FEED, Who.VIEWER)
                .assertProblem(FORBIDDEN, "wow.auth.forbidden")
                .json["detail"].asString().assert().contains("is a service identity")
        }
    }

    @Test
    fun `the feed should refuse a parameter it does not read as 400, naming it`() {
        listOf(
            "since=abc" to "since",
            "since=1.5" to "since",
            "since=" to "since",
            "since=-5" to "since",
            "since=1&since=2" to "since",
            "channel=" to "channel",
            "channel=+" to "channel",
            "channel=bad+channel" to "channel",
            "channel=1st" to "channel",
            "app=" to "app",
            "app=+" to "app",
            "contexts=" to "contexts",
            "contexts=," to "contexts",
            "contexts=a,,b" to "contexts",
            "tags=" to "tags",
            "tags=a,+" to "tags",
            "contexts=a&contexts=b" to "contexts",
            "tags=a&tags=b" to "tags",
            "app=a&app=b" to "app",
            "limit=0" to "limit",
            "limit=-1" to "limit",
            "limit=101" to "limit",
            "limit=abc" to "limit",
            "limit=1&limit=2" to "limit",
            "after=" to "after",
            "after=+" to "after",
            "after=${"a".repeat(2_049)}" to "after",
            "after=not-a-token" to "after",
            "after=1.9999999999999999999.0123456789abcdef.abc" to "after",
            "after=1.0.0123456789abcdef.bad" to "after",
            "after=a&after=b" to "after",
            "unknown=1" to "unknown",
        ).forEach { (query, parameter) ->
            val refused = node.get("$FEED?$query", Who.VIEWER).assertProblem(BAD_REQUEST, "wow.route.malformed")
            refused.json["type"].asString().assert().isEqualTo("urn:wow:error:wow.route.malformed")
            refused.json["title"].asString().assert().isEqualTo("Malformed route request")
            refused.problem!!.violations.single().path.assert().describedAs(query).isEqualTo(parameter)
        }
        val feed = node.get("$FEED?since=0", Who.VIEWER).assertOk().json
        feed["channel"].asString().assert().isEqualTo("stable")
        feed["incremental"].asBoolean().assert().isTrue()
        feed["next"].isNull.assert().isTrue()
        val noEvents = node.get("$FEED/events", Who.VIEWER)
        noEvents.status.assert().isEqualTo(NOT_FOUND)
        noEvents.text.assert().contains("No route GET $FEED/events")
    }

    @Test
    fun `publications feed paginates with limit and after, preserves cursor across pages, returns empty filtered pages, and rejects mismatched or tampered tokens`() {
        val sourceId = prepareSource("paged_orders")
        val def = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"columns":[{"name":"order_id","from":"o.order_id"},{"name":"total","from":"o.total"}]}"""
        fun draftAndPublish(name: String, app: String?, publish: Boolean = true): String {
            val id = AnalyticsCatalogContext.datasetIdOf("shop", name)
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"$name","definition":$def,"title":"$name"}""",
                Who.EDITOR,
            ).assertOk()
            if (publish) {
                node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()
                if (app != null) {
                    node.datasetCommand(
                        id,
                        "configure-dataset-distribution",
                        """{"distribution":{"targets":{"apps":["$app"],"catalogHosted":true}}}""",
                        Who.EDITOR,
                    ).assertOk()
                }
            }
            return id
        }
        val aId = draftAndPublish("pg_a", "paged-app")
        // Draft-only and non-matching app datasets create filtered-out middle pages with limit=1.
        draftAndPublish("pg_b_draft", null, publish = false)
        draftAndPublish("pg_c_other", "other-app")
        val dId = draftAndPublish("pg_d", "paged-app")

        // Walk all pages with limit=1 for app=paged-app.
        val seen = mutableListOf<String>()
        val cursors = mutableListOf<Long>()
        val tokens = mutableListOf<String>()
        var emptyPageWithNext = 0
        var after: String? = null
        do {
            val query = buildString {
                append("$FEED?app=paged-app&limit=1")
                if (after != null) append("&after=${java.net.URLEncoder.encode(after, "UTF-8")}")
            }
            val page = node.get(query, Who.VIEWER).assertOk().json
            cursors += page["cursor"].asLong()
            val names = page["datasets"].values().map { it["name"].asString() }.toList()
            seen += names
            val next = page["next"].takeUnless { it.isNull }?.asString()
            if (next != null) tokens += next
            if (names.isEmpty() && next != null) emptyPageWithNext++
            after = next
        } while (after != null)

        seen.assert().containsExactly(aId, dId)
        cursors.distinct().assert().hasSize(1)
        emptyPageWithNext.assert().isGreaterThan(0)
        tokens.size.assert().isGreaterThanOrEqualTo(2)

        // Using a valid token with a different selection, mode, cursor, or store position is refused with 400.
        assertBadTokensRefused(tokens, cursors.first())

        // Passing `after` without `limit` succeeds and reads the remaining page (default 100).
        val encodedTok = java.net.URLEncoder.encode(tokens.first(), "UTF-8")
        val tail = node.get("$FEED?app=paged-app&after=$encodedTok", Who.VIEWER).assertOk().json
        tail["next"].isNull.assert().isTrue()
        tail["datasets"].values().map { it["name"].asString() }.toList().assert().contains(dId)
    }

    private fun assertBadTokensRefused(tokens: List<String>, cursor: Long) {
        val tok = tokens.first()
        val encodedTok = java.net.URLEncoder.encode(tok, "UTF-8")
        listOf(
            "app=other-app&limit=1&after=$encodedTok",
            "app=paged-app&channel=canary&limit=1&after=$encodedTok",
            "app=paged-app&contexts=shop&limit=1&after=$encodedTok",
            "app=paged-app&tags=retail&limit=1&after=$encodedTok",
            "app=paged-app&since=0&limit=1&after=$encodedTok",
        ).forEach { query ->
            val problem = node.get("$FEED?$query", Who.VIEWER).assertProblem(BAD_REQUEST, "wow.route.malformed")
            problem.problem!!.violations.single().path.assert().describedAs(query).isEqualTo("after")
            problem.text.assert().describedAs(query).doesNotContain(tok)
        }
        val otherStoreCursor = tokens.last().substringAfterLast('.')
        val spliced = tok.substringBeforeLast('.') + ".$otherStoreCursor"
        val alteredCursor = "1.${cursor + 1L}.${tok.substringAfter('.').substringAfter('.')}"
        val tampered = tok.substringBeforeLast('.') + ".tamperedCursorSuffix"
        listOf(spliced, alteredCursor, tampered).forEach { badToken ->
            val problem = node.get(
                "$FEED?app=paged-app&limit=1&after=${java.net.URLEncoder.encode(badToken, "UTF-8")}",
                Who.VIEWER,
            ).assertProblem(BAD_REQUEST, "wow.route.malformed")
            problem.problem!!.violations.single().path.assert().describedAs(badToken).isEqualTo("after")
            problem.text.assert().describedAs(badToken).doesNotContain(badToken)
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
        desc.has("etag").assert().isFalse()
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
    fun `publications feed should filter by OR targets, resolve channels and overrides, emit storage-neutral JSON without ETag, and support incremental since`() {
        val (ordersId, createdViewsBefore) = publishDistributedOrders()

        val stableResp = node.get("/analytics-catalog/publications?app=eshop-web&channel=stable", Who.VIEWER).assertOk()
        stableResp.header(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
        stableResp.header(HttpHeaders.ETAG).assert().isNull()
        val stableJson = stableResp.json
        stableJson["channel"].asString().assert().isEqualTo("stable")
        stableJson["incremental"].asBoolean().assert().isFalse()
        val cursor1 = stableJson["cursor"].asLong()
        cursor1.assert().isGreaterThan(0L)
        assertStorageNeutralDescriptor(ordersId, stableJson["datasets"].values().single(), stableResp.text)

        // Conditional If-None-Match headers are ignored: the feed always answers 200 without an ETag header.
        val unconditional = node.server.http.get(
            "/analytics-catalog/publications?app=eshop-web&channel=stable",
            Who.VIEWER.headers + (HttpHeaders.IF_NONE_MATCH to "*"),
        ).assertOk()
        unconditional.header(HttpHeaders.ETAG).assert().isNull()
        unconditional.header(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")

        assertOrFilteringAndChannels()

        val unchanged = node.get("/analytics-catalog/publications?app=eshop-web&since=$cursor1", Who.VIEWER)
            .assertOk().json
        unchanged["incremental"].asBoolean().assert().isTrue()
        // The last changes are answered again; subscribers apply an equal descriptor as no change.
        unchanged["datasets"].values().single { it["name"].asString() == ordersId }["catalogVersion"].asInt()
            .assert().isEqualTo(1)
        unchanged["cursor"].asLong().assert().isEqualTo(cursor1)

        Thread.sleep(5)
        node.datasetCommand(ordersId, "promote-dataset-channel", """{"channel":"stable","version":2}""", Who.EDITOR)
            .assertOk()
        views.created.size.assert().isEqualTo(createdViewsBefore)
        val promotedResp = node.get(
            "/analytics-catalog/publications?app=eshop-web&channel=stable",
            Who.VIEWER,
        ).assertOk()
        promotedResp.header(HttpHeaders.ETAG).assert().isNull()
        promotedResp.json["datasets"].values().single { it["name"].asString() == ordersId }["catalogVersion"].asInt()
            .assert().isEqualTo(2)

        val delta = node.get("/analytics-catalog/publications?app=eshop-web&since=$cursor1", Who.VIEWER).assertOk().json
        delta["datasets"].values().single { it["name"].asString() == ordersId }["catalogVersion"].asInt()
            .assert().isEqualTo(2)
        val cursor2 = delta["cursor"].asLong()

        Thread.sleep(5)
        node.datasetCommand(ordersId, "retire-dataset", "{}", Who.EDITOR).assertOk()
        val retiredDelta = node.get("/analytics-catalog/publications?app=eshop-web&since=$cursor2", Who.VIEWER)
            .assertOk().json
        val retiredDesc = retiredDelta["datasets"].values().single { it["name"].asString() == ordersId }
        retiredDesc["status"].asString().assert().isEqualTo("RETIRED")
        retiredDesc["storage"]["table"].asString().assert().isEmpty()
        retiredDesc["schema"]["fields"].size().assert().isEqualTo(0)
        retiredDesc["accessSources"].size().assert().isEqualTo(0)
        node.get("/analytics-catalog/publications?app=eshop-web", Who.VIEWER).assertOk().json["datasets"].values()
            .none { it["name"].asString() == ordersId }.assert().isTrue()
    }

    private fun assertWithdrawal(desc: tools.jackson.databind.JsonNode) {
        desc["status"].asString().assert().isEqualTo("RETIRED")
        desc["storage"]["table"].asString().assert().isEmpty()
        desc["schema"]["fields"].size().assert().isEqualTo(0)
        desc["accessSources"].size().assert().isEqualTo(0)
    }

    @Test
    fun `incremental feed withdraws datasets when retargeted away or when a channel is removed`() {
        val sourceId = prepareSource("withdraw_orders")
        val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "withdraw_orders")
        val def = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"columns":[{"name":"order_id","from":"o.order_id"},{"name":"total","from":"o.total"}]}"""
        node.datasetCommand(
            datasetId,
            "draft-dataset",
            """{"context":"shop","name":"withdraw_orders","definition":$def,"title":"Withdraw"}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        node.datasetCommand(
            datasetId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"apps":["app-a"],"contexts":[],"tags":[],"catalogHosted":true},"channels":{"canary":1,"stable":1},"appOverrides":{}}}""",
            Who.EDITOR,
        ).assertOk()

        val initialAppA = node.get("/analytics-catalog/publications?app=app-a&channel=canary", Who.VIEWER)
            .assertOk().json
        initialAppA["datasets"].values().single { it["name"].asString() == datasetId }["status"].asString()
            .assert().isEqualTo("PUBLISHED")
        val cursor1 = initialAppA["cursor"].asLong()

        // Retarget away from app-a to app-b: full poll omits it, incremental poll emits a RETIRED withdrawal tombstone.
        Thread.sleep(5)
        node.datasetCommand(
            datasetId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"apps":["app-b"],"contexts":[],"tags":[],"catalogHosted":true},"channels":{"canary":1,"stable":1},"appOverrides":{}}}""",
            Who.EDITOR,
        ).assertOk()
        node.get("/analytics-catalog/publications?app=app-a&channel=canary", Who.VIEWER)
            .assertOk().json["datasets"].values().none { it["name"].asString() == datasetId }.assert().isTrue()
        val retargetDelta = node.get(
            "/analytics-catalog/publications?app=app-a&channel=canary&since=$cursor1",
            Who.VIEWER,
        ).assertOk().json
        assertWithdrawal(retargetDelta["datasets"].values().single { it["name"].asString() == datasetId })

        // Remove canary channel (leaving only alpha, no stable fallback): incremental poll on canary withdraws for app-b.
        val cursor2 = node.get("/analytics-catalog/publications?app=app-b&channel=canary", Who.VIEWER)
            .assertOk().json["cursor"].asLong()
        Thread.sleep(5)
        node.datasetCommand(
            datasetId,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"apps":["app-b"],"contexts":[],"tags":[],"catalogHosted":true},"channels":{"alpha":1},"appOverrides":{}}}""",
            Who.EDITOR,
        ).assertOk()
        node.get("/analytics-catalog/publications?app=app-b&channel=canary", Who.VIEWER)
            .assertOk().json["datasets"].values().none { it["name"].asString() == datasetId }.assert().isTrue()
        val channelDelta = node.get(
            "/analytics-catalog/publications?app=app-b&channel=canary&since=$cursor2",
            Who.VIEWER,
        ).assertOk().json
        assertWithdrawal(channelDelta["datasets"].values().single { it["name"].asString() == datasetId })
    }

    @Test
    fun `publications feed carries semantic annotations and KPI metrics`() {
        val sourceId = prepareSource("kpi_orders")
        val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "kpi_orders")
        val definition = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"description":"Orders with KPIs","columns":[""" +
            """{"name":"order_id","from":"o.order_id","group":"order","semantic":{"type":"REFERENCE","contextName":"shop","aggregateName":"order","tenantField":"tenant_id"}},""" +
            """{"name":"total","from":"o.total","description":"Order total","group":"finance","exactNumber":true,"semantic":{"type":"MONEY","currency":"CNY","scale":2}}],""" +
            """"metrics":[{"name":"gmv","kind":"SUM","field":"total","title":"GMV","semantic":{"type":"MONEY","currency":"CNY","scale":2},"group":"revenue"}]}"""
        node.datasetCommand(
            datasetId,
            "draft-dataset",
            """{"context":"shop","name":"kpi_orders","definition":$definition,"title":"KPI Orders"}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        node.datasetCommand(
            datasetId,
            "promote-dataset-channel",
            """{"channel":"canary","version":1}""",
            Who.EDITOR,
        ).assertOk()

        val feedResponse = node.get("/analytics-catalog/publications?channel=canary", Who.VIEWER).assertOk()
        val kpi = feedResponse.json["datasets"].values().single { it["name"].asString() == datasetId }
        kpi["description"].asString().assert().isEqualTo("Orders with KPIs")
        val total = kpi["schema"]["fields"]["total"]
        total["group"].asString().assert().isEqualTo("finance")
        total["exactNumber"].asBoolean().assert().isTrue()
        total["semantic"]["currency"].asString().assert().isEqualTo("CNY")
        val metric = kpi["metrics"].values().single()
        metric["name"].asString().assert().isEqualTo("gmv")
        metric["metric"].asString().assert().isEqualTo("sum")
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
        const val FEED = "/analytics-catalog/publications"
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
    }
}
