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

    private fun verifyPagination(node: CatalogNode, prefix: String) {
        val tableName = "${prefix}_orders"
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

        // Wait until all 3 dataset snapshots are visible, then walk with limit=1.
        eventually("all three datasets visible in paged feed") {
            walkFeed(node, app, since = null).first == ids
        }
        val (fullNames, fullCursors) = walkFeed(node, app, since = null)
        fullNames.assert().containsExactlyElementsOf(ids)
        fullCursors.distinct().assert().hasSize(1)

        // Retire the middle dataset and verify incremental pagination emits its RETIRED tombstone across pages.
        val cursorBeforeRetire = fullCursors.first()
        node.datasetCommand(ids[1], "retire-dataset", "{}", Who.EDITOR).assertOk()
        eventually("retired dataset reflected in incremental paged feed") {
            val (incEntries, _) = walkFeedStatus(node, app, since = cursorBeforeRetire)
            incEntries[ids[1]] == "RETIRED"
        }
        val (afterRetire, _) = walkFeed(node, app, since = null)
        afterRetire.assert().containsExactly(ids[0], ids[2])
    }

    private fun walkFeed(node: CatalogNode, app: String, since: Long?): Pair<List<String>, List<Long>> {
        val names = mutableListOf<String>()
        val cursors = mutableListOf<Long>()
        var after: String? = null
        do {
            val page = node.get(pagedQuery(app, since, after), Who.VIEWER).assertOk().json
            cursors += page["cursor"].asLong()
            page["datasets"].values().forEach { names += it["name"].asString() }
            after = page["next"].takeUnless { it.isNull }?.asString()
        } while (after != null)
        return names to cursors
    }

    private fun walkFeedStatus(node: CatalogNode, app: String, since: Long?): Pair<Map<String, String>, List<Long>> {
        val statuses = linkedMapOf<String, String>()
        val cursors = mutableListOf<Long>()
        var after: String? = null
        do {
            val page = node.get(pagedQuery(app, since, after), Who.VIEWER).assertOk().json
            cursors += page["cursor"].asLong()
            page["datasets"].values().forEach { statuses[it["name"].asString()] = it["status"].asString() }
            after = page["next"].takeUnless { it.isNull }?.asString()
        } while (after != null)
        return statuses to cursors
    }

    private fun pagedQuery(app: String, since: Long?, after: String?): String = buildString {
        append("/analytics-catalog/publications?app=$app&limit=1")
        if (since != null) append("&since=$since")
        if (after != null) append("&after=${URLEncoder.encode(after, StandardCharsets.UTF_8)}")
    }

    private fun runSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(8)
}
