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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * Protection of computed flat columns on `_state`, map entries (`{key}`), array items and tuple positions (#7468);
 * approvals when filters or join keys read sensitive values (#7469); and refusing the catalog's own aggregate names
 * on draft (#7470).
 */
class DatasetProtectionTest {
    private fun wowSource(
        table: String,
        role: String,
        columns: List<SourceColumn>,
        sensitive: List<FieldSensitivity>,
        references: List<SourceReference> = emptyList(),
        declaredPaths: List<String> = emptyList(),
    ): SourceState = SourceState().apply {
        val claimed = SourceSensitivity.claimed(sensitive, columns)
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = table,
                tableUuid = "uuid-$table",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                enrichment = WowEnrichment(
                    service = "crm-service",
                    context = "crm",
                    aggregate = "member",
                    role = role,
                    ownership = "OWNER",
                    fingerprint = "f-$table",
                    writer = "wow_sink",
                    writtenAt = "t",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                ownerColumn = "owner_id",
                spaceColumn = "space_id",
                references = references,
                sensitivity = claimed,
                claimed = claimed,
                declaredPaths = declaredPaths,
                describedColumns = columns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun memberStateSource(): SourceState = wowSource(
        table = "crm__member__state",
        role = "state",
        columns = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("state", "String"),
            SourceColumn("state_numbers", "Map(String, String)"),
            SourceColumn("phone", "String"),
            SourceColumn("referrerId", "String"),
        ) + DatasetFixtures.ACCESS_COLUMNS,
        sensitive = listOf(
            FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
            FieldSensitivity("phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
            FieldSensitivity("state_numbers", SensitivityLevel.DISPLAY),
            FieldSensitivity("state.cards.{key}", SensitivityLevel.CONFIDENTIAL, keepSuffix = 4),
            FieldSensitivity("state.wallets.{key}.pin", SensitivityLevel.CONFIDENTIAL),
            FieldSensitivity("state.notes", SensitivityLevel.DISPLAY),
            FieldSensitivity("state.items.number", SensitivityLevel.CONFIDENTIAL),
            FieldSensitivity("state.main.code", SensitivityLevel.CONFIDENTIAL),
        ),
        references = listOf(
            SourceReference("state.referrerId", "crm", "member"),
            SourceReference("referrerId", "crm", "member"),
            SourceReference("state.linked.{key}", "shop", "order"),
        ),
        declaredPaths = listOf(
            "state.phone",
            "state.referrerId",
            "state.cards",
            "state.cards.{key}",
            "state.wallets",
            "state.wallets.{key}",
            "state.wallets.{key}.pin",
            "state.wallets.{key}.label",
            "state.linked",
            "state.linked.{key}",
            "state.notes",
            "state.items",
            "state.items.number",
            "state.main",
            "state.main.code",
        ),
    )

    private fun memberEventsSource(): SourceState = wowSource(
        table = "crm__member__events",
        role = "events",
        columns = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("body", "String"),
        ),
        sensitive = listOf(
            FieldSensitivity("body.cards.{key}", SensitivityLevel.CONFIDENTIAL, event = "CardAdded", revision = 1),
        ),
        declaredPaths = listOf("body.cards", "body.cards.{key}", "body.phone"),
    )

    private fun bound(definition: DatasetDefinition, sources: Map<String, SourceState?>): BoundDataset =
        (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset

    @Test
    fun `computed flat columns of _state, state_numbers, map entries, arrays and tuple positions should keep their protection`() {
        val stateId = DatasetFixtures.id("crm__member__state")
        val stateDataset = bound(
            DatasetDefinition(
                sources = listOf(DatasetSource("m", stateId)),
                subject = "m",
                columns = listOf(
                    DatasetColumn("flat_phone", from = "m.phone"),
                    DatasetColumn("json_phone", from = "m.state.phone"),
                    DatasetColumn("numbers", from = "m.state_numbers"),
                    DatasetColumn("flat_ref", from = "m.referrerId"),
                    DatasetColumn("visa_card", from = "m.state.cards.visa"),
                    DatasetColumn("cards_whole", from = "m.state.cards"),
                    DatasetColumn("wallet_pin", from = "m.state.wallets.primary.pin"),
                    DatasetColumn("wallet_dot_key_pin", from = "m.state.wallets.`a.b`.pin"),
                    DatasetColumn("wallet_whole", from = "m.state.wallets.primary"),
                    DatasetColumn("wallet_label", from = "m.state.wallets.primary.label"),
                    DatasetColumn("linked_order", from = "m.state.linked.first"),
                    DatasetColumn("notes", from = "m.state.notes"),
                    DatasetColumn("item_number", from = "m.state.items.number"),
                    DatasetColumn("items_whole", from = "m.state.items"),
                    DatasetColumn("tuple_code", from = "m.state.main.code"),
                    DatasetColumn("tuple_whole", from = "m.state.main"),
                ),
            ),
            mapOf(stateId to memberStateSource()),
        )
        val byName = stateDataset.columns.associateBy { it.name }
        val confidential = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
        byName.getValue("flat_phone").sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4))
        byName.getValue("flat_phone").sensitivity.assert().isEqualTo(byName.getValue("json_phone").sensitivity)
        // A map is no text: a mask of its text would tell how much it holds.
        byName.getValue("numbers").sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, redact = true))
        byName.getValue("flat_ref").reference.assert().isEqualTo(DatasetReference("crm", "member"))
        // Map entry keeps the map values' level and mask; map container takes full mask; sibling field stays open.
        byName.getValue("visa_card").sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepSuffix = 4))
        byName.getValue("cards_whole").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("wallet_pin").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("wallet_dot_key_pin").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("wallet_whole").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("wallet_label").sensitivity.assert().isNull()
        byName.getValue("linked_order").reference.assert().isEqualTo(DatasetReference("shop", "order"))
        // Array items and tuple positions.
        byName.getValue("notes").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
        byName.getValue("item_number").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("items_whole").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("tuple_code").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("tuple_whole").sensitivity.assert().isEqualTo(confidential)
        stateDataset.approvals.assert().isEmpty()
    }

    @Test
    fun `a map entry inside _events body should keep the map values' protection`() {
        val eventsId = DatasetFixtures.id("crm__member__events")
        val eventsDataset = bound(
            DatasetDefinition(
                sources = listOf(DatasetSource("e", eventsId)),
                subject = "e",
                columns = listOf(DatasetColumn("visa", from = "e.body.cards.visa")),
            ),
            mapOf(eventsId to memberEventsSource()),
        )
        eventsDataset.columns.single().sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    /** A source of the member whose columns' names hold a dot, as a flat column's does whose property's name does. */
    private fun dottedColumnsSource(): SourceState = wowSource(
        table = "crm__member__state_flat",
        role = "state_flat",
        columns = listOf("tenant_id", "card.cvv", "card.holder", "card.extra").map { SourceColumn(it, "String") },
        sensitive = listOf(
            FieldSensitivity("card.cvv", SensitivityLevel.CONFIDENTIAL),
            FieldSensitivity("card.extra.phone", SensitivityLevel.DISPLAY, keepSuffix = 4),
        ),
        references = listOf(SourceReference("card.holder", "crm", "member")),
        declaredPaths = listOf("card.extra.phone", "card.extra.zip"),
    )

    private fun ofDottedColumns(vararg columns: DatasetColumn, filters: List<String> = emptyList()): BoundDataset {
        val id = DatasetFixtures.id("crm__member__state_flat")
        val sources = listOf(DatasetSource("m", id))
        return bound(
            DatasetDefinition(sources, "m", columns.asList(), filters = filters),
            mapOf(id to dottedColumnsSource())
        )
    }

    @Test
    fun `a column whose name holds a dot should keep its mark and its reference`() {
        val dataset = ofDottedColumns(
            DatasetColumn("cvv", from = "m.`card.cvv`"),
            DatasetColumn("cvv_length", expression = "length(m.`card.cvv`)"),
            DatasetColumn("holder", from = "m.`card.holder`"),
            filters = listOf("startsWith(m.`card.cvv`, '1')"),
        )
        val confidential = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
        dataset.columns.associate { it.name to it.sensitivity }.assert()
            .isEqualTo(mapOf("cvv" to confidential, "cvv_length" to confidential.copy(redact = true), "holder" to null))
        dataset.columns.last().reference.assert().isEqualTo(DatasetReference("crm", "member"))
        dataset.approvals.assert().containsExactly(
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.COLUMN,
                name = "cvv_length",
                values = listOf(DatasetSensitiveValue("m.`card.cvv`", SensitivityLevel.CONFIDENTIAL)),
            ),
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.FILTER,
                name = "1",
                values = listOf(DatasetSensitiveValue("m.`card.cvv`", SensitivityLevel.CONFIDENTIAL)),
            ),
        )
    }

    @Test
    fun `a value inside a column whose name holds a dot should keep its mark`() {
        val dataset = ofDottedColumns(
            DatasetColumn("extra", from = "m.`card.extra`"),
            DatasetColumn("phone", from = "m.`card.extra`.phone"),
            DatasetColumn("zip", from = "m.`card.extra`.zip"),
        )
        dataset.columns.associate { it.name to it.sensitivity }.assert().isEqualTo(
            mapOf(
                "extra" to DatasetSensitivity(SensitivityLevel.DISPLAY),
                "phone" to DatasetSensitivity(SensitivityLevel.DISPLAY, keepSuffix = 4),
                "zip" to null,
            ),
        )
    }

    @Test
    fun `an analyst's review of a column whose name holds a dot should protect it`() {
        // A field of a `Nested` column is a column of its own, named by both.
        val id = DatasetFixtures.id("parcels")
        val source = DatasetFixtures.analyst(
            "parcels",
            listOf(SourceColumn("tenant", "String"), SourceColumn("items.phone", "Array(String)")),
            sensitivity = listOf(FieldSensitivity("items.phone", SensitivityLevel.CONFIDENTIAL)),
        )
        val phones = DatasetColumn("phones", from = "p.`items.phone`")
        val definition = DatasetDefinition(listOf(DatasetSource("p", id)), "p", listOf(phones))
        bound(definition, mapOf(id to source)).columns.single().sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, redact = true))
    }

    @Test
    fun `a value that is not text should be redacted unless it keeps characters, and one inside a JSON text by its type`() {
        val id = DatasetFixtures.id("accounts")
        val types = mapOf(
            "tenant" to "String",
            "vip" to "Bool",
            "level" to "Nullable(Int32)",
            "balance" to "Decimal(18, 2)",
            "born" to "Date",
            "name" to "LowCardinality(Nullable(String))",
            "code" to "FixedString(8)",
        )
        val source = DatasetFixtures.analyst(
            "accounts",
            types.map { (name, type) -> SourceColumn(name, type) },
            tenant = "tenant",
            sensitivity = (types.keys - "tenant").map { FieldSensitivity(it, SensitivityLevel.DISPLAY) },
        )
        val shown = (types.keys - "tenant").map { DatasetColumn(it, from = "a.$it") } +
            DatasetColumn("balance_end", from = "a.balance", sensitivity = DatasetSensitivity(SensitivityLevel.DISPLAY, 0, 2)) +
            DatasetColumn("vip_text", expression = "toString(a.vip)")
        val columns = bound(DatasetDefinition(listOf(DatasetSource("a", id)), "a", shown), mapOf(id to source)).columns
        columns.filter { it.sensitivity!!.redact }.map { it.name }.assert()
            .containsExactly("vip", "level", "balance", "born", "vip_text")
        columns.map { it.sensitivity!!.level }.distinct().assert().containsExactly(SensitivityLevel.DISPLAY)
    }

    @Test
    fun `filters and join keys reading sensitive values should require an approver`() {
        fun read(use: DatasetReadUse, name: String, vararg values: Pair<String, SensitivityLevel>) =
            DatasetApproval.SensitiveRead(use, name, values = values.map { DatasetSensitiveValue(it.first, it.second) })
        val stateId = DatasetFixtures.id("crm__member__state")
        val sources = SOURCES + (stateId to memberStateSource())

        // Filter on a CONFIDENTIAL JSON field and a map entry.
        val filtered = bound(
            DatasetFixtures.MEMBERS_RESTRICTED.copy(
                filters = listOf("startsWith(m.state.card.number, '4111')", "o.phone = '13800001111'"),
            ),
            sources,
        )
        filtered.approvals.assert().containsExactly(
            read(DatasetReadUse.FILTER, "1", "m.state.card.number" to SensitivityLevel.CONFIDENTIAL),
            read(DatasetReadUse.FILTER, "2", "o.phone" to SensitivityLevel.DISPLAY),
        )

        // Filter on a map entry inside _state.
        val mapFilter = bound(
            DatasetDefinition(
                sources = listOf(DatasetSource("m", stateId)),
                subject = "m",
                columns = listOf(DatasetColumn("id", from = "m.aggregate_id")),
                filters = listOf("startsWith(m.state.cards.visa, '4')"),
            ),
            sources,
        )
        mapFilter.approvals.single().assert()
            .isEqualTo(read(DatasetReadUse.FILTER, "1", "m.state.cards.visa" to SensitivityLevel.CONFIDENTIAL))

        // Join keyed on a sensitive column (flat column on _state paired with analyst's sensitive phone).
        val joined = bound(
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_ID), DatasetSource("m", stateId)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        "m",
                        on = listOf(
                            DatasetJoinKey("o.tenant", "m.tenant_id"),
                            DatasetJoinKey("o.phone", "m.phone"),
                        ),
                    ),
                ),
                columns = listOf(DatasetColumn("amount", from = "o.amount")),
            ),
            sources,
        )
        joined.approvals.single().assert().isEqualTo(
            read(
                DatasetReadUse.JOIN_KEY,
                "m",
                "o.phone" to SensitivityLevel.DISPLAY,
                "m.phone" to SensitivityLevel.DISPLAY,
            ),
        )
    }

    @Test
    fun `sensitive identity or eventTime should be refused and mask widening should ask approval`() {
        val sensitiveIdentity = DatasetBinder.bind(
            DatasetFixtures.MEMBERS_RESTRICTED.copy(identity = "phone", eventTime = "member_phone"),
            SOURCES,
        ) as DatasetBinder.Result.Invalid
        sensitiveIdentity.problems.assert().containsExactly(
            "The identity column phone cannot be sensitive.",
            "The eventTime column member_phone cannot be sensitive.",
        )
        val widened = bound(
            DEFINITION.copy(
                columns = DEFINITION.columns + DatasetColumn(
                    "wide_card",
                    from = "m.state.card.number",
                    sensitivity = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepPrefix = 12),
                ),
            ),
            SOURCES,
        )
        widened.approvals.single().assert().isEqualTo(
            DatasetApproval.ProtectionLowered(
                column = "wide_card",
                given = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepPrefix = 12),
                lineage = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL),
            ),
        )
    }

    @Test
    fun `overlapping or disagreeing top-level marks should fall back to a full mask`() {
        val stateId = DatasetFixtures.id("crm__member__state")
        val overlap = wowSource(
            table = "crm__member__state",
            role = "state",
            columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("state", "String")),
            sensitive = listOf(
                FieldSensitivity("state.cards.{key}", SensitivityLevel.CONFIDENTIAL, keepSuffix = 4),
                FieldSensitivity("state.cards.{key}.cvv", SensitivityLevel.CONFIDENTIAL),
            ),
            declaredPaths = listOf("state.cards", "state.cards.{key}", "state.cards.{key}.cvv"),
        )
        val eventsId = DatasetFixtures.id("crm__member__events")
        val multiRevision = wowSource(
            table = "crm__member__events",
            role = "events",
            columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("body", "String")),
            sensitive = listOf(
                FieldSensitivity(
                    path = "body.phone",
                    level = SensitivityLevel.CONFIDENTIAL,
                    keepPrefix = 3,
                    event = "E",
                    revision = 1,
                ),
                FieldSensitivity("body.phone", SensitivityLevel.CONFIDENTIAL, event = "E", revision = 2),
            ),
            declaredPaths = listOf("body.phone"),
        )
        val overlapped = bound(
            DatasetDefinition(
                sources = listOf(DatasetSource("m", stateId)),
                subject = "m",
                columns = listOf(DatasetColumn("card", from = "m.state.cards.visa")),
            ),
            mapOf(stateId to overlap),
        )
        overlapped.columns.single().sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        val multi = bound(
            DatasetDefinition(
                sources = listOf(DatasetSource("e", eventsId)),
                subject = "e",
                columns = listOf(DatasetColumn("phone", from = "e.body.phone")),
            ),
            mapOf(eventsId to multiRevision),
        )
        multi.columns.single().sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    private fun datasetSpec(
        id: String,
        catalog: Map<String, SourceState?>,
        block: AggregateSpec<DatasetState>.() -> Unit,
    ) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = KnownAggregates { _, _ -> false },
            datasetWarehouse = MemoryDatasetWarehouse(),
            datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `narrowing an approved sensitive filter should ask an approver again`() {
        val restricted = DEFINITION.copy(
            joins = DEFINITION.joins.map {
                if (it.alias == "m") {
                    it.copy(accessMode = me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode.RESTRICT)
                } else {
                    it
                }
            },
        )
        val probe = restricted.copy(filters = listOf("startsWith(m.state.card.number, '41')"))
        datasetSpec("shop.probe", SOURCES) {
            whenCommand(DraftDataset("shop", "probe", probe)) { expectEventTypes(DatasetDrafted::class) }
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState {
                    requestReasons.single().assert().isEqualTo(
                        DatasetApproval.SensitiveRead(
                            use = DatasetReadUse.FILTER,
                            name = "1",
                            values = listOf(
                                DatasetSensitiveValue("m.state.card.number", SensitivityLevel.CONFIDENTIAL),
                            ),
                        ),
                    )
                }
            }
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            val narrower = restricted.copy(filters = listOf("startsWith(m.state.card.number, '411')"))
            givenCommands(ReviseDataset(narrower))
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState { requested.assert().isEqualTo(narrower) }
            }
        }
    }

    @Test
    fun `tightening an approved filter or join column from DISPLAY to CONFIDENTIAL should need revision on recompile`() {
        val catalog = SOURCES.toMutableMap<String, SourceState?>()
        val byRegion = DEFINITION.copy(
            columns = listOf(DatasetColumn("order_id", from = "o.member_id")),
            filters = listOf("r.name = 'North'"),
            identity = "order_id",
            eventTime = null,
        )
        catalog[REGIONS_ID] = DatasetFixtures.analyst(
            "regions",
            DatasetFixtures.REGIONS.columns,
            sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name", SensitivityLevel.DISPLAY)),
            tenantless = true,
        )
        datasetSpec("shop.by_region", catalog) {
            givenCommands(DraftDataset("shop", "by_region", byRegion), PublishDataset)
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
            catalog[REGIONS_ID] = DatasetFixtures.analyst(
                "regions",
                DatasetFixtures.REGIONS.columns,
                sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name", SensitivityLevel.CONFIDENTIAL)),
                tenantless = true,
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    problems.single().assert()
                        .contains("The filter 1 reads the sensitive values [r.name (CONFIDENTIAL)]")
                        .contains("takes an approver")
                }
            }
        }
    }

    @Test
    fun `drafting a dataset named after one of the catalog's own aggregates should be refused`() {
        val warehouse = MemoryDatasetWarehouse()
        val policy = DatasetPolicy(database = "bi", retention = 7.days)
        fun spec(id: String, block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { SOURCES[it] },
                // Even when KnownAggregates knows nothing (no Wow source of the catalog itself).
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = warehouse,
                datasetPolicy = policy,
            ),
            id = id,
            tenantId = AnalyticsCatalogContext.TENANT_ID,
            block = block,
        )

        spec("analytics-catalog.dataset") {
            whenCommand(DraftDataset("analytics-catalog", "dataset", DEFINITION)) {
                expectRejected(DatasetRejections.NAME_TAKEN) {
                    message.assert().contains("dataset is an aggregate of analytics-catalog")
                }
            }
        }
        spec("analytics-catalog.source") {
            whenCommand(DraftDataset("analytics-catalog", "source", DEFINITION)) {
                expectRejected(DatasetRejections.NAME_TAKEN) {
                    message.assert().contains("source is an aggregate of analytics-catalog")
                }
            }
        }
    }

    private fun displayPhoneState(tightenWholeTo: SensitivityLevel? = null): SourceState = wowSource(
        table = "crm__member__state",
        role = "state",
        columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("state", "String")),
        sensitive = listOf(
            FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
        ),
        declaredPaths = listOf("state.phone", "state.nickname"),
    ).apply {
        if (tightenWholeTo != null) {
            onSourcing(SourceSensitivityReviewed(listOf(FieldSensitivity("state", tightenWholeTo))))
        }
    }

    @Test
    fun `tightening a Wow source's whole JSON column via ReviewSourceSensitivity should protect every sub-path`() {
        val stateId = DatasetFixtures.id("crm__member__state")
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(
                DatasetColumn("nickname", from = "m.state.nickname"),
                DatasetColumn("phone", from = "m.state.phone"),
                DatasetColumn("state", from = "m.state"),
            ),
            filters = listOf("m.state.nickname = 'alice'"),
        )
        // Before tightening: synthetic rollup on `state` (DISPLAY) does not mark unrelated sub-path `nickname`.
        val before = bound(definition, mapOf(stateId to displayPhoneState()))
        before.columns.associateBy { it.name }.let { byName ->
            byName.getValue("nickname").sensitivity.assert().isNull()
            byName.getValue("phone").sensitivity.assert()
                .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4))
            byName.getValue("state").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
        }
        before.approvals.assert().isEmpty()

        // Reviewer tightens `state` to CONFIDENTIAL: every sub-path inherits CONFIDENTIAL and filters ask approval.
        val tightened = displayPhoneState(tightenWholeTo = SensitivityLevel.CONFIDENTIAL)
        val after = bound(definition, mapOf(stateId to tightened))
        val confidential = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
        after.columns.associateBy { it.name }.let { byName ->
            byName.getValue("nickname").sensitivity.assert().isEqualTo(confidential)
            byName.getValue("phone").sensitivity.assert().isEqualTo(confidential)
            byName.getValue("state").sensitivity.assert().isEqualTo(confidential)
        }
        after.approvals.single().assert().isEqualTo(
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.FILTER,
                name = "1",
                values = listOf(DatasetSensitiveValue("m.state.nickname", SensitivityLevel.CONFIDENTIAL)),
            ),
        )

        // End-to-end recompilation: a published dataset filtering on `m.state.nickname` moves to NEEDS_REVISION.
        val catalog = mutableMapOf<String, SourceState?>(stateId to displayPhoneState())
        datasetSpec("crm.nicknames", catalog) {
            givenCommands(DraftDataset("crm", "nicknames", definition), PublishDataset)
            catalog[stateId] = tightened
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    problems.first().assert()
                        .contains("The filter 1 reads the sensitive values [m.state.nickname (CONFIDENTIAL)]")
                        .contains("takes an approver")
                    problems.assert().contains("The field phone is more protected now.")
                    serving().assert().isNull()
                }
            }
        }
    }
}
