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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.source.ApproveSensitivityChange
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SensitivityChangeApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.PHONE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.SINK
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.source.sourceModel
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * Explicit whole-column sensitivity marks on JSON columns must stay distinct from synthetic rollups
 * (`SourceSensitivity.claimed`), even when a sub-path has equal sensitivity (including `CONFIDENTIAL`, #9343).
 */
class DatasetJsonColumnSensitivityTest {
    private val writers = TrustedWriters.of(mapOf(SINK to listOf("shop")))
    private val known = KnownAggregates { _, _ -> false }
    private val declared = listOf("state.customer.phone", "state.card.number", "state.nickname")

    private fun row(
        sensitive: List<FieldSensitivity>,
        fingerprint: String,
        writtenAt: String,
    ) = SourceFixtures.stateRow(
        sensitive = sensitive,
        fingerprint = fingerprint,
        writtenAt = writtenAt,
    ).copy(declaredPaths = declared)

    private fun definition() = DatasetDefinition(
        sources = listOf(DatasetSource("m", STATE_ID)),
        subject = "m",
        columns = listOf(
            DatasetColumn("id", from = "m.id"),
            DatasetColumn("nickname", from = "m.state.nickname"),
        ),
    )

    private fun nicknameSensitivity(state: SourceState): DatasetSensitivity? =
        (DatasetBinder.bind(definition(), mapOf(STATE_ID to state)) as DatasetBinder.Result.Bound)
            .dataset.columns.first { it.name == "nickname" }.sensitivity

    @Test
    fun `adding a CONFIDENTIAL sub-path on SyncSource must not strip reviewer's CONFIDENTIAL tightening from other sub-paths`() {
        val catalog = FakeCatalog().apply {
            put(STATE_TABLE)
            rows += row(listOf(PHONE), fingerprint = "v1", writtenAt = "2026-10-19 10:00:00.000")
        }
        lateinit var beforeSync: SourceState
        lateinit var afterSync: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                SyncSource(FakeCatalog.DATABASE, STATE),
                ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL))),
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState {
                    beforeSync = this
                    reviewedColumns.assert().containsExactly("state")
                }
            }
            catalog.rows += row(
                listOf(PHONE, FieldSensitivity("state.card.number", SensitivityLevel.CONFIDENTIAL)),
                fingerprint = "v2",
                writtenAt = "2026-10-19 11:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState {
                    afterSync = this
                    reviewedColumns.assert().containsExactly("state")
                }
            }
        }

        nicknameSensitivity(beforeSync).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        nicknameSensitivity(afterSync).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    @Test
    fun `analyst source with CONFIDENTIAL JSON column adopted as Wow with a CONFIDENTIAL sub-path must keep protecting other sub-paths`() {
        val catalog = FakeCatalog().apply { put(STATE_TABLE) }
        lateinit var adopted: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                DraftSource(FakeCatalog.DATABASE, STATE),
                ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL))),
            )
            catalog.rows += row(
                listOf(PHONE, FieldSensitivity("state.card.number", SensitivityLevel.CONFIDENTIAL)),
                fingerprint = "v1",
                writtenAt = "2026-10-19 10:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState {
                    adopted = this
                    reviewedColumns.assert().containsExactly("state")
                }
            }
        }

        nicknameSensitivity(adopted).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    @Test
    fun `tightening a Wow source's whole JSON column to equal sub-path sensitivity must record, protect sub-paths, and stay idempotent`() {
        val cardNumber = FieldSensitivity("state.card.number", SensitivityLevel.CONFIDENTIAL)
        val flatId = FieldSensitivity("id", SensitivityLevel.DISPLAY)
        val eventMark = FieldSensitivity("state", SensitivityLevel.DISPLAY, event = "OrderPlaced", revision = 1)
        val tighterEventMark = eventMark.copy(level = SensitivityLevel.CONFIDENTIAL)
        val catalog = FakeCatalog().apply {
            put(STATE_TABLE)
            rows += row(
                listOf(flatId, eventMark),
                fingerprint = "v1",
                writtenAt = "2026-10-19 10:00:00.000",
            )
        }
        lateinit var beforeReview: SourceState
        lateinit var afterReview: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            // Reviewing a sub-path as non-sensitive (level = null) before a sensitive sub-path arrives.
            whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("state.nickname")))) {
                expectEventTypes(SourceSensitivityReviewed::class)
            }
            whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("state.nickname")))) { expectUnchanged() }
            catalog.rows += row(
                listOf(cardNumber, flatId, eventMark),
                fingerprint = "v2",
                writtenAt = "2026-10-19 11:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState {
                    beforeReview = this
                    reviewedColumns.assert().isEmpty()
                }
            }
            // Re-reviewing non-rollup marks (sub-path, flat column, event-scoped mark) is a no-op.
            whenCommand(ReviewSourceSensitivity(listOf(cardNumber))) { expectUnchanged() }
            whenCommand(ReviewSourceSensitivity(listOf(flatId))) { expectUnchanged() }
            whenCommand(ReviewSourceSensitivity(listOf(eventMark))) { expectUnchanged() }
            // Tightening an event-scoped mark on `state` must NOT record `state` as an explicit whole-column review.
            whenCommand(ReviewSourceSensitivity(listOf(tighterEventMark))) {
                expectEventTypes(SourceSensitivityReviewed::class)
                expectState { reviewedColumns.assert().isEmpty() }
            }
            // Tightening the whole JSON column to CONFIDENTIAL over a synthetic CONFIDENTIAL rollup must be recorded.
            whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL)))) {
                expectEventTypes(SourceSensitivityReviewed::class)
                expectState {
                    afterReview = this
                    reviewedColumns.assert().containsExactly("state")
                }
            }
            // Repeating the same explicit whole-column review is idempotent.
            whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL)))) {
                expectUnchanged()
            }
        }

        // Before explicit review, the event-scoped mark on `state` still applies at DISPLAY while synthetic rollup is skipped.
        nicknameSensitivity(beforeReview).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
        nicknameSensitivity(afterReview).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    @Test
    fun `tightening a Wow source's whole JSON column to DISPLAY over a DISPLAY sub-path must protect other sub-paths`() {
        val catalog = FakeCatalog().apply {
            put(STATE_TABLE)
            rows += row(listOf(PHONE), fingerprint = "v1", writtenAt = "2026-10-19 10:00:00.000")
        }
        lateinit var beforeReview: SourceState
        lateinit var afterReview: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState { beforeReview = this }
            }
            whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.DISPLAY)))) {
                expectEventTypes(SourceSensitivityReviewed::class)
                expectState {
                    afterReview = this
                    reviewedColumns.assert().containsExactly("state")
                }
            }
        }

        nicknameSensitivity(beforeReview).assert().isNull()
        nicknameSensitivity(afterReview).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
    }

    @Test
    fun `analyst clearing a JSON column review to non-sensitive before Wow adoption must leave synthetic rollup scoped to whole column`() {
        val catalog = FakeCatalog().apply { put(STATE_TABLE) }
        lateinit var adopted: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                DraftSource(FakeCatalog.DATABASE, STATE),
                ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL))),
                ReviewSourceSensitivity(listOf(FieldSensitivity("state", level = null))),
            )
            catalog.rows += row(listOf(PHONE), fingerprint = "v1", writtenAt = "2026-10-19 10:00:00.000")
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState {
                    adopted = this
                    reviewedColumns.assert().isEmpty()
                }
            }
        }

        nicknameSensitivity(adopted).assert().isNull()
    }

    @Test
    fun `approving a pending whole-column lowering reverts it to its synthetic rollup while keeping protection until approved`() {
        val cardNumber = FieldSensitivity("state.card.number", SensitivityLevel.CONFIDENTIAL)
        val catalog = FakeCatalog().apply {
            put(STATE_TABLE)
            rows += row(listOf(PHONE, cardNumber), fingerprint = "v1", writtenAt = "2026-10-19 10:00:00.000")
        }
        lateinit var pendingState: SourceState
        lateinit var afterSubPathApproved: SourceState
        lateinit var afterColumnApproved: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                SyncSource(FakeCatalog.DATABASE, STATE),
                ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL))),
            )
            catalog.rows += row(listOf(PHONE), fingerprint = "v2", writtenAt = "2026-10-19 11:00:00.000")
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState {
                    pendingState = this
                    pending.assert().containsExactlyInAnyOrder(cardNumber.path, "state")
                    reviewedColumns.assert().containsExactly("state")
                }
            }
            whenCommand(ApproveSensitivityChange(listOf(cardNumber.path)), expectedVersion = 3) {
                expectEventTypes(SensitivityChangeApproved::class)
                expectState {
                    afterSubPathApproved = this
                    pending.assert().containsExactly("state")
                    reviewedColumns.assert().containsExactly("state")
                }
            }
            whenCommand(ApproveSensitivityChange(listOf("state")), expectedVersion = 4) {
                expectEventTypes(SensitivityChangeApproved::class)
                expectState {
                    afterColumnApproved = this
                    pending.assert().isEmpty()
                    reviewedColumns.assert().isEmpty()
                }
            }
        }

        nicknameSensitivity(pendingState).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        nicknameSensitivity(afterSubPathApproved).assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        nicknameSensitivity(afterColumnApproved).assert().isNull()
    }

    @Test
    fun `recompiling a published dataset after adding a CONFIDENTIAL sub-path must not silently publish an unmasked version`() {
        val catalog = FakeCatalog().apply {
            put(STATE_TABLE)
            rows += row(listOf(PHONE), fingerprint = "v1", writtenAt = "2026-10-19 10:00:00.000")
        }
        lateinit var beforeSync: SourceState
        lateinit var afterSync: SourceState
        aggregateSpec(
            sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(
                SyncSource(FakeCatalog.DATABASE, STATE),
                ReviewSourceSensitivity(listOf(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL))),
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectState { beforeSync = this } }
            catalog.rows += row(
                listOf(PHONE, FieldSensitivity("state.card.number", SensitivityLevel.CONFIDENTIAL)),
                fingerprint = "v2",
                writtenAt = "2026-10-19 11:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectState { afterSync = this } }
        }

        val sources = mutableMapOf<String, SourceState?>(STATE_ID to beforeSync)
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { sources[it] },
                knownAggregates = known,
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.nicknames",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "nicknames", definition()), PublishDataset)
            sources[STATE_ID] = afterSync
            whenCommand(RecompileDataset) {
                expectUnchanged()
                expectState {
                    serving()!!.fields.first { it.name == "nickname" }.sensitivity.assert()
                        .isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
                }
            }
        }
    }
}
