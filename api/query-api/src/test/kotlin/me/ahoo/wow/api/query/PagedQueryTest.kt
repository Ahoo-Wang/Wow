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

package me.ahoo.wow.api.query

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class PagedQueryTest {
    @Test
    fun `should count a bounded total by default`() {
        PagedQuery(MatchAllFilter).total.assert().isEqualTo(TotalMode.BOUNDED)
    }

    @Test
    fun `should preserve total mode and projection while rewriting filter`() {
        val projection = Projection(include = listOf(QueryField("state.name")))
        val query = PagedQuery(MatchAllFilter, projection = projection, total = TotalMode.NONE)
            .withFilter(IdFilter("id"))

        query.filter.assert().isEqualTo(IdFilter("id"))
        query.projection.assert().isEqualTo(projection)
        query.total.assert().isEqualTo(TotalMode.NONE)
    }
}
