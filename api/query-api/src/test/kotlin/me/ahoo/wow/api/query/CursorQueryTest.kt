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
import org.junit.jupiter.api.assertThrows

class CursorQueryTest {
    @Test
    fun `should use cursor defaults`() {
        val query = CursorQuery(MatchAllFilter)

        query.projection.assert().isEqualTo(Projection.ALL)
        query.sort.assert().isEmpty()
        query.size.assert().isNull() // The server picks the page size.
        query.cursor.assert().isNull()
    }

    @Test
    fun `should reject size without lookahead capacity and excessive sort`() {
        assertThrows<IllegalArgumentException> { CursorQuery(MatchAllFilter, size = 0) }
        assertThrows<IllegalArgumentException> { CursorQuery(MatchAllFilter, size = Int.MAX_VALUE) }
        assertThrows<IllegalArgumentException> {
            CursorQuery(
                MatchAllFilter,
                sort = List(Sort.MAX_FIELDS + 1) { Sort(QueryField("field$it"), Sort.Direction.ASC) },
            )
        }
    }

    @Test
    fun `should preserve cursor and projection while rewriting filter`() {
        val query = CursorQuery(
            MatchAllFilter,
            projection = Projection(include = listOf(QueryField("state.name"))),
            size = 20,
            cursor = "next",
        ).withFilter(IdFilter("id"))

        query.filter.assert().isEqualTo(IdFilter("id"))
        query.projection.include.assert().containsExactly(QueryField("state.name"))
        query.size.assert().isEqualTo(20)
        query.cursor.assert().isEqualTo("next")
    }
}
