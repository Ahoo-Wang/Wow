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
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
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

/** A `wow_catalog` row that says an access policy decides its table's rows is honoured whether or not it is trusted. */
class SourceGovernedRowSpec {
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
    fun `a table an untrusted row says a policy governs should be no analyst's to draft`() {
        val claims = mapOf(
            "policy" to listOf(stateRow(writer = "intruder", access = "policy")),
            "says nothing" to listOf(stateRow(writer = "intruder", access = "")),
            "other columns" to listOf(stateRow(access = "policy").copy(columnsHash = "other")),
            "one of two writers" to
                listOf(stateRow(writer = "a", access = "default"), stateRow(writer = "b", access = "policy")),
            "the table before, with none since" to
                listOf(stateRow(writer = "intruder", access = "policy", tableUuid = "uuid-old")),
            "two rows at once" to listOf(stateRow(writer = "a"), stateRow(writer = "a", access = "policy")),
        )
        claims.forEach { (name, rows) ->
            catalog.rows.clear()
            catalog.rows += rows
            spec(STATE_ID) {
                whenCommand(DraftSource(FakeCatalog.DATABASE, STATE)) {
                    expectRejected(SourceRejections.WOW_SOURCE) {
                        message.assert().describedAs(name).contains("the access policy of shop.order decides the rows")
                    }
                }
            }
        }
        val free = mapOf(
            "default" to listOf(stateRow(writer = "intruder")),
            "a policy of the table before" to listOf(
                stateRow(writer = "intruder"),
                stateRow(writer = "intruder", access = "policy", tableUuid = "uuid-old", writtenAt = LATER),
            ),
            "a node that says nothing beside one that does" to listOf(
                stateRow(writer = "intruder"),
                stateRow(writer = "intruder", access = "", writtenAt = LATER),
            ),
            "a policy no more" to listOf(
                stateRow(writer = "intruder", access = "policy"),
                stateRow(writer = "intruder", writtenAt = LATER),
            ),
        )
        free.values.forEach { rows ->
            catalog.rows.clear()
            catalog.rows += rows
            spec(STATE_ID) {
                whenCommand(DraftSource(FakeCatalog.DATABASE, STATE)) { expectEventTypes(SourceDrafted::class) }
            }
        }
    }

    @Test
    fun `an analyst's source whose table gets an untrusted policy row should be reviewed and approved no more`() =
        spec(ORDERS_ID) {
            givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS))
            val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
            givenCommands(ReviseSource("tenant"), ReviewSourceSensitivity(all), MarkSourceReviewed)
            catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    kind.assert().isEqualTo(SourceKind.ANALYST)
                    refusals.single().assert().contains("The wow_catalog row of intruder says the access policy")
                }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
            whenCommand(ApproveSource) { expectRejected(SourceRejections.WOW_SOURCE) }
            givenCommands(ReviseSource("tenant", "owner"))
            whenCommand(MarkSourceReviewed) { expectRejected(SourceRejections.WOW_SOURCE) }
            // The row's writer says the default rule now: an analyst's table again.
            catalog.rows +=
                stateRow(writer = "intruder", table = ORDERS_TABLE, writtenAt = LATER)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(WowEnrichmentRefused(emptyList()))
            }
            whenCommand(MarkSourceReviewed) { expectEvents(SourceReviewed) }
            whenCommand(ApproveSource) { expectEvents(SourceApproved) }
        }

    private fun AggregateSpec<SourceState>.refusedOrders() {
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        givenCommands(MarkSourceReviewed)
        catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
        givenCommands(SyncSource(FakeCatalog.DATABASE, ORDERS))
    }

    @Test
    fun `a refusal should outlast a table created again and a catalog without rows`() = spec(ORDERS_ID) {
        refusedOrders()
        catalog.put(ORDERS_TABLE.copy(uuid = "uuid-new"))
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(SourceTableChanged::class)
            expectState { governedUntrusted().assert().isTrue() }
        }
        catalog.rows.clear()
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
        whenCommand(ApproveSource) { expectRejected(SourceRejections.WOW_SOURCE) }
        // An approver looks at the table as it is now, with no row that says so: the refusal ends.
        whenCommand(MarkSourceReviewed) { expectEvents(WowEnrichmentRefused(emptyList())) }
        whenCommand(MarkSourceReviewed) { expectUnchanged() }
        whenCommand(ApproveSource) { expectEvents(SourceApproved) }
    }

    @Test
    fun `a review and an approval should read the rows themselves, synced or not`() = spec(ORDERS_ID) {
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        val claim = stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
        catalog.rows += claim
        whenCommand(MarkSourceReviewed) { expectRejected(SourceRejections.WOW_SOURCE) }
        catalog.rows.clear()
        givenCommands(MarkSourceReviewed)
        catalog.rows += claim
        whenCommand(ApproveSource) { expectRejected(SourceRejections.WOW_SOURCE) }
    }

    @Test
    fun `a trusted row should end a refusal by making the table a Wow source`() = spec(ORDERS_ID) {
        refusedOrders()
        catalog.rows += stateRow(access = "policy", table = ORDERS_TABLE, writtenAt = LATER)
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                kind.assert().isEqualTo(SourceKind.WOW)
                refusals.assert().isEmpty()
            }
        }
    }

    @Test
    fun `a renamed table should be the one its row describes by its uuid`() = spec(ORDERS_ID) {
        // The service's table renamed since: its row still names it as it was.
        catalog.put(ORDERS_TABLE.copy(uuid = STATE_TABLE.uuid))
        catalog.rows += stateRow(access = "policy")
        whenCommand(DraftSource(FakeCatalog.DATABASE, ORDERS)) {
            expectRejected(SourceRejections.WOW_SOURCE) {
                message.assert().contains("the access policy of shop.order decides the rows")
            }
        }
        // A database that gives its tables no uuid has the same zeros for each: they name none.
        catalog.put(ORDERS_TABLE.copy(uuid = NO_UUID))
        catalog.rows.clear()
        catalog.rows += stateRow(access = "policy", tableUuid = NO_UUID)
        whenCommand(DraftSource(FakeCatalog.DATABASE, ORDERS)) { expectEventTypes(SourceDrafted::class) }
    }

    @Test
    fun `a table with the rows of another should be no analyst's while a row of that one says so`() = spec(ORDERS_ID) {
        catalog.sameRows[ORDERS] = listOf(STATE)
        val draft = DraftSource(FakeCatalog.DATABASE, ORDERS)
        for (row in listOf(stateRow(), stateRow(writer = "intruder", access = "policy"))) {
            catalog.rows.clear()
            catalog.rows += row
            whenCommand(draft) {
                expectRejected(SourceRejections.WOW_SOURCE) { message.assert().contains("has the same rows") }
            }
        }
        // An untrusted row that says the default rule reads the rows claims nothing.
        catalog.rows.clear()
        catalog.rows += stateRow(writer = "intruder")
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(draft, ReviseSource("tenant"), ReviewSourceSensitivity(all), MarkSourceReviewed)
        catalog.rows += stateRow(writer = "other", access = "policy")
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(WowEnrichmentRefused::class)
            expectState { governedUntrusted().assert().isTrue() }
        }
        catalog.rows.clear()
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
        // A row of the table itself says nothing of what the other one's said.
        catalog.rows += stateRow(writer = "intruder", table = ORDERS_TABLE)
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
        whenCommand(ApproveSource) { expectRejected(SourceRejections.WOW_SOURCE) }
        // The other one's writer says otherwise: the refusal ends.
        catalog.rows += stateRow(writer = "other")
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectEvents(WowEnrichmentRefused(emptyList())) }
    }

    @Test
    fun `a review and an approval should look at the table that has the name now`() = spec(ORDERS_ID) {
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        // The service's table took the name since, and nothing synced it.
        catalog.put(ORDERS_TABLE.copy(uuid = STATE_TABLE.uuid))
        catalog.rows += stateRow(access = "policy")
        whenCommand(MarkSourceReviewed) {
            expectRejected(SourceRejections.WOW_SOURCE) {
                message.assert().contains("shop__order__state, which is analytics.orders now")
            }
        }
    }

    @Test
    fun `a policy row should hold a table whose own table, or the linked one it names, is gone`() = spec(ORDERS_ID) {
        // The linked table is gone, its row is not.
        catalog.sameRows[ORDERS] = listOf(STATE)
        catalog.tables.remove("${FakeCatalog.DATABASE}.$STATE")
        catalog.rows += stateRow(access = "policy")
        whenCommand(DraftSource(FakeCatalog.DATABASE, ORDERS)) {
            expectRejected(SourceRejections.WOW_SOURCE) { message.assert().contains("has the same rows") }
        }
        catalog.sameRows.clear()
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        givenCommands(MarkSourceReviewed)
        // The table itself is gone, and no sync has said so yet.
        catalog.tables.remove("${FakeCatalog.DATABASE}.$ORDERS")
        catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
        whenCommand(ApproveSource) { expectRejected(SourceRejections.WOW_SOURCE) }
    }

    private companion object {
        const val NO_UUID = "00000000-0000-0000-0000-000000000000"
        const val LATER = "2026-10-20 10:00:00.000"
    }
}
