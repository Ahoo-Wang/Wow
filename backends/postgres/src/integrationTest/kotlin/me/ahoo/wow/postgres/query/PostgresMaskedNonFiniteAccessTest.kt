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
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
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
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/**
 * Verifies that on PostgreSQL, a `MASK_COLUMNS` + row-restricting (`PRIMARY`) dataset never flattens an outer float
 * guard ahead of a row-access policy (even with a large `IN` list) and never leaks a hidden or masked `NaN` row as a
 * 500 error, while still refusing an authorized visible `NaN` row (#10747).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresMaskedNonFiniteAccessTest {
    private data class OrderState(val id: String)
    private data class CustomerState(val id: String)

    private val schema = "mask_nan_" + UUID.randomUUID().toString().replace("-", "").take(10)
    private val orderType = AggregateType("shop", "order")
    private val customerType = AggregateType("crm", "customer")
    private val deptAttr = AccessAttribute.single<OrderState, String>("department", String::class.java)
    private val regionAttr = AccessAttribute.single<CustomerState, String>("region", String::class.java)
    private val orderRule = checkNotNull(
        accessPolicy<OrderState> {
            read(deptAttr isIn callerClaims("dept"))
            write(denyAll())
        }.readRule,
    )
    private val customerRule = checkNotNull(
        accessPolicy<CustomerState> {
            read(regionAttr eq callerClaim("region"))
            write(denyAll())
        }.readRule,
    )

    private val alice = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            attributes = mapOf(
                "dept" to ((1..50).map { "dept-$it" } + "sales"),
                "region" to listOf("east"),
            ),
        ),
    )
    private val bob = QueryCaller.of(
        Caller.of(
            subject = "bob",
            tenantId = "t1",
            attributes = mapOf("dept" to listOf("finance"), "region" to listOf("east")),
        ),
    )

    @BeforeAll
    fun setup() {
        PostgresFixture.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE SCHEMA IF NOT EXISTS \"$schema\"")
                st.execute(
                    """
                    CREATE TABLE "$schema"."masked_nan_wide" (
                        tenant_id text NOT NULL,
                        order_id text NOT NULL,
                        score double precision NOT NULL,
                        right_score double precision,
                        __access_ord_department text,
                        __access_ord__raw text,
                        __access_cust_region text,
                        __access_cust__raw text
                    )
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO "$schema"."masked_nan_wide" VALUES
                    ('t1', 'o1', 10.0, 5.0, 'sales', '{"department":"sales"}', 'east', '{"region":"east"}'),
                    ('t1', 'o2', 20.0, 'NaN'::float8, 'sales', '{"department":"sales"}', 'west', '{"region":"west"}'),
                    ('t1', 'o3', 'NaN'::float8, 'NaN'::float8, 'finance', '{"department":"finance"}', 'east', '{"region":"east"}')
                    """.trimIndent(),
                )
            }
        }
    }

    private fun maskedDataset(): QueryDataset = QueryDataset.of(AggregateType("analytics", "pg_mask_nan")) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(WowJson.mapper.createObjectNode().put("table", "$schema.masked_nan_wide"))
        accessSource(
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
        )
        accessSource(
            QueryDatasetAccessSource(
                alias = "cust",
                aggregate = customerType,
                role = DatasetAccessSourceRole.LEFT,
                mode = DatasetJoinAccessMode.MASK_COLUMNS,
                accessColumnPrefix = "__access_cust_",
                rawAccessColumn = "__access_cust__raw",
                ownership = Ownership.TENANT,
                accessRule = customerRule,
                dependentColumns = setOf("right_score"),
            ),
        )
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("score") { types(QueryValueType.DECIMAL) }
        field("right_score") {
            types(QueryValueType.DECIMAL)
            nullable(true)
        }
    }

    @Test
    fun `hidden primary NaN row and masked right-side NaN column never fail alice while visible NaN fails bob`(): Unit =
        runBlocking {
            val dataset = maskedDataset()
            val bindings = PostgresDatasetBindings(PostgresFixture.dataSource, PostgresDatasetOptions(schema = schema))
            val gw = checkNotNull(
                QueryEngine.Builder(Manifest()).datasets(QueryDatasets(listOf(dataset)), bindings)
                    .build().datasets[dataset.name],
            )
            val onlyId = Projection(include = listOf(QueryField("order_id")))
            val byId = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))

            // Alice cannot see o3 (finance/NaN) and o2's right_score is masked to NULL.
            gw.list(ListQuery(LessThanFilter(QueryField("score"), 100.0), onlyId, byId), alice).toList()
                .map { it["order_id"].asString() }.assert().containsExactly("o1", "o2")
            gw.list(ListQuery(LessThanFilter(QueryField("right_score"), 100.0), onlyId, byId), alice).toList()
                .map { it["order_id"].asString() }.assert().containsExactly("o1")
            val totals = gw.aggregate(
                AggregationQuery(
                    MatchAllFilter,
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("score")),
                            "score_sum",
                        ),
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("right_score")),
                            "right_sum",
                        ),
                    ),
                ),
                alice,
            ).toList().single()
            totals["score_sum"].doubleValue().assert().isEqualTo(30.0)
            totals["right_sum"].doubleValue().assert().isEqualTo(5.0)

            // Bob CAN see o3 (finance/NaN) and must be refused with the named field.
            assertThrows<QueryExecutionException> {
                gw.list(ListQuery(LessThanFilter(QueryField("score"), 100.0), onlyId, byId), bob).toList()
            }.message.assert().isEqualTo("Query result [score] must be finite.")
        }
}
