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
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.DropDatasetViews
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * A warehouse outage leaves a sound dataset serving, unless the published version protects less than today (#10663).
 */
class DatasetWarehouseOutageSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()

    private fun spec(
        datasetWarehouse: DatasetWarehouse = warehouse,
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = datasetWarehouse,
            datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        ),
        id = AnalyticsCatalogContext.datasetIdOf("shop", "orders"),
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    private fun AggregateSpec<DatasetState>.drafted() {
        whenCommand(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
        ) { expectEventTypes(DatasetDrafted::class) }
    }

    private fun tighterMembers(): SourceState = DatasetFixtures.MEMBERS.let { members ->
        SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = members.connection,
                    engine = members.engine,
                    database = members.database,
                    table = members.table,
                    tableUuid = members.tableUuid,
                    tableEngine = members.tableEngine,
                    columns = members.columns,
                    enrichment = members.enrichment!!,
                    tenantColumn = "tenant_id",
                    ownerColumn = "owner_id",
                    spaceColumn = "space_id",
                    sensitivity = listOf(
                        SourceFixtures.PHONE.copy(level = SensitivityLevel.CONFIDENTIAL),
                        SourceFixtures.CARD,
                        FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL),
                    ),
                    declaredPaths = members.declaredPaths,
                    describedColumns = members.columns,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
    }

    @Test
    fun `a warehouse that does not answer should leave the dataset as it was, and fail its publication`() = spec {
        drafted()
        givenCommands(PublishDataset)
        // Whether the view still holds is the warehouse's to say, and it says nothing.
        warehouse.outage = IllegalStateException("Unexpected result status 429")
        catalog[REGIONS_ID] = null
        whenCommand(RecompileDataset) {
            expectError<IllegalStateException>()
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                problems.assert().isEmpty()
                serving()!!.version.assert().isEqualTo(1)
            }
        }
        catalog[REGIONS_ID] = SOURCES[REGIONS_ID]
        givenCommands(ReviseDataset(DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)))
        // A failed command, which is retried, not a refused view.
        whenCommand(PublishDataset) {
            expectError<IllegalStateException>()
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
        warehouse.outage = null
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
    }

    @Test
    fun `a version less protected than today should be served no more though the warehouse does not answer`() = spec {
        drafted()
        givenCommands(PublishDataset)
        catalog[MEMBERS_ID] = tighterMembers()
        warehouse.outage = IllegalStateException("Unexpected result status 429")
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                stillServing.assert().isFalse()
                serving().assert().isNull()
                problems.assert().isNotEmpty()
            }
        }
        // It ended the serving: the failure is the command's now, which its retries and its parking show.
        whenCommand(RecompileDataset) { expectError<IllegalStateException>() }
        warehouse.outage = null
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
    }

    @Test
    fun `a retired dataset without a warehouse should record no drop and finish once reconnected`() {
        var currentWarehouse: DatasetWarehouse = warehouse
        val switching = object : DatasetWarehouse {
            override suspend fun create(artifact: me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact) =
                currentWarehouse.create(artifact)
            override suspend fun describe(select: String) = currentWarehouse.describe(select)
            override fun unreadable(artifact: me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact) =
                currentWarehouse.unreadable(artifact)
            override suspend fun drop(database: String, views: List<String>) = currentWarehouse.drop(database, views)
        }
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = known,
                datasetWarehouse = switching,
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "orders"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            drafted()
            givenCommands(PublishDataset, me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset)
            currentWarehouse = DatasetWarehouse.NONE
            advanceTime(7.days) {
                expectEventCount(0)
                expectScheduled(
                    Dataset.DROP_VIEWS,
                    me.ahoo.wow.analytics.catalog.api.dataset.DropDatasetViews,
                    ScheduleRule.after(5.minutes),
                )
                expectState { droppedVersions.assert().isEmpty() }
            }
            currentWarehouse = warehouse
            advanceTime(5.minutes) {
                expectEventTypes(me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped::class)
                expectState { droppedVersions.assert().containsExactly(1) }
            }
        }
    }

    @Test
    fun `an overtaken drop without a warehouse should lose no view and move no pin`() {
        val connected = SwitchingWarehouse(warehouse)
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        val pinned = DatasetDistribution(
            targets = DatasetDistributionTargets(apps = setOf("web")),
            channels = mapOf("stable" to 1),
        )
        spec(connected) {
            drafted()
            givenCommands(
                PublishDataset,
                ConfigureDatasetDistribution(pinned),
                ReviseDataset(fewer),
                PublishDataset,
                RetireDataset,
                RollbackDataset(2),
            )
            // The drop took the views, the rollback came first, and the catalog has no warehouse since.
            warehouse.created.clear()
            connected.current = DatasetWarehouse.NONE
            whenCommand(DropDatasetViews) {
                expectEventCount(0)
                expectScheduled(Dataset.RESTORE_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes))
                expectState {
                    droppedVersions.assert().isEmpty()
                    distribution.assert().isEqualTo(pinned)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            connected.current = warehouse
            advanceTime(5.minutes) {
                expectUnchanged()
                expectState { distribution.assert().isEqualTo(pinned) }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(
                DatasetFixtures.ordersView(1, DEFINITION),
                DatasetFixtures.ordersView(2, fewer),
            )
        }
    }

    /** The orders, their phone sensitive no more: the dataset compiles to another view, and the one it has is sound. */
    private fun relaxedOrders(): SourceState = DatasetFixtures.analyst(
        "orders",
        DatasetFixtures.ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = listOf("tenant", "owner", "phone", "member_id", "region").map { FieldSensitivity(it) },
    )

    @Test
    fun `a recompilation without a warehouse should record nothing, keep serving and wait for one`() {
        val connected = SwitchingWarehouse(warehouse)
        spec(connected) {
            drafted()
            givenCommands(PublishDataset)
            // It compiles to another view, whose columns the warehouse is asked to describe.
            catalog[ORDERS_ID] = relaxedOrders()
            connected.current = DatasetWarehouse.NONE
            whenCommand(RecompileDataset) {
                expectEventCount(0)
                expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                    problems.assert().isEmpty()
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            connected.current = warehouse
            advanceTime(5.minutes) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(2) }
            }
            // It compiles to none, and the warehouse is asked whether the view it serves still holds.
            catalog[REGIONS_ID] = null
            connected.current = DatasetWarehouse.NONE
            whenCommand(RecompileDataset) {
                expectEventCount(0)
                expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                    serving()!!.version.assert().isEqualTo(2)
                }
            }
        }
    }

    @Test
    fun `a version less protected than today should be served no more though there is no warehouse`() {
        val connected = SwitchingWarehouse(warehouse)
        spec(connected) {
            drafted()
            givenCommands(PublishDataset)
            catalog[MEMBERS_ID] = tighterMembers()
            connected.current = DatasetWarehouse.NONE
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                    problems.assert().isNotEmpty()
                }
            }
            connected.current = warehouse
            advanceTime(5.minutes) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(2) }
            }
        }
    }

    @Test
    fun `a command that needs a view should be rejected without a warehouse, and change nothing`() {
        val connected = SwitchingWarehouse(warehouse)
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        spec(connected) {
            drafted()
            givenCommands(PublishDataset, ReviseDataset(fewer), PublishDataset, ReviseDataset(DEFINITION))
            connected.current = DatasetWarehouse.NONE
            val stableToFirst = DatasetDistribution(channels = mapOf("stable" to 1))
            listOf(
                PublishDataset,
                RollbackDataset(1),
                PromoteDatasetChannel("stable", 1),
                ConfigureDatasetDistribution(stableToFirst),
            ).forEach { command ->
                whenCommand(command) {
                    expectRejected(DatasetRejections.VIEW_FAILED) { message.assert().contains("no warehouse") }
                    expectState {
                        serving()!!.version.assert().isEqualTo(2)
                        distribution.channels.assert().isEmpty()
                    }
                }
            }
        }
    }

    private companion object {
        const val RECOMPILE = "analytics-catalog.dataset.RecompileDataset"
    }
}

/** The warehouse that is [current], which a test takes from the catalog and gives back. */
internal class SwitchingWarehouse(var current: DatasetWarehouse) : DatasetWarehouse {
    override suspend fun create(artifact: DatasetArtifact) = current.create(artifact)

    override suspend fun describe(select: String) = current.describe(select)

    override fun unreadable(artifact: DatasetArtifact) = current.unreadable(artifact)

    override suspend fun drop(database: String, views: List<String>) = current.drop(database, views)
}
