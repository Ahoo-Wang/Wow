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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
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
import me.ahoo.wow.api.query.annotation.SensitivityLevel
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

    private fun nonNullChoiceDefinition(countedId: String) = DatasetDefinition(
        sources = listOf(DatasetSource("c", countedId)),
        subject = "c",
        rollups = listOf(
            DatasetRollup(
                alias = "r",
                sourceId = countedId,
                groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                metrics = listOf(
                    DatasetRollupMetric(
                        "exact_total",
                        DatasetRollupFunction.SUM,
                        expression = "ifNull(r.i64 * r.i64, 0.0)",
                    ),
                ),
            ),
        ),
        joins = listOf(
            DatasetJoin("r", listOf(DatasetJoinKey("c.tenant", "r.tenant")), DatasetJoinKind.LEFT),
        ),
        columns = listOf(
            DatasetColumn("non_null_mul", expression = "ifNull(c.i64 * c.i64, c.f)"),
            DatasetColumn("non_null_add", expression = "coalesce(c.i64 + 1, 0.0)"),
            DatasetColumn("fallback_non_null", expression = "coalesce(c.n64, c.i64 + 1, 0.0)"),
            DatasetColumn("nested_non_null", expression = "ifNull(ifNull(c.n64, 0) + 1, c.f)"),
            DatasetColumn("nullable_mul", expression = "ifNull(c.n64 * c.i64, c.f)"),
            DatasetColumn("null_if_wide", expression = "ifNull(nullIf(c.i64 + 1, 0), c.f)"),
            DatasetColumn("exact_total", from = "r.exact_total"),
        ),
    )

    @Test
    fun `ifNull and coalesce over non-null computed integers beside doubles should stay exact`() {
        val countedId = DatasetFixtures.id("counted")
        val countedSource = DatasetFixtures.analyst(
            "counted",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("i64", "Int64"),
                SourceColumn("n64", "Nullable(Int64)"),
                SourceColumn("f", "Float64"),
            ),
            tenant = "tenant",
        )
        val definition = nonNullChoiceDefinition(countedId)
        val sources = mapOf(countedId to countedSource)
        val bound = (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset
        val types = ExprTypes(bound.scope)
        types.of(DatasetExpression.parse("ifNull(c.i64 * c.i64, c.f)"))
            .assert().isEqualTo(ExprType.Whole(128, signed = true))
        types.of(DatasetExpression.parse("coalesce(c.i64 + 1, 0.0)"))
            .assert().isEqualTo(ExprType.Whole(65, signed = true))
        types.of(DatasetExpression.parse("ifNull(c.n64 * c.i64, c.f)"))
            .assert().isEqualTo(ExprType.Float)
        bound.scope[DatasetExpression.Ref("r", "exact_total")].type.assert().isEqualTo("Nullable(Int256)")

        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "non_null_choices",
            version = 1,
            database = "bi",
            definition = definition,
            sources = sources,
        ) as DatasetCompilation.Compiled
        val i64 = "toInt256(`c`.`i64`)"
        val next = "($i64 + toInt256(1))"
        compiled.artifact.select.assert()
            .contains("ifNull(($i64 * $i64), `c`.`f`) AS `non_null_mul`")
            .contains("coalesce($next, 0.0) AS `non_null_add`")
            .contains("coalesce(`c`.`n64`, $next, 0.0) AS `fallback_non_null`")
            .contains("ifNull((toInt256(ifNull(`c`.`n64`, 0)) + toInt256(1)), `c`.`f`) AS `nested_non_null`")
            .contains("ifNull(toFloat64((toInt256(`c`.`n64`) * $i64)), `c`.`f`) AS `nullable_mul`")
            .contains("ifNull(toFloat64(nullIf($next, 0)), `c`.`f`) AS `null_if_wide`")
            .contains("sum(toInt256(ifNull((toInt256(`r`.`i64`) * toInt256(`r`.`i64`)), 0.0))) AS `exact_total`")
    }

    @Test
    fun `a redacted value lowered to a level that keeps nothing should stay redacted, and take an approver`() {
        val ordersId = DatasetFixtures.id("orders")
        val display = DatasetSensitivity(SensitivityLevel.DISPLAY)
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId)),
            subject = "o",
            columns = listOf(DatasetColumn("phone_again", from = "o.phone", sensitivity = display)),
        )
        val sources = mapOf(
            ordersId to DatasetFixtures.analyst(
                "orders",
                DatasetFixtures.ORDERS.columns,
                tenant = "tenant",
                sensitivity = listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL, redact = true)),
            ),
        )
        val lowered = (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset
        lowered.columns.single().sensitivity.assert().isEqualTo(display.copy(redact = true))
        lowered.approvals.assert().containsExactly(
            DatasetApproval.ProtectionLowered(
                column = "phone_again",
                given = display.copy(redact = true),
                lineage = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, redact = true),
            ),
        )
    }
}
