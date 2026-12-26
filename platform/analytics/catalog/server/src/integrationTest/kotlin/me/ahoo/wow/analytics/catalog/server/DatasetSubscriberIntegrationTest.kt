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
import me.ahoo.wow.analytics.catalog.testing.startSubscriber
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.server.WowServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/**
 * The two real ends of the publication feed: an analytics catalog over ClickHouse, and another service that subscribes
 * to it with `wow-analytics-catalog-client`. What the catalog publishes, the subscriber answers itself, each caller the
 * rows of its tenant with the values masked as the catalog's review says; what the catalog retires, it drops; and
 * without the catalog it starts from the copy it saved.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetSubscriberIntegrationTest {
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
            CREATE TABLE $DATABASE.orders (
                tenant String,
                order_id String,
                phone String,
                amount Decimal(18, 2)
            ) ENGINE = MergeTree ORDER BY (tenant, order_id)
            """.trimIndent(),
        )
        execute(
            """
            INSERT INTO $DATABASE.orders VALUES
            ('t1', 'o1', '13812345678', 120.50),
            ('t2', 'o2', '13987654321', 88.00)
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

    private val warehouse: Array<Pair<String, Any>> = arrayOf(
        "wow.clickhouse.endpoint" to container.httpUrl,
        "wow.clickhouse.username" to container.username,
        "wow.clickhouse.password" to container.password,
        "wow.clickhouse.database" to DATABASE,
    )

    /** The subscriber of the catalog at [endpoint], which it asks as a reader, its copy saved in [saved]. */
    private fun subscriber(endpoint: String, saved: Path, vararg properties: Pair<String, Any>): WowServer =
        startSubscriber(
            *warehouse,
            "$SUBSCRIPTION.enabled" to true,
            "$SUBSCRIPTION.endpoint" to endpoint,
            "$SUBSCRIPTION.app" to APP,
            "$SUBSCRIPTION.lkg-path" to saved.resolve(COPY),
            "$SUBSCRIPTION.headers.[${DevelopmentHeaders.USER}]" to "dataset-subscriber",
            "$SUBSCRIPTION.headers.[${DevelopmentHeaders.TENANT}]" to AnalyticsCatalogContext.TENANT_ID,
            "$SUBSCRIPTION.headers.[${DevelopmentHeaders.ROLES}]" to AnalyticsCatalogRoles.VIEWER,
            *properties,
        )

    @Test
    fun `another service should serve what the catalog publishes, drop what it retires and start without it`(
        @TempDir saved: Path,
    ) {
        val catalog = startCatalog(
            *warehouse,
            "wow.analytics.catalog.databases" to DATABASE,
            "wow.analytics.catalog.connection" to "warehouse",
            "wow.analytics.catalog.watch.enabled" to false,
            "wow.analytics.catalog.datasets.database" to VIEWS,
        )
        val endpoint = try {
            val sourceId = reviewedSource(catalog)
            publish(catalog, sourceId, KEPT)
            publish(catalog, sourceId, RETIRED)
            val base = catalog.server.http.base.toString()

            subscriber(base, saved, "$SUBSCRIPTION.poll-interval" to "200ms").use { subscriber ->
                // A service of its own: none of the catalog's routes is there.
                subscriber.http.get(FEED, Who.VIEWER.headers).status.assert().isEqualTo(NOT_FOUND)
                eventually("both datasets served") { subscriber.served() == setOf("shop.$KEPT", "shop.$RETIRED") }
                assertScopedAndMasked(subscriber, KEPT)
                assertScopedAndMasked(subscriber, RETIRED)

                catalog.datasetCommand(datasetId(RETIRED), "retire-dataset", "{}", Who.EDITOR).assertOk()
                eventually("the retired dataset dropped") { subscriber.served() == setOf("shop.$KEPT") }
                subscriber.query(RETIRED, "t1").status.assert().isEqualTo(NOT_FOUND)
                assertScopedAndMasked(subscriber, KEPT)
                // The copy is written after the datasets are applied.
                eventually("the saved copy without the retired dataset") {
                    val copy = saved.listDirectoryEntries("$COPY.*").singleOrNull()?.readText().orEmpty()
                    "shop.$KEPT" in copy && "shop.$RETIRED" !in copy
                }

                // Close the catalog while the subscriber is still running: it serves on from memory.
                catalog.close()
                eventually("live subscriber degraded on unreachable catalog") {
                    val health = subscriber.http.get("/actuator/health").assertOk()
                        .json["components"]["wowDatasetCatalog"]
                    health["status"].asString() == "DEGRADED" &&
                        health["details"]["degraded"].asString() == "catalog-unreachable" &&
                        !health["details"]["servingLkg"].asBoolean()
                }
                subscriber.served().assert().isEqualTo(setOf("shop.$KEPT"))
                assertScopedAndMasked(subscriber, KEPT)
                subscriber.query(RETIRED, "t1").status.assert().isEqualTo(NOT_FOUND)
            }
            base
        } finally {
            catalog.close()
        }

        // The catalog is stopped, and the subscriber starts again from the saved copy.
        subscriber(endpoint, saved, "$SUBSCRIPTION.request-timeout" to "1s").use { subscriber ->
            subscriber.served().assert().isEqualTo(setOf("shop.$KEPT"))
            assertScopedAndMasked(subscriber, KEPT)
            subscriber.query(RETIRED, "t1").status.assert().isEqualTo(NOT_FOUND)
            val health = subscriber.http.get("/actuator/health").assertOk().json["components"]["wowDatasetCatalog"]
            health["status"].asString().assert().isEqualTo("DEGRADED")
            health["details"]["degraded"].asString().assert().isEqualTo("catalog-unreachable")
            health["details"]["servingLkg"].asBoolean().assert().isTrue()
        }
    }

    /** The orders' source, a row's tenant its `tenant` and its phone shown by its first three digits. */
    private fun reviewedSource(catalog: CatalogNode): String {
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, "orders")
        catalog.command(sourceId, "draft-source", """{"database":"$DATABASE","table":"orders"}""").assertOk()
        catalog.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        catalog.command(
            sourceId,
            "review-source-sensitivity",
            """{"fields":[{"path":"tenant"},{"path":"order_id"},{"path":"amount"},""" +
                """{"path":"phone","level":"display","keepPrefix":3}]}""",
        ).assertOk()
        catalog.command(
            sourceId,
            "mark-source-reviewed",
            "{}",
            Who.APPROVER,
            ifMatch = catalog.sourceVersionTag(sourceId),
        ).assertOk()
        return sourceId
    }

    /** Publishes the dataset [name] of the orders, for the subscriber's application alone. */
    private fun publish(catalog: CatalogNode, sourceId: String, name: String) {
        val definition = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
            """"columns":[{"name":"order_id","from":"o.order_id"},{"name":"phone","from":"o.phone"},""" +
            """{"name":"amount","from":"o.amount"}]}"""
        val id = datasetId(name)
        catalog.datasetCommand(
            id,
            "draft-dataset",
            """{"context":"shop","name":"$name","title":"Orders","definition":$definition}""",
            Who.EDITOR,
        ).assertOk()
        catalog.datasetCommand(id, "publish-dataset", "{}", Who.EDITOR).assertOk()
        catalog.datasetCommand(
            id,
            "configure-dataset-distribution",
            """{"distribution":{"targets":{"apps":["$APP"],"catalogHosted":false}}}""",
            Who.EDITOR,
        ).assertOk()
    }

    private fun datasetId(name: String): String = AnalyticsCatalogContext.datasetIdOf("shop", name)

    /** Each tenant reads its own order of [dataset], the phone masked. */
    private fun assertScopedAndMasked(subscriber: WowServer, dataset: String) {
        mapOf(
            "t1" to Order("o1", "138", "12345678"),
            "t2" to Order("o2", "139", "87654321")
        ).forEach { (tenant, order) ->
            val row = subscriber.query(dataset, tenant).assertOk().json["list"].values().single()
            row["order_id"].asString().assert().isEqualTo(order.id)
            row["phone"].asString().assert().startsWith(order.shown).doesNotContain(order.hidden)
        }
    }

    /** An order, and the digits of its phone a reader is [shown] and those [hidden] from it. */
    private class Order(val id: String, val shown: String, val hidden: String)

    /** The names of the datasets this node serves. */
    private fun WowServer.served(): Set<String> =
        http.get("/wow/dataset", reader("t1")).assertOk().json["datasets"].values()
            .map { dataset: JsonNode -> dataset["name"].asString() }.toSet()

    private fun WowServer.query(dataset: String, tenant: String) = http.post(
        "/wow/dataset/shop/$dataset/query",
        """{"kind":"list","filter":{"op":"match-all"}}""",
        reader(tenant),
    )

    private fun reader(tenant: String): Map<String, String> =
        mapOf(DevelopmentHeaders.USER to "reader", DevelopmentHeaders.TENANT to tenant)

    private companion object {
        const val DATABASE = "wow_dataset_subscriber_it"
        const val VIEWS = "wow_datasets_subscriber_it"
        const val FEED = "/analytics-catalog/publications"
        const val SUBSCRIPTION = "wow.query.dataset.catalog"
        const val APP = "shop-web"
        const val COPY = "datasets.json"

        /** The dataset the catalog publishes and keeps. */
        const val KEPT = "open_orders"

        /** The dataset the catalog publishes, and retires. */
        const val RETIRED = "old_orders"
        const val NOT_FOUND = 404
    }
}
