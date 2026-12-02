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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.QueryField
import org.junit.jupiter.api.Test

class AccessFiltersDeclaredNullsTest {
    @Test
    fun `declaredOf names only direct declared access attributes`() {
        AccessFilters.declaredOf(QueryField("access.region")).assert().isEqualTo("region")
        AccessFilters.declaredOf(QueryField("access.dept")).assert().isEqualTo("dept")
        listOf(
            "access.owner",
            "access.space",
            "access",
            "access.nested.key",
            "state.region",
            "region",
        ).forEach { path ->
            AccessFilters.declaredOf(QueryField(path)).assert().describedAs(path).isNull()
        }
    }

    @Test
    fun `declaredNulls pairs EXISTS and IS_NULL of each declared attribute and keeps other operands`() {
        val region = QueryField("access.region")
        val dept = QueryField("access.dept")
        val owner = QueryField("access.owner")
        val stateName = QueryField("state.name")
        val extra = EqualFilter(stateName, "x")

        // Pair alone and duplicated pair.
        val (aloneNulls, aloneRest) = AccessFilters.declaredNulls(
            listOf(ExistsFilter(region), IsNullFilter(region), ExistsFilter(region)),
        )
        aloneNulls.assert().containsExactly(region)
        aloneRest.assert().isEmpty()

        // Pair alongside another declared attribute's unpaired filter, a built-in pair, a state pair, and another filter.
        val operands = listOf(
            extra,
            ExistsFilter(region),
            IsNullFilter(region),
            ExistsFilter(dept),
            ExistsFilter(owner),
            IsNullFilter(owner),
            ExistsFilter(stateName),
            IsNullFilter(stateName),
        )
        val (nulls, rest) = AccessFilters.declaredNulls(operands)
        nulls.assert().containsExactly(region)
        rest.assert().containsExactly(
            extra,
            ExistsFilter(dept),
            ExistsFilter(owner),
            IsNullFilter(owner),
            ExistsFilter(stateName),
            IsNullFilter(stateName),
        )

        // No pairs leaves operands untouched.
        val unmatched = listOf(ExistsFilter(region), IsNullFilter(dept), extra)
        val (none, kept) = AccessFilters.declaredNulls(unmatched)
        none.assert().isEmpty()
        kept.assert().containsExactlyElementsOf(unmatched)

        // Relative paths inside an element scope resolve to their absolute logical path and are not paired.
        val scopedOperands = listOf(ExistsFilter(region), IsNullFilter(region))
        val (scopedNulls, scopedRest) = AccessFilters.declaredNulls(scopedOperands) {
            QueryField("state.items.${it.path}")
        }
        scopedNulls.assert().isEmpty()
        scopedRest.assert().containsExactlyElementsOf(scopedOperands)
    }
}
