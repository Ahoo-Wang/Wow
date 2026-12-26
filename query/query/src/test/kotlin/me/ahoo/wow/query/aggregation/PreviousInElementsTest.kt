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

package me.ahoo.wow.query.aggregation

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.arrayFixture
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.TimeUnit

/**
 * A `PREVIOUS` window along a date group of an expanded element (#9812): the earlier period is read by moving the
 * root filter's range back, so a condition on the group's own field that no shift reaches is refused, one on another
 * field is not, and a root field of the same relative name is another field.
 */
class PreviousInElementsTest {
    private val instant = scalarFixture(QueryValueType.INTEGER, Temporal.Epoch(TimeUnit.MILLISECONDS))
    private val schema = boundSchemaFixture(
        objectFixture(
            "aggregateId" to scalarFixture(),
            "deleted" to scalarFixture(QueryValueType.BOOLEAN),
            "paidAt" to instant,
            "payments" to arrayFixture(
                objectFixture(
                    "paidAt" to instant,
                    "method" to scalarFixture(),
                    "refunds" to arrayFixture(objectFixture("at" to instant, "reason" to scalarFixture())),
                ),
            ),
        ),
    )
    private val payments = QueryField("payments")
    private val refunds = QueryField("refunds")
    private val paidAt = QueryField("paidAt")
    private val at = QueryField("at")
    private val card = EqualFilter(QueryField("method"), "card")
    private val inMarch = GreaterThanOrEqualFilter(paidAt, MARCH)

    private fun monthly(
        filter: FilterExpression,
        elements: List<AggregationElement>,
        field: QueryField<*> = paidAt,
        scope: AggregationGroupScope = AggregationGroupScope.ELEMENT,
    ) = AggregationQuery(
        filter = filter,
        elements = elements,
        groupBy = listOf(AggregationGroup.DateHistogram(field, "month", AggregationDateUnit.MONTH, scope = scope)),
        metrics = listOf(
            AggregationMetric.Count("n"),
            AggregationMetric.Derived("previous", DerivedExpression.Previous("n", "month")),
        ),
    )

    private fun assertUnshiftable(query: AggregationQuery, field: String) {
        assertThrownBy<QuerySchemaValidationException> { QueryAdmission.Trusted.aggregate(query, schema) }
            .satisfies({
                (it as QuerySchemaValidationException).violation.assert()
                    .isEqualTo(QueryViolation.PreviousUnshiftable(QueryField(field)))
            })
    }

    /** The root filter of each read [query] takes: the period's, and the earlier one's when it is another. */
    private fun reads(query: AggregationQuery): List<FilterExpression> {
        val backend = RecordingBackend()
        runTest { backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList() }
        return backend.filters
    }

    @Test
    fun `a range on the date group inside its element should be refused`() {
        listOf(
            inMarch,
            AndFilter(listOf(card, inMarch)),
            OrFilter(listOf(card, inMarch)),
            NorFilter(listOf(inMarch)),
            ExpressionFilter(AggregationExpression.Field(paidAt), ComparisonOperator.GTE, MARCH.toDouble()),
        ).forEach { filter ->
            assertUnshiftable(monthly(MatchAllFilter, listOf(AggregationElement(payments, filter))), "payments.paidAt")
        }
    }

    @Test
    fun `a range on the date group inside an element match should be refused, at the root or on the way to it`() {
        val expanded = listOf(AggregationElement(payments))
        assertUnshiftable(monthly(ElementMatchFilter(payments, inMarch), expanded), "payments.paidAt")
        assertUnshiftable(
            monthly(OrFilter(listOf(ElementMatchFilter(payments, inMarch), ExistsFilter(paidAt))), expanded),
            "payments.paidAt",
        )
        val refunded = ElementMatchFilter(refunds, GreaterThanOrEqualFilter(at, MARCH))
        val nested = AggregationElement(refunds)
        assertUnshiftable(
            monthly(MatchAllFilter, listOf(AggregationElement(payments, refunded), nested), at),
            "payments.refunds.at",
        )
        assertUnshiftable(
            monthly(ElementMatchFilter(payments, refunded), listOf(AggregationElement(payments), nested), at),
            "payments.refunds.at",
        )
    }

    @Test
    fun `a condition on another field of the element, or on the presence of the date, should read the same groups`() {
        val presence = AndFilter(listOf(card, OrFilter(listOf(IsNotNullFilter(paidAt), ExistsFilter(paidAt)))))
        val matched = ElementMatchFilter(payments, AndFilter(listOf(card, IsNotNullFilter(paidAt))))
        reads(monthly(MatchAllFilter, listOf(AggregationElement(payments, presence)))).assert().hasSize(1)
        reads(monthly(matched, listOf(AggregationElement(payments, card)))).assert().hasSize(1)
        // The outer element's own date is not the inner group's.
        reads(
            monthly(MatchAllFilter, listOf(AggregationElement(payments, inMarch), AggregationElement(refunds)), at),
        ).assert().hasSize(1)
    }

    @Test
    fun `a root field of the same relative name should keep its range`() {
        reads(monthly(inMarch, listOf(AggregationElement(payments)))).assert().containsExactly(inMarch)
    }

    @Test
    fun `a root group beside elements should move the root's range, whatever an element says of its own date`() {
        reads(monthly(inMarch, listOf(AggregationElement(payments, inMarch)), scope = AggregationGroupScope.ROOT))
            .map { (it as GreaterThanOrEqualFilter).value.toString().toLong() }
            .assert().containsExactly(MARCH, FEBRUARY)
    }

    @Test
    fun `a metric's own range moves as the group names the date, in the element and not at the root`() {
        fun counted(scope: AggregationGroupScope) = RecordingBackend().also { backend ->
            val query = monthly(MatchAllFilter, listOf(AggregationElement(payments)), scope = scope)
            val ranged = query.copy(metrics = listOf(AggregationMetric.Count("n", inMarch), query.metrics[1]))
            runTest { backend.aggregate(QueryAdmission.Trusted.aggregate(ranged, schema)).toList() }
        }.metricFilters.map { (it as GreaterThanOrEqualFilter).value.toString().toLong() }
        counted(AggregationGroupScope.ELEMENT).assert().containsExactly(MARCH, FEBRUARY)
        // The root's date is another field than the payment's of that name, which the metric conditions.
        counted(AggregationGroupScope.ROOT).assert().containsExactly(MARCH)
    }

    private class RecordingBackend : QueryBackend {
        override val ref: QueryModelRef = QueryModelRef.Snapshot(AggregateType("context", "aggregate"))
        override val cursorPositions: CursorPositionCodec = CursorPositionCodec.JSON
        val filters = mutableListOf<FilterExpression>()
        val metricFilters = mutableListOf<FilterExpression>()

        override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = emptyFlow()

        override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
            BackendPage(emptyList())

        override suspend fun count(query: AdmittedQuery<CountQuery>): Long = 0

        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> {
            filters += query.query.filter
            metricFilters += query.query.metrics.first().filter
            return flowOf()
        }
    }

    private companion object {
        const val FEBRUARY = 1769904000000L
        const val MARCH = 1772323200000L
    }
}
