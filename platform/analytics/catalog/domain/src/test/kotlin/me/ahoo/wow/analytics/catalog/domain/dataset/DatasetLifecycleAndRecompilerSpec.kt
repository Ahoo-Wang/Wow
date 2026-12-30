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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.DropDatasetViews
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RefuseDatasetPublication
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
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * Covers deferred recompilation on transient warehouse unavailability (5-minute retry, exposure handling, pin
 * advancement, recovery, and catalog-store failure propagation), dropped-version tracking and the views recreated for
 * pins across retire/drop/publish/rollback/pinning, and retirement clearing pending publication approval requests.
 */
class DatasetLifecycleAndRecompilerSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private var sourcesUnavailable: Boolean = false
    private val warehouse = UnavailableAwareWarehouse()

    private class UnavailableAwareWarehouse : DatasetWarehouse {
        val delegate = MemoryDatasetWarehouse()
        var unavailableOnDescribe: Boolean = false
        var unavailableOnCreate: Boolean = false
        var refusalOnCreate: (() -> String?)? = null
        var unavailableOnDropView: (String) -> Boolean = { false }
        var verdictFailureOnDropView: (String) -> String? = { null }

        override suspend fun create(artifact: DatasetArtifact): List<SourceColumn> {
            if (unavailableOnCreate) throw StorageUnavailableException("ClickHouse unavailable on create.")
            refusalOnCreate?.invoke()?.let { throw DatasetWarehouseException(it) }
            return delegate.create(artifact)
        }

        override suspend fun describe(select: String): Described {
            if (unavailableOnDescribe) throw StorageUnavailableException("ClickHouse unavailable on describe.")
            return delegate.describe(select)
        }

        override fun unreadable(artifact: DatasetArtifact): List<String> = delegate.unreadable(artifact)

        override suspend fun drop(database: String, views: List<String>) {
            views.firstOrNull(unavailableOnDropView)?.let { view ->
                throw StorageUnavailableException("ClickHouse unavailable dropping $database.$view.")
            }
            views.firstNotNullOfOrNull { view ->
                verdictFailureOnDropView(view)?.let { reason -> "$database.$view: $reason" }
            }?.let { throw DatasetWarehouseException(it) }
            delegate.drop(database, views)
        }
    }

    private fun spec(
        policy: DatasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { id ->
                if (sourcesUnavailable) throw StorageUnavailableException("Catalog snapshot store unavailable.")
                catalog[id]
            },
            knownAggregates = known,
            datasetWarehouse = warehouse,
            datasetPolicy = policy,
        ),
        id = "shop.orders",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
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

    private fun relaxedOrders(): SourceState = DatasetFixtures.analyst(
        "orders",
        DatasetFixtures.ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = listOf("tenant", "owner", "phone", "member_id", "region").map { FieldSensitivity(it) },
    )

    @Test
    fun `no verdict while not exposed keeps serving, emits no domain event, and schedules a 5-minute retry`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        // Lowering phone sensitivity is not exposed: compilation differs, so the warehouse must be consulted.
        catalog[ORDERS_ID] = relaxedOrders()
        warehouse.unavailableOnDescribe = true

        whenCommand(RecompileDataset) {
            expectEventCount(0)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(1)
                serving()!!.version.assert().isEqualTo(1)
            }
        }

        // Warehouse recovers before the 5-minute scheduled retry fires: advanceTime executes RecompileDataset automatically.
        warehouse.unavailableOnDescribe = false
        advanceTime(5.minutes) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(2)
                serving()!!.version.assert().isEqualTo(2)
            }
        }
    }

    @Test
    fun `no verdict on create while not exposed also defers and retries until recovery`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        catalog[ORDERS_ID] = relaxedOrders()
        warehouse.unavailableOnCreate = true

        whenCommand(RecompileDataset) {
            expectEventCount(0)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(1)
            }
        }

        warehouse.unavailableOnCreate = false
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { current.assert().isEqualTo(2) }
        }
    }

    @Test
    fun `no verdict while checking whether the view still holds for an absent source keeps serving and schedules retry`() =
        spec {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
            catalog[REGIONS_ID] = null
            warehouse.unavailableOnDescribe = true

            whenCommand(RecompileDataset) {
                expectEventCount(0)
                expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                    serving()!!.version.assert().isEqualTo(1)
                }
            }
        }

    @Test
    fun `no verdict while exposed stops serving immediately, schedules retry, and publishes after recovery`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        // Tightening phone sensitivity makes version 1 exposed; warehouse gives no verdict.
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
        warehouse.unavailableOnDescribe = true

        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                stillServing.assert().isFalse()
                serving().assert().isNull()
                problems.assert().contains("The field phone is more protected now.")
            }
        }

        // Repeated deferral while already NEEDS_REVISION(serving = false): no duplicate event, retry rescheduled.
        advanceTime(5.minutes) {
            expectEventCount(0)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                stillServing.assert().isFalse()
            }
        }

        // Warehouse recovers before the next scheduled retry fires: recompilation publishes version 2 with tighter masking.
        warehouse.unavailableOnDescribe = false
        advanceTime(5.minutes) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(2)
                serving()!!.fields.first { it.name == "phone" }.sensitivity!!.level
                    .assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            }
        }
    }

    @Test
    fun `no verdict with an exposed older pin still moves that pin to the currently served version`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer(members = false), title = "Orders"),
            PublishDataset,
            ConfigureDatasetDistribution(
                DatasetDistribution(
                    targets = DatasetDistributionTargets(apps = setOf("web")),
                    channels = mapOf("stable" to 1),
                    appOverrides = mapOf("web" to 1),
                ),
            ),
        )
        // Version 2 does not read members; relaxing orders triggers warehouse describe (not exposed),
        // while version 1 (pinned) reads members which is now policy-governed (exposed).
        catalog[ORDERS_ID] = relaxedOrders()
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        warehouse.unavailableOnDescribe = true

        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetDistributionConfigured::class)
            expectScheduled(RECOMPILE, RecompileDataset, ScheduleRule.after(5.minutes))
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(2)
                distribution.channels.assert().isEqualTo(mapOf("stable" to 2))
                distribution.appOverrides.assert().isEqualTo(mapOf("web" to 2))
            }
        }
    }

    @Test
    fun `catalog store unavailability during recompile propagates instead of scheduling a warehouse retry`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        sourcesUnavailable = true
        assertThrownBy<StorageUnavailableException> {
            whenCommand(RecompileDataset) {}
        }
    }

    @Test
    fun `a dropped version pinned while the dataset is retired gets its view from the next publication`() = spec {
        val pinnedToV1 = DatasetDistribution(
            targets = DatasetDistributionTargets(apps = setOf("web")),
            channels = mapOf("stable" to 1, "canary" to 1),
            appOverrides = mapOf("web" to 1),
        )
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            RetireDataset,
            DropDatasetViews,
        )
        // A retired dataset serves nothing: no view is created for the pin yet.
        whenCommand(ConfigureDatasetDistribution(pinnedToV1)) {
            expectEvents(DatasetDistributionConfigured(pinnedToV1))
            expectState {
                droppedVersions.assert().containsExactly(1)
                dropped.assert().isTrue()
            }
        }
        warehouse.delegate.created.assert().isEmpty()
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(2)
                dropped.assert().isFalse()
                droppedVersions.assert().isEmpty()
                distribution.assert().isEqualTo(pinnedToV1)
            }
        }
        warehouse.delegate.created.keys.assert()
            .containsExactlyInAnyOrder(DatasetFixtures.ordersView(1), DatasetFixtures.ordersView(2))
    }

    @Test
    fun `a recompilation creates no view of a pin, and moves one that has none to the version served`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer(), title = "Orders v2"),
            PublishDataset,
            PromoteDatasetChannel("stable", 1),
        )
        // What an overtaken drop records when the warehouse refuses to make the view again.
        given(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(1))))
        warehouse.unavailableOnCreate = true
        whenCommand(RecompileDataset) {
            expectEvents(DatasetDistributionConfigured(DatasetDistribution(channels = mapOf("stable" to 2))))
        }
    }

    @Test
    fun `rolling back to a dropped version recreates its view, which promoting it then finds`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            RetireDataset,
            DropDatasetViews,
            ReviseDataset(fewer(), title = "Orders v2"),
            PublishDataset,
        )
        whenCommand(RollbackDataset(1)) {
            expectEvents(DatasetRolledBack(1, from = 2))
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(1)
                dropped.assert().isFalse()
                droppedVersions.assert().isEmpty()
            }
        }
        warehouse.delegate.created.keys.assert().contains(DatasetFixtures.ordersView(1))
        // After rolling back to v1 (recreating its view) and moving to v3, promoting v1 makes no view.
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { current.assert().isEqualTo(3) }
        }
        warehouse.unavailableOnCreate = true
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectState { distribution.channels.assert().isEqualTo(mapOf("stable" to 3, "canary" to 1)) }
        }
    }

    @Test
    fun `rolling back after a drop recreates the views of the other pinned versions in the same commit`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer(), title = "Orders v2"),
            PublishDataset,
            ConfigureDatasetDistribution(
                DatasetDistribution(
                    targets = DatasetDistributionTargets(apps = setOf("web")),
                    channels = mapOf("stable" to 1, "canary" to 2),
                    appOverrides = mapOf("web" to 1),
                ),
            ),
            RetireDataset,
            DropDatasetViews,
        )
        whenCommand(RollbackDataset(2)) {
            expectEventTypes(DatasetRolledBack::class, DatasetDistributionConfigured::class)
            expectState {
                current.assert().isEqualTo(2)
                droppedVersions.assert().isEmpty()
                distribution.channels.assert().isEqualTo(mapOf("stable" to 1, "canary" to 2))
                distribution.appOverrides.assert().isEqualTo(mapOf("web" to 1))
            }
        }
        warehouse.delegate.created.keys.assert()
            .containsExactlyInAnyOrder(DatasetFixtures.ordersView(1), DatasetFixtures.ordersView(2, fewer()))
    }

    @Test
    fun `retiring clears a pending publication request, while requesting after retirement stays approvable`() =
        spec(DatasetPolicy(database = "bi", retention = 7.days, approvePublications = true)) {
            val revised = DEFINITION.copy(
                columns = DEFINITION.columns + DatasetColumn("label", expression = "upper(o.region)"),
            )
            givenCommands(
                DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
                PublishDataset,
            )
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            givenCommands(
                ReviseDataset(revised, title = "Orders v2"),
                PublishDataset,
            )
            whenCommand(RetireDataset) {
                expectEvents(DatasetRetired(1))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.RETIRED)
                    requested.assert().isNull()
                    requestTitle.assert().isNull()
                    requestReasons.assert().isEmpty()
                }
            }
            // Approving or refusing the request made before retirement must answer NOT_REQUESTED.
            whenCommand(ApproveDatasetPublication, expectedVersion = 6) {
                expectRejected(DatasetRejections.NOT_REQUESTED)
            }
            whenCommand(RefuseDatasetPublication("retired"), expectedVersion = 6) {
                expectRejected(DatasetRejections.NOT_REQUESTED)
            }
            // Requesting publication again after retirement remains valid and approvable.
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState {
                    status.assert().isEqualTo(DatasetStatus.RETIRED)
                    requested.assert().isEqualTo(revised)
                }
            }
            whenCommand(ApproveDatasetPublication, expectedVersion = 7) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                    current.assert().isEqualTo(2)
                    requested.assert().isNull()
                    requestReasons.assert().isEmpty()
                }
            }
        }

    @Test
    fun `rolling back a retired and dropped current version calls warehouse create and clears droppedVersions`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            RetireDataset,
            DropDatasetViews,
        )
        warehouse.delegate.created.assert().isEmpty()
        whenCommand(RollbackDataset(1)) {
            expectEvents(DatasetRolledBack(1, from = 1))
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(1)
                dropped.assert().isFalse()
                droppedVersions.assert().isEmpty()
            }
        }
        warehouse.delegate.created.keys.assert().containsExactly(DatasetFixtures.ordersView(1))
    }

    @Test
    fun `partial drop failure records dropped views, reschedules the rest, and republishing recreates a pin's view`() {
        spec {
            givenCommands(
                DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
                PublishDataset,
                ReviseDataset(fewer(), title = "Orders v2"),
                PublishDataset,
                ConfigureDatasetDistribution(
                    DatasetDistribution(
                        targets = DatasetDistributionTargets(apps = setOf("web")),
                        channels = mapOf("stable" to 1),
                    ),
                ),
                RetireDataset,
            )
            // First drop fails before any view is dropped: rethrows so the caller/schedule retries cleanly.
            warehouse.unavailableOnDropView = { it.endsWith("_v1") }
            assertThrownBy<StorageUnavailableException> {
                whenCommand(DropDatasetViews) {}
            }

            // v1 drops cleanly, then v2 fails: commit DatasetViewsDropped([v1]) and reschedule DROP_VIEWS in 5 minutes.
            warehouse.unavailableOnDropView = { it.endsWith("_v2") }
            whenCommand(DropDatasetViews) {
                expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(1))))
                expectScheduled(DROP_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes))
                expectState {
                    droppedVersions.assert().containsExactly(1)
                    dropped.assert().isFalse()
                }
            }

            // Republishing before the retry recreates the view of v1, which stable stays pinned to; v2 kept its own.
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectScheduleCancelled(DROP_VIEWS)
                expectState {
                    current.assert().isEqualTo(3)
                    droppedVersions.assert().isEmpty()
                    distribution.channels.assert().isEqualTo(mapOf("stable" to 1))
                }
            }
            warehouse.delegate.created.keys.assert().containsExactlyInAnyOrder(
                DatasetFixtures.ordersView(1),
                DatasetFixtures.ordersView(2, fewer()),
                DatasetFixtures.ordersView(3, fewer()),
            )
        }
    }

    @Test
    fun `partial drop retry after 5 minutes drops remaining views and marks dataset dropped`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer(), title = "Orders v2"),
            PublishDataset,
            RetireDataset,
        )
        warehouse.unavailableOnDropView = { it.endsWith("_v2") }
        whenCommand(DropDatasetViews) {
            expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(1))))
            expectScheduled(DROP_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes))
        }
        warehouse.unavailableOnDropView = { false }
        advanceTime(5.minutes) {
            expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(2, fewer()))))
            expectState {
                droppedVersions.assert().containsExactly(1, 2)
                dropped.assert().isTrue()
            }
        }
    }

    @Test
    fun `partial drop after rolling back to an older version still drops newer views on retry`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer(), title = "Orders v2"),
            PublishDataset,
            RollbackDataset(1),
            RetireDataset,
        )
        warehouse.unavailableOnDropView = { it.endsWith("_v2") }
        whenCommand(DropDatasetViews) {
            expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(1))))
            expectScheduled(DROP_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes))
            expectState {
                current.assert().isEqualTo(1)
                droppedVersions.assert().containsExactly(1)
                dropped.assert().isTrue()
            }
        }
        warehouse.unavailableOnDropView = { false }
        advanceTime(5.minutes) {
            expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(2, fewer()))))
            expectState {
                droppedVersions.assert().containsExactly(1, 2)
                dropped.assert().isTrue()
            }
        }
        whenCommand(DropDatasetViews) { expectUnchanged() }
    }

    @Test
    fun `partial drop encountering a warehouse verdict records earlier drops and surfaces the verdict on retry`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
            PublishDataset,
            ReviseDataset(fewer(), title = "Orders v2"),
            PublishDataset,
            RetireDataset,
        )
        warehouse.verdictFailureOnDropView = { if (it.endsWith("_v2")) "Code: 497. ACCESS_DENIED" else null }
        whenCommand(DropDatasetViews) {
            expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(1))))
            expectScheduled(DROP_VIEWS, DropDatasetViews, ScheduleRule.after(5.minutes))
            expectState {
                droppedVersions.assert().containsExactly(1)
                dropped.assert().isFalse()
            }
        }
        advanceTime(5.minutes) {
            expectError<DatasetWarehouseException>()
            expectState {
                droppedVersions.assert().containsExactly(1)
            }
        }
        // First view remains recorded as dropped while v2's verdict failure surfaced cleanly.
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                current.assert().isEqualTo(3)
                droppedVersions.assert().containsExactly(1)
            }
        }
    }

    @Test
    fun `repeated recompile with warehouse refusals differing only in ClickHouse queryId emits no duplicate event`() =
        spec {
            givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
            catalog[ORDERS_ID] = relaxedOrders()
            var call = 0
            warehouse.refusalOnCreate = {
                call++
                "Code: 497. DB::Exception: Not enough privileges (queryId= 00000000-0000-0000-0000-00000000000$call)"
            }

            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    problems.single().assert()
                        .contains("Code: 497. DB::Exception: Not enough privileges")
                        .doesNotContain("queryId")
                }
            }
            whenCommand(RecompileDataset) {
                expectUnchanged()
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                }
            }
        }

    private companion object {
        const val DROP_VIEWS = "analytics-catalog.dataset.DropDatasetViews"
        const val RECOMPILE = "analytics-catalog.dataset.RecompileDataset"
    }
}
