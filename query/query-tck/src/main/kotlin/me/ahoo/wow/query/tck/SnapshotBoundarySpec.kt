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
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal

/**
 * The boundaries of [QueryBoundaries] a snapshot query backend answers as every other. A backend's test extends it
 * beside its [QueryBackendSpec], with the same [store] and [binding]; a boundary it is known to diverge on goes into its
 * [semanticDivergences] by its id, and fails there once the backend meets it.
 */
@WowSpi
abstract class SnapshotBoundarySpec : SnapshotQueryFixtures() {
    /** Whether the storage keeps [amount] of a decimal state field as it is; a boundary over one it does not is skipped. */
    protected open fun stores(amount: BigDecimal): Boolean = true

    @TestFactory
    fun `a snapshot backend answers each query boundary as every other`(): List<DynamicTest> {
        val boundaries = QueryBoundaries.of(QueryModel.SNAPSHOT)
        val fixture = blocking { given(boundaries.filter(::isStored).flatMap(::recordsOf)) }
        return boundaries.map { boundary ->
            DynamicTest.dynamicTest(boundary.id) {
                Assumptions.assumeTrue(isStored(boundary)) { "Skipped: the storage does not keep ${boundary.values}." }
                val target = BoundaryTarget(
                    boundary,
                    fixture.schema,
                    QueryField("state.${propertyOf(boundary)}"),
                    group = QueryField("state.status"),
                    aggregate = fixture::aggregate,
                )
                standard(boundary.id, semanticDivergences, BOUNDARY_RULE) {
                    target.check(
                        key = QueryField(SnapshotFields.AGGREGATE_ID),
                        nothing = AggregateIdFilter("none"),
                    ) { filter ->
                        fixture.backend
                            .countBounded(QueryAdmission.Trusted.count(CountQuery(filter), fixture.schema)).count
                    }
                }
            }
        }
    }

    private fun isStored(boundary: QueryBoundary): Boolean =
        boundary.field != BoundaryField.DECIMAL || boundary.numbers.all(::stores)

    private fun recordsOf(boundary: QueryBoundary): List<SnapshotRecord> = boundary.values.mapIndexed { index, value ->
        val held = value?.let { ""","${propertyOf(boundary)}":$it""" }.orEmpty()
        snapshot(boundary.recordId(index), """{"status":"${boundary.id}"$held}""")
    }

    /** The state property of the spec's order that holds [boundary]'s values. */
    private fun propertyOf(boundary: QueryBoundary): String = when (boundary.field) {
        BoundaryField.DECIMAL -> "amount"
        BoundaryField.INTEGER -> "quantity"
        BoundaryField.STRING -> "probeText"
        // The snapshot models of PostgreSQL, MongoDB and the reference grant a date string its presence alone.
        BoundaryField.DATE -> "placedAt"
    }
}
