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

class PagedListTest {
    @Test
    fun `should construct an empty paged list with exact zero total`() {
        val empty = PagedList.of<String>(0, emptyList())
        empty.total.assert().isEqualTo(0L)
        empty.list.assert().isEmpty()
        empty.exact.assert().isTrue()
    }

    @Test
    fun `should default exact to whether the total was counted`() {
        PagedList(150, listOf("a")).exact.assert().isTrue()
        PagedList(null, listOf("a")).let {
            it.total.assert().isNull()
            it.exact.assert().isFalse()
        }
    }

    @Test
    fun `should keep a bounded total as a lower bound`() {
        val page = PagedList(10_000, listOf("a"), exact = false)

        page.total.assert().isEqualTo(10_000L)
        page.exact.assert().isFalse()
    }

    @Test
    fun `should count its rows and omit cursor tokens in a text (#7658, #8124)`() {
        val rows = listOf(mapOf("pin" to "1234"), mapOf("pin" to "4321"))
        PagedList(150, rows).toString().assert().isEqualTo("PagedList(total=150, size=2, exact=true)")
        CursorPage(rows, "secret-token").toString().assert().isEqualTo("CursorPage(size=2, hasNext=true)")
        CursorPage(rows, null).toString().assert().isEqualTo("CursorPage(size=2, hasNext=false)")
        val query = CursorQuery(MatchAllFilter, size = 10, cursor = "secret-token")
        query.toString().assert().contains("hasCursor=true").doesNotContain("secret-token")
        CursorQuery(MatchAllFilter, size = 10, cursor = null).toString().assert().contains("hasCursor=false")
        // Equal by their rows and cursor still: the text alone changed.
        PagedList(150, rows).assert().isNotEqualTo(PagedList(150, rows.reversed()))
        CursorPage(rows, "next").assert().isNotEqualTo(CursorPage(rows.reversed(), "next"))
        CursorPage(rows, "a").assert().isNotEqualTo(CursorPage(rows, "b"))
    }

    @Test
    fun `should reject a negative total and an exact uncounted total`() {
        assertThrows<IllegalArgumentException> { PagedList(-1, emptyList<String>()) }
        assertThrows<IllegalArgumentException> { PagedList(null, emptyList<String>(), exact = true) }
    }
}
