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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.schema.QueryModel
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** The shared boundary table is whole, so a spec that runs its rows leaves none out. */
class QueryBoundariesTest {
    private val models = listOf(QueryModel.SNAPSHOT, QueryModel.DATASET, QueryModel.EVENTS)

    @Test
    fun `every boundary has an id of its own, a rule, records and a model that pins it`() {
        QueryBoundaries.CASES.map { it.id }.assert().doesNotHaveDuplicates()
        QueryBoundaries.CASES.forEach { boundary ->
            boundary.toString().assert().isEqualTo(boundary.id)
            boundary.rule.isNotBlank().assert().describedAs(boundary.id).isTrue()
            boundary.values.assert().describedAs(boundary.id).isNotEmpty()
            boundary.models.assert().describedAs(boundary.id).isNotEmpty()
            models.containsAll(boundary.models).assert().describedAs(boundary.id).isTrue()
        }
        models.forEach { model ->
            QueryBoundaries.of(model).assert().describedAs("$model").isNotEmpty()
                .isEqualTo(QueryBoundaries.CASES.filter { model in it.models })
        }
    }

    @Test
    fun `the records of the boundaries never share an id`() {
        QueryBoundaries.CASES.flatMap { boundary -> boundary.values.indices.map(boundary::recordId) }
            .assert().doesNotHaveDuplicates().allMatch { '.' !in it }
    }

    @Test
    fun `a boundary tells its numbers and its records without a value`() {
        fun boundary(id: String) = QueryBoundaries.CASES.single { it.id == id }
        boundary(QueryBoundaries.SUM_BEYOND_DOUBLE).numbers.assert()
            .containsExactly(BigDecimal("1e400"), BigDecimal("10.5"))
        boundary(QueryBoundaries.ALL_NULL_GROUP).let { group ->
            group.numbers.assert().isEmpty()
            group.withoutValue.assert().isEqualTo(2)
        }
        // An empty string is a value.
        boundary(QueryBoundaries.NULL_COUNT).withoutValue.assert().isEqualTo(2)
        boundary(QueryBoundaries.PERCENTILE_RANK).numbers.assert().hasSize(100)
    }
}
