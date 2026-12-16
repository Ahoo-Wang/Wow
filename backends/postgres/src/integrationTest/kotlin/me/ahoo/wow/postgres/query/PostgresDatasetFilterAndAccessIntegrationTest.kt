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

@file:OptIn(ExperimentalWowApi::class)

package me.ahoo.wow.postgres.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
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
 * owner/space/id system filters) and wide-table `__access_*` plans (`StartsWith`, `ContainsAll`, `In`, `Or`, `Nor`,
 * `IsNull`, `IsNotNull`, `MatchNone` across `PRIMARY`, `LEFT + RESTRICT`, and `LEFT + MASK_COLUMNS`).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetFilterAndAccessIntegrationTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val schema = "ds_flt_" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val idAsc = listOf(Sort(QueryField("id"), Sort.Direction.ASC))
    private val t1Caller = QueryCaller.of(
        Caller.of(
            subject = "u1",
            tenantId = "t1",
            scope = Scope(ownerId = "owner-1", spaceId = "space-1"),
            attributes = mapOf(
                "orgPrefix" to listOf("corp/east"),
                "teams" to listOf("sales", "vip"),
                "regions" to listOf("east", "north"),
            ),
        ),
    )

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
                        tags text[],
                        __access_ord_org text,
                        __access_ord_teams text[],
                        __access_ord__raw text,
                        __access_cust_region text,
                        __access_cust_teams text[],
                        __access_cust__raw text
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."typed_orders" VALUES
                    ('t1', 'owner-1', 'space-1', 'r1', 'Alpha Towel', 'A001', 10, 100.50, 0.75, true,
                     DATE '2026-09-25', TIMESTAMP '2026-09-25 10:00:00', TIMESTAMPTZ '2026-09-26 10:00:00Z',
                     ARRAY['vip', 'east'], 'corp/east/sh', ARRAY['sales', 'vip'], '{"org":"corp/east/sh"}',
                     'east', ARRAY['sales', 'vip'], '{"region":"east"}'),
                    ('t1', 'owner-1', 'space-1', 'r2', 'Beta Soap',   'B002',  5,  25.00, 0.25, false,
                     DATE '2026-09-26', TIMESTAMP '2026-09-26 12:00:00', TIMESTAMPTZ '2026-09-28 12:00:00Z',
                     ARRAY[]::text[], 'corp/east/hz', ARRAY['sales'], '{"org":"corp/east/hz"}',
                     'west', ARRAY['ops'], '{"region":"west"}'),
                    ('t1', 'owner-2', 'space-2', 'r3', NULL,          NULL, NULL, NULL, NULL, NULL,
                     NULL, NULL, NULL, NULL, 'corp/west/cd', ARRAY['ops'], '{"org":"corp/west/cd"}',
                     NULL, NULL, NULL)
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
        sources: List<QueryDatasetAccessSource> = emptyList(),
    ): QueryDataset = QueryDataset.of(AggregateType("analytics", name)) {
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
        sources.forEach { accessSource(it) }
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.typed_orders"))
    }

    private suspend fun listIds(
        engine: QueryEngine,
        dataset: QueryDataset,
        filter: me.ahoo.wow.api.query.FilterExpression,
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
            listIds(engine, dataset, IsNotNullFilter(tags)).assert().containsExactly("r1", "r2")
            listIds(engine, dataset, IsNullFilter(tags)).assert().isEmpty()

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
                        AggregationMetric.Any.of(QueryField("title"), "any_title"),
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
    @Suppress("LongMethod")
    fun `dataset access plans compile StartsWith, In, Contains, Or, and Not predicates for PRIMARY and LEFT MASK_COLUMNS`(): Unit =
        runBlocking {
            val orgAttr = AccessAttribute.single<OrderState, String>("org", String::class.java)
            val ordTeams = AccessAttribute.multiple<OrderState, String>("teams", String::class.java)
            val custRegion = AccessAttribute.single<CustomerState, String>("region", String::class.java)
            val custTeams = AccessAttribute.multiple<CustomerState, String>("teams", String::class.java)

            val orderRule = accessPolicy<OrderState> {
                read(
                    allOf(
                        orgAttr startsWith callerClaim("orgPrefix"),
                        anyOf(
                            ordTeams contains callerClaim("teams"),
                            not(orgAttr eq "corp/blocked"),
                        ),
                    ),
                )
                write(denyAll())
            }.readRule!!

            val custRule = accessPolicy<CustomerState> {
                read(
                    allOf(
                        custRegion isIn callerClaims("regions"),
                        custTeams contains "sales",
                    ),
                )
                write(denyAll())
            }.readRule!!

            val dataset = typedDataset(
                name = "typed_orders_access",
                sources = listOf(
                    QueryDatasetAccessSource(
                        alias = "ord",
                        aggregate = AggregateType("shop", "order"),
                        role = DatasetAccessSourceRole.PRIMARY,
                        mode = DatasetJoinAccessMode.RESTRICT,
                        accessColumnPrefix = "__access_ord_",
                        rawAccessColumn = "__access_ord__raw",
                        accessRule = orderRule,
                    ),
                    QueryDatasetAccessSource(
                        alias = "cust",
                        aggregate = AggregateType("crm", "customer"),
                        role = DatasetAccessSourceRole.LEFT,
                        mode = DatasetJoinAccessMode.MASK_COLUMNS,
                        accessColumnPrefix = "__access_cust_",
                        rawAccessColumn = "__access_cust__raw",
                        dependentColumns = setOf("title", "tags"),
                        accessRule = custRule,
                    ),
                ),
            )
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset)), bindings())
                .build()

            val rows = checkNotNull(engine.datasets[dataset.name])
                .list(ListQuery(filter = MatchAllFilter, sort = idAsc, limit = 10), t1Caller)
                .toList()
            // r3 excluded by primary org prefix (`corp/west/cd`); r1 & r2 kept; r2's customer columns masked
            rows.map { it["id"].asString() }.assert().containsExactly("r1", "r2")
            rows[0]["title"].asString().assert().isEqualTo("Alpha Towel")
            rows[1]["title"].isNull.assert().isTrue()

            // Denied caller on primary sees zero rows (MatchNone)
            val noClaims = QueryCaller.of(Caller.of(subject = "nobody", tenantId = "t1"))
            listIds(engine, dataset, MatchAllFilter, caller = noClaims).assert().isEmpty()
        }
}
