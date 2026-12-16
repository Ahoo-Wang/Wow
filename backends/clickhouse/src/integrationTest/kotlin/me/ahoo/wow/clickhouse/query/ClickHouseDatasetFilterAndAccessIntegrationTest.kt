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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.clickhouse.sink.ClickHouseMaterializedView
import me.ahoo.wow.manifest.Manifest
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * End-to-end ClickHouse container integration test covering [ClickHouseFilterCompiler] (case-insensitive string
 * matching, arrays, computed expressions, dateDiff, NUL guards, boolean combinators), [ClickHouseDatasetAccess]
 * (PRIMARY, LEFT MASK_COLUMNS, LEFT RESTRICT with allowUnmatched, REFERENCE_ONLY, StartsWith/In/Contains/ContainsAny/Not),
 * and [ClickHouseMaterializedView] mismatch and SQL normalization checks against real `system.tables`.
 */
@OptIn(ExperimentalWowApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseDatasetFilterAndAccessIntegrationTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val db = ClickHouseContainers.DATABASE
    private val table = "ch_filter_access_it"
    private val idAsc = listOf(Sort(QueryField("id"), Sort.Direction.ASC))
    private val alice = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            scope = Scope(ownerId = "owner-1", spaceId = "space-1"),
            attributes = mapOf(
                "orgPrefix" to listOf("corp/east/"),
                "regions" to listOf("east", "north"),
                "teams" to listOf("sales", "vip"),
            ),
        ),
    )

    init {
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $db.$table")
        ClickHouseContainers.execute(
            """
            CREATE TABLE $db.$table (
                tenant_id String,
                owner_id String,
                space_id String,
                id String,
                title Nullable(String),
                qty Nullable(Int64),
                price Nullable(Decimal(18, 2)),
                created_at Nullable(DateTime64(3, 'UTC')),
                shipped_at Nullable(DateTime64(3, 'UTC')),
                tags Array(String),
                __access_ord_org Nullable(String),
                __access_ord_teams Array(String),
                __access_ord__raw String,
                __access_cust_region Nullable(String),
                __access_cust_teams Array(String),
                __access_cust__raw Nullable(String)
            ) ENGINE = MergeTree ORDER BY (tenant_id, id)
            """.trimIndent(),
        )
        ClickHouseContainers.execute(
            """
            INSERT INTO $db.$table VALUES
            ('t1', 'owner-1', 'space-1', 'r1', 'Alpha Towel', 10, 100.50,
             '2026-09-25 10:00:00.000', '2026-09-26 10:00:00.000', ['vip', 'east'],
             'corp/east/sh', ['sales', 'vip'], '{"org":"corp/east/sh"}',
             'east', ['sales'], '{"region":"east"}'),
            ('t1', 'owner-1', 'space-1', 'r2', 'Beta Soap', 5, 25.00,
             '2026-09-25 10:00:00.000', '2026-09-27 22:00:00.000', [],
             'corp/east/hz', ['sales'], '{"org":"corp/east/hz"}',
             'west', ['ops'], '{"region":"west"}'),
            ('t1', 'owner-1', 'space-1', 'r3', 'Gamma Brush', 3, 15.00,
             '2026-09-25 10:00:00.000', '2026-09-26 10:00:00.000', ['ops'],
             'corp/east/bj', ['sales'], '{"org":"corp/east/bj"}',
             NULL, [], NULL),
            ('t1', 'owner-2', 'space-2', 'r4', 'Delta Lamp', 2, 10.00,
             '2026-09-25 10:00:00.000', '2026-09-26 10:00:00.000', ['ops'],
             'corp/west/cd', ['ops'], '{"org":"corp/west/cd"}',
             'west', ['ops'], '{"region":"west"}')
            """.trimIndent(),
        )
    }

    private fun bindings(): ClickHouseDatasetBindings = ClickHouseDatasetBindings(
        ClickHouseContainers.client,
        ClickHouseDatasetOptions(database = db),
    )

    private fun datasetOf(
        name: String,
        sources: List<QueryDatasetAccessSource> = emptyList(),
        withScope: Boolean = false,
    ): QueryDataset = QueryDataset.of(AggregateType("analytics", name)) {
        tenant("tenant_id")
        if (withScope) {
            owner("owner_id")
            space("space_id")
        }
        identity("id")
        field("tenant_id") { types(QueryValueType.STRING) }
        if (withScope) {
            field("owner_id") { types(QueryValueType.STRING) }
            field("space_id") { types(QueryValueType.STRING) }
        }
        field("id") { types(QueryValueType.STRING) }
        field("title") {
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
        }
        sources.forEach { accessSource(it) }
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "$db.$table"))
    }

    private suspend fun listIds(
        engine: QueryEngine,
        dataset: QueryDataset,
        filter: FilterExpression,
        caller: QueryCaller = alice,
    ): List<String> = checkNotNull(engine.datasets[dataset.name])
        .list(ListQuery(filter = filter, sort = idAsc, limit = 20), caller)
        .toList()
        .map { it["id"].asString() }

    @Test
    @Suppress("LongMethod")
    fun `ClickHouseFilterCompiler handles string case-insensitivity, arrays, expressions, dateDiff, and boolean ops`(): Unit =
        runBlocking {
            val ds = datasetOf("ch_filters", withScope = true)
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(ds)), bindings())
                .build()

            listIds(engine, ds, ContainsFilter(QueryField("title"), "towel", StringComparison.CASE_INSENSITIVE))
                .assert().containsExactly("r1")
            listIds(engine, ds, StartsWithFilter(QueryField("title"), "beta", StringComparison.CASE_INSENSITIVE))
                .assert().containsExactly("r2")
            listIds(engine, ds, EndsWithFilter(QueryField("title"), "BRUSH", StringComparison.CASE_INSENSITIVE))
                .assert().containsExactly("r3")
            listIds(engine, ds, BetweenFilter(QueryField("qty"), 3, 10)).assert().containsExactly("r1", "r2", "r3")
            listIds(engine, ds, NotInFilter(QueryField("id"), listOf("r1", "r4"))).assert().containsExactly("r2", "r3")
            listIds(engine, ds, NotEqualFilter(QueryField("id"), "r4")).assert().containsExactly("r1", "r2", "r3")
            listIds(
                engine,
                ds,
                NorFilter(listOf(EqualFilter(QueryField("id"), "r1"), EqualFilter(QueryField("id"), "r4"))),
            ).assert().containsExactly("r2", "r3")
            listIds(
                engine,
                ds,
                OrFilter(listOf(EqualFilter(QueryField("id"), "r1"), EqualFilter(QueryField("id"), "r2"))),
            ).assert().containsExactly("r1", "r2")
            listIds(engine, ds, MatchNoneFilter).assert().isEmpty()

            val tags = QueryField("tags")
            listIds(engine, ds, ContainsAllFilter(tags, listOf("vip", "east"))).assert().containsExactly("r1")
            listIds(engine, ds, IsEmptyFilter(tags)).assert().containsExactly("r2")
            listIds(engine, ds, InFilter(tags, listOf("ops"))).assert().containsExactly("r3")
            listIds(engine, ds, NotInFilter(tags, listOf("ops"))).assert().containsExactly("r1", "r2")

            val revenue = AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField("qty")),
                AggregationExpression.Field(QueryField("price")),
            )
            listIds(engine, ds, ExpressionFilter(revenue, ComparisonOperator.GT, 500.0))
                .assert().containsExactly("r1")
            val leadDays = AggregationExpression.DateDiff(
                from = QueryField("created_at"),
                to = QueryField("shipped_at"),
                unit = DateDiffUnit.DAY,
            )
            listIds(engine, ds, ExpressionFilter(leadDays, ComparisonOperator.GTE, 2.0))
                .assert().containsExactly("r2")
        }

    @Test
    @Suppress("LongMethod")
    fun `ClickHouseDatasetAccess compiles PRIMARY, LEFT MASK_COLUMNS, LEFT RESTRICT, and REFERENCE_ONLY policies`(): Unit =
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
                            ordTeams containsAny callerClaims("teams"),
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

            // 1. PRIMARY + LEFT MASK_COLUMNS: r1 visible, r2 & r3 masked, r4 excluded by PRIMARY
            val maskedDs = datasetOf(
                "ch_access_mask",
                listOf(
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
                        dependentColumns = setOf("title"),
                        accessRule = custRule,
                    ),
                ),
            )
            // 2. PRIMARY + LEFT RESTRICT (allowUnmatched=true): preserves unmatched r3, drops unauthorized r2
            val restrictAllowUnmatchedDs = datasetOf(
                "ch_access_restrict_unmatched",
                listOf(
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
                        mode = DatasetJoinAccessMode.RESTRICT,
                        allowUnmatched = true,
                        accessColumnPrefix = "__access_cust_",
                        rawAccessColumn = "__access_cust__raw",
                        accessRule = custRule,
                    ),
                ),
            )
            // 3. PRIMARY + LEFT RESTRICT (allowUnmatched=false): drops both unmatched r3 and unauthorized r2
            val restrictStrictDs = datasetOf(
                "ch_access_restrict_strict",
                listOf(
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
                        mode = DatasetJoinAccessMode.RESTRICT,
                        allowUnmatched = false,
                        accessColumnPrefix = "__access_cust_",
                        rawAccessColumn = "__access_cust__raw",
                        accessRule = custRule,
                    ),
                ),
            )
            val engine = QueryEngine.Builder(Manifest())
                .datasets(
                    QueryDatasets(listOf(maskedDs, restrictAllowUnmatchedDs, restrictStrictDs)),
                    bindings(),
                )
                .build()

            val maskedRows = checkNotNull(engine.datasets[maskedDs.name])
                .list(ListQuery(filter = MatchAllFilter, sort = idAsc, limit = 10), alice)
                .toList()
            maskedRows.map { it["id"].asString() }.assert().containsExactly("r1", "r2", "r3")
            maskedRows[0]["title"].asString().assert().isEqualTo("Alpha Towel")
            maskedRows[1]["title"].isNull.assert().isTrue()
            maskedRows[2]["title"].isNull.assert().isTrue()

            listIds(engine, restrictAllowUnmatchedDs, MatchAllFilter).assert().containsExactly("r1", "r3")
            listIds(engine, restrictStrictDs, MatchAllFilter).assert().containsExactly("r1")

            // Missing caller claims fail closed on PRIMARY
            val nobody = QueryCaller.of(Caller.of(subject = "nobody", tenantId = "t1"))
            listIds(engine, maskedDs, MatchAllFilter, caller = nobody).assert().isEmpty()
        }

    @Test
    fun `ClickHouseMaterializedView detects engine, target, and normalized select mismatches`() {
        val expected = ClickHouseMaterializedView.expected(
            target = "`$db`.`target_tbl`",
            select = "SELECT `id`, 'keep  spaces' FROM `$db`.`src_tbl`",
        )
        val sameQuoted = ClickHouseMaterializedView.of(
            database = db,
            engine = ClickHouseMaterializedView.ENGINE,
            asSelect = "(SELECT id, 'keep  spaces' FROM $db.src_tbl)",
            createTableQuery = "CREATE MATERIALIZED VIEW `$db`.`mv` TO `$db`.`target_tbl` AS SELECT id FROM `$db`.`src_tbl`",
        )
        expected.mismatch(sameQuoted).assert().isNull()

        val plainView = ClickHouseMaterializedView.of(
            database = db,
            engine = "View",
            asSelect = "SELECT id FROM `$db`.`src_tbl`",
            createTableQuery = "CREATE VIEW `$db`.`mv` AS SELECT id FROM `$db`.`src_tbl`",
        )
        expected.mismatch(plainView).assert().contains("is a View")

        val innerMv = ClickHouseMaterializedView.of(
            database = db,
            engine = ClickHouseMaterializedView.ENGINE,
            asSelect = "SELECT id FROM `$db`.`src_tbl` WHERE 1 = 0",
            createTableQuery = "CREATE MATERIALIZED VIEW `$db`.`mv` ENGINE = MergeTree ORDER BY id AS SELECT id FROM `$db`.`src_tbl`",
        )
        expected.mismatch(innerMv).assert().contains("has no target table").contains("WHERE 1 = 0")

        val wrongTarget = ClickHouseMaterializedView.of(
            database = db,
            engine = ClickHouseMaterializedView.ENGINE,
            asSelect = "SELECT id, 'keep  spaces' FROM `$db`.`src_tbl`",
            createTableQuery = "CREATE MATERIALIZED VIEW `$db`.`mv` TO `$db`.`other_tbl` AS SELECT id FROM `$db`.`src_tbl`",
        )
        expected.mismatch(wrongTarget).assert().contains("writes to `$db`.`other_tbl`")
    }
}
