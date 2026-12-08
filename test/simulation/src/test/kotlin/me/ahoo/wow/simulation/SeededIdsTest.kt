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

package me.ahoo.wow.simulation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test
import java.util.UUID

class SeededIdsTest {
    @Test
    fun `ids are counted, the same in every run, and apart between nodes and incarnations`() {
        val first = SeededIds(1)
        val ids = listOf(first.next(), first.next(AggregateType("sim", "tank")), first.next())
        ids.assert().containsExactly(
            "00000001-0000-0000-0000-000000000001",
            "00000001-0000-0000-0000-000000000002",
            "00000001-0000-0000-0000-000000000003",
        )
        SeededIds(1).next().assert().isEqualTo(ids.first())
        SeededIds(2).next().assert().isEqualTo("00000002-0000-0000-0000-000000000001")
        SeededIds(1, incarnation = 3).next().assert().isEqualTo("00000001-0000-0003-0000-000000000001")
        ids.map { UUID.fromString(it).toString() }.assert().isEqualTo(ids)
    }
}
