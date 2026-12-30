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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * No version is stored, pinned or kept as published that no query node could read ([DatasetWarehouse.unreadable]):
 * the command that would is refused, with the node's own reason, instead of each query of the dataset later. One that
 * was stored all the same stops alone: the versions other channels are pinned to are served or not for themselves.
 */
class DatasetServabilitySpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()

    private fun spec(
        approvePublications: Boolean = false,
        datasetWarehouse: DatasetWarehouse = warehouse,
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = datasetWarehouse,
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

    /** [DEFINITION] without its last column. */
    private val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)

    /** [DEFINITION] without the members it joins. */
    private val withoutMembers = DEFINITION.copy(
        sources = DEFINITION.sources.filter { it.sourceId != MEMBERS_ID },
        joins = DEFINITION.joins.filter { it.alias != "m" },
        columns = DEFINITION.columns.filter { it.name != "member_phone" },
    )

    private fun AggregateSpec<DatasetState>.published() {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
    }

    /** Version 1 of [DEFINITION], and the current version 2 of [fewer]. */
    private fun AggregateSpec<DatasetState>.publishedTwice() {
        published()
        givenCommands(ReviseDataset(fewer, title = "Fewer"), PublishDataset)
    }

    private fun channels(vararg pins: Pair<String, Int>) = DatasetDistribution(channels = mapOf(*pins))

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
        publishedTwice()
        unreadable { it.version == 1 }
        refused(PromoteDatasetChannel("canary", 1))
        refused(ConfigureDatasetDistribution(DatasetDistribution(channels = mapOf("canary" to 1))))
        refused(ConfigureDatasetDistribution(DatasetDistribution(appOverrides = mapOf("web" to 1))))
        warehouse.created.assert().hasSize(2)
        warehouse.dropped.assert().isEmpty()
        whenCommand(PromoteDatasetChannel("stable", 2)) { expectEventTypes(DatasetChannelPromoted::class) }
    }

    @Test
    fun `a current version no query node can read should stop alone, and one another channel is pinned to go on`() = spec {
        publishedTwice()
        givenCommands(ConfigureDatasetDistribution(channels("stable" to 1, "canary" to 2)))
        unreadable { it.version == 2 }
        whenCommand(RecompileDataset) {
            // No pin moves: the first version is what it was.
            expectEvents(DatasetNeedsRevision(listOf(REFUSAL), serving = false))
            expectState {
                stillServing.assert().isFalse()
                distribution.assert().isEqualTo(channels("stable" to 1, "canary" to 2))
                serving()!!.version.assert().isEqualTo(1)
                serves(1).assert().isTrue()
                serves(2).assert().isFalse()
            }
        }
        whenCommand(RecompileDataset) { expectUnchanged() }
    }

    @Test
    fun `a current version its sources protect more should stop alone, where a pinned one reads none of them`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", withoutMembers, title = "Orders"),
            PublishDataset,
            PromoteDatasetChannel("stable", 1),
            ReviseDataset(DEFINITION, title = "Orders"),
            PublishDataset,
            PromoteDatasetChannel("canary", 2),
        )
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState {
                stillServing.assert().isFalse()
                distribution.assert().isEqualTo(channels("stable" to 1, "canary" to 2))
                serving()!!.version.assert().isEqualTo(1)
                serves(2).assert().isFalse()
            }
        }
    }

    @Test
    fun `a pinned version that may be served no more should stop with the current one, whatever is wrong with it`() {
        val changes = listOf<() -> Unit>(
            // Both versions read the members, whose rows an access policy decides from now on.
            { catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy") },
            { unreadable() },
        )
        for (change in changes) {
            catalog[MEMBERS_ID] = DatasetFixtures.MEMBERS
            warehouse.unreadable = { emptyList() }
            spec {
                publishedTwice()
                givenCommands(ConfigureDatasetDistribution(channels("stable" to 1, "canary" to 2)))
                change()
                whenCommand(RecompileDataset) {
                    expectEventTypes(DatasetNeedsRevision::class, DatasetDistributionConfigured::class)
                    expectState {
                        distribution.assert().isEqualTo(channels("stable" to 2, "canary" to 2))
                        serving().assert().isNull()
                        serves(2).assert().isFalse()
                    }
                }
                whenCommand(RecompileDataset) { expectUnchanged() }
            }
        }
    }

    @Test
    fun `the first promotion of a channel should pin stable to no version that no query node can read`() = spec {
        publishedTwice()
        unreadable { it.version == 2 }
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().isEqualTo(REFUSAL) }
            expectState { distribution.assert().isEqualTo(DatasetDistribution.DEFAULT) }
        }
        // Once `stable` is given a version that can be read, the promotion takes no pin with it.
        whenCommand(PromoteDatasetChannel("stable", 1)) {
            expectEvents(DatasetChannelPromoted("stable", 1, previousVersion = null))
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectEvents(DatasetChannelPromoted("canary", 1, previousVersion = null))
        }
    }

    @Test
    fun `a promotion refused for the stable version it takes with it should create no view again`() = spec {
        publishedTwice()
        val first = warehouse.created.keys.first()
        given(DatasetViewsDropped(listOf(first)))
        warehouse.created.remove(first)
        unreadable { it.version == 2 }
        refused(PromoteDatasetChannel("canary", 1))
        warehouse.created.assert().hasSize(1).doesNotContainKey(first)
        // Once `stable` can be pinned, so is the version, whose view is there again.
        warehouse.unreadable = { emptyList() }
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectEventTypes(DatasetChannelPromoted::class, DatasetChannelPromoted::class)
            expectState { droppedVersions.assert().isEmpty() }
        }
        warehouse.created.assert().hasSize(2).containsKey(first)
    }

    @Test
    fun `a pin to a version no query node can read should move to the version published or switched to next`() {
        fun pinned(version: Int) = channels("stable" to version).copy(appOverrides = mapOf("web" to version))

        fun pinnedToUnreadable(block: AggregateSpec<DatasetState>.() -> Unit) = spec {
            warehouse.unreadable = { emptyList() }
            publishedTwice()
            givenCommands(ConfigureDatasetDistribution(pinned(2)))
            unreadable { it.version == 2 }
            block()
        }
        pinnedToUnreadable {
            givenCommands(ReviseDataset(withoutMembers, title = "Fewer"))
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState {
                    distribution.assert().isEqualTo(pinned(3))
                    serving()!!.version.assert().isEqualTo(3)
                }
            }
        }
        pinnedToUnreadable {
            whenCommand(RollbackDataset(1)) {
                expectEvents(DatasetRolledBack(1, from = 2), DatasetDistributionConfigured(pinned(1)))
                expectState { serving()!!.version.assert().isEqualTo(1) }
            }
        }
    }

    @Test
    fun `a pin to a version no query node can read should move when the dataset is judged as it is`() {
        for (command in listOf(RecompileDataset, PublishDataset, RollbackDataset(2))) {
            warehouse.unreadable = { emptyList() }
            spec {
                publishedTwice()
                givenCommands(ConfigureDatasetDistribution(channels("stable" to 1)))
                unreadable { it.version == 1 }
                whenCommand(command) {
                    expectEvents(DatasetDistributionConfigured(channels("stable" to 2)))
                    expectState { serving()!!.version.assert().isEqualTo(2) }
                }
                whenCommand(command) { expectUnchanged() }
            }
        }
    }

    @Test
    fun `a dataset should serve no version before it publishes one, nor once it is retired`() = spec {
        DatasetState().serves(1).assert().isFalse()
        published()
        whenCommand(RetireDataset) {
            expectState {
                serves(1).assert().isFalse()
                serving().assert().isNull()
            }
        }
    }

    @Test
    fun `a catalog started without its warehouse should go on serving what is published, and publish nothing`() {
        val compiled = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 1, "bi", "Orders")
        val artifact = (compiled as DatasetCompilation.Compiled).artifact.copy(columns = MemoryDatasetWarehouse.COLUMNS)
        DatasetWarehouse.NONE.unreadable(artifact).assert().isEmpty()
        spec(datasetWarehouse = DatasetWarehouse.NONE) {
            given(
                DatasetDrafted("shop", "orders", DEFINITION, listOf(ORDERS_ID, MEMBERS_ID, REGIONS_ID), "Orders"),
                DatasetPublished(artifact, DEFINITION),
            )
            // As every dataset is recompiled after the catalog starts.
            whenCommand(RecompileDataset) {
                expectUnchanged()
                expectState {
                    status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            givenCommands(ReviseDataset(fewer, title = "Fewer"))
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.VIEW_FAILED) { message.assert().contains("no warehouse") }
                expectState { serving()!!.version.assert().isEqualTo(1) }
            }
        }
    }

    private companion object {
        const val REASON = "Field [label] is MONEY, which takes a number."
        const val REFUSAL = "No query node could read shop.orders: $REASON"
    }
}
