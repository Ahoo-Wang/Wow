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

@file:OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.query.dataset

import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class QueryDatasetsUpgradeTest {
    private fun dataset(name: String, backend: String? = null, table: String = "db.$name"): QueryDataset =
        QueryDataset.of(AggregateType("shop", name)) {
            tenant("tenant_id")
            field("tenant_id") {}
            storage(
                WowJson.mapper.createObjectNode().apply {
                    backend?.let { put(QueryDataset.STORAGE_BACKEND, it) }
                    put("table", table)
                },
            )
        }

    @Test
    fun `resolveLineage should be one-shot and resolve outside the lock without blocking mutations or listeners`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val insideResolve = CountDownLatch(1)
        val releaseResolve = CountDownLatch(1)
        val concurrentReadOk = AtomicBoolean(false)

        val resolverThread = Thread {
            datasets.resolveLineage { ds ->
                insideResolve.countDown()
                // Prove monitor is NOT held while lineage resolves: another thread can acquire synchronized(datasets).
                releaseResolve.await(5, TimeUnit.SECONDS)
                ds
            }
        }
        resolverThread.start()
        insideResolve.await(5, TimeUnit.SECONDS).assert().isTrue()
        synchronized(datasets) {
            concurrentReadOk.set(datasets.all.size == 1)
        }
        releaseResolve.countDown()
        resolverThread.join(5_000)
        concurrentReadOk.get().assert().isTrue()

        // Second call is refused (one-shot).
        assertThrows<IllegalStateException> {
            datasets.resolveLineage { it }
        }.message.assert().contains("already")
    }

    @Test
    fun `prepare-commit should reject failed prepare atomically without mutating state or prior listeners and support AutoCloseable unregistration`() {
        val datasets = QueryDatasets()
        val applied = mutableListOf<String>()
        var failSecond = true
        val handle1 = datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    applied += "l1:${change.dataset.name}"
                }

                override fun apply(change: QueryDatasetChange) {
                    applied += "apply-unused"
                }
            },
        )
        val handle2 = datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit {
                    if (failSecond) error("listener2 rejected in prepare")
                    return { applied += "l2:${change.dataset.name}" }
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )

        assertThrows<IllegalStateException> {
            datasets.add(dataset("orders"))
        }.message.assert().contains("listener2 rejected in prepare")
        // Nothing mutated, neither listener committed.
        datasets[AggregateType("shop", "orders")].assert().isNull()
        applied.assert().isEmpty()

        // Allow prepare to succeed: both listeners commit.
        failSecond = false
        datasets.add(dataset("orders"))
        datasets[AggregateType("shop", "orders")].assert().isNotNull()
        applied.assert().containsExactly("l1:shop.orders", "l2:shop.orders")

        // Closing handle1 unregisters listener 1 idempotently.
        handle1.close()
        handle1.close()
        datasets.put(dataset("invoices"))
        applied.assert().containsExactly("l1:shop.orders", "l2:shop.orders", "l2:shop.invoices")
        handle2.close()
    }

    @Test
    fun `RoutingDatasetBindings should route single and multi-provider backends, strip reserved backend key, delegate sources and close owned providers`() {
        val chSeen = mutableListOf<QueryDataset>()
        val pgSeen = mutableListOf<QueryDataset>()
        val forgotten = mutableListOf<String>()
        val closed = AtomicInteger()
        val chBinding = QueryBackendBinding.of(mockk<QueryBackend>(), mockk())
        val pgBinding = QueryBackendBinding.of(mockk<QueryBackend>(), mockk())

        val chBindings = object : QueryBindings<QueryDataset>, QueryDatasetSources {
            override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
                chSeen += key
                return chBinding
            }

            override fun forget(key: QueryDataset) {
                forgotten += "clickhouse:${key.name}"
            }

            override fun sourceOf(dataset: QueryDataset): QueryDatasetSource =
                QueryDatasetSource.of("ch:${dataset.name}")
        }
        val pgBindings = object : QueryBindings<QueryDataset>, AutoCloseable {
            override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
                pgSeen += key
                return pgBinding
            }

            override fun forget(key: QueryDataset) {
                forgotten += "postgres:${key.name}"
            }

            override fun close() {
                closed.incrementAndGet()
            }
        }

        // Single provider: zero-config when backend omitted, strips backend when matching, rejects unknown.
        val single = RoutingDatasetBindings.of(mapOf("clickhouse" to chBindings))
        single.assert().isNotInstanceOf(AutoCloseable::class.java)
        single.binding(dataset("orders")).assert().isSameAs(chBinding)
        single.binding(dataset("sales", backend = "clickhouse")).assert().isSameAs(chBinding)
        chSeen.last().storage.has(QueryDataset.STORAGE_BACKEND).assert().isFalse()
        assertThrows<IllegalArgumentException> {
            single.binding(dataset("bad", backend = "postgres"))
        }.message.assert().contains("unknown dataset backend [postgres]", "clickhouse")
        (single as QueryDatasetSources).sourceOf(dataset("sales", backend = "clickhouse"))!!
            .description.assert().isEqualTo("ch:shop.sales")

        // Multiple providers: routes by storage.backend, refuses missing or unknown backend, closes AutoCloseable providers.
        val multi = RoutingDatasetBindings.of(mapOf("clickhouse" to chBindings, "postgres" to pgBindings))
        multi.assert().isInstanceOf(AutoCloseable::class.java)
        multi.binding(dataset("ch_ds", backend = "clickhouse")).assert().isSameAs(chBinding)
        multi.binding(dataset("pg_ds", backend = "postgres")).assert().isSameAs(pgBinding)
        pgSeen.single().storage.has(QueryDataset.STORAGE_BACKEND).assert().isFalse()
        assertThrows<IllegalArgumentException> {
            multi.binding(dataset("ambiguous"))
        }.message.assert().contains("storage.backend", "clickhouse", "postgres")
        assertThrows<IllegalArgumentException> {
            multi.binding(dataset("unknown", backend = "trino"))
        }.message.assert().contains("trino")

        multi.forget(dataset("pg_ds", backend = "postgres"))
        forgotten.assert().containsExactly("postgres:shop.pg_ds")
        multi.forget(dataset("unknown_forget", backend = "trino"))
        multi.provider("clickhouse").assert().isSameAs(chBindings)
        multi.provider("missing").assert().isNull()
        multi.sourceOf(dataset("pg_ds", backend = "postgres")).assert().isNull()
        assertThrows<IllegalArgumentException> { multi.sourceOf(dataset("ambiguous_src")) }
        assertThrows<IllegalArgumentException> { RoutingDatasetBindings.of(emptyMap()) }
        (multi as AutoCloseable).close()
        closed.get().assert().isEqualTo(1)
    }

    @Test
    fun `QueryDataset should reject non-string or blank storage backend`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(AggregateType("shop", "bad")) {
                tenant("tenant_id")
                field("tenant_id") {}
                storage(WowJson.mapper.createObjectNode().put(QueryDataset.STORAGE_BACKEND, "   "))
            }
        }.message.assert().contains("backend")
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(AggregateType("shop", "bad2")) {
                tenant("tenant_id")
                field("tenant_id") {}
                storage(WowJson.mapper.createObjectNode().put(QueryDataset.STORAGE_BACKEND, 42))
            }
        }.message.assert().contains("backend")
    }

    @Test
    fun `resolveLineage should reset on failure and commitPrepared should isolate failing listener commits`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        assertThrows<IllegalStateException> {
            datasets.resolveLineage { error("temporary lineage failure") }
        }
        // Failed resolveLineage resets one-shot guard so a subsequent resolution succeeds.
        datasets.resolveLineage { it }

        val secondCommitted = AtomicBoolean(false)
        datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = { error("commit failure") }
                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = { secondCommitted.set(true) }
                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        datasets.add(dataset("items"))
        datasets[AggregateType("shop", "items")].assert().isNotNull()
        secondCommitted.get().assert().isTrue()
    }

    @Test
    fun `CatalogDatasetPublications should deserialize wire feed and convert all descriptor fields`() {
        val json = """
            {
              "channel": "canary",
              "cursor": 42,
              "incremental": true,
              "datasets": [{
                "name": "shop.metrics",
                "context": "shop",
                "dataset": "metrics",
                "title": "Sales Metrics",
                "schema": {
                  "fields": {
                    "owner_id": {"kind": "scalar", "types": ["string"], "nullable": false, "title": "Owner", "description": "Owner id"},
                    "space_id": {"kind": "scalar", "types": ["string"]},
                    "tags": {"kind": "LIST", "items": {"kind": "scalar", "types": ["string"]}},
                    "secret": {"kind": "scalar", "types": ["string"], "sensitive": {"level": "CONFIDENTIAL", "keepPrefix": 0, "keepSuffix": 4}},
                    "no_level": {"kind": "scalar", "types": ["string"], "sensitive": {"level": null}},
                    "created_on": {"kind": "scalar", "types": ["string"], "semantic": {"type": "TEMPORAL_DATE"}},
                    "order_id": {"kind": "scalar", "types": ["string"], "semantic": {"type": "REFERENCE", "contextName": "shop", "aggregateName": "order"}},
                    "bad_ref": {"kind": "scalar", "types": ["string"], "semantic": {"type": "REFERENCE", "contextName": "", "aggregateName": ""}},
                    "other_sem": {"kind": "scalar", "types": ["string"], "semantic": {"type": "UNKNOWN"}}
                  }
                },
                "scope": {"owner": "owner_id", "space": "space_id", "tenantless": true},
                "identity": "order_id",
                "eventTime": "created_on",
                "storage": {"backend": "postgres", "table": "public.metrics", "deduplicate": "LAST_EVENT"},
                "accessSources": [{"alias": "o", "context": "shop", "aggregate": "order", "joinKind": "LEFT", "accessColumnPrefix": "o_", "rawAccessColumn": "raw"}],
                "metrics": [{"name": "gmv", "title": "GMV", "description": "Total", "metric": "SUM", "field": "amount"}],
                "catalogVersion": 3,
                "channel": "canary",
                "etag": "3-xyz",
                "status": "PUBLISHED",
                "servingMode": "CATALOG_HOSTED",
                "unavailable": "rebuilding",
                "tags": ["finance"],
                "updatedAt": 12345
              }]
            }
        """.trimIndent()
        val feed = WowJson.mapper.readValue(json, CatalogDatasetPublications.Feed::class.java)
        feed.channel.assert().isEqualTo("canary")
        feed.cursor.assert().isEqualTo(42L)
        feed.incremental.assert().isTrue()
        val descriptor = feed.datasets.single()
        descriptor.accessSources.single().alias.assert().isEqualTo("o")
        descriptor.metrics.single().name.assert().isEqualTo("gmv")
        val converted = CatalogDatasetPublications.toQueryDataset(descriptor)
        converted.name.assert().isEqualTo(AggregateType("shop", "metrics"))
        converted.scope.tenantless.assert().isTrue()
        converted.scope.owner?.path.assert().isEqualTo("owner_id")
        converted.scope.space?.path.assert().isEqualTo("space_id")
        converted.backend.assert().isEqualTo("postgres")
        converted.storage["deduplicate"].asString().assert().isEqualTo("LAST_EVENT")
        converted.unavailable.assert().isEqualTo("rebuilding")
        converted.lineage.assert().isEqualTo(QueryDatasetLineage.DECLARED)
        CatalogDatasetPublications.LkgSnapshot().datasets.assert().isEmpty()
    }

    @Test
    fun `dynamically added and replaced datasets should resolve live schema provider after QueryDatasets swap`(): Unit =
        runBlocking {
            val storage = InMemoryDatasetStorage()
            storage.put("orders_v1", listOf(WowJson.mapper.createObjectNode().put("tenant_id", "t1").put("total", 10)))
            storage.put("orders_v2", listOf(WowJson.mapper.createObjectNode().put("tenant_id", "t1").put("amount", 25)))
            val datasets = QueryDatasets()
            val engine = QueryEngine.Builder(Manifest())
                .datasets(datasets, RoutingDatasetBindings.of(mapOf("memory" to storage)))
                .build()

            val v1 = QueryDataset.of(AggregateType("shop", "orders")) {
                tenant("tenant_id")
                field("tenant_id") {}
                field("total") {}
                storage(WowJson.mapper.createObjectNode().put("table", "orders_v1"))
                lineage(QueryDatasetLineage.DECLARED)
            }
            datasets.put(v1)
            val v1Rows = checkNotNull(engine.datasets[v1.name])
                .list(listQuery {}, QueryCaller.IN_PROCESS).toList()
            v1Rows.map { it["total"].asInt() }.assert().containsExactly(10)

            val v2 = QueryDataset.of(AggregateType("shop", "orders")) {
                tenant("tenant_id")
                field("tenant_id") {}
                field("amount") {}
                storage(WowJson.mapper.createObjectNode().put("table", "orders_v2"))
                lineage(QueryDatasetLineage.DECLARED)
            }
            datasets.put(v2)
            val v2Rows = checkNotNull(engine.datasets[v2.name])
                .list(listQuery {}, QueryCaller.IN_PROCESS).toList()
            v2Rows.map { it["amount"].asInt() }.assert().containsExactly(25)
        }

    @Test
    fun `CatalogDatasetPublications should propagate accessSources service, role, mode, ownership, and declarative rule`() {
        val descriptor = CatalogDatasetPublications.Descriptor(
            name = "analytics.orders_with_customer",
            context = "analytics",
            dataset = "orders_with_customer",
            schema = CatalogDatasetPublications.Schema(
                mapOf("tenant_id" to CatalogDatasetPublications.Field(types = listOf("string"))),
            ),
            scope = CatalogDatasetPublications.Scope(tenant = "tenant_id"),
            storage = CatalogDatasetPublications.Storage("clickhouse", "wow_datasets.orders_with_customer"),
            accessSources = listOf(
                CatalogDatasetPublications.AccessSource(
                    alias = "o",
                    context = "ordering",
                    aggregate = "order",
                    role = "PRIMARY",
                    accessMode = "RESTRICT",
                    allowUnmatched = false,
                    accessColumnPrefix = "__access_o_",
                    rawAccessColumn = "__access_o__raw",
                    dependentColumns = listOf("order_id"),
                    ownership = "owner",
                    policyMode = "declarative",
                    policyRule = """{"type":"allow"}""",
                    service = "ordering-service",
                ),
                CatalogDatasetPublications.AccessSource(
                    alias = "c",
                    context = "crm",
                    aggregate = "customer",
                    joinKind = "LEFT",
                    role = "LEFT",
                    accessMode = "MASK_COLUMNS",
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    dependentColumns = listOf("customer_name"),
                    ownership = "tenant",
                    policyMode = "delegated",
                    service = "crm-service",
                ),
                CatalogDatasetPublications.AccessSource(alias = "", context = "ignored", aggregate = "bad"),
            ),
        )
        val sources = CatalogDatasetPublications.toQueryDataset(descriptor).scope.accessSources
        sources.size.assert().isEqualTo(2)
        sources[0].service.assert().isEqualTo("ordering-service")
        sources[0].role.assert().isEqualTo(DatasetAccessSourceRole.PRIMARY)
        sources[0].accessRule.assert().isNotNull()
        sources[1].service.assert().isEqualTo("crm-service")
        sources[1].role.assert().isEqualTo(DatasetAccessSourceRole.LEFT)
        sources[1].mode.assert().isEqualTo(DatasetJoinAccessMode.MASK_COLUMNS)
        sources[1].accessRule.assert().isNull()
    }

    @Test
    fun `QueryDatasetAccessSource should normalize blank service to null and include service in value semantics`() {
        val blankSvc = QueryDatasetAccessSource.of(
            alias = "c",
            aggregate = AggregateType("crm", "customer"),
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
            service = "  ",
        )
        blankSvc.service.assert().isNull()
        val withSvc = QueryDatasetAccessSource.of(
            alias = "c",
            aggregate = AggregateType("crm", "customer"),
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
            service = "crm-service",
        )
        withSvc.service.assert().isEqualTo("crm-service")
        withSvc.toString().assert().contains("crm-service")
        withSvc.assert().isNotEqualTo(blankSvc)
    }
}
