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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.showsMoreThan
import me.ahoo.wow.analytics.catalog.api.dataset.uncovered
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.days

class DatasetApprovalAndGovernanceSpec {
    private val northern = DEFINITION.copy(filters = listOf("r.name = 'North'"))

    private fun regions(level: SensitivityLevel?) = DatasetFixtures.analyst(
        "regions",
        REGIONS.columns,
        sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name", level)),
        tenantless = true,
    )

    @Test
    fun `approve after CONFIDENTIAL is lowered to DISPLAY publishes`() {
        val catalog = SOURCES.toMutableMap<String, SourceState?>()
        catalog[REGIONS_ID] = regions(SensitivityLevel.CONFIDENTIAL)
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.orders",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "orders", northern))
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
            catalog[REGIONS_ID] = regions(SensitivityLevel.DISPLAY)
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(1) }
            }
        }
    }

    @Test
    fun `recompile after CONFIDENTIAL is lowered to DISPLAY publishes`() {
        val catalog = SOURCES.toMutableMap<String, SourceState?>()
        catalog[REGIONS_ID] = regions(SensitivityLevel.CONFIDENTIAL)
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.orders",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "orders", northern), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            catalog[REGIONS_ID] = regions(SensitivityLevel.DISPLAY)
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(2) }
            }
        }
    }

    private fun baseAdopted(): WowEnrichmentAdopted {
        val cols = listOf(
            SourceColumn("id", "String"),
            SourceColumn("tenant_id", "String"),
            SourceColumn("alt_tenant", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("state", "String"),
        )
        return WowEnrichmentAdopted(
            connection = FakeCatalog.CONNECTION,
            engine = "clickhouse",
            database = FakeCatalog.DATABASE,
            table = "shop__order__state",
            tableUuid = "uuid-state",
            tableEngine = "ReplacingMergeTree",
            columns = cols,
            enrichment = WowEnrichment(
                service = "shop-service",
                context = "shop",
                aggregate = "order",
                role = "state",
                ownership = "TENANT",
                fingerprint = "fp-1",
                writer = "wow_sink",
                writtenAt = "2026-12-25 10:00:00.000",
                eventRevisions = mapOf("OrderCreated" to 1),
                access = "default",
            ),
            tenantColumn = "tenant_id",
            ownerColumn = "owner_id",
            spaceColumn = "space_id",
            describedColumns = cols,
            tableReadMode = TableReadMode.FINAL,
        )
    }

    @Test
    fun `adoption with another access rule, scope column, role, aggregate, or from analyst clears approved`() {
        val initial = baseAdopted()
        val governanceMutations: List<WowEnrichmentAdopted.() -> WowEnrichmentAdopted> = listOf(
            { copy(enrichment = enrichment.copy(access = "policy", accessPolicyMode = "declarative")) },
            { copy(tenantColumn = "alt_tenant") },
            { copy(ownerColumn = null) },
            { copy(spaceColumn = null) },
            { copy(enrichment = enrichment.copy(role = "state_flat")) },
            { copy(enrichment = enrichment.copy(aggregate = "invoice")) },
            { copy(enrichment = enrichment.copy(context = "billing")) },
            { copy(enrichment = enrichment.copy(service = "billing-service")) },
            { copy(enrichment = enrichment.copy(ownership = "OWNER")) },
        )
        governanceMutations.forEach { mutate ->
            val state = SourceState().apply {
                onSourcing(initial)
                onSourcing(SourceApproved)
            }
            state.approved.assert().isTrue()
            state.onSourcing(initial.mutate())
            state.approved.assert().isFalse()
        }

        // Approved analyst source becoming a Wow source clears approved even if scope columns match.
        val analyst = DatasetFixtures.analyst(
            "shop__order__state",
            initial.columns,
            tenant = "tenant_id",
            owner = "owner_id",
        ).apply { onSourcing(SourceApproved) }
        analyst.approved.assert().isTrue()
        analyst.onSourcing(initial.copy(spaceColumn = null, fromAnalyst = true))
        analyst.approved.assert().isFalse()
    }

    @Test
    fun `adoption with only a new fingerprint, columns, or revisions keeps approved`() {
        val initial = baseAdopted()
        val widerCols = initial.columns + SourceColumn("note", "String")
        val state = SourceState().apply {
            onSourcing(initial)
            onSourcing(SourceApproved)
        }
        state.onSourcing(
            initial.copy(
                columns = widerCols,
                describedColumns = widerCols,
                enrichment = initial.enrichment.copy(
                    fingerprint = "fp-2",
                    writtenAt = "2026-12-25 11:00:00.000",
                    eventRevisions = mapOf("OrderCreated" to 2),
                ),
            ),
        )
        state.approved.assert().isTrue()
    }

    @Test
    fun `approval switch on, tenant column changed on adopted Wow source stops serving`() {
        val stateId = DatasetFixtures.id("shop__order__state")
        val initial = baseAdopted()
        val source = SourceState().apply {
            onSourcing(initial)
            onSourcing(SourceApproved)
        }
        val catalog = mutableMapOf<String, SourceState?>(stateId to source)
        val definition = DEFINITION.copy(
            sources = listOf(DatasetSource("o", stateId)),
            subject = "o",
            joins = emptyList(),
            columns = listOf(DatasetColumn("order_id", from = "o.id")),
            filters = emptyList(),
            identity = "order_id",
            eventTime = null,
        )
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days, approveSources = true),
            ),
            id = "shop.orders_view",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "orders_view", definition), PublishDataset)
            // Adopting a changed tenant column clears approved AND must immediately stop serving v1 on recompile!
            source.onSourcing(initial.copy(tenantColumn = "alt_tenant"))
            source.approved.assert().isFalse()
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
        }
    }

    @Test
    fun `stored records without sourceColumns or tableReadMode do not read, and servingMode has no ignore annotation`() {
        val compiled = DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 1) as DatasetCompilation.Compiled
        val artifact = compiled.artifact
        val artifactNode = WowJson.mapper.valueToTree<ObjectNode>(artifact).apply { remove("sourceColumns") }
        assertThrows<JacksonException> {
            WowJson.mapper.treeToValue(artifactNode, DatasetArtifact::class.java)
        }

        DatasetDistribution::class.java.getAnnotation(JsonIgnoreProperties::class.java).assert().isNull()
        WowJson.mapper.readValue("""{"servingMode":"ACTIVE"}""", DatasetDistribution::class.java)
            .assert().isEqualTo(DatasetDistribution.DEFAULT)

        assertThrows<JacksonException> {
            WowJson.mapper.readValue(
                """{"connection":"c","engine":"clickhouse","database":"d","table":"t","tableUuid":"u","tableEngine":"MergeTree","columns":[]}""",
                SourceDrafted::class.java,
            )
        }
        assertThrows<JacksonException> {
            WowJson.mapper.readValue(
                """{"tableUuid":"u","tableEngine":"MergeTree","columns":[]}""",
                SourceTableChanged::class.java,
            )
        }
        val adoptedNode = WowJson.mapper.valueToTree<ObjectNode>(baseAdopted()).apply { remove("tableReadMode") }
        assertThrows<JacksonException> {
            WowJson.mapper.treeToValue(adoptedNode, WowEnrichmentAdopted::class.java)
        }
    }

    private fun verifyGovernanceRecompileStopsServing(mutate: WowEnrichmentAdopted.() -> WowEnrichmentAdopted) {
        val stateId = DatasetFixtures.id("shop__order__state")
        val initial = baseAdopted()
        val source = SourceState().apply {
            onSourcing(initial)
            onSourcing(SourceApproved)
        }
        val catalog = mutableMapOf<String, SourceState?>(stateId to source)
        val definition = DEFINITION.copy(
            sources = listOf(DatasetSource("o", stateId)),
            subject = "o",
            joins = emptyList(),
            columns = listOf(
                DatasetColumn("order_id", from = "o.id"),
                DatasetColumn("state_raw", from = "o.state"),
            ),
            filters = emptyList(),
            identity = "order_id",
            eventTime = null,
        )
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days, approveSources = true),
            ),
            id = "shop.orders_gov",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "orders_gov", definition), PublishDataset)
            source.onSourcing(initial.mutate())
            source.approved.assert().isFalse()
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
        }
    }

    @Test
    fun `approval switch on, changed access rule or tightened sensitivity on adopted Wow source stops serving via today`() {
        verifyGovernanceRecompileStopsServing {
            val accessCols = columns + listOf(
                SourceColumn("access", "String"),
                SourceColumn("access_region", "Nullable(String)"),
            )
            copy(
                columns = accessCols,
                describedColumns = accessCols,
                enrichment = enrichment.copy(
                    access = "policy",
                    accessAttributes = listOf(SourceAccessAttribute("region", "string")),
                    accessPolicyMode = "declarative",
                    accessPolicyDigest = "d1",
                    accessPolicyRule = """{"kind":"allow"}""",
                ),
            )
        }
        verifyGovernanceRecompileStopsServing {
            copy(
                enrichment = enrichment.copy(role = "state_flat"),
                sensitivity = listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL)),
                claimed = listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL)),
            )
        }
    }

    @Test
    fun `DatasetSensitivity showsMoreThan and SensitiveRead covers follow the protection order`() {
        val display = DatasetSensitivity(SensitivityLevel.DISPLAY)
        val displayPrefix3 = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3)
        val displayPrefix4 = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 4)
        val displaySuffix2 = DatasetSensitivity(SensitivityLevel.DISPLAY, keepSuffix = 2)
        val confidential = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
        val confidentialPrefix1 = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepPrefix = 1)
        val clear = DatasetSensitivity(null)

        clear.showsMoreThan(display).assert().isTrue()
        display.showsMoreThan(clear).assert().isFalse()
        display.showsMoreThan(confidential).assert().isTrue()
        confidential.showsMoreThan(display).assert().isFalse()
        displayPrefix4.showsMoreThan(displayPrefix3).assert().isTrue()
        displayPrefix3.showsMoreThan(displayPrefix4).assert().isFalse()
        displaySuffix2.showsMoreThan(display).assert().isTrue()
        confidentialPrefix1.showsMoreThan(display).assert().isTrue()
        displayPrefix3.showsMoreThan(displayPrefix3).assert().isFalse()

        // A redact shows nothing: at its level, less than any mask; a lower level shows more, whatever its mask.
        val displayRedacted = display.copy(redact = true)
        val confidentialRedacted = confidential.copy(redact = true)
        listOf(display, displayPrefix3).forEach { masked ->
            masked.showsMoreThan(displayRedacted).assert().isTrue()
            displayRedacted.showsMoreThan(masked).assert().isFalse()
        }
        displayRedacted.showsMoreThan(displayRedacted).assert().isFalse()
        displayRedacted.showsMoreThan(confidential).assert().isTrue()
        confidentialRedacted.showsMoreThan(displayRedacted).assert().isFalse()
        clear.showsMoreThan(displayRedacted).assert().isTrue()
        displayRedacted.showsMoreThan(clear).assert().isFalse()
        // An approval over a masked lineage says nothing of one that redacts since; the other way round it does.
        val overMask = DatasetApproval.ProtectionLowered("phone", given = displayPrefix3, lineage = display)
        val overRedact = DatasetApproval.ProtectionLowered("phone", given = displayPrefix3, lineage = displayRedacted)
        overMask.covers(overRedact).assert().isFalse()
        overRedact.covers(overMask).assert().isTrue()
        textOf(overRedact).assert().isEqualTo("The column phone keeps characters (3/0) of a value its lineage redacts.")
        textOf(overMask).assert()
            .isEqualTo("The column phone keeps more characters (3/0) than its lineage's (0/0).")

        val phoneDisplay = DatasetSensitiveValue("o.phone", SensitivityLevel.DISPLAY)
        val phoneConf = DatasetSensitiveValue("o.phone", SensitivityLevel.CONFIDENTIAL)
        val cardDisplay = DatasetSensitiveValue("o.card", SensitivityLevel.DISPLAY)
        val srConf = DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "1", values = listOf(phoneConf))
        val srDisp = DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "1", values = listOf(phoneDisplay))
        val srOtherName = DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "2", values = listOf(phoneDisplay))
        val srOtherUse = DatasetApproval.SensitiveRead(DatasetReadUse.COLUMN, "1", values = listOf(phoneDisplay))
        val srRollup = DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "1", "r1", listOf(phoneDisplay))
        val srOtherRollup = DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "1", "r2", listOf(phoneDisplay))
        val srBoth = DatasetApproval.SensitiveRead(DatasetReadUse.FILTER, "1", values = listOf(phoneConf, cardDisplay))

        srConf.covers(srDisp).assert().isTrue()
        srDisp.covers(srConf).assert().isFalse()
        srConf.covers(srOtherName).assert().isFalse()
        srConf.covers(srOtherUse).assert().isFalse()
        srRollup.covers(srOtherRollup).assert().isFalse()
        srBoth.covers(srDisp).assert().isTrue()
        srDisp.covers(srBoth).assert().isFalse()
    }

    @Test
    fun `ProtectionLowered, PolicyExempted, RollupKeysOmitted, EveryPublication covers and uncovered`() {
        val display = DatasetSensitivity(SensitivityLevel.DISPLAY)
        val displayPrefix3 = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3)
        val confidential = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
        val clear = DatasetSensitivity(null)

        val plFromConf = DatasetApproval.ProtectionLowered("phone", clear, confidential)
        val plFromDisp = DatasetApproval.ProtectionLowered("phone", clear, display)
        val plLineage3 = DatasetApproval.ProtectionLowered("phone", clear, displayPrefix3)
        val plDifferentGiven = DatasetApproval.ProtectionLowered("phone", display, confidential)
        val plOtherCol = DatasetApproval.ProtectionLowered("card", clear, confidential)
        plFromConf.covers(plFromDisp).assert().isTrue()
        plFromDisp.covers(plFromConf).assert().isFalse()
        plLineage3.covers(plFromDisp).assert().isFalse()
        plFromDisp.covers(plLineage3).assert().isTrue()
        plFromConf.covers(plDifferentGiven).assert().isFalse()
        plFromConf.covers(plOtherCol).assert().isFalse()

        val pe = DatasetApproval.PolicyExempted("m", "shop.member")
        pe.covers(DatasetApproval.PolicyExempted("m", "shop.member")).assert().isTrue()
        pe.covers(DatasetApproval.PolicyExempted("m", "crm.customer")).assert().isFalse()
        pe.covers(DatasetApproval.PolicyExempted("c", "shop.member")).assert().isFalse()

        val rkoBoth = DatasetApproval.RollupKeysOmitted("w", listOf("phone", "region"))
        val rkoOne = DatasetApproval.RollupKeysOmitted("w", listOf("phone"))
        rkoBoth.covers(rkoBoth).assert().isTrue()
        rkoBoth.covers(rkoOne).assert().isFalse()
        rkoOne.covers(rkoBoth).assert().isFalse()

        DatasetApproval.EveryPublication.covers(DatasetApproval.EveryPublication).assert().isTrue()
        DatasetApproval.EveryPublication.covers(pe).assert().isFalse()
        pe.covers(DatasetApproval.EveryPublication).assert().isFalse()

        listOf(plFromConf, pe).uncovered(listOf(plFromDisp, pe, rkoOne)).assert().containsExactly(rkoOne)
    }

    @Test
    fun `every DatasetApproval kind round-trips JSON with its kind discriminator and no text field`() {
        val samples: List<Pair<String, DatasetApproval>> = listOf(
            "sensitive-read" to DatasetApproval.SensitiveRead(
                use = DatasetReadUse.METRIC,
                name = "total",
                rollup = "w",
                values = listOf(DatasetSensitiveValue("w.phone", SensitivityLevel.DISPLAY)),
            ),
            "protection-lowered" to DatasetApproval.ProtectionLowered(
                column = "phone",
                given = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3),
                lineage = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL),
            ),
            "policy-exempted" to DatasetApproval.PolicyExempted(alias = "m", aggregate = "shop.member"),
            "rollup-keys-omitted" to DatasetApproval.RollupKeysOmitted(alias = "w", keys = listOf("region")),
            "every-publication" to DatasetApproval.EveryPublication,
        )
        samples.forEach { (expectedKind, approval) ->
            val json = WowJson.mapper.writeValueAsString(approval)
            val node = WowJson.mapper.readTree(json)
            node.get("kind").asString().assert().isEqualTo(expectedKind)
            node.has("text").assert().isFalse()
            WowJson.mapper.readValue(json, DatasetApproval::class.java).assert().isEqualTo(approval)
        }
    }

    @Test
    fun `approval switch on, tenant column change on pinned Wow source moves pin to safe current version`() {
        val stateId = DatasetFixtures.id("shop__order__state")
        val initial = baseAdopted()
        val wowSource = SourceState().apply {
            onSourcing(initial)
            onSourcing(SourceApproved)
        }
        val approvedOrders = DatasetFixtures.ORDERS.apply { onSourcing(SourceApproved) }
        val catalog = mutableMapOf<String, SourceState?>(stateId to wowSource, ORDERS_ID to approvedOrders)
        val v1Def = DEFINITION.copy(
            sources = listOf(DatasetSource("o", stateId)),
            subject = "o",
            joins = emptyList(),
            columns = listOf(DatasetColumn("order_id", from = "o.id")),
            filters = emptyList(),
            identity = "order_id",
            eventTime = null,
        )
        val v2Def = DEFINITION.copy(
            sources = listOf(DatasetSource("o", ORDERS_ID)),
            subject = "o",
            joins = emptyList(),
            columns = listOf(DatasetColumn("order_id", from = "o.amount")),
            filters = emptyList(),
            identity = null,
            eventTime = null,
        )
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days, approveSources = true),
            ),
            id = "shop.orders_pinned",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                DraftDataset("shop", "orders_pinned", v1Def),
                PublishDataset,
                PromoteDatasetChannel(DatasetDistribution.STABLE_CHANNEL, 1),
                ReviseDataset(v2Def),
                PublishDataset,
            )
            // Adopting a changed tenant column clears approved; recompile evaluates v1 with today's source and moves stable to v2.
            wowSource.onSourcing(initial.copy(tenantColumn = "alt_tenant"))
            wowSource.approved.assert().isFalse()
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetDistributionConfigured::class)
                expectState {
                    distribution.channels.assert().isEqualTo(mapOf(DatasetDistribution.STABLE_CHANNEL to 2))
                    serving()!!.version.assert().isEqualTo(2)
                }
            }
        }
    }
}
