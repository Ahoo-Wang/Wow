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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaSourcePriority
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * Layer 3 policy column actions resolve against the merged [me.ahoo.wow.query.schema.LogicalQuerySchema] that query
 * admission uses (including [QuerySchemaSource] bean aliases and fields), fail closed on unresolved restrictions, and
 * never load the schema for callers refused by authorization or policy.
 */
class DatasetPolicyMergedSchemaTest {
    private val name = AggregateType("hr", "payroll")
    private val ann = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true))

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("emp_id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("payroll"))
        listOf("tenant_id", "emp_id", "emp_name", "notes").forEach { field(it) { types(QueryValueType.STRING) } }
        field("salary") {
            types(QueryValueType.INTEGER)
            aliases("old_pay")
        }
        field("lines") {
            items { property("code") { types(QueryValueType.STRING) } }
        }
        field("emp") {
            aliases("e")
            property("salary") { types(QueryValueType.INTEGER) }
        }
        field("emp.salary") {
            aliases("emp.pay")
        }
        field("tags") {
            values { types(QueryValueType.STRING) }
        }
        field("extra") { kind(QueryValueKind.OBJECT) }
    }

    private fun beanSource(declaration: QuerySchemaDeclaration): QuerySchemaSource = object : QuerySchemaSource {
        override val priority: Int = QuerySchemaSourcePriority.BEAN
        override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> =
            if (context.aggregateType == name && context.model == QueryModel.DATASET) {
                listOf(declaration)
            } else {
                emptyList()
            }
    }

    private fun gateway(
        actions: Map<String, ColumnAction>,
        beanDeclaration: QuerySchemaDeclaration? = null,
    ): DatasetQueryGateway {
        val storage = InMemoryDatasetStorage().apply {
            val rows = listOf(
                """{"tenant_id":"t1","emp_id":"e1","emp_name":"Ada","salary":90500,"bonus":5000,""" +
                    """"notes":"n","emp":{"salary":90500},"lines":[{"code":"c1"}],"tags":{"k1":"v1"},""" +
                    """"extra":{"flag":"yes"}}""",
                """{"tenant_id":"t1","emp_id":"e2","emp_name":"Bob","salary":51000,"bonus":2000,""" +
                    """"notes":"n","emp":{"salary":51000},"lines":[{"code":"c2"}],"tags":{"k1":"v2"},""" +
                    """"extra":{"flag":"no"}}""",
            ).map { WowJson.mapper.readTree(it) as ObjectNode }
            put("payroll", rows)
        }
        return QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), storage)
            .apply { beanDeclaration?.let { schemaSources(listOf(beanSource(it))) } }
            .datasetPolicyResolvers(
                listOf(DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(columnActions = actions) }),
            )
            .build().datasets[name]!!
    }

    @Test
    fun `bean aliases and fields are restricted identically to canonical paths across all operations`(): Unit =
        runTest {
            val bean = querySchema {
                field("salary") {
                    types(QueryValueType.INTEGER)
                    // Replaces the declaration's alias set with `pay`.
                    aliases("pay")
                }
                field("bonus") { types(QueryValueType.INTEGER) }
            }
            val gw = gateway(mapOf("salary" to ColumnAction.DENY, "bonus" to ColumnAction.REDACT), bean)
            val pay = QueryField("pay")
            val reads: List<suspend () -> Any?> = listOf(
                { gw.single(SingleQuery(MatchAllFilter, Projection(include = listOf(pay))), ann) },
                { gw.count(CountQuery(GreaterThanFilter(pay, 80_000)), ann) },
                { gw.list(ListQuery(MatchAllFilter, sort = listOf(Sort(pay, Sort.Direction.ASC))), ann).toList() },
                {
                    gw.aggregate(
                        AggregationQuery(
                            groupBy = listOf(AggregationGroup.Terms.of(pay, "p")),
                            metrics = listOf(AggregationMetric.Count("n")),
                        ),
                        ann,
                    ).toList()
                },
                {
                    gw.aggregate(
                        AggregationQuery(
                            metrics = listOf(
                                AggregationMetric.Numeric(
                                    AggregationFunction.SUM,
                                    AggregationExpression.Field(pay),
                                    "total",
                                ),
                            ),
                        ),
                        ann,
                    ).toList()
                },
                { gw.list(ListQuery(SearchFilter("90500", setOf(pay))), ann).toList() },
                { gw.count(CountQuery(GreaterThanFilter(QueryField("bonus"), 1000)), ann) },
            )
            reads.forEach { read -> assertThrows<ReadDeniedException> { read() } }
            ("pay" in gw.effectiveDataset(ann)!!.denied).assert().isTrue()
            ("salary" in gw.effectiveDataset(ann)!!.denied).assert().isTrue()
            // Action naming a bean alias directly resolves to canonical `salary`.
            val byAlias = gateway(mapOf("pay" to ColumnAction.DENY), bean)
            assertThrows<ReadDeniedException> {
                byAlias.count(
                    CountQuery(GreaterThanFilter(QueryField("salary"), 1)),
                    ann
                )
            }
            val rows = gw.list(ListQuery(MatchAllFilter), ann).toList()
            rows.forEach { row ->
                row.has("salary").assert().isFalse()
                row["bonus"].isNull.assert().isTrue()
            }
            // Replaced alias `old_pay` is no longer a known column under the merged definition.
            val oldAliasGw = gateway(mapOf("old_pay" to ColumnAction.DENY), bean)
            assertThrows<ReadDeniedException> { oldAliasGw.list(ListQuery(MatchAllFilter), ann).toList() }
        }

    @Test
    fun `an unknown column under MASK, REDACT, or DENY refuses every read without naming the column`(): Unit =
        runTest {
            listOf(ColumnAction.MASK, ColumnAction.REDACT, ColumnAction.DENY).forEach { action ->
                val gw = gateway(mapOf("salry" to action))
                val ops: List<suspend () -> Any?> = listOf(
                    { gw.single(SingleQuery(MatchAllFilter), ann) },
                    { gw.list(ListQuery(MatchAllFilter), ann).toList() },
                    { gw.listResult(ListQuery(MatchAllFilter), ann) },
                    { gw.paged(PagedQuery(MatchAllFilter, pagination = Pagination(1, 5)), ann) },
                    { gw.cursor(CursorQuery(MatchAllFilter, size = 5), ann) },
                    { gw.stream(ListQuery(MatchAllFilter), ann).toList() },
                    { gw.count(CountQuery(MatchAllFilter), ann) },
                    { gw.aggregate(AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))), ann).toList() },
                    { gw.describe(QueryEntry.HTTP, ann) },
                )
                ops.forEach { op ->
                    val err = assertThrows<ReadDeniedException>("$action") { op() }
                    err.message.assert().doesNotContain("salry")
                }
                gw.effectiveDataset(ann).assert().describedAs("$action").isNull()
            }
            // Unknown ALLOW does not restrict anything and leaves every read working.
            gateway(mapOf("salry" to ColumnAction.ALLOW)).list(ListQuery(MatchAllFilter), ann).toList()
                .assert().hasSize(2)
        }

    @Test
    fun `nested, element, map-key, and free-object column actions resolve and apply cleanly`(): Unit = runTest {
        val gw = gateway(
            mapOf(
                "lines.code" to ColumnAction.MASK,
                "tags.k1" to ColumnAction.REDACT,
                "extra.flag" to ColumnAction.DENY,
            ),
        )
        val row = gw.list(ListQuery(EqualFilter(QueryField("emp_id"), "e1")), ann).toList().single()
        row["lines"][0]["code"].asString().assert().isEqualTo("***")
        row["tags"]["k1"].isNull.assert().isTrue()
        row["extra"].has("flag").assert().isFalse()
    }

    @Test
    fun `composed nested aliases resolve to canonical paths and undeclared nested names fail closed`(): Unit = runTest {
        // Composed nested alias `e.pay` -> `emp.pay` -> `emp.salary` applies identically to canonical `emp.salary`.
        val denied = gateway(mapOf("e.pay" to ColumnAction.DENY))
        val row = denied.list(ListQuery(EqualFilter(QueryField("emp_id"), "e1")), ann).toList().single()
        row["emp"].has("salary").assert().isFalse()
        assertThrows<ReadDeniedException> {
            denied.list(ListQuery(EqualFilter(QueryField("emp.salary"), 90500)), ann).toList()
        }
        assertThrows<ReadDeniedException> {
            denied.list(ListQuery(EqualFilter(QueryField("emp.pay"), 90500)), ann).toList()
        }
        assertThrows<ReadDeniedException> {
            denied.list(ListQuery(EqualFilter(QueryField("e.pay"), 90500)), ann).toList()
        }
        denied.describe(QueryEntry.HTTP, ann).fields.none { it.path == "emp.salary" }.assert().isTrue()
        ("emp.salary" in denied.effectiveDataset(ann)!!.denied).assert().isTrue()
        ("e.pay" in denied.effectiveDataset(ann)!!.denied).assert().isTrue()

        // MASK and REDACT via composed nested alias null integer `emp.salary` and refuse comparisons.
        listOf(ColumnAction.MASK, ColumnAction.REDACT).forEach { action ->
            val gw = gateway(mapOf("e.pay" to action))
            gw.list(ListQuery(EqualFilter(QueryField("emp_id"), "e1")), ann).toList().single()["emp"]["salary"]
                .isNull.assert().describedAs("$action").isTrue()
            assertThrows<ReadDeniedException>("$action") {
                gw.list(ListQuery(EqualFilter(QueryField("emp.salary"), 90500)), ann).toList()
            }
        }

        // Undeclared nested names under structured objects, array elements, wrong case, and non-path keys fail closed.
        listOf("emp.snn", "emp.Pay", "lines.cod", "emp.名字").forEach { bad ->
            listOf(ColumnAction.DENY, ColumnAction.MASK, ColumnAction.REDACT).forEach { action ->
                val gw = gateway(mapOf(bad to action))
                val err = assertThrows<ReadDeniedException>("$bad $action") {
                    gw.list(ListQuery(MatchAllFilter), ann).toList()
                }
                err.message.assert().doesNotContain(bad)
                gw.effectiveDataset(ann).assert().describedAs("$bad $action").isNull()
            }
        }
    }

    @Test
    fun `refused callers trigger zero schema loads and listing falls back when schema provider is unavailable`(): Unit =
        runTest {
            var schemaLoads = 0
            val failingProvider = object : QueryModelSchemaProvider {
                override suspend fun schema(): QueryModelSchema {
                    schemaLoads++
                    throw StorageUnavailableException("storage offline")
                }
            }
            val backend = InMemoryDatasetStorage().binding(dataset)!!.backend
            fun makeGateway(
                authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
                resolver: DatasetPolicyResolver,
            ): DatasetQueryGateway = DefaultDatasetQueryGateway(
                dataset = dataset,
                backend = backend,
                schemaProvider = failingProvider,
                authorizer = authorizer,
                policyResolver = resolver,
            )

            // Authorizer refusal -> 0 schema loads.
            val authDenied = makeGateway(
                authorizer = ReadAuthorizer { _, _ -> Authorization.Denied.of("nope") },
                resolver = DatasetPolicyResolver { _, _, _ ->
                    DatasetPolicyDecision.of(columnActions = mapOf("salary" to ColumnAction.DENY))
                },
            )
            assertThrows<ReadDeniedException> { authDenied.list(ListQuery(MatchAllFilter), ann).toList() }
            assertThrows<ReadDeniedException> { authDenied.describe(QueryEntry.HTTP, ann) }
            schemaLoads.assert().isEqualTo(0)

            // Policy refusal -> 0 schema loads.
            val policyDenied = makeGateway(resolver = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.deny() })
            assertThrows<ReadDeniedException> { policyDenied.list(ListQuery(MatchAllFilter), ann).toList() }
            assertThrows<ReadDeniedException> { policyDenied.describe(QueryEntry.HTTP, ann) }
            schemaLoads.assert().isEqualTo(0)

            // Listing (effectiveDataset) falls back to dataset.declaration when the provider is unavailable.
            val listing = makeGateway(
                resolver = DatasetPolicyResolver { _, _, _ ->
                    DatasetPolicyDecision.of(columnActions = mapOf("salary" to ColumnAction.DENY))
                },
            )
            val effective = listing.effectiveDataset(ann)
            effective.assert().isNotNull()
            ("salary" in effective!!.denied).assert().isTrue()
        }
}
