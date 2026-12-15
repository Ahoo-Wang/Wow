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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.clickhouse.sink.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * SQL compilation for ClickHouse `columnHistogram` widths (`Decimal32`, `Decimal256`) and refusal of 256-bit integer
 * columns (#8001).
 */
class ClickHouseHistogramSqlTest {
    private val wideTable = ClickHouseTable(
        "bi",
        "widths",
        "MergeTree",
        listOf(
            ClickHouseColumn("id", "String"),
            ClickHouseColumn("tenant_id", "String"),
            ClickHouseColumn("small_dec", "Decimal(6, 2)"),
            ClickHouseColumn("small_int", "Int16"),
            ClickHouseColumn("wide_int", "Int128"),
            ClickHouseColumn("huge_int", "Int256"),
            ClickHouseColumn("huge_uint", "UInt256"),
        ),
    )

    private val wideDataset = QueryDataset.of(AggregateType("bi", "widths")) {
        tenant("tenant_id")
        identity("id")
        storage(WowJson.mapper.createObjectNode().put("table", "bi.widths"))
        listOf("id", "tenant_id").forEach {
            field(it) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("small_dec") {
            types(QueryValueType.DECIMAL)
            nullable(false)
        }
        listOf("small_int", "wide_int", "huge_int", "huge_uint").forEach {
            field(it) {
                types(QueryValueType.INTEGER)
                nullable(false)
            }
        }
    }

    private val wideSchema = ClickHouseQueryFixtures.schema(
        ClickHouseQueryFixtures.adapter(wideDataset, ClickHouseDatasetStorage("bi", "widths")) { wideTable },
        wideDataset,
    )

    private fun compileHistogram(field: String, interval: Double): String {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(QueryField(field), "g", interval)),
            metrics = listOf(AggregationMetric.Count("n")),
        )
        return ClickHouseAggregationCompiler(
            QueryAdmission.Trusted.aggregate(query, wideSchema),
            wideTable,
            "`bi`.`widths`",
        ).compile(GroupWindow.All).sql
    }

    @Test
    fun `columnHistogram selects Decimal32 and Decimal256 widths and refuses 256-bit integers (#8001)`() {
        // Decimal(6, 2) with interval 0.5 -> precision 6 <= 9 -> Decimal32.
        compileHistogram("small_dec", 0.5).assert().contains(
            "toDecimal32(`small_dec`, 2) - positiveModulo(toDecimal32(`small_dec`, 2), toDecimal32('0.50', 2))",
        )
        // Int16 (5 whole digits) with interval 0.25 (scale 2) -> precision 7 <= 9 -> Decimal32.
        compileHistogram("small_int", 0.25).assert().contains(
            "toDecimal32(`small_int`, 2) - positiveModulo(toDecimal32(`small_int`, 2), toDecimal32('0.25', 2))",
        )
        // Int128 (39 whole digits) with interval 0.25 (scale 2) -> precision 41 <= 76 -> Decimal256.
        compileHistogram("wide_int", 0.25).assert().contains(
            "toDecimal256(`wide_int`, 2) - positiveModulo(toDecimal256(`wide_int`, 2), toDecimal256('0.25', 2))",
        )
        // Int256 / UInt256 exceed 76 decimal digits -> refused before querying ClickHouse.
        listOf("huge_int", "huge_uint").forEach { col ->
            assertThrows<QuerySchemaValidationException> { compileHistogram(col, 10.0) }
                .violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        }
    }
}
