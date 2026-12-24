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

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test

/** Unit tests for PostgreSQL non-finite float guard SQL, masked `OFFSET 0` fence, and materialized `HAVING` (#10747). */
class PostgresFloatGuardTest {
    private val table = PostgresDatasetTable(
        schema = "analytics",
        name = "scores_wide",
        columns = listOf(
            PostgresDatasetColumn("id", "text", NOT_NULL),
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("score", "float8", NOT_NULL),
            PostgresDatasetColumn("right_score", "float8", NULLABLE),
            PostgresDatasetColumn("__access_ord_department", "text", NULLABLE),
            PostgresDatasetColumn("__access_ord__raw", "text", NULLABLE),
            PostgresDatasetColumn("__access_cust_region", "text", NULLABLE),
            PostgresDatasetColumn("__access_cust__raw", "text", NULLABLE),
        ),
    )

    private val dataset = QueryDataset.of(AggregateType("analytics", "scores_wide")) {
        tenant("tenant_id")
        identity("id")
        accessSource(
            QueryDatasetAccessSource(
                alias = "ord",
                aggregate = AggregateType("shop", "order"),
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_ord_",
                rawAccessColumn = "__access_ord__raw",
            ),
        )
        accessSource(
            QueryDatasetAccessSource(
                alias = "cust",
                aggregate = AggregateType("crm", "customer"),
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_cust_",
                rawAccessColumn = "__access_cust__raw",
                dependentColumns = setOf("right_score"),
            ),
        )
        field("id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("score") {
            types(QueryValueType.DECIMAL)
            nullable(false)
        }
        field("right_score") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
    }

    private fun schema(): QueryModelSchema = runBlocking {
        val adapter = PostgresDatasetSchemaAdapter(
            dataset,
            PostgresDatasetTableMetadata(java.time.Duration.ZERO) { table },
        )
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
        compiler.compile(QuerySchemaContext(dataset.name, QueryModel.DATASET), adapter).schema()
    }

    @Test
    fun `compileGuarded gates float filter checks by non-float conjuncts in left-to-right parameter order`() {
        val filter = AndFilter(
            listOf(
                NotEqualFilter(QueryField("id"), "s1"),
                LessThanFilter(QueryField("score"), 100.0),
            ),
        )
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema())
        val parameters = SqlParameters()
        val compiler = PostgresDatasetFilterCompiler(admitted, table, parameters)
        val sql = compiler.compileGuarded(admitted.query.filter)

        sql.assert().contains(
            "CASE WHEN (((\"id\" COLLATE \"C\") = ?) IS NOT TRUE) IS NOT TRUE THEN FALSE " +
                "WHEN ((\"score\")::float8 IN ('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8)) " +
                "THEN (('<<WOW_NON_FINITE:Query result [score] must be finite.:WOW_NON_FINITE>>' " +
                "|| (\"score\")::text)::integer = 0)",
            "WHEN ((\"score\" < ?::float8)) IS NOT TRUE THEN FALSE ELSE TRUE END",
        )
        sql.count { it == '?' }.assert().isEqualTo(parameters.statement(sql).parameters.size)
    }

    @Test
    fun `masked access plan fences inner row restrictions with OFFSET 0 only when float guards are active`() {
        val restrictions = AndFilter(
            listOf(
                DatasetAccess.sourceRestriction("ord", EqualFilter(QueryField("department"), "sales")),
                DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
            ),
        )
        val guardedQuery = ListQuery(LessThanFilter(QueryField("score"), 100.0))
        val guardedAdmitted = QueryAdmission.Trusted.list(guardedQuery, schema())
        val guardedParams = SqlParameters()
        val guardedPlan = PostgresDatasetAccessPlan.of(
            dataset,
            guardedAdmitted,
            table,
            guardedParams,
            AndFilter(listOf(restrictions, guardedAdmitted.query.filter)),
        )
        guardedPlan.fromSource.assert().contains("OFFSET 0) AS _wow_masked")

        val unguardedAdmitted = QueryAdmission.Trusted.list(ListQuery(NotEqualFilter(QueryField("id"), "s1")), schema())
        val unguardedParams = SqlParameters()
        val unguardedPlan = PostgresDatasetAccessPlan.of(
            dataset,
            unguardedAdmitted,
            table,
            unguardedParams,
            AndFilter(listOf(restrictions, unguardedAdmitted.query.filter)),
        )
        unguardedPlan.fromSource.assert().doesNotContain("OFFSET 0")
    }

    @Test
    fun `dataset aggregation compiler materializes inner HAVING float guards ahead of outer HAVING and LIMIT`() {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField("id"), "group")),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("score")),
                    "total",
                ),
            ),
            having = HavingExpression.Condition.of("total", ComparisonOperator.LT, 1.0),
            limit = 1,
        )
        val admitted = QueryAdmission.Trusted.aggregate(query, schema())
        val statement = PostgresDatasetAggregationCompiler(dataset, table).compile(admitted, GroupWindow.First(1))
        statement.sql.assert().contains(
            "WITH _agg AS MATERIALIZED (",
            "HAVING (CASE WHEN (count(*) FILTER (WHERE ((t.\"score\")::float8 IN " +
                "('NaN'::float8, 'Infinity'::float8, '-Infinity'::float8))) > 0) " +
                "THEN (('<<WOW_NON_FINITE:Aggregation metric [total] must be finite.:WOW_NON_FINITE>>' " +
                "|| (count(*))::text)::integer = 0) ELSE TRUE END)",
            "WHERE h.m0 < ?",
            "LIMIT ?",
        )
        statement.sql.count { it == '?' }.assert().isEqualTo(statement.parameters.size)
    }
}
