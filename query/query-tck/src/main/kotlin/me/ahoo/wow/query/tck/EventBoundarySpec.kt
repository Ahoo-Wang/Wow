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

package me.ahoo.wow.query.tck

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.T0
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * The boundaries of [QueryBoundaries] an `events` query backend answers as every other: those of the paths of an event's
 * body, which an event declares or not. A backend's test extends it beside its [EventQueryBackendSpec], with the same
 * [store] and [binding].
 */
@WowSpi
abstract class EventBoundarySpec : EventQueryFixtures() {
    /** The ids of the [QueryBoundaries] this backend is known to diverge on, each failing once the backend meets it. */
    protected open val boundaryDivergences: Set<String> = emptySet()

    @TestFactory
    fun `an events backend answers each query boundary as every other`(): List<DynamicTest> {
        val boundaries = QueryBoundaries.of(QueryModel.EVENTS)
        val fixture = blocking { given(boundaries.single { it.id == QueryBoundaries.NULL_EVENT_BODY }.streams()) }
        fun targetOf(boundary: QueryBoundary, field: QueryField<*>) = BoundaryTarget(
            boundary,
            fixture.schema,
            field,
            group = QueryField(EventStreamFields.AGGREGATE_ID),
            aggregate = fixture::aggregate,
        )
        return boundaries.map { boundary ->
            DynamicTest.dynamicTest(boundary.id) {
                standard(boundary.id, boundaryDivergences, BOUNDARY_RULE) {
                    when (boundary.id) {
                        QueryBoundaries.EMPTY_SUMMARY ->
                            targetOf(boundary, QTY).emptySummary(
                                AggregateIdFilter("none"),
                                elements = listOf(AggregationElement(EVENTS)),
                            )
                        QueryBoundaries.NULL_EVENT_BODY ->
                            targetOf(boundary, SKU).nullParity(UNDECLARED.size, ::events, fixture::count)
                        else -> error("Boundary [$boundary] has no check over events.")
                    }
                }
            }
        }
    }

    /**
     * One stream of one `ItemAdded` for each of this boundary's values, held as its `sku`, then the streams of
     * [UNDECLARED], whose events hold a `sku` no revision this node knows declares, or none.
     */
    private fun QueryBoundary.streams(): List<EventStreamRecord> {
        val declared = values.map { value ->
            val sku = value?.let { ""","sku":$it""" }.orEmpty()
            event("ItemAdded", """{"qty":1$sku}""")
        }
        val undeclared = UNDECLARED.map { (name, body) -> event(name, body) }
        return (declared + undeclared).mapIndexed { index, stored ->
            stream(recordId(index), 1, T0 + index, listOf(stored))
        }
    }

    private companion object {
        /** An event that declares no `sku`, and one the Manifest does not know, whose body is read as holding none. */
        val UNDECLARED = listOf(
            "OrderCreated" to """{"customerId":"c-one","amount":10}""",
            "Renamed" to """{"sku":"A","qty":5}""",
        )
    }
}
