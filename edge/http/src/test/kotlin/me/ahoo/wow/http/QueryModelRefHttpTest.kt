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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.Observation
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies the exact [QueryModelRef] seen by [ReadAuthorizer] and [QueryObserver] (start, completion, error, and
 * non-null [QueryAudit.ref] on pre-schema refusals) over HTTP routes for snapshot query, events query, dataset query,
 * state read, trace, and descriptors.
 */
class QueryModelRefHttpTest {
    private val salesName = DatasetName.of("shop", "sales")
    private val snapshotRef = QueryModelRef.Snapshot(cartType)
    private val eventsRef = QueryModelRef.Events(cartType)
    private val datasetRef = QueryModelRef.Dataset(salesName)

    @Test
    @Suppress("LongMethod")
    fun `HTTP routes deliver exact QueryModelRef to ReadAuthorizer and QueryObserver across all operations`() {
        val authorized = CopyOnWriteArrayList<ReadAction>()
        val started = CopyOnWriteArrayList<Pair<QueryModelRef, QueryType>>()
        val completed = CopyOnWriteArrayList<Pair<QueryModelRef, QueryType>>()
        val errored = CopyOnWriteArrayList<Pair<QueryModelRef, QueryType>>()
        val audited = CopyOnWriteArrayList<QueryAudit>()

        val authorizer = ReadAuthorizer { _, read ->
            authorized += read
            Authorization.Allowed
        }
        val observer = object : QueryObserver {
            override val audits: Boolean = true

            override fun start(ref: QueryModelRef, queryType: QueryType): Observation {
                started += ref to queryType
                return Observation.NONE
            }

            override fun onComplete(ref: QueryModelRef, queryType: QueryType) {
                completed += ref to queryType
            }

            override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) {
                errored += ref to queryType
            }

            override fun onAudit(audit: QueryAudit) {
                audited += audit
            }
        }

        val manifest = queryManifest()
        val snapshotStorage = InMemoryQueryStorage()
        val datasetStorage = InMemoryDatasetStorage().apply {
            put(
                "sales",
                listOf(
                    WowJson.mapper.createObjectNode()
                        .put("id", "s-1")
                        .put("tenant_id", TENANT)
                        .put("owner_id", "alice"),
                ),
            )
        }
        val salesDataset = QueryDataset.of(salesName) {
            tenant("tenant_id")
            owner("owner_id")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            storage(InMemoryDatasetStorage.binding("sales"))
            listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
        }
        val http = HttpNode(manifest = manifest) { log ->
            val engine = QueryEngine.Builder(manifest)
                .snapshots(snapshotStorage)
                .events(InMemoryEventQueryStorage.of(log))
                .datasets(QueryDatasets(listOf(salesDataset)), datasetStorage)
                .readAuthorizers(listOf(authorizer))
                .observers(listOf(observer))
                .build()
            HttpQueries.of(engine, displayShared = true)
        }

        // Seed one committed cart so state read and trace both succeed.
        http.addItems(cartType.ref(TENANT, "c-1"), 1)

        val listBody = """{"kind":"list","filter":{"op":"match-all"},"limit":10}"""
        // 1. Snapshot query
        http.post("/shop/cart/snapshot/query", listBody).status.assert().isEqualTo(200)
        // 2. Events query
        http.post("/shop/cart/events/query", listBody).status.assert().isEqualTo(200)
        // 3. Dataset query
        http.post("/wow/dataset/shop/sales/query", listBody).status.assert().isEqualTo(200)
        // 4. State read
        http.get("/shop/cart/c-1/state").status.assert().isEqualTo(200)
        // 5. Trace: authorizer sees Snapshot(cartType), observer & audit see Events(cartType)
        http.get("/shop/cart/c-1/state/trace").status.assert().isEqualTo(200)
        // 6. Descriptors: authorizer sees DESCRIBE on each ref; observer never sees DESCRIBE
        http.get("/shop/cart/snapshot/query").status.assert().isEqualTo(200)
        http.get("/shop/cart/events/query").status.assert().isEqualTo(200)
        http.get("/wow/dataset/shop/sales/query").status.assert().isEqualTo(200)

        authorized.map { it.ref to it.operation }.assert().containsExactly(
            snapshotRef to QueryType.LIST,
            eventsRef to QueryType.LIST,
            datasetRef to QueryType.LIST,
            snapshotRef to QueryType.STATE,
            snapshotRef to QueryType.TRACE,
            snapshotRef to QueryType.DESCRIBE,
            eventsRef to QueryType.DESCRIBE,
            datasetRef to QueryType.DESCRIBE,
        )

        val expectedObserved = listOf(
            snapshotRef to QueryType.LIST,
            eventsRef to QueryType.LIST,
            datasetRef to QueryType.LIST,
            snapshotRef to QueryType.STATE,
            eventsRef to QueryType.TRACE,
        )
        started.assert().containsExactlyElementsOf(expectedObserved)
        completed.assert().containsExactlyElementsOf(expectedObserved)
        errored.assert().isEmpty()
        audited.map { it.ref to it.queryType }.assert().containsExactlyElementsOf(expectedObserved)

        // 7. Pre-schema budget refusal keeps non-null QueryAudit.ref with null modelVersion
        val tooLarge = """{"kind":"list","filter":{"op":"match-all"},"limit":${QueryBudget.HTTP_DEFAULT.maxListSize + 1}}"""
        http.post("/shop/cart/snapshot/query", tooLarge).status.assert().isEqualTo(400)
        http.post("/shop/cart/events/query", tooLarge).status.assert().isEqualTo(400)
        http.post("/wow/dataset/shop/sales/query", tooLarge).status.assert().isEqualTo(400)

        errored.assert().containsExactly(
            snapshotRef to QueryType.LIST,
            eventsRef to QueryType.LIST,
            datasetRef to QueryType.LIST,
        )
        val preSchemaAudits = audited.takeLast(3)
        preSchemaAudits.map { it.ref }.assert().containsExactly(snapshotRef, eventsRef, datasetRef)
        preSchemaAudits.forEach { audit ->
            audit.modelVersion.assert().isNull()
            audit.outcome.assert().isEqualTo(QueryAudit.Outcome.ERROR)
        }
    }
}
