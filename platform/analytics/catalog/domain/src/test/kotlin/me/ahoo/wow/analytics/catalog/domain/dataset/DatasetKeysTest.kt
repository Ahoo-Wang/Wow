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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * Contract tests for non-null, non-array dataset keys (#11243): [DatasetKeys.problems] across types and roles,
 * domain-layer view creation / drop enforcement in [DatasetKeys.createCommandView], queries the warehouse refuses to
 * describe (#11664), pre-approval describe refusal, and source-column retyping guard.
 */
class DatasetKeysTest {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }

    private fun artifact(
        scope: DatasetScope = DatasetScope(tenant = "tenant_id", owner = "owner_id", space = "space_id"),
        identity: String? = "row_id",
        eventTime: String? = "month",
        columns: List<SourceColumn> = emptyList(),
    ): DatasetArtifact = DatasetArtifact(
        context = "shop",
        name = "orders",
        version = 1,
        database = "bi",
        view = DatasetCompiler.viewOf("shop", "orders", 1, "SELECT 1"),
        ddl = "CREATE VIEW `bi`.`ds_shop_orders_v1` AS SELECT 1",
        scope = scope,
        fields = emptyList(),
        sources = listOf(ORDERS_ID),
        identity = identity,
        eventTime = eventTime,
        columns = columns,
        sourceColumns = emptyList(),
    )

    private fun spec(
        catalog: Map<String, SourceState?>,
        warehouse: MemoryDatasetWarehouse = MemoryDatasetWarehouse(),
        approvePublications: Boolean = false,
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = warehouse,
            datasetPolicy = DatasetPolicy(
                database = "bi",
                retention = 7.days,
                approvePublications = approvePublications,
            ),
        ),
        id = "shop.orders",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `DatasetKeys refuses nullable and array key types with exact messages for identity and each scope role`() {
        val nullableTypes = listOf(
            "Nullable(String)",
            "LowCardinality(Nullable(String))",
            "Dynamic",
            "Variant(String, Int64)",
        )
        val arrayTypes = listOf("Array(String)", "Array(LowCardinality(String))")
        val allowedTypes = listOf("String", "Int64", "LowCardinality(String)", "DateTime64(3, 'UTC')")

        nullableTypes.forEach { type ->
            DatasetKeys.problems(artifact(identity = "row_id"), listOf(SourceColumn("row_id", type))).assert()
                .containsExactly(
                    "The identity column row_id is $type: a query node keys on no column that may be null. " +
                        "Compute it as a value that is never null, such as ifNull(<value>, <a value it never has>), " +
                        "or drop identity.",
                )
        }
        arrayTypes.forEach { type ->
            DatasetKeys.problems(artifact(identity = "tags"), listOf(SourceColumn("tags", type))).assert()
                .containsExactly(
                    "The identity column tags is $type: a query node keys on no array. " +
                        "Choose a column of one value, or drop identity.",
                )
        }
        listOf(
            DatasetScope(tenant = "tenant_id") to "tenant_id",
            DatasetScope(owner = "owner_id") to "owner_id",
            DatasetScope(space = "space_id") to "space_id",
        ).forEach { (scope, col) ->
            nullableTypes.forEach { type ->
                DatasetKeys.problems(artifact(scope = scope, identity = null), listOf(SourceColumn(col, type)))
                    .assert().containsExactly(
                        "The scope column $col is $type: a query node keys on no column that may be null. " +
                            "Name a column of the subject's source that is never null, or read the source through " +
                            "a view that makes it non-null.",
                    )
            }
            arrayTypes.forEach { type ->
                DatasetKeys.problems(artifact(scope = scope, identity = null), listOf(SourceColumn(col, type)))
                    .assert().containsExactly(
                        "The scope column $col is $type: a query node keys on no array. Name a column of one value.",
                    )
            }
        }
        allowedTypes.forEach { type ->
            val cols = listOf(SourceColumn("tenant_id", type), SourceColumn("row_id", type))
            DatasetKeys.problems(artifact(), cols).assert().isEmpty()
        }
        // Nullable non-key columns, nullable eventTime, unnamed keys, and omitted identity produce no problems.
        DatasetKeys.problems(
            artifact(identity = null, eventTime = "month"),
            listOf(
                SourceColumn("note", "Nullable(String)"),
                SourceColumn("month", "Nullable(DateTime64(3, 'UTC'))"),
                SourceColumn("tags", "Array(String)"),
            ),
        ).assert().isEmpty()
        DatasetKeys.problems(artifact(identity = "row_id"), emptyList()).assert().isEmpty()
    }

    @Test
    fun `publish rejects nullable identity, nullable tenant scope, and array identity before create or drops the view`() {
        val cases = listOf(
            listOf(SourceColumn("tenant_id", "String"), SourceColumn("order_id", "Nullable(String)")) to
                "The identity column order_id is Nullable(String)",
            listOf(SourceColumn("tenant_id", "Nullable(String)"), SourceColumn("order_id", "String")) to
                "The scope column tenant_id is Nullable(String)",
            listOf(SourceColumn("tenant_id", "String"), SourceColumn("order_id", "Array(String)")) to
                "The identity column order_id is Array(String)",
        )
        cases.forEach { (cols, expected) ->
            // When describe reports the bad key, DEFINITION_INVALID fires before creating any view.
            val describedWarehouse = MemoryDatasetWarehouse().apply {
                described = cols
                createdColumns = cols
            }
            spec(SOURCES, describedWarehouse) {
                givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
                whenCommand(PublishDataset) {
                    expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains(expected) }
                }
            }
            describedWarehouse.created.assert().isEmpty()
            describedWarehouse.dropped.assert().isEmpty()

            // When only the created view has the bad key, it is dropped and still rejected with DEFINITION_INVALID.
            val createdWarehouse = MemoryDatasetWarehouse().apply { createdColumns = cols }
            spec(SOURCES, createdWarehouse) {
                givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
                whenCommand(PublishDataset) {
                    expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains(expected) }
                }
            }
            createdWarehouse.created.assert().isEmpty()
            createdWarehouse.dropped.assert().containsExactly(DatasetFixtures.ordersView(1))
        }
    }

    @Test
    fun `a query the warehouse refuses to describe is rejected with its reason before any view is created or approval requested`() {
        val reason = "Code: 48. DB::Exception: Not implemented."
        listOf(false, true).forEach { approvePublications ->
            val warehouse = MemoryDatasetWarehouse().apply {
                described = null
                refusal = reason
            }
            spec(SOURCES, warehouse, approvePublications) {
                givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
                whenCommand(PublishDataset) {
                    expectRejected(DatasetRejections.VIEW_FAILED) {
                        message.assert().isEqualTo("The view ${DatasetFixtures.ordersView(1)}: $reason")
                    }
                }
            }
            warehouse.created.assert().isEmpty()
            warehouse.dropped.assert().isEmpty()
        }
    }

    @Test
    fun `rollback to an unchanged version rejects bad keys before touching its existing view`() {
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        val warehouse = MemoryDatasetWarehouse()
        val v1View = DatasetFixtures.ordersView(1)
        spec(SOURCES, warehouse) {
            givenCommands(
                DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
                PublishDataset,
                ReviseDataset(fewer, title = "Orders"),
                PublishDataset,
            )
            val nullableCols = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("order_id", "Nullable(String)"),
            )
            warehouse.described = nullableCols
            warehouse.createdColumns = nullableCols
            whenCommand(RollbackDataset(1)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("The identity column order_id is Nullable(String)")
                }
            }
        }
        warehouse.created.keys.assert().contains(v1View)
        warehouse.dropped.assert().isEmpty()
    }

    @Test
    fun `publish and rollback reject invalid keys via warehouse describe before requesting approval`() {
        val warehouse = MemoryDatasetWarehouse().apply {
            described = listOf(SourceColumn("tenant_id", "String"), SourceColumn("order_id", "Nullable(String)"))
        }
        spec(SOURCES, warehouse, approvePublications = true) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("The identity column order_id is Nullable(String)")
                }
            }
            // With valid keys, the approval request proceeds normally.
            warehouse.described = MemoryDatasetWarehouse.COLUMNS
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
        }
        warehouse.created.assert().isEmpty()

        // Rollback needing approval also checks describe before requesting approval.
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        val approvalWarehouse = MemoryDatasetWarehouse()
        spec(SOURCES, approvalWarehouse, approvePublications = true) {
            givenCommands(
                DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
                PublishDataset,
            )
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            givenCommands(
                ReviseDataset(fewer, title = "Orders"),
                PublishDataset,
            )
            whenCommand(ApproveDatasetPublication, expectedVersion = 5) { expectEventTypes(DatasetPublished::class) }
            approvalWarehouse.described = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("order_id", "Array(String)"),
            )
            whenCommand(RollbackDataset(1)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("The identity column order_id is Array(String)")
                }
            }
        }
    }

    @Test
    fun `recompiling into a view with a bad key drops the view and marks NEEDS_REVISION`() {
        val catalog = SOURCES.toMutableMap<String, SourceState?>()
        val warehouse = MemoryDatasetWarehouse()
        spec(catalog, warehouse) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
            catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
            warehouse.createdColumns = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("order_id", "Nullable(String)"),
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    problems.first().assert().contains("The identity column order_id is Nullable(String)")
                }
            }
        }
        warehouse.dropped.assert().containsExactly(DatasetFixtures.ordersView(2))
    }

    @Test
    fun `identity source column becoming Nullable(String) triggers retyped guard without calling warehouse create`() {
        val catalog = SOURCES.toMutableMap<String, SourceState?>()
        val warehouse = MemoryDatasetWarehouse()
        spec(catalog, warehouse) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
            warehouse.created.clear()
            catalog[ORDERS_ID] = DatasetFixtures.analyst(
                "orders",
                ORDERS.columns.map { if (it.name == "member_id") it.copy(type = "Nullable(String)") else it },
                tenant = "tenant",
                owner = "owner",
                sensitivity = ORDERS.sensitivity,
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                    problems.single().assert().contains(
                        "The source column $ORDERS_ID/member_id was String when version 1 was published and is Nullable(String) now.",
                    )
                }
            }
            warehouse.created.assert().isEmpty()
        }
    }
}
