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

package me.ahoo.wow.query

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.aggregation.PreviousStep
import me.ahoo.wow.query.aggregation.withFilter
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.resolve.integralLong
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.concurrent.TimeUnit

class PreviousWindowsTest {
    private val schema = boundSchemaFixture(
        objectFixture(
            "aggregateId" to scalarFixture(),
            "deleted" to scalarFixture(QueryValueType.BOOLEAN),
            "province" to scalarFixture(),
            "amount" to scalarFixture(QueryValueType.INTEGER),
            "createdAt" to scalarFixture(QueryValueType.INTEGER, Temporal.Epoch(TimeUnit.MILLISECONDS)),
            "paidAt" to scalarFixture(QueryValueType.INTEGER, Temporal.Epoch(TimeUnit.SECONDS)),
        ),
    )
    private val createdAt = QueryField("createdAt")
    private val province = AggregationGroup.Terms(QueryField("province"), "province")
    private val month = AggregationGroup.DateHistogram(createdAt, "month", AggregationDateUnit.MONTH)
    private val gmv = AggregationMetric.Numeric(
        AggregationFunction.SUM,
        AggregationExpression.Field(QueryField("amount")),
        "gmv",
    )

    private fun yoy(filter: FilterExpression, groupBy: List<AggregationGroup> = listOf(province, month)) =
        AggregationQuery(
            filter = filter,
            groupBy = groupBy,
            metrics = listOf(
                gmv,
                AggregationMetric.Derived(
                    "yoy",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.DIVIDE,
                        DerivedExpression.MetricRef("gmv"),
                        DerivedExpression.Previous("gmv", "month", period = AggregationDateUnit.YEAR),
                    ),
                ),
            ),
        )

    @Test
    fun `year over year reads the shifted range once more and joins it on the shifted bucket`() {
        runTest {
            val thisYear = listOf(row("zj", JAN_2026, 120), row("zj", FEB_2026, 90), row("js", JAN_2026, 50))
            val lastYear = listOf(row("zj", JAN_2025, 100), row("zj", FEB_2025, 0), row("sh", JAN_2025, 10))
            val backend = RecordingBackend { query ->
                val lower = ((query.filter as AndFilter).operands[0] as GreaterThanOrEqualFilter).value.integralLong()
                (if (lower == JAN_2026) thisYear else lastYear).map { it.deepCopy() }.asFlow()
            }
            val filter = AndFilter(
                listOf(
                    GreaterThanOrEqualFilter(createdAt, JAN_2026),
                    LessThanFilter(createdAt, MAR_2026),
                    EqualFilter(QueryField("province"), "zj"),
                ),
            )
            val rows = backend.aggregate(QueryAdmission.Trusted.aggregate(yoy(filter), schema)).toList()

            rows.map { it["yoy"].takeUnless(JsonNode::isNull)?.doubleValue() }.assert().containsExactly(1.2, null, null)
            backend.aggregations.assert().hasSize(2)
            val shifted = backend.aggregations[1].filter as AndFilter
            (shifted.operands[0] as GreaterThanOrEqualFilter).value.integralLong().assert().isEqualTo(JAN_2025)
            (shifted.operands[1] as LessThanFilter).value.integralLong().assert().isEqualTo(MAR_2025)
            shifted.operands[2].assert().isEqualTo(backend.aggregations[0].filter.let { it as AndFilter }.operands[2])
            backend.windows.assert().containsExactly(GroupWindow.All, GroupWindow.All)
        }
    }

    @Test
    fun `without a range on the date field the earlier buckets come from the same groups`() {
        runTest {
            val backend = RecordingBackend {
                flowOf(row("zj", DEC_2025, 10), row("zj", JAN_2026, 30), row("zj", MAR_2026, 60))
            }
            val query = AggregationQuery(
                groupBy = listOf(province, month),
                metrics = listOf(gmv, AggregationMetric.Derived("mom", DerivedExpression.Previous("gmv", "month"))),
            )
            val rows = backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList()
            rows.map {
                it["mom"].takeUnless(
                    JsonNode::isNull
                )?.doubleValue()
            }.assert().containsExactly(null, 10.0, null)
            backend.aggregations.assert().hasSize(1)
        }
    }

    /** Orders by month, `n` those of [counted], with [others] beside it and the month before of `n`. */
    private fun counted(counted: FilterExpression, filter: FilterExpression, vararg others: AggregationMetric) =
        AggregationQuery(
            filter = filter,
            groupBy = listOf(month),
            metrics = listOf(AggregationMetric.Count("n", counted), *others) +
                AggregationMetric.Derived("mom", DerivedExpression.Previous("n", "month")),
        )

    private fun reads(query: AggregationQuery): List<AggregationQuery> {
        val backend = RecordingBackend { emptyFlow() }
        runTest { backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList() }
        return backend.aggregations
    }

    @Test
    fun `the range in the filter of a metric previous reads moves back with the query's`() {
        val since = GreaterThanOrEqualFilter(createdAt, FEB_2026)
        val paid = AndFilter(listOf(since, EqualFilter(QueryField("province"), "zj")))
        val unread = AggregationMetric.Count("late", since)
        val (current, earlier) = reads(counted(paid, since, unread))
        current.metrics[0].filter.assert().isEqualTo(paid)
        (earlier.filter as GreaterThanOrEqualFilter).value.integralLong().assert().isEqualTo(JAN_2026)
        val moved = (earlier.metrics[0].filter as AndFilter).operands
        (moved[0] as GreaterThanOrEqualFilter).value.integralLong().assert().isEqualTo(JAN_2026)
        moved[1].assert().isEqualTo(paid.operands[1])
        // A metric no window reads is none of the earlier period's concern.
        earlier.metrics[1].assert().isEqualTo(current.metrics[1])
        // Without a range of the query's own, the metric's alone asks for another read.
        val own = reads(counted(since, MatchAllFilter))
        own.map { it.filter }.assert().hasSize(2).allMatch { it == own[0].filter }
        (own[1].metrics[0].filter as GreaterThanOrEqualFilter).value.integralLong().assert().isEqualTo(JAN_2026)
        reads(counted(EqualFilter(QueryField("province"), "zj"), MatchAllFilter)).assert().hasSize(1)
        // Each step moves it by its own distance.
        val twice = counted(since, MatchAllFilter).let {
            val year = DerivedExpression.Previous("n", "month", period = AggregationDateUnit.YEAR)
            it.copy(metrics = it.metrics + AggregationMetric.Derived("yoy", year))
        }
        reads(twice).map { (it.metrics[0].filter as GreaterThanOrEqualFilter).value.integralLong() }.assert()
            .containsExactly(FEB_2026, JAN_2026, FEB_2025)
        // And only the metric it reads: the other step's stays as it is.
        val apart = twice.copy(
            metrics = listOf(
                AggregationMetric.Count("n", since),
                AggregationMetric.Count("m", since),
                AggregationMetric.Derived("mom", DerivedExpression.Previous("n", "month")),
                AggregationMetric.Derived(
                    "yoy",
                    DerivedExpression.Previous("m", "month", period = AggregationDateUnit.YEAR)
                ),
            ),
        )
        reads(apart).map { read ->
            read.metrics.take(2).map { (it.filter as GreaterThanOrEqualFilter).value.integralLong() }
        }.assert().containsExactly(
            listOf(FEB_2026, FEB_2026),
            listOf(JAN_2026, FEB_2026),
            listOf(FEB_2026, FEB_2025),
        )
    }

    @Test
    fun `every metric that has a filter keeps its moved range, beside a group of the root too`() {
        val since = GreaterThanOrEqualFilter(createdAt, FEB_2026)
        val amount = QueryField("amount")
        val value = AggregationExpression.Field(amount)
        val filtered = listOf(
            AggregationMetric.Count("n", since),
            AggregationMetric.Any(amount, "n", since),
            AggregationMetric.Numeric(AggregationFunction.SUM, value, "n", since),
            AggregationMetric.Percentile(value, 50.0, "n", since),
            AggregationMetric.DistinctCount(value, "n", since),
            AggregationMetric.First(amount, "n", createdAt, since),
            AggregationMetric.Last(amount, "n", createdAt, since),
        )
        filtered.forEach { metric ->
            val moved = metric.withFilter(MatchAllFilter)
            moved::class.assert().isEqualTo(metric::class)
            moved.filter.assert().isEqualTo(MatchAllFilter)
            moved.withFilter(since).assert().isEqualTo(metric)
        }
        val derived = AggregationMetric.Derived("mom", DerivedExpression.Previous("n", "month"))
        derived.withFilter(since).assert().isSameAs(derived)
        // A group that says it is of the root, where there is no element, names the metric's field.
        val rooted = counted(since, MatchAllFilter).let {
            it.copy(groupBy = listOf(month.copy(scope = AggregationGroupScope.ROOT)))
        }
        val earlier = reads(rooted).last().metrics.first().filter as GreaterThanOrEqualFilter
        earlier.value.integralLong().assert().isEqualTo(JAN_2026)
    }

    @Test
    fun `a metric previous reads whose own range cannot move is rejected, another metric's is not`() {
        val either = OrFilter(listOf(GreaterThanFilter(createdAt, JAN_2026), ExistsFilter(QueryField("amount"))))
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.aggregate(counted(either, MatchAllFilter), schema)
        }.violation.assert().isEqualTo(QueryViolation.PreviousUnshiftable(createdAt))
        reads(counted(MatchAllFilter, MatchAllFilter, AggregationMetric.Count("either", either))).assert().hasSize(1)
    }

    @Test
    fun `a range the filter conditions outside its top-level AND is rejected at admission`() {
        val filter = OrFilter(listOf(GreaterThanFilter(createdAt, JAN_2026), EqualFilter(paid, 1)))
        assertThrows<QuerySchemaValidationException> { QueryAdmission.Trusted.aggregate(yoy(filter), schema) }
            .violation.assert().isEqualTo(QueryViolation.PreviousUnshiftable(createdAt))
        val step = PreviousStep(month, 1, null)
        step.shift(ContainsFilter(createdAt, "2026"), null).assert().isNull()
        step.shift(GreaterThanFilter(createdAt, 1.5), null).assert().isNull()
        QueryViolation.PreviousUnshiftable(createdAt).message.assert().contains("[createdAt]")
        // A bound that moved back leaves what its encoding holds cannot be moved either: refused, not a failure.
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.aggregate(yoy(GreaterThanOrEqualFilter(createdAt, Long.MIN_VALUE)), schema)
        }.violation.assert().isEqualTo(QueryViolation.PreviousUnshiftable(createdAt))
        step.shift(GreaterThanFilter(createdAt, Long.MIN_VALUE), Temporal.Epoch(TimeUnit.NANOSECONDS)).assert().isNull()
        step.shift(
            GreaterThanFilter(createdAt, Instant.MIN.epochSecond),
            Temporal.Epoch(TimeUnit.SECONDS)
        ).assert().isNull()
    }

    private val paid = QueryField("amount")

    @Test
    fun `every comparison on the date field moves back and presence stays`() {
        val step = PreviousStep(month, 1, AggregationDateUnit.YEAR)
        val millis = Temporal.Epoch(TimeUnit.MILLISECONDS)
        listOf(
            EqualFilter(createdAt, JAN_2026) to EqualFilter(createdAt, JAN_2025),
            NotEqualFilter(createdAt, JAN_2026) to NotEqualFilter(createdAt, JAN_2025),
            GreaterThanFilter(createdAt, JAN_2026) to GreaterThanFilter(createdAt, JAN_2025),
            GreaterThanOrEqualFilter(createdAt, JAN_2026) to GreaterThanOrEqualFilter(createdAt, JAN_2025),
            LessThanFilter(createdAt, JAN_2026) to LessThanFilter(createdAt, JAN_2025),
            LessThanOrEqualFilter(createdAt, JAN_2026) to LessThanOrEqualFilter(createdAt, JAN_2025),
            InFilter(createdAt, listOf(JAN_2026)) to InFilter(createdAt, listOf(JAN_2025)),
            NotInFilter(createdAt, listOf(JAN_2026)) to NotInFilter(createdAt, listOf(JAN_2025)),
            BetweenFilter(createdAt, JAN_2026, MAR_2026) to BetweenFilter(createdAt, JAN_2025, MAR_2025),
            // A date's `in`, `ne` and `not-in`, as admission lowers them to its milliseconds' ranges (#10166).
            OrFilter(listOf(EqualFilter(createdAt, JAN_2026), EqualFilter(createdAt, MAR_2026))) to
                OrFilter(listOf(EqualFilter(createdAt, JAN_2025), EqualFilter(createdAt, MAR_2025))),
            NorFilter(listOf(BetweenFilter(createdAt, JAN_2026, MAR_2026))) to
                NorFilter(listOf(BetweenFilter(createdAt, JAN_2025, MAR_2025))),
            AndFilter(listOf(ExistsFilter(paid), OrFilter(listOf(EqualFilter(createdAt, JAN_2026))))) to
                AndFilter(listOf(ExistsFilter(paid), OrFilter(listOf(EqualFilter(createdAt, JAN_2025))))),
        ).forEach { (before, expected) -> step.shift(before, millis).assert().isEqualTo(expected) }
        listOf(ExistsFilter(createdAt), NotExistsFilter(createdAt), IsNullFilter(createdAt), IsNotNullFilter(createdAt))
            .forEach { step.shift(it, millis).assert().isEqualTo(it) }
        step.shift(InFilter(createdAt, listOf("soon")), millis).assert().isNull()
        step.shift(BetweenFilter(createdAt, "x", 1), millis).assert().isNull()
        step.shift(BetweenFilter(createdAt, 1, "x"), millis).assert().isNull()
        step.shift(EqualFilter(createdAt, true), millis).assert().isNull()
        // An integral JSON node is an instant too.
        (step.shift(EqualFilter(createdAt, WowJson.mapper.readTree("$JAN_2026")), millis) as EqualFilter)
            .value.integralLong().assert().isEqualTo(JAN_2025)
    }

    @Test
    fun `the date field may not hide in a nested filter`() {
        val step = PreviousStep(month, 1, null)
        listOf(
            ElementMatchFilter(QueryField("createdAt"), ExistsFilter(QueryField("x"))),
            ExpressionFilter(AggregationExpression.Field(createdAt), ComparisonOperator.GT, 1.0),
            SearchFilter("2026", setOf(createdAt)),
            // An OR that holds another field beside it.
            AndFilter(
                listOf(ExistsFilter(paid), OrFilter(listOf(EqualFilter(createdAt, JAN_2026), ExistsFilter(paid))))
            ),
            NorFilter(listOf(EqualFilter(createdAt, JAN_2026), ExistsFilter(paid))),
        ).forEach { step.shift(it, null).assert().isNull() }
        // Its presence holds in every period alike, wherever it is asked.
        listOf(ExistsFilter(QueryField("amount")), OrFilter(listOf(ExistsFilter(createdAt), IsNullFilter(createdAt))))
            .forEach { step.shift(it, null).assert().isEqualTo(it) }
    }

    @Test
    fun `instants move back in the encoding they came in`() {
        val step = PreviousStep(month, 1, AggregationDateUnit.YEAR)
        fun text(value: String) = (step.shift(EqualFilter(createdAt, value), Temporal.Date) as? EqualFilter)?.value
        text("2026-01-01T00:00:00Z").assert().isEqualTo("2025-01-01T00:00:00Z")
        text("2026-01-01T08:00:00+08:00").assert().isEqualTo("2025-01-01T08:00:00+08:00")
        text("2026-01-01T08:00:00-05:00").assert().isEqualTo("2025-01-01T08:00:00-05:00")
        text("2026-01-01T08:00:00").assert().isEqualTo("2025-01-01T08:00:00")
        text("2024-02-29").assert().isEqualTo("2023-02-28")
        text("yesterday").assert().isNull()
        // The forms admission reads beside those: a metric's operands come as they were sent.
        text("2026-01-01T00:00Z").assert().isEqualTo("2025-01-01T00:00:00Z")
        text("2026-01-01t08:00:00+08:00").assert().isEqualTo("2025-01-01T00:00:00Z")
        (step.shift(EqualFilter(createdAt, Instant.parse("2026-01-01T00:00:00Z")), Temporal.Date) as EqualFilter)
            .value.assert().isEqualTo("2025-01-01T00:00:00Z")
        val seconds = step.shift(EqualFilter(createdAt, JAN_2026 / 1000), Temporal.Epoch(TimeUnit.SECONDS))
        (seconds as EqualFilter).value.integralLong().assert().isEqualTo(JAN_2025 / 1000)
    }

    @Test
    fun `a bucket step moves the key by buckets and a period step by the calendar`() {
        PreviousStep(month, 1, null).previousKey(JAN_2026).assert().isEqualTo(DEC_2025)
        PreviousStep(month, 2, AggregationDateUnit.QUARTER).previousKey(MAR_2026).assert().isEqualTo(
            PreviousStep(month, 6, null).previousKey(MAR_2026),
        )
        val day = AggregationGroup.DateHistogram(createdAt, "day", AggregationDateUnit.DAY)
        // 2026-03-31 one month back is 2026-02-28.
        PreviousStep(day, 1, AggregationDateUnit.MONTH).previousKey(MAR_31_2026).assert().isEqualTo(FEB_28_2026)
        AggregationDateUnit.entries.forEach { unit ->
            val along = AggregationGroup.DateHistogram(createdAt, "bucket", unit)
            PreviousStep(along, 1, unit).field.assert().isEqualTo(createdAt)
            (PreviousStep(along, 1, unit).previousKey(JAN_2026) < JAN_2026).assert().isTrue()
        }
    }

    @Test
    fun `trusted scope, selection and policy date conditions stay unshifted across PREVIOUS windows`() = runTest {
        val rowsByPeriod = listOf(
            row("zj", JAN_2025, 100),
            row("zj", FEB_2025, 200),
            row("zj", JAN_2026, 120),
            row("zj", FEB_2026, 300),
        )
        fun matching(filter: FilterExpression): List<ObjectNode> = rowsByPeriod.filter { row ->
            val month = row["month"].longValue()
            val operands = if (filter is AndFilter) filter.operands else listOf(filter)
            operands.all { operand ->
                when (operand) {
                    is GreaterThanOrEqualFilter -> month >= checkNotNull(operand.value.integralLong())
                    is LessThanFilter -> month < checkNotNull(operand.value.integralLong())
                    is EqualFilter -> row["province"].stringValue() == operand.value
                    MatchAllFilter -> true
                    MatchNoneFilter -> false
                    else -> true
                }
            }
        }.map { it.deepCopy() }

        val backend = RecordingBackend { query -> matching(query.filter).asFlow() }
        val cutoff = GreaterThanOrEqualFilter(createdAt, FEB_2025)
        val gateway = DefaultQueryGateway(
            aggregateType = backend.aggregateType,
            backend = backend,
            schemaProvider = FixedQueryModelSchemaProvider(schema),
        )
        val caller = QueryCaller.IN_PROCESS.withScope(QueryScope.of(authenticated = cutoff))
        val clientRange = AndFilter(
            listOf(
                GreaterThanOrEqualFilter(createdAt, JAN_2026),
                LessThanFilter(createdAt, MAR_2026),
            ),
        )

        val rows = gateway.aggregate(yoy(clientRange), caller).toList()

        // Jan 2025 is before the trusted FEB_2025 cutoff so it must not leak into Jan 2026's YoY; Feb 2025 is allowed.
        rows.map { it["month"].longValue() to it["yoy"].takeUnless(JsonNode::isNull)?.doubleValue() }.assert()
            .containsExactly(JAN_2026 to null, FEB_2026 to 1.5)
        backend.aggregations.assert().hasSize(2)
        val earlierOperands = (backend.aggregations[1].filter as AndFilter).operands
        earlierOperands.filterIsInstance<GreaterThanOrEqualFilter>()
            .map { it.value.integralLong() }.assert().containsExactly(JAN_2025, FEB_2025)
        earlierOperands.filterIsInstance<LessThanFilter>()
            .map { it.value.integralLong() }.assert().containsExactly(MAR_2025)
    }

    @Test
    fun `in-memory gateway enforces trusted date and tenant scopes on PREVIOUS windows end to end`() = runTest {
        val storage = InMemoryQueryStorage()
        fun save(id: String, tenant: String, createdAtMillis: Long, total: Int) {
            storage.save(
                SnapshotRecord(
                    ref = ManifestFixtures.ORDER.ref(tenant, id),
                    version = 1,
                    schemaFingerprint = "test",
                    state = """{"createdAt":${createdAtMillis / 1000},"total":$total}""",
                    firstEventTime = createdAtMillis,
                    lastEventTime = createdAtMillis,
                ),
            )
        }
        save("o-jan-25", "t1", JAN_2025, 100)
        save("o-feb-25", "t1", FEB_2025, 200)
        save("o-feb-25-other", "t2", FEB_2025, 999)
        save("o-jan-26", "t1", JAN_2026, 120)
        save("o-feb-26", "t1", FEB_2026, 300)

        val orderSchema = ManifestFixtures.orderSchema()
        val gateway = DefaultQueryGateway(
            aggregateType = ManifestFixtures.ORDER,
            backend = storage.binding(ManifestFixtures.ORDER).backend,
            schemaProvider = FixedQueryModelSchemaProvider(orderSchema),
        )
        val orderCreatedAt = QueryField("state.createdAt")
        val orderMonth = AggregationGroup.DateHistogram(orderCreatedAt, "month", AggregationDateUnit.MONTH)
        val total = AggregationMetric.Numeric(
            AggregationFunction.SUM,
            AggregationExpression.Field(QueryField("state.total")),
            "total",
        )
        val query = AggregationQuery(
            filter = AndFilter(
                listOf(
                    GreaterThanOrEqualFilter(orderCreatedAt, JAN_2026 / 1000),
                    LessThanFilter(orderCreatedAt, MAR_2026 / 1000),
                ),
            ),
            groupBy = listOf(orderMonth),
            metrics = listOf(
                total,
                AggregationMetric.Derived(
                    "prevTotal",
                    DerivedExpression.Previous("total", "month", period = AggregationDateUnit.YEAR),
                ),
            ),
        )
        val caller = QueryCaller.IN_PROCESS.withScope(
            QueryScope.of(
                authenticated = AndFilter(
                    listOf(
                        TenantIdFilter("t1"),
                        GreaterThanOrEqualFilter(orderCreatedAt, FEB_2025 / 1000),
                    ),
                ),
            ),
        )
        val rows = gateway.aggregate(query, caller).toList()
        rows.map { it["month"].longValue() to it["prevTotal"].takeUnless(JsonNode::isNull)?.doubleValue() }.assert()
            .containsExactly(JAN_2026 to null, FEB_2026 to 200.0)
    }

    @Test
    fun `trusted date restriction without a client range does not issue a shifted earlier query`() = runTest {
        val cutoff = GreaterThanOrEqualFilter(createdAt, FEB_2025)
        listOf(
            "caller scope" to (QueryCaller.IN_PROCESS.withScope(QueryScope.of(authenticated = cutoff)) to emptyList<QueryPolicy>()),
            "route selection" to (QueryCaller.IN_PROCESS.withSelection(cutoff) to emptyList<QueryPolicy>()),
            "policy" to (QueryCaller.IN_PROCESS to listOf(QueryPolicy { _, _ -> cutoff })),
        ).forEach { (source, setup) ->
            val (caller, policies) = setup
            val backend = RecordingBackend { flowOf(row("zj", FEB_2025, 200), row("zj", FEB_2026, 300)) }
            val gateway = DefaultQueryGateway(
                aggregateType = backend.aggregateType,
                backend = backend,
                schemaProvider = FixedQueryModelSchemaProvider(schema),
                policies = policies,
            )
            val rows = gateway.aggregate(yoy(MatchAllFilter), caller).toList()
            backend.aggregations.assert().describedAs(source).hasSize(1)
            rows.last()["yoy"].doubleValue().assert().describedAs(source).isEqualTo(1.5)
        }
    }

    @Test
    fun `trusted OR on the histogram field is admitted and kept unshifted while client range shifts`() = runTest {
        val backend = RecordingBackend { flowOf(row("zj", JAN_2026, 120)) }
        val trustedOr = OrFilter(
            listOf(GreaterThanOrEqualFilter(createdAt, FEB_2025), EqualFilter(QueryField("province"), "public")),
        )
        val gateway = DefaultQueryGateway(
            aggregateType = backend.aggregateType,
            backend = backend,
            schemaProvider = FixedQueryModelSchemaProvider(schema),
        )
        val caller = QueryCaller.IN_PROCESS.withScope(QueryScope.of(authenticated = trustedOr))
        gateway.aggregate(yoy(GreaterThanOrEqualFilter(createdAt, JAN_2026)), caller).toList()

        backend.aggregations.assert().hasSize(2)
        val earlier = (backend.aggregations[1].filter as AndFilter).operands
        (earlier[0] as GreaterThanOrEqualFilter).value.integralLong().assert().isEqualTo(JAN_2025)
        val preserved = earlier[1] as OrFilter
        (preserved.operands[0] as GreaterThanOrEqualFilter).value.integralLong().assert().isEqualTo(FEB_2025)
        (preserved.operands[1] as EqualFilter).value.assert().isEqualTo("public")
    }

    @Test
    fun `trusted match-none policy skips the earlier query even when client range shifts`() = runTest {
        val backend = RecordingBackend { emptyFlow() }
        val gateway = DefaultQueryGateway(
            aggregateType = backend.aggregateType,
            backend = backend,
            schemaProvider = FixedQueryModelSchemaProvider(schema),
            policies = listOf(QueryPolicy { _, _ -> MatchNoneFilter }),
        )
        val rows = gateway.aggregate(
            yoy(GreaterThanOrEqualFilter(createdAt, JAN_2026)),
            QueryCaller.IN_PROCESS,
        ).toList()
        rows.assert().isEmpty()
        backend.aggregations.assert().hasSize(1)
        backend.aggregations.single().filter.assert().isEqualTo(MatchNoneFilter)
    }

    @Test
    fun `unshiftable client range is still rejected when a trusted scope is present`() = runTest {
        val backend = RecordingBackend { emptyFlow() }
        val gateway = DefaultQueryGateway(
            aggregateType = backend.aggregateType,
            backend = backend,
            schemaProvider = FixedQueryModelSchemaProvider(schema),
        )
        val caller = QueryCaller.IN_PROCESS.withScope(
            QueryScope.of(authenticated = GreaterThanOrEqualFilter(createdAt, FEB_2025)),
        )
        val unshiftable = OrFilter(listOf(GreaterThanFilter(createdAt, JAN_2026), EqualFilter(paid, 1)))
        assertThrows<QuerySchemaValidationException> {
            gateway.aggregate(yoy(unshiftable), caller).toList()
        }.violation.assert().isEqualTo(QueryViolation.PreviousUnshiftable(createdAt))
    }

    private fun row(province: String, month: Long, gmv: Long): ObjectNode =
        WowJson.mapper.readTree("""{"province":"$province","month":$month,"gmv":$gmv}""") as ObjectNode

    private class RecordingBackend(private val groups: (AggregationQuery) -> Flow<ObjectNode>) : QueryBackend {
        override val aggregateType: AggregateType = AggregateType("context", "aggregate")
        override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
        val windows = mutableListOf<GroupWindow>()
        val aggregations = mutableListOf<AggregationQuery>()

        override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = emptyFlow()

        override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
            BackendPage(emptyList())

        override suspend fun count(query: AdmittedQuery<CountQuery>): Long = 0

        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
            fun verifyResolutions(filter: FilterExpression) {
                when (filter) {
                    is AndFilter -> filter.operands.forEach(::verifyResolutions)
                    is OrFilter -> filter.operands.forEach(::verifyResolutions)
                    is FieldPredicate -> query.field(filter.field)
                    else -> Unit
                }
            }
            verifyResolutions(query.query.filter)
            aggregations += query.query
            windows += window
            emitAll(groups(query.query))
        }
    }

    private companion object {
        const val JAN_2025 = 1735689600000L
        const val MAR_2025 = 1740787200000L
        const val DEC_2025 = 1764547200000L
        const val JAN_2026 = 1767225600000L
        const val FEB_2025 = 1738368000000L
        const val FEB_2026 = 1769904000000L
        const val MAR_2026 = 1772323200000L
        const val MAR_31_2026 = MAR_2026 + 30 * 86_400_000L
        const val FEB_28_2026 = FEB_2026 + 27 * 86_400_000L
    }
}
