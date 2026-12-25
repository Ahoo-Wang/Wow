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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * Verifies against ClickHouse that compact exponent literals for very small and boundary normal doubles execute
 * without syntax errors and match exact IEEE-754 double values in expression filters, expression constants, derived
 * metrics, and HAVING over float metrics (#10817).
 */
class ClickHouseDoubleLiteralIntegrationTest {
    @Test
    fun `small and boundary normal doubles match exact bits in expression filters and constants`(): Unit = runBlocking {
        val target = loadTarget("double_literal_expr")
        val schema = target.schema()
        EXACT_TARGETS.forEach { (expectedId, value) ->
            val compared = target.backend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(ExpressionFilter(AggregationExpression.Field(AMOUNT), ComparisonOperator.EQ, value)),
                    schema,
                ),
            ).toList().map { it.path("id").asString() }
            compared.assert().describedAs("expression compare $expectedId").containsExactly(expectedId)

            val diff = AggregationExpression.Binary(
                AggregationExpressionOperator.SUBTRACT,
                AggregationExpression.Field(AMOUNT),
                AggregationExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    AggregationExpression.Field(UNIT),
                    AggregationExpression.Constant(value),
                ),
            )
            val viaConstant = target.backend.list(
                QueryAdmission.Trusted.list(
                    ListQuery(ExpressionFilter(diff, ComparisonOperator.EQ, 0.0)),
                    schema,
                ),
            ).toList().map { it.path("id").asString() }
            viaConstant.assert().describedAs("expression constant $expectedId").containsExactly(expectedId)
        }
        val negZero = target.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(ExpressionFilter(AggregationExpression.Field(AMOUNT), ComparisonOperator.EQ, -0.0)),
                schema,
            ),
        ).toList().map { it.path("id").asString() }
        negZero.assert().containsExactly("zero")
    }

    @Test
    fun `small and boundary normal doubles match exact bits in HAVING and derived constants`(): Unit = runBlocking {
        val target = loadTarget("double_literal_having")
        val schema = target.schema()
        EXACT_TARGETS.forEach { (expectedId, value) ->
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(ID, "group_id")),
                metrics = listOf(
                    AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(AMOUNT), "peak"),
                ),
                having = HavingExpression.Condition.of("peak", ComparisonOperator.EQ, value),
            )
            val matched = target.backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList()
                .map { it.path("group_id").asString() }
            matched.assert().describedAs("having $expectedId").containsExactly(expectedId)
        }
        val negZeroQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(ID, "group_id")),
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(AMOUNT), "total"),
            ),
            having = HavingExpression.Condition.of("total", ComparisonOperator.EQ, -0.0),
        )
        target.backend.aggregate(QueryAdmission.Trusted.aggregate(negZeroQuery, schema)).toList()
            .map { it.path("group_id").asString() }.assert().containsExactly("zero")

        val derivedQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(ID, "group_id")),
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(AMOUNT), "peak"),
                AggregationMetric.Derived(
                    "diff",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.SUBTRACT,
                        DerivedExpression.MetricRef("peak"),
                        DerivedExpression.Constant(TINY),
                    ),
                ),
            ),
            having = HavingExpression.Condition.of("diff", ComparisonOperator.EQ, 0.0),
        )
        target.backend.aggregate(QueryAdmission.Trusted.aggregate(derivedQuery, schema)).toList()
            .map { it.path("group_id").asString() }.assert().containsExactly("tiny")
    }

    private fun loadTarget(tableName: String): DatasetTarget {
        val database = ClickHouseContainers.DATABASE
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.$tableName")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.$tableName (id String, tenant_id String, amount Float64, unit Float64) " +
                "ENGINE = MergeTree ORDER BY id",
        )
        val rows = STORED_ROWS.joinToString(", ") { (id, value) ->
            "('$id', 't1', reinterpretAsFloat64(toUInt64(${value.toRawBits().toULong()})), 1.0)"
        }
        ClickHouseContainers.execute("INSERT INTO $database.$tableName VALUES $rows")
        val dataset = QueryDataset.of(AggregateType("range", tableName)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$database.$tableName"))
            listOf("id", "tenant_id").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            listOf("amount", "unit").forEach {
                field(it) {
                    types(QueryValueType.DECIMAL)
                    nullable(false)
                }
            }
        }
        return DatasetTarget(dataset, ClickHouseDatasetBindings(ClickHouseContainers.client))
    }

    private companion object {
        const val TINY = 1.234567890123456e-306
        const val MIN_NORMAL = java.lang.Double.MIN_NORMAL
        val ID = QueryField("id")
        val AMOUNT = QueryField("amount")
        val UNIT = QueryField("unit")

        val EXACT_TARGETS = listOf(
            "tiny" to TINY,
            "neg_tiny" to -TINY,
            "tiny_e303" to 1.234567890123456e-303,
            "min_normal" to MIN_NORMAL,
            "neg_min_normal" to -MIN_NORMAL,
            "max_value" to Double.MAX_VALUE,
            "e308" to 1.0e308,
            "one" to 1.0,
            "zero" to 0.0,
        )

        val STORED_ROWS = EXACT_TARGETS + listOf(
            "tiny_next" to Math.nextUp(TINY),
            "min_normal_next" to Math.nextUp(MIN_NORMAL),
        )
    }
}
