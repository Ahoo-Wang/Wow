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
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * Verifies `wow_catalog.path_types` adoption on [Source], rolling-upgrade preservation when an older Sink pod writes
 * an empty `path_types` for an identical schema, clearing on `WowEnrichmentLost`, and replacement when schema changes.
 */
class SourcePathTypesSpec {
    private val catalog = FakeCatalog()
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))
    private val declared = listOf("state.items", "state.items.amount")
    private val pathTypes = listOf(
        SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
        SourcePathType("state.items.amount", SourcePathType.SCALAR, "number", "decimal", arrayDepth = 1),
    )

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
    fun `adopts pathTypes, preserves them on older pod empty write for same schema, and clears on change or lost`() {
        catalog.put(STATE_TABLE)
        catalog.rows += stateRow(fingerprint = "fp-new", writtenAt = "2026-01-01 00:01:00")
            .copy(declaredPaths = declared, pathTypes = pathTypes)

        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState { pathTypes.assert().isEqualTo(this@SourcePathTypesSpec.pathTypes) }
            }

            // Rolling upgrade: an older pod writes a newer timestamp with empty pathTypes for identical schema -> preserved!
            catalog.rows.clear()
            catalog.rows += stateRow(fingerprint = "fp-old", writtenAt = "2026-01-01 00:02:00")
                .copy(declaredPaths = declared, pathTypes = emptyList())
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState { pathTypes.assert().isEqualTo(this@SourcePathTypesSpec.pathTypes) }
            }

            // Schema genuinely changed (different declaredPaths) with empty pathTypes -> clears pathTypes.
            catalog.rows.clear()
            catalog.rows += stateRow(fingerprint = "fp-v2", writtenAt = "2026-01-01 00:03:00")
                .copy(declaredPaths = emptyList(), pathTypes = emptyList())
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState { pathTypes.assert().isEmpty() }
            }

            // Enrichment lost -> clears pathTypes.
            catalog.rows.clear()
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentLost::class)
                expectState { pathTypes.assert().isEmpty() }
            }
        }
    }

    @Test
    fun `preserves peer trusted row pathTypes when mixed pods are live during initial sync`() {
        catalog.put(STATE_TABLE)
        catalog.rows += stateRow(fingerprint = "fp-new", writtenAt = "2026-01-01 00:01:00")
            .copy(declaredPaths = declared, pathTypes = pathTypes)
        catalog.rows += stateRow(fingerprint = "fp-old", writtenAt = "2026-01-01 00:02:00")
            .copy(declaredPaths = declared, pathTypes = emptyList())

        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState { pathTypes.assert().isEqualTo(this@SourcePathTypesSpec.pathTypes) }
            }
        }
    }

    @Test
    fun `malformed path_types row from trusted writer becomes RefusedRow tightening sensitivity while untrusted malformed row does not block policy claims`() {
        catalog.put(STATE_TABLE)
        val valid = stateRow(fingerprint = "fp-valid", writtenAt = "2026-01-01 00:01:00")
            .copy(declaredPaths = declared, pathTypes = pathTypes, access = "default")
        val malformedTrusted = stateRow(
            fingerprint = "fp-bad-trusted",
            writtenAt = "2026-01-01 00:02:00",
            sensitive = listOf(FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL)),
        ).copy(
            parseProblems = listOf(
                "Invalid wow_catalog column [path_types] for [analytics.shop__order__state] written by [wow_sink]: is not valid JSON.",
            ),
        )
        val malformedUntrustedPolicy = stateRow(
            writer = "rogue",
            fingerprint = "fp-rogue",
            writtenAt = "2026-01-01 00:03:00",
            access = "policy",
        ).copy(
            parseProblems = listOf(
                "Invalid wow_catalog column [path_types] for [analytics.shop__order__state] written by [rogue]: is not valid JSON.",
            ),
        )
        catalog.rows += listOf(valid, malformedTrusted, malformedUntrustedPolicy)

        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
                expectState {
                    // Valid trusted row adopted with its pathTypes, malformed trusted row recorded as refusal and
                    // tightens sensitivity, and untrusted policy claim still governs the source.
                    pathTypes.assert().isEqualTo(this@SourcePathTypesSpec.pathTypes)
                    refusals.single().assert().contains("fp-bad-trust", "path_types", "wow_sink")
                    sensitivityOf("state.phone")?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                    governedBy.single().assert().contains("rogue", "access policy")
                }
            }
        }
    }

    @Test
    fun `malformed trusted row CONFIDENTIAL tightening holds even when an older live DISPLAY row is also present`() {
        catalog.put(STATE_TABLE)
        val displayPhone = FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4)
        val confidentialPhone = FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL)
        val oldLive = stateRow(
            fingerprint = "fp-old",
            writtenAt = "2026-01-01 00:01:00",
            sensitive = listOf(displayPhone),
        )
        val newValid = stateRow(
            fingerprint = "fp-new",
            writtenAt = "2026-01-01 00:05:00",
            sensitive = listOf(displayPhone),
        )
        val malformedTrusted = stateRow(
            fingerprint = "fp-bad",
            writtenAt = "2026-01-01 00:06:00",
            sensitive = listOf(confidentialPhone),
        ).copy(
            parseProblems = listOf(
                "Invalid wow_catalog column [sensitive] for [analytics.shop__order__state] written by [wow_sink]: entry [0] field 'mask' is not valid JSON.",
            ),
        )
        catalog.rows += oldLive

        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState { sensitivityOf("state.phone").assert().isEqualTo(displayPhone) }
            }

            // Rolling upgrade: fp-old stays live beside new valid fp-new and malformed fp-bad (CONFIDENTIAL).
            catalog.rows += listOf(newValid, malformedTrusted)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-new")
                    sensitivityOf("state.phone").assert().isEqualTo(confidentialPhone)
                }
            }
        }
    }

    @Test
    fun `multiple refused trusted rows merge sensitivity commutatively to the strictest level and mask regardless of row order`() {
        val displayPhone = FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4)
        val refusedConfidential = stateRow(
            table = STATE_TABLE.copy(
                columns = STATE_TABLE.columns + me.ahoo.wow.analytics.catalog.api.source.SourceColumn("missing", "String"),
            ),
            fingerprint = "fp-refused-conf",
            writtenAt = "2026-01-01 00:05:00",
            sensitive = listOf(
                FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL, keepPrefix = 3, keepSuffix = 4),
            ),
        )
        val refusedMalformedDisplay = stateRow(
            fingerprint = "fp-refused-bad-mask",
            writtenAt = "2026-01-01 00:06:00",
            sensitive = listOf(FieldSensitivity("state.phone", SensitivityLevel.DISPLAY)),
        ).copy(
            parseProblems = listOf(
                "Invalid wow_catalog column [sensitive] for [analytics.shop__order__state] written by [wow_sink]: entry [0] field 'mask' is not valid JSON.",
            ),
        )

        listOf(
            listOf(refusedConfidential, refusedMalformedDisplay),
            listOf(refusedMalformedDisplay, refusedConfidential),
        ).forEach { refusedOrder ->
            catalog.rows.clear()
            catalog.put(STATE_TABLE)
            catalog.rows += stateRow(
                fingerprint = "fp-v1",
                writtenAt = "2026-01-01 00:01:00",
                sensitive = listOf(displayPhone),
            )
            sourceSpec {
                whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                    expectEventTypes(WowEnrichmentAdopted::class)
                    expectState { sensitivityOf("state.phone").assert().isEqualTo(displayPhone) }
                }
                catalog.rows.clear()
                catalog.rows += refusedOrder
                whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                    expectEventTypes(WowEnrichmentLost::class, WowEnrichmentRefused::class)
                    expectState {
                        sensitivityOf("state.phone").assert()
                            .isEqualTo(FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL))
                    }
                }
            }
        }
    }

    @Test
    fun `SourceSensitivity merges duplicate claims commutatively across null levels and custom strategies`() {
        val open = FieldSensitivity("state.note")
        val display = FieldSensitivity("state.note", SensitivityLevel.DISPLAY, keepPrefix = 2, keepSuffix = 2)
        val stratA = FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL, strategy = "mask.a")
        val stratB = FieldSensitivity("state.card", SensitivityLevel.DISPLAY, strategy = "mask.b")
        val noStrat = FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL, keepPrefix = 4, keepSuffix = 4)

        val forward = SourceSensitivity.claimed(listOf(open, display, stratB, stratA, noStrat), STATE_TABLE.columns)
        val reverse = SourceSensitivity.claimed(listOf(display, open, noStrat, stratA, stratB), STATE_TABLE.columns)
        forward.associateBy { it.path }.assert().isEqualTo(reverse.associateBy { it.path })
        forward.first { it.path == "state.note" }.assert().isEqualTo(display)
        forward.first { it.path == "state.card" }.assert()
            .isEqualTo(FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL, strategy = "mask.a"))

        // Merging a strategy with a plain mask is also commutative.
        val stratFirst = SourceSensitivity.claimed(listOf(stratA, noStrat), STATE_TABLE.columns)
        val plainFirst = SourceSensitivity.claimed(listOf(noStrat, stratA), STATE_TABLE.columns)
        stratFirst.first { it.path == "state.card" }.assert().isEqualTo(plainFirst.first { it.path == "state.card" })

        // Lowering level with a narrower mask keeps the stricter level AND narrows the mask, and null claim keeps held.
        val held = FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL, keepPrefix = 3, keepSuffix = 4)
        val (narrowed, _) = SourceSensitivity.adopt(
            current = listOf(held),
            previous = listOf(held),
            claimed = listOf(FieldSensitivity("state.phone", SensitivityLevel.DISPLAY)),
            pending = emptyList(),
        )
        narrowed.single().assert().isEqualTo(FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL))
        val (keptOnNull, _) = SourceSensitivity.adopt(
            current = listOf(held),
            previous = listOf(held),
            claimed = listOf(FieldSensitivity("state.phone")),
            pending = emptyList(),
        )
        keptOnNull.single().assert().isEqualTo(held)
    }
}
