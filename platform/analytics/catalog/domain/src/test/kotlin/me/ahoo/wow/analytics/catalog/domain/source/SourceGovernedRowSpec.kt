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
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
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
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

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
            "other columns" to listOf(
                stateRow(access = "policy").copy(columns = listOf(SourceColumn("missing", "String"))),
            ),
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
            givenCommands(ReviseSource("tenant"), ReviewSourceSensitivity(all))
            whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
            catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    kind.assert().isEqualTo(SourceKind.ANALYST)
                    refusals.single().assert().contains("The wow_catalog row of intruder says the access policy")
                }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
            whenCommand(ApproveSource, expectedVersion = 5) { expectRejected(SourceRejections.WOW_SOURCE) }
            givenCommands(ReviseSource("tenant", "owner"))
            whenCommand(MarkSourceReviewed, expectedVersion = 6) { expectRejected(SourceRejections.WOW_SOURCE) }
            // The row's writer says the default rule now: an analyst's table again.
            catalog.rows +=
                stateRow(writer = "intruder", table = ORDERS_TABLE, writtenAt = LATER)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(WowEnrichmentRefused(emptyList()))
            }
            whenCommand(MarkSourceReviewed, expectedVersion = 7) { expectEvents(SourceReviewed) }
            whenCommand(ApproveSource, expectedVersion = 8) { expectEvents(SourceApproved) }
        }

    private fun AggregateSpec<SourceState>.refusedOrders() {
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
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
        whenCommand(ApproveSource, expectedVersion = 6) { expectRejected(SourceRejections.WOW_SOURCE) }
        // An approver looks at the table as it is now, with no row that says so: the refusal ends.
        whenCommand(MarkSourceReviewed, expectedVersion = 6) { expectEvents(WowEnrichmentRefused(emptyList())) }
        whenCommand(MarkSourceReviewed, expectedVersion = 7) { expectUnchanged() }
        whenCommand(ApproveSource, expectedVersion = 7) { expectEvents(SourceApproved) }
    }

    @Test
    fun `a review and an approval should read the rows themselves, synced or not`() = spec(ORDERS_ID) {
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS), ReviseSource("tenant"), ReviewSourceSensitivity(all))
        val claim = stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
        catalog.rows += claim
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectRejected(SourceRejections.WOW_SOURCE) }
        catalog.rows.clear()
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
        catalog.rows += claim
        whenCommand(ApproveSource, expectedVersion = 4) { expectRejected(SourceRejections.WOW_SOURCE) }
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
        givenCommands(draft, ReviseSource("tenant"), ReviewSourceSensitivity(all))
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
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
        whenCommand(ApproveSource, expectedVersion = 5) { expectRejected(SourceRejections.WOW_SOURCE) }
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
        whenCommand(MarkSourceReviewed, expectedVersion = 3) {
            expectRejected(SourceRejections.WOW_SOURCE) {
                message.assert().contains("shop__order__state, which is analytics.orders now")
            }
        }
    }

    private fun AggregateSpec<SourceState>.adoptedState(access: String = "default") {
        catalog.rows += stateRow(access = access)
        givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
    }

    @Test
    fun `a Wow source should be read by no dataset while a later row of another writer says a policy`() = spec(
        STATE_ID
    ) {
        adoptedState()
        val sync = SyncSource(FakeCatalog.DATABASE, STATE)
        // One that says nothing, and one that came before, do not speak against the row adopted.
        catalog.rows += stateRow(writer = "silent", access = "", writtenAt = LATER)
        catalog.rows += stateRow(writer = "moved", access = "policy", writtenAt = EARLIER)
        whenCommand(sync) { expectUnchanged() }
        catalog.rows += stateRow(writer = "moved", access = "policy", writtenAt = LATER)
        whenCommand(sync) {
            expectEventTypes(WowEnrichmentRefused::class)
            expectState {
                governedUntrusted().assert().isTrue()
                governedBy.single().assert().contains(
                    "The wow_catalog row of moved says the access policy of shop.order"
                )
                refusals.assert().isEmpty()
                enrichmentLost.assert().isFalse()
            }
        }
        whenCommand(sync) { expectUnchanged() }
        // The trusted writer's next row is the last word again.
        catalog.rows += stateRow(fingerprint = "fingerprint-2", writtenAt = LAST)
        whenCommand(sync) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState { governedUntrusted().assert().isFalse() }
        }
        // The same writer's own later row says so too, though it expects other columns than the table has.
        catalog.rows += stateRow(access = "policy", writtenAt = LAST)
            .copy(columns = listOf(SourceColumn("missing", "String")))
        whenCommand(sync) { expectState { governedUntrusted().assert().isTrue() } }
        catalog.rows.removeLast()
        whenCommand(sync) { expectEvents(WowEnrichmentRefused(emptyList(), emptyList())) }
    }

    @Test
    fun `a first adoption should record a later row that says a policy`() = spec(STATE_ID) {
        catalog.rows += stateRow()
        catalog.rows += stateRow(writer = "moved", access = "policy", writtenAt = LATER)
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
            expectState {
                kind.assert().isEqualTo(SourceKind.WOW)
                governedUntrusted().assert().isTrue()
            }
        }
    }

    @Test
    fun `a Wow source whose own row says a policy should be read under it whatever another row says`() = spec(
        STATE_ID
    ) {
        adoptedState(access = "policy")
        catalog.rows += stateRow(writer = "moved", access = "policy", writtenAt = LATER)
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        catalog.rows.removeFirst()
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentLost::class, WowEnrichmentRefused::class)
            expectState { governedUntrusted().assert().isFalse() }
        }
    }

    @Test
    fun `a lost Wow source should be held to a later row until one says otherwise`() = spec(STATE_ID) {
        adoptedState()
        val sync = SyncSource(FakeCatalog.DATABASE, STATE)
        catalog.rows.clear()
        whenCommand(sync) {
            expectEventTypes(WowEnrichmentLost::class)
            expectState { governedUntrusted().assert().isFalse() }
        }
        for (access in listOf("policy", "")) {
            catalog.rows.clear()
            catalog.rows += stateRow(writer = "moved", access = access, writtenAt = LATER)
            whenCommand(sync) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    governedUntrusted().assert().isTrue()
                    refusals.single().assert().contains("moved is not trusted for shop")
                }
            }
        }
        // It is approved as before, which ends nothing while a row says so.
        whenCommand(ApproveSource, expectedVersion = 4) { expectEvents(SourceApproved) }
        whenCommand(ApproveSource, expectedVersion = 5) { expectUnchanged() }
        // No row says nothing: what one said holds, until an approver looks.
        catalog.rows.clear()
        whenCommand(sync) { expectUnchanged() }
        whenCommand(ApproveSource, expectedVersion = 5) {
            expectEventTypes(WowEnrichmentRefused::class)
            expectState {
                governedUntrusted().assert().isFalse()
                refusals.size.assert().isEqualTo(1)
            }
        }
        whenCommand(ApproveSource, expectedVersion = 6) { expectUnchanged() }
        catalog.rows += stateRow(writer = "moved", access = "policy")
        whenCommand(sync) { expectState { governedUntrusted().assert().isTrue() } }
        catalog.rows += stateRow(writer = "moved", writtenAt = LATER)
        whenCommand(sync) { expectState { governedUntrusted().assert().isFalse() } }
    }

    @Test
    fun `a row the adopted one came after should say nothing once that one is lost`() = spec(STATE_ID) {
        catalog.rows += stateRow(writer = "former", access = "policy", writtenAt = EARLIER)
        catalog.rows += stateRow(access = "policy", writtenAt = EARLIER)
            .copy(columns = listOf(SourceColumn("missing", "String")))
        adoptedState()
        // The table drops a column before the sink writes its next row, and the same content written by another
        // account takes the place of the adopted row: its writer's last row left is the earlier one.
        catalog.put(STATE_TABLE.copy(columns = STATE_TABLE.columns.filter { it.name != "space_id" }))
        catalog.rows.removeLast()
        catalog.rows += stateRow(writer = "moved", writtenAt = LATER)
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectState {
                enrichmentLost.assert().isTrue()
                governedUntrusted().assert().isFalse()
            }
        }
    }

    @Test
    fun `a writer's later row that does not say should keep its policy in force once the adopted row is lost`() =
        spec(STATE_ID) {
            catalog.rows += stateRow(writer = "moved", access = "policy", writtenAt = EARLIER)
            catalog.rows += stateRow(writer = "moved", access = "", writtenAt = LATER)
            adoptedState()
            whenCommand(ApproveSource, expectedVersion = 1) { expectEvents(SourceApproved) }
            catalog.rows.removeLast()
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectState { governedBy.single().assert().contains("row of moved says the access policy") }
            }
        }

    @Test
    fun `an analyst's source refused for a row should stay held when it becomes a Wow source`() = spec(
        ORDERS_ID
    ) {
        refusedOrders()
        catalog.rows.clear()
        catalog.rows += stateRow(table = ORDERS_TABLE)
        catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(WowEnrichmentAdopted::class, WowEnrichmentRefused::class)
            expectState {
                kind.assert().isEqualTo(SourceKind.WOW)
                governedUntrusted().assert().isTrue()
            }
        }
    }

    @Test
    fun `a held Wow source should stay held over a table gone and back, and an approval should read the rows itself`() =
        spec(STATE_ID) {
            val sync = SyncSource(FakeCatalog.DATABASE, STATE)
            // An aggregate without an owner or a space: its row names no column of either.
            catalog.rows += stateRow().copy(ownerColumn = "", spaceColumn = "")
            catalog.rows += stateRow(writer = "moved", access = "policy", writtenAt = LATER)
            whenCommand(sync) {
                expectState {
                    governedUntrusted().assert().isTrue()
                    ownerColumn.assert().isNull()
                    spaceColumn.assert().isNull()
                }
            }
            val gone = checkNotNull(catalog.tables.remove("${FakeCatalog.DATABASE}.$STATE"))
            whenCommand(sync) {
                expectState {
                    missing.assert().isTrue()
                    governedUntrusted().assert().isTrue()
                }
            }
            catalog.put(gone)
            whenCommand(sync) {
                expectState {
                    missing.assert().isFalse()
                    governedUntrusted().assert().isTrue()
                }
            }
            // The stale row is deleted, and no sync has looked since.
            catalog.rows.removeLast()
            whenCommand(ApproveSource, expectedVersion = 3) {
                expectEventTypes(WowEnrichmentRefused::class, SourceApproved::class)
                expectState { governedUntrusted().assert().isFalse() }
            }
            whenCommand(sync) { expectUnchanged() }
        }

    @Test
    fun `a Wow source should be held to a later row of a table with the same rows`() = spec(STATE_ID) {
        catalog.sameRows[STATE] = listOf(ORDERS)
        adoptedState()
        val sync = SyncSource(FakeCatalog.DATABASE, STATE)
        catalog.rows += stateRow(writer = "moved", access = "policy", table = ORDERS_TABLE, writtenAt = EARLIER)
        whenCommand(sync) { expectUnchanged() }
        catalog.rows += stateRow(writer = "moved", access = "policy", table = ORDERS_TABLE, writtenAt = LATER)
        whenCommand(sync) {
            expectState { governedBy.single().assert().contains("has the same rows.") }
        }
    }

    @Test
    fun `an event and a state stored before the rows were kept should read as before`() {
        val event = WowJson.mapper.readValue("""{"reasons":["not trusted"]}""", WowEnrichmentRefused::class.java)
        event.assert().isEqualTo(WowEnrichmentRefused(listOf("not trusted"), governedBy = emptyList()))
        val state = WowJson.mapper.valueToTree<ObjectNode>(SourceState().apply { onSourcing(event) })
        state.remove("governedBy").assert().isNotNull()
        val stored = WowJson.mapper.treeToValue(state, SourceState::class.java)
        stored.refusals.assert().containsExactly("not trusted")
        stored.governedBy.assert().isEmpty()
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
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
        // The table itself is gone, and no sync has said so yet.
        catalog.tables.remove("${FakeCatalog.DATABASE}.$ORDERS")
        catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
        whenCommand(ApproveSource, expectedVersion = 4) { expectRejected(SourceRejections.WOW_SOURCE) }
    }

    private companion object {
        const val NO_UUID = "00000000-0000-0000-0000-000000000000"
        const val EARLIER = "2026-10-18 10:00:00.000"
        const val LATER = "2026-10-20 10:00:00.000"
        const val LAST = "2026-10-21 10:00:00.000"
    }
}
