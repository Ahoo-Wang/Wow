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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.backend.BackendFreshnessAware
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies the `Wow-Freshness` HTTP response header contract (#10343):
 * - Always present on snapshot, events, and dataset query answers (200 JSON, 200 SSE empty & non-empty, 404 single
 *   no-match), descriptors (200), and descriptor 304 responses.
 * - Never defaults silently to `current`: absent freshness source answers `unknown`.
 * - Absent on `GET /wow/dataset`, `wow.query.dataset-not-found`, and malformed query error responses.
 */
class ReadFreshnessRoutesTest {
    private val sales = DatasetName.of(CONTEXT, "sales")
    private val salesDataset = QueryDataset.of(sales) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id", "owner_id").forEach { name ->
            field(name) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
    }

    @Test
    fun `snapshot and events queries without a freshness source answer Wow-Freshness unknown, including single 404`() {
        val node = QueryNode()
        val list = """{"kind":"list","filter":{"op":"match-all"}}"""
        val singleMissing = """{"kind":"single","filter":{"op":"aggregate-id","value":"missing"}}"""

        val snapshotList = node.http.post("/shop/cart/snapshot/query", list)
        snapshotList.status.assert().isEqualTo(200)
        snapshotList.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")

        val eventsList = node.http.post("/shop/cart/events/query", list)
        eventsList.status.assert().isEqualTo(200)
        eventsList.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")

        val single404 = node.http.post("/shop/cart/snapshot/query", singleMissing)
        single404.status.assert().isEqualTo(404)
        single404.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")

        val eventsSingle404 = node.http.post("/shop/cart/events/query", singleMissing)
        eventsSingle404.status.assert().isEqualTo(404)
        eventsSingle404.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
    }

    @Test
    fun `QueryEngine built without a freshness source answers unknown for every model`() {
        val storage = InMemoryQueryStorage()
        val rows = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(salesDataset))
        val node = HttpNode(manifest = queryManifest()) { log ->
            val engine = QueryEngine.Builder(queryManifest())
                .snapshots(storage)
                .events(InMemoryEventQueryStorage.of(log))
                .datasets(datasets, rows)
                .datasetVisibility { _, _ -> true }
                .build()
            HttpQueries.of(engine, displayShared = true)
        }
        val list = """{"kind":"list","filter":{"op":"match-all"}}"""
        node.post(
            "/shop/cart/snapshot/query",
            list
        ).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
        node.get("/shop/cart/snapshot/query").headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
        node.post("/shop/cart/events/query", list)
            .headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
        node.get("/shop/cart/events/query")
            .headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
        val dsAnswer = node.post("/wow/dataset/shop/sales/query", list)
        dsAnswer.status.assert().withFailMessage { "${dsAnswer.status}: ${dsAnswer.body}" }.isEqualTo(200)
        dsAnswer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
        node.get("/wow/dataset/shop/sales/query")
            .headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("unknown")
        // Dataset listing and malformed errors omit Wow-Freshness.
        node.get("/wow/dataset").headers.getFirst(WowHeaders.FRESHNESS).assert().isNull()
        node.post("/wow/dataset/shop/missing/query", list).let { missing ->
            missing.status.assert().isEqualTo(404)
            missing.headers.getFirst(WowHeaders.FRESHNESS).assert().isNull()
        }
        node.post("/shop/cart/snapshot/query", """{"kind":"bogus"}""").let { bad ->
            bad.status.assert().isEqualTo(400)
            bad.headers.getFirst(WowHeaders.FRESHNESS).assert().isNull()
        }
    }

    @Test
    fun `all four freshness values propagate across JSON, SSE, descriptor 200, 304, and single 404`() {
        val signal = AtomicReference(FreshnessSignal.CURRENT)
        val rows = InMemoryDatasetStorage()
        rows.put(
            "sales",
            listOf(
                WowJson.mapper.createObjectNode()
                    .put("id", "s-1")
                    .put("tenant_id", TENANT)
                    .put("owner_id", "alice"),
            ),
        )
        val datasets = QueryDatasets(listOf(salesDataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = rows, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val datasetGateways = DatasetQueryGateways.of(datasets, catalog, rows) { signal.get() }
        val node = HttpNode(manifest = queryManifest()) { log ->
            HttpQueries(
                snapshots = listOf(cartSnapshots(InMemoryQueryStorage(), freshness = { signal.get() })),
                events = listOf(cartEvents(log, freshness = { signal.get() })),
                datasets = datasetGateways,
                datasetVisibility = DatasetVisibility { _, _ -> true },
                displayShared = true,
            )
        }
        val list = """{"kind":"list","filter":{"op":"match-all"},"limit":10}"""
        val singleMissing = """{"kind":"single","filter":{"op":"id","value":"missing"}}"""
        val cases = listOf(
            FreshnessSignal.CURRENT to ReadFreshness.CURRENT.wire,
            FreshnessSignal.UNKNOWN to ReadFreshness.UNKNOWN.wire,
            FreshnessSignal.LAGGING to ReadFreshness.BEHIND.wire,
            FreshnessSignal.REBUILDING to ReadFreshness.REBUILDING.wire,
            FreshnessSignal.HELD to ReadFreshness.BEHIND.wire,
        )
        cases.forEach { (currentSignal, expected) ->
            signal.set(currentSignal)
            assertAllRoutesReport(node, expected, list, singleMissing)
        }
    }

    private fun assertAllRoutesReport(node: HttpNode, expected: String, list: String, singleMissing: String) {
        node.post("/wow/dataset/shop/sales/query", list)
            .headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo(expected)
        node.post("/wow/dataset/shop/sales/query", singleMissing).let { notFound ->
            notFound.status.assert().isEqualTo(404)
            notFound.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo(expected)
        }
        assertSseFreshness(node, "/wow/dataset/shop/sales/query", list, expected)
        val described = node.get("/wow/dataset/shop/sales/query")
        described.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo(expected)
        node.client.get().uri("/wow/dataset/shop/sales/query")
            .header(HttpHeaders.IF_NONE_MATCH, checkNotNull(described.headers.eTag))
            .header("X-User", "alice")
            .answer()
            .let { notModified ->
                notModified.status.assert().isEqualTo(304)
                notModified.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo(expected)
            }
        assertSseFreshness(node, "/shop/cart/snapshot/query", list, expected)
        node.post("/shop/cart/events/query", list)
            .headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo(expected)
    }

    @Test
    fun `snapshot and events routes report rebuilding and behind from a BackendFreshnessAware store (#10373)`() {
        val snapshotSignal = AtomicReference<FreshnessSignal?>(null)
        val eventsSignal = AtomicReference<FreshnessSignal?>(null)

        fun wrap(
            delegate: QueryBindings<AggregateType>,
            signal: AtomicReference<FreshnessSignal?>,
        ): QueryBindings<AggregateType> = QueryBindings { type ->
            val inner = delegate.binding(type) ?: return@QueryBindings null
            val backend = object : QueryBackend by inner.backend, BackendFreshnessAware {
                override fun freshnessSignal(): FreshnessSignal? = signal.get()
            }
            val storage = object : QueryStorageAdapter {
                override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                    // Simulate ddl: auto recording rewrite debt when schema loads on the first query.
                    signal.compareAndSet(null, FreshnessSignal.REBUILDING)
                    return inner.storage.facts(logicalSchema)
                }
            }
            QueryBackendBinding.of(backend, storage)
        }

        val currentSource = object : ReadFreshnessSource {
            override fun snapshots(type: AggregateType): FreshnessSignal = FreshnessSignal.CURRENT
            override fun events(type: AggregateType): FreshnessSignal = FreshnessSignal.CURRENT
            override fun dataset(dataset: QueryDataset): FreshnessSignal = FreshnessSignal.CURRENT
        }
        val node = HttpNode(manifest = queryManifest()) { log ->
            val engine = QueryEngine.Builder(queryManifest())
                .snapshots(wrap(InMemoryQueryStorage(), snapshotSignal))
                .events(wrap(InMemoryEventQueryStorage.of(log), eventsSignal))
                .freshness(currentSource)
                .build()
            HttpQueries.of(engine, displayShared = true)
        }
        val list = """{"kind":"list","filter":{"op":"match-all"},"limit":10}"""
        val singleMissing = """{"kind":"single","filter":{"op":"aggregate-id","value":"missing"}}"""

        // Very first query on both snapshot and events routes loads the schema and immediately answers rebuilding.
        for (path in listOf("/shop/cart/snapshot/query", "/shop/cart/events/query")) {
            node.post(path, list).let { answer ->
                answer.status.assert().isEqualTo(200)
                answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            }
            node.post(path, singleMissing).let { notFound ->
                notFound.status.assert().isEqualTo(404)
                notFound.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            }
            assertSseFreshness(node, path, list, "rebuilding")
            val described = node.get(path)
            described.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            node.client.get().uri(path)
                .header(HttpHeaders.IF_NONE_MATCH, checkNotNull(described.headers.eTag))
                .header("X-User", "alice")
                .answer()
                .let { notModified ->
                    notModified.status.assert().isEqualTo(304)
                    notModified.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
                }
        }

        // Refused documents hold the rewrite at behind on both routes.
        snapshotSignal.set(FreshnessSignal.HELD)
        eventsSignal.set(FreshnessSignal.HELD)
        for (path in listOf("/shop/cart/snapshot/query", "/shop/cart/events/query")) {
            node.post(path, list).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("behind")
            node.get(path).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("behind")
        }

        // Once the rewrite ends, both routes return to current.
        snapshotSignal.set(null)
        eventsSignal.set(null)
        for (path in listOf("/shop/cart/snapshot/query", "/shop/cart/events/query")) {
            node.post(path, list).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
            node.get(path).headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
        }
    }

    private fun assertSseFreshness(node: HttpNode, path: String, body: String, expected: String) {
        node.client.post().uri(path)
            .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header("X-User", "alice")
            .bodyValue(body)
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(WowHeaders.FRESHNESS, expected)
    }
}
