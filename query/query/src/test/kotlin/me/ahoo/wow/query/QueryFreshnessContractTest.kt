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

package me.ahoo.wow.query

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.state.SnapshotPolicyGateway
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies [ReadFreshnessSource], [DefaultQueryGateway.freshness] / [DefaultQueryGateway.checkFreshness],
 * [DatasetQueryGateway] freshness delegation, [SnapshotPolicyGateway] freshness, and [QueryAdmission.Trusted]
 * freshness propagation (#10343).
 */
class QueryFreshnessContractTest {
    private val order = AggregateType("shop", "order")
    private val sales = AggregateType("shop", "sales")

    @Test
    fun `DefaultQueryGateway freshness merges backend rebuilding with source signal`() = runTest {
        val rebuilding = AtomicBoolean(false)
        val signal = AtomicReference(FreshnessSignal.CURRENT)
        val storage = InMemoryQueryStorage()
        val backend = object : QueryBackend by storage.binding(order).backend, RebuildingAware {
            override fun isRebuilding(): Boolean = rebuilding.get()
            override suspend fun checkRebuilding(): Boolean = rebuilding.get()
        }
        val baseSchema = gatewaySchema()
        val provisionalSchema = QueryModelSchema(
            baseSchema.model,
            baseSchema.capabilities,
            baseSchema.definition,
            baseSchema.bindings,
            provisional = true,
            rebuilding = true,
        )
        val gateway = DefaultQueryGateway(
            aggregateType = order,
            backend = backend,
            schemaProvider = FixedQueryModelSchemaProvider(provisionalSchema),
            freshness = { signal.get() },
        )
        gateway.freshness().assert().isEqualTo(FreshnessSignal.CURRENT)
        gateway.checkFreshness().assert().isEqualTo(FreshnessSignal.CURRENT)

        rebuilding.set(true)
        gateway.freshness().assert().isEqualTo(FreshnessSignal.REBUILDING)
        gateway.checkFreshness().assert().isEqualTo(FreshnessSignal.REBUILDING)

        signal.set(FreshnessSignal.HELD)
        gateway.freshness().assert().isEqualTo(FreshnessSignal.HELD)
        gateway.checkFreshness().assert().isEqualTo(FreshnessSignal.HELD)

        val nonAware = DefaultQueryGateway(
            aggregateType = order,
            backend = storage.binding(order).backend,
            schemaProvider = FixedQueryModelSchemaProvider(provisionalSchema),
            freshness = { FreshnessSignal.CURRENT },
        )
        nonAware.freshness().assert().isEqualTo(FreshnessSignal.CURRENT)
        nonAware.checkFreshness().assert().isEqualTo(FreshnessSignal.REBUILDING)
    }

    @Test
    fun `QueryEngine wires ReadFreshnessSource to datasets and SnapshotPolicyGateway reports UNKNOWN`() = runTest {
        val dataset = QueryDataset.of(sales) {
            tenant("tenant_id")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            storage(InMemoryDatasetStorage.binding("sales"))
            listOf("id", "tenant_id").forEach { name ->
                field(name) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
        }
        val source = object : ReadFreshnessSource {
            override fun snapshots(type: AggregateType): FreshnessSignal = FreshnessSignal.CURRENT
            override fun events(type: AggregateType): FreshnessSignal = FreshnessSignal.LAGGING
            override fun dataset(dataset: QueryDataset): FreshnessSignal = FreshnessSignal.HELD
        }
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest(Manifest.schemaRef("Order")),
                            queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT), QueryManifest(QueryRoutes.EVENTS)),
                        ),
                    ),
                ),
            ),
            defs = mapOf("Order" to mapOf("type" to "object")),
        )
        val engine = QueryEngine.Builder(manifest)
            .snapshots(InMemoryQueryStorage()) { true }
            .datasets(QueryDatasets(listOf(dataset)), InMemoryDatasetStorage())
            .freshness(source)
            .build()

        val dsGateway = checkNotNull(engine.datasets[sales])
        dsGateway.freshness().assert().isEqualTo(FreshnessSignal.HELD)
        dsGateway.checkFreshness().assert().isEqualTo(FreshnessSignal.HELD)
        checkNotNull(engine.snapshots(order)).freshness().assert().isEqualTo(FreshnessSignal.CURRENT)

        val policyOnly = SnapshotPolicyGateway(order, FixedQueryModelSchemaProvider(gatewaySchema()), emptyList())
        policyOnly.freshness().assert().isEqualTo(FreshnessSignal.UNKNOWN)
        policyOnly.checkFreshness().assert().isEqualTo(FreshnessSignal.UNKNOWN)
    }

    @Test
    fun `QueryAdmission Trusted propagates freshness across list, paged, cursor, count, and aggregate`() {
        val schema = gatewaySchema()
        val trusted = listOf(MatchAllFilter)
        QueryAdmission.Trusted.list(ListQuery(), schema, QueryEntry.HTTP, trusted, FreshnessSignal.LAGGING)
            .freshness.assert().isEqualTo(FreshnessSignal.LAGGING)
        QueryAdmission.Trusted.paged(PagedQuery(), schema, QueryEntry.HTTP, trusted, FreshnessSignal.REBUILDING)
            .freshness.assert().isEqualTo(FreshnessSignal.REBUILDING)
        QueryAdmission.Trusted.cursor(CursorQuery(), schema, QueryEntry.HTTP, trusted, 10, FreshnessSignal.HELD)
            .freshness.assert().isEqualTo(FreshnessSignal.HELD)
        QueryAdmission.Trusted.count(CountQuery(), schema, QueryEntry.HTTP, trusted, null, FreshnessSignal.CURRENT)
            .freshness.assert().isEqualTo(FreshnessSignal.CURRENT)
        QueryAdmission.Trusted.aggregate(
            AggregationQuery(metrics = listOf(AggregationMetric.Count("total"))),
            schema,
            QueryEntry.HTTP,
            trusted,
            FreshnessSignal.UNKNOWN,
        ).freshness.assert().isEqualTo(FreshnessSignal.UNKNOWN)
    }
}
