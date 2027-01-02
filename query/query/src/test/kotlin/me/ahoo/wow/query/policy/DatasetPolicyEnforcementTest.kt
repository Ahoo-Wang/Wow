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
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DatasetPolicyEnforcementTest {
    private val datasetType = DatasetName.of("sales", "orders_wide")
    private val regionAttr: AccessAttribute.Single<Any, String> =
        AccessAttribute.single("region", String::class.java)
    private val channelAttr: AccessAttribute.Single<Any, String> =
        AccessAttribute.single("channel", String::class.java)

    private fun dataset(): QueryDataset = QueryDataset.of(datasetType) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("orders_wide"))
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("region") { types(QueryValueType.STRING) }
        field("channel") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("customer_email") {
            types(QueryValueType.STRING)
            aliases("email")
        }
        field("customer_ssn") { types(QueryValueType.STRING) }
        field("internal_margin") {
            types(QueryValueType.INTEGER)
            aliases("margin")
        }
        sensitive("customer_ssn", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
    }

    private fun storageWithRows(): InMemoryDatasetStorage = InMemoryDatasetStorage().apply {
        val rows = listOf(
            mapOf(
                "tenant_id" to "t1",
                "order_id" to "o1",
                "region" to "east",
                "channel" to "web",
                "amount" to 100,
                "customer_email" to "a@example.com",
                "customer_ssn" to "123-45-6789",
                "internal_margin" to 30,
            ),
            mapOf(
                "tenant_id" to "t1",
                "order_id" to "o2",
                "region" to "east",
                "channel" to "web",
                "amount" to 200,
                "customer_email" to "b@example.com",
                "customer_ssn" to "987-65-4321",
                "internal_margin" to 50,
            ),
            mapOf(
                "tenant_id" to "t1",
                "order_id" to "o3",
                "region" to "east",
                "channel" to "store",
                "amount" to 300,
                "customer_email" to "c@example.com",
                "customer_ssn" to "555-55-5555",
                "internal_margin" to 80,
            ),
            mapOf(
                "tenant_id" to "t1",
                "order_id" to "o4",
                "region" to "west",
                "channel" to "web",
                "amount" to 400,
                "customer_email" to "d@example.com",
                "customer_ssn" to "111-11-1111",
                "internal_margin" to 90,
            ),
        ).map { WowJson.mapper.valueToTree<tools.jackson.databind.node.ObjectNode>(it) }
        put("orders_wide", rows)
    }

    private fun callerWithRoles(subject: String, vararg roles: String): QueryCaller = QueryCaller.of(
        Caller.of(subject = subject, tenantId = "t1", roles = roles.toSet(), tenantLevel = true),
    )

    @Test
    @Suppress("LongMethod")
    fun `multiple Layer 3 DatasetPolicyResolvers compose via AND, enforce column actions, confidential floor, and k-anonymity`() =
        runTest {
            val resolverA = DatasetPolicyResolver { caller, _, _ ->
                if (caller.hasRole("analyst") == true) {
                    DatasetPolicyDecision.of(
                        rowFilter = AccessPredicate.Comparison(regionAttr, AccessOperator.EQUAL, listOf("east")),
                        columnActions = mapOf(
                            "customer_email" to ColumnAction.MASK,
                            "customer_ssn" to ColumnAction.ALLOW, // Must NOT weaken static CONFIDENTIAL!
                            "internal_margin" to ColumnAction.DENY,
                        ),
                    )
                } else {
                    DatasetPolicyDecision.ALLOW
                }
            }
            val resolverB = DatasetPolicyResolver { caller, _, _ ->
                if (caller.hasRole("web_only") == true) {
                    DatasetPolicyDecision.of(
                        rowFilter = AccessPredicate.Comparison(channelAttr, AccessOperator.EQUAL, listOf("web")),
                    )
                } else {
                    DatasetPolicyDecision.ALLOW
                }
            }
            val resolverKAnon = DatasetPolicyResolver { caller, _, _ ->
                if (caller.hasRole("k_anon") == true) {
                    DatasetPolicyDecision.of(minGroupCount = 2)
                } else {
                    DatasetPolicyDecision.ALLOW
                }
            }
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset())), storageWithRows())
                .datasetPolicyResolvers(listOf(resolverA, resolverB, resolverKAnon))
                .build()
            val gw = engine.datasets[datasetType]!!
            val analystWeb = callerWithRoles("alice", "analyst", "web_only")

            // 1. Row filters intersect via AND (region='east' AND channel='web' -> o1, o2 only).
            val rows = gw.list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                analystWeb,
            ).toList()
            rows.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2")
            // 2. ColumnAction.MASK masks email; static CONFIDENTIAL floor keeps customer_ssn redacted/masked;
            //    ColumnAction.DENY strips internal_margin from rows.
            rows[0]["customer_email"].asString().assert().isNotEqualTo("a@example.com")
            rows[0]["customer_ssn"].asString().assert().isNotEqualTo("123-45-6789")
            rows[0].has("internal_margin").assert().isFalse()

            // 3. Filtering on a DENIED column is rejected.
            assertThrows<RuntimeException> {
                gw.list(ListQuery(EqualFilter(QueryField("internal_margin"), 30)), analystWeb).toList()
            }

            // 4. k-anonymity (minGroupCount = 2): row-level reads fail closed; east+store has 1 row (dropped),
            //    east+web has 2 rows (kept).
            val analystKAnon = callerWithRoles("bob", "analyst", "k_anon")
            assertThrows<ReadDeniedException> {
                gw.single(SingleQuery(MatchAllFilter), analystKAnon)
            }.message.assert().contains("k-anonymity")
            assertThrows<ReadDeniedException> {
                gw.list(ListQuery(MatchAllFilter), analystKAnon).toList()
            }.message.assert().contains("k-anonymity")
            assertThrows<ReadDeniedException> {
                gw.listResult(ListQuery(MatchAllFilter), analystKAnon)
            }
            assertThrows<ReadDeniedException> {
                gw.paged(PagedQuery(MatchAllFilter, pagination = Pagination(1, 2)), analystKAnon)
            }
            assertThrows<ReadDeniedException> {
                gw.cursor(CursorQuery(MatchAllFilter, size = 2), analystKAnon)
            }
            assertThrows<ReadDeniedException> {
                gw.stream(ListQuery(MatchAllFilter), analystKAnon).toList()
            }
            val grouped = gw.aggregate(
                AggregationQuery(
                    filter = MatchAllFilter,
                    groupBy = listOf(AggregationGroup.Terms.of(QueryField("channel"), "ch")),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("amount")),
                            "gmv",
                        ),
                    ),
                ),
                analystKAnon,
            ).toList()
            grouped.map { it["ch"].asString() }.assert().containsExactly("web")
            grouped.single()["gmv"].asLong().assert().isEqualTo(300L)
            grouped.single().has("__wow_k_count").assert().isFalse()

            // 5. COUNT below minGroupCount is suppressed.
            gw.count(CountQuery(EqualFilter(QueryField("channel"), "store")), analystKAnon)
                .count.assert().isEqualTo(0L)
            gw.count(CountQuery(EqualFilter(QueryField("channel"), "web")), analystKAnon)
                .count.assert().isEqualTo(2L)
        }

    @Test
    fun `ColumnAction per-role differences produce distinct QueryModelDescriptor versions for ETag isolation`() =
        runTest {
            val resolver = DatasetPolicyResolver { caller, _, _ ->
                when {
                    caller.hasRole("restricted") == true -> DatasetPolicyDecision.of(
                        columnActions = mapOf(
                            "internal_margin" to ColumnAction.DENY,
                            "customer_email" to ColumnAction.REDACT,
                        ),
                    )
                    caller.hasRole("masked") == true -> DatasetPolicyDecision.of(
                        columnActions = mapOf("customer_email" to ColumnAction.MASK),
                    )
                    else -> DatasetPolicyDecision.ALLOW
                }
            }
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset())), storageWithRows())
                .datasetPolicyResolvers(listOf(resolver))
                .build()
            val gw = engine.datasets[datasetType]!!

            val adminDesc = gw.describe(QueryEntry.HTTP, callerWithRoles("admin", "admin"))
            val maskedDesc = gw.describe(QueryEntry.HTTP, callerWithRoles("bob", "masked"))
            val restrictedDesc = gw.describe(QueryEntry.HTTP, callerWithRoles("carol", "restricted"))

            adminDesc.fields.map { it.path }.assert().contains("internal_margin")
            restrictedDesc.fields.map { it.path }.assert().doesNotContain("internal_margin")
            restrictedDesc.fields.single { it.path == "customer_email" }.sensitivity!!.level
                .assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)

            adminDesc.version.assert().isNotEqualTo(maskedDesc.version)
            maskedDesc.version.assert().isNotEqualTo(restrictedDesc.version)
            adminDesc.version.assert().isNotEqualTo(restrictedDesc.version)
            // Same role yields deterministic identical ETag version.
            gw.describe(QueryEntry.HTTP, callerWithRoles("carol2", "restricted")).version
                .assert().isEqualTo(restrictedDesc.version)
        }

    @Test
    @Suppress("LongMethod")
    fun `Layer 3 policy enforces across single, paged, cursor, listResult, stream, REDACT, DENY, and UnavailableDatasetQueryGateway`() =
        runTest {
            val resolver = DatasetPolicyResolver { caller, _, _ ->
                when {
                    caller.hasRole("blocked") == true -> DatasetPolicyDecision.deny()
                    caller.hasRole("redacted") == true -> DatasetPolicyDecision.of(
                        rowFilter = AccessPredicate.Comparison(regionAttr, AccessOperator.EQUAL, listOf("east")),
                        columnActions = mapOf(
                            "customer_email" to ColumnAction.REDACT,
                            "internal_margin" to ColumnAction.DENY,
                        ),
                    )
                    else -> DatasetPolicyDecision.ALLOW
                }
            }
            val engine = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset())), storageWithRows())
                .datasetPolicyResolvers(listOf(resolver))
                .build()
            val gw = engine.datasets[datasetType]!!
            val redactedCaller = callerWithRoles("erin", "redacted")
            val blockedCaller = callerWithRoles("mallory", "blocked")

            // Blocked caller cannot describe or query.
            gw.allowsDescribe(blockedCaller).assert().isFalse()
            gw.allowsDescribe(redactedCaller).assert().isTrue()
            assertThrows<ReadDeniedException> { gw.describe(QueryEntry.HTTP, blockedCaller) }
            assertThrows<ReadDeniedException> { gw.single(SingleQuery(MatchAllFilter), blockedCaller) }

            // single / paged / cursor / listResult / stream all apply rowFilter + REDACT (null) + DENY (removed).
            val single = gw.single(
                SingleQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                redactedCaller,
            )!!
            single["order_id"].asString().assert().isEqualTo("o1")
            single["customer_email"].isNull.assert().isTrue()
            single.has("internal_margin").assert().isFalse()

            val paged = gw.paged(
                PagedQuery(
                    MatchAllFilter,
                    sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC)),
                    pagination = Pagination(1, 2),
                ),
                redactedCaller,
            )
            paged.list.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2")
            paged.list.all { it["customer_email"].isNull && !it.has("internal_margin") }.assert().isTrue()

            val cursor = gw.cursor(
                CursorQuery(
                    MatchAllFilter,
                    sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC)),
                    size = 2,
                ),
                redactedCaller,
            )
            cursor.list.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2")
            cursor.list.all { it["customer_email"].isNull && !it.has("internal_margin") }.assert().isTrue()

            val listResult = gw.listResult(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                redactedCaller,
            )
            listResult.list.map { it["order_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            listResult.list.all { it["customer_email"].isNull && !it.has("internal_margin") }.assert().isTrue()

            val streamed = gw.stream(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))),
                redactedCaller,
            ).toList()
            streamed.map { it.record["order_id"].asString() }.assert().containsExactly("o1", "o2", "o3")
            streamed.all { it.record["customer_email"].isNull && !it.record.has("internal_margin") }.assert().isTrue()

            // Projection requesting DENIED column, or sorting/grouping/aggregating on REDACTED column, is rejected.
            assertThrows<ReadDeniedException> {
                gw.list(
                    ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("internal_margin")))),
                    redactedCaller,
                ).toList()
            }
            assertThrows<ReadDeniedException> {
                gw.list(
                    ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("customer_email"), Sort.Direction.ASC))),
                    redactedCaller,
                ).toList()
            }
            assertThrows<ReadDeniedException> {
                gw.aggregate(
                    AggregationQuery(
                        filter = MatchAllFilter,
                        groupBy = listOf(AggregationGroup.Terms.of(QueryField("customer_email"), "email")),
                        metrics = listOf(AggregationMetric.Count("c")),
                    ),
                    redactedCaller,
                ).toList()
            }

            // UnavailableDatasetQueryGateway also consults Layer 3 resolver on allowsDescribe and describe.
            val unavailableDataset = dataset().withUnavailable("rebuilding")
            val unavailable = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(unavailableDataset)), storageWithRows())
                .datasetPolicyResolvers(listOf(resolver))
                .build()
                .datasets[datasetType]!!
            unavailable.allowsDescribe(blockedCaller).assert().isFalse()
            assertThrows<ReadDeniedException> { unavailable.describe(QueryEntry.HTTP, blockedCaller) }
            unavailable.allowsDescribe(redactedCaller).assert().isTrue()

            // GovernedAggregates.deferred delegates both governs and policyOf.
            var called = 0
            val orderType = AggregateType("sales", "order")
            val deferred = GovernedAggregates.deferred {
                called++
                object : GovernedAggregates {
                    override fun governs(type: AggregateType): Boolean = type == orderType
                    override fun policyOf(type: AggregateType): GovernedAccessPolicy =
                        GovernedAccessPolicy(mode = "declarative", digest = "abc", ruleJson = "{}")
                }
            }
            deferred.governs(orderType).assert().isTrue()
            deferred.policyOf(orderType)!!.mode.assert().isEqualTo("declarative")
            called.assert().isEqualTo(2)
        }
}
