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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import org.junit.jupiter.api.Test

/** Verifies rollup integer SUM widening and nullable JSON string extraction. */
class DatasetRollupAndJsonRegressionTest {
    private val ledgerSource = DatasetFixtures.analyst(
        "ledger",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("order_id", "String"),
            SourceColumn("cents", "Int64"),
            SourceColumn("units", "UInt64"),
        ),
        tenant = "tenant",
        sensitivity = listOf(FieldSensitivity("tenant"), FieldSensitivity("order_id")),
    )

    private val jsonOrdersSource = SourceState().apply {
        val columns = listOf(
            SourceColumn("id", "String"),
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("state", "String"),
        ) + DatasetFixtures.ACCESS_COLUMNS
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__json_order__state",
                tableUuid = "uuid-json-order",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                describedColumns = columns,
                tenantColumn = "tenant_id",
                sensitivity = emptyList(),
                references = emptyList(),
                enrichment = WowEnrichment(
                    service = "shop",
                    context = "shop",
                    aggregate = "json_order",
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-json-1",
                    writer = "wow_sink",
                    writtenAt = "2026-12-01 00:00:00.000",
                    access = "default",
                ),
                declaredPaths = listOf("state.note", "state.amount"),
                tableReadMode = TableReadMode.FINAL,
                pathTypes = listOf(
                    SourcePathType("state.note", SourcePathType.SCALAR, "string"),
                    SourcePathType("state.amount", SourcePathType.SCALAR, "integer", format = "int64"),
                ),
            ),
        )
    }

    @Test
    fun `rollup SUM over Int64, UInt64 and JSON int64 paths widens with toInt128`() {
        val ledgerId = DatasetFixtures.id("ledger")
        val jsonOrdersId = DatasetFixtures.id("shop__json_order__state")
        val definition = rollupSumDefinition(ledgerId, jsonOrdersId)
        val sources = DatasetFixtures.SOURCES + mapOf(ledgerId to ledgerSource, jsonOrdersId to jsonOrdersSource)
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "rollup_sums",
            version = 1,
            database = "bi",
            definition = definition,
            sources = sources,
        )
        compiled.assert().describedAs(compiled.toString()).isInstanceOf(DatasetCompilation.Compiled::class.java)
        (compiled as DatasetCompilation.Compiled).artifact.select.assert()
            .contains("sum(toInt128(`l`.`cents`))")
            .contains("sum(toInt128(`l`.`units`))")
            .contains("sum(toInt128(JSONExtract(`j`.`state`, 'amount', 'Nullable(Int64)')))")
    }

    private fun rollupSumDefinition(ledgerId: String, jsonOrdersId: String): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("o", DatasetFixtures.ORDERS_ID)),
        subject = "o",
        rollups = listOf(
            DatasetRollup(
                alias = "l",
                sourceId = ledgerId,
                groupBy = listOf(DatasetRollupKey("tenant", "l.tenant"), DatasetRollupKey("order_id", "l.order_id")),
                metrics = listOf(
                    DatasetRollupMetric("total_cents", DatasetRollupFunction.SUM, from = "l.cents"),
                    DatasetRollupMetric("total_units", DatasetRollupFunction.SUM, from = "l.units"),
                ),
            ),
            DatasetRollup(
                alias = "j",
                sourceId = jsonOrdersId,
                groupBy = listOf(DatasetRollupKey("tenant_id", "j.tenant_id"), DatasetRollupKey("id", "j.id")),
                metrics = listOf(
                    DatasetRollupMetric("total_json_amount", DatasetRollupFunction.SUM, from = "j.state.amount"),
                ),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "l",
                kind = DatasetJoinKind.LEFT,
                on = listOf(DatasetJoinKey("o.tenant", "l.tenant"), DatasetJoinKey("o.member_id", "l.order_id")),
            ),
            DatasetJoin(
                alias = "j",
                kind = DatasetJoinKind.LEFT,
                on = listOf(DatasetJoinKey("o.tenant", "j.tenant_id"), DatasetJoinKey("o.member_id", "j.id")),
            ),
        ),
        columns = listOf(
            DatasetColumn("total_cents", from = "l.total_cents"),
            DatasetColumn("total_units", from = "l.total_units"),
            DatasetColumn("total_json_amount", from = "j.total_json_amount"),
        ),
    )

    @Test
    fun `nullable JSON string path extracts as Nullable String instead of JSONExtractString`() {
        val jsonOrdersId = DatasetFixtures.id("shop__json_order__state")
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("j", jsonOrdersId)),
            subject = "j",
            columns = listOf(
                DatasetColumn("note", from = "j.state.note"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "json_strings",
            version = 1,
            database = "bi",
            definition = definition,
            sources = mapOf(jsonOrdersId to jsonOrdersSource),
        ) as DatasetCompilation.Compiled
        compiled.artifact.select.assert()
            .contains("JSONExtract(`j`.`state`, 'note', 'Nullable(String)')")
            .doesNotContain("JSONExtractString(`j`.`state`, 'note')")
    }
}
