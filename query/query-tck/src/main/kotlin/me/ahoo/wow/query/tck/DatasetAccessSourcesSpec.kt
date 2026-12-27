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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * Cross-backend contract for wide-table datasets with inlined hidden `__access_*` columns (`accessSources`):
 * verifies `LEFT + MASK_COLUMNS` GMV preservation and anti-probing, `LEFT + RESTRICT` (`allowUnmatched` true/false
 * including unrestricted service callers), a tenant's source, which records no owner, `ExistsFilter` on explicit JSON
 * `null` vs absent attributes, operand type mismatch safety, `ContainsAllFilter`/`IsEmptyFilter` parity, and
 * fail-closed k-anonymity (`minGroupCount > 1`).
 */
@WowSpi
abstract class DatasetAccessSourcesSpec {
    private class OrderState
    private class CustomerState

    private lateinit var bindings: QueryBindings<QueryDataset>
    private lateinit var storageBinding: ObjectNode

    private val orderType = AggregateType("tck_shop", "order")
    private val customerType = AggregateType("tck_crm", "customer")
    private val deptAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("department", String::class.java)
    private val regionAttr: AccessAttribute.Single<CustomerState, String> =
        AccessAttribute.single("region", String::class.java)
    private val orderRule = accessPolicy<OrderState> {
        read(deptAttr eq callerClaim("dept"))
        write(denyAll())
    }.readRule!!
    private val customerRule = accessPolicy<CustomerState> {
        read(regionAttr eq callerClaim("region"))
        write(denyAll())
    }.readRule!!

    private val byId = listOf(Sort(QueryField("id"), Sort.Direction.ASC))
    private val alice = QueryCaller.of(
        Caller.of(
            subject = "alice",
            tenantId = "t1",
            attributes = mapOf("dept" to listOf("sales"), "region" to listOf("east")),
        ),
    )
    private val serviceCaller = QueryCaller.of(Caller.ofService("reports", "t1"))

    protected abstract fun createDatasetBindings(): QueryBindings<QueryDataset>

    /** Creates [table] in the storage, replacing any earlier one, loads its rows, and returns its storage binding. */
    protected abstract suspend fun createTable(table: DatasetTable): ObjectNode

    @BeforeEach
    open fun setup() {
        bindings = createDatasetBindings()
        storageBinding = runBlocking { createTable(fixtureTable()) }
    }

    @Test
    fun `left mask columns preserves primary metrics, masks unauthorized right columns, and blocks probing`() {
        runBlocking {
            val gw = gateway(
                "mask_wide",
                listOf(
                    primaryOrderSource(withRule = true),
                    leftCustomerSource(DatasetJoinAccessMode.MASK_COLUMNS, allowUnmatched = true, withRule = true),
                ),
            )
            val rows = gw.list(ListQuery(MatchAllFilter, sort = byId), alice).toList()
            rows.map { it["id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            rows[0]["customer_tier"].asString().assert().isEqualTo("gold")
            rows[0]["customer_tags"].size().assert().isEqualTo(2)
            rows[1]["customer_tier"].isNull.assert().isTrue()
            rows[1]["customer_tags"].size().assert().isEqualTo(0)
            rows[2]["customer_tier"].isNull.assert().isTrue()

            val gmv = gw.aggregate(sumAmountQuery(), alice).toList()
            gmv.single()["gmv"].asLong().assert().isEqualTo(600L)

            gw.count(CountQuery(EqualFilter(QueryField("customer_tier"), "secret")), alice).count.assert().isEqualTo(0L)
            gw.count(CountQuery(NotEqualFilter(QueryField("customer_tier"), "secret")), alice)
                .count.assert().isEqualTo(3L)

            val buckets = gw.aggregate(tierSumQuery(), alice).toList()
            buckets.mapNotNull { it["tier"]?.takeIf { node -> !node.isNull }?.asString() }
                .assert().containsExactly("gold")
            buckets.sumOf { it["gmv"].asLong() }.assert().isEqualTo(600L)
        }
    }

    @Test
    fun `left restrict honors allowUnmatched true and false including unrestricted service callers`() {
        runBlocking {
            val gwKeep = gateway(
                "restrict_keep",
                listOf(
                    primaryOrderSource(withRule = true),
                    leftCustomerSource(DatasetJoinAccessMode.RESTRICT, allowUnmatched = true, withRule = true),
                ),
            )
            gwKeep.list(ListQuery(MatchAllFilter, sort = byId), alice).toList()
                .map { it["id"].asString() }.assert().containsExactly("o1", "o3")

            val gwDrop = gateway(
                "restrict_drop",
                listOf(
                    primaryOrderSource(withRule = true),
                    leftCustomerSource(DatasetJoinAccessMode.RESTRICT, allowUnmatched = false, withRule = true),
                ),
            )
            gwDrop.list(ListQuery(MatchAllFilter, sort = byId), alice).toList()
                .map { it["id"].asString() }.assert().containsExactly("o1")
            // Service callers produce no per-source restriction predicates, yet allowUnmatched = false still drops o3.
            gwDrop.list(ListQuery(MatchAllFilter, sort = byId), serviceCaller).toList()
                .map { it["id"].asString() }.assert().containsExactly("o1", "o2", "o4")
        }
    }

    /** The orders are their tenant's: every row's owner column is null, which says nothing of who may read it. */
    @Test
    fun `a tenant's source records no owner, so a rule on a missing owner grants no row of it`() {
        runBlocking {
            val rule = accessPolicy<OrderState> {
                read(anyOf(AccessAttribute.OWNER.isNull(), deptAttr eq callerClaim("dept")))
                write(denyAll())
            }.readRule!!
            val gw = gateway("tenant_owner_null", listOf(primaryOrderSource(withRule = true, rule = rule)))
            gw.list(ListQuery(MatchAllFilter, sort = byId), alice).toList()
                .map { it["id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            gw.count(CountQuery(MatchAllFilter), alice).count.assert().isEqualTo(3L)
        }
    }

    @Test
    fun `exists distinguishes explicit json null from absent access attributes`() {
        runBlocking {
            val level = QueryField("level")
            queryWithOrderPredicate("exists_level", ExistsFilter(level))
                .assert().containsExactly("o1", "o2", "o4")
            queryWithOrderPredicate("exists_null_level", AndFilter(listOf(ExistsFilter(level), IsNullFilter(level))))
                .assert().containsExactly("o2")
        }
    }

    @Test
    fun `access predicates reject mismatched operand types without failing and align empty containsAll`() {
        runBlocking {
            val level = QueryField("level")
            val groups = QueryField("groups")
            queryWithOrderPredicate("type_mismatch_str_on_int", EqualFilter(level, "not-a-number"))
                .assert().isEmpty()
            queryWithOrderPredicate("type_mismatch_bool_on_int", EqualFilter(level, true))
                .assert().isEmpty()
            queryWithOrderPredicate("long_operand_on_int", EqualFilter(level, 2L))
                .assert().containsExactly("o1")
            queryWithOrderPredicate("is_null_on_int", IsNullFilter(level))
                .assert().containsExactly("o2", "o3")
            queryWithOrderPredicate("is_empty_groups", IsEmptyFilter(groups))
                .assert().containsExactly("o3")
            queryWithOrderPredicate("contains_all_groups", ContainsAllFilter(groups, listOf("g1", "g2")))
                .assert().containsExactly("o1")
            queryWithOrderPredicate("contains_all_type_mismatch", ContainsAllFilter(groups, listOf(1L)))
                .assert().isEmpty()
        }
    }

    @Test
    fun `k-anonymity refuses row-level reads fail-closed while enforcing aggregate and count thresholds`() {
        runBlocking {
            val kAnon = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = 2) }
            val gw = gateway(
                "kanon_wide",
                listOf(primaryOrderSource(withRule = true)),
                policyResolvers = listOf(kAnon),
            )
            assertReadForbidden { gw.single(SingleQuery(MatchAllFilter), alice) }
            assertReadForbidden { gw.list(ListQuery(MatchAllFilter), alice).toList() }
            assertReadForbidden { gw.paged(PagedQuery(MatchAllFilter, pagination = Pagination(1, 2)), alice) }
            assertReadForbidden { gw.cursor(CursorQuery(MatchAllFilter, size = 2), alice) }
            assertReadForbidden { gw.stream(ListQuery(MatchAllFilter), alice).toList() }

            gw.count(CountQuery(EqualFilter(QueryField("id"), "o1")), alice).count.assert().isEqualTo(0L)
            gw.count(CountQuery(MatchAllFilter), alice).count.assert().isEqualTo(3L)

            val grouped = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(AggregationGroup.Terms.of(QueryField("tenant_id"), "t")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                alice,
            ).toList()
            grouped.single()["n"].asLong().assert().isEqualTo(3L)
        }
    }

    private suspend fun assertReadForbidden(block: suspend () -> Unit) {
        val denied = assertThrows<RuntimeException> { block() }
        (denied as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }

    private suspend fun queryWithOrderPredicate(name: String, predicate: FilterExpression): List<String> {
        val gw = gateway(
            name,
            listOf(primaryOrderSource(withRule = false)),
            policies = listOf(QueryPolicy { _, _ -> DatasetAccess.sourceRestriction("o", predicate) }),
        )
        return gw.list(ListQuery(MatchAllFilter, sort = byId), serviceCaller).toList().map { it["id"].asString() }
    }

    private fun gateway(
        name: String,
        sources: List<QueryDatasetAccessSource>,
        policies: List<QueryPolicy> = emptyList(),
        policyResolvers: List<DatasetPolicyResolver> = emptyList(),
    ): DatasetQueryGateway {
        val dataset = QueryDataset.of(DatasetName.of("tck", name)) {
            tenant("tenant_id")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            storage(storageBinding)
            sources.forEach(::accessSource)
            field("tenant_id") { types(QueryValueType.STRING) }
            field("id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.INTEGER) }
            field("customer_tier") { types(QueryValueType.STRING) }
            field("customer_tags") {
                kind(QueryValueKind.ARRAY)
                items { types(QueryValueType.STRING) }
            }
        }
        return QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), bindings)
            .policies(policies)
            .datasetPolicyResolvers(policyResolvers)
            .build()
            .datasets[dataset.name]!!
    }

    private fun primaryOrderSource(
        withRule: Boolean,
        rule: AccessRule = orderRule,
    ): QueryDatasetAccessSource = QueryDatasetAccessSource(
        alias = "o",
        aggregate = orderType,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        accessColumnPrefix = "__access_o_",
        rawAccessColumn = "__access_o__raw",
        ownership = Ownership.TENANT,
        accessRule = if (withRule) rule else null,
    )

    private fun leftCustomerSource(
        mode: DatasetJoinAccessMode,
        allowUnmatched: Boolean,
        withRule: Boolean,
    ): QueryDatasetAccessSource = QueryDatasetAccessSource(
        alias = "c",
        aggregate = customerType,
        role = DatasetAccessSourceRole.LEFT,
        mode = mode,
        allowUnmatched = allowUnmatched,
        accessColumnPrefix = "__access_c_",
        rawAccessColumn = "__access_c__raw",
        ownership = Ownership.TENANT,
        accessRule = if (withRule) customerRule else null,
        dependentColumns = setOf("customer_tier", "customer_tags"),
    )

    private fun sumAmountQuery(): AggregationQuery = AggregationQuery(
        filter = MatchAllFilter,
        metrics = listOf(
            AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("amount")),
                "gmv",
            ),
        ),
    )

    private fun tierSumQuery(): AggregationQuery = AggregationQuery(
        filter = MatchAllFilter,
        groupBy = listOf(AggregationGroup.Terms.of(QueryField("customer_tier"), "tier")),
        metrics = listOf(
            AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("amount")),
                "gmv",
            ),
        ),
    )

    private fun fixtureTable(): DatasetTable = DatasetTable.of(
        name = "access_sources_wide",
        columns = fixtureColumns(),
        rows = fixtureRows(),
    )

    private fun fixtureColumns(): List<DatasetColumn> = listOf(
        DatasetColumn.of("id", DatasetColumn.Type.STRING),
        DatasetColumn.of("tenant_id", DatasetColumn.Type.STRING),
        DatasetColumn.of("amount", DatasetColumn.Type.INTEGER),
        DatasetColumn.of("customer_tier", DatasetColumn.Type.STRING, nullable = true),
        DatasetColumn.of("customer_tags", DatasetColumn.Type.STRING_ARRAY),
        DatasetColumn.of("__access_o__raw", DatasetColumn.Type.STRING),
        DatasetColumn.of("__access_o_owner", DatasetColumn.Type.STRING, nullable = true),
        DatasetColumn.of("__access_o_department", DatasetColumn.Type.STRING, nullable = true),
        DatasetColumn.of("__access_o_level", DatasetColumn.Type.INTEGER, nullable = true),
        DatasetColumn.of("__access_o_groups", DatasetColumn.Type.STRING_ARRAY),
        DatasetColumn.of("__access_c__raw", DatasetColumn.Type.STRING, nullable = true),
        DatasetColumn.of("__access_c_region", DatasetColumn.Type.STRING, nullable = true),
    )

    private fun fixtureRows(): List<Map<String, Any?>> = listOf(
        fixtureRow(
            id = "o1",
            amount = 100L,
            customerTier = "gold",
            customerTags = listOf("vip", "east"),
            orderRaw = """{"department":"sales","level":2,"groups":["g1","g2"]}""",
            department = "sales",
            level = 2L,
            groups = listOf("g1", "g2"),
            customerRaw = """{"region":"east"}""",
            region = "east",
        ),
        fixtureRow(
            id = "o2",
            amount = 200L,
            customerTier = "secret",
            customerTags = listOf("vip", "west"),
            orderRaw = """{"department":"sales","level":null,"groups":["g1"]}""",
            department = "sales",
            level = null,
            groups = listOf("g1"),
            customerRaw = """{"region":"west"}""",
            region = "west",
        ),
        fixtureRow(
            id = "o3",
            amount = 300L,
            customerTier = null,
            customerTags = emptyList(),
            orderRaw = """{"department":"sales","groups":[]}""",
            department = "sales",
            level = null,
            groups = emptyList(),
            customerRaw = null,
            region = null,
        ),
        fixtureRow(
            id = "o4",
            amount = 400L,
            customerTier = "gold",
            customerTags = listOf("ops"),
            orderRaw = """{"department":"ops","level":1,"groups":["g2"]}""",
            department = "ops",
            level = 1L,
            groups = listOf("g2"),
            customerRaw = """{"region":"east"}""",
            region = "east",
        ),
    )

    @Suppress("LongParameterList")
    private fun fixtureRow(
        id: String,
        amount: Long,
        customerTier: String?,
        customerTags: List<String>,
        orderRaw: String,
        department: String,
        level: Long?,
        groups: List<String>,
        customerRaw: String?,
        region: String?,
    ): Map<String, Any?> = mapOf(
        "id" to id,
        "tenant_id" to "t1",
        "amount" to amount,
        "customer_tier" to customerTier,
        "customer_tags" to customerTags,
        "__access_o__raw" to orderRaw,
        "__access_o_owner" to null,
        "__access_o_department" to department,
        "__access_o_level" to level,
        "__access_o_groups" to groups,
        "__access_c__raw" to customerRaw,
        "__access_c_region" to region,
    )
}
