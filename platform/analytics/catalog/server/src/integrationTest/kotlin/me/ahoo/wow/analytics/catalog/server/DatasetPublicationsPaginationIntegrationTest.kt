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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Verifies keyset cursor pagination on `GET /analytics-catalog/publications` against both real snapshot backends
 * supported by the analytics catalog server: PostgreSQL and MongoDB.
 */
class DatasetPublicationsPaginationIntegrationTest {
    @Test
    fun `publications feed paginates cleanly on PostgreSQL`() {
        val postgres = WowContainers.postgres
        startCatalog(
            "spring.datasource.url" to postgres.jdbcUrl,
            "spring.datasource.username" to postgres.username,
            "spring.datasource.password" to postgres.password,
            "wow.analytics.catalog.watch.enabled" to false,
            profiles = listOf("postgres", "dev"),
            sources = listOf(MemoryWarehouseConfiguration::class.java),
        ).use { node ->
            verifyPagination(node, prefix = "pg_${runSuffix()}")
        }
    }

    @Test
    fun `publications feed paginates cleanly on MongoDB`() {
        startCatalog(
            "spring.mongodb.uri" to WowContainers.mongoReplicaSetUrl,
            "wow.mongo.database" to "wow_catalog_paging_${runSuffix()}",
            "wow.analytics.catalog.watch.enabled" to false,
            profiles = listOf("mongo", "dev"),
            sources = listOf(MemoryWarehouseConfiguration::class.java),
        ).use { node ->
            verifyPagination(node, prefix = "mg_${runSuffix()}")
        }
    }

    private fun prepareSource(node: CatalogNode, tableName: String): String {
        node.context.getBean(MemoryWarehouse::class.java).put(
            WarehouseTable(
                MemoryWarehouse.DATABASE,
                tableName,
                "u-$tableName",
                "MergeTree",
                listOf(SourceColumn("tenant", "String"), SourceColumn("order_id", "String")),
                TableReadMode.DIRECT,
            ),
        )
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, tableName)
        node.command(sourceId, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"$tableName"}""")
            .assertOk()
        node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        node.command(
            sourceId,
            "review-source-sensitivity",
            """{"fields":[{"path":"tenant"},{"path":"order_id"}]}""",
        ).assertOk()
        node.command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER, ifMatch = node.sourceVersionTag(sourceId))
            .assertOk()
        return sourceId
    }

    private fun verifyPagination(node: CatalogNode, prefix: String) {
        val sourceId = prepareSource(node, "${prefix}_orders")

        val def = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"columns":[{"name":"order_id","from":"o.order_id"}]}"""
        val app = "app-$prefix"
        val names = listOf("${prefix}_a", "${prefix}_b", "${prefix}_c")
        val ids = names.map { name ->
            val id = AnalyticsCatalogContext.datasetIdOf("shop", name)
            node.datasetCommand(
                id,
                "draft-dataset",
                """{"context":"shop","name":"$name","definition":$def,"title":"$name"}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()
            node.datasetCommand(
                id,
                "configure-dataset-distribution",
                """{"distribution":{"targets":{"apps":["$app"],"catalogHosted":true}}}""",
                Who.EDITOR,
            ).assertOk()
            id
        }

        // Wait until all 3 dataset snapshots are visible, then walk with limit=1 across multiple pages.
        eventually("all three datasets visible in paged feed") {
            walkFeed(node, app, since = null).names == ids
        }
        val fullWalk = walkFeed(node, app, since = null)
        fullWalk.names.assert().containsExactlyElementsOf(ids)
        fullWalk.cursors.distinct().assert().hasSize(1)
        fullWalk.pages.assert().isGreaterThanOrEqualTo(ids.size)
        fullWalk.tokens.size.assert().isGreaterThanOrEqualTo(ids.size - 1)

        // Retire the middle dataset and verify incremental pagination emits its RETIRED tombstone across pages.
        val cursorBeforeRetire = fullWalk.cursors.first()
        node.datasetCommand(ids[1], "retire-dataset", "{}", Who.EDITOR).assertOk()
        eventually("retired dataset reflected in incremental paged feed") {
            walkFeed(node, app, since = cursorBeforeRetire).statuses[ids[1]] == "RETIRED"
        }
        val incWalk = walkFeed(node, app, since = cursorBeforeRetire)
        incWalk.statuses[ids[1]].assert().isEqualTo("RETIRED")
        incWalk.pages.assert().isGreaterThanOrEqualTo(ids.size)
        incWalk.tokens.size.assert().isGreaterThanOrEqualTo(ids.size - 1)

        val afterRetire = walkFeed(node, app, since = null)
        afterRetire.names.assert().containsExactly(ids[0], ids[2])
        afterRetire.pages.assert().isGreaterThanOrEqualTo(2)
    }

    private data class FeedWalk(
        val names: List<String>,
        val statuses: Map<String, String>,
        val cursors: List<Long>,
        val tokens: Set<String>,
        val pages: Int,
    )

    private fun walkFeed(node: CatalogNode, app: String, since: Long?): FeedWalk {
        val names = mutableListOf<String>()
        val statuses = linkedMapOf<String, String>()
        val cursors = mutableListOf<Long>()
        val seenTokens = linkedSetOf<String>()
        var pages = 0
        var after: String? = null
        do {
            pages++
            check(pages <= MAX_WALK_PAGES) { "Feed walk exceeded $MAX_WALK_PAGES pages." }
            val page = node.get(pagedQuery(app, since, after), Who.VIEWER).assertOk().json
            cursors += page["cursor"].asLong()
            val items = page["datasets"].values().toList()
            items.size.assert().isLessThanOrEqualTo(1)
            items.forEach { item ->
                val name = item["name"].asString()
                names += name
                statuses[name] = item["status"].asString()
            }
            val next = page["next"].takeUnless { it.isNull }?.asString()
            if (next != null) {
                seenTokens.add(next).assert().describedAs("distinct next token").isTrue()
            }
            after = next
        } while (after != null)
        return FeedWalk(names, statuses, cursors, seenTokens, pages)
    }

    private fun pagedQuery(app: String, since: Long?, after: String?): String = buildString {
        append("/analytics-catalog/publications?app=$app&limit=1")
        if (since != null) append("&since=$since")
        if (after != null) append("&after=${URLEncoder.encode(after, StandardCharsets.UTF_8)}")
    }

    private fun runSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    private companion object {
        const val MAX_WALK_PAGES = 200
    }
}
