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
import me.ahoo.wow.analytics.catalog.api.source.ApproveSensitivityChange
import me.ahoo.wow.analytics.catalog.api.source.ApproveSource
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.MarkSourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviseSource
import me.ahoo.wow.analytics.catalog.api.source.SensitivityChangeApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceStatus
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SourceTableMissing
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.CARD
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.PHONE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

class SourceSpec {
    private val catalog = FakeCatalog().apply {
        put(ORDERS_TABLE)
        put(STATE_TABLE)
    }
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))
    private val known = KnownAggregates { context, aggregate -> context == "crm" && aggregate == "member" }

    private fun spec(id: String, block: AggregateSpec<SourceState>.() -> Unit) = aggregateSpec(
        sourceModel(warehouseCatalog = catalog, trustedWriters = writers, knownAggregates = known),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    private fun AggregateSpec<SourceState>.drafted() {
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS))
    }

    private fun AggregateSpec<SourceState>.adopted() {
        givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
    }

    @Test
    fun `an analyst's table should be drafted, revised, reviewed column by column and marked reviewed`() =
        spec(ORDERS_ID) {
            whenCommand(DraftSource(FakeCatalog.DATABASE, ORDERS)) {
                val drafted = SourceDrafted(
                    FakeCatalog.CONNECTION,
                    "clickhouse",
                    FakeCatalog.DATABASE,
                    ORDERS,
                    "uuid-orders",
                    "MergeTree",
                    ORDERS_TABLE.columns,
                    TableReadMode.DIRECT,
                )
                expectEvents(drafted)
                expectState { kind.assert().isEqualTo(SourceKind.ANALYST) }
            }
            whenCommand(MarkSourceReviewed, expectedVersion = 1) {
                expectRejected(SourceRejections.INCOMPLETE) {
                    message.assert().contains("no tenant column")
                }
            }
            val reference = SourceReference("member_id", "crm", "member")
            whenCommand(ReviseSource("tenant", ownerColumn = "owner", references = listOf(reference))) {
                expectEvents(SourceRevised("tenant", "owner", null, listOf(reference)))
            }
            whenCommand(ReviseSource("tenant", ownerColumn = "owner", references = listOf(reference))) {
                expectUnchanged()
            }
            whenCommand(MarkSourceReviewed, expectedVersion = 2) {
                expectRejected(SourceRejections.INCOMPLETE) {
                    message.assert().contains("[tenant, owner, phone, member_id]")
                }
            }
            val reviewed = listOf(
                FieldSensitivity("tenant"),
                FieldSensitivity("owner"),
                FieldSensitivity("phone", SensitivityLevel.DISPLAY, keepPrefix = 3),
                FieldSensitivity("member_id"),
            )
            whenCommand(ReviewSourceSensitivity(reviewed)) { expectEvents(SourceSensitivityReviewed(reviewed)) }
            whenCommand(ReviewSourceSensitivity(reviewed)) { expectUnchanged() }
            whenCommand(MarkSourceReviewed, expectedVersion = 3) {
                expectEvents(SourceReviewed)
                expectState { status.assert().isEqualTo(SourceStatus.REVIEWED) }
            }
            whenCommand(MarkSourceReviewed, expectedVersion = 4) { expectUnchanged() }
            // A tighter phone takes the source back to its draft.
            val tighter = FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL)
            whenCommand(ReviewSourceSensitivity(listOf(tighter))) {
                expectEvents(SourceSensitivityReviewed(listOf(tighter), reopened = true))
                expectState {
                    status.assert().isEqualTo(SourceStatus.DRAFT)
                    sensitivityOf("phone").assert().isEqualTo(tighter)
                }
            }
            whenCommand(MarkSourceReviewed, expectedVersion = 5) { expectEvents(SourceReviewed) }
            whenCommand(ReviseSource("tenant")) {
                expectEvents(SourceRevised("tenant", reopened = true))
                expectState { status.assert().isEqualTo(SourceStatus.DRAFT) }
            }
        }

    @Test
    fun `a draft should be refused for another id, a table not there, or a Wow table`() {
        spec("warehouse:analytics:other") {
            whenCommand(DraftSource(FakeCatalog.DATABASE, ORDERS)) { expectRejected(SourceRejections.INVALID) }
        }
        spec(AnalyticsCatalogContext.sourceIdOf(FakeCatalog.CONNECTION, FakeCatalog.DATABASE, "nothing")) {
            whenCommand(DraftSource(FakeCatalog.DATABASE, "nothing")) {
                expectRejected(SourceRejections.TABLE_NOT_FOUND)
            }
        }
        spec(AnalyticsCatalogContext.sourceIdOf(FakeCatalog.CONNECTION, "other_db", ORDERS)) {
            whenCommand(DraftSource("other_db", ORDERS)) { expectRejected(SourceRejections.TABLE_NOT_FOUND) }
        }
        catalog.rows += stateRow()
        spec(STATE_ID) {
            whenCommand(DraftSource(FakeCatalog.DATABASE, STATE)) { expectRejected(SourceRejections.WOW_SOURCE) }
        }
    }

    @Test
    fun `a revision should name the table's columns and aggregates the catalog knows`() = spec(ORDERS_ID) {
        drafted()
        whenCommand(ReviseSource("tenant_x")) { expectRejected(SourceRejections.INVALID) }
        whenCommand(ReviseSource("tenant", spaceColumn = "space")) { expectRejected(SourceRejections.INVALID) }
        whenCommand(ReviseSource("tenant", references = listOf(SourceReference("member_id", "shop", "store")))) {
            expectRejected(SourceRejections.UNKNOWN_AGGREGATE)
        }
        val twice = listOf(SourceReference("member_id", "crm", "member"), SourceReference("member_id", "crm", "member"))
        whenCommand(ReviseSource("tenant", references = twice)) { expectRejected(SourceRejections.INVALID) }
    }

    @Test
    fun `an analyst's review should be by column, once each, keeping no negative part`() = spec(ORDERS_ID) {
        drafted()
        whenCommand(ReviewSourceSensitivity(emptyList())) { expectRejected(SourceRejections.INVALID) }
        whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("nope")))) {
            expectRejected(SourceRejections.INVALID)
        }
        whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("phone", event = "e", revision = 1)))) {
            expectRejected(SourceRejections.INVALID)
        }
        whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("phone"), FieldSensitivity("phone")))) {
            expectRejected(SourceRejections.INVALID)
        }
        whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("phone", keepPrefix = -1)))) {
            expectRejected(SourceRejections.INVALID)
        }
        whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("phone", keepSuffix = -1)))) {
            expectRejected(SourceRejections.INVALID) { message.assert().contains("no negative number") }
        }
    }

    @Test
    fun `a sync should adopt the trusted row of a Wow table, and change nothing while it holds`() = spec(STATE_ID) {
        catalog.rows += stateRow()
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                kind.assert().isEqualTo(SourceKind.WOW)
                status.assert().isEqualTo(SourceStatus.ADOPTED)
                tenantColumn.assert().isEqualTo("tenant_id")
                ownerColumn.assert().isEqualTo("owner_id")
                references.assert().containsExactly(SourceReference("state.memberId", "crm", "member"))
                enrichment!!.writer.assert().isEqualTo(SourceFixtures.SINK)
                // The raw state column holds the highest level of the values below it.
                sensitivity.assert().containsExactlyInAnyOrder(
                    PHONE,
                    CARD,
                    FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL),
                )
                pending.assert().isEmpty()
            }
        }
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        // An analyst only tightens a Wow source, and does not revise it.
        whenCommand(ReviewSourceSensitivity(listOf(PHONE.copy(level = null)))) {
            expectRejected(SourceRejections.LOOSENING)
        }
        val tighter = PHONE.copy(level = SensitivityLevel.CONFIDENTIAL)
        whenCommand(
            ReviewSourceSensitivity(listOf(tighter))
        ) { expectEvents(SourceSensitivityReviewed(listOf(tighter))) }
        whenCommand(ReviseSource("tenant_id")) { expectRejected(SourceRejections.WOW_SOURCE) }
        whenCommand(MarkSourceReviewed, expectedVersion = 2) { expectRejected(SourceRejections.WOW_SOURCE) }
        // A newer row of the same claim keeps the analyst's tightening.
        catalog.rows += stateRow(fingerprint = "fingerprint-2", writtenAt = "2026-10-19 11:00:00.000")
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                enrichment!!.fingerprint.assert().isEqualTo("fingerprint-2")
                sensitivityOf(PHONE.path).assert().isEqualTo(tighter)
            }
        }
    }

    @Test
    fun `a row that lowers or drops a value should leave it as it was, pending a privileged approval`() =
        spec(STATE_ID) {
            catalog.rows += stateRow()
            adopted()
            catalog.rows += stateRow(sensitive = listOf(PHONE), fingerprint = "lower", writtenAt = "2026-10-19 12:00:00.000")
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    sensitivityOf(CARD.path).assert().isEqualTo(CARD)
                    sensitivityOf("state")!!.level.assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
                    pending.assert().containsExactlyInAnyOrder(CARD.path, "state")
                }
            }
            whenCommand(ApproveSensitivityChange(listOf("state.nothing")), expectedVersion = 2) {
                expectRejected(SourceRejections.INVALID)
            }
            whenCommand(ApproveSensitivityChange(listOf(CARD.path)), expectedVersion = 2) {
                expectEventTypes(SensitivityChangeApproved::class)
                expectState {
                    sensitivityOf(CARD.path).assert().isNull()
                    pending.assert().containsExactly("state")
                }
            }
            whenCommand(ApproveSensitivityChange(listOf("state")), expectedVersion = 3) {
                expectState {
                    sensitivityOf("state")!!.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
                    pending.assert().isEmpty()
                }
            }
            whenCommand(ApproveSensitivityChange(listOf("state")), expectedVersion = 4) {
                expectRejected(SourceRejections.INVALID)
            }
        }

    @Test
    fun `untrusted rows should be refused for the audit, and a lost row put every value pending`() = spec(STATE_ID) {
        catalog.rows += stateRow()
        adopted()
        catalog.rows.clear()
        catalog.rows += stateRow(writer = "intruder", writtenAt = "2026-10-19 13:00:00.000")
        catalog.rows += stateRow(tableUuid = "uuid-old", writtenAt = "2026-10-19 13:00:00.000")
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentLost::class, WowEnrichmentRefused::class)
            expectState {
                enrichmentLost.assert().isTrue()
                pending.assert().containsExactlyInAnyOrder(PHONE.path, CARD.path, "state")
                sensitivityOf(CARD.path).assert().isEqualTo(CARD)
                refusals.size.assert().isEqualTo(2)
                refusals.joinToString().assert().contains("intruder is not trusted for shop").contains("uuid-old")
            }
        }
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        // The trusted row back: adopted again, nothing lowered against the lost claim.
        catalog.rows += stateRow(writtenAt = "2026-10-19 14:00:00.000")
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                enrichmentLost.assert().isFalse()
                refusals.assert().isEmpty()
            }
        }
    }

    @Test
    fun `a sync of an unknown table should change nothing, untrusted or not there`() {
        spec(STATE_ID) {
            catalog.rows += stateRow(writer = "intruder")
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
            whenCommand(SyncSource(FakeCatalog.DATABASE, "other")) { expectRejected(SourceRejections.INVALID) }
        }
        spec(AnalyticsCatalogContext.sourceIdOf(FakeCatalog.CONNECTION, FakeCatalog.DATABASE, "gone")) {
            whenCommand(SyncSource(FakeCatalog.DATABASE, "gone")) { expectUnchanged() }
        }
    }

    @Test
    fun `an analyst's table that changes or goes should follow, back to its draft when it is no longer complete`() =
        spec(ORDERS_ID) {
            drafted()
            givenCommands(ReviseSource("tenant"))
            val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
            givenCommands(ReviewSourceSensitivity(all))
            whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
            // A numeric column added: still complete.
            val wider = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns + SourceColumn("count", "UInt32"))
            catalog.put(wider)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(
                    SourceTableChanged("uuid-orders", "MergeTree", wider.columns, tableReadMode = TableReadMode.DIRECT),
                )
                expectState { status.assert().isEqualTo(SourceStatus.REVIEWED) }
            }
            // A string column added: not reviewed, so back to the draft.
            val note = wider.copy(columns = wider.columns + SourceColumn("note", "String"))
            catalog.put(note)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(
                    SourceTableChanged(
                        "uuid-orders",
                        "MergeTree",
                        note.columns,
                        reopened = true,
                        tableReadMode = TableReadMode.DIRECT,
                    ),
                )
                expectState { status.assert().isEqualTo(SourceStatus.DRAFT) }
            }
            catalog.tables.remove("${FakeCatalog.DATABASE}.$ORDERS")
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(SourceTableMissing)
                expectState { missing.assert().isTrue() }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
            whenCommand(MarkSourceReviewed, expectedVersion = 7) { expectRejected(SourceRejections.TABLE_MISSING) }
            catalog.put(note)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(
                    SourceTableChanged("uuid-orders", "MergeTree", note.columns, tableReadMode = TableReadMode.DIRECT),
                )
                expectState { missing.assert().isFalse() }
            }
        }

    @Test
    fun `an analyst's table that gets a trusted row should become a Wow source, keeping what was tighter`() {
        val table = STATE_TABLE.copy(name = ORDERS, uuid = ORDERS_TABLE.uuid, columns = STATE_TABLE.columns)
        catalog.put(table)
        spec(ORDERS_ID) {
            drafted()
            val tight = FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL)
            givenCommands(ReviewSourceSensitivity(listOf(tight)))
            whenCommand(ReviseSource(tenantless = true)) { expectState { tenantless.assert().isTrue() } }
            catalog.rows += stateRow(sensitive = listOf(PHONE), table = table)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    kind.assert().isEqualTo(SourceKind.WOW)
                    tenantless.assert().isFalse()
                    sensitivityOf("state").assert().isEqualTo(tight)
                    pending.assert().isEmpty()
                }
            }
        }
    }

    @Test
    fun `a shared dimension should declare no scope column, and be reviewed without a tenant`() = spec(ORDERS_ID) {
        drafted()
        whenCommand(ReviseSource()) {
            expectRejected(SourceRejections.INVALID) { message.assert().contains("tenantless shared dimension") }
        }
        whenCommand(ReviseSource("tenant", tenantless = true)) {
            expectRejected(SourceRejections.INVALID) { message.assert().contains("no tenant, owner or space") }
        }
        whenCommand(ReviseSource(ownerColumn = "owner", tenantless = true)) { expectRejected(SourceRejections.INVALID) }
        whenCommand(ReviseSource(tenantless = true)) {
            expectEvents(SourceRevised(tenantless = true))
            expectState {
                tenantless.assert().isTrue()
                tenantColumn.assert().isNull()
            }
        }
        whenCommand(ReviseSource(tenantless = true)) { expectUnchanged() }
        val reviewed = listOf("tenant", "owner", "phone", "member_id").map { FieldSensitivity(it) }
        givenCommands(ReviewSourceSensitivity(reviewed))
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
        // Its table changing keeps it reviewed: it has no tenant column to lose.
        catalog.put(ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filter { it.name != "tenant" }))
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEventTypes(SourceTableChanged::class)
            expectState { status.assert().isEqualTo(SourceStatus.REVIEWED) }
        }
        whenCommand(ReviseSource("owner")) {
            expectEvents(SourceRevised("owner", reopened = true))
            expectState { tenantless.assert().isFalse() }
        }
    }

    @Test
    fun `an analyst's reviewed table that loses its tenant column should go back to its draft`() = spec(ORDERS_ID) {
        drafted()
        givenCommands(ReviseSource("tenant"))
        val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
        givenCommands(ReviewSourceSensitivity(all))
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
        val untenanted = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filter { it.name != "tenant" })
        catalog.put(untenanted)
        whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
            expectEvents(
                SourceTableChanged(
                    "uuid-orders",
                    "MergeTree",
                    untenanted.columns,
                    reopened = true,
                    tableReadMode = TableReadMode.DIRECT,
                ),
            )
            expectState { status.assert().isEqualTo(SourceStatus.DRAFT) }
        }
        whenCommand(MarkSourceReviewed, expectedVersion = 5) {
            expectRejected(SourceRejections.INCOMPLETE) { message.assert().contains("no tenant column") }
        }
    }

    @Test
    fun `an analyst's table that drops its owner, space or reference column should reopen and refuse MarkSourceReviewed`() {
        val scopedTable = ORDERS_TABLE.copy(
            columns = listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("owner", "String"),
                SourceColumn("space", "String"),
                SourceColumn("member_id", "String"),
            ),
        )
        val reference = SourceReference("member_id", "crm", "member")
        val allReviewed = scopedTable.columns.map { FieldSensitivity(it.name) }

        fun assertDropRefusesMarkReviewed(dropped: String) {
            catalog.put(scopedTable)
            spec(ORDERS_ID) {
                givenCommands(
                    DraftSource(FakeCatalog.DATABASE, ORDERS),
                    ReviseSource(
                        tenantColumn = "tenant",
                        ownerColumn = "owner",
                        spaceColumn = "space",
                        references = listOf(reference),
                    ),
                    ReviewSourceSensitivity(allReviewed),
                )
                whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
                val withoutColumn = scopedTable.copy(columns = scopedTable.columns.filter { it.name != dropped })
                catalog.put(withoutColumn)
                whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                    expectEvents(
                        SourceTableChanged(
                            "uuid-orders",
                            "MergeTree",
                            withoutColumn.columns,
                            reopened = true,
                            tableReadMode = TableReadMode.DIRECT,
                        ),
                    )
                    expectState { status.assert().isEqualTo(SourceStatus.DRAFT) }
                }
                whenCommand(MarkSourceReviewed, expectedVersion = 5) {
                    expectRejected(SourceRejections.INCOMPLETE) {
                        message.assert().contains("The declared column $dropped is gone.")
                    }
                }
            }
        }

        assertDropRefusesMarkReviewed("owner")
        assertDropRefusesMarkReviewed("space")
        assertDropRefusesMarkReviewed("member_id")
    }

    @Test
    fun `a revision recorded with the former platform key reads as a source with no tenant column declared`() {
        fun revised(key: String) =
            PublishedEvent.of("analytics-catalog.source.SourceRevised", 1, """{"references":[],"$key":true}""")
        spec(ORDERS_ID) {
            drafted()
            givenRecords(revised("tenantless"))
            whenCommand(ReviseSource(tenantless = true)) { expectUnchanged() }
        }
        // Renamed in place before 10.0.0 GA, with no upgrade: the earlier key is not read, so the source is no shared
        // dimension and declares no tenant column either.
        spec(ORDERS_ID) {
            drafted()
            givenRecords(revised("platform"))
            whenCommand(MarkSourceReviewed, expectedVersion = 2) {
                expectRejected(SourceRejections.INCOMPLETE) { message.assert().contains("no tenant column") }
                expectState { tenantless.assert().isFalse() }
            }
        }
    }

    @Test
    fun `an approver should approve a reviewed or adopted source for the datasets, a draft not yet`() = spec(
        ORDERS_ID
    ) {
        drafted()
        whenCommand(ApproveSource, expectedVersion = 1) { expectRejected(SourceRejections.INCOMPLETE) }
        givenCommands(ReviseSource("tenant"))
        val reviewed = listOf("tenant", "owner", "phone", "member_id").map { FieldSensitivity(it) }
        givenCommands(ReviewSourceSensitivity(reviewed))
        whenCommand(MarkSourceReviewed, expectedVersion = 3) { expectEvents(SourceReviewed) }
        whenCommand(ApproveSource, expectedVersion = 4) {
            expectEvents(SourceApproved)
            expectState { approved.assert().isTrue() }
        }
        whenCommand(ApproveSource, expectedVersion = 5) { expectUnchanged() }
        // Back to its draft: approved again once reviewed.
        whenCommand(ReviewSourceSensitivity(listOf(FieldSensitivity("phone", SensitivityLevel.DISPLAY)))) {
            expectState { approved.assert().isFalse() }
        }
        whenCommand(ReviseSource("owner")) { expectState { approved.assert().isFalse() } }
    }

    @Test
    fun `a Wow source review should refuse widening masks or clearing strategies, and allow tightening masks`() =
        spec(STATE_ID) {
            val custom = FieldSensitivity("state.token", SensitivityLevel.DISPLAY, strategy = "com.example.TokenMask")
            catalog.rows += stateRow(sensitive = listOf(PHONE, CARD, custom))
            adopted()
            // Widening keepPrefix or keepSuffix at the same level is refused.
            whenCommand(ReviewSourceSensitivity(listOf(PHONE.copy(keepPrefix = 4)))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            whenCommand(ReviewSourceSensitivity(listOf(PHONE.copy(keepSuffix = 5)))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            whenCommand(ReviewSourceSensitivity(listOf(CARD.copy(keepPrefix = 15)))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            // Raising level while widening mask is refused too.
            val raisedWider = PHONE.copy(level = SensitivityLevel.CONFIDENTIAL, keepPrefix = 6)
            whenCommand(ReviewSourceSensitivity(listOf(raisedWider))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            // Clearing or switching a custom strategy is refused, even at the same or higher level.
            whenCommand(ReviewSourceSensitivity(listOf(custom.copy(strategy = null)))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            whenCommand(ReviewSourceSensitivity(listOf(custom.copy(strategy = null, keepPrefix = 4)))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            whenCommand(ReviewSourceSensitivity(listOf(custom.copy(strategy = "com.example.OtherMask")))) {
                expectRejected(SourceRejections.LOOSENING)
            }
            // Raising level while keeping the same strategy is tightening.
            val tighterCustom = custom.copy(level = SensitivityLevel.CONFIDENTIAL)
            whenCommand(ReviewSourceSensitivity(listOf(tighterCustom))) {
                expectEvents(SourceSensitivityReviewed(listOf(tighterCustom)))
            }
            // Tightening keepPrefix/keepSuffix at the same level is allowed.
            val narrowerPhone = PHONE.copy(keepPrefix = 2, keepSuffix = 2)
            whenCommand(ReviewSourceSensitivity(listOf(narrowerPhone))) {
                expectEvents(SourceSensitivityReviewed(listOf(narrowerPhone)))
            }
            // Adding a custom strategy (full mask in datasets) is tightening when keepPrefix/keepSuffix stay 0.
            val strategyPhone =
                FieldSensitivity(PHONE.path, SensitivityLevel.DISPLAY, strategy = "com.example.PhoneMask")
            whenCommand(ReviewSourceSensitivity(listOf(strategyPhone))) {
                expectEvents(SourceSensitivityReviewed(listOf(strategyPhone)))
            }
            // Tightening a previously unprotected path (absent or level = null) is allowed, then widening is refused.
            val openNote = FieldSensitivity("state.note")
            whenCommand(ReviewSourceSensitivity(listOf(openNote))) {
                expectEvents(SourceSensitivityReviewed(listOf(openNote)))
            }
            val note = FieldSensitivity("state.note", SensitivityLevel.DISPLAY, keepPrefix = 2)
            whenCommand(ReviewSourceSensitivity(listOf(note))) {
                expectEvents(SourceSensitivityReviewed(listOf(note)))
            }
            whenCommand(ReviewSourceSensitivity(listOf(note.copy(keepPrefix = 3)))) {
                expectRejected(SourceRejections.LOOSENING)
            }
        }

    @Test
    fun `a sync should adopt tighter masks at the same level and hold widened or cleared strategies pending`() =
        spec(STATE_ID) {
            val custom =
                FieldSensitivity("state.token", SensitivityLevel.CONFIDENTIAL, strategy = "com.example.TokenMask")
            catalog.rows += stateRow(sensitive = listOf(PHONE, CARD, custom))
            adopted()
            // Tightening a mask at the same level (3/4 -> 1/2) is adopted automatically, with nothing pending.
            val tighterPhone = PHONE.copy(keepPrefix = 1, keepSuffix = 2)
            catalog.rows += stateRow(
                sensitive = listOf(tighterPhone, CARD, custom),
                fingerprint = "tighter-mask",
                writtenAt = "2026-10-19 11:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    sensitivityOf(PHONE.path).assert().isEqualTo(tighterPhone)
                    pending.assert().isEmpty()
                }
            }
            // Widening a mask, incomparable mask, and clearing strategy all hold pending without widening held masks.
            val widerCard = CARD.copy(keepSuffix = 4)
            val mixedPhone = PHONE.copy(keepPrefix = 0, keepSuffix = 3)
            val clearedCustom = custom.copy(strategy = null)
            catalog.rows += stateRow(
                sensitive = listOf(mixedPhone, widerCard, clearedCustom),
                fingerprint = "widened-masks",
                writtenAt = "2026-10-19 12:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    sensitivityOf(CARD.path).assert().isEqualTo(CARD)
                    sensitivityOf(PHONE.path).assert().isEqualTo(PHONE.copy(keepPrefix = 0, keepSuffix = 2))
                    sensitivityOf(custom.path).assert().isEqualTo(custom)
                    pending.assert().containsExactlyInAnyOrder(CARD.path, PHONE.path, custom.path)
                }
            }
            // Another sync with the same widened claims keeps them pending.
            catalog.rows += stateRow(
                sensitive = listOf(mixedPhone, widerCard, clearedCustom),
                fingerprint = "widened-masks-2",
                writtenAt = "2026-10-19 12:30:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    pending.assert().containsExactlyInAnyOrder(CARD.path, PHONE.path, custom.path)
                }
            }
        }

    @Test
    fun `a sync should combine raised level with held mask, adopt added strategies, and apply approved masks`() =
        spec(STATE_ID) {
            val custom =
                FieldSensitivity("state.token", SensitivityLevel.CONFIDENTIAL, strategy = "com.example.TokenMask")
            catalog.rows += stateRow(sensitive = listOf(PHONE, CARD, custom))
            adopted()
            // Raising level while widening mask adopts the higher level without widening the mask, keeping pending.
            val raisedWiderPhone = PHONE.copy(level = SensitivityLevel.CONFIDENTIAL, keepPrefix = 5, keepSuffix = 4)
            val strategyCard = CARD.copy(strategy = "com.example.CardMask")
            catalog.rows += stateRow(
                sensitive = listOf(raisedWiderPhone, strategyCard, custom),
                fingerprint = "raised-and-strategy",
                writtenAt = "2026-10-19 13:00:00.000",
            )
            whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
                expectEventTypes(WowEnrichmentAdopted::class)
                expectState {
                    sensitivityOf(PHONE.path).assert().isEqualTo(
                        PHONE.copy(level = SensitivityLevel.CONFIDENTIAL, keepPrefix = 3, keepSuffix = 4),
                    )
                    sensitivityOf(CARD.path).assert().isEqualTo(strategyCard)
                    pending.assert().containsExactly(PHONE.path)
                }
            }
            // Approving the pending change applies the claimed mask.
            whenCommand(ApproveSensitivityChange(listOf(PHONE.path)), expectedVersion = 2) {
                expectEventTypes(SensitivityChangeApproved::class)
                expectState {
                    sensitivityOf(PHONE.path).assert().isEqualTo(raisedWiderPhone)
                    pending.assert().isEmpty()
                }
            }
            // A non-sensitive analyst review is raised when a Wow row claims protection.
            val openState = FieldSensitivity("state")
            val claimed = FieldSensitivity("state", SensitivityLevel.DISPLAY)
            val (adopted, pendingKeys) = SourceSensitivity.adopt(
                current = listOf(openState),
                previous = emptyList(),
                claimed = listOf(claimed),
                pending = emptyList(),
            )
            adopted.assert().containsExactly(claimed)
            pendingKeys.assert().isEmpty()
        }
}
