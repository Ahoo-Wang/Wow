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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NOT_NULL
import me.ahoo.wow.postgres.query.PostgresDatasetNullability.NULLABLE
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/** Unit tests for PostgreSQL non-finite float guard SQL, masked `OFFSET 0` fence, and materialized `HAVING` (#10747). */
class PostgresFloatGuardTest {
    private val table = PostgresDatasetTable(
        schema = "analytics",
        name = "scores_wide",
        columns = listOf(
            PostgresDatasetColumn("id", "text", NOT_NULL),
            PostgresDatasetColumn("tenant_id", "text", NOT_NULL),
            PostgresDatasetColumn("qty", "int4", NOT_NULL),
            PostgresDatasetColumn("score", "float8", NOT_NULL),
            PostgresDatasetColumn("right_score", "float8", NULLABLE),
            PostgresDatasetColumn("started_at", "timestamptz", NOT_NULL),
            PostgresDatasetColumn("right_valid_to", "timestamptz", NULLABLE),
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
                dependentColumns = setOf("right_score", "right_valid_to"),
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
        field("qty") {
            types(QueryValueType.INTEGER)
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
        field("started_at") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(false)
        }
        field("right_valid_to") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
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

    private fun admitList(filter: FilterExpression, policyFilter: FilterExpression): AdmittedQuery<ListQuery> {
        var captured: AdmittedQuery<ListQuery>? = null
        val schema = schema()
        val backend = object : QueryBackend {
            override val aggregateType: AggregateType = dataset.name
            override val cursorPositions: CursorPositionCodec = CursorPositionCodec.EXACT
            override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> {
                captured = query
                return emptyFlow()
            }
            override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
                error("unused")
            override suspend fun count(query: AdmittedQuery<CountQuery>): Long = error("unused")
            override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
                error("unused")
        }
        val gw = DefaultDatasetQueryGateway(
            dataset = dataset,
            backend = backend,
            schemaProvider = object : QueryModelSchemaProvider {
                override suspend fun schema(): QueryModelSchema = schema
            },
            policies = listOf(QueryPolicy { _, _ -> policyFilter }),
        )
        runBlocking {
            gw.list(ListQuery(filter), QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))).toList()
        }
        return checkNotNull(captured)
    }

    @Test
    fun `masked access plan fences inner row restrictions with OFFSET 0 only when float guards are active`() {
        val restrictions = AndFilter(
            listOf(
                DatasetAccess.sourceRestriction("ord", EqualFilter(QueryField("department"), "sales")),
                DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
            ),
        )
        val guardedAdmitted = admitList(LessThanFilter(QueryField("score"), 100.0), restrictions)
        val guardedPlan = PostgresDatasetAccessPlan.of(dataset, guardedAdmitted, table, SqlParameters())
        guardedPlan.fromSource.assert().contains("OFFSET 0) AS _wow_masked")

        val unguardedAdmitted = admitList(NotEqualFilter(QueryField("id"), "s1"), restrictions)
        val unguardedPlan = PostgresDatasetAccessPlan.of(dataset, unguardedAdmitted, table, SqlParameters())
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

    @Test
    fun `temporal computations emit isfinite guards, OFFSET 0 masked fence and materialized HAVING`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("right_valid_to"),
            DateDiffUnit.DAY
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
            "WHEN (NOT isfinite(\"right_valid_to\")) THEN (('<<WOW_NON_FINITE:Query expression over [right_valid_to] must be finite.:WOW_NON_FINITE>>'",
        )
        sql.count { it == '?' }.assert().isEqualTo(params.statement(sql).parameters.size)

        val restrictions = AndFilter(
            listOf(
                DatasetAccess.sourceRestriction("ord", EqualFilter(QueryField("department"), "sales")),
                DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
            ),
        )
        val fenced = PostgresDatasetAccessPlan.of(
            dataset,
            admitList(ExpressionFilter(span, ComparisonOperator.GT, 30.0), restrictions),
            table,
            SqlParameters(),
        )
        fenced.fromSource.assert().contains("OFFSET 0) AS _wow_masked")

        val agg = AggregationQuery(
            groupBy = listOf(
                AggregationGroup.DateHistogram(QueryField("right_valid_to"), "bucket", AggregationDateUnit.DAY)
            ),
            metrics = listOf(AggregationMetric.Numeric(AggregationFunction.MIN, span, "span")),
            having = HavingExpression.Condition.of("span", ComparisonOperator.LT, 10.0),
            limit = 1,
        )
        val aggStmt = PostgresDatasetAggregationCompiler(dataset, table)
            .compile(QueryAdmission.Trusted.aggregate(agg, schema()), GroupWindow.First(1))
        aggStmt.sql.assert().contains(
            "WITH _agg AS MATERIALIZED (",
            "(NOT isfinite(t.\"right_valid_to\"))",
            "Aggregation group [bucket] must be finite.",
            "Aggregation metric [span] must be finite.",
        )
        aggStmt.sql.count { it == '?' }.assert().isEqualTo(aggStmt.parameters.size)
    }

    @Test
    fun `ordinary views fence raising guards with OFFSET 0 while pushing non-float filters inside`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("right_valid_to"),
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
            "SELECT \"id\", \"tenant_id\", \"qty\", \"score\", \"right_score\", \"started_at\", \"right_valid_to\" " +
                "FROM \"analytics\".\"scores_wide\" WHERE ",
            "OFFSET 0) AS _wow_view",
        )
        viewPlan.fromSource.assert().doesNotContain("SELECT *")
        viewPlan.where.assert().doesNotContain("\"id\"")
        viewPlan.where.assert().contains("NOT isfinite(_wow_view.\"right_valid_to\")")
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
    fun `masked ordinary view without row restrictions fences with OFFSET 0 and pushes unmasked filters inside`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("right_valid_to"),
            DateDiffUnit.DAY,
        )
        val filter = AndFilter(
            listOf(
                EqualFilter(QueryField("id"), "s1"),
                IsNotNullFilter(QueryField("right_valid_to")),
                ExpressionFilter(span, ComparisonOperator.GT, 30.0),
            ),
        )
        val admitted = admitList(
            filter,
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("ord", MatchAllFilter),
                    DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
                ),
            ),
        )
        val viewTable = PostgresDatasetTable(table.schema, table.name, table.columns.values.toList(), isView = true)
        val params = SqlParameters()
        val plan = PostgresDatasetAccessPlan.of(dataset, admitted, viewTable, params, admitted.query.filter)
        plan.fromSource.assert().contains("WHERE ((\"id\" COLLATE \"C\") = ?) OFFSET 0) AS _wow_masked")
        plan.where.assert().doesNotContain("\"id\"")
        plan.where.assert().contains("_wow_masked.\"right_valid_to\" IS NOT NULL")
        plan.where.assert().contains("NOT isfinite(_wow_masked.\"right_valid_to\")")
        (plan.fromSource + plan.where).count { it == '?' }.assert().isEqualTo(
            params.statement("").parameters.size,
        )
    }

    @Test
    fun `fenced plans keep parameter counts exact on denied sources and MatchNoneFilter`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("right_valid_to"),
            DateDiffUnit.DAY,
        )
        val viewTable = PostgresDatasetTable(table.schema, table.name, table.columns.values.toList(), isView = true)

        val deniedAdmitted = admitList(
            AndFilter(listOf(EqualFilter(QueryField("id"), "s1"), ExpressionFilter(span, ComparisonOperator.GT, 30.0))),
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("ord", MatchNoneFilter),
                    DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
                ),
            ),
        )
        val deniedParams = SqlParameters()
        val deniedPlan = PostgresDatasetAccessPlan.of(
            dataset,
            deniedAdmitted,
            viewTable,
            deniedParams,
            deniedAdmitted.query.filter,
        )
        (deniedPlan.fromSource + deniedPlan.where).count { it == '?' }.assert().isEqualTo(
            deniedParams.statement("").parameters.size,
        )

        val matchNoneAdmitted = admitList(
            AndFilter(listOf(MatchNoneFilter, ExpressionFilter(span, ComparisonOperator.GT, 30.0))),
            AndFilter(
                listOf(
                    DatasetAccess.sourceRestriction("ord", EqualFilter(QueryField("department"), "sales")),
                    DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
                ),
            ),
        )
        val noneParams = SqlParameters()
        val nonePlan = PostgresDatasetAccessPlan.of(
            dataset,
            matchNoneAdmitted,
            table,
            noneParams,
            matchNoneAdmitted.query.filter,
        )
        (nonePlan.fromSource + nonePlan.where).count { it == '?' }.assert().isEqualTo(
            noneParams.statement("").parameters.size,
        )
    }

    @Test
    fun `fenced plans keep expression filters outside OFFSET 0`() {
        val span = AggregationExpression.DateDiff(
            QueryField("started_at"),
            QueryField("right_valid_to"),
            DateDiffUnit.DAY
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
        val viewTable = PostgresDatasetTable(table.schema, table.name, table.columns.values.toList(), isView = true)
        val exprFilter = AndFilter(
            listOf(
                EqualFilter(QueryField("id"), "s1"),
                nonFloatExpr,
                ExpressionFilter(span, ComparisonOperator.GT, 30.0)
            ),
        )
        fun assertOutside(admitted: AdmittedQuery<ListQuery>) {
            val params = SqlParameters()
            val plan = PostgresDatasetAccessPlan.of(dataset, admitted, viewTable, params, admitted.query.filter)
            plan.fromSource.assert().doesNotContain(" * ")
            plan.where.assert().contains(" * ")
            (plan.fromSource + plan.where).count { it == '?' }.assert().isEqualTo(params.statement("").parameters.size)
        }
        assertOutside(QueryAdmission.Trusted.list(ListQuery(exprFilter), schema()))
        assertOutside(
            admitList(
                exprFilter,
                AndFilter(
                    listOf(
                        DatasetAccess.sourceRestriction("ord", MatchAllFilter),
                        DatasetAccess.sourceRestriction("cust", EqualFilter(QueryField("region"), "east")),
                    ),
                ),
            ),
        )
    }
}
