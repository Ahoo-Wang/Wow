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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.result.FrameworkCodes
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
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Docker PostgreSQL integration verification of wide-table views with inlined hidden `__access_*` columns across
 * `LEFT + MASK_COLUMNS` (GMV preservation + anti-probing), `LEFT + RESTRICT` (`allowUnmatched`), `INNER`,
 * `REFERENCE_ONLY`, and Layer 3 [DatasetPolicyResolver] (`AND` + k-anonymity).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetJoinAccessIntegrationTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)
    private data class StoreState(val id: String)

    private val schema = "join_access_" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val storeType = AggregateType("org", "store")

    private val deptAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("department", String::class.java)
    private val regionAttr: AccessAttribute.Single<CustomerState, String> =
        AccessAttribute.single("region", String::class.java)
    private val storeRegionAttr: AccessAttribute.Single<StoreState, String> =
        AccessAttribute.single("region", String::class.java)

    private val orderRule = checkNotNull(
        accessPolicy<OrderState> {
            read(deptAttr eq callerClaim("dept"))
            write(denyAll())
        }.readRule,
    )
    private val customerRule = checkNotNull(
        accessPolicy<CustomerState> {
            read(regionAttr eq callerClaim("region"))
            write(denyAll())
        }.readRule,
    )
    private val storeRule = checkNotNull(
        accessPolicy<StoreState> {
            read(storeRegionAttr eq callerClaim("region"))
            write(denyAll())
        }.readRule,
    )

    private val orderIdAsc = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))
    private val alice = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            attributes = mapOf("dept" to listOf("sales"), "region" to listOf("east")),
        ),
    )

    @BeforeAll
    fun createFixtureView() {
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE SCHEMA IF NOT EXISTS \"$schema\"")
                st.execute(
                    """
                    CREATE TABLE "$schema"."orders_wide" (
                        tenant_id text NOT NULL,
                        order_id text NOT NULL,
                        amount integer NOT NULL,
                        customer_tier text,
                        customer_tags text[],
                        store_name text,
                        __access_ord_department text,
                        __access_ord__raw text,
                        __access_cust_region text,
                        __access_cust__raw text,
                        __access_st_region text,
                        __access_st__raw text
                    )
                    """.trimIndent(),
                )
                // o1: sales + east customer (authorized) + east store
                // o2: sales + west customer (unauthorized right-side -> masked to NULL/[] in MASK_COLUMNS) + east store
                // o3: sales + unmatched customer (NULL __access_cust__raw) + east store
                // o4: ops (unauthorized primary order -> excluded) + east customer + east store
                st.execute(
                    """
                    INSERT INTO "$schema"."orders_wide" VALUES
                    ('t1', 'o1', 100, 'gold',   ARRAY['vip','east'], 'NYC', 'sales', '{"department":"sales"}', 'east', '{"region":"east"}', 'east', '{"region":"east"}'),
                    ('t1', 'o2', 200, 'secret', ARRAY['vip','west'], 'NYC', 'sales', '{"department":"sales"}', 'west', '{"region":"west"}', 'east', '{"region":"east"}'),
                    ('t1', 'o3', 300, NULL,     NULL,                'NYC', 'sales', '{"department":"sales"}', NULL,   NULL,                 'east', '{"region":"east"}'),
                    ('t1', 'o4', 400, 'gold',   ARRAY['ops'],        'NYC', 'ops',   '{"department":"ops"}',   'east', '{"region":"east"}', 'east', '{"region":"east"}')
                    """.trimIndent(),
                )
            }
        }
    }

    private fun bindings(): PostgresDatasetBindings =
        PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema = schema))

    private fun buildEngine(
        dataset: QueryDataset,
        policyResolvers: List<DatasetPolicyResolver> = emptyList(),
    ): QueryEngine = QueryEngine.Builder(Manifest())
        .datasets(QueryDatasets(listOf(dataset)), bindings())
        .datasetPolicyResolvers(policyResolvers)
        .build()

    private fun wideDataset(
        name: String,
        sources: List<QueryDatasetAccessSource>,
    ): QueryDataset = QueryDataset.of(AggregateType("analytics", name)) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.orders_wide"))
        sources.forEach(::accessSource)
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("customer_tier") { types(QueryValueType.STRING) }
        field("customer_tags") {
            kind(QueryValueKind.ARRAY)
            items { types(QueryValueType.STRING) }
        }
        field("store_name") { types(QueryValueType.STRING) }
    }

    @Test
    @Suppress("LongMethod")
    fun `LEFT MASK_COLUMNS preserves GMV, masks unauthorized right-side scalar and array columns, and blocks probing`() =
        runBlocking<Unit> {
            val ds = wideDataset(
                "mask_wide",
                listOf(
                    QueryDatasetAccessSource(
                        alias = "ord",
                        aggregate = orderType,
                        role = DatasetAccessSourceRole.PRIMARY,
                        mode = DatasetJoinAccessMode.RESTRICT,
                        accessColumnPrefix = "__access_ord_",
                        rawAccessColumn = "__access_ord__raw",
                        ownership = Ownership.TENANT,
                        accessRule = orderRule,
                    ),
                    QueryDatasetAccessSource(
                        alias = "cust",
                        aggregate = customerType,
                        role = DatasetAccessSourceRole.LEFT,
                        mode = DatasetJoinAccessMode.MASK_COLUMNS,
                        accessColumnPrefix = "__access_cust_",
                        rawAccessColumn = "__access_cust__raw",
                        ownership = Ownership.TENANT,
                        accessRule = customerRule,
                        dependentColumns = setOf("customer_tier", "customer_tags"),
                    ),
                    QueryDatasetAccessSource(
                        alias = "st",
                        aggregate = storeType,
                        role = DatasetAccessSourceRole.LEFT,
                        mode = DatasetJoinAccessMode.REFERENCE_ONLY,
                        ownership = Ownership.TENANT,
                        accessRule = storeRule,
                    ),
                ),
            )
            val gw = checkNotNull(buildEngine(ds).datasets[ds.name])

            // 1. List returns o1, o2, o3 (o4 excluded by PRIMARY). o2's customer_tier is NULL and customer_tags is [].
            val rows = gw.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            rows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            rows[0]["customer_tier"].asString().assert().isEqualTo("gold")
            rows[0]["customer_tags"].size().assert().isEqualTo(2)
            rows[1]["customer_tier"].isNull.assert().isTrue()
            rows[1]["customer_tags"].size().assert().isEqualTo(0)
            rows[2]["customer_tier"].isNull.assert().isTrue()

            // 2. GMV total preserves all 3 sales orders: 100 + 200 + 300 = 600.
            val gmv = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "gmv",
                        ),
                    ),
                ),
                alice,
            ).toList()
            gmv.single()["gmv"].asLong().assert().isEqualTo(600L)

            // 3. Anti-probing: WHERE customer_tier = 'secret' returns 0 rows; != 'secret' returns all 3 rows (o2 behaves
            //    indistinguishably from NULL, matching NE semantics alongside unmatched o3).
            gw.count(CountQuery(EqualFilter(QueryField("customer_tier"), "secret")), alice).count.assert().isEqualTo(0L)
            gw.count(
                CountQuery(NotEqualFilter(QueryField("customer_tier"), "secret")),
                alice
            ).count.assert().isEqualTo(3L)

            // 4. GROUP BY customer_tier never leaks 'secret' bucket!
            val buckets = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(AggregationGroup.Terms.of(QueryField("customer_tier"), "tier")),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "gmv",
                        ),
                    ),
                ),
                alice,
            ).toList()
            buckets.mapNotNull { it["tier"]?.takeIf { n -> !n.isNull }?.asString() }.assert().containsExactly("gold")
            buckets.sumOf { it["gmv"].asLong() }.assert().isEqualTo(600L)
        }

    @Test
    @Suppress("LongMethod")
    fun `LEFT RESTRICT (allowUnmatched true and false), INNER JOIN, and Layer 3 AND + k-anonymity execute on Postgres`() =
        runBlocking<Unit> {
            val primaryOrd = QueryDatasetAccessSource(
                alias = "ord",
                aggregate = orderType,
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_ord_",
                rawAccessColumn = "__access_ord__raw",
                ownership = Ownership.TENANT,
                accessRule = orderRule,
            )

            // 1. LEFT RESTRICT allowUnmatched = true keeps o1 (authorized) and o3 (unmatched), excludes o2 & o4.
            val dsKeepUnmatched = wideDataset(
                "restrict_unmatched_true",
                listOf(
                    primaryOrd,
                    QueryDatasetAccessSource(
                        alias = "cust",
                        aggregate = customerType,
                        role = DatasetAccessSourceRole.LEFT,
                        mode = DatasetJoinAccessMode.RESTRICT,
                        accessColumnPrefix = "__access_cust_",
                        rawAccessColumn = "__access_cust__raw",
                        ownership = Ownership.TENANT,
                        accessRule = customerRule,
                        allowUnmatched = true,
                    ),
                ),
            )
            val rowsTrue = checkNotNull(buildEngine(dsKeepUnmatched).datasets[dsKeepUnmatched.name])
                .list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            rowsTrue.map { it["order_id"].asString() }.assert().containsExactly("o1", "o3")

            // 2. LEFT RESTRICT allowUnmatched = false (and INNER) returns only o1.
            val dsDropUnmatched = wideDataset(
                "restrict_unmatched_false",
                listOf(
                    primaryOrd,
                    QueryDatasetAccessSource(
                        alias = "cust",
                        aggregate = customerType,
                        role = DatasetAccessSourceRole.INNER,
                        mode = DatasetJoinAccessMode.RESTRICT,
                        accessColumnPrefix = "__access_cust_",
                        rawAccessColumn = "__access_cust__raw",
                        ownership = Ownership.TENANT,
                        accessRule = customerRule,
                        allowUnmatched = false,
                    ),
                ),
            )
            val rowsFalse = checkNotNull(buildEngine(dsDropUnmatched).datasets[dsDropUnmatched.name])
                .list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            rowsFalse.map { it["order_id"].asString() }.assert().containsExactly("o1")

            // 3. Layer 3 AND row filter + MASK on row-level list, and fail-closed k-anonymity when minGroupCount = 2.
            val amountAttr: AccessAttribute.Single<Any, Int> = AccessAttribute.single(
                "amount",
                Int::class.javaObjectType
            )
            val layer3Row = DatasetPolicyResolver { _, _, _ ->
                DatasetPolicyDecision.of(
                    rowFilter = AccessPredicate.Comparison(amountAttr, AccessOperator.IN, listOf(100, 200, 300)),
                    columnActions = mapOf("store_name" to ColumnAction.MASK),
                )
            }
            val gwLayer3Row = checkNotNull(
                buildEngine(dsKeepUnmatched, listOf(layer3Row)).datasets[dsKeepUnmatched.name],
            )
            val l3Rows = gwLayer3Row.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            l3Rows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o3")
            l3Rows.all { it["store_name"].asString() == "***" }.assert().isTrue()

            val layer3KAnon = DatasetPolicyResolver { _, _, _ ->
                DatasetPolicyDecision.of(
                    rowFilter = AccessPredicate.Comparison(amountAttr, AccessOperator.IN, listOf(100, 200, 300)),
                    columnActions = mapOf("store_name" to ColumnAction.MASK),
                    minGroupCount = 2,
                )
            }
            val gwLayer3 = checkNotNull(
                buildEngine(dsKeepUnmatched, listOf(layer3KAnon)).datasets[dsKeepUnmatched.name],
            )
            val denied = org.junit.jupiter.api.assertThrows<RuntimeException> {
                gwLayer3.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            }
            (denied as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

            // Grouping by a MASKed column (store_name) is rejected; grouping by tenant_id ('t1' has 2 rows: o1 & o3)
            // passes minGroupCount = 2; COUNT on o1 alone (1 < 2) is suppressed to 0!
            org.junit.jupiter.api.assertThrows<RuntimeException> {
                gwLayer3.aggregate(
                    AggregationQuery(
                        filter = MatchAllFilter,
                        groupBy = listOf(AggregationGroup.Terms.of(QueryField("store_name"), "st")),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                    alice,
                ).toList()
            }
            // A sum over a NOT NULL column needs no count of its own: the column grants no IS NOT NULL test.
            val grouped = gwLayer3.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(AggregationGroup.Terms.of(QueryField("tenant_id"), "t")),
                    metrics = listOf(
                        AggregationMetric.Count("n"),
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "total",
                        ),
                    ),
                ),
                alice,
            ).toList()
            grouped.single()["n"].asLong().assert().isEqualTo(2L)
            grouped.single().propertyNames().toList().assert().containsExactlyInAnyOrder("t", "n", "total")
            gwLayer3.count(CountQuery(EqualFilter(QueryField("order_id"), "o1")), alice).count.assert().isEqualTo(0L)
        }
}
