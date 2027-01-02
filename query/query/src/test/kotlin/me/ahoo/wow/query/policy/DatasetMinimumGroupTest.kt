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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.DerivedExpression.Constant
import me.ahoo.wow.api.query.DerivedExpression.MetricRef
import me.ahoo.wow.api.query.DerivedExpression.Previous
import me.ahoo.wow.api.query.DerivedExpression.Rank
import me.ahoo.wow.api.query.DerivedExpression.Running
import me.ahoo.wow.api.query.DerivedExpression.Total
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RewritableFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/** What a policy's minimum group count hides is in no row that is left. */
class DatasetMinimumGroupTest {
    private val name = DatasetName.of("sales", "daily")
    private val day = AggregationGroup.DateHistogram(QueryField("placed_at"), "day", AggregationDateUnit.DAY)
    private val amount = AggregationMetric.Numeric(
        AggregationFunction.SUM,
        AggregationExpression.Field(QueryField("amount")),
        "amount",
    )
    private val byDay = Sort(QueryField("day"), Sort.Direction.ASC)

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("order_id")
        eventTime("placed_at")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("daily"))
        listOf("tenant_id", "order_id").forEach { field(it) { types(QueryValueType.STRING) } }
        field("amount") { types(QueryValueType.INTEGER) }
        field("discount") { types(QueryValueType.INTEGER) }
        field("placed_at") {
            types(QueryValueType.INTEGER)
            temporalEpoch()
        }
        metric(SemanticMetricDescriptor.of("amount", amount))
        val doubledExpr = DerivedExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            MetricRef("amount"),
            Constant(2.0),
        )
        val shareExpr = DerivedExpression.Binary(
            AggregationExpressionOperator.DIVIDE,
            MetricRef("amount"),
            Total("amount"),
        )
        val percentExpr = DerivedExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            MetricRef("share"),
            Constant(100.0),
        )
        metric(SemanticMetricDescriptor.of("doubled", derived(doubledExpr)))
        metric(SemanticMetricDescriptor.of("share", derived(shareExpr, "share")))
        // Computed from a metric that has a window, so from the window too.
        metric(SemanticMetricDescriptor.of("percent", derived(percentExpr, "percent")))
    }

    private fun derived(expression: DerivedExpression, alias: String = "derived") =
        AggregationMetric.Derived(alias, expression)

    /** By default one record of 900 on the first day, two of 10 on the second, one of which has a discount of 3. */
    private fun gateway(
        minGroupCount: Int?,
        records: List<Pair<Long, Int>> = RECORDS,
        filters: List<QueryFilter> = emptyList(),
    ): DatasetQueryGateway = gateway(
        { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = minGroupCount) },
        records = records,
        filters = filters,
    )

    private fun gateway(
        policy: DatasetPolicyResolver,
        entryPolicy: QueryEntryPolicy? = null,
        records: List<Pair<Long, Int>> = RECORDS,
        observer: QueryObserver = QueryObserver.NONE,
        filters: List<QueryFilter> = emptyList(),
    ): DatasetQueryGateway {
        val storage = InMemoryDatasetStorage().apply {
            val rows = records.mapIndexed { index, (at, amount) ->
                val discount = if (index == 1) ""","discount":3""" else ""
                WowJson.mapper.readTree(
                    """{"tenant_id":"t1","order_id":"o$index","placed_at":$at,"amount":$amount$discount}""",
                ) as ObjectNode
            }
            put("daily", rows)
        }
        return QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), storage)
            .datasetPolicyResolvers(listOf(policy))
            .observers(listOf(observer))
            .filters(filters)
            .apply { entryPolicy?.let(::entryPolicy) }
            .build().datasets[name]!!
    }

    private fun query(expression: DerivedExpression) =
        AggregationQuery(groupBy = listOf(day), metrics = listOf(amount, derived(expression)), sort = listOf(byDay))

    private val ann = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true))

    @Test
    fun `a window is refused while small groups are hidden, since a row left would hold their values`(): Unit = runTest {
        val windows = listOf(
            Previous("amount", along = "day"),
            Total("amount"),
            Running("amount", byDay),
            Rank("amount"),
            DerivedExpression.Binary(
                AggregationExpressionOperator.SUBTRACT,
                MetricRef("amount"),
                DerivedExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    Constant(1.0),
                    Previous("amount", along = "day"),
                ),
            ),
        )
        windows.forEach { window ->
            val refused = assertThrows<ReadDeniedException>(window.toString()) {
                gateway(minGroupCount = 2).aggregate(query(window), ann).toList()
            }
            refused.message.assert().contains("window")
            // A minimum of 1 hides no group, as none at all.
            listOf(1, null).forEach { min ->
                gateway(min).aggregate(query(window), ann).toList().assert().describedAs("$window").hasSize(2)
            }
        }
        // What is computed from the row's own metrics holds no other group's.
        val doubled = DerivedExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            MetricRef("amount"),
            Constant(2.0),
        )
        gateway(minGroupCount = 2).aggregate(query(doubled), ann).toList()
            .map { it["derived"].asInt() }.assert().containsExactly(40)
    }

    @Test
    fun `policies composed hide by the larger minimum, and a service or trusted code is hidden nothing`(): Unit =
        runTest {
            val composed = DatasetPolicyResolver.allOf(
                listOf(1, 2).map { min ->
                    DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = min) }
                },
            )
            val total = query(Total("amount"))
            assertThrows<ReadDeniedException> { gateway(composed).aggregate(total, ann).toList() }
            listOf(QueryCaller.of(Caller.ofService("reports", "t1")), QueryCaller.of(null)).forEach { caller ->
                gateway(composed).aggregate(total, caller).toList().assert().hasSize(2)
                val analysis = gateway(composed).describe(QueryEntry.HTTP, caller).analysis
                analysis.windows.assert().isNotEmpty()
                analysis.hidesGroups.assert().isFalse()
            }
            gateway(composed).describe(QueryEntry.HTTP, ann).analysis.hidesGroups.assert().isTrue()
        }

    @Test
    fun `the descriptor says that groups may be hidden, and says nothing where none is (#10806)`(): Unit = runTest {
        val hiding = gateway(minGroupCount = 2).describe(QueryEntry.HTTP, ann)
        hiding.analysis.hidesGroups.assert().isTrue()
        val json = QueryJson.mapper.writeValueAsString(hiding)
        QueryJson.mapper.readTree(json)["analysis"]["hidesGroups"].booleanValue().assert().isTrue()
        QueryJson.mapper.readValue(json, QueryModelDescriptor::class.java).assert().isEqualTo(hiding)
        // A minimum of 1 hides no group, as none at all: the member is left out, and read back as false.
        listOf(1, null).forEach { min ->
            val whole = gateway(min).describe(QueryEntry.HTTP, ann)
            whole.analysis.hidesGroups.assert().describedAs("$min").isFalse()
            whole.version.assert().isNotEqualTo(hiding.version)
            val written = QueryJson.mapper.writeValueAsString(whole)
            QueryJson.mapper.readTree(written)["analysis"].has("hidesGroups").assert().describedAs("$min").isFalse()
            QueryJson.mapper.readValue(written, QueryModelDescriptor::class.java).assert().isEqualTo(whole)
        }
    }

    @Test
    fun `a dense fill brings back neither a hidden bucket nor an empty one (#10806)`(): Unit = runTest {
        // Two records on the first and the fourth day, one on the second, none on the third.
        val records = listOf(0L to 10, 0L to 10, DAY to 900, 3 * DAY to 10, 3 * DAY to 10)
        val filled = AggregationQuery(
            groupBy = listOf(day.copy(dense = true)),
            metrics = listOf(AggregationMetric.Count("n")),
            sort = listOf(byDay),
        )
        gateway(minGroupCount = null, records).aggregate(filled, ann).toList()
            .map { it["n"].asInt() }.assert().containsExactly(2, 1, 0, 2)
        gateway(minGroupCount = 2, records).aggregate(filled, ann).toList()
            .map { it["n"].asInt() }.assert().containsExactly(2, 2)
    }

    @Test
    fun `the descriptor offers no window, no row paging, and no declared metric that has one, while small groups are hidden`(): Unit =
        runTest {
            val hiding = gateway(minGroupCount = 2).describe(QueryEntry.HTTP, ann)
            hiding.analysis.windows.assert().isEmpty()
            hiding.record.paging.assert().isEmpty()
            hiding.record.stream.resumable.assert().isFalse()
            hiding.limits.aggregation.maxMetrics.assert().isEqualTo(AggregationQuery.MAX_METRICS - 1)
            hiding.limits.aggregation.maxExpressionDepth.assert().isEqualTo(AggregationQuery.MAX_EXPRESSION_DEPTH - 1)
            hiding.metrics!!.map { it.name }.assert().containsExactly("amount", "doubled")
            listOf(1, null).forEach { min ->
                val whole = gateway(min).describe(QueryEntry.HTTP, ann)
                whole.analysis.windows.assert().containsAll(WindowFunction.entries)
                whole.record.paging.assert().isNotEmpty()
                whole.limits.aggregation.maxMetrics.assert().isEqualTo(AggregationQuery.MAX_METRICS)
                whole.limits.aggregation.maxExpressionDepth.assert().isEqualTo(AggregationQuery.MAX_EXPRESSION_DEPTH)
                whole.metrics!!.map { it.name }.assert().containsExactly("amount", "doubled", "share", "percent")
            }
        }

    private fun sumOf(alias: String, orderId: String?) = AggregationMetric.Numeric(
        AggregationFunction.SUM,
        AggregationExpression.Field(QueryField("amount")),
        alias,
        orderId?.let { EqualFilter(QueryField("order_id"), it) } ?: MatchAllFilter,
    )

    @Test
    fun `a group whose metric's own filter holds fewer records than the minimum is hidden`(): Unit = runTest {
        // The second day holds two records, but the sum filtered on one order answers for that order alone.
        val one = AggregationQuery(groupBy = listOf(day), metrics = listOf(sumOf("o1", "o1")), sort = listOf(byDay))
        gateway(minGroupCount = 2).aggregate(one, ann).toList().assert().isEmpty()
        // Ungrouped, the one row is the whole dataset's, hidden by the same rule.
        val whole = AggregationQuery(metrics = listOf(amount, sumOf("o1", "o1")))
        gateway(minGroupCount = 2).aggregate(whole, ann).toList().assert().isEmpty()
        // A minimum of 1 hides none: the first day computes the sum from no record.
        gateway(minGroupCount = 1).aggregate(one, ann).toList().map { it["o1"].asInt() }.assert().containsExactly(0, 10)
    }

    @Test
    fun `a group where a metric's input holds a value on fewer records than the minimum is hidden`(): Unit = runTest {
        // The second day holds two records, one with a discount: its sum, or a value computed from it, is that one's.
        val discount = AggregationExpression.Field(QueryField("discount"))
        val amountPlusDiscount = AggregationExpression.Binary(
            AggregationExpressionOperator.ADD,
            AggregationExpression.Field(QueryField("amount")),
            discount,
        )
        listOf(discount, amountPlusDiscount).forEach { input ->
            val sum = AggregationMetric.Numeric(AggregationFunction.SUM, input, "discount")
            val query = AggregationQuery(groupBy = listOf(day), metrics = listOf(sum), sort = listOf(byDay))
            gateway(minGroupCount = 2).aggregate(query, ann).toList().assert().describedAs("$input").isEmpty()
            gateway(minGroupCount = 1).aggregate(query, ann).toList().assert().describedAs("$input").hasSize(2)
        }
    }

    @Test
    fun `a group is kept only when every metric's filter meets the minimum, hiding zero-count metrics`(): Unit =
        runTest {
            val tens = AggregationMetric.Numeric(
                AggregationFunction.SUM,
                AggregationExpression.Field(QueryField("amount")),
                "tens",
                EqualFilter(QueryField("amount"), 10),
            )
            // Including `o0` (0 matching records on the second day) hides that group too.
            val withEmpty = AggregationQuery(
                groupBy = listOf(day),
                metrics = listOf(amount, tens, sumOf("o0", "o0")),
                sort = listOf(byDay),
            )
            gateway(minGroupCount = 2).aggregate(withEmpty, ann).toList().assert().isEmpty()

            val query = AggregationQuery(
                groupBy = listOf(day),
                metrics = listOf(amount, tens),
                sort = listOf(byDay),
            )
            val rows = gateway(minGroupCount = 2).aggregate(query, ann).toList()
            rows.map { it["tens"].asInt() }.assert().containsExactly(20)
            // Only the metrics asked for, none of the counts the minimum is judged by.
            rows.single().propertyNames().toList().assert().containsExactlyInAnyOrder("day", "amount", "tens")
        }

    @Test
    fun `a count the query declares is reused, and kept`(): Unit =
        runTest {
            fun query(filter: EqualFilter) = AggregationQuery(
                groupBy = listOf(day),
                metrics = listOf(
                    AggregationMetric.Count("n", filter),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount")),
                        "sum",
                        filter,
                    ),
                ),
                sort = listOf(byDay),
            )
            gateway(minGroupCount = 2).aggregate(query(EqualFilter(QueryField("order_id"), "o1")), ann).toList()
                .assert().isEmpty()
            val rows = gateway(minGroupCount = 2).aggregate(query(EqualFilter(QueryField("amount"), 10)), ann).toList()
            rows.map { it["n"].asInt() }.assert().containsExactly(2)
            rows.single().propertyNames().toList().assert().containsExactlyInAnyOrder("day", "n", "sum")
            // The declared count is the filter's: added are only the group's count and that of the sum's inputs.
            val plan = enforceKAnonymity(query(EqualFilter(QueryField("amount"), 10)), 2) { true }
            plan.filteredCountAliases.assert().contains("n")
            plan.stripAliases.assert().hasSize(2)
        }

    @Test
    fun `the counts a minimum needs that do not fit the limit of metrics are refused, naming what to send`(): Unit =
        runTest {
            // An unfiltered count is declared, as before; the filtered sums need a count each that does not fit.
            val metrics = listOf(AggregationMetric.Count("n"), amount) +
                (2 until AggregationQuery.MAX_METRICS).map { sumOf("m$it", "o$it") }
            val query = AggregationQuery(groupBy = listOf(day), metrics = metrics, sort = listOf(byDay))
            val refused = assertThrows<QueryRequestException> {
                gateway(minGroupCount = 2).aggregate(query, ann).toList()
            }
            refused.code.assert().isEqualTo(QueryErrorCodes.INVALID_REQUEST)
            refused.message.assert().contains("fewer metrics, or fewer distinct metric filters and inputs")
            gateway(minGroupCount = null).aggregate(query, ann).toList().assert().hasSize(2)
        }

    @Test
    fun `a count limited below the minimum is counted up to it, then cut to the limit (#10143)`(): Unit = runTest {
        val all = gateway(minGroupCount = 2)
        // Three records match: counted up to the minimum, 2 passes it, then cut to the limit 1, not exact.
        all.count(CountQuery(MatchAllFilter, limit = 1), ann).assert().isEqualTo(CountResult(1, exact = false))
        // One record matches: below the minimum, whatever the limit.
        val one = CountQuery(EqualFilter(QueryField("order_id"), "o1"), limit = 1)
        all.count(one, ann).assert().isEqualTo(CountResult(0, exact = false))
        // Two match, below a minimum of 3: 0, though the first count stopped at the limit.
        val two = CountQuery(EqualFilter(QueryField("amount"), 10), limit = 1)
        gateway(minGroupCount = 3).count(two, ann).assert().isEqualTo(CountResult(0, exact = false))
        // None matches: 0, not exact, matching 1..min-1.
        val none = CountQuery(EqualFilter(QueryField("order_id"), "none"), limit = 1)
        all.count(none, ann).assert().isEqualTo(CountResult(0, exact = false))
        // A limit at or above the minimum, or none, is counted as asked.
        all.count(CountQuery(MatchAllFilter, limit = 2), ann).assert().isEqualTo(CountResult(2, exact = false))
        all.count(CountQuery(MatchAllFilter), ann).assert().isEqualTo(CountResult(3, exact = true))
        gateway(minGroupCount = null).count(CountQuery(MatchAllFilter, limit = 1), ann).assert()
            .isEqualTo(CountResult(1, exact = false))
    }

    /** An application's filter that leaves every count the limit [limit]. */
    private fun limiting(limit: Int?, at: Int) = object : QueryFilter {
        override val order: Int = at

        @Suppress("UNCHECKED_CAST")
        override suspend fun <Q : RewritableFilter<Q>> prepare(context: QueryContext<Q>): Q =
            (context.query as? CountQuery)?.let { CountQuery(it.filter, limit) } as Q? ?: context.query
    }

    @Test
    fun `a filter that limits a count below the minimum cuts the count, and never hides it`(): Unit = runTest {
        val none = CountQuery(EqualFilter(QueryField("order_id"), "none"))
        val one = CountQuery(EqualFilter(QueryField("order_id"), "o1"))
        listOf(0, Int.MIN_VALUE, Int.MAX_VALUE).forEach { order ->
            val capped = gateway(minGroupCount = 2, filters = listOf(limiting(1, order)))
            // Three records match, whatever limit the caller names: over the minimum, then cut to the filter's 1.
            listOf(null, 1, 3).forEach { limit ->
                capped.count(CountQuery(MatchAllFilter, limit), ann).assert().describedAs("limit $limit, order $order")
                    .isEqualTo(CountResult(1, exact = false))
            }
            // What the minimum hides stays hidden.
            listOf(none, one).forEach {
                capped.count(it, ann).assert().describedAs("order $order").isEqualTo(CountResult(0, exact = false))
            }
            // Nor does a filter that leaves out the caller's limit answer more than the caller asked for.
            gateway(minGroupCount = 2, filters = listOf(limiting(null, order)))
                .count(CountQuery(MatchAllFilter, limit = 2), ann)
                .assert().describedAs("order $order").isEqualTo(CountResult(2, exact = false))
        }
    }

    @Test
    fun `counts of 0 and 1 to k-1 produce identical answers across count and aggregation`(): Unit = runTest {
        val gw = gateway(minGroupCount = 2)
        val zeroFilter = EqualFilter(QueryField("order_id"), "none")
        val oneFilter = EqualFilter(QueryField("order_id"), "o1")

        // Count: 0 and 1 answer identically without limit, with limit < k, and with limit >= k.
        listOf(null, 1, 2).forEach { limit ->
            gw.count(CountQuery(zeroFilter, limit), ann).assert().describedAs("limit=$limit")
                .isEqualTo(CountResult(0, exact = false))
                .isEqualTo(gw.count(CountQuery(oneFilter, limit), ann))
        }

        // Ungrouped aggregation with root filter: 0 and 1 both return no rows.
        val ungroupedZero = AggregationQuery(filter = zeroFilter, metrics = listOf(AggregationMetric.Count("n")))
        val ungroupedOne = AggregationQuery(filter = oneFilter, metrics = listOf(AggregationMetric.Count("n")))
        gw.aggregate(ungroupedZero, ann).toList().assert().isEmpty()
        gw.aggregate(ungroupedOne, ann).toList().assert().isEmpty()

        // Ungrouped aggregation with filtered metric on a >= k dataset: 0 and 1 both return no rows.
        val filteredZero = AggregationQuery(metrics = listOf(AggregationMetric.Count("hit", zeroFilter)))
        val filteredOne = AggregationQuery(metrics = listOf(AggregationMetric.Count("hit", oneFilter)))
        gw.aggregate(filteredZero, ann).toList().assert().isEmpty()
        gw.aggregate(filteredOne, ann).toList().assert().isEmpty()

        // Grouped aggregation: a group where a filtered metric matches 0 vs 1 records is hidden in both cases.
        val groupedZero = AggregationQuery(
            groupBy = listOf(day),
            metrics = listOf(amount, sumOf("hit", "none")),
            sort = listOf(byDay),
        )
        val groupedOne = AggregationQuery(
            groupBy = listOf(day),
            metrics = listOf(amount, sumOf("hit", "o1")),
            sort = listOf(byDay),
        )
        gw.aggregate(groupedZero, ann).toList().assert().isEmpty()
        gw.aggregate(groupedOne, ann).toList().assert().isEmpty()
    }

    @Test
    fun `a count whose entry budget is below the minimum is refused identically for three, one and zero matches (#10346)`(): Unit =
        runTest {
            val budget = QueryEntryPolicy(
                http = QueryBudget(QueryBudget.HTTP_LABEL, countLimit = 2),
                inProcess = QueryBudget(QueryBudget.IN_PROCESS_LABEL, countLimit = 1),
            )
            val gw = gateway({ _, _, _ -> DatasetPolicyDecision.of(minGroupCount = 3) }, budget)
            val http = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true), QueryEntry.HTTP)
            val filters = listOf(
                MatchAllFilter, // 3 matches
                EqualFilter(QueryField("order_id"), "o1"), // 1 match
                EqualFilter(QueryField("order_id"), "none"), // 0 matches
            )

            val httpMessages = filters.flatMap { filter ->
                listOf(null, 1, 2, 5).map { limit ->
                    val refused = assertThrows<QueryExecutionException>("filter=$filter, limit=$limit") {
                        gw.count(CountQuery(filter, limit), http)
                    }
                    refused.errorCode.assert().isEqualTo(QueryErrors.FAILED)
                    refused.message.assert()
                        .contains("minGroupCount[3]")
                        .contains("HTTP budget countLimit[2]")
                        .contains("Raise the HTTP countLimit to at least 3")
                        .contains("lower minGroupCount to at most 2")
                    refused.message
                }
            }
            httpMessages.distinct().assert().hasSize(1)

            // In-process budget below minimum refuses with its own label and values.
            val inProcess = QueryCaller.of(
                Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true),
                QueryEntry.IN_PROCESS,
            )
            val inProcessRefused = assertThrows<QueryExecutionException> {
                gw.count(CountQuery(MatchAllFilter), inProcess)
            }
            inProcessRefused.errorCode.assert().isEqualTo(QueryErrors.FAILED)
            inProcessRefused.message.assert()
                .contains("minGroupCount[3]")
                .contains("In-process budget countLimit[1]")

            // Unbounded entry and an entry with countLimit = 0 (unlimited) are not contradicted and answer normally.
            val unbounded = QueryCaller.of(
                Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true),
                QueryEntry.UNBOUNDED,
            )
            gw.count(CountQuery(MatchAllFilter), unbounded).assert().isEqualTo(CountResult(3, exact = true))
            val unlimited = gateway(
                { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = 3) },
                QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, countLimit = 0)),
            )
            unlimited.count(CountQuery(MatchAllFilter), http).assert().isEqualTo(CountResult(3, exact = true))

            // Aggregation still runs under a count budget below the minimum.
            val agg = AggregationQuery(groupBy = listOf(day), metrics = listOf(AggregationMetric.Count("n")))
            gw.aggregate(agg, http).toList().assert().isEmpty()

            // A denied caller gets the authorization refusal, never the budget contradiction.
            val denied = gateway({ _, _, _ -> DatasetPolicyDecision.deny("denied") }, budget)
            assertThrows<ReadDeniedException> { denied.count(CountQuery(MatchAllFilter), http) }
        }

    @Test
    fun `count budget conflict warning is deduplicated and bounded (#10346)`() {
        countBudgetConflictsLogged.clear()
        try {
            val httpBudget = QueryBudget(QueryBudget.HTTP_LABEL, countLimit = 1)
            // Non-hiding minimums (null, 1) do not conflict and log nothing.
            refuseCountBudgetBelowMinimum(DatasetPolicyDecision.of(minGroupCount = null), dataset, httpBudget)
            refuseCountBudgetBelowMinimum(DatasetPolicyDecision.of(minGroupCount = 1), dataset, httpBudget)
            countBudgetConflictsLogged.assert().isEmpty()

            // Repeated identical conflict logs once.
            repeat(3) {
                assertThrows<QueryExecutionException> {
                    refuseCountBudgetBelowMinimum(DatasetPolicyDecision.of(minGroupCount = 2), dataset, httpBudget)
                }
            }
            countBudgetConflictsLogged.assert().hasSize(1)

            // Distinct conflicts are capped at MAX_COUNT_BUDGET_CONFLICT_LOGS so dynamic policies cannot grow the set.
            for (min in 2..(MAX_COUNT_BUDGET_CONFLICT_LOGS + 20)) {
                assertThrows<QueryExecutionException> {
                    refuseCountBudgetBelowMinimum(DatasetPolicyDecision.of(minGroupCount = min), dataset, httpBudget)
                }
            }
            countBudgetConflictsLogged.assert().hasSize(MAX_COUNT_BUDGET_CONFLICT_LOGS)
        } finally {
            countBudgetConflictsLogged.clear()
        }
    }

    @Test
    fun `a count whose minimum is at or below the entry budget answers as before (#10346)`(): Unit = runTest {
        val http = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true), QueryEntry.HTTP)
        val atLimit = gateway(
            { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = 2) },
            QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, countLimit = 2)),
        )
        // Minimum equals countLimit: three matches capped at 2, recount from limit 1 works, 1 and 0 still answer 0.
        atLimit.count(CountQuery(MatchAllFilter), http).assert().isEqualTo(CountResult(2, exact = false))
        atLimit.count(CountQuery(MatchAllFilter, limit = 1), http).assert().isEqualTo(CountResult(1, exact = false))
        atLimit.count(CountQuery(EqualFilter(QueryField("amount"), 10)), http).assert()
            .isEqualTo(CountResult(2, exact = true))
        atLimit.count(CountQuery(EqualFilter(QueryField("amount"), 10), limit = 1), http).assert()
            .isEqualTo(CountResult(1, exact = false))
        atLimit.count(CountQuery(EqualFilter(QueryField("order_id"), "o1")), http).assert()
            .isEqualTo(CountResult(0, exact = false))
        atLimit.count(CountQuery(EqualFilter(QueryField("order_id"), "o1"), limit = 1), http).assert()
            .isEqualTo(CountResult(0, exact = false))
        atLimit.count(CountQuery(EqualFilter(QueryField("order_id"), "none")), http).assert()
            .isEqualTo(CountResult(0, exact = false))
        atLimit.count(CountQuery(EqualFilter(QueryField("order_id"), "none"), limit = 1), http).assert()
            .isEqualTo(CountResult(0, exact = false))

        // Minimum below countLimit: answers exact count up to countLimit and hides 0..min-1.
        val belowLimit = gateway(
            { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = 2) },
            QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, countLimit = 5)),
        )
        belowLimit.count(CountQuery(MatchAllFilter), http).assert().isEqualTo(CountResult(3, exact = true))
        belowLimit.count(CountQuery(MatchAllFilter, limit = 1), http).assert().isEqualTo(CountResult(1, exact = false))
        belowLimit.count(CountQuery(EqualFilter(QueryField("order_id"), "o1")), http).assert()
            .isEqualTo(CountResult(0, exact = false))

        // Minimum of 1 (or null) hides nothing and does not contradict countLimit = 1.
        listOf(1, null).forEach { min ->
            val noHide = gateway(
                { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = min) },
                QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, countLimit = 1)),
            )
            noHide.count(CountQuery(MatchAllFilter), http).assert().isEqualTo(CountResult(1, exact = false))
            noHide.count(CountQuery(EqualFilter(QueryField("order_id"), "o1")), http).assert()
                .isEqualTo(CountResult(1, exact = true))
        }
    }

    @Test
    fun `descriptor metric and depth limits under a minimum group count match what admission accepts`(): Unit =
        runTest {
            val restricted = gateway(minGroupCount = 2)
            val limits = restricted.describe(QueryEntry.HTTP, ann).limits.aggregation
            val atMetricLimit = (0 until limits.maxMetrics).map {
                AggregationMetric.AnyValue(
                    QueryField("amount"),
                    "m$it"
                )
            }
            restricted.aggregate(
                AggregationQuery(groupBy = listOf(day), metrics = atMetricLimit, sort = listOf(byDay)),
                ann,
            ).toList().assert().hasSize(1)
            val overMetricLimit = atMetricLimit + AggregationMetric.AnyValue(QueryField("amount"), "extra")
            assertThrows<QueryRequestException> {
                restricted.aggregate(
                    AggregationQuery(groupBy = listOf(day), metrics = overMetricLimit, sort = listOf(byDay)),
                    ann,
                ).toList()
            }

            fun nestedOr(depth: Int): HavingExpression {
                var current: HavingExpression = HavingExpression.Condition.of("amount", ComparisonOperator.GTE, 0.0)
                repeat(depth - 1) {
                    current = HavingExpression.Or.of(
                        listOf(current, HavingExpression.Condition.of("amount", ComparisonOperator.GTE, 0.0)),
                    )
                }
                return current
            }
            restricted.aggregate(
                AggregationQuery(
                    groupBy = listOf(day),
                    metrics = listOf(amount),
                    having = nestedOr(limits.maxExpressionDepth),
                    sort = listOf(byDay),
                ),
                ann,
            ).toList().assert().hasSize(1)
            assertThrows<QueryRequestException> {
                restricted.aggregate(
                    AggregationQuery(
                        groupBy = listOf(day),
                        metrics = listOf(amount),
                        having = nestedOr(limits.maxExpressionDepth + 1),
                        sort = listOf(byDay),
                    ),
                    ann,
                ).toList()
            }
        }

    @Test
    fun `count with limit below minGroupCount evaluates policy and authorizer once and emits one consistent audit`() =
        runTest {
            val storage = InMemoryDatasetStorage().apply {
                val rows = RECORDS.mapIndexed { index, (at, amount) ->
                    WowJson.mapper.readTree(
                        """{"tenant_id":"t1","order_id":"o$index","placed_at":$at,"amount":$amount}""",
                    ) as ObjectNode
                }
                put("daily", rows)
            }
            var resolverCalls = 0
            var authorizerCalls = 0
            val audits = mutableListOf<me.ahoo.wow.query.observe.QueryAudit>()
            val observer = object : me.ahoo.wow.query.observe.QueryObserver {
                override val audits: Boolean = true
                override fun onAudit(audit: me.ahoo.wow.query.observe.QueryAudit) {
                    audits += audit
                }
            }
            val resolver = DatasetPolicyResolver { _, _, _ ->
                resolverCalls++
                if (resolverCalls == 1) {
                    DatasetPolicyDecision.of(minGroupCount = 2)
                } else {
                    DatasetPolicyDecision.of(minGroupCount = 5)
                }
            }
            val authorizer = ReadAuthorizer { _, _ ->
                authorizerCalls++
                me.ahoo.wow.spi.auth.Authorization.Allowed
            }
            val gw = QueryEngine.Builder(Manifest())
                .datasets(QueryDatasets(listOf(dataset)), storage)
                .readAuthorizers(listOf(authorizer))
                .datasetPolicyResolvers(listOf(resolver))
                .observers(listOf(observer))
                .build().datasets[name]!!

            val result = gw.count(CountQuery(MatchAllFilter, limit = 1), ann)
            result.assert().isEqualTo(CountResult(1, exact = false))
            resolverCalls.assert().isEqualTo(1)
            authorizerCalls.assert().isEqualTo(1)
            audits.assert().hasSize(1)
            audits.single().rows.assert().isEqualTo(1L)
        }

    @Test
    fun `the decision a limited count began under governs it whole, whatever the policy says a moment later`() =
        runTest {
            val orderId = AccessAttribute.single<Any, String>("order_id", String::class.java)
            fun only(vararg ids: String) =
                AccessPredicate.Comparison(orderId, AccessOperator.IN, ids.toList())

            val everyRow = DatasetPolicyDecision.of(minGroupCount = 2)
            val oneRow = DatasetPolicyDecision.of(minGroupCount = 2, rowFilter = only("o0"))
            val denied = DatasetPolicyDecision.deny()
            val passes = CountResult(1, exact = false)
            val hidden = CountResult(0, exact = false)
            // Three rows pass the first decision, one passes the later: neither the filter nor the denial cuts in.
            listOf(
                Triple(everyRow, oneRow, passes),
                Triple(everyRow, denied, passes),
                Triple(oneRow, everyRow, hidden),
            ).forEach { (first, later, expected) ->
                var asked = 0
                val seen = mutableListOf<QueryAudit>()
                val gw = gateway(
                    { _, _, _ -> if (asked++ == 0) first else later },
                    observer = object : QueryObserver {
                        override val audits: Boolean = true
                        override fun onAudit(audit: QueryAudit) {
                            seen += audit
                        }
                    },
                )
                val label = "$first, then $later"
                gw.count(CountQuery(MatchAllFilter, limit = 1), ann).assert().describedAs(label).isEqualTo(expected)
                asked.assert().describedAs(label).isEqualTo(1)
                seen.map { it.outcome }.assert().describedAs(label).containsExactly(QueryAudit.Outcome.COMPLETE)
            }
        }

    private companion object {
        const val DAY = 86_400_000L
        val RECORDS = listOf(0L to 900, DAY to 10, DAY to 10)
    }
}
