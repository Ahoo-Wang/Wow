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
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * No version is stored, pinned or kept as published that no query node could read ([DatasetWarehouse.unreadable]):
 * the command that would is refused, with the node's own reason, instead of each query of the dataset later.
 */
class DatasetServabilitySpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()

    private fun spec(approvePublications: Boolean = false, block: AggregateSpec<DatasetState>.() -> Unit) =
        aggregateSpec(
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

    /** Has query nodes refuse the artifacts [which] tells, as they would a semantic their column does not fit. */
    private fun unreadable(which: (DatasetArtifact) -> Boolean = { true }) {
        warehouse.unreadable = { if (which(it)) listOf(REASON) else emptyList() }
    }

    /** The orders with the phone masked no more: the dataset has the same columns, in another version. */
    private fun relaxedOrders(): SourceState = DatasetFixtures.analyst(
        "orders",
        DatasetFixtures.ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = listOf("tenant", "owner", "phone", "member_id", "region").map { FieldSensitivity(it) },
    )

    private fun AggregateSpec<DatasetState>.published() {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
    }

    private fun AggregateSpec<DatasetState>.refused(command: Any) {
        whenCommand(command) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().isEqualTo(REFUSAL) }
        }
    }

    @Test
    fun `a publication no query node could read should be refused before its view is made`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
        val asked = mutableListOf<DatasetArtifact>()
        unreadable { asked.add(it) }
        refused(PublishDataset)
        // It is asked of the columns the warehouse says the view has.
        asked.map { it.columns }.distinct().assert().isEqualTo(listOf(MemoryDatasetWarehouse.COLUMNS))
        warehouse.created.assert().isEmpty()
        warehouse.unreadable = { emptyList() }
        whenCommand(PublishDataset) { expectEventTypes(DatasetPublished::class) }
    }

    @Test
    fun `a view whose own columns no query node could read should be refused, and not dropped`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
        // The view gives other columns than its query was described to.
        warehouse.createdColumns = MemoryDatasetWarehouse.COLUMNS + SourceColumn("extra", "Int64")
        unreadable { artifact -> artifact.columns.any { it.name == "extra" } }
        refused(PublishDataset)
        warehouse.created.assert().hasSize(1)
        warehouse.dropped.assert().isEmpty()
    }

    @Test
    fun `an approver should be asked for no publication that no query node could read, and publish none`() =
        spec(approvePublications = true) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"))
            unreadable()
            refused(PublishDataset)
            warehouse.unreadable = { emptyList() }
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
            // Another release of the catalog, or other column types, by the time it is approved.
            unreadable()
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().isEqualTo(REFUSAL) }
            }
        }

    @Test
    fun `a published version no query node can read should need revision and be served no more, though it compiles the same`() =
        spec {
            published()
            unreadable()
            whenCommand(RecompileDataset) {
                expectEvents(DatasetNeedsRevision(listOf(REFUSAL), serving = false))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    serving().assert().isNull()
                }
            }
            whenCommand(RecompileDataset) { expectUnchanged() }
            refused(PublishDataset)
            warehouse.dropped.assert().isEmpty()
            // A node that can read it again has it served again.
            warehouse.unreadable = { emptyList() }
            whenCommand(RecompileDataset) {
                expectEvents(DatasetRevisionCleared(1))
                expectState { serving()!!.version.assert().isEqualTo(1) }
            }
        }

    @Test
    fun `a published version no query node can read should be neither published nor switched to as it is`() = spec {
        published()
        unreadable()
        refused(PublishDataset)
        refused(RollbackDataset(1))
    }

    @Test
    fun `a recompiled version no query node could read should be published in place of no other`() = spec {
        published()
        catalog[ORDERS_ID] = relaxedOrders()
        unreadable { it.version == 2 }
        whenCommand(RecompileDataset) {
            expectEvents(DatasetNeedsRevision(listOf(REFUSAL), serving = true))
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
        warehouse.created.assert().hasSize(1)
    }

    @Test
    fun `a recompiled view whose own columns no query node could read should be published in place of no other`() =
        spec {
            published()
            catalog[ORDERS_ID] = relaxedOrders()
            warehouse.createdColumns = MemoryDatasetWarehouse.COLUMNS + SourceColumn("extra", "Int64")
            unreadable { artifact -> artifact.columns.any { it.name == "extra" } }
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    problems.single().assert().contains(REFUSAL)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            warehouse.dropped.assert().isEmpty()
        }

    @Test
    fun `a version no query node could read should be pinned to nothing, and its view stay`() = spec {
        published()
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        givenCommands(ReviseDataset(fewer, title = "Fewer"), PublishDataset)
        unreadable { it.version == 1 }
        refused(PromoteDatasetChannel("canary", 1))
        refused(ConfigureDatasetDistribution(DatasetDistribution(channels = mapOf("canary" to 1))))
        refused(ConfigureDatasetDistribution(DatasetDistribution(appOverrides = mapOf("web" to 1))))
        warehouse.created.assert().hasSize(2)
        warehouse.dropped.assert().isEmpty()
        whenCommand(PromoteDatasetChannel("stable", 2)) { expectEventTypes(DatasetChannelPromoted::class) }
    }

    @Test
    fun `a catalog without a warehouse should have no publication a query node could read`() {
        val compiled = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 1)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        DatasetWarehouse.NONE.unreadable(artifact).single().assert().contains(artifact.view)
    }

    private companion object {
        const val REASON = "Field [label] is MONEY, which takes a number."
        const val REFUSAL = "No query node could read shop.orders: $REASON"
    }
}
