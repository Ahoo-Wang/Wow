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
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetLineage
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

internal class SourceCatalogSyncCoverageTest {
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))

    private fun wowState(
        columns: List<SourceColumn> = STATE_TABLE.columns,
        describedColumns: List<SourceColumn> = columns,
        ownerColumn: String? = "owner_id",
        spaceColumn: String? = "space_id",
        access: String = "default",
    ): SourceState = SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = STATE,
                tableUuid = STATE_TABLE.uuid,
                tableEngine = STATE_TABLE.tableEngine,
                columns = columns,
                enrichment = WowEnrichment(
                    service = "shop-service",
                    context = "shop",
                    aggregate = "order",
                    role = "state",
                    ownership = "OWNER",
                    fingerprint = "fp-r1",
                    writer = SourceFixtures.SINK,
                    writtenAt = "2026-10-19 10:00:00.000",
                    access = access,
                    accessAttributes = if (access == "policy") {
                        listOf(SourceAccessAttribute("dept", "string"))
                    } else {
                        emptyList()
                    },
                ),
                tenantColumn = "tenant_id",
                ownerColumn = ownerColumn,
                spaceColumn = spaceColumn,
                describedColumns = describedColumns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    @Test
    fun `DatasetLineage covers missing columns, type mismatches, scope problems, and unlisted access column checks`() {
        val analyst = SourceState().apply {
            onSourcing(
                SourceDrafted(
                    FakeCatalog.CONNECTION,
                    "clickhouse",
                    FakeCatalog.DATABASE,
                    "orders",
                    "u-1",
                    "MergeTree",
                    listOf(SourceColumn("tenant_id", "String")),
                    TableReadMode.DIRECT,
                ),
            )
        }
        DatasetLineage.isDescribed(analyst, "tenant_id").assert().isTrue()
        DatasetLineage.scopeProblems(analyst).assert().isEmpty()

        val cols = STATE_TABLE.columns + listOf(
            SourceColumn("access", "String"),
            SourceColumn("access_dept", "Nullable(String)"),
            SourceColumn("extra", "String"),
        )
        val partial = wowState(
            columns = cols,
            describedColumns = listOf(SourceColumn("tenant_id", "Int64"), SourceColumn("id", "String")),
        )
        DatasetLineage.isDescribed(partial, "does_not_exist").assert().isFalse()
        DatasetLineage.isDescribed(partial, "tenant_id").assert().isFalse()
        DatasetLineage.isDescribed(partial, "id").assert().isTrue()

        DatasetLineage.scopeProblems(partial).assert().hasSize(3)
        DatasetLineage.hasDescribedAccessColumns(partial, listOf("access_dept")).assert().isFalse()
        DatasetLineage.accessColumnProblem("src", partial, "shop.order", listOf("access_dept"))
            .assert().contains("access, access_dept")

        val noAccessCol = wowState(columns = STATE_TABLE.columns, describedColumns = STATE_TABLE.columns)
        DatasetLineage.hasDescribedAccessColumns(noAccessCol, listOf("access_dept")).assert().isFalse()
        DatasetLineage.accessColumnProblem("src", noAccessCol, "shop.order", listOf("access_dept"))
            .assert().contains("physical columns access, access_dept")

        DatasetLineage.problem(partial, DatasetExpression.Ref("o", "extra"))
            .assert().contains("extra is not listed by the adopted wow_catalog row of shop.order")
    }

    @Test
    fun `SourceCatalogSync activeRuleConflicts and refusedTightening cover guard branches and verdict kinds`() {
        val state = wowState(access = "default")
        val table = STATE_TABLE
        val r1 = stateRow(fingerprint = "fp-r1", writtenAt = "2026-10-19 10:00:00.000", access = "default")
        val r2Policy = stateRow(fingerprint = "fp-r2", writtenAt = "2026-10-19 10:05:00.000", access = "policy")
        val refusedPolicy = stateRow(
            fingerprint = "fp-ref",
            writtenAt = "2026-10-19 10:05:00.000",
            sensitive = listOf(FieldSensitivity("state.phone", SensitivityLevel.CONFIDENTIAL)),
            access = "policy",
        ).copy(columns = table.columns + SourceColumn("missing_col", "String"))

        SourceCatalogSync.activeRuleConflicts(SourceState(), table, listOf(r1), writers).assert().isEmpty()
        SourceCatalogSync.activeRuleConflicts(state, null, listOf(r1), writers).assert().isEmpty()
        val otherUuidTable = table.copy(uuid = "uuid-other")
        SourceCatalogSync.activeRuleConflicts(state, otherUuidTable, listOf(r1), writers).assert().isEmpty()
        SourceCatalogSync.activeRuleConflicts(state, table, emptyList(), writers).assert().isEmpty()

        // Trusted verdict with both a live conflicting trusted row and a live conflicting refused row.
        SourceCatalogSync.activeRuleConflicts(state, table, listOf(r1, r2Policy, refusedPolicy), writers)
            .assert().hasSize(2)

        // Refused verdict with a live conflicting refused row.
        SourceCatalogSync.activeRuleConflicts(state, table, listOf(refusedPolicy), writers)
            .assert().hasSize(1)

        // refusedTightening on analyst state and on a recreated table UUID (current == null).
        val refusedVerdict = CatalogTrust.evaluate(table, listOf(refusedPolicy), writers)
        SourceCatalogSync.refusedTightening(SourceState(), table, refusedVerdict).assert()
            .isEqualTo(emptyList<String>() to emptyList<FieldSensitivity>())

        val recreated = table.copy(uuid = "uuid-recreated")
        val recreatedRows = listOf(refusedPolicy.copy(tableUuid = recreated.uuid))
        val recreatedRefused = CatalogTrust.evaluate(recreated, recreatedRows, writers)
        val (conflicts, tightened) = SourceCatalogSync.refusedTightening(state, recreated, recreatedRefused)
        conflicts.assert().isEmpty()
        tightened.assert().isNotEmpty()

        // CatalogTrust.parseWrittenAt handles blank, ISO-8601, and invalid inputs.
        CatalogTrust.parseWrittenAt("").assert().isNull()
        CatalogTrust.parseWrittenAt("2026-10-19T10:00:00Z").assert().isNotNull()
        CatalogTrust.parseWrittenAt("not-a-timestamp").assert().isNull()
    }
}
