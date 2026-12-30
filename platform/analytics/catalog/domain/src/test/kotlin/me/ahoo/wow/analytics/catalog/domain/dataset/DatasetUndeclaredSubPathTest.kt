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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * Undeclared sub-paths of a Wow source's JSON document column are refused at bind time (#7829): ClickHouse holds the
 * state and event JSON as stored, so any path the source's schema does not declare in `wow_catalog.declared_paths`
 * cannot be verified safe — including #7819's mismatched map shape, runtime subclass properties, open objects' nested
 * keys, newer nodes' fields, and legacy `wow_catalog` rows without `declared_paths`.
 */
class DatasetUndeclaredSubPathTest {
    private val stateId = DatasetFixtures.id("crm__member__state")
    private val eventsId = DatasetFixtures.id("crm__member__events")

    private fun wowState(
        sensitive: List<FieldSensitivity> = listOf(
            FieldSensitivity("state.cards.{key}.card.number", SensitivityLevel.CONFIDENTIAL),
            FieldSensitivity("state.wallets.{key}.pin", SensitivityLevel.CONFIDENTIAL),
            FieldSensitivity("state.items.number", SensitivityLevel.CONFIDENTIAL),
        ),
        declaredPaths: List<String> = listOf(
            "state.nickname",
            "state.a",
            "state.a.b",
            "state.cards",
            "state.cards.{key}",
            "state.cards.{key}.card",
            "state.cards.{key}.card.number",
            "state.wallets",
            "state.wallets.{key}",
            "state.wallets.{key}.label",
            "state.wallets.{key}.pin",
            "state.items",
            "state.items.number",
        ),
    ): SourceState = SourceState().apply {
        val columns = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("state", "String"),
        )
        val claimed = SourceSensitivity.claimed(sensitive, columns)
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "crm__member__state",
                tableUuid = "uuid-member-state",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                enrichment = WowEnrichment(
                    service = "crm-service",
                    context = "crm",
                    aggregate = "member",
                    role = "state",
                    ownership = "OWNER",
                    fingerprint = "f-state",
                    writer = "wow_sink",
                    writtenAt = "t",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                ownerColumn = "owner_id",
                spaceColumn = "space_id",
                sensitivity = claimed,
                claimed = claimed,
                declaredPaths = declaredPaths,
                describedColumns = columns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun invalid(definition: DatasetDefinition, sources: Map<String, SourceState?>): List<String> =
        (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Invalid).problems

    private fun bound(definition: DatasetDefinition, sources: Map<String, SourceState?>): BoundDataset =
        (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset

    @Test
    fun `map shape mismatch (#7819) and undeclared properties should be refused in columns, expressions and filters`() {
        val sources = mapOf(stateId to wowState())
        // #7819 shape: schema declares state.cards.{key}.card.number, stored value at state.cards.k.number.
        val mismatchedColumn = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(DatasetColumn("leaked", from = "m.state.cards.k.number")),
        )
        invalid(mismatchedColumn, sources).single().assert()
            .contains("state.cards.k.number is not declared by the schema of crm.member")

        // Runtime subclass / newer node property in column, computed expression, and filter.
        val undeclaredAll = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(
                DatasetColumn("subclass_secret", from = "m.state.secret"),
                DatasetColumn("computed_secret", expression = "lower(m.state.wallets.primary.secret)"),
            ),
            filters = listOf("m.state.newerField = 'x'"),
        )
        val problems = invalid(undeclaredAll, sources)
        problems.assert().hasSize(3)
        problems[0].assert().contains("state.secret is not declared by the schema of crm.member")
        problems[1].assert().contains("state.wallets.primary.secret is not declared by the schema of crm.member")
        problems[2].assert().contains("state.newerField is not declared by the schema of crm.member")

        // Quoted dotted name without a map wildcard, and quoted array index segment, are both refused.
        val tricky = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(
                DatasetColumn("dotted", from = "m.state.`a.b`"),
                DatasetColumn("indexed", from = "m.state.items.`0`.number"),
            ),
        )
        invalid(tricky, sources).assert().hasSize(2)
    }

    @Test
    fun `declared map container, declared sensitive field, and declared non-sensitive siblings should bind`() {
        val sources = mapOf(stateId to wowState())
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(
                DatasetColumn("nickname", from = "m.state.nickname"),
                DatasetColumn("wallet_label", from = "m.state.wallets.primary.label"),
                DatasetColumn("wallet_dotted_label", from = "m.state.wallets.`a.b`.label"),
                DatasetColumn("card_entry", from = "m.state.cards.k"),
                DatasetColumn("card_number", from = "m.state.cards.k.card.number"),
            ),
        )
        val byName = bound(definition, sources).columns.associateBy { it.name }
        val confidential = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL)
        byName.getValue("nickname").sensitivity.assert().isNull()
        byName.getValue("wallet_label").sensitivity.assert().isNull()
        byName.getValue("wallet_dotted_label").sensitivity.assert().isNull()
        byName.getValue("card_entry").sensitivity.assert().isEqualTo(confidential)
        byName.getValue("card_number").sensitivity.assert().isEqualTo(confidential)
    }

    @Test
    fun `a legacy Wow source without declaredPaths should refuse all sub-paths while keeping whole column binding`() {
        val legacy = wowState(declaredPaths = emptyList())
        val sources = mapOf(stateId to legacy)
        val subPath = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(DatasetColumn("nickname", from = "m.state.nickname")),
        )
        invalid(subPath, sources).single().assert()
            .contains("state.nickname is not declared by the schema of crm.member")

        // The whole column still binds and inherits the column-level sensitive rollup.
        val whole = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(DatasetColumn("raw", from = "m.state")),
        )
        bound(whole, sources).columns.single().sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    @Test
    fun `removing a declared path or losing wow_catalog enrichment should mark a published dataset needs revision`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("m", stateId)),
            subject = "m",
            columns = listOf(DatasetColumn("nickname", from = "m.state.nickname")),
        )
        val catalog = mutableMapOf<String, SourceState?>(stateId to wowState())
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "crm.nicknames",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("crm", "nicknames", definition), PublishDataset)
            // Schema drops `nickname` on a new wow_catalog row.
            catalog[stateId] = wowState(declaredPaths = listOf("state.wallets"))
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    problems.single().assert().contains("state.nickname is not declared by the schema of crm.member")
                }
            }
        }

        // Losing trusted wow_catalog enrichment clears declaredPaths and fails closed.
        val lost = wowState().apply { onSourcing(WowEnrichmentLost(emptyList())) }
        lost.declaredPaths.assert().isEmpty()
        invalid(definition, mapOf(stateId to lost)).single().assert()
            .contains("state.nickname is not declared by the schema of crm.member")
    }

    @Test
    fun `an analyst source with a reviewed JSON column should still bind sub-paths with its column sensitivity`() {
        val analystId = DatasetFixtures.id("external_events")
        val analyst = DatasetFixtures.analyst(
            "external_events",
            listOf(SourceColumn("tenant", "String"), SourceColumn("doc", "JSON")),
            tenant = "tenant",
            sensitivity = listOf(
                FieldSensitivity("tenant"),
                FieldSensitivity("doc", SensitivityLevel.DISPLAY),
            ),
        )
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("e", analystId)),
            subject = "e",
            columns = listOf(DatasetColumn("city", from = "e.doc.address.city")),
        )
        // A value of a JSON column may be of any type, and one that is no text is shown as none.
        bound(definition, mapOf(analystId to analyst)).columns.single().sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, redact = true))
    }

    @Test
    fun `an events table should refuse undeclared body sub-paths`() {
        val events = SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = FakeCatalog.DATABASE,
                    table = "crm__member__events",
                    tableUuid = "uuid-events",
                    tableEngine = "ReplacingMergeTree",
                    columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("body", "String")),
                    enrichment = WowEnrichment(
                        service = "crm-service",
                        context = "crm",
                        aggregate = "member",
                        role = "events",
                        ownership = "OWNER",
                        fingerprint = "f-events",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = "default",
                    ),
                    tenantColumn = "tenant_id",
                    declaredPaths = listOf("body.command", "body.sku"),
                    describedColumns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("body", "String")),
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
        val sources = mapOf(eventsId to events)
        val allowed = DatasetDefinition(
            sources = listOf(DatasetSource("e", eventsId)),
            subject = "e",
            columns = listOf(DatasetColumn("sku", from = "e.body.sku")),
        )
        bound(allowed, sources).columns.single().sensitivity.assert().isNull()

        val refused = DatasetDefinition(
            sources = listOf(DatasetSource("e", eventsId)),
            subject = "e",
            columns = listOf(DatasetColumn("secret", from = "e.body.secret")),
        )
        invalid(refused, sources).single().assert()
            .contains("body.secret is not declared by the schema of crm.member")
    }
}
