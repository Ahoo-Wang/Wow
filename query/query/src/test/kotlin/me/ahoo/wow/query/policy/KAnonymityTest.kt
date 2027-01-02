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

package me.ahoo.wow.query.policy

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.arrayFixture
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/** What the minimum group count counts a metric's records by, and how a row is judged by those counts. */
class KAnonymityTest {
    private val a = QueryField("a")
    private val b = QueryField("b")

    private fun row(json: String) = WowJson.mapper.readTree(json) as ObjectNode

    @Test
    fun `each metric is counted by its filter and every field of its input, a set counted once`() {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms.of(QueryField("channel"), "ch")),
            metrics = listOf(
                AggregationMetric.Percentile(AggregationExpression.Field(a), 50.0, "p"),
                AggregationMetric.DistinctCount(
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.ADD,
                        AggregationExpression.Field(a),
                        AggregationExpression.Constant(1.0),
                    ),
                    "d",
                ),
                AggregationMetric.Numeric(
                    AggregationFunction.AVG,
                    AggregationExpression.DateDiff(a, b, DateDiffUnit.DAY),
                    "dd",
                ),
                // One record's value whatever the group: counted by the group alone.
                AggregationMetric.AnyValue(b, "any"),
            ),
        )
        fun counted(plan: KAnonymityPlan): List<Any> {
            val counts = plan.query.metrics.filterIsInstance<AggregationMetric.Count>()
                .associate { it.alias to it.filter }
            return plan.filteredCountAliases.map { counts.getValue(it) }
        }
        counted(enforceKAnonymity(query, 3) { true }).assert().containsExactly(
            IsNotNullFilter(a),
            AndFilter(listOf(IsNotNullFilter(a), IsNotNullFilter(b))),
        )
        // A field that is never empty is not counted out.
        counted(enforceKAnonymity(query, 3) { it == b }).assert().containsExactly(IsNotNullFilter(b))
    }

    @Test
    fun `a query that names no limit names none once its records are counted`() {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField("channel"), "ch")),
            metrics = listOf(AggregationMetric.Count("n")),
            sort = listOf(Sort(QueryField("n"), Sort.Direction.DESC)),
        )
        enforceKAnonymity(query, 3) { true }.query.limit.assert().isNull()
        enforceKAnonymity(query.copy(limit = 7), 3) { true }.query.limit.assert().isEqualTo(7)
    }

    @Test
    fun `a row is hidden when its group count or any metric count is absent or below the minimum`() {
        val query = AggregationQuery(metrics = listOf(AggregationMetric.Count("n")))
        val plan = KAnonymityPlan(query, countAlias = "n", filteredCountAliases = listOf("f"))
        plan.hides(row("""{"n":5,"f":0}"""), 3).assert().isTrue()
        plan.hides(row("""{"n":5,"f":3}"""), 3).assert().isFalse()
        plan.hides(row("""{"n":5,"f":2}"""), 3).assert().isTrue()
        plan.hides(row("""{"n":2,"f":0}"""), 3).assert().isTrue()
        plan.hides(row("""{"f":1}"""), 3).assert().isTrue()
        plan.hides(row("""{}"""), 3).assert().isTrue()
        KAnonymityPlan(query).hides(row("""{"n":1}"""), 3).assert().isFalse()
    }

    @Test
    fun `a field may be empty where its storage tests presence and it holds one value`() {
        val root = objectFixture(
            "amount" to scalarFixture(QueryValueType.INTEGER),
            "tags" to arrayFixture(scalarFixture()),
        )
        val present = boundSchemaFixture(root, model = QueryModel.DATASET)
        present.mayBeEmpty(QueryField("amount")).assert().isTrue()
        // A metric filter names no array, and a field the schema does not know is none.
        present.mayBeEmpty(QueryField("tags")).assert().isFalse()
        present.mayBeEmpty(QueryField("unknown")).assert().isFalse()
        // A column proven to hold a value grants no presence test.
        val proven = boundSchemaFixture(
            root,
            model = QueryModel.DATASET,
            fieldCapabilities = setOf(QueryCapability.EXACT_MATCH, QueryCapability.AGGREGATE_NUMERIC),
        )
        proven.mayBeEmpty(QueryField("amount")).assert().isFalse()
    }

    @Test
    fun `a non-AND having already at maximum depth is refused with 400 while top-level AND keeps its depth`() {
        var nested: HavingExpression = HavingExpression.Condition.of("n", ComparisonOperator.GT, 1L)
        repeat(AggregationQuery.MAX_EXPRESSION_DEPTH - 2) {
            nested = HavingExpression.And.of(listOf(nested))
        }
        val leaves = listOf(
            nested,
            HavingExpression.Between.of("n", 1L, 10L),
            HavingExpression.In.of("n", listOf(BigDecimal.ONE, BigDecimal.valueOf(2L))),
            HavingExpression.IsNull.of("n"),
        )
        val groupBy = listOf(AggregationGroup.Terms.of(QueryField("channel"), "ch"))
        val metrics = listOf(AggregationMetric.Count("n"))

        val deepOr = AggregationQuery(
            groupBy = groupBy,
            metrics = metrics,
            having = HavingExpression.Or.of(leaves),
        )
        val refused = assertThrows<QueryRequestException> {
            enforceKAnonymity(deepOr, 3) { false }
        }
        refused.code.assert().isEqualTo(QueryErrorCodes.INVALID_REQUEST)
        refused.errorCode.assert().isEqualTo(QueryErrors.INVALID)
        refused.violations.single().path.assert().isEqualTo("having")

        val deepAnd = AggregationQuery(
            groupBy = groupBy,
            metrics = metrics,
            having = HavingExpression.And.of(leaves),
        )
        val plan = enforceKAnonymity(deepAnd, 3) { false }
        val combined = plan.query.having as HavingExpression.And
        combined.operands.assert().contains(HavingExpression.Condition.of("n", ComparisonOperator.GTE, 3L))
    }
}
