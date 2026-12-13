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

class CountQueryTest {
    @Test
    fun `should default the limit to the budget`() {
        CountQuery(MatchAllFilter).limit.assert().isNull()
    }

    @Test
    fun `should accept a positive limit and reject a limit below one`() {
        CountQuery(MatchAllFilter, limit = 1).limit.assert().isEqualTo(1)
        assertThrows<IllegalArgumentException> { CountQuery(MatchAllFilter, limit = 0) }
        assertThrows<IllegalArgumentException> { CountQuery(MatchAllFilter, limit = -1) }
    }

    @Test
    fun `should preserve the limit while rewriting the filter`() {
        val query = CountQuery(MatchAllFilter, limit = 1000)
            .withFilter(IdFilter("id"))
            .appendFilter(TenantIdFilter("tenant"))

        query.filter.assert().isEqualTo(IdFilter("id").appendFilter(TenantIdFilter("tenant")))
        query.limit.assert().isEqualTo(1000)
    }

    @Test
    fun `should carry a count and whether it is exact`() {
        CountResult(42, exact = true).let {
            it.count.assert().isEqualTo(42L)
            it.exact.assert().isTrue()
        }
        CountResult(1000, exact = false).exact.assert().isFalse()
        assertThrows<IllegalArgumentException> { CountResult(-1, exact = true) }
    }
}
