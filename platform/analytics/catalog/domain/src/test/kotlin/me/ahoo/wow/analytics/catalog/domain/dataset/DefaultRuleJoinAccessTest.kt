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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/**
 * Verifies row-level owner/space enforcement for joined `access: default` Wow sources, rollups over them,
 * history tables without access columns, analyst tables with owner/space columns, and pre-upgrade recompilation.
 */
class DefaultRuleJoinAccessTest {
    private val ordersId = DatasetFixtures.id("shop__order__state")
    private val invoicesId = DatasetFixtures.id("crm__invoice__state")
    private val historyId = DatasetFixtures.id("crm__invoice__state_events")
    private val analystOwnedId = DatasetFixtures.id("crm_notes")

    private fun defaultWowSource(
        table: String,
        context: String,
        aggregate: String,
        ownership: String = "owner",
        role: String = "state",
        withAccessColumns: Boolean = true,
        extraColumns: List<SourceColumn> = emptyList(),
    ): SourceState = SourceState().apply {
        val base = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
        )
        val accessCols = if (withAccessColumns) {
            listOf(
                SourceColumn("access", "String"),
                SourceColumn("access_owner", "Nullable(String)"),
                SourceColumn("access_space", "Nullable(String)"),
            )
        } else {
            emptyList()
        }
        val attrs = if (withAccessColumns) {
            listOf(SourceAccessAttribute("owner", "string"), SourceAccessAttribute("space", "string"))
        } else {
            emptyList()
        }
        val all = base + accessCols + extraColumns
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = table,
                tableUuid = "uuid-$table",
                tableEngine = "ReplacingMergeTree",
                columns = all,
                enrichment = WowEnrichment(
                    service = "$context-service",
                    context = context,
                    aggregate = aggregate,
                    role = role,
                    ownership = ownership,
                    fingerprint = "fp-$table",
                    writer = "wow_sink",
                    writtenAt = "2026-12-15 00:00:00.000",
                    access = "default",
                    accessAttributes = attrs,
                ),
                tenantColumn = "tenant_id",
                ownerColumn = if (ownership == "owner") "owner_id" else null,
                spaceColumn = "space_id",
                describedColumns = all,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun sources(): Map<String, SourceState> = mapOf(
        ordersId to defaultWowSource(
            table = "shop__order__state",
            context = "shop",
            aggregate = "order",
            extraColumns = listOf(SourceColumn("amount", "Decimal(18, 2)")),
        ),
        invoicesId to defaultWowSource(
            table = "crm__invoice__state",
            context = "crm",
            aggregate = "invoice",
            extraColumns = listOf(
                SourceColumn("order_id", "String"),
                SourceColumn("total", "Decimal(18, 2)"),
            ),
        ),
        historyId to defaultWowSource(
            table = "crm__invoice__state_events",
            context = "crm",
            aggregate = "invoice",
            role = "state_events",
            withAccessColumns = false,
            extraColumns = listOf(SourceColumn("order_id", "String"), SourceColumn("command_type", "String")),
        ),
        analystOwnedId to DatasetFixtures.analyst(
            table = "crm_notes",
            columns = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("owner_id", "String"),
                SourceColumn("order_id", "String"),
                SourceColumn("note", "String"),
            ),
            tenant = "tenant_id",
            owner = "owner_id",
            sensitivity = listOf(
                FieldSensitivity("tenant_id"),
                FieldSensitivity("owner_id"),
                FieldSensitivity("order_id"),
                FieldSensitivity("note"),
            ),
        ),
    )

    @Test
    fun `joined default-rule Wow source emits declarative owner-and-space access source and inlines hidden columns`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId), DatasetSource("i", invoicesId)),
            subject = "o",
            joins = listOf(
                DatasetJoin(
                    alias = "i",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "i.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "i.order_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("invoice_total", from = "i.total"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            definition,
            sources(),
            "shop",
            "order_invoices",
            1
        ) as DatasetCompilation.Compiled
        val artifact = compiled.artifact

        // Subject stays under dataset scope; joined default-rule source gets declarative owner-and-space entry.
        artifact.accessSources.assert().hasSize(1)
        val joined = artifact.accessSources.single()
        joined.alias.assert().isEqualTo("i")
        joined.context.assert().isEqualTo("crm")
        joined.aggregate.assert().isEqualTo("invoice")
        joined.role.assert().isEqualTo(DatasetAccessRole.LEFT)
        joined.accessMode.assert().isEqualTo(JoinAccessMode.MASK_COLUMNS)
        joined.policyMode.assert().isEqualTo("declarative")
        joined.policyRule.assert().isEqualTo("""{"type":"owner-and-space"}""")
        joined.accessColumnPrefix.assert().isEqualTo("__access_i_")
        joined.rawAccessColumn.assert().isEqualTo("__access_i__raw")
        joined.dependentColumns.assert().containsExactly("invoice_total")
        artifact.ddl.assert()
            .contains("`i`.`access` AS `__access_i__raw`")
            .contains("`i`.`access_owner` AS `__access_i_owner`")
            .contains("`i`.`access_space` AS `__access_i_space`")
    }

    @Test
    fun `rollup over default-rule Wow source emits owner-and-space access source with __records`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "inv",
                    sourceId = invoicesId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "inv.tenant_id"),
                        DatasetRollupKey("order_id", "inv.order_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("billed", DatasetRollupFunction.SUM, from = "inv.total")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "inv",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "inv.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "inv.order_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("billed", from = "inv.billed"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            definition,
            sources(),
            "shop",
            "order_billing",
            1
        ) as DatasetCompilation.Compiled
        compiled.artifact.accessSources.assert().hasSize(1)
        compiled.artifact.accessSources.single().policyRule.assert().isEqualTo("""{"type":"owner-and-space"}""")
        compiled.artifact.ddl.assert().contains("`__access_inv__records`")
    }

    private fun leftJoinOnOrder(alias: String, sourceId: String, column: String, from: String): DatasetDefinition =
        DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId), DatasetSource(alias, sourceId)),
            subject = "o",
            joins = listOf(
                DatasetJoin(
                    alias = alias,
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "$alias.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "$alias.order_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn(column, from = from),
            ),
        )

    @Test
    fun `joined history table without access columns and joined analyst table with owner column require REFERENCE_ONLY`() {
        val cases = listOf(
            "order_hist" to leftJoinOnOrder("h", historyId, "command_type", "h.command_type"),
            "order_notes" to leftJoinOnOrder("n", analystOwnedId, "note", "n.note"),
        )
        cases.forEach { (name, definition) ->
            (DatasetCompiler.compile(definition, sources(), "shop", name, 1) is DatasetCompilation.Invalid)
                .assert().isTrue()
            val refOnly = definition.copy(
                joins = listOf(definition.joins.single().copy(accessMode = JoinAccessMode.REFERENCE_ONLY)),
            )
            val compiled = DatasetCompiler.compile(
                refOnly,
                sources(),
                "shop",
                name,
                1,
            ) as DatasetCompilation.Compiled
            compiled.artifact.approvals.any { it is DatasetApproval.PolicyExempted }.assert().isTrue()
        }
    }

    @Test
    fun `pre-upgrade published dataset joining default-rule Wow source stops serving on RecompileDataset`() {
        val definition = leftJoinOnOrder("i", invoicesId, "invoice_total", "i.total")
        val currentSources = sources()
        val compiled = DatasetCompiler.compile(
            definition,
            currentSources,
            "shop",
            "order_invoices",
            1,
        ) as DatasetCompilation.Compiled
        val artifact = compiled.artifact
        // Simulate a dataset published before the upgrade: no accessSources and no hidden __access_* columns.
        val legacyArtifact = artifact.copy(
            accessSources = emptyList(),
            ddl = artifact.ddl.lines().filterNot { "__access_" in it }.joinToString("\n"),
            select = artifact.select.lines().filterNot { "__access_" in it }.joinToString("\n"),
            columns = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("owner_id", "String"),
                SourceColumn("space_id", "String"),
                SourceColumn("order_id", "String"),
                SourceColumn("invoice_total", "Nullable(Decimal(18, 2))"),
            ),
        )
        val warehouse = MemoryDatasetWarehouse()
        warehouse.created["${legacyArtifact.database}.${legacyArtifact.view}"] = legacyArtifact
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { currentSources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = warehouse,
                datasetPolicy = DatasetPolicy(database = "bi"),
            ),
            id = AnalyticsCatalogContext.datasetIdOf("shop", "order_invoices"),
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            given(
                DatasetDrafted("shop", "order_invoices", definition, listOf(ordersId, invoicesId)),
                DatasetPublished(legacyArtifact, definition),
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    serving().assert().isNull()
                }
            }
        }
    }
}
