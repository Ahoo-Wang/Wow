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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.util.UUID

/**
 * Docker PostgreSQL integration tests covering dataset filter compilation (NUL-byte guards, `text[]` array predicates,
 * typed `IN`/`NOT_IN` across bool/int/decimal/float/date/timestamp, computed `ExpressionFilter` + `DateDiff`,
 * owner/space/id system filters) and aggregations/pagination/cursors.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetFilterAndAccessIntegrationTest {
    private val schema = "ds_flt_" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val idAsc = listOf(Sort(QueryField("id"), Sort.Direction.ASC))
    private val t1Caller = QueryCaller.of(
        Caller.of(
            subject = "u1",
            tenantId = "t1",
            scope = Scope(ownerId = "owner-1", spaceId = "space-1"),
        ),
    )

    private val textCaller =
        QueryCaller.of(Caller.of(subject = "u1", tenantId = "t1", scope = Scope(ownerId = "owner-1")))

    @BeforeAll
    fun createTables() {
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE SCHEMA IF NOT EXISTS \"$schema\"")
                st.execute(
                    """
                    CREATE TABLE "$schema"."typed_orders" (
                        tenant_id text NOT NULL,
                        owner_id text NOT NULL,
                        space_id text NOT NULL,
                        id text NOT NULL,
                        title varchar(64),
                        code char(4),
                        qty integer,
                        price numeric(12, 2),
                        ratio double precision,
                        active boolean,
                        order_date date,
                        created_at timestamp,
                        shipped_at timestamptz,
                        tags text[]
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."typed_orders" VALUES
                    ('t1', 'owner-1', 'space-1', 'r1', 'Alpha Towel', 'A001', 10, 100.50, 0.75, true,
                     DATE '2026-09-25', TIMESTAMP '2026-09-25 10:00:00', TIMESTAMPTZ '2026-09-26 10:00:00Z',
                     ARRAY['vip', 'east']),
                    ('t1', 'owner-1', 'space-1', 'r2', 'Beta Soap',   'B002',  5,  25.00, 0.25, false,
                     DATE '2026-09-26', TIMESTAMP '2026-09-26 12:00:00', TIMESTAMPTZ '2026-09-28 12:00:00Z',
                     ARRAY[]::text[]),
                    ('t1', 'owner-2', 'space-2', 'r3', NULL,          NULL, NULL, NULL, NULL, NULL,
                     NULL, NULL, NULL, NULL)
                    """.trimIndent(),
                )
            }
        }
    }

    private fun bindings() =
        PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema = schema))

    private fun typedDataset(
        name: String = "typed_orders",
        withOwner: Boolean = false,
        withSpace: Boolean = false,
    ): QueryDataset = QueryDataset.of(DatasetName.of("analytics", name)) {
        tenant("tenant_id")
        if (withOwner) owner("owner_id")
        if (withSpace) space("space_id")
        identity("id")
        field("tenant_id") { types(QueryValueType.STRING) }
        if (withOwner) field("owner_id") { types(QueryValueType.STRING) }
        if (withSpace) field("space_id") { types(QueryValueType.STRING) }
        field("id") { types(QueryValueType.STRING) }
        field("title") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        field("code") {
            types(QueryValueType.STRING)
            nullable(true)
        }
        field("qty") {
            types(QueryValueType.INTEGER)
            nullable(true)
        }
        field("price") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
        field("ratio") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
        field("active") {
            types(QueryValueType.BOOLEAN)
            nullable(true)
        }
        field("order_date") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(true)
        }
        field("created_at") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(true)
        }
        field("shipped_at") {
            types(QueryValueType.STRING)
            semantic(Temporal.Date)
            nullable(true)
        }
        field("tags") {
            kind(QueryValueKind.ARRAY)
            items { types(QueryValueType.STRING) }
            nullable(true)
        }
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.typed_orders"))
    }

    private suspend fun listIds(
        engine: QueryEngine,
        dataset: QueryDataset,
        filter: FilterExpression,
        caller: QueryCaller = t1Caller,
    ): List<String> = checkNotNull(engine.datasets[dataset.name])
        .list(ListQuery(filter = filter, sort = idAsc, limit = 20), caller)
        .toList()
        .map { it["id"].asString() }

    @Test
    @Suppress("LongMethod")
    fun `dataset filters cover typed IN, arrays, NUL guards, expressions, dateDiff, and owner-space scoping`(): Unit =
        runBlocking {
            val dataset = typedDataset(withOwner = true, withSpace = true)
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset)), bindings())
                .build()

            // System filters: owner/space enforced + id/ids + NUL guard
            listIds(engine, dataset, MatchAllFilter).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, IdFilter("r1")).assert().containsExactly("r1")
            listIds(engine, dataset, IdFilter("r1\u0000x")).assert().isEmpty()
            listIds(engine, dataset, IdsFilter(listOf("r1", "r2", "bad\u0000"))).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, IdsFilter(listOf("bad\u0000"))).assert().isEmpty()
            listIds(engine, dataset, OwnerIdFilter("owner-1")).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, SpaceIdFilter("space-1")).assert().containsExactly("r1", "r2")

            // String NUL guards across eq, ne, in, notIn, range, between, contains/startsWith/endsWith
            listIds(engine, dataset, EqualFilter(QueryField("title"), "Alpha\u0000")).assert().isEmpty()
            listIds(
                engine,
                dataset,
                NotEqualFilter(QueryField("title"), "Alpha\u0000")
            ).assert().containsExactly("r1", "r2")
            listIds(
                engine,
                dataset,
                InFilter(QueryField("title"), listOf("Alpha Towel", "x\u0000"))
            ).assert().containsExactly("r1")
            listIds(engine, dataset, InFilter(QueryField("title"), listOf("x\u0000"))).assert().isEmpty()
            listIds(
                engine,
                dataset,
                NotInFilter(QueryField("title"), listOf("Alpha Towel", "x\u0000"))
            ).assert().containsExactly("r2")
            listIds(
                engine,
                dataset,
                NotInFilter(QueryField("title"), listOf("x\u0000"))
            ).assert().containsExactly("r1", "r2")
            listIds(
                engine,
                dataset,
                GreaterThanFilter(QueryField("title"), "Alpha\u0000")
            ).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, GreaterThanOrEqualFilter(QueryField("title"), "Beta\u0000"))
                .assert().containsExactly("r2")
            listIds(engine, dataset, LessThanFilter(QueryField("title"), "Beta\u0000")).assert().containsExactly("r1")
            listIds(engine, dataset, LessThanOrEqualFilter(QueryField("title"), "Alpha\u0000")).assert().isEmpty()
            listIds(
                engine,
                dataset,
                BetweenFilter(QueryField("title"), "A\u0000", "Z\u0000")
            ).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, ContainsFilter(QueryField("title"), "a\u0000")).assert().isEmpty()
            listIds(engine, dataset, StartsWithFilter(QueryField("title"), "A\u0000")).assert().isEmpty()
            listIds(engine, dataset, EndsWithFilter(QueryField("title"), "l\u0000")).assert().isEmpty()
            listIds(
                engine,
                dataset,
                ContainsFilter(QueryField("title"), "towel", StringComparison.CASE_INSENSITIVE),
            ).assert().containsExactly("r1")
            listIds(
                engine,
                dataset,
                StartsWithFilter(QueryField("title"), "beta", StringComparison.CASE_INSENSITIVE),
            ).assert().containsExactly("r2")
            listIds(
                engine,
                dataset,
                EndsWithFilter(QueryField("title"), "SOAP", StringComparison.CASE_INSENSITIVE),
            ).assert().containsExactly("r2")

            // Array predicates: eq (list & element & NUL), ne, in, notIn, containsAll, isEmpty, isNull, isNotNull
            val tags = QueryField("tags")
            listIds(engine, dataset, EqualFilter(tags, listOf("vip", "east"))).assert().containsExactly("r1")
            listIds(engine, dataset, EqualFilter(tags, listOf("vip\u0000"))).assert().isEmpty()
            listIds(engine, dataset, EqualFilter(tags, "vip")).assert().containsExactly("r1")
            listIds(engine, dataset, EqualFilter(tags, "vip\u0000")).assert().isEmpty()
            listIds(engine, dataset, NotEqualFilter(tags, "vip")).assert().containsExactly("r2")
            listIds(engine, dataset, InFilter(tags, listOf("east", "x\u0000"))).assert().containsExactly("r1")
            listIds(engine, dataset, InFilter(tags, listOf("x\u0000"))).assert().isEmpty()
            listIds(engine, dataset, NotInFilter(tags, listOf("east"))).assert().containsExactly("r2")
            listIds(engine, dataset, NotInFilter(tags, listOf("x\u0000"))).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, ContainsAllFilter(tags, listOf("vip", "east"))).assert().containsExactly("r1")
            listIds(engine, dataset, ContainsAllFilter(tags, listOf("vip\u0000"))).assert().isEmpty()
            listIds(engine, dataset, IsEmptyFilter(tags)).assert().containsExactly("r2")
            listIds(engine, dataset, IsNotNullFilter(tags)).assert().containsExactly("r1")
            listIds(engine, dataset, IsNullFilter(tags)).assert().containsExactly("r2")

            // Typed IN across boolean, integer (exact + decimal), decimal, float, date, timestamp, timestamptz, char
            listIds(engine, dataset, InFilter(QueryField("active"), listOf(true))).assert().containsExactly("r1")
            listIds(engine, dataset, InFilter(QueryField("qty"), listOf(10, 5))).assert().containsExactly("r1", "r2")
            listIds(
                engine,
                dataset,
                InFilter(QueryField("qty"), listOf(10L)),
            ).assert().containsExactly("r1")
            listIds(
                engine,
                dataset,
                InFilter(QueryField("price"), listOf(BigDecimal("100.50")))
            ).assert().containsExactly("r1")
            listIds(engine, dataset, InFilter(QueryField("ratio"), listOf(0.75))).assert().containsExactly("r1")
            listIds(
                engine,
                dataset,
                InFilter(QueryField("order_date"), listOf("2026-09-25"))
            ).assert().containsExactly("r1")
            listIds(
                engine,
                dataset,
                InFilter(QueryField("created_at"), listOf("2026-09-25T10:00:00Z"))
            ).assert().containsExactly("r1")
            listIds(
                engine,
                dataset,
                InFilter(QueryField("shipped_at"), listOf("2026-09-26T10:00:00Z"))
            ).assert().containsExactly("r1")
            listIds(engine, dataset, EqualFilter(QueryField("code"), "A001")).assert().containsExactly("r1")

            // Computed ExpressionFilter (Binary arithmetic + DateDiff) + NorFilter + OrFilter + MatchNone
            val revenue = AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField("qty")),
                AggregationExpression.Field(QueryField("price")),
            )
            listIds(
                engine,
                dataset,
                ExpressionFilter(revenue, me.ahoo.wow.api.query.ComparisonOperator.GT, 500.0),
            ).assert().containsExactly("r1")
            val leadDays = AggregationExpression.DateDiff(
                from = QueryField("created_at"),
                to = QueryField("shipped_at"),
                unit = DateDiffUnit.DAY,
            )
            listIds(
                engine,
                dataset,
                ExpressionFilter(leadDays, me.ahoo.wow.api.query.ComparisonOperator.GTE, 1.5),
            ).assert().containsExactly("r2")
            listIds(
                engine,
                dataset,
                NorFilter(listOf(EqualFilter(QueryField("id"), "r1"))),
            ).assert().containsExactly("r2")
            listIds(
                engine,
                dataset,
                OrFilter(listOf(EqualFilter(QueryField("id"), "r1"), EqualFilter(QueryField("id"), "r2"))),
            ).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, MatchNoneFilter).assert().isEmpty()

            // Aggregation over decimal/integer/float/computed expression + grouped date bucket + paged/cursor/count
            val gw = checkNotNull(engine.datasets[dataset.name])
            val agg = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    metrics = listOf(
                        AggregationMetric.Count.of("cnt"),
                        AggregationMetric.DistinctCount.of(AggregationExpression.Field(QueryField("code")), "dcnt"),
                        AggregationMetric.Percentile.of(AggregationExpression.Field(QueryField("price")), 0.5, "p50"),
                        AggregationMetric.AnyValue.of(QueryField("title"), "any_title"),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("qty")),
                            "sum_qty",
                        ),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.MIN,
                            AggregationExpression.Field(QueryField("qty")),
                            "min_qty",
                        ),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.MAX,
                            AggregationExpression.Field(QueryField("qty")),
                            "max_qty",
                        ),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("price")),
                            "sum_price",
                        ),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.AVG,
                            AggregationExpression.Field(QueryField("ratio")),
                            "avg_ratio",
                        ),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.STDDEV,
                            AggregationExpression.Field(QueryField("qty")),
                            "sd_qty",
                        ),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.VARIANCE,
                            AggregationExpression.Field(QueryField("qty")),
                            "var_qty",
                        ),
                        AggregationMetric.Numeric.of(AggregationFunction.SUM, revenue, "sum_rev"),
                    ),
                ),
                t1Caller,
            ).toList().single()
            agg["cnt"].asInt().assert().isEqualTo(2)
            agg["dcnt"].asInt().assert().isEqualTo(2)
            agg["sum_qty"].asInt().assert().isEqualTo(15)
            agg["min_qty"].asInt().assert().isEqualTo(5)
            agg["max_qty"].asInt().assert().isEqualTo(10)
            agg["sum_price"].decimalValue().compareTo(BigDecimal("125.50")).assert().isZero()

            val grouped = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(
                        AggregationGroup.DateHistogram.of(QueryField("created_at"), "day", AggregationDateUnit.DAY),
                        AggregationGroup.Terms.of(QueryField("code"), "code"),
                    ),
                    metrics = listOf(
                        AggregationMetric.Count.of("cnt"),
                        AggregationMetric.Numeric.of(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("qty")),
                            "sum_qty",
                        ),
                    ),
                    having = HavingExpression.Condition(
                        "sum_qty",
                        me.ahoo.wow.api.query.ComparisonOperator.GT,
                        BigDecimal("6"),
                    ),
                ),
                t1Caller,
            ).toList()
            grouped.assert().hasSize(1)
            grouped.single()["code"].asString().assert().isEqualTo("A001")

            gw.count(CountQuery(MatchAllFilter), t1Caller).count.assert().isEqualTo(2L)
            val exactPage = gw.paged(
                PagedQuery(MatchAllFilter, sort = idAsc, pagination = Pagination(1, 1), total = TotalMode.EXACT),
                t1Caller,
            )
            exactPage.total.assert().isEqualTo(2L)
            exactPage.list.map { it["id"].asString() }.assert().containsExactly("r1")
            val boundedPage = gw.paged(
                PagedQuery(MatchAllFilter, sort = idAsc, pagination = Pagination(1, 1), total = TotalMode.BOUNDED),
                t1Caller,
            )
            boundedPage.list.assert().hasSize(1)
            val firstCursor = gw.cursor(CursorQuery(MatchAllFilter, sort = idAsc, size = 1), t1Caller)
            firstCursor.list.map { it["id"].asString() }.assert().containsExactly("r1")
            val nextCursor = gw.cursor(
                CursorQuery(MatchAllFilter, sort = idAsc, size = 5, cursor = firstCursor.nextCursor),
                t1Caller,
            )
            nextCursor.list.map { it["id"].asString() }.assert().containsExactly("r2")
        }

    @Test
    fun `char(n), citext, varchar array and char(n) array columns read and filter as text and text array`(): Unit =
        runBlocking {
            createTextVariants()
            // Of a view the outer query reads the same columns, whose types PostgreSQL carries over.
            listOf(TEXT_VARIANTS, TEXT_VARIANTS_VIEW).forEach { relation ->
                val dataset = textVariants(relation)
                val engine = QueryEngine.Builder(Manifest())
                    .datasets(QueryDatasets(listOf(dataset)), bindings())
                    .build()
                val rows = checkNotNull(engine.datasets[dataset.name])
                    .list(ListQuery(MatchAllFilter, sort = idAsc), textCaller).toList()
                rows.map { it["owner_id"].asString() }.assert().containsExactly("owner-1", "owner-1")
                rows.map { it["code"].asString() }.assert().containsExactly("A1", "B2")
                rows.map { it["ci_label"].asString() }.assert().containsExactly("Beta", "alpha")
                rows.first()["vtags"].toList().map { it.asString() }.assert().containsExactly("vip", "east")
                rows.first()["ctags"].toList().map { it.asString() }.assert().containsExactly("aa", "bb")

                suspend fun ids(filter: FilterExpression) = listIds(engine, dataset, filter, textCaller)
                val code = QueryField("code")
                ids(EqualFilter(code, "A1")).assert().containsExactly("v1")
                ids(StartsWithFilter(code, "A")).assert().containsExactly("v1")
                ids(ContainsFilter(code, "2")).assert().containsExactly("v2")
                ids(EndsWithFilter(code, "2")).assert().containsExactly("v2")
                // By code point, as every string is compared: not as citext compares, whatever the case.
                val label = QueryField("ci_label")
                ids(EqualFilter(label, "Beta")).assert().containsExactly("v1")
                ids(EqualFilter(label, "beta")).assert().isEmpty()
                ids(StartsWithFilter(label, "al")).assert().containsExactly("v2")
                ids(ContainsFilter(label, "ET")).assert().isEmpty()
                ids(ContainsFilter(label, "ET", StringComparison.CASE_INSENSITIVE)).assert().containsExactly("v1")

                listOf(QueryField("vtags") to listOf("vip", "east"), QueryField("ctags") to listOf("aa", "bb"))
                    .forEach { (field, held) ->
                        ids(EqualFilter(field, held)).assert().containsExactly("v1")
                        ids(EqualFilter(field, held.first())).assert().containsExactly("v1")
                        ids(InFilter(field, held.take(1))).assert().containsExactly("v1")
                        ids(NotInFilter(field, held.take(1))).assert().containsExactly("v2")
                        ids(ContainsAllFilter(field, held)).assert().containsExactly("v1")
                    }
            }
        }

    @Test
    fun `a cursor follows the order of a char(n) and a citext column by code point`(): Unit = runBlocking {
        createTextVariants()
        listOf(TEXT_VARIANTS, TEXT_VARIANTS_VIEW).forEach { relation ->
            val dataset = textVariants(relation)
            val gateway = checkNotNull(
                QueryEngine.Builder(Manifest()).datasets(QueryDatasets(listOf(dataset)), bindings()).build()
                    .datasets[dataset.name],
            )
            listOf("code", "ci_label").forEach { field ->
                Sort.Direction.entries.forEach { direction ->
                    val sort = listOf(Sort(QueryField(field), direction)) + idAsc
                    val first = gateway.cursor(CursorQuery(MatchAllFilter, sort = sort, size = 1), textCaller)
                    val second = gateway.cursor(
                        CursorQuery(MatchAllFilter, sort = sort, size = 1, cursor = first.nextCursor),
                        textCaller,
                    )
                    // "Beta" is before "alpha" by code point, after it as citext orders them.
                    val ascending = listOf("v1", "v2")
                    (first.list + second.list).map { it["id"].asString() }.assert()
                        .describedAs("$relation by $field $direction")
                        .isEqualTo(if (direction == Sort.Direction.ASC) ascending else ascending.reversed())
                }
            }
        }
    }

    /** A table with a column of each type whose strings are read as `text`, and a view over it. */
    private fun createTextVariants() {
        val table = "\"$schema\".\"$TEXT_VARIANTS\""
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE EXTENSION IF NOT EXISTS citext WITH SCHEMA public")
                st.execute("DROP TABLE IF EXISTS $table CASCADE")
                st.execute(
                    """
                    CREATE TABLE $table (
                        tenant_id text NOT NULL,
                        owner_id char(10) NOT NULL,
                        id text NOT NULL,
                        code char(8) NOT NULL,
                        ci_label public.citext NOT NULL,
                        vtags varchar(16)[],
                        ctags char(4)[]
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO $table VALUES
                    ('t1', 'owner-1', 'v1', 'A1', 'Beta',  ARRAY['vip', 'east'], ARRAY['aa', 'bb']),
                    ('t1', 'owner-1', 'v2', 'B2', 'alpha', ARRAY['west'],        ARRAY['cc']),
                    ('t1', 'owner-2', 'v3', 'A1', 'Beta',  ARRAY['vip', 'east'], ARRAY['aa', 'bb'])
                    """.trimIndent(),
                )
                st.execute("CREATE VIEW \"$schema\".\"$TEXT_VARIANTS_VIEW\" AS SELECT * FROM $table")
            }
        }
    }

    private fun textVariants(relation: String): QueryDataset =
        QueryDataset.of(DatasetName.of("analytics", relation)) {
            tenant("tenant_id")
            owner("owner_id")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            storage(WowJson.mapper.createObjectNode().put("table", "$schema.$relation"))
            listOf("tenant_id", "owner_id", "id", "code", "ci_label").forEach { name ->
                field(name) { types(QueryValueType.STRING) }
            }
            listOf("vtags", "ctags").forEach { name ->
                field(name) {
                    kind(QueryValueKind.ARRAY)
                    items { types(QueryValueType.STRING) }
                    nullable(true)
                }
            }
        }

    private companion object {
        const val TEXT_VARIANTS = "text_variants"
        const val TEXT_VARIANTS_VIEW = "text_variants_view"
    }
}
