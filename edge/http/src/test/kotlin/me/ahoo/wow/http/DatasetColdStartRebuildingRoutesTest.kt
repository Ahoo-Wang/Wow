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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies that a dataset whose cold-start warehouse table does not exist yet answers exact 0 with `Wow-Freshness:
 * current` when the log is empty, and answers `Wow-Freshness: rebuilding` with `exact: false` on counts/pages once
 * commits exist in the log, returning to `current` once the table exists (#10344, #10343).
 */
class DatasetColdStartRebuildingRoutesTest {
    private val sales = DatasetName.of(CONTEXT, "sales")
    private val dataset = QueryDataset.of(sales) {
        tenant("tenant_id")
        identity("id")
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id").forEach { name ->
            field(name) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
    }

    private fun coldStartNode(
        backing: InMemoryDatasetStorage,
        tableExists: AtomicBoolean,
        logHasCommits: AtomicBoolean,
        onMissingHook: (suspend () -> Unit)? = null,
    ): HttpNode {
        val innerBinding = checkNotNull(backing.binding(dataset))
        val coldStartBackend = ColdStartDatasetBackend(
            QueryModelRef.Dataset(sales),
            innerBinding.backend,
            tableExists,
            logHasCommits,
            onMissingHook,
        )
        val coldStartStorage = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                val base = innerBinding.storage.facts(logicalSchema)
                val provisional = !tableExists.get()
                return QueryStorageFacts(
                    bindings = base.bindings,
                    capabilities = base.capabilities,
                    fullProjectionAvailable = base.fullProjectionAvailable,
                    approximateMetrics = base.approximateMetrics,
                    storage = base.storage,
                    provisional = provisional,
                    rebuilding = provisional && logHasCommits.get(),
                )
            }
        }
        val bindings = QueryBindings<QueryDataset> { key ->
            if (key.name == sales) QueryBackendBinding.of(coldStartBackend, coldStartStorage) else null
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(datasets, catalog, bindings) { FreshnessSignal.CURRENT }
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(
                datasets = gateways,
                datasetVisibility = DatasetVisibility { _, _ -> true },
                displayShared = true,
            )
        }
    }

    private class ColdStartDatasetBackend(
        override val ref: QueryModelRef,
        private val inner: QueryBackend,
        private val tableExists: AtomicBoolean,
        private val logHasCommits: AtomicBoolean,
        private val onMissingHook: (suspend () -> Unit)? = null,
    ) : QueryBackend, RebuildingAware {
        @Volatile
        private var rebuilding = false

        override val cursorPositions: CursorPositionCodec get() = inner.cursorPositions

        override fun isRebuilding(): Boolean = rebuilding

        override suspend fun checkRebuilding(): Boolean {
            rebuilding = !tableExists.get() && logHasCommits.get()
            return rebuilding
        }

        private suspend fun refresh(query: AdmittedQuery<*>): Boolean {
            if (tableExists.get()) {
                rebuilding = false
                query.markPresent()
                return true
            }
            val missingWithCommits = logHasCommits.get()
            rebuilding = missingWithCommits
            if (missingWithCommits) {
                query.markRebuilding()
                currentCoroutineContext()[RebuildingTracker]?.markRebuilding()
            }
            onMissingHook?.invoke()
            return false
        }

        override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
            if (refresh(query)) inner.stream(query).collect(::emit)
        }

        override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage {
            if (refresh(query)) return inner.page(query, window)
            return when (window) {
                is PageWindow.Offset -> BackendPage(emptyList(), total = if (window.withTotal) 0L else null)
                is PageWindow.Keyset -> BackendPage(emptyList(), positions = emptyList())
            }
        }

        override suspend fun count(query: AdmittedQuery<CountQuery>): Long =
            if (refresh(query)) inner.count(query) else 0L

        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
            if (refresh(query)) inner.aggregate(query, window).collect(::emit)
        }
    }

    @Test
    fun `cold-start dataset answers current exact 0 on empty log and rebuilding with exact false when commits exist`() {
        val backing = InMemoryDatasetStorage()
        val tableExists = AtomicBoolean(false)
        val logHasCommits = AtomicBoolean(false)
        val node = coldStartNode(backing, tableExists, logHasCommits)

        val countBody = """{"kind":"count","filter":{"op":"match-all"}}"""
        val pagedBody = """{"kind":"paged","filter":{"op":"match-all"},"total":"bounded"}"""
        val listBody = """{"kind":"list","filter":{"op":"match-all"},"limit":10}"""
        val cursorBody = """{"kind":"cursor","filter":{"op":"match-all"},"size":10}"""
        val aggBody = """{"kind":"aggregate","metrics":[{"type":"count","alias":"n"}]}"""

        // 1. Empty log: count is exact 0, Wow-Freshness is current.
        node.post(PATH, countBody, "alice").let { answer ->
            answer.status.assert().isEqualTo(200)
            answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
            answer.body!!["count"].asLong().assert().isEqualTo(0L)
            answer.body["exact"].asBoolean().assert().isTrue()
        }
        node.get(PATH, "alice").headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")

        // 2. Log has a commit while the table is still missing: marked Wow-Freshness: rebuilding and exact: false.
        logHasCommits.set(true)
        assertRebuildingCountAndPage(node, countBody, pagedBody)
        listOf(listBody, cursorBody, aggBody).forEach { body ->
            node.post(PATH, body, "alice").headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
        }
        node.client.post().uri(PATH)
            .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
            .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
            .header("X-User", "alice")
            .bodyValue(listBody)
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(WowHeaders.FRESHNESS, "rebuilding")
        val described = node.get(PATH, "alice")
        described.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
        node.client.get().uri(PATH)
            .header(HttpHeaders.IF_NONE_MATCH, checkNotNull(described.headers.eTag))
            .header("X-User", "alice")
            .answer()
            .let { unchanged ->
                unchanged.status.assert().isEqualTo(304)
                unchanged.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            }

        // 3. Sink writes the table and inserts a row: count is exact 1, single returns 200, and freshness returns to current.
        backing.put(
            "sales",
            listOf(WowJson.mapper.createObjectNode().put("id", "s-1").put("tenant_id", TENANT)),
        )
        tableExists.set(true)
        node.post(PATH, countBody, "alice").let { answer ->
            answer.status.assert().isEqualTo(200)
            answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
            answer.body!!["count"].asLong().assert().isEqualTo(1L)
            answer.body["exact"].asBoolean().assert().isTrue()
        }
        node.post(PATH, """{"kind":"single","filter":{"op":"id","value":"s-1"}}""", "alice").let { answer ->
            answer.status.assert().isEqualTo(200)
            answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
            answer.body!!["id"].asString().assert().isEqualTo("s-1")
        }
        node.get(PATH, "alice").headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
    }

    @Test
    fun `interleaved HTTP query seeing table creation does not clear rebuilding or exact false on an earlier query`(): Unit =
        runBlocking {
            val backing = InMemoryDatasetStorage()
            val tableExists = AtomicBoolean(false)
            val logHasCommits = AtomicBoolean(true)
            val enteredA = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val node = coldStartNode(backing, tableExists, logHasCommits) {
                if (enteredA.complete(Unit)) releaseA.await()
            }
            val countBody = """{"kind":"count","filter":{"op":"match-all"}}"""

            val queryA = async(Dispatchers.IO) { node.post(PATH, countBody, "alice") }
            enteredA.await()

            // Table is created and Query B answers exact 1 with Wow-Freshness: current.
            backing.put(
                "sales",
                listOf(WowJson.mapper.createObjectNode().put("id", "s-1").put("tenant_id", TENANT)),
            )
            tableExists.set(true)
            val answerB = node.post(PATH, countBody, "alice")
            answerB.status.assert().isEqualTo(200)
            answerB.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("current")
            answerB.body!!["count"].asLong().assert().isEqualTo(1L)
            answerB.body["exact"].asBoolean().assert().isTrue()

            // Query A resumes and MUST still carry Wow-Freshness: rebuilding and exact: false.
            releaseA.complete(Unit)
            val answerA = queryA.await()
            answerA.status.assert().isEqualTo(200)
            answerA.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            answerA.body!!["count"].asLong().assert().isEqualTo(0L)
            answerA.body["exact"].asBoolean().assert().isFalse()
        }

    private fun assertRebuildingCountAndPage(node: HttpNode, countBody: String, pagedBody: String) {
        node.post(PATH, countBody, "alice").let { answer ->
            answer.status.assert().isEqualTo(200)
            answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            answer.body!!["count"].asLong().assert().isEqualTo(0L)
            answer.body["exact"].asBoolean().assert().isFalse()
        }
        node.post(PATH, pagedBody, "alice").let { answer ->
            answer.status.assert().isEqualTo(200)
            answer.headers.getFirst(WowHeaders.FRESHNESS).assert().isEqualTo("rebuilding")
            answer.body!!["total"].asLong().assert().isEqualTo(0L)
            answer.body["exact"].asBoolean().assert().isFalse()
        }
    }

    private companion object {
        const val PATH = "/wow/dataset/shop/sales/query"
    }
}
