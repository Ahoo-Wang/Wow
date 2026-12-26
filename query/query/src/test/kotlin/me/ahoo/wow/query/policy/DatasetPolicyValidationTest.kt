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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.declaredDefinition
import me.ahoo.wow.query.descriptor.SearchDescriptor
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DatasetPolicyValidationTest {
    private val datasetType = AggregateType("sales", "orders_wide")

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
        field("items") {
            items { property("secret") { types(QueryValueType.INTEGER) } }
        }
        sensitive("customer_ssn", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
    }

    private fun QueryDataset.viewUnder(decision: DatasetPolicyDecision): EffectiveDataset =
        EffectiveDataset.of(this, decision, declaredDefinition())

    @Test
    @Suppress("LongMethod")
    fun `validateQuery rejects denied or redacted columns across all filter, group, metric, and expression AST shapes`() {
        val ds = dataset()
        val decision = DatasetPolicyDecision.of(
            columnActions = mapOf(
                "internal_margin" to ColumnAction.DENY,
                "items.secret" to ColumnAction.DENY,
                "customer_email" to ColumnAction.REDACT,
                "customer_ssn" to ColumnAction.MASK,
                "amount" to ColumnAction.ALLOW,
            ),
        )
        val deniedField = QueryField("internal_margin")
        val okField = QueryField("amount")
        val cases: List<Any> = listOf(
            ListQuery(AndFilter(listOf(EqualFilter(deniedField, 1)))),
            ListQuery(OrFilter(listOf(EqualFilter(deniedField, 1)))),
            ListQuery(NorFilter(listOf(EqualFilter(deniedField, 1)))),
            ListQuery(ElementMatchFilter(deniedField, MatchAllFilter)),
            ListQuery(ElementMatchFilter(QueryField("items"), EqualFilter(QueryField("secret"), 1))),
            ListQuery(
                ExpressionFilter(
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.ADD,
                        AggregationExpression.Field(deniedField),
                        AggregationExpression.Constant(1.0),
                    ),
                    ComparisonOperator.GT,
                    0.0,
                ),
            ),
            ListQuery(
                ExpressionFilter(
                    AggregationExpression.DateDiff(okField, deniedField, DateDiffUnit.DAY),
                    ComparisonOperator.GT,
                    0.0,
                ),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram.of(deniedField, "h", 10.0)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.Histogram.of(AggregationExpression.Field(deniedField), "h", 10.0),
                ),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.DateHistogram.of(deniedField, "d", AggregationDateUnit.DAY)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.DatePart.of(deniedField, "m", AggregationDatePart.entries.first())),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                metrics = listOf(AggregationMetric.DistinctCount(AggregationExpression.Field(deniedField), "dc")),
            ),
            AggregationQuery(
                metrics = listOf(AggregationMetric.Percentile(AggregationExpression.Field(deniedField), 0.95, "p95")),
            ),
            AggregationQuery(metrics = listOf(AggregationMetric.Any(deniedField, "any_v"))),
            AggregationQuery(
                metrics = listOf(AggregationMetric.First(okField, alias = "first_v", orderBy = deniedField)),
            ),
        )
        val effective = ds.viewUnder(decision)
        cases.forEach { query ->
            assertThrows<ReadDeniedException> { effective.validateQuery(query) }
        }
    }

    @Test
    fun `validateQuery canonicalizes aliases, blocks SearchFilter and elements, and allows AggregationQuery sort aliases`() {
        val ds = dataset()
        val decision = DatasetPolicyDecision.of(
            columnActions = mapOf(
                "internal_margin" to ColumnAction.DENY,
                "customer_email" to ColumnAction.REDACT,
            ),
        )
        // Field aliases cannot bypass DENY or REDACT in filter, sort, projection, or SearchFilter.
        val blocked: List<Any> = listOf(
            ListQuery(EqualFilter(QueryField("margin"), 10)),
            ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("margin")))),
            ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("email"), Sort.Direction.ASC))),
            ListQuery(SearchFilter("secret", setOf(QueryField("email")))),
            ListQuery(SearchFilter("secret")),
            AggregationQuery(
                elements = listOf(AggregationElement(QueryField("internal_margin"))),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                elements = listOf(
                    AggregationElement(QueryField("internal_margin"), EqualFilter(QueryField("sub"), 1)),
                ),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
        )
        val effective = ds.viewUnder(decision)
        blocked.forEach { query ->
            assertThrows<ReadDeniedException> { effective.validateQuery(query) }
        }
        // AggregationQuery.sort names output aliases, so sorting by an alias matching a protected column name succeeds.
        val aggWithCollidingAlias = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms.of(QueryField("region"), "r")),
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "internal_margin",
                ),
            ),
            sort = listOf(Sort(QueryField("internal_margin"), Sort.Direction.DESC)),
        )
        effective.validateQuery(aggWithCollidingAlias)
    }

    @Test
    fun `enforceKAnonymity reuses unfiltered Count, handles collisions and ungrouped queries, and rejects MAX_METRICS overflow`() {
        val gtZero = HavingExpression.Condition.of("_k_count", ComparisonOperator.GT, 0L)
        val existingQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms.of(QueryField("channel"), "ch")),
            metrics = listOf(AggregationMetric.Count("_k_count")),
            having = gtZero,
        )
        val reusedPlan = enforceKAnonymity(existingQuery, 3) { true }
        reusedPlan.countAlias.assert().isEqualTo("_k_count")
        reusedPlan.stripAliases.assert().isEmpty()
        reusedPlan.query.metrics.size.assert().isEqualTo(1)
        reusedPlan.query.having.assert().isNotNull()
        // A caller's AND keeps its depth: its operands sit beside the minimum's, not one level below them.
        val anded = AggregationQuery(
            groupBy = existingQuery.groupBy,
            metrics = existingQuery.metrics,
            having = gtZero and HavingExpression.Condition.of("_k_count", ComparisonOperator.LT, 9L),
        )
        (enforceKAnonymity(anded, 3) { true }.query.having as HavingExpression.And).operands.assert().hasSize(3)

        val filteredCountQuery = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms.of(QueryField("channel"), "ch")),
            metrics = listOf(AggregationMetric.Count("_k_count", EqualFilter(QueryField("region"), "east"))),
            having = gtZero,
        )
        val addedPlan = enforceKAnonymity(filteredCountQuery, 3) { true }
        addedPlan.countAlias.assert().isEqualTo("_k_count_1")
        addedPlan.filteredCountAliases.assert().containsExactly("_k_count")
        addedPlan.stripAliases.assert().containsExactly("_k_count_1")
        enforceKAnonymity(existingQuery, 1) { true }.countAlias.assert().isNull()

        val ungroupedQuery = AggregationQuery(
            metrics = listOf(
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField("amount")),
                    "total",
                ),
            ),
        )
        val ungroupedPlan = enforceKAnonymity(ungroupedQuery, 3) { true }
        ungroupedPlan.countAlias.assert().isEqualTo("_k_count")
        ungroupedPlan.stripAliases.assert().containsExactly("_k_count", "_k_count_1")
        // The sum is computed from the records that hold an amount: those are counted too.
        ungroupedPlan.filteredCountAliases.assert().containsExactly("_k_count_1")
        // Unless the field is never empty (a column proven to hold a value), or the query reads elements.
        enforceKAnonymity(ungroupedQuery, 3) { false }.stripAliases.assert().containsExactly("_k_count")
        val elements = AggregationQuery(
            elements = listOf(AggregationElement.of(QueryField("lines"))),
            metrics = ungroupedQuery.metrics,
        )
        enforceKAnonymity(elements, 3) { true }.stripAliases.assert().containsExactly("_k_count")
        ungroupedPlan.query.having.assert().isNull()

        val maxMetrics = (1..AggregationQuery.MAX_METRICS).map { idx ->
            AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("amount")),
                "m_$idx",
            )
        }
        assertThrows<QueryRequestException> {
            enforceKAnonymity(AggregationQuery(metrics = maxMetrics), 3) { true }
        }.code.assert().isEqualTo(QueryErrorCodes.INVALID_REQUEST)
    }

    @Test
    fun `trusted and service callers bypass Layer 3 and applyDescriptor strips protected columns from SearchDescriptor`() =
        runTest {
            val ds = dataset()
            val denyingResolver = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.deny() }
            DatasetPolicyEnforcement.evaluate(denyingResolver, ds, QueryType.LIST, QueryCaller.of(null))
                .assert().isSameAs(DatasetPolicyDecision.ALLOW)
            val serviceCaller = QueryCaller.of(Caller(tenantId = "t1", subject = "billing-service", service = true))
            DatasetPolicyEnforcement.evaluate(denyingResolver, ds, QueryType.LIST, serviceCaller)
                .assert().isSameAs(DatasetPolicyDecision.ALLOW)

            val decision = DatasetPolicyDecision.of(
                columnActions = mapOf(
                    "amount" to ColumnAction.ALLOW,
                    "customer_ssn" to ColumnAction.MASK,
                    "customer_email" to ColumnAction.REDACT,
                    "internal_margin" to ColumnAction.DENY,
                ),
                minGroupCount = 3,
            )
            val row = WowJson.mapper.createObjectNode().apply {
                put("amount", 42)
                put("customer_ssn", "already-masked")
                put("internal_margin", 9)
            }
            val effective = ds.viewUnder(decision)
            val enforcedRow = effective.applyRecord(row)
            enforcedRow["amount"].asInt().assert().isEqualTo(42)
            enforcedRow["customer_ssn"].asString().assert().isEqualTo("already-masked")
            enforcedRow.has("customer_email").assert().isFalse()
            enforcedRow.has("internal_margin").assert().isFalse()

            val storage = InMemoryDatasetStorage().apply { put("orders_wide", emptyList()) }
            val engine = QueryEngine.Builder(Manifest()).datasets(QueryDatasets(listOf(ds)), storage).build()
            val baseDesc = engine.datasets[datasetType]!!.describe(QueryEntry.HTTP, QueryCaller.of(null))
            val withSearch = baseDesc.copy(
                record = baseDesc.record.copy(
                    search = SearchDescriptor(
                        listOf(SearchMode.entries.first()),
                        listOf("internal_margin", "customer_email", "region"),
                    ),
                ),
            )
            val applied = effective.applyDescriptor(withSearch)
            applied.record.search!!.fields.assert().containsExactly("region")
            applied.fields.single { it.path == "customer_ssn" }.sensitivity!!.level
                .assert().isEqualTo(SensitivityLevel.CONFIDENTIAL)
        }
}
