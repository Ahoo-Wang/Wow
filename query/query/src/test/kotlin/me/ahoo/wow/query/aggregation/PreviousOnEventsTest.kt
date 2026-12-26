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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/** A metric's own range over a date of the events' bodies, which admission holds to the events that declare it. */
class PreviousOnEventsTest {
    private val type = AggregateType("shop", "cart")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        events = listOf(EventManifest("Paid", schema = Manifest.schemaRef("Paid"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Cart" to mapOf("type" to "object"),
            "Paid" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "paidAt" to mapOf(
                        "type" to "integer",
                        "x-wow-temporal" to mapOf("unit" to "milliseconds"),
                    ),
                    "status" to mapOf("type" to "string"),
                ),
            ),
        ),
    )
    private val schema = runBlocking {
        val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), storage).schema()
    }

    private val paidAt = QueryField("body.paidAt")

    @Test
    fun `each bound of a metric's range over a body date moves back`() {
        val range = AndFilter(
            listOf(
                GreaterThanOrEqualFilter(paidAt, FEB_2026),
                LessThanFilter(paidAt, MAR_2026),
                EqualFilter(QueryField("body.status"), "paid"),
            ),
        )
        val query = AggregationQuery(
            elements = listOf(AggregationElement(QueryField("events"))),
            groupBy = listOf(AggregationGroup.DateHistogram(paidAt, "month", AggregationDateUnit.MONTH)),
            metrics = listOf(
                AggregationMetric.Count("n", range),
                AggregationMetric.Derived("previous", DerivedExpression.Previous("n", "month")),
            ),
        )
        val admitted = QueryAdmission.Trusted.aggregate(query, schema).query
        val moved =
            checkNotNull(
                PreviousStep.of(admitted).single().shiftMetrics(admitted, Temporal.Epoch(TimeUnit.MILLISECONDS))
            )
        moved.getValue("n").bounds().assert().containsExactly(JAN_2026, FEB_2026)
    }

    private fun FilterExpression.bounds(): List<Any?> = when (this) {
        is AndFilter -> operands.flatMap { it.bounds() }
        is GreaterThanOrEqualFilter -> listOf(value).takeIf { field == paidAt }.orEmpty()
        is LessThanFilter -> listOf(value).takeIf { field == paidAt }.orEmpty()
        else -> emptyList()
    }

    private companion object {
        const val JAN_2026 = 1767225600000L
        const val FEB_2026 = 1769904000000L
        const val MAR_2026 = 1772323200000L
    }
}
