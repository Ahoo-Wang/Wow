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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.QueryFieldNames
import org.junit.jupiter.api.Test

/**
 * Two rules say a JSON property's name is a path's segment: [QueryField.isSegment], the names a query and a mask take
 * after a path's first segment, and [QueryFieldNames.isSegment], the names a generated query constant is made for. A
 * constant names a path a query takes, so every name of the second is one of the first; a type id and an index are
 * segments a query takes that no constant is made for.
 */
class SegmentRulesTest {
    @Test
    fun `every name a query constant is made for should be a segment a query takes`() {
        val alphabet = listOf("a", "Z", "_", "-", "0", "9", "@", ".", " ")
        var names = listOf("")
        repeat(4) {
            names = names.flatMap { prefix -> alphabet.map { prefix + it } }
            names.filter(QueryFieldNames::isSegment).forEach { name ->
                QueryField.isSegment(name).assert().describedAs(name).isTrue()
            }
        }
        listOf("@type", "0").forEach { name ->
            QueryField.isSegment(name).assert().describedAs(name).isTrue()
            QueryFieldNames.isSegment(name).assert().describedAs(name).isFalse()
        }
    }
}
