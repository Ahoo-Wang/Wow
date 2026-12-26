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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadDeniedException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * A dataset's tenant column may be protected, unlike its identity, and is half of a record's key all the same: a read
 * across tenants stays totally ordered by it, though no caller may compare it, read it or hold a position of it.
 */
class DatasetProtectedTenantTest {
    private val name = AggregateType("shop", "protected_tenant")

    private fun gateway(level: SensitivityLevel?, action: ColumnAction?): DatasetQueryGateway {
        val dataset = QueryDataset.of(name) {
            tenant("tenant_id")
            identity("id")
            storage(InMemoryDatasetStorage.binding("rows"))
            listOf("tenant_id", "id", "city", "label").forEach { field(it) { types(QueryValueType.STRING) } }
            level?.let { sensitive("tenant_id", it) }
        }
        val rows = listOf("t2" to "a", "t1" to "a", "t2" to "b", "t1" to "b").map { (tenant, id) ->
            WowJson.mapper.readTree(
                """{"tenant_id":"$tenant","id":"$id","city":"Lyon","label":"$tenant$id"}""",
            ) as ObjectNode
        }
        val builder = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), InMemoryDatasetStorage().apply { put("rows", rows) })
        action?.let {
            val decision = DatasetPolicyDecision.of(columnActions = mapOf("tenant_id" to it))
            builder.datasetPolicyResolvers(listOf(DatasetPolicyResolver { _, _, _ -> decision }))
        }
        return builder.build().datasets[name]!!
    }

    private val operator =
        QueryCaller(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true), crossTenant = CrossTenant.ALL)

    private suspend fun DatasetQueryGateway.requireOrderedByAHiddenTenant(case: String, refused: Class<*>) {
        fun by(field: String) = listOf(Sort(QueryField(field), Sort.Direction.DESC))
        val list = list(ListQuery(MatchAllFilter, sort = by("city")), operator).toList()
        fun List<ObjectNode>.labels() = map { it["label"].stringValue() }
        list.labels().assert().describedAs(case).containsExactly("t2b", "t2a", "t1b", "t1a")
        list.forEach { it.path("tenant_id").asString("").assert().describedAs(case).isNotIn("t1", "t2") }
        (1..4).flatMap { index ->
            val page = PagedQuery(MatchAllFilter, sort = by("city"), pagination = Pagination(index, 1))
            paged(page, operator).list.labels()
        }.assert().describedAs(case).containsExactly("t2b", "t2a", "t1b", "t1a")
        val last = AggregationQuery(
            metrics = listOf(AggregationMetric.Last(QueryField("label"), "last", orderBy = QueryField("city"))),
        )
        aggregate(last, operator).toList().single()["last"].stringValue().assert().describedAs(case).isEqualTo("t2b")

        val named = mapOf<String, suspend () -> Any?>(
            "sort" to { list(ListQuery(MatchAllFilter, sort = by("tenant_id")), operator).toList() },
            "filter" to { list(ListQuery(TenantIdFilter("t1")), operator).toList() },
            "cursor" to { cursor(CursorQuery(MatchAllFilter, sort = by("city")), operator) },
        )
        named.forEach { (use, read) ->
            runCatching { read() }.exceptionOrNull().assert().describedAs("$case $use").isInstanceOf(refused)
        }
    }

    @Test
    fun `a tenant column its declaration protects ends the order of a cross-tenant read, and no caller names it`(): Unit =
        runTest {
            SensitivityLevel.entries.forEach { level ->
                gateway(level, null)
                    .requireOrderedByAHiddenTenant("$level", QuerySchemaValidationException::class.java)
            }
        }

    @Test
    fun `a tenant column the policy keeps back ends the order of a cross-tenant read, and no caller names it`(): Unit =
        runTest {
            listOf(ColumnAction.MASK, ColumnAction.REDACT, ColumnAction.DENY).forEach { action ->
                gateway(null, action).requireOrderedByAHiddenTenant("$action", ReadDeniedException::class.java)
            }
        }
}
