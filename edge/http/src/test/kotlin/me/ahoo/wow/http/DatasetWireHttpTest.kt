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
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders

/**
 * The HTTP contract of the datasets:
 * - `GET /wow/dataset?tag=` filtering, `ETag`/`If-None-Match` 304, `Cache-Control: private, no-cache`,
 *   and the members of an entry.
 * - `GET /wow/dataset/{context}/{dataset}/query` `ETag`/304, top-level `metrics`/`access`, 403-before-409.
 */
class DatasetWireHttpTest {
    private val ordersName = AggregateType(CONTEXT, "orders")
    private val plainName = AggregateType(CONTEXT, "plain")
    private val staleName = AggregateType(CONTEXT, "stale")

    private fun ordersDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(ordersName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        title("Orders")
        description("Wide order rows")
        tags("finance", "orders")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("orders", emptyList()))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("owner_id") { types(QueryValueType.STRING) }
        field("order_tenant_id") { types(QueryValueType.STRING) }
        field("order_id") {
            title("Order")
            types(QueryValueType.STRING)
            reference(CONTEXT, "order", tenantField = "order_tenant_id")
        }
        field("phone") { types(QueryValueType.STRING) }
        sensitive("phone", SensitivityLevel.DISPLAY)
        fieldGroup("order_id", "order")
        metric(SemanticMetricDescriptor.of("total_orders", AggregationMetric.Count("total_orders")))
    }

    private fun plainDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(plainName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        title("Plain")
        tags("ops")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("plain", emptyList()))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun staleDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(staleName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        tags("finance")
        storage(storage.put("stale", emptyList()))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }.withUnavailable("needs revision")

    private fun buildNode(
        list: List<QueryDataset>,
        storage: InMemoryDatasetStorage,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    ): HttpNode {
        val datasets = QueryDatasets(list)
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(datasets, catalog, storage, authorizer = authorizer)
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = gateways, displayShared = true)
        }
    }

    @Test
    fun `GET wow dataset returns metadata, ETag 304, Cache-Control, and filters by tag`() {
        val storage = InMemoryDatasetStorage()
        val datasets = listOf(ordersDataset(storage), plainDataset(storage), staleDataset(storage))
        val node = buildNode(datasets, storage)

        val all = node.get("/wow/dataset")
        all.status.assert().isEqualTo(200)
        val etag = all.headers.getFirst(HttpHeaders.ETAG)!!
        all.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")

        val entries = all.body!!["datasets"].associateBy { it["name"].asString() }
        val ordersEntry = entries["$CONTEXT.orders"]!!
        // A dataset is read, whatever its columns refer to: its entry names no route but its query's.
        val members = setOf("name", "context", "dataset", "title", "description", "path", "version", "tags")
        ordersEntry.propertyNames().toSet().assert().isEqualTo(members)
        ordersEntry["description"].asString().assert().isEqualTo("Wide order rows")
        ordersEntry["tags"].toList().map { it.asString() }.assert().isEqualTo(listOf("finance", "orders"))
        ordersEntry["version"].asString().assert().startsWith("sha256:")
        entries["$CONTEXT.stale"]!!.has("version").assert().isFalse()

        val notModified = node.get("/wow/dataset", headers = mapOf(HttpHeaders.IF_NONE_MATCH to etag))
        notModified.status.assert().isEqualTo(304)
        notModified.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo(etag)
        notModified.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")

        val filtered = node.get("/wow/dataset?tag=ops")
        filtered.status.assert().isEqualTo(200)
        filtered.body!!["datasets"].toList().map { it["name"].asString() }.assert().isEqualTo(listOf("$CONTEXT.plain"))
        node.get("/wow/dataset?unknown=1").status.assert().isEqualTo(400)
        node.get("/wow/dataset?tag=").status.assert().isEqualTo(400)
    }

    @Test
    fun `GET dataset descriptor matches entry version ETag, emits top-level metrics and access, and enforces 403 before 409`() {
        val storage = InMemoryDatasetStorage()
        val authorizer = ReadAuthorizer { caller, _ ->
            if (caller.subject == "allowed") Authorization.Allowed else Authorization.Denied.of("forbidden")
        }
        val node = buildNode(listOf(ordersDataset(storage), staleDataset(storage)), storage, authorizer = authorizer)

        val listEntry = node.get("/wow/dataset", user = "allowed").body!!["datasets"]
            .first { it["name"].asString() == "$CONTEXT.orders" }
        val expectedTag = "\"${listEntry["version"].asString()}\""

        val described = node.get("/wow/dataset/$CONTEXT/orders/query", user = "allowed")
        described.status.assert().isEqualTo(200)
        described.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo(expectedTag)
        described.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
        val describedBody = described.body!!
        describedBody["metrics"][0]["name"].asString().assert().isEqualTo("total_orders")
        describedBody["access"]["maskedColumns"][0].asString().assert().isEqualTo("phone")
        node.get(
            "/wow/dataset/$CONTEXT/orders/query",
            user = "allowed",
            headers = mapOf(HttpHeaders.IF_NONE_MATCH to expectedTag),
        ).status.assert().isEqualTo(304)

        val denied = node.get("/wow/dataset/$CONTEXT/stale/query", user = "blocked")
        denied.status.assert().isEqualTo(403)
        denied.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        val unavailable = node.get("/wow/dataset/$CONTEXT/stale/query", user = "allowed")
        unavailable.status.assert().isEqualTo(409)
        unavailable.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
    }

    @Test
    fun `GET wow dataset omits version when one dataset schema is unavailable without failing healthy datasets`() {
        val storage = InMemoryDatasetStorage()
        val healthy = ordersDataset(storage)
        val broken = plainDataset(storage)
        val datasets = QueryDatasets(listOf(healthy))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val healthyGateway = DatasetQueryGateways.of(datasets, catalog, storage)[healthy.name]!!
        val brokenGateway = DefaultDatasetQueryGateway(
            dataset = broken,
            backend = storage.binding(broken)!!.backend,
            schemaProvider = object : QueryModelSchemaProvider {
                override suspend fun schema(): QueryModelSchema =
                    throw QuerySchemaUnavailableException("backing table missing")
            },
        )
        val node = HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = DatasetQueryGateways(listOf(healthyGateway, brokenGateway)), displayShared = true)
        }

        val listed = node.get("/wow/dataset")
        listed.status.assert().isEqualTo(200)
        val entries = listed.body!!["datasets"].associateBy { it["name"].asString() }
        entries["$CONTEXT.orders"]!!["version"].asString().assert().startsWith("sha256:")
        entries["$CONTEXT.plain"]!!.has("version").assert().isFalse()
    }
}
