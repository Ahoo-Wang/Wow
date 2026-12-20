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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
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
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * A version a channel or an app override gives is served only while a publication of its definition would give no less
 * protection today, as a rollback to it is ([DatasetRollbackSpec]).
 */
class DatasetPinnedVersionSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val warehouse = MemoryDatasetWarehouse()

    private fun spec(
        policy: DatasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = known,
            datasetWarehouse = warehouse,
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

    /** [DEFINITION] without its last column, and, with [members] false, without the members it joins. */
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

    private fun DatasetState.phoneOf(app: String? = null) =
        resolvedVersion(app = app)!!.artifact.fields.first { it.name == "phone" }.sensitivity!!.level

    @Test
    fun `pins to the version a recompilation protects more should follow it`() = spec {
        firstVersionPinned()
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState {
                distribution.assert().isEqualTo(
                    pinnedToFirst.copy(channels = mapOf("stable" to 2), appOverrides = mapOf("web" to 2)),
                )
                phoneOf().assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                phoneOf("web").assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
            }
        }
        whenCommand(RecompileDataset) { expectUnchanged() }
    }

    @Test
    fun `a pin to another definition that is less protected than today should end, and the others stay`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer(members = false)), PublishDataset)
        givenCommands(ConfigureDatasetDistribution(pinnedToFirst.copy(channels = mapOf("stable" to 1, "canary" to 2))))
        // Only the first version reads the members.
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectEvents(
                DatasetDistributionConfigured(
                    pinnedToFirst.copy(channels = mapOf("canary" to 2), appOverrides = emptyMap()),
                ),
            )
            expectState {
                current.assert().isEqualTo(2)
                serving().assert().isNull()
                resolvedVersion("canary")!!.artifact.version.assert().isEqualTo(2)
            }
        }
    }

    @Test
    fun `a dataset over a source the catalog may not read should end its pins, and a later publication restore none`() =
        spec {
            firstVersionPinned()
            givenCommands(ReviseDataset(fewer()), PublishDataset)
            catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class, DatasetDistributionConfigured::class)
                expectState { serving().assert().isNull() }
            }
            whenCommand(ReviseDataset(fewer(members = false))) {}
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(3) }
            }
            whenCommand(PromoteDatasetChannel("stable", 1)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("the access policy of shop.member decides its rows")
                }
            }
        }

    @Test
    fun `a version less protected than today should be pinned by no promotion and no distribution`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
        givenCommands(RecompileDataset)
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) {
                message.assert().contains("The field phone is more protected now.")
            }
        }
        whenCommand(ConfigureDatasetDistribution(pinnedToFirst)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID)
        }
        whenCommand(PromoteDatasetChannel("canary", 2)) {
            expectEvents(DatasetChannelPromoted("canary", 2, previousVersion = null))
        }
    }

    @Test
    fun `a version as protected as today should be pinned whatever else changed of it`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        givenCommands(ReviseDataset(fewer(), title = "Fewer"), PublishDataset)
        // The sources protect less now: the first version still shows no more than a publication would.
        catalog[ORDERS_ID] = DatasetFixtures.analyst(
            "orders",
            DatasetFixtures.ORDERS.columns,
            tenant = "tenant",
            owner = "owner",
            sensitivity = listOf("tenant", "owner", "phone", "member_id", "region").map { FieldSensitivity(it) },
        )
        whenCommand(PromoteDatasetChannel("stable", 1)) { expectEventTypes(DatasetChannelPromoted::class) }
    }

    @Test
    fun `a publication after a retirement should hold the pins to the sources as they are by then`() = spec {
        firstVersionPinned()
        givenCommands(RetireDataset)
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
        whenCommand(RecompileDataset) { expectUnchanged() }
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState { phoneOf().assert().isEqualTo(SensitivityLevel.CONFIDENTIAL) }
        }
    }

    @Test
    fun `an approved publication should hold the pins too`() =
        spec(DatasetPolicy(database = "bi", retention = 7.days, approvePublications = true)) {
            givenCommands(
                DraftDataset("shop", "orders", DEFINITION, title = "Orders"),
                PublishDataset,
                ApproveDatasetPublication,
                ConfigureDatasetDistribution(pinnedToFirst),
                RetireDataset,
            )
            catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
            whenCommand(ApproveDatasetPublication) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState { phoneOf().assert().isEqualTo(SensitivityLevel.CONFIDENTIAL) }
            }
        }

    @Test
    fun `a rollback should hold the pins to the other versions`() = spec {
        givenCommands(DraftDataset("shop", "orders", fewer(members = false), title = "Orders"), PublishDataset)
        givenCommands(ReviseDataset(DEFINITION, title = "Orders"), PublishDataset)
        givenCommands(PromoteDatasetChannel("stable", 2), RetireDataset)
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RollbackDataset(1)) {
            expectEventTypes(DatasetRolledBack::class, DatasetDistributionConfigured::class)
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
    }
}
