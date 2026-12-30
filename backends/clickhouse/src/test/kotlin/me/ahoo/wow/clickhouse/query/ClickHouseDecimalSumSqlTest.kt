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
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** Which `Decimal` columns' SUM and AVG accumulate in 256 bits, and how a spread and a total of one are computed. */
class ClickHouseDecimalSumSqlTest {
    private val amount = QueryField("amount")

    private fun compile(
        columnType: String,
        metrics: List<AggregationMetric>,
        having: HavingExpression? = null,
    ): String {
        val table = ClickHouseTable(
            "bi",
            "ledger",
            "MergeTree",
            listOf(
                ClickHouseColumn("id", "String"),
                ClickHouseColumn("tenant_id", "String"),
                ClickHouseColumn("amount", columnType),
            ),
        )
        val dataset = QueryDataset.of(DatasetName.of("bi", "ledger")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "bi.ledger"))
            field("id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("amount") {
                types(QueryValueType.DECIMAL)
                nullable(columnType.startsWith("Nullable("))
            }
        }
        val adapter = ClickHouseQuerySchemaAdapter(
            dataset,
            ClickHouseDatasetStorage("bi", "ledger"),
            ClickHouseQueryFixtures.relations(dataset = dataset) { ClickHouseDatasetRelation(table) },
        )
        val schema = ClickHouseQueryFixtures.schema(adapter, dataset)
        // A HAVING is of groups.
        val groups = if (having == null) emptyList() else listOf(AggregationGroup.Terms(QueryField("id"), "id"))
        val query = AggregationQuery(groupBy = groups, metrics = metrics, having = having)
        val admitted = QueryAdmission.Trusted.aggregate(query, schema)
        return ClickHouseAggregationCompiler(admitted, table, table.qualifiedName).compile(GroupWindow.All).sql
    }

    @Test
    fun `a decimal of 19 to 38 digits widens SUM to Decimal256 and reads AVG and Derived via text`() {
        val sql = compile(
            "Decimal(38, 2)",
            listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(amount), "total"),
                AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(amount), "average"),
                AggregationMetric.Numeric(AggregationFunction.STDDEV, AggregationExpression.Field(amount), "sd"),
                AggregationMetric.Numeric(AggregationFunction.VARIANCE, AggregationExpression.Field(amount), "v"),
                AggregationMetric.Derived("doubled", DerivedExpression.MetricRef("total")),
            ),
        )
        sql.assert().contains("sumOrNull(toDecimal256(`amount`, 2)) AS __m0")
        sql.assert().contains(
            "JSONExtractFloat(concat(toString(sumOrNull(toDecimal256(`amount`, 2))), 'e0')) / " +
                "count(toDecimal256(`amount`, 2))",
        )
        sql.assert().contains("stddevPopStableOrNull(toFloat64(`amount`)) AS __m2")
        sql.assert().contains("varPopStableOrNull(toFloat64(`amount`)) AS __m3")
        sql.assert().contains("JSONExtractFloat(concat(toString(__m0), 'e0')) AS `doubled`")
    }

    @Test
    fun `a decimal of 19 digits widens and one of 18 sums natively, exact past any table's rows`() {
        val metrics = listOf(
            numeric(AggregationFunction.SUM, "total"),
            numeric(AggregationFunction.AVG, "average"),
            AggregationMetric.Derived("copy", DerivedExpression.MetricRef("total")),
        )
        compile("Decimal(19, 4)", metrics).assert().contains("sumOrNull(toDecimal256(`amount`, 4)) AS __m0")
        compile("Decimal128(4)", metrics).assert().contains("sumOrNull(toDecimal256(`amount`, 4)) AS __m0")
        listOf("Decimal(18, 2)", "Decimal64(2)", "Decimal(9, 2)").forEach { type ->
            compile(type, metrics).assert().describedAs(type)
                .contains("sumOrNull(`amount`) AS __m0", "avgOrNull(`amount`) AS __m1", "toFloat64(__m0) AS `copy`")
                .doesNotContain("toDecimal256")
        }
    }

    @Test
    fun `a wide decimal keeps its own 256 bits`() {
        val metrics = listOf(
            numeric(AggregationFunction.SUM, "total"),
            numeric(AggregationFunction.AVG, "average"),
            numeric(AggregationFunction.MAX, "most"),
            AggregationMetric.Derived("copy", DerivedExpression.MetricRef("most")),
        )
        compile("Decimal(76, 38)", metrics).assert()
            .contains(
                "sumOrNull(`amount`) AS __m0",
                "JSONExtractFloat(concat(toString(sumOrNull(`amount`)), 'e0')) / count(`amount`) AS __m1",
                "maxOrNull(`amount`) AS __m2",
                "JSONExtractFloat(concat(toString(__m2), 'e0')) AS `copy`",
            ).doesNotContain("toDecimal256")
    }

    @Test
    fun `MIN and MAX of a widened decimal keep the column's own type`() {
        compile(
            "Decimal(38, 2)",
            listOf(
                numeric(AggregationFunction.MIN, "least"),
                numeric(AggregationFunction.MAX, "most"),
                AggregationMetric.Derived("spread", DerivedExpression.MetricRef("most")),
            ),
        ).assert().contains("minOrNull(`amount`) AS __m0", "maxOrNull(`amount`) AS __m1", "toFloat64(__m1) AS `spread`")
            .doesNotContain("toDecimal256", "JSONExtractFloat")
    }

    @Test
    fun `a nullable decimal widens as it is, and a mean counts the values its filter admits`() {
        val large = GreaterThanFilter(amount, 1)
        val sql = compile(
            "Nullable(Decimal(38, 2))",
            listOf(
                numeric(AggregationFunction.SUM, "total"),
                numeric(AggregationFunction.AVG, "average"),
                numeric(AggregationFunction.AVG, "large", large),
            ),
        )
        // A Nullable stays one through toDecimal256: a value that is absent adds nothing, and no value sums to NULL.
        val input = "toDecimal256(`amount`, 2)"
        sql.assert().contains(
            "sumOrNull($input) AS __m0",
            "JSONExtractFloat(concat(toString(sumOrNull($input)), 'e0')) / count($input) AS __m1",
            "JSONExtractFloat(concat(toString(sumIfOrNull($input, ",
            " / countIf(isNotNull($input) AND ",
        )
    }

    @Test
    fun `HAVING compares a widened sum at the column's scale`() {
        val having = HavingExpression.Condition.of("total", ComparisonOperator.GT, BigDecimal("1.255"))
        compile("Decimal(38, 2)", listOf(numeric(AggregationFunction.SUM, "total")), having).assert()
            .contains("`total` > toDecimal256('1.25', 2)")
    }

    private fun numeric(function: AggregationFunction, alias: String, filter: FilterExpression = MatchAllFilter) =
        AggregationMetric.Numeric(function, AggregationExpression.Field(amount), alias, filter)
}
