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
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.dataset.ExpiringSingleFlight
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Unit tests for PostgreSQL non-finite float, `numeric`, and temporal guard SQL, ordinary-view `OFFSET 0` fence,
 * and materialized `HAVING`.
 */
class PostgresFloatGuardTest {
    private val table = PostgresDatasetTable(
        schema = "analytics",
        name = "scores_wide",
        columns = listOf(
            PostgresDatasetColumn("id", "text", NOT_NULL),
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("qty", "int4", NOT_NULL),
            PostgresDatasetColumn("score", "float8", NOT_NULL),
            PostgresDatasetColumn("amount", "numeric", NULLABLE),
            PostgresDatasetColumn("started_at", "timestamptz", NOT_NULL),
            PostgresDatasetColumn("valid_to", "timestamptz", NULLABLE),
        ),
    )

    private val dataset = QueryDataset.of(DatasetName.of("analytics", "scores_wide")) {
        tenant("tenant_id")
        identity("id")
        field("id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("qty") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
        field("score") {
            types(QueryValueType.DECIMAL)
            nullable(false)
        }
        field("amount") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
        field("started_at") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(false)
        }
        field("valid_to") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(true)
        }
    }

    private fun schema(): QueryModelSchema = runBlocking {
        val adapter = PostgresDatasetSchemaAdapter(
            dataset,
            ExpiringSingleFlight(Duration.ZERO) { table },
        )
        val compiler = QueryModelCompiler.of(datasets = QueryDatasets(listOf(dataset)))
        compiler.compile(QuerySchemaContext(QueryModelRef.Dataset(dataset.name)), adapter).schema()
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
    @Suppress("LongMethod")
    fun `numeric columns emit subtraction-to-NaN guards across filter, sort, group, metric, and view fence`() {
        val filter = AndFilter(
            listOf(
                EqualFilter(QueryField("id"), "s1"),
                LessThanFilter(QueryField("amount"), 100.0),
            ),
        )
        val admittedFilter = QueryAdmission.Trusted.list(ListQuery(filter), schema())
        val filterParams = SqlParameters()
        val filterSql = PostgresDatasetFilterCompiler(admittedFilter, table, filterParams)
            .compileGuarded(admittedFilter.query.filter)
        filterSql.assert()
            .contains("((\"amount\") - (\"amount\") = 'NaN'::numeric)")
            .contains("Query result [amount] must be finite.")
            .doesNotContain("'Infinity'::numeric")
        filterSql.count { it == '?' }.assert().isEqualTo(filterParams.statement(filterSql).parameters.size)

        val viewTable = PostgresDatasetTable(table.schema, table.name, table.columns.values.toList(), isView = true)
        val sortAdmitted = QueryAdmission.Trusted.list(
            ListQuery(
                EqualFilter(QueryField("id"), "s1"),
                sort = listOf(Sort(QueryField("amount"), Sort.Direction.ASC)),
            ),
            schema(),
        )
        val sortParams = SqlParameters()
        val sortPlan = PostgresDatasetAccessPlan.of(
            dataset = dataset,
            admitted = sortAdmitted,
            table = viewTable,
            parameters = sortParams,
            postFloatGuards = { listOf(table.column("amount") to "Query result [amount] must be finite.") },
        )
        sortPlan.fromSource.assert().contains("OFFSET 0) AS _wow_view")
        sortPlan.where.assert()
            .contains("((_wow_view.\"amount\") - (_wow_view.\"amount\") = 'NaN'::numeric)")
            .doesNotContain("'Infinity'::numeric")
        (sortPlan.fromSource + sortPlan.where).count { it == '?' }
            .assert().isEqualTo(sortParams.statement("").parameters.size)

        val agg = AggregationQuery(
            groupBy = listOf(AggregationGroup.Histogram(QueryField("amount"), "amt_group", 5.0)),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "amt_sum",
                ),
            ),
            having = HavingExpression.Condition.of("amt_sum", ComparisonOperator.LT, 10.0),
            limit = 1,
        )
        val aggStmt = PostgresDatasetAggregationCompiler(dataset, table)
            .compile(QueryAdmission.Trusted.aggregate(agg, schema()), GroupWindow.First(1))
        aggStmt.sql.assert()
            .contains("WITH _agg AS MATERIALIZED (")
            .contains("((t.\"amount\") - (t.\"amount\") = 'NaN'::numeric)")
            .contains("Aggregation group [amt_group] must be finite.")
            .contains("Aggregation metric [amt_sum] must be finite.")
            .doesNotContain("'Infinity'::numeric")
        aggStmt.sql.count { it == '?' }.assert().isEqualTo(aggStmt.parameters.size)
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

    @Test
    fun `temporal computations emit isfinite guards, OFFSET 0 view fence and materialized HAVING`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("valid_to"),
            DateDiffUnit.DAY,
        )
        val filter = AndFilter(
            listOf(
                NotEqualFilter(QueryField("id"), "s1"),
                ExpressionFilter(span, ComparisonOperator.GT, 30.0),
            ),
        )
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema())
        val params = SqlParameters()
        val sql = PostgresDatasetFilterCompiler(admitted, table, params).compileGuarded(admitted.query.filter)
        sql.assert().contains(
            "WHEN (NOT isfinite(\"started_at\")) THEN (('<<WOW_NON_FINITE:Query expression over [started_at] must be finite.:WOW_NON_FINITE>>'",
            "WHEN (NOT isfinite(\"valid_to\")) THEN (('<<WOW_NON_FINITE:Query expression over [valid_to] must be finite.:WOW_NON_FINITE>>'",
        )
        sql.count { it == '?' }.assert().isEqualTo(params.statement(sql).parameters.size)

        val agg = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.DateHistogram(QueryField("valid_to"), "bucket", AggregationDateUnit.DAY),
            ),
            metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MIN, span, "span")),
            having = HavingExpression.Condition.of("span", ComparisonOperator.LT, 10.0),
            limit = 1,
        )
        val aggStmt = PostgresDatasetAggregationCompiler(dataset, table)
            .compile(QueryAdmission.Trusted.aggregate(agg, schema()), GroupWindow.First(1))
        aggStmt.sql.assert().contains(
            "WITH _agg AS MATERIALIZED (",
            "(NOT isfinite(t.\"valid_to\"))",
            "Aggregation group [bucket] must be finite.",
            "Aggregation metric [span] must be finite.",
        )
        aggStmt.sql.count { it == '?' }.assert().isEqualTo(aggStmt.parameters.size)
    }

    @Test
    fun `ordinary views fence raising guards with OFFSET 0 while pushing non-float filters inside`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("valid_to"),
            DateDiffUnit.DAY,
        )
        val filter = AndFilter(
            listOf(
                EqualFilter(QueryField("id"), "s1"),
                ExpressionFilter(span, ComparisonOperator.GT, 30.0),
            ),
        )
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema())
        val viewTable = PostgresDatasetTable(table.schema, table.name, table.columns.values.toList(), isView = true)
        val params = SqlParameters()
        val viewPlan = PostgresDatasetAccessPlan.of(dataset, admitted, viewTable, params, admitted.query.filter)
        viewPlan.fromSource.assert().contains(
            "SELECT \"id\", \"tenant_id\", \"qty\", \"score\", \"amount\", \"started_at\", \"valid_to\" " +
                "FROM \"analytics\".\"scores_wide\" WHERE ",
            "OFFSET 0) AS _wow_view",
        )
        viewPlan.fromSource.assert().doesNotContain("SELECT *")
        viewPlan.where.assert().doesNotContain("\"id\"")
        viewPlan.where.assert().contains("NOT isfinite(_wow_view.\"valid_to\")")
        (viewPlan.fromSource + viewPlan.where).count { it == '?' }.assert().isEqualTo(
            params.statement("").parameters.size,
        )

        val unguardedView = PostgresDatasetAccessPlan.of(
            dataset,
            QueryAdmission.Trusted.list(ListQuery(NotEqualFilter(QueryField("id"), "s1")), schema()),
            viewTable,
            SqlParameters(),
        )
        unguardedView.fromSource.assert().doesNotContain("OFFSET 0")
    }

    @Test
    fun `fenced plans keep parameter counts exact on MatchNoneFilter and keep expression filters outside OFFSET 0`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("valid_to"),
            DateDiffUnit.DAY,
        )
        val viewTable = PostgresDatasetTable(table.schema, table.name, table.columns.values.toList(), isView = true)

        val matchNoneAdmitted = QueryAdmission.Trusted.list(
            ListQuery(AndFilter(listOf(MatchNoneFilter, ExpressionFilter(span, ComparisonOperator.GT, 30.0)))),
            schema(),
        )
        val noneParams = SqlParameters()
        val nonePlan = PostgresDatasetAccessPlan.of(
            dataset,
            matchNoneAdmitted,
            viewTable,
            noneParams,
            matchNoneAdmitted.query.filter,
        )
        (nonePlan.fromSource + nonePlan.where).count { it == '?' }.assert().isEqualTo(
            noneParams.statement("").parameters.size,
        )

        val nonFloatExpr = ExpressionFilter(
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField("qty")),
                AggregationExpression.Constant(1e308),
            ),
            ComparisonOperator.GT,
            0.0,
        )
        val exprFilter = AndFilter(
            listOf(
                EqualFilter(QueryField("id"), "s1"),
                nonFloatExpr,
                ExpressionFilter(span, ComparisonOperator.GT, 30.0),
            ),
        )
        val exprAdmitted = QueryAdmission.Trusted.list(ListQuery(exprFilter), schema())
        val exprParams = SqlParameters()
        val exprPlan = PostgresDatasetAccessPlan.of(
            dataset,
            exprAdmitted,
            viewTable,
            exprParams,
            exprAdmitted.query.filter,
        )
        exprPlan.fromSource.assert().doesNotContain(" * ")
        exprPlan.where.assert().contains(" * ")
        (exprPlan.fromSource + exprPlan.where).count { it == '?' }
            .assert().isEqualTo(exprParams.statement("").parameters.size)
    }
}
