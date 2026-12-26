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

package me.ahoo.wow.analytics.catalog.domain.source

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.source.ApproveSensitivityChange
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SensitivityChangeApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetBinder
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPolicy
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetSources
import me.ahoo.wow.analytics.catalog.domain.dataset.MemoryDatasetWarehouse
import me.ahoo.wow.analytics.catalog.domain.dataset.datasetModel
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * Verifies column-list trust matching, unlisted-column dataset refusal, tightening from live refused trusted rows,
 * and approving tightened marks once a refused row ages out.
 */
class SourceCatalogColumnTrustSpec {
    private val catalog = FakeCatalog()
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))

    private fun sourceSpec(block: AggregateSpec<SourceState>.() -> Unit) = aggregateSpec(
        sourceModel(
            warehouseCatalog = catalog,
            trustedWriters = writers,
            knownAggregates = KnownAggregates { _, _ -> false },
        ),
        id = STATE_ID,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `removing a state property and adding a sensitive property or mark should adopt the newer row and restrict datasets to listed columns`() {
        val baseCols = STATE_TABLE.columns
        val r1Cols = baseCols + listOf(
            SourceColumn("note", "Nullable(String)"),
            SourceColumn("phone", "String"),
        )
        // Table after release 2: keeps `note`, adds `card`.
        val r2TableCols = r1Cols + SourceColumn("card", "String")
        val r2RowCols = baseCols + listOf(
            SourceColumn("phone", "String"),
            SourceColumn("card", "String"),
        )
        catalog.put(STATE_TABLE.copy(columns = r1Cols))
        catalog.rows += stateRow(
            fingerprint = "fp-r1",
            writtenAt = T00,
            sensitive = emptyList(),
        ).copy(columns = r1Cols)

        var stateAfterR1: SourceState? = null
        var stateAfterR2: SourceState? = null
        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    describedColumns.assert().isEqualTo(r1Cols)
                    stateAfterR1 = this
                }
            }

            // Release 2 removes `note`, marks `phone` and adds sensitive `card`.
            catalog.put(STATE_TABLE.copy(columns = r2TableCols))
            catalog.rows += stateRow(
                fingerprint = "fp-r2",
                writtenAt = T05,
                sensitive = listOf(
                    FieldSensitivity("phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
                    FieldSensitivity("card", SensitivityLevel.CONFIDENTIAL),
                ),
            ).copy(columns = r2RowCols)

            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r2")
                    describedColumns.assert().isEqualTo(r2RowCols)
                    sensitivityOf("phone")?.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
                    sensitivityOf("card")?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                    refusals.assert().isEmpty()
                    stateAfterR2 = this
                }
            }
        }

        // Reading `note` (retained on the table, omitted by R2) is refused with absent = false so serving stops.
        assertUnlistedColumnStopsServing(stateAfterR1, stateAfterR2, "note")

        // Reading `card` (listed by R2) binds with CONFIDENTIAL protection.
        val cardDataset = DatasetDefinition(
            sources = listOf(DatasetSource("o", STATE_ID)),
            subject = "o",
            columns = listOf(DatasetColumn("card", from = "o.card")),
        )
        val bound = DatasetBinder.bind(cardDataset, mapOf(STATE_ID to stateAfterR2)) as DatasetBinder.Result.Bound
        bound.dataset.columns.single().sensitivity?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
    }

    private fun assertUnlistedColumnStopsServing(before: SourceState?, after: SourceState?, column: String) {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", STATE_ID)),
            subject = "o",
            columns = listOf(DatasetColumn(column, from = "o.$column")),
        )
        val sources = mutableMapOf<String, SourceState?>(STATE_ID to before)
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { sources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.order_$column",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "order_$column", definition), PublishDataset)
            sources[STATE_ID] = after
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    problems.single().assert().contains("$column is not listed by the adopted wow_catalog row")
                }
            }
        }
    }

    @Test
    fun `rolling back a release or adding an operator column should still adopt the running sink row and refuse unlisted columns`() {
        val baseCols = STATE_TABLE.columns
        val r1Cols = baseCols + SourceColumn("phone", "String")
        val r2Cols = r1Cols + SourceColumn("beta", "String")
        val tableWithOperatorCol = r2Cols + SourceColumn("operator_tag", "String")

        catalog.put(STATE_TABLE.copy(columns = r2Cols))
        catalog.rows += stateRow(
            fingerprint = "fp-r2",
            writtenAt = T00,
            sensitive = listOf(FieldSensitivity("beta", SensitivityLevel.CONFIDENTIAL)),
        ).copy(columns = r2Cols)

        var rolledBackState: SourceState? = null
        sourceSpec {
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            // Roll back to R1 (same access rule) and operator adds an extra column on the warehouse table.
            catalog.put(STATE_TABLE.copy(columns = tableWithOperatorCol))
            catalog.rows += stateRow(
                fingerprint = "fp-r1",
                writtenAt = T05,
                sensitive = emptyList(),
            ).copy(columns = r1Cols)

            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r1")
                    describedColumns.assert().isEqualTo(r1Cols)
                    // Monotonic sensitivity keeps `beta` protected pending review.
                    sensitivityOf("beta")?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                    pending.assert().contains("beta")
                    rolledBackState = this
                }
            }
        }

        val state = checkNotNull(rolledBackState)
        val okDef = DatasetDefinition(
            sources = listOf(DatasetSource("o", STATE_ID)),
            subject = "o",
            columns = listOf(DatasetColumn("phone", from = "o.phone")),
        )
        DatasetBinder.bind(okDef, mapOf(STATE_ID to state)).assert()
            .isInstanceOf(DatasetBinder.Result.Bound::class.java)

        listOf("beta", "operator_tag").forEach { unlisted ->
            val badDef = DatasetDefinition(
                sources = listOf(DatasetSource("o", STATE_ID)),
                subject = "o",
                columns = listOf(DatasetColumn("v", from = "o.$unlisted")),
            )
            val invalid = DatasetBinder.bind(badDef, mapOf(STATE_ID to state)) as DatasetBinder.Result.Invalid
            invalid.absent.assert().describedAs(unlisted).isFalse()
            invalid.problems.single().assert().contains("$unlisted is not listed by the adopted wow_catalog row")
        }
    }

    private fun singleColumnDef(column: String) = DatasetDefinition(
        sources = listOf(DatasetSource("o", STATE_ID)),
        subject = "o",
        columns = listOf(DatasetColumn(column, from = "o.$column")),
    )

    @Test
    fun `a live refused trusted row tightens marks as pending, blocks serving, and allows approval once aged out`() {
        val r1Cols = STATE_TABLE.columns + SourceColumn("phone", "String")
        val r1Row = stateRow(fingerprint = "fp-r1", writtenAt = T00, sensitive = emptyList(), access = "default")
            .copy(columns = r1Cols)
        val refusedRow = stateRow(
            fingerprint = "fp-r2-refused",
            writtenAt = T05,
            sensitive = listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL)),
            access = "policy",
        ).copy(
            columns = r1Cols + SourceColumn("not_on_table_yet", "String"),
            accessAttributes = listOf(SourceAccessAttribute("dept", "string")),
            accessPolicyMode = "declarative",
            accessPolicyDigest = "digest-r2",
            accessPolicyRule = """{"op":"eq"}""",
        )
        catalog.put(STATE_TABLE.copy(columns = r1Cols))
        catalog.rows += r1Row

        var stateWithRefused: SourceState? = null
        sourceSpec {
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += refusedRow
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r1")
                    sensitivityOf("phone")?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                    pending.assert().contains("phone")
                    refusals.single().assert().contains("fp-r2-refuse", "other columns")
                    governedUntrusted().assert().isTrue()
                    stateWithRefused = this
                }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1Row.copy(writtenAt = T60)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    refusals.assert().isEmpty()
                    governedUntrusted().assert().isFalse()
                    pending.assert().contains("phone")
                }
            }
            whenCommand(ApproveSensitivityChange(listOf("phone")), expectedVersion = 3) {
                expectEventTypes(SensitivityChangeApproved::class)
                expectState {
                    sensitivityOf("phone").assert().isNull()
                    pending.assert().isEmpty()
                }
            }
        }
        val invalid = DatasetBinder.bind(
            singleColumnDef("phone"),
            mapOf(STATE_ID to stateWithRefused),
        ) as DatasetBinder.Result.Invalid
        invalid.absent.assert().isFalse()
    }

    @Test
    fun `losing enrichment with a newer refused trusted row should still tighten marks, refuse unlisted columns, and block differing access rules`() {
        val r1Cols = STATE_TABLE.columns + SourceColumn("phone", "String")
        val tableWithNewCol = r1Cols + SourceColumn("card", "String")
        catalog.put(STATE_TABLE.copy(columns = r1Cols))
        catalog.rows += stateRow(
            fingerprint = "fp-r1",
            writtenAt = T00,
            sensitive = emptyList(),
            access = "policy",
        ).copy(
            columns = r1Cols,
            accessAttributes = listOf(SourceAccessAttribute("dept", "string")),
            accessPolicyMode = "declarative",
            accessPolicyDigest = "digest-r1",
            accessPolicyRule = """{"rule":"r1"}""",
        )

        var lostState: SourceState? = null
        sourceSpec {
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            catalog.rows.clear()
            catalog.put(STATE_TABLE.copy(columns = tableWithNewCol))
            catalog.rows += stateRow(
                fingerprint = "fp-r2-bad",
                writtenAt = T05,
                sensitive = listOf(FieldSensitivity("card", SensitivityLevel.CONFIDENTIAL)),
                access = "policy",
            ).copy(
                columns = emptyList(),
                accessAttributes = listOf(SourceAccessAttribute("dept", "string")),
                accessPolicyMode = "declarative",
                accessPolicyDigest = "digest-r2",
                accessPolicyRule = """{"rule":"r2"}""",
            )

            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(
                    SourceTableChanged::class,
                    WowEnrichmentLost::class,
                    WowEnrichmentRefused::class,
                )
                expectState {
                    enrichmentLost.assert().isTrue()
                    describedColumns.assert().isEqualTo(r1Cols)
                    sensitivityOf("card")?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                    governedUntrusted().assert().isTrue()
                    lostState = this
                }
            }
        }

        val badDef = DatasetDefinition(
            sources = listOf(DatasetSource("o", STATE_ID)),
            subject = "o",
            columns = listOf(DatasetColumn("card", from = "o.card")),
        )
        val invalid = DatasetBinder.bind(badDef, mapOf(STATE_ID to lostState)) as DatasetBinder.Result.Invalid
        invalid.absent.assert().isFalse()
    }

    private fun adoptedState(
        columns: List<SourceColumn>,
        describedColumns: List<SourceColumn>,
        access: String = "default",
        accessAttributes: List<SourceAccessAttribute> = emptyList(),
    ): SourceState = SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = STATE,
                tableUuid = STATE_TABLE.uuid,
                tableEngine = STATE_TABLE.tableEngine,
                columns = columns,
                enrichment = WowEnrichment(
                    "shop-service",
                    "shop",
                    "order",
                    "state",
                    "OWNER",
                    "fp-$access",
                    SourceFixtures.SINK,
                    T00,
                    access = access,
                    accessAttributes = accessAttributes,
                ),
                tenantColumn = "tenant_id",
                describedColumns = describedColumns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    @Test
    fun `unlisted scope and access columns on a Wow source should be refused by DatasetBinder naming the unlisted columns`() {
        val allCols = STATE_TABLE.columns + listOf(
            SourceColumn("access", "String"),
            SourceColumn("access_dept", "Nullable(String)"),
            SourceColumn("phone", "String"),
        )
        val def = DatasetDefinition(
            sources = listOf(DatasetSource("o", STATE_ID)),
            subject = "o",
            columns = listOf(DatasetColumn("phone", from = "o.phone")),
        )
        val missingScope = adoptedState(allCols, listOf(SourceColumn("phone", "String")))
        val scopeInvalid = DatasetBinder.bind(def, mapOf(STATE_ID to missingScope)) as DatasetBinder.Result.Invalid
        scopeInvalid.absent.assert().isFalse()
        scopeInvalid.problems.single().assert().contains("scope column tenant_id is not listed")

        val missingAccess = adoptedState(
            allCols,
            allCols.filter { it.name != "access_dept" },
            access = "policy",
            accessAttributes = listOf(SourceAccessAttribute("dept", "string")),
        )
        val accessInvalid = DatasetBinder.bind(def, mapOf(STATE_ID to missingAccess)) as DatasetBinder.Result.Invalid
        accessInvalid.absent.assert().isFalse()
        accessInvalid.problems.single().assert().contains("requires columns access_dept, which are not listed")
    }

    private companion object {
        const val T00 = "2026-10-19 10:00:00.000"
        const val T05 = "2026-10-19 10:05:00.000"
        const val T60 = "2026-10-19 11:00:00.000"
    }
}
