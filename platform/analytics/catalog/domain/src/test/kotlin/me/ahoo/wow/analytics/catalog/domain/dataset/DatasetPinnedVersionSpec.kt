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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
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

    /** [version] of [DEFINITION], compiled against the catalog as it is. */
    private fun artifact(version: Int): DatasetArtifact {
        val compiled = DatasetCompiler.compile(DEFINITION, catalog, "shop", "orders", version, "bi", "Orders")
        return (compiled as DatasetCompilation.Compiled).artifact
    }

    private fun DatasetState.phoneOf(app: String? = null) =
        resolvedVersion(app = app)!!.artifact.fields.first { it.name == "phone" }.sensitivity!!.level

    @Test
    fun `pins to the version a recompilation protects more should move to the one it publishes`() = spec {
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
    fun `pins to another definition that is less protected than today should move to the version served`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer(members = false)), PublishDataset)
        // Only the first version reads the members.
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectEvents(
                DatasetDistributionConfigured(
                    pinnedToFirst.copy(channels = mapOf("stable" to 2), appOverrides = mapOf("web" to 2)),
                ),
            )
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
    }

    @Test
    fun `a channel's pin that moves should change no other channel`() = spec {
        givenCommands(DraftDataset("shop", "orders", DEFINITION, title = "Orders"), PublishDataset)
        givenCommands(ReviseDataset(fewer(members = false)), PublishDataset, PromoteDatasetChannel("canary", 1))
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectState {
                distribution.channels.assert().isEqualTo(mapOf("canary" to 2))
                // Only the canary is given a version: the others still get none.
                resolvedVersion().assert().isNull()
            }
        }
    }

    @Test
    fun `a dataset that serves nothing should keep its pins, and hold them once it serves a version`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer()), PublishDataset)
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState { serving().assert().isNull() }
        }
        whenCommand(ReviseDataset(fewer(members = false))) {}
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState { serving()!!.version.assert().isEqualTo(3) }
        }
        whenCommand(PromoteDatasetChannel("stable", 1)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) {
                // No rollback to it would be accepted either.
                message.assert().contains("the access policy of shop.member decides its rows")
                    .doesNotContain("RollbackDataset")
            }
        }
    }

    @Test
    fun `a pin to a version whose definition is refused for what is protected now should move`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer(members = false).copy(identity = null)), PublishDataset)
        // The first version's identity column is sensitive now: its definition is refused, the second one's is not.
        catalog[ORDERS_ID] = DatasetFixtures.analyst(
            "orders",
            DatasetFixtures.ORDERS.columns,
            tenant = "tenant",
            owner = "owner",
            sensitivity = DatasetFixtures.ORDERS.sensitivity.map {
                if (it.path == "member_id") it.copy(level = SensitivityLevel.DISPLAY) else it
            },
        )
        whenCommand(RecompileDataset) {
            expectState { distribution.channels.getValue("stable").assert().isNotEqualTo(1) }
        }
    }

    @Test
    fun `a source under review, or gone for a while, should move no pin until it protects more`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer()), PublishDataset)
        for (unusable in listOf(DatasetFixtures.confidentialOrders(reviewed = false), null)) {
            catalog[ORDERS_ID] = unusable
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState { serving()!!.version.assert().isEqualTo(1) }
            }
            whenCommand(PromoteDatasetChannel("canary", 1)) { expectRejected(DatasetRejections.DEFINITION_INVALID) }
            catalog[ORDERS_ID] = DatasetFixtures.ORDERS
            whenCommand(RecompileDataset) {
                expectEvents(DatasetRevisionCleared(2))
                expectState { distribution.assert().isEqualTo(pinnedToFirst) }
            }
        }
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders(reviewed = false)
        givenCommands(RecompileDataset)
        catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState { phoneOf().assert().isEqualTo(SensitivityLevel.CONFIDENTIAL) }
        }
    }

    @Test
    fun `a pin to a version that reads another tenant column than today should move, and be given no more`() = spec {
        givenCommands(DraftDataset("shop", "orders", fewer(members = false), title = "Orders"), PublishDataset)
        givenCommands(PromoteDatasetChannel("stable", 1))
        catalog[ORDERS_ID] = DatasetFixtures.analyst(
            "orders",
            DatasetFixtures.ORDERS.columns,
            tenant = "region",
            owner = "owner",
            sensitivity = DatasetFixtures.ORDERS.sensitivity,
        )
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
        whenCommand(PromoteDatasetChannel("stable", 1)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) {
                message.assert().contains("reads its sources otherwise now")
            }
        }
    }

    @Test
    fun `a pin to a version that reads a source column of another type now should move`() = spec {
        firstVersionPinned()
        givenCommands(ReviseDataset(fewer(members = false)), PublishDataset)
        // Only the first version reads the members' state.
        catalog[MEMBERS_ID] = DatasetFixtures.members().apply {
            val native = columns.map { if (it.name == "state") it.copy(type = "JSON") else it }
            onSourcing(SourceTableChanged(tableUuid, tableEngine, native))
        }
        whenCommand(RecompileDataset) {
            expectEvents(
                DatasetDistributionConfigured(
                    pinnedToFirst.copy(channels = mapOf("stable" to 2), appOverrides = mapOf("web" to 2)),
                ),
            )
        }
    }

    /** What an earlier release candidate published says nothing of the types: it is never taken for a match (#10400). */
    @Test
    fun `a version that does not say which types it read should be served to no one until it is published again`() = spec {
        givenState(version = 3) {
            onSourcing(DatasetDrafted("shop", "orders", DEFINITION, listOf(ORDERS_ID), title = "Orders"))
            onSourcing(DatasetPublished(artifact(1).copy(sourceColumns = null), DEFINITION))
            serving().assert().isNull()
        }
        whenCommand(RecompileDataset) {
            expectEvents(DatasetNeedsRevision(listOf("$UNRECORDED $PUBLISH_AGAIN"), serving = false))
        }
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { serving()!!.version.assert().isEqualTo(2) }
        }
        whenCommand(PromoteDatasetChannel("canary", 1)) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) {
                message.assert().contains(UNRECORDED).doesNotContain(PUBLISH_AGAIN)
            }
        }
    }

    @Test
    fun `publishing again, or switching back to the version served, should hold pins set before they were held`() {
        for (command in listOf(PublishDataset, RollbackDataset(2))) {
            spec {
                givenState(version = 4) {
                    onSourcing(DatasetDrafted("shop", "orders", DEFINITION, listOf(ORDERS_ID), title = "Orders"))
                    onSourcing(DatasetPublished(artifact(1), DEFINITION))
                    catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
                    onSourcing(DatasetPublished(artifact(2), DEFINITION))
                    onSourcing(DatasetChannelPromoted("stable", 1))
                }
                // Pinned already, but no application was: judged as a new pin is.
                whenCommand(
                    ConfigureDatasetDistribution(
                        DatasetDistribution(channels = mapOf("stable" to 1), appOverrides = mapOf("web" to 1)),
                    ),
                ) { expectRejected(DatasetRejections.DEFINITION_INVALID) }
                whenCommand(command) {
                    expectEvents(DatasetDistributionConfigured(DatasetDistribution(channels = mapOf("stable" to 2))))
                }
                whenCommand(command) { expectUnchanged() }
            }
            catalog[ORDERS_ID] = DatasetFixtures.ORDERS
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
    fun `a version as protected as today should be pinned when its sources protect less`() = spec {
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

    private val noRegions: DatasetDefinition = DEFINITION.copy(
        sources = DEFINITION.sources.filter { it.alias != "r" },
        joins = DEFINITION.joins.filter { it.alias != "r" },
        columns = DEFINITION.columns.filter { it.name != "region" },
    )

    private fun unreviewedRegions(): SourceState = DatasetFixtures.analyst(
        "regions",
        DatasetFixtures.REGIONS.columns,
        tenant = null,
        sensitivity = DatasetFixtures.REGIONS.sensitivity,
        tenantless = true,
        reviewed = false,
    )

    @Test
    fun `an unrelated source under review keeps pins, while tightening sensitivity or scope on a bound source moves them`() {
        spec {
            firstVersionPinned()
            givenCommands(ReviseDataset(noRegions), PublishDataset)
            catalog[DatasetFixtures.REGIONS_ID] = unreviewedRegions()
            whenCommand(RecompileDataset) {
                expectUnchanged()
                expectState { distribution.assert().isEqualTo(pinnedToFirst) }
            }
        }
        catalog[DatasetFixtures.REGIONS_ID] = DatasetFixtures.REGIONS

        spec {
            firstVersionPinned()
            givenCommands(ReviseDataset(noRegions), PublishDataset)
            catalog[DatasetFixtures.REGIONS_ID] = unreviewedRegions()
            catalog[ORDERS_ID] = DatasetFixtures.confidentialOrders()
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState {
                    distribution.channels.assert().isEqualTo(mapOf("stable" to 3))
                    distribution.appOverrides.assert().isEqualTo(mapOf("web" to 3))
                }
            }
        }
        catalog[DatasetFixtures.REGIONS_ID] = DatasetFixtures.REGIONS
        catalog[ORDERS_ID] = DatasetFixtures.ORDERS

        val noRegionsOrMembers = noRegions.copy(
            sources = noRegions.sources.filter { it.alias != "m" },
            joins = noRegions.joins.filter { it.alias != "m" },
            columns = noRegions.columns.filter { it.name != "member_phone" },
        )
        spec {
            firstVersionPinned()
            givenCommands(ReviseDataset(noRegionsOrMembers), PublishDataset)
            catalog[DatasetFixtures.REGIONS_ID] = unreviewedRegions()
            catalog[ORDERS_ID] = DatasetFixtures.analyst(
                "orders",
                DatasetFixtures.ORDERS.columns,
                tenant = "region",
                owner = "owner",
                sensitivity = DatasetFixtures.ORDERS.sensitivity,
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class, DatasetDistributionConfigured::class)
                expectState {
                    distribution.channels.assert().isEqualTo(mapOf("stable" to 3))
                    distribution.appOverrides.assert().isEqualTo(mapOf("web" to 3))
                }
            }
        }
    }

    @Test
    fun `a pin moves when a bound source adds a policy while another source is under review`() {
        val noRegionsOrMembers = noRegions.copy(
            sources = noRegions.sources.filter { it.alias != "m" },
            joins = noRegions.joins.filter { it.alias != "m" },
            columns = noRegions.columns.filter { it.name != "member_phone" },
        )
        val governedMembers = SourceState().apply {
            val base = DatasetFixtures.members()
            val cols = base.columns + listOf(
                me.ahoo.wow.analytics.catalog.api.source.SourceColumn("access", "String"),
                me.ahoo.wow.analytics.catalog.api.source.SourceColumn("access_region", "Nullable(String)"),
            )
            onSourcing(
                me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted(
                    connection = me.ahoo.wow.analytics.catalog.domain.FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = me.ahoo.wow.analytics.catalog.domain.FakeCatalog.DATABASE,
                    table = "members",
                    tableUuid = base.tableUuid,
                    tableEngine = base.tableEngine,
                    columns = cols,
                    enrichment = base.enrichment!!.copy(
                        access = "policy",
                        accessAttributes = listOf(
                            me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute("region", "string"),
                        ),
                        accessPolicyMode = "declarative",
                        accessPolicyDigest = "d1",
                        accessPolicyRule = """{"kind":"allow"}""",
                    ),
                    tenantColumn = base.tenantColumn!!,
                    sensitivity = base.sensitivity,
                    claimed = base.claimed,
                    declaredPaths = base.declaredPaths,
                    describedColumns = cols,
                ),
            )
        }
        spec {
            firstVersionPinned()
            givenCommands(ReviseDataset(noRegionsOrMembers), PublishDataset)
            catalog[DatasetFixtures.REGIONS_ID] = unreviewedRegions()
            catalog[MEMBERS_ID] = governedMembers
            whenCommand(RecompileDataset) {
                expectEvents(
                    DatasetDistributionConfigured(
                        pinnedToFirst.copy(channels = mapOf("stable" to 2), appOverrides = mapOf("web" to 2)),
                    ),
                )
            }
        }
    }

    @Test
    fun `a pin moves when an undeclared JSON path tightens sensitivity on a source that lost enrichment`() {
        val noMembers = DEFINITION.copy(
            sources = DEFINITION.sources.filter { it.alias != "m" },
            joins = DEFINITION.joins.filter { it.alias != "m" },
            columns = DEFINITION.columns.filter { it.name != "member_phone" },
        )
        val tightenedLost = DatasetFixtures.members().apply {
            onSourcing(me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost(emptyList()))
            onSourcing(
                me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused(
                    reasons = listOf("untrusted"),
                    tightened = listOf(FieldSensitivity("state.customer.phone", SensitivityLevel.CONFIDENTIAL)),
                ),
            )
        }
        spec {
            firstVersionPinned()
            givenCommands(ReviseDataset(noMembers), PublishDataset)
            catalog[MEMBERS_ID] = tightenedLost
            whenCommand(RecompileDataset) {
                expectEvents(
                    DatasetDistributionConfigured(
                        pinnedToFirst.copy(channels = mapOf("stable" to 2), appOverrides = mapOf("web" to 2)),
                    ),
                )
            }
        }
    }
}
