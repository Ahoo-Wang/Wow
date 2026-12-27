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
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.MarkSourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviseSource
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * What the catalog cannot read, or cannot tell from an analyst's table, protects the table: a `wow_catalog` row of
 * another format, and an analyst's table that has the rows of a Wow table.
 */
class SourceUnreadableClaimSpec {
    private val catalog = FakeCatalog().apply {
        put(ORDERS_TABLE)
        put(STATE_TABLE)
    }

    private fun spec(id: String, block: AggregateSpec<SourceState>.() -> Unit) = aggregateSpec(
        sourceModel(
            warehouseCatalog = catalog,
            trustedWriters = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop"))),
            knownAggregates = KnownAggregates { _, _ -> false },
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `a table with a row of a newer format should be no analyst's to draft and not adopted`() = spec(STATE_ID) {
        listOf(SourceFixtures.SINK, "intruder").forEach { writer ->
            listOf("default", "policy", "").forEach { access ->
                catalog.rows.clear()
                // The same writer's row of the format this version reads, written at once, does not speak for it.
                catalog.rows += stateRow(writer = "intruder")
                catalog.rows += stateRow(writer = writer, access = access).copy(format = 2)
                whenCommand(DraftSource(FakeCatalog.DATABASE, STATE)) {
                    expectRejected(SourceRejections.WOW_SOURCE) {
                        message.assert().describedAs("$writer/$access").contains("the format 2")
                    }
                }
                whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
            }
        }
    }

    @Test
    fun `an adopted Wow source should be read by no dataset while a live row has a newer format`() {
        listOf("default", "policy").forEach { access ->
            catalog.rows.clear()
            spec(STATE_ID) {
                val sync = SyncSource(FakeCatalog.DATABASE, STATE)
                catalog.rows += stateRow(access = access)
                whenCommand(sync) { expectEventTypes(WowEnrichmentAdopted::class) }
                val newer = stateRow(access = access, fingerprint = "fingerprint-2", writtenAt = LATER).copy(format = 2)
                catalog.rows += newer
                whenCommand(sync) {
                    expectEventTypes(WowEnrichmentRefused::class)
                    expectState {
                        enrichment!!.fingerprint.assert().isEqualTo("fingerprint-1")
                        governedUntrusted().assert().describedAs(access).isTrue()
                        policyClaims().joinToString().assert().contains("the format 2")
                        refusals.single().assert().contains("the format 2")
                    }
                }
                whenCommand(sync) { expectUnchanged() }
                // The row this version reads is gone: the newer one alone holds the source.
                catalog.rows.clear()
                catalog.rows += newer
                whenCommand(sync) {
                    expectEventTypes(WowEnrichmentLost::class)
                    expectState { governedUntrusted().assert().describedAs(access).isTrue() }
                }
                // The older version of the service is back, and its row the last word.
                catalog.rows.clear()
                catalog.rows += stateRow(access = access, writtenAt = LAST)
                whenCommand(sync) { expectState { governedUntrusted().assert().describedAs(access).isFalse() } }
            }
        }
    }

    private fun AggregateSpec<SourceState>.reviewedOrders() {
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
    }

    @Test
    fun `an analyst's view made again over a Wow table should be read by no dataset, whatever the table's rule`() =
        spec(ORDERS_ID) {
            reviewedOrders()
            val sync = SyncSource(FakeCatalog.DATABASE, ORDERS)
            catalog.rows += stateRow()
            whenCommand(sync) { expectUnchanged() }
            // CREATE OR REPLACE VIEW: the same columns, now selected from the Wow table.
            catalog.sameRows[ORDERS] = listOf(STATE)
            whenCommand(sync) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    kind.assert().isEqualTo(SourceKind.ANALYST)
                    governedUntrusted().assert().isTrue()
                    refusals.single().assert()
                        .contains(
                            "The trusted wow_catalog row of analytics.shop__order__state",
                            "analytics.orders has the same rows."
                        )
                }
            }
            whenCommand(sync) { expectUnchanged() }
            // Neither a review nor an approval lifts it while the view is over that table.
            whenCommand(MarkSourceReviewed, expectedVersion = 5) { expectRejected(SourceRejections.WOW_SOURCE) }
            whenCommand(ApproveSource, expectedVersion = 5) { expectRejected(SourceRejections.WOW_SOURCE) }
            // Nor does the table made again, before its sink wrote the row of it, or one gone for now.
            catalog.put(STATE_TABLE.copy(uuid = "uuid-again"))
            whenCommand(sync) { expectUnchanged() }
            catalog.tables.remove("${FakeCatalog.DATABASE}.$STATE")
            whenCommand(sync) { expectUnchanged() }
            // Over its own table again, a review lifts it.
            catalog.sameRows.clear()
            whenCommand(MarkSourceReviewed, expectedVersion = 5) {
                expectEvents(WowEnrichmentRefused(emptyList()))
                expectState { governedUntrusted().assert().isFalse() }
            }
        }

    @Test
    fun `a row an untrusted account writes of a Wow table made again should not lift the refusal of a view of it`() =
        spec(ORDERS_ID) {
            reviewedOrders()
            val sync = SyncSource(FakeCatalog.DATABASE, ORDERS)
            catalog.sameRows[ORDERS] = listOf(STATE)
            catalog.rows += stateRow()
            whenCommand(sync) { expectEventTypes(WowEnrichmentRefused::class) }
            // The table made again: only an account that is not trusted has written of the new one, and says default.
            catalog.put(STATE_TABLE.copy(uuid = "uuid-again"))
            catalog.rows += stateRow(tableUuid = "uuid-again", writer = "intruder", writtenAt = LATER)
            whenCommand(sync) {
                expectUnchanged()
                expectState { governedUntrusted().assert().isTrue() }
            }
            whenCommand(MarkSourceReviewed, expectedVersion = 5) { expectRejected(SourceRejections.WOW_SOURCE) }
            whenCommand(ApproveSource, expectedVersion = 5) { expectRejected(SourceRejections.WOW_SOURCE) }
        }

    @Test
    fun `an analyst's view of a table the sink registers later should be read by no dataset from then on`() =
        spec(ORDERS_ID) {
            catalog.sameRows[ORDERS] = listOf(STATE)
            reviewedOrders()
            // A row of no trusted writer that says the default rule claims nothing.
            catalog.rows += stateRow(writer = "intruder")
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
            catalog.rows += stateRow()
            whenCommand(ApproveSource, expectedVersion = 4) { expectRejected(SourceRejections.WOW_SOURCE) }
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectState { governedUntrusted().assert().isTrue() }
            }
        }

    @Test
    fun `a view with a hidden backing _state should be refused for analysts but kept DIRECT for trusted Wow sources`() {
        val hiddenFlat = "shop__forged__state_flat"
        val hiddenId = AnalyticsCatalogContext.sourceIdOf(FakeCatalog.CONNECTION, FakeCatalog.DATABASE, hiddenFlat)
        val hiddenTable = ORDERS_TABLE.copy(
            name = hiddenFlat,
            tableEngine = "View",
            hiddenBackingState = "${FakeCatalog.DATABASE}.shop__forged__state",
        )
        catalog.put(hiddenTable)
        spec(hiddenId) {
            whenCommand(DraftSource(FakeCatalog.DATABASE, hiddenFlat)) {
                expectRejected(SourceRejections.INVALID)
            }
        }
        // Existing analyst source whose backing _state becomes hidden turns UNSUPPORTED on sync.
        spec(ORDERS_ID) {
            reviewedOrders()
            catalog.put(ORDERS_TABLE.copy(hiddenBackingState = "${FakeCatalog.DATABASE}.orders__state"))
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEventTypes(SourceTableChanged::class)
                expectState {
                    tableReadMode.assert().isEqualTo(TableReadMode.UNSUPPORTED)
                    tableReadProblem.assert().contains("not visible", "SHOW TABLES")
                }
            }
        }
        // Trusted Wow _state_flat with hidden backing _state keeps DIRECT (relying on Sink DDL check).
        catalog.rows += stateRow(table = hiddenTable)
        spec(hiddenId) {
            whenCommand(SyncSource(FakeCatalog.DATABASE, hiddenFlat)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    kind.assert().isEqualTo(SourceKind.WOW)
                    tableReadMode.assert().isEqualTo(TableReadMode.DIRECT)
                    tableReadProblem.assert().isNull()
                }
            }
        }
    }

    private companion object {
        const val LATER = "2026-10-19 10:10:00.000"
        const val LAST = "2026-10-19 12:00:00.000"
    }
}
