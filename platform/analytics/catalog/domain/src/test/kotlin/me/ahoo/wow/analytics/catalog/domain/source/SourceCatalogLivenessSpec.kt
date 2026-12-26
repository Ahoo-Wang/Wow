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
import me.ahoo.wow.analytics.catalog.api.source.ApproveSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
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
 * Verifies liveness-window conflict holding during canaries/rolls, completed rollbacks with changed access rules,
 * no-op periodic refreshes, recency derivation from live rows, and superseded-fingerprint pruning.
 */
class SourceCatalogLivenessSpec {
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

    private fun governedColumns(): List<SourceColumn> = STATE_TABLE.columns + listOf(
        SourceColumn("access", "String"),
        SourceColumn("access_dept", "Nullable(String)"),
        SourceColumn("phone", "String"),
    )

    private fun policyRow(
        fingerprint: String,
        writtenAt: String,
        rule: String,
        columns: List<SourceColumn>,
        sensitive: List<FieldSensitivity> = emptyList(),
    ) = stateRow(
        fingerprint = fingerprint,
        writtenAt = writtenAt,
        sensitive = sensitive,
        access = "policy",
    ).copy(
        columns = columns,
        accessAttributes = listOf(SourceAccessAttribute("dept", "string")),
        accessPolicyMode = "declarative",
        accessPolicyDigest = "digest-$fingerprint",
        accessPolicyRule = rule,
    )

    @Test
    fun `canary with differing access rules stays blocked across refreshes without flapping until the older release ages out`() {
        val cols = governedColumns()
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1 = { at: String -> policyRow("fp-r1", at, """{"rule":"r1-looser"}""", cols) }
        val r2 = { at: String ->
            policyRow(
                "fp-r2",
                at,
                """{"rule":"r2-stricter"}""",
                cols,
                listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL)),
            )
        }

        sourceSpec {
            catalog.rows += r1(T00)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            // Release 2 starts at 10:05 while R1 is still live -> adopts R2 with conflict active immediately (409).
            catalog.rows += r2(T05)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r2")
                    enrichment?.accessPolicyRule.assert().isEqualTo("""{"rule":"r2-stricter"}""")
                    supersededFingerprints.assert().contains("fp-r1")
                    governedUntrusted().assert().isTrue()
                    governedBy.single().assert().contains("fp-r1", "different access policy")
                }
            }

            // Canary continues: R1 refreshes at 10:15, then R2 refreshes at 10:20 -> stays blocked with zero flapping.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T15)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }

            catalog.rows.removeAll { it.fingerprint == "fp-r2" }
            catalog.rows += r2(T20)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }

            whenCommand(ApproveSource, expectedVersion = 2) {
                expectEvents(SourceApproved)
                expectState { governedUntrusted().assert().isTrue() }
            }

            // R1 stops after 10:15; R2 refreshes at 11:05 (50m > 45m) -> conflict clears without re-adopting.
            catalog.rows.removeAll { it.fingerprint == "fp-r2" }
            catalog.rows += r2(T65)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r2")
                    governedUntrusted().assert().isFalse()
                }
            }

            // Subsequent identical-content refresh is a pure no-op (zero events / zero recompilation).
            catalog.rows.removeAll { it.fingerprint == "fp-r2" }
            catalog.rows += r2(T80)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        }
    }

    @Test
    fun `same-rule roll holds adopted describedColumns when superseded release refreshes while adopted release is live`() {
        val r1Cols = STATE_TABLE.columns + SourceColumn("old_col", "String")
        val r2Cols = STATE_TABLE.columns + SourceColumn("new_col", "String")
        val tableCols = STATE_TABLE.columns + listOf(
            SourceColumn("old_col", "String"),
            SourceColumn("new_col", "String"),
        )
        catalog.put(STATE_TABLE.copy(columns = tableCols))

        sourceSpec {
            catalog.rows += stateRow(fingerprint = "fp-r1", writtenAt = T00, sensitive = emptyList())
                .copy(columns = r1Cols)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            catalog.rows += stateRow(fingerprint = "fp-r2", writtenAt = T05, sensitive = emptyList())
                .copy(columns = r2Cols)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r2")
                    describedColumns.assert().isEqualTo(r2Cols)
                }
            }

            // Superseded R1 refreshes at 10:15 while R2 (10:05) is still live: R2 stays adopted, no 200<->409 flapping.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += stateRow(fingerprint = "fp-r1", writtenAt = T15, sensitive = emptyList())
                .copy(columns = r1Cols)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        }
    }

    @Test
    fun `a completed rollback that changes the access rule adopts the rolled-back release once the newer release ages out`() {
        val cols = governedColumns()
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1 = { at: String -> policyRow("fp-r1", at, """{"rule":"r1"}""", cols) }
        val r2 = { at: String ->
            policyRow(
                "fp-r2",
                at,
                """{"rule":"r2"}""",
                cols,
                listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL)),
            )
        }

        sourceSpec {
            catalog.rows += r1(T00)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += r2(T05)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            // Roll back to R1: R2 stops at 10:05; R1 refreshes at 10:15 (R2 still live -> stays held with conflict).
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T15)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }

            // R1 refreshes at 10:55 (50m > 45m after R2's last write): only R1 is live -> adopts R1 cleanly.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T55)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r1")
                    enrichment?.accessPolicyRule.assert().isEqualTo("""{"rule":"r1"}""")
                    supersededFingerprints.assert().containsExactly("fp-r2")
                    governedUntrusted().assert().isFalse()
                }
            }
        }
    }

    @Test
    fun `initial sync after older release wrote last blocks until one release remains live`() {
        val cols = governedColumns()
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1 = { at: String ->
            stateRow(fingerprint = "fp-r1", writtenAt = at, sensitive = emptyList(), access = "default")
                .copy(columns = cols)
        }
        val r2 = { at: String ->
            policyRow(
                "fp-r2",
                at,
                """{"rule":"r2-stricter"}""",
                cols,
                listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL)),
            )
        }

        // First sync occurs after R2 wrote at 10:05 and R1 refreshed at 10:10: blocked until R1 ages out.
        sourceSpec {
            catalog.rows += r2(T05)
            catalog.rows += r1(T10)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
                expectState {
                    governedUntrusted().assert().isTrue()
                    sensitivityOf("phone")?.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                }
            }
            catalog.rows.removeAll { it.fingerprint == "fp-r2" }
            catalog.rows += r2(T60)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r2")
                    governedUntrusted().assert().isFalse()
                }
            }
        }
    }

    @Test
    fun `live untrusted policy claim stays active across adopted refreshes without flapping until aged out`() {
        val cols = governedColumns()
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1 = { at: String ->
            stateRow(fingerprint = "fp-r1", writtenAt = at, sensitive = emptyList(), access = "default")
                .copy(columns = cols)
        }

        sourceSpec {
            catalog.rows += r1(T00)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += stateRow(writer = "moved", fingerprint = "fp-old", writtenAt = T05, access = "policy")
                .copy(columns = cols)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState { governedUntrusted().assert().isTrue() }
            }
            // R1 refreshes at 10:15 (10m after moved's 10:05) -> claim stays active, no 409->200 flapping.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T15)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
            // Moved refreshes at 10:20, R1 refreshes at 10:30 -> stays blocked.
            catalog.rows.removeAll { it.writer == "moved" }
            catalog.rows += stateRow(writer = "moved", fingerprint = "fp-old", writtenAt = T20, access = "policy")
                .copy(columns = cols)
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T30)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
            // Moved stops after 10:20; R1 refreshes at 11:10 (50m > 45m) -> clears cleanly without re-adopting.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T70)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState { governedUntrusted().assert().isFalse() }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        }
    }

    @Test
    fun `live refused trusted rows stay conflicting across alternating refreshes until aged out`() {
        val cols = governedColumns()
        val missingCols = cols + SourceColumn("pending_col", "String")
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1 = { at: String -> policyRow("fp-r1", at, """{"rule":"r1"}""", cols) }
        val refusedA = { at: String -> policyRow("fp-ref-a", at, """{"rule":"a"}""", missingCols) }
        val refusedB = { at: String -> policyRow("fp-ref-b", at, """{"rule":"b"}""", missingCols) }

        sourceSpec {
            catalog.rows += r1(T00)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            // Two live refused trusted rows appear at 10:05.
            catalog.rows += refusedA(T05)
            catalog.rows += refusedB(T05)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    governedUntrusted().assert().isTrue()
                    governedBy.assert().hasSize(2)
                }
            }
            // Adopted R1 refreshes at 10:15 -> both live refused rows MUST stay conflicting (no flapping).
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T15)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }

            // Refused B stops after 10:05; refused A refreshes at 10:20, R1 refreshes at 10:55 (50m after B, 35m after A).
            catalog.rows.removeAll { it.fingerprint == "fp-ref-a" }
            catalog.rows += refusedA(T20)
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T55)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    governedUntrusted().assert().isTrue()
                    governedBy.single().assert().contains("fp-ref-a")
                }
            }

            // Refused A stops after 10:20; R1 refreshes at 11:10 (50m > 45m after A) -> all conflicts clear.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T70)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    governedUntrusted().assert().isFalse()
                    refusals.assert().isEmpty()
                }
            }
        }
    }

    @Test
    fun `when enrichment is lost, liveRefusedOnly holds a conflicting refused row within the liveness window across R1 refreshes until aged out`() {
        val cols = governedColumns()
        val reducedCols = cols.filter { it.name != "phone" }
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1 = { at: String -> policyRow("fp-r1", at, """{"rule":"r1"}""", cols) }
        val refusedA = { at: String -> policyRow("fp-ref-a", at, """{"rule":"a"}""", cols) }

        sourceSpec {
            catalog.rows += r1(T00)
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            // Drop `phone` so neither R1 nor refusedA matches the table (Verdict.Refused -> enters liveRefusedOnly).
            catalog.put(STATE_TABLE.copy(columns = reducedCols))
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += refusedA(T15)
            catalog.rows += r1(T20)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(SourceTableChanged::class, WowEnrichmentLost::class, WowEnrichmentRefused::class)
                expectState {
                    enrichmentLost.assert().isTrue()
                    governedUntrusted().assert().isTrue()
                    governedBy.single().assert().contains("fp-ref-a")
                }
            }

            // R1 refreshes to T30 (15m after refusedA's T15) -> conflict stays active (expectUnchanged).
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T30)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }

            // R1 refreshes to T70 (55m > 45m after refusedA's T15) -> refusedA ages out and conflict clears.
            catalog.rows.removeAll { it.fingerprint == "fp-r1" }
            catalog.rows += r1(T70)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    enrichmentLost.assert().isTrue()
                    governedUntrusted().assert().isFalse()
                }
            }
        }
    }

    @Test
    fun `supersededFingerprints is pruned to the most recent entries`() {
        val cols = STATE_TABLE.columns
        catalog.put(STATE_TABLE.copy(columns = cols))
        sourceSpec {
            for (i in 1..70) {
                val hour = 10 + i / 60
                val minute = i % 60
                val at = "2026-10-19 %02d:%02d:00.000".format(hour, minute)
                catalog.rows += stateRow(fingerprint = "fp-$i", writtenAt = at, sensitive = emptyList())
                    .copy(columns = cols)
                whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                    expectEventTypes(WowEnrichmentAdopted::class)
                }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectUnchanged()
                expectState {
                    supersededFingerprints.assert().hasSize(SourceCatalogSync.MAX_SUPERSEDED_FINGERPRINTS)
                    supersededFingerprints.first().assert().isEqualTo("fp-6")
                    supersededFingerprints.last().assert().isEqualTo("fp-69")
                }
            }
        }
    }

    @Test
    fun `multiple live superseded rules hold current and ApproveSource under refused conflict stays fail-closed`() {
        val cols = STATE_TABLE.columns + SourceColumn("phone", "String")
        catalog.put(STATE_TABLE.copy(columns = cols))
        val r1Policy = policyRow("fp-r1", T00, """{"rule":"r1"}""", cols)
        val r2Policy = policyRow("fp-r2", T05, """{"rule":"r2"}""", cols)
        val r3Default = stateRow(fingerprint = "fp-r3", writtenAt = T10, access = "default").copy(columns = cols)

        sourceSpec {
            catalog.rows += r1Policy
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += r2Policy
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += r3Default
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))

            // R3 stops; both superseded R1 and R2 refresh at 11:00 -> holds R3 + table change + conflict.
            catalog.put(STATE_TABLE.copy(columns = cols + SourceColumn("op_col", "String")))
            catalog.rows.removeAll { it.fingerprint == "fp-r1" || it.fingerprint == "fp-r2" }
            catalog.rows += r1Policy.copy(writtenAt = T60)
            catalog.rows += r2Policy.copy(writtenAt = T60)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(SourceTableChanged::class, WowEnrichmentRefused::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r3")
                    governedUntrusted().assert().isTrue()
                }
            }

            // All trusted rows gone, leaving a refused trusted row with differing rule: ApproveSource keeps conflict.
            catalog.rows.clear()
            catalog.rows += r1Policy.copy(writtenAt = T65, columns = emptyList())
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            whenCommand(ApproveSource, expectedVersion = 5) {
                expectEvents(SourceApproved)
                expectState { governedUntrusted().assert().isTrue() }
            }

            // Once all rows are gone, ApproveSource clears governedBy.
            catalog.rows.clear()
            whenCommand(ApproveSource, expectedVersion = 6) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState { governedUntrusted().assert().isFalse() }
            }
        }
    }

    @Test
    fun `initial sync with only a live refused row over an aged trusted row and synthetic writtenAt strings still works`() {
        val cols = STATE_TABLE.columns + SourceColumn("phone", "String")
        catalog.put(STATE_TABLE.copy(columns = cols))
        // Valid trusted row at 10:00, newer refused trusted row at 11:00 (> 45m newer -> live.trusted is empty).
        catalog.rows += stateRow(fingerprint = "fp-r1", writtenAt = T00, sensitive = emptyList(), access = "default")
            .copy(columns = cols)
        catalog.rows += policyRow("fp-r2-refused", T60, """{"rule":"r2"}""", cols + SourceColumn("missing", "String"))
        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r1")
                    governedUntrusted().assert().isTrue()
                }
            }
        }

        // Unparseable synthetic timestamps fall back to string comparison without failing.
        catalog.rows.clear()
        catalog.rows += stateRow(fingerprint = "fp-s1", writtenAt = "t1", sensitive = emptyList()).copy(columns = cols)
        catalog.rows += stateRow(fingerprint = "fp-s2", writtenAt = "t2", sensitive = emptyList()).copy(columns = cols)
        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState { enrichment?.fingerprint.assert().isEqualTo("fp-s2") }
            }
            // Second sync over the exact same two live rows must NOT flip back to fp-s1.
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        }
    }

    @Test
    fun `first sync with two live same-rule releases does not flip back on second sync, and two trusted writers on same fingerprint stay stable`() {
        val r1Cols = STATE_TABLE.columns + SourceColumn("old_col", "String")
        val r2Cols = STATE_TABLE.columns + SourceColumn("new_col", "String")
        val allCols = STATE_TABLE.columns + listOf(SourceColumn("old_col", "String"), SourceColumn("new_col", "String"))
        catalog.put(STATE_TABLE.copy(columns = allCols))

        // First sync sees both R1 (10:00) and R2 (10:05): adopts R2 and supersedes R1 so 2nd sync is expectUnchanged().
        catalog.rows += stateRow(fingerprint = "fp-r1", writtenAt = T00, sensitive = emptyList()).copy(columns = r1Cols)
        catalog.rows += stateRow(fingerprint = "fp-r2", writtenAt = T05, sensitive = emptyList()).copy(columns = r2Cols)
        sourceSpec {
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    enrichment?.fingerprint.assert().isEqualTo("fp-r2")
                    supersededFingerprints.assert().containsExactly("fp-r1")
                }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        }

        // Two trusted writers writing the same fingerprint: keeps the adopted writer while live (no no-op adoption churn).
        val twoWriters = TrustedWriters.of(mapOf("sink-a" to listOf("shop"), "sink-b" to listOf("shop")))
        catalog.rows.clear()
        catalog.rows += stateRow(writer = "sink-a", fingerprint = "fp-r2", writtenAt = T00, sensitive = emptyList())
            .copy(columns = r2Cols)
        aggregateSpec(
            sourceModel(
                warehouseCatalog = catalog,
                trustedWriters = twoWriters,
                knownAggregates = KnownAggregates { _, _ -> false },
            ),
            id = STATE_ID,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
            catalog.rows += stateRow(writer = "sink-b", fingerprint = "fp-r2", writtenAt = T05, sensitive = emptyList())
                .copy(columns = r2Cols)
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        }
    }

    private companion object {
        const val T00 = "2026-10-19 10:00:00.000"
        const val T05 = "2026-10-19 10:05:00.000"
        const val T10 = "2026-10-19 10:10:00.000"
        const val T15 = "2026-10-19 10:15:00.000"
        const val T20 = "2026-10-19 10:20:00.000"
        const val T30 = "2026-10-19 10:30:00.000"
        const val T55 = "2026-10-19 10:55:00.000"
        const val T60 = "2026-10-19 11:00:00.000"
        const val T65 = "2026-10-19 11:05:00.000"
        const val T70 = "2026-10-19 11:10:00.000"
        const val T80 = "2026-10-19 11:20:00.000"
    }
}
