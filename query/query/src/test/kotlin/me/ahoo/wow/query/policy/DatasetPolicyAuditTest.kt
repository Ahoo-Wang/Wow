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
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/** A dataset read's audit names the columns its caller was kept from, whether the schema or the policy masks them. */
class DatasetPolicyAuditTest {
    private val name = AggregateType("sales", "orders_audited")
    private val audits = mutableListOf<QueryAudit>()

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("orders_audited"))
        listOf("tenant_id", "order_id", "region", "email", "margin", "note", "phone").forEach {
            field(it) { types(QueryValueType.STRING) }
        }
        field("address") {
            aliases("addr")
            property("city") { types(QueryValueType.STRING) }
            property("zip") { types(QueryValueType.STRING) }
        }
        field("lines") {
            items { property("sku") { types(QueryValueType.STRING) } }
        }
        // Documents of no declared shape.
        field("doc") { kind(QueryValueKind.OBJECT) }
        field("docs") { items { kind(QueryValueKind.OBJECT) } }
        sensitive("phone", SensitivityLevel.DISPLAY, QueryMask.Keep.of(suffix = 4))
    }

    private fun gateway(actions: Map<String, ColumnAction>): DatasetQueryGateway {
        val storage = InMemoryDatasetStorage().apply {
            val row = """{"tenant_id":"t1","order_id":"o1","region":"east","email":"a@example.com","margin":"7",""" +
                """"note":"vip","phone":"13800138000","address":{"city":"Lyon","zip":"1","door":"7"},"lines":[{"sku":"a"}],""" +
                """"doc":{"secret":"s","open":"o"},"docs":[{"secret":"s"}]}"""
            put("orders_audited", listOf(WowJson.mapper.readTree(row) as ObjectNode))
        }
        return QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), storage)
            .observers(
                listOf(
                    object : QueryObserver {
                        override val audits: Boolean = true
                        override fun onAudit(audit: QueryAudit) {
                            this@DatasetPolicyAuditTest.audits += audit
                        }
                    },
                ),
            )
            .datasetPolicyResolvers(
                listOf(DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(columnActions = actions) }),
            )
            .build().datasets[name]!!
    }

    private val ann = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1"))
    private val actions = mapOf(
        "email" to ColumnAction.MASK,
        "margin" to ColumnAction.REDACT,
        "note" to ColumnAction.DENY,
        // Its schema masks it already.
        "phone" to ColumnAction.MASK,
        "region" to ColumnAction.ALLOW,
    )

    /** The masked fields the audit of [read] names, its one audit. */
    private suspend fun masked(read: suspend () -> Any?): List<String> {
        audits.clear()
        read()
        return audits.single().maskedFields
    }

    @Test
    fun `every audited read of records names the columns the policy masked, redacted or denied`(): Unit = runTest {
        val gateway = gateway(actions)
        val list = ListQuery(MatchAllFilter)
        val reads = mapOf<String, suspend () -> Any?>(
            "single" to { gateway.single(SingleQuery(MatchAllFilter), ann) },
            "list" to { gateway.list(list, ann).toList() },
            "listResult" to { gateway.listResult(list, ann) },
            "paged" to { gateway.paged(PagedQuery(MatchAllFilter), ann) },
            "cursor" to { gateway.cursor(CursorQuery(MatchAllFilter, size = 1), ann) },
            "stream" to { gateway.stream(list, ann).toList() },
        )
        reads.forEach { (operation, read) ->
            masked(read).assert().describedAs(operation).containsExactlyInAnyOrder("phone", "email", "margin", "note")
        }
    }

    @Test
    fun `a count and an aggregation return no column, so their audits name none`(): Unit = runTest {
        val gateway = gateway(actions)
        masked { gateway.count(CountQuery(MatchAllFilter), ann) }.assert().isEmpty()
        val count = AggregationQuery(metrics = listOf(AggregationMetric.Count("n")))
        masked { gateway.aggregate(count, ann).toList() }.assert().isEmpty()
        audits.single().queryType.assert().isEqualTo(QueryType.AGGREGATION)
    }

    @Test
    fun `a column the projection leaves out is not in the response, so the audit does not name it`(): Unit = runTest {
        val gateway = gateway(actions)
        suspend fun named(projection: Projection) =
            masked { gateway.list(ListQuery(MatchAllFilter, projection), ann).toList() }
        named(Projection(include = listOf(QueryField("order_id"), QueryField("email")))).assert()
            .containsExactly("email")
        named(Projection(exclude = listOf(QueryField("email"), QueryField("note")))).assert()
            .containsExactlyInAnyOrder("phone", "margin")
        named(Projection(include = listOf(QueryField("order_id")))).assert().isEmpty()
    }

    @Test
    fun `a column below an object, in an element or under an alias is named by its own path`(): Unit = runTest {
        val gateway = gateway(mapOf("addr.zip" to ColumnAction.REDACT, "lines.sku" to ColumnAction.MASK))
        masked { gateway.list(ListQuery(MatchAllFilter), ann).toList() }.assert()
            .containsExactlyInAnyOrder("phone", "address.zip", "lines.sku")
        val city = Projection(include = listOf(QueryField("address.city")))
        masked { gateway.list(ListQuery(MatchAllFilter, city), ann).toList() }.assert().isEmpty()
        val address = Projection(include = listOf(QueryField("addr")))
        masked { gateway.list(ListQuery(MatchAllFilter, address), ann).toList() }.assert()
            .containsExactly("address.zip")
    }

    @Test
    fun `a value the policy keeps back below an object that does not declare it is named too`(): Unit = runTest {
        val within = listOf("doc.secret", "docs.secret", "address.door")
        listOf(ColumnAction.MASK, ColumnAction.REDACT, ColumnAction.DENY).forEach { action ->
            val gateway = gateway(within.associateWith { action })
            suspend fun named(projection: Projection = Projection.ALL) =
                masked { gateway.list(ListQuery(MatchAllFilter, projection), ann).toList() }
            named().assert().describedAs("$action").containsExactlyInAnyOrderElementsOf(within + "phone")
            named(Projection(include = listOf(QueryField("doc"), QueryField("address.city")))).assert()
                .describedAs("$action").containsExactly("doc.secret")
            named(Projection(exclude = listOf(QueryField("doc"), QueryField("docs")))).assert()
                .describedAs("$action").containsExactlyInAnyOrder("phone", "address.door")
        }
    }

    @Test
    fun `a restricted column the dataset does not have refuses the read and names no field in the audit`(): Unit =
        runTest {
            val absent = listOf("salary", "not a path", "salary.base", "region.name", "lines.sku.code")
            absent.forEach { column ->
                val gateway = gateway(mapOf(column to ColumnAction.DENY))
                masked {
                    runCatching { gateway.list(ListQuery(MatchAllFilter), ann).toList() }
                        .exceptionOrNull().assert().describedAs(column).isInstanceOf(ReadDeniedException::class.java)
                }.assert().isEmpty()
                audits.single().outcome.assert().isEqualTo(QueryAudit.Outcome.ERROR)
            }
        }

    @Test
    fun `a caller the policy does not restrict is named the schema's masked fields alone`(): Unit = runTest {
        val gateway = gateway(actions)
        val service = QueryCaller.of(Caller.of(subject = "billing", tenantId = "t1", service = true))
        masked { gateway.list(ListQuery(MatchAllFilter), service).toList() }.assert().containsExactly("phone")
        masked { gateway.list(ListQuery(MatchAllFilter), QueryCaller.IN_PROCESS).toList() }.assert()
            .containsExactly("phone")
    }

    @Test
    fun `a read the policy refuses names no field`(): Unit = runTest {
        val gateway = gateway(actions)
        val note = Projection(include = listOf(QueryField("note")))
        masked { runCatching { gateway.list(ListQuery(MatchAllFilter, note), ann).toList() } }.assert().isEmpty()
        audits.single().outcome.assert().isEqualTo(QueryAudit.Outcome.ERROR)
    }
}
