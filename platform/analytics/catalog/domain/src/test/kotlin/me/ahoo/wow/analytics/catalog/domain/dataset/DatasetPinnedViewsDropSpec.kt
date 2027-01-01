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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.DropDatasetViews
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.Expectations
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * A pinned version's view that the end of a retirement dropped is made again for its pins, whatever the order the drop
 * and the end of the retirement come in (#10663).
 */
class DatasetPinnedViewsDropSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()

    private fun spec(
        policy: DatasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        datasetWarehouse: DatasetWarehouse = warehouse,
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = datasetWarehouse,
            datasetPolicy = policy,
        ),
        id = "shop.orders",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    private val pinnedToFirst = DatasetDistribution(
        targets = DatasetDistributionTargets(apps = setOf("web")),
        channels = mapOf("stable" to 1),
        appOverrides = mapOf("web" to 1),
    )

    private fun fewer(members: Boolean = true): DatasetDefinition {
        val columns = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        if (members) return columns
        return columns.copy(
            sources = columns.sources.filter { it.sourceId != MEMBERS_ID },
            joins = columns.joins.filter { it.alias != "m" },
            columns = columns.columns.filter { it.name != "member_phone" },
        )
    }

    private fun AggregateSpec<DatasetState>.firstVersionPinned() {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ConfigureDatasetDistribution(pinnedToFirst),
        )
    }

    private fun relaxedOrders(): SourceState = DatasetFixtures.analyst(
        "orders",
        DatasetFixtures.ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = listOf("tenant", "owner", "phone", "member_id", "region").map { FieldSensitivity(it) },
    )

    private fun artifact(version: Int): DatasetArtifact {
        val compiled = DatasetCompiler.compile(DEFINITION, catalog, "shop", "orders", version, "bi", "Orders")
        return (compiled as DatasetCompilation.Compiled).artifact
    }

    /** The view of [version]: the first is of the whole definition and each later one of [fewer], unless said. */
    private fun view(version: Int, of: DatasetDefinition = if (version == 1) DEFINITION else fewer()) =
        DatasetFixtures.ordersView(version, of)

    private val outage = StorageUnavailableException("ClickHouse is unavailable; retry later.")

    private val refusal = DatasetWarehouseException("Code: 47. Unknown identifier.")

    private fun pinnedTo(version: Int) =
        pinnedToFirst.copy(channels = mapOf("stable" to version), appOverrides = mapOf("web" to version))

    private fun AggregateSpec<DatasetState>.twoVersionsRetired() {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer()), PublishDataset, RetireDataset)
    }

    /** The end of the retirement, whose drop of the views a rollback to the second version is committed before. */
    private fun AggregateSpec<DatasetState>.dropOvertaken(expect: Expectations<DatasetState>.() -> Unit) =
        whenConflicted(DropDatasetViews, competing = listOf(DatasetRolledBack(2, from = 2)), expect = expect)

    @Test
    fun `a publication after a retirement should hold the pins, the views dropped in between made again`() = spec {
        twoVersionsRetired()
        advanceTime(7.days) { expectEvents(DatasetViewsDropped(listOf(view(1), view(2)))) }
        warehouse.created.assert().isEmpty()
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState {
                distribution.assert().isEqualTo(pinnedToFirst)
                serving()!!.version.assert().isEqualTo(1)
                droppedVersions.assert().containsExactly(2)
            }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(3))
        // A pin set after that, to a version whose view is still gone.
        whenCommand(PromoteDatasetChannel("canary", 2)) {
            expectEvents(DatasetChannelPromoted("canary", 2, previousVersion = null))
            expectState { droppedVersions.assert().isEmpty() }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2), view(3))
        // The end of the next retirement drops the views made again too.
        givenCommands(RetireDataset)
        advanceTime(7.days) { expectEvents(DatasetViewsDropped(listOf(view(1), view(2), view(3)))) }
        warehouse.created.assert().isEmpty()
    }

    @Test
    fun `a rollback after a retirement should make the views of the pins again too`() = spec {
        twoVersionsRetired()
        givenCommands(DropDatasetViews)
        whenCommand(RollbackDataset(2)) {
            expectEvents(DatasetRolledBack(2, from = 2), DatasetDistributionConfigured(pinnedToFirst))
            expectState { droppedVersions.assert().isEmpty() }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
    }

    @Test
    fun `a pin to a version whose view was dropped should be taken once the view is made again`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer()),
            PublishDataset,
            RetireDataset,
            DropDatasetViews,
            PublishDataset,
        )
        warehouse.failing = "Code: 497. Not enough privileges."
        for (pin in listOf(ConfigureDatasetDistribution(pinnedToFirst), PromoteDatasetChannel("stable", 1))) {
            whenCommand(pin) {
                expectRejected(DatasetRejections.VIEW_FAILED) {
                    message.assert().contains(view(1)).contains("Not enough privileges")
                }
                expectState {
                    distribution.assert().isEqualTo(DatasetDistribution.DEFAULT)
                    droppedVersions.assert().containsExactly(1, 2)
                }
            }
        }
        warehouse.failing = null
        whenCommand(ConfigureDatasetDistribution(pinnedToFirst)) {
            expectEvents(DatasetDistributionConfigured(pinnedToFirst))
            expectState { droppedVersions.assert().containsExactly(2) }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(3))
        // Its view is there now: another pin to it makes none.
        warehouse.failing = "Code: 497. Not enough privileges."
        whenCommand(PromoteDatasetChannel("canary", 1)) { expectEventTypes(DatasetChannelPromoted::class) }
    }

    @Test
    fun `a pin whose view is refused should move to the version served, and one no answer came for fail the command`() =
        spec {
            twoVersionsRetired()
            givenCommands(DropDatasetViews)
            warehouse.raising[view(1)] = StorageUnavailableException("ClickHouse is unavailable; retry later.")
            whenCommand(PublishDataset) {
                expectError<StorageUnavailableException>()
                expectState { distribution.assert().isEqualTo(pinnedToFirst) }
            }
            warehouse.raising[view(1)] = DatasetWarehouseException("Code: 47. Unknown identifier.")
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState {
                    distribution.assert().isEqualTo(
                        pinnedToFirst.copy(channels = mapOf("stable" to 3), appOverrides = mapOf("web" to 3)),
                    )
                    droppedVersions.assert().containsExactly(1, 2)
                }
            }
        }

    @Test
    fun `publishing without a warehouse should not move a pin whose view is gone`() {
        val connected = SwitchingWarehouse(warehouse)
        spec(datasetWarehouse = connected) {
            twoVersionsRetired()
            warehouse.raising[view(1)] = refusal
            dropOvertaken { expectEvents(DatasetViewsDropped(listOf(view(1)))) }
            warehouse.raising.clear()
            connected.current = DatasetWarehouse.NONE
            // Neither compiles anything new: only the pin's view is to be made again.
            for (again in listOf(PublishDataset, RollbackDataset(2))) {
                whenCommand(again) {
                    expectRejected(DatasetRejections.VIEW_FAILED) {
                        message.assert().contains(view(1)).contains("no warehouse")
                    }
                    expectState {
                        distribution.assert().isEqualTo(pinnedToFirst)
                        droppedVersions.assert().containsExactly(1)
                    }
                }
            }
            connected.current = warehouse
            whenCommand(PublishDataset) {
                expectEvents(DatasetDistributionConfigured(pinnedToFirst))
                expectState { droppedVersions.assert().isEmpty() }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
        }
    }

    @Test
    fun `a pin less protected than today should move though the warehouse does not answer`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer(members = false)), PublishDataset)
        // Only the first version reads the members; the second compiles to another view, so the warehouse is asked.
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        catalog[ORDERS_ID] = relaxedOrders()
        warehouse.outage = IllegalStateException("Unexpected result status 429")
        whenCommand(RecompileDataset) {
            expectEvents(
                DatasetDistributionConfigured(
                    pinnedToFirst.copy(channels = mapOf("stable" to 2), appOverrides = mapOf("web" to 2)),
                ),
            )
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
        // No pin left to move: the command fails as it met the warehouse.
        whenCommand(RecompileDataset) { expectError<IllegalStateException>() }
    }

    /**
     * A drop held between its read and its commit: it read the dataset as retired and dropped its views, and what ended
     * the retirement on another node is committed before it.
     */
    @Test
    fun `a drop that a rollback or a publication overtakes should leave the views of what is served`() {
        spec {
            twoVersionsRetired()
            whenConflicted(DropDatasetViews, competing = listOf(DatasetRolledBack(1, from = 2))) {
                expectUnchanged()
                expectState {
                    serving()!!.version.assert().isEqualTo(1)
                    droppedVersions.assert().isEmpty()
                }
            }
            warehouse.dropped.assert().containsExactly(view(1), view(2))
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
        }
        warehouse.created.clear()
        warehouse.dropped.clear()
        spec {
            twoVersionsRetired()
            whenConflicted(DropDatasetViews, competing = listOf(DatasetPublished(artifact(3), DEFINITION))) {
                expectUnchanged()
                expectState {
                    // The new version is current, the channel still pinned to the first.
                    current.assert().isEqualTo(3)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            warehouse.dropped.assert().containsExactly(view(1), view(2))
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2), view(3, DEFINITION))
        }
    }

    @Test
    fun `a rollback that a drop overtakes should make its views again`() = spec {
        twoVersionsRetired()
        // What the drop took, committed before the rollback is.
        warehouse.created.clear()
        whenConflicted(
            RollbackDataset(2),
            competing = listOf(DatasetViewsDropped(listOf(view(1), view(2)))),
        ) {
            expectEvents(DatasetRolledBack(2, from = 2), DatasetDistributionConfigured(pinnedToFirst))
            expectScheduleCancelled(DROP_VIEWS)
            expectState { droppedVersions.assert().isEmpty() }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
    }

    @Test
    fun `views an outage kept from being made again should be made after it, whatever is published meanwhile`() =
        spec {
            twoVersionsRetired()
            warehouse.raising[view(1)] = outage
            dropOvertaken {
                expectEventCount(0)
                expectScheduled(RESTORE_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes))
            }
            // The version served comes first.
            warehouse.created.keys.assert().containsExactly(view(2))
            warehouse.raising.clear()
            // Within the 5 minutes: it ends the schedule of the drop, and leaves the one of the views to make again.
            givenCommands(ReviseDataset(DEFINITION))
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectScheduleCancelled(DROP_VIEWS)
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(2), view(3, DEFINITION))
            advanceTime(5.minutes) {
                expectUnchanged()
                expectState {
                    current.assert().isEqualTo(3)
                    distribution.assert().isEqualTo(pinnedToFirst)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2), view(3, DEFINITION))
            expectNothingDue(5.minutes)
        }

    @Test
    fun `views made again for a dataset retired meanwhile should stay for its retention`() = spec {
        twoVersionsRetired()
        warehouse.raising[view(1)] = outage
        dropOvertaken { expectScheduled(RESTORE_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes)) }
        warehouse.raising.clear()
        givenCommands(RetireDataset)
        advanceTime(5.minutes) {
            expectUnchanged()
            expectState {
                status.assert().isEqualTo(DatasetStatus.RETIRED)
                droppedVersions.assert().isEmpty()
            }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
        advanceTime(7.days) { expectEvents(DatasetViewsDropped(listOf(view(1), view(2)))) }
        warehouse.created.assert().isEmpty()
    }

    @Test
    fun `a pinned version's view the warehouse refuses to make again should be recorded, and its pins moved`() = spec {
        twoVersionsRetired()
        warehouse.raising[view(1)] = refusal
        dropOvertaken {
            expectEvents(DatasetViewsDropped(listOf(view(1))))
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(Duration.ZERO))
            expectState { droppedVersions.assert().containsExactly(1) }
        }
        warehouse.created.keys.assert().containsExactly(view(2))
        advanceTime(Duration.ZERO) {
            expectEvents(DatasetDistributionConfigured(pinnedTo(2)))
            expectState {
                serving()!!.version.assert().isEqualTo(2)
                droppedVersions.assert().containsExactly(1)
            }
        }
    }

    @Test
    fun `the served version's view refused to be made again should be mended by what serves the dataset next`() {
        fun lost(block: AggregateSpec<DatasetState>.() -> Unit) = spec {
            warehouse.created.clear()
            twoVersionsRetired()
            warehouse.raising[view(2)] = refusal
            dropOvertaken {
                expectEvents(DatasetViewsDropped(listOf(view(2))))
                expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(Duration.ZERO))
            }
            warehouse.created.keys.assert().containsExactly(view(1))
            block()
            warehouse.raising.clear()
        }
        // The recompilation it schedules, or an editor who publishes the same definition first.
        lost {
            advanceTime(Duration.ZERO) {
                expectEventTypes(DatasetPublished::class)
                expectState { current.assert().isEqualTo(3) }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(3))
        }
        lost {
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { current.assert().isEqualTo(3) }
            }
        }
        lost {
            warehouse.raising.clear()
            whenCommand(RollbackDataset(2)) {
                expectEvents(DatasetRolledBack(2, from = 2))
                expectState { droppedVersions.assert().isEmpty() }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
        }
        // The next version's view is refused too: nothing serves a version without one, and a pin to one that has its
        // view goes on.
        lost {
            warehouse.raising[view(3)] = refusal
            advanceTime(Duration.ZERO) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    serves(2).assert().isFalse()
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
        }
    }

    @Test
    fun `pins moved to a served version whose view is lost should not hide that it is`() = spec {
        twoVersionsRetired()
        warehouse.raising[view(1)] = refusal
        warehouse.raising[view(2)] = refusal
        dropOvertaken { expectEvents(DatasetViewsDropped(listOf(view(2), view(1)))) }
        warehouse.outage = outage
        advanceTime(Duration.ZERO) {
            expectEvents(DatasetDistributionConfigured(pinnedTo(2)))
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState { droppedVersions.assert().containsExactly(1, 2) }
        }
        warehouse.outage = null
        advanceTime(5.minutes) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState {
                distribution.assert().isEqualTo(pinnedTo(3))
                serving()!!.version.assert().isEqualTo(3)
            }
        }
        warehouse.created.keys.assert().containsExactly(view(3))
    }

    @Test
    fun `a view that is there should not be taken for lost though the warehouse refuses to make it again`() = spec {
        twoVersionsRetired()
        warehouse.raising[view(1)] = outage
        dropOvertaken { expectEventCount(0) }
        // The first try made it.
        warehouse.raising.clear()
        warehouse.raising[view(2)] = refusal
        advanceTime(5.minutes) {
            expectUnchanged()
            expectState { droppedVersions.assert().isEmpty() }
        }
        warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
    }

    @Test
    fun `the end of a retirement should make the pins' views again though no event says they were dropped`() {
        // What a drop took whose event was never stored: its append failed, or its node stopped.
        fun taken(block: AggregateSpec<DatasetState>.() -> Unit) = spec {
            twoVersionsRetired()
            warehouse.created.clear()
            block()
        }
        taken {
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    distribution.assert().isEqualTo(pinnedToFirst)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(3))
            // Nor is a version pinned only after that taken to have its view.
            whenCommand(PromoteDatasetChannel("canary", 2)) {
                expectEvents(DatasetChannelPromoted("canary", 2, previousVersion = null))
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2), view(3))
        }
        taken {
            whenCommand(RollbackDataset(2)) { expectEvents(DatasetRolledBack(2, from = 2)) }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(2))
        }
        taken {
            warehouse.raising[view(1)] = refusal
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState { distribution.assert().isEqualTo(pinnedTo(3)) }
            }
        }
    }

    @Test
    fun `the end of a retirement should drop the view a failed rollback left of a version known as dropped`() = spec {
        twoVersionsRetired()
        givenCommands(DropDatasetViews)
        // It makes the view of the version it names, then meets the outage on the pinned one's.
        warehouse.raising[view(1)] = outage
        whenCommand(RollbackDataset(2)) {
            expectError<StorageUnavailableException>()
            expectState { droppedVersions.assert().containsExactly(1, 2) }
        }
        warehouse.created.keys.assert().containsExactly(view(2))
        warehouse.raising.clear()
        givenCommands(PublishDataset, RetireDataset)
        advanceTime(7.days) {
            // The second version's was recorded before.
            expectEvents(DatasetViewsDropped(listOf(view(1), view(3))))
            expectState { droppedVersions.assert().containsExactly(1, 2, 3) }
        }
        warehouse.created.assert().isEmpty()
    }

    @Test
    fun `changing targets should not forget a kept pin whose view is recorded as dropped`() {
        val otherTargets = pinnedToFirst.copy(targets = DatasetDistributionTargets(apps = setOf("web", "mobile")))
        spec {
            twoVersionsRetired()
            warehouse.raising[view(1)] = refusal
            warehouse.raising[view(2)] = refusal
            warehouse.raising[view(3)] = refusal
            dropOvertaken { expectEvents(DatasetViewsDropped(listOf(view(2), view(1)))) }
            advanceTime(Duration.ZERO) {
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    serving().assert().isNull()
                    droppedVersions.assert().containsExactly(1, 2)
                }
            }
            whenCommand(ConfigureDatasetDistribution(otherTargets)) {
                expectRejected(DatasetRejections.VIEW_FAILED)
                expectState { droppedVersions.assert().containsExactly(1, 2) }
            }
            warehouse.raising.remove(view(3))
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState {
                    distribution.assert().isEqualTo(pinnedTo(3))
                    serving()!!.version.assert().isEqualTo(3)
                }
            }
        }
        warehouse.created.clear()
        warehouse.dropped.clear()
        warehouse.raising.clear()
        spec {
            twoVersionsRetired()
            warehouse.raising[view(1)] = refusal
            warehouse.raising[view(2)] = refusal
            warehouse.raising[view(3)] = refusal
            dropOvertaken { expectEvents(DatasetViewsDropped(listOf(view(2), view(1)))) }
            advanceTime(Duration.ZERO) { expectState { droppedVersions.assert().containsExactly(1, 2) } }
            warehouse.raising.remove(view(1))
            whenCommand(ConfigureDatasetDistribution(otherTargets)) {
                expectEvents(DatasetDistributionConfigured(otherTargets))
                expectState { droppedVersions.assert().containsExactly(2) }
            }
            warehouse.created.keys.assert().containsExactly(view(1))
            warehouse.raising.remove(view(3))
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    distribution.assert().isEqualTo(otherTargets)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
            warehouse.created.keys.assert().containsExactlyInAnyOrder(view(1), view(3))
        }
    }

    private companion object {
        const val DROP_VIEWS = "analytics-catalog.dataset.DropDatasetViews"
        const val RESTORE_VIEWS = "analytics-catalog.dataset.RestoreDatasetViews"
        const val RECOMPILE = "analytics-catalog.dataset.RecompileDataset"
    }
}
