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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationNotification
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPublicationSignal
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.http.codec.ServerSentEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Contract tests for `GET /analytics-catalog/publications/events` (SSE Pull-on-Notify) and semantic/KPI metric
 * passthrough on `GET /analytics-catalog/publications`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetPublicationsSseTest {
    private val node = startCatalog(
        "wow.analytics.catalog.watch.enabled" to false,
        "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
        sources = listOf(MemoryWarehouseConfiguration::class.java),
    )
    private val warehouse = node.context.getBean(MemoryWarehouse::class.java)
    private val views = node.context.getBean(MemoryDatasetWarehouse::class.java)
    private val events = node.context.getBean(DatasetPublicationEvents::class.java)

    @AfterAll
    fun close() {
        node.close()
    }

    @Test
    fun `sse publications events endpoint enforces auth and channel validation`() {
        node.get("/analytics-catalog/publications/events", Who(emptyMap()))
            .assertProblem(401, "wow.auth.unauthenticated")
        node.get("/analytics-catalog/publications/events", Who.NOBODY_IN_PARTICULAR)
            .assertProblem(403, "wow.auth.forbidden")
        node.get("/analytics-catalog/publications/events?channel=bad+channel", Who.VIEWER)
            .assertProblem(400, "wow.request.malformed")
    }

    private fun registerSseOrdersSource(): String {
        warehouse.put(
            WarehouseTable(
                database = MemoryWarehouse.DATABASE,
                name = "sse_orders",
                tableEngine = "MergeTree",
                uuid = "u-sse-orders",
                columns = listOf(
                    SourceColumn("tenant", "String"),
                    SourceColumn("order_id", "String"),
                    SourceColumn("amount", "Decimal(18, 2)"),
                ),
            ),
        )
        views.columnTypes["amount"] = "Decimal(18, 2)"
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, "sse_orders")
        node.command(
            sourceId,
            "draft-source",
            """{"database":"${MemoryWarehouse.DATABASE}","table":"sse_orders"}"""
        ).assertOk()
        node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
        node.command(
            sourceId,
            "review-source-sensitivity",
            """{"fields":[{"path":"tenant"},{"path":"order_id"}]}"""
        ).assertOk()
        node.command(sourceId, "mark-source-reviewed", "{}", Who.APPROVER).assertOk()
        return sourceId
    }

    private suspend fun verifyLiveRetireSseFrame(datasetId: String) {
        val sseUri = java.net.URI.create(
            "${node.server.http.base}/analytics-catalog/publications/events?channel=stable"
        )
        val req = java.net.http.HttpRequest.newBuilder(sseUri)
            .GET()
            .header("Accept", "text/event-stream")
            .apply { Who.VIEWER.headers.forEach { (k, v) -> header(k, v) } }
            .build()
        val sseResponse = java.net.http.HttpClient.newHttpClient()
            .send(req, java.net.http.HttpResponse.BodyHandlers.ofLines())
        sseResponse.statusCode().assert().isEqualTo(200)
        sseResponse.headers().firstValue("Content-Type").orElse("").assert().contains("text/event-stream")
        sseResponse.headers().firstValue("Cache-Control").orElse("").assert().isEqualTo("no-cache")
        sseResponse.headers().firstValue("X-Accel-Buffering").orElse("").assert().isEqualTo("no")
        val connected = CompletableDeferred<Unit>()
        coroutineScope {
            val sseData = async(Dispatchers.IO) {
                sseResponse.body().use { lines ->
                    lines.iterator().asSequence()
                        .firstOrNull { line ->
                            if (line.startsWith(":") && line.contains("connected")) {
                                connected.complete(Unit)
                            }
                            line.startsWith("data:") && line.contains("\"RETIRED\"")
                        }
                        ?.removePrefix("data:")?.trim()
                }
            }
            try {
                withTimeout(WAIT_TIMEOUT) { connected.await() }
                node.datasetCommand(datasetId, "retire-dataset", "{}", Who.EDITOR).assertOk()
                val retiredJson = withTimeout(WAIT_TIMEOUT) { sseData.await() }
                retiredJson.assert().isNotNull()
                retiredJson!!.assert()
                    .contains("\"name\":\"shop.sse_orders\"")
                    .contains("\"channel\":\"stable\"")
                    .contains("\"status\":\"RETIRED\"")
            } finally {
                if (!sseData.isCompleted) {
                    sseResponse.body().close()
                    sseData.cancel()
                }
            }
        }
    }

    /**
     * Subscribes on [Dispatchers.Default] before running blocking [action], then bounds only the post-command
     * notification wait with [WAIT_TIMEOUT] so slow HTTP commands never starve or expire the collector.
     */
    private suspend fun awaitNotification(
        predicate: (DatasetPublicationSignal) -> Boolean,
        action: () -> Unit,
    ): DatasetPublicationNotification = coroutineScope {
        val subscribed = CompletableDeferred<Unit>()
        val next = async(Dispatchers.Default) {
            events.stream()
                .onSubscription { subscribed.complete(Unit) }
                .first(predicate)
        }
        try {
            withTimeout(WAIT_TIMEOUT) { subscribed.await() }
            action()
            withTimeout(WAIT_TIMEOUT) { next.await() }.notification
        } finally {
            next.cancel()
        }
    }

    @Test
    fun `sse publications events pushes minimal notification on publish, rollback and retire`() {
        runBlocking {
            val sourceId = registerSseOrdersSource()
            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "sse_orders")
            val def = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
                """"columns":[{"name":"order_id","from":"o.order_id"},{"name":"amount","from":"o.amount"}]}"""
            val published = awaitNotification({ it.notification.name == "shop.sse_orders" }) {
                node.datasetCommand(
                    datasetId,
                    "draft-dataset",
                    """{"context":"shop","name":"sse_orders","definition":$def,"title":"SSE Orders"}""",
                    Who.EDITOR
                ).assertOk()
                node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
            }
            published.assert().isEqualTo(
                DatasetPublicationNotification("shop.sse_orders", "stable", 1, DatasetStatus.PUBLISHED),
            )
            val defV2 = """{"sources":[{"alias":"o","sourceId":"$sourceId"}],"subject":"o","identity":"order_id",""" +
                """"description":"Orders with KPIs","columns":[""" +
                """{"name":"order_id","from":"o.order_id","group":"order","semantic":{"type":"REFERENCE","contextName":"shop","aggregateName":"order","tenantField":"tenant"}},""" +
                """{"name":"amount","from":"o.amount","description":"Order total","group":"finance","exactNumber":true,"semantic":{"type":"MONEY","currency":"CNY","scale":2}}],""" +
                """"metrics":[{"name":"gmv","kind":"SUM","field":"amount","title":"GMV","semantic":{"type":"MONEY","currency":"CNY","scale":2},"group":"revenue"}]}"""
            val canary = awaitNotification(
                { it.notification.channel == "canary" && it.notification.catalogVersion == 2 },
            ) {
                node.datasetCommand(
                    datasetId,
                    "revise-dataset",
                    """{"definition":$defV2,"title":"SSE Orders v2"}""",
                    Who.EDITOR
                ).assertOk()
                node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
                node.datasetCommand(
                    datasetId,
                    "promote-dataset-channel",
                    """{"channel":"canary","version":2}""",
                    Who.EDITOR
                ).assertOk()
            }
            canary.assert().isEqualTo(
                DatasetPublicationNotification("shop.sse_orders", "canary", 2, DatasetStatus.PUBLISHED),
            )
            val feedResponse = node.get("/analytics-catalog/publications?channel=canary", Who.VIEWER)
            feedResponse.status.assert().isEqualTo(200)
            feedResponse.text.assert()
                .contains("\"description\":\"Orders with KPIs\"")
                .contains("\"group\":\"finance\"")
                .contains("\"exactNumber\":true")
                .contains("\"currency\":\"CNY\"")
                .contains("\"name\":\"gmv\"")
                .contains("\"metric\":\"sum\"")
            verifyLiveRetireSseFrame(datasetId)
        }
    }

    @Test
    fun `publication events hub filters by channel and targets and sends keep-alive heartbeats`() {
        runBlocking {
            val hub = DatasetPublicationEvents(
                heartbeatInterval = java.time.Duration.ofMillis(60),
                retryDelay = java.time.Duration.ofMillis(500),
            )
            val collected = CopyOnWriteArrayList<ServerSentEvent<String>>()
            val connected = CompletableDeferred<ServerSentEvent<String>>()
            val keepAlive = CompletableDeferred<ServerSentEvent<String>>()
            val publication = CompletableDeferred<ServerSentEvent<String>>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                hub.subscribe(
                    channel = DatasetPublicationEvents.ALL_CHANNELS,
                    app = "eshop",
                    contexts = setOf("shop"),
                    tags = setOf("kpi"),
                ).collect { frame ->
                    collected.add(frame)
                    when {
                        frame.comment() == "connected" -> connected.complete(frame)
                        frame.comment() == "keep-alive" -> keepAlive.complete(frame)
                        frame.event() == DatasetPublicationEvents.EVENT_NAME -> publication.complete(frame)
                    }
                }
            }
            try {
                // Waiting for connected and keep-alive ensures the subscription and heartbeat loop are live.
                val connectedFrame = withTimeout(WAIT_TIMEOUT) { connected.await() }
                connectedFrame.retry().assert().isEqualTo(java.time.Duration.ofMillis(500))
                withTimeout(WAIT_TIMEOUT) { keepAlive.await() }
                // Non-matching target should be filtered out before the subsequent matching target is delivered.
                hub.notify(
                    DatasetPublicationSignal(
                        notification = DatasetPublicationNotification("other.ds", "stable", 1, DatasetStatus.PUBLISHED),
                        targets = me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets(
                            apps = setOf("other-app")
                        ),
                    ),
                )
                // Matching target on canary channel should be delivered under '*' wildcard.
                hub.notify(
                    DatasetPublicationSignal(
                        notification = DatasetPublicationNotification("shop.ds", "canary", 3, DatasetStatus.PUBLISHED),
                        targets = me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets(
                            apps = setOf("eshop")
                        ),
                    ),
                )
                withTimeout(WAIT_TIMEOUT) { publication.await() }
            } finally {
                job.cancelAndJoin()
            }
            val dataFrames = collected.filter { it.event() == DatasetPublicationEvents.EVENT_NAME }
            dataFrames.assert().hasSize(1)
            dataFrames.single().data()!!.assert().contains("\"name\":\"shop.ds\"").contains("\"channel\":\"canary\"")
        }
    }

    private fun semanticField(
        type: String,
        semantic: me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic,
        enumValues: List<me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue> = emptyList(),
    ) = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField(
        types = listOf(type),
        enumValues = enumValues,
        semantic = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic.from(semantic),
    )

    private fun richDescriptorFields() = mapOf(
        "tenant_id" to me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetField(types = listOf("string"), nullable = false),
        "d_date" to semanticField("string", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.temporalDate()),
        "d_epoch" to semanticField("integer", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.temporalEpoch("SECONDS")),
        "d_fmt" to semanticField("string", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.temporalFormatted("yyyy-MM-dd")),
        "d_dec" to semanticField("decimal", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.decimal(4)),
        "d_money" to semanticField("decimal", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.money(currency = "CNY", scale = 2))
            .copy(group = "finance", exactNumber = true),
        "d_dur" to semanticField("integer", me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.duration("MILLISECONDS")),
        "d_ref" to semanticField(
            "string",
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.reference("shop", "order", "tenant_id"),
            listOf(me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue("A", "Alpha")),
        ),
    )

    @Test
    fun `toQueryDataset decodes all PublishedDatasetSemantic variants and enumValues`() {
        val descriptor = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetDescriptor(
            name = "shop.rich",
            context = "shop",
            dataset = "rich",
            channel = "stable",
            catalogVersion = 1,
            etag = "e1",
            status = DatasetStatus.PUBLISHED,
            title = "Rich",
            description = "Rich semantic dataset",
            tags = setOf("sales"),
            scope = me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope(tenant = "tenant_id"),
            storage = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetStorage(
                "clickhouse",
                "wow_datasets.ds_shop_rich_v1"
            ),
            metrics = listOf(
                me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric(
                    name = "gmv",
                    title = "GMV",
                    metric = "sum",
                    field = "d_money",
                    semantic = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSemantic.from(
                        me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic.money(
                            currency = "CNY",
                            scale = 2
                        ),
                    ),
                    group = "revenue",
                ),
                me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetMetric(
                    name = "order_cnt",
                    metric = "count",
                    filter = me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricFilter(
                        field = "d_ref",
                        value = "A"
                    ),
                ),
            ),
            schema = me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetSchema(richDescriptorFields()),
        )
        val queryDataset = PublishedDatasetDescriptors.toQueryDataset(descriptor)
        queryDataset.description.assert().isEqualTo("Rich semantic dataset")
        queryDataset.tags.assert().containsExactly("sales")
        queryDataset.fieldGroups.assert().isEqualTo(mapOf(me.ahoo.wow.api.query.QueryField("d_money") to "finance"))
        queryDataset.exactNumbers.assert().isEqualTo(mapOf(me.ahoo.wow.api.query.QueryField("d_money") to true))
        queryDataset.metrics.map { it.name }.assert().containsExactly("gmv", "order_cnt")
        queryDataset.declaration.fields.keys.map { it.path }.assert()
            .containsExactlyInAnyOrder("tenant_id", "d_date", "d_epoch", "d_fmt", "d_dec", "d_money", "d_dur", "d_ref")
        listOf("d_money", "d_dur", "d_dec").forEach { name ->
            (
                queryDataset.declaration.fields.getValue(me.ahoo.wow.api.query.QueryField(name)).semanticType
                is me.ahoo.wow.query.schema.DeclarationValue.Set
                ).assert().isTrue()
        }
    }

    private companion object {
        val WAIT_TIMEOUT = 30.seconds
    }
}
