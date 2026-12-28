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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.UnavailableDatasetQueryGateway
import me.ahoo.wow.query.dataset.declaredDefinition
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.describe
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class EffectiveDatasetTest {
    private val regionAttr: AccessAttribute.Single<Any, String> =
        AccessAttribute.single("region", String::class.java)

    private val dataset: QueryDataset = QueryDataset.of(DatasetName.of("analytics", "orders")) {
        tenant("tenantId")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("orders"))
        field("id") { types(QueryValueType.STRING) }
        field("tenantId") { types(QueryValueType.STRING) }
        field("region") { types(QueryValueType.STRING) }
        field("secret") {
            types(QueryValueType.STRING)
            aliases("hidden")
        }
        field("email") { types(QueryValueType.STRING) }
    }

    @Test
    fun `unrestricted projection allows everything with empty denied set and MatchAllFilter`() {
        val effective = EffectiveDataset.unrestricted(dataset)
        effective.dataset.assert().isSameAs(dataset)
        effective.decision.assert().isSameAs(DatasetPolicyDecision.ALLOW)
        effective.hidesGroups.assert().isFalse()
        effective.protectsPosition.assert().isFalse()
        effective.rowFilter.assert().isSameAs(MatchAllFilter)
        ("secret" in effective.denied).assert().isFalse()
        effective.requirePositionAllowed()
    }

    @Test
    fun `EffectiveDataset enforces denied aliases, position guard, row filter, masking, and windows`() {
        val decision = DatasetPolicyDecision.of(
            authorized = true,
            rowFilter = AccessPredicate.Comparison(regionAttr, AccessOperator.EQUAL, listOf("EU")),
            columnActions = mapOf(
                "secret" to ColumnAction.DENY,
                "email" to ColumnAction.REDACT,
                "id" to ColumnAction.MASK,
            ),
            minGroupCount = 5,
        )
        val effective = EffectiveDataset.of(dataset, decision, dataset.declaredDefinition())

        effective.hidesGroups.assert().isTrue()
        effective.protectsPosition.assert().isTrue()
        ("secret" in effective.denied).assert().isTrue()
        ("hidden" in effective.denied).assert().isTrue()
        ("email" in effective.denied).assert().isFalse()
        effective.rowFilter.assert().isEqualTo(EqualFilter(QueryField("region"), "EU"))

        assertThrows<ReadDeniedException> { effective.requirePositionAllowed() }
        assertThrows<ReadDeniedException> {
            val projected = ListQuery(
                MatchAllFilter,
                projection = Projection(include = listOf(QueryField("hidden"))),
            )
            effective.admitQuery(projected)
        }
        assertThrows<ReadDeniedException> {
            val windowed = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("region"), "region")),
                metrics = listOf(
                    AggregationMetric.Count.of("c"),
                    AggregationMetric.Derived("share", DerivedExpression.Total("c")),
                ),
            )
            effective.admitQuery(windowed)
        }

        val row = WowJson.mapper.createObjectNode().apply {
            put("id", "ord-1")
            put("secret", "top-secret")
            put("email", "a@b.com")
            put("region", "EU")
        }
        val applied = effective.applyRecord(row)
        applied.has("secret").assert().isFalse()
        applied["email"].isNull.assert().isTrue()
        applied["id"].asString().assert().isEqualTo("***")
        applied["region"].asString().assert().isEqualTo("EU")
    }

    @Test
    fun `EffectiveDataset rejects row-level queries fail-closed under k-anonymity`() {
        val effective = EffectiveDataset.of(dataset, DatasetPolicyDecision.of(minGroupCount = 5))

        assertThrows<ReadDeniedException> { effective.admitQuery(SingleQuery(MatchAllFilter)) }
            .message.assert().contains("k-anonymity")
        assertThrows<ReadDeniedException> { effective.admitQuery(ListQuery(MatchAllFilter)) }
        assertThrows<ReadDeniedException> {
            effective.admitQuery(PagedQuery(MatchAllFilter, pagination = Pagination(1, 10)))
        }
        assertThrows<ReadDeniedException> { effective.admitQuery(CursorQuery(MatchAllFilter, size = 10)) }
        effective.admitQuery(CountQuery(MatchAllFilter))
        effective.admitQuery(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("region"), "region")),
                metrics = listOf(AggregationMetric.Count.of("c")),
            ),
        )
    }

    @Test
    fun `UnavailableDatasetQueryGateway returns caller EffectiveDataset and deniedColumns from one evaluation`() =
        runTest {
            var calls = 0
            val resolver = DatasetPolicyResolver { _, _, _ ->
                calls++
                DatasetPolicyDecision.of(columnActions = mapOf("secret" to ColumnAction.DENY))
            }
            val gateway = UnavailableDatasetQueryGateway(
                dataset = dataset.withUnavailable("rebuilding"),
                policyResolver = resolver,
            )
            val caller = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1"))

            val effective = gateway.effectiveDataset(caller)
            effective.assert().isNotNull()
            ("secret" in effective!!.denied).assert().isTrue()
            ("hidden" in effective.denied).assert().isTrue()
            calls.assert().isEqualTo(1)
        }

    @Test
    fun `applyDescriptor preserves offered model-level rounding while filtering hidden fields and unoffered analyses`() {
        val numericDataset = QueryDataset.of(DatasetName.of("analytics", "scores")) {
            tenant("tenantId")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            storage(InMemoryDatasetStorage.binding("scores"))
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
            field("visible") { types(QueryValueType.DECIMAL) }
            field("hidden") { types(QueryValueType.DECIMAL) }
        }
        val logical = checkNotNull(numericDataset.declaredDefinition())
        val numericCaps = setOf(QueryCapability.EXACT_MATCH, QueryCapability.AGGREGATE_NUMERIC)
        val descriptor = QueryStorageFacts.build {
            listOf("id", "tenantId").forEach { name ->
                val p = QueryPathTemplate.fromField(QueryField(name))
                val template = QueryFieldBindingTemplate.of(p, null)
                binding(p, QueryValueBindings.of(mapOf(QueryCapability.EXACT_MATCH to template), p, p))
            }
            listOf("visible", "hidden").forEach { name ->
                val p = QueryPathTemplate.fromField(QueryField(name))
                val template = QueryFieldBindingTemplate.of(p, null)
                binding(p, QueryValueBindings.of(numericCaps.associateWith { template }, p, p))
            }
        }.compile(QueryModel.DATASET, logical, DatasetQueryModelProfile(numericDataset)).describe(null, null)

        val effective = EffectiveDataset.of(
            numericDataset,
            DatasetPolicyDecision.of(columnActions = mapOf("hidden" to ColumnAction.DENY)),
            logical,
        )
        effective.applyDescriptor(descriptor).analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("stddev", "variance", "percentile"), listOf("visible")),
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
        )

        val modelRounding = NumericRoundingDescriptor(
            "double",
            listOf("expression", "derived", "future-analysis"),
            emptyList(),
        )
        effective.applyDescriptor(
            descriptor.copy(analysis = descriptor.analysis.copy(expressions = false, rounding = listOf(modelRounding))),
        ).analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("derived", "future-analysis"), emptyList()),
        )

        effective.applyDescriptor(
            descriptor.copy(
                analysis = descriptor.analysis.copy(
                    expressions = false,
                    metrics = descriptor.analysis.metrics - "derived",
                    rounding = listOf(
                        NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList())
                    ),
                ),
            ),
        ).analysis.rounding.assert().isNull()
    }
}
