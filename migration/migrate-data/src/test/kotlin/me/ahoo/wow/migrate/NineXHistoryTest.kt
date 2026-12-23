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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** #10378: where a 9.x history breaks, by its versions in a store's order; one that is no whole number has no number. */
class NineXHistoryTest {
    private fun breakOf(vararg versions: Any?): NineXBreak? = NineXHistory().apply {
        versions.forEachIndexed { index, version -> add("s$index", (version as? Int)?.toLong(), "$version") }
    }.breakOf(versions.size.toLong())

    @Test
    fun `each version from 1 to the last, held once, is whole`() {
        breakOf().assert().isNull()
        breakOf(1).assert().isNull()
        breakOf(1, 2, 3).assert().isNull()
    }

    @Test
    fun `a gap is named by the stream after it and the lowest version that is missing`() {
        breakOf(2, 3).assert().isEqualTo(NineXBreak(2, "s0", "2", 1))
        breakOf(1, 2, 4, 6).assert().isEqualTo(NineXBreak(4, "s2", "4", 3))
        breakOf(0, 1, 2).assert().isEqualTo(NineXBreak(3, "s0", "0", 3))
    }

    @Test
    fun `a version that is no whole number is named wherever it sorts, with the version that is missing`() {
        breakOf(null, 1, 2).assert().isEqualTo(NineXBreak(3, "s0", "null", 3))
        breakOf(1, 3, "\"2\"").assert().isEqualTo(NineXBreak(3, "s2", "\"2\"", 2))
        breakOf(1, 1.5, 2).assert().isEqualTo(NineXBreak(3, "s1", "1.5", 3))
    }

    @Test
    fun `a version held twice is named as such, unless one is missing before it`() {
        breakOf(1, 1, 4, 4).assert().isEqualTo(NineXBreak(4, "s1", "1", null))
        breakOf(1, 3, 3).assert().isEqualTo(NineXBreak(3, "s1", "3", 2))
    }
}
