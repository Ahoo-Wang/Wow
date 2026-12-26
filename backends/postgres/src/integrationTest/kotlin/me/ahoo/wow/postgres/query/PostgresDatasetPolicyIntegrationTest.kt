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
import me.ahoo.wow.api.aggregate.AggregateType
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
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.QueryDataset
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
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/**
 * Docker PostgreSQL integration verification of [DatasetPolicyResolver] row filters, static [ColumnAction.MASK],
 * and fail-closed k-anonymity (`minGroupCount`) on a plain PostgreSQL dataset.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresDatasetPolicyIntegrationTest {
    private val schema = "ds_policy_" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val orderIdAsc = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))
    private val alice = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1", tenantLevel = true))

    @BeforeAll
    fun createFixtureTable() {
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE SCHEMA IF NOT EXISTS \"$schema\"")
                st.execute(
                    """
                    CREATE TABLE "$schema"."orders_policy" (
                        tenant_id text NOT NULL,
                        order_id text NOT NULL,
                        amount integer NOT NULL,
                        store_name text
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."orders_policy" VALUES
                    ('t1', 'o1', 100, 'NYC'),
                    ('t1', 'o2', 200, 'LAX'),
                    ('t1', 'o3', 300, 'SFO'),
                    ('t1', 'o4', 400, 'BOS')
                    """.trimIndent(),
                )
            }
        }
    }

    private fun bindings(): PostgresDatasetBindings =
        PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema = schema))

    private fun dataset(): QueryDataset = QueryDataset.of(AggregateType("analytics", "orders_policy")) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.orders_policy"))
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("store_name") {
            types(QueryValueType.STRING)
            nullable(true)
        }
    }

    private fun buildEngine(
        ds: QueryDataset,
        policyResolvers: List<DatasetPolicyResolver>,
    ): QueryEngine = QueryEngine.Builder(Manifest())
        .datasets(QueryDatasets(listOf(ds)), bindings())
        .datasetPolicyResolvers(policyResolvers)
        .build()

    @Test
    fun `dataset policy row filter, static ColumnAction MASK, and k-anonymity execute on Postgres`() =
        runBlocking<Unit> {
            val ds = dataset()
            val amountAttr: AccessAttribute.Single<Any, Int> = AccessAttribute.single(
                "amount",
                Int::class.javaObjectType,
            )
            val rowPolicy = DatasetPolicyResolver { _, _, _ ->
                DatasetPolicyDecision.of(
                    rowFilter = AccessPredicate.Comparison(amountAttr, AccessOperator.IN, listOf(100, 200, 300)),
                    columnActions = mapOf("store_name" to ColumnAction.MASK),
                )
            }
            val gwRow = checkNotNull(buildEngine(ds, listOf(rowPolicy)).datasets[ds.name])
            val rows = gwRow.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            rows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            rows.all { it["store_name"].asString() == "***" }.assert().isTrue()

            val kAnonPolicy = DatasetPolicyResolver { _, _, _ ->
                DatasetPolicyDecision.of(
                    rowFilter = AccessPredicate.Comparison(amountAttr, AccessOperator.IN, listOf(100, 200, 300)),
                    columnActions = mapOf("store_name" to ColumnAction.MASK),
                    minGroupCount = 2,
                )
            }
            val gwKAnon = checkNotNull(buildEngine(ds, listOf(kAnonPolicy)).datasets[ds.name])
            val denied = assertThrows<RuntimeException> {
                gwKAnon.list(ListQuery(MatchAllFilter, sort = orderIdAsc), alice).toList()
            }
            (denied as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

            assertThrows<RuntimeException> {
                gwKAnon.aggregate(
                    AggregationQuery(
                        filter = MatchAllFilter,
                        groupBy = listOf(AggregationGroup.Terms.of(QueryField("store_name"), "st")),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                    alice,
                ).toList()
            }

            // A sum over a NOT NULL column needs no count of its own: the column grants no IS NOT NULL test.
            val grouped = gwKAnon.aggregate(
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
            grouped.single()["n"].asLong().assert().isEqualTo(3L)
            grouped.single()["total"].asLong().assert().isEqualTo(600L)
            grouped.single().propertyNames().toList().assert().containsExactlyInAnyOrder("t", "n", "total")
            gwKAnon.count(CountQuery(EqualFilter(QueryField("order_id"), "o1")), alice).count.assert().isEqualTo(0L)
        }
}
