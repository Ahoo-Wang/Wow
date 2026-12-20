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

package me.ahoo.wow.runtime.cluster

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** The assignment kept per member set answers as [Hrw.owner] does, and follows a change of the members (#9762). */
class HrwAssignmentsTest {
    @Test
    fun `each owner is Hrw's for the members asked, across changes of the members`() {
        val assignments = HrwAssignments(PARTITIONS)
        val sets = listOf(
            setOf("node-1", "node-2", "node-3", "node-4"),
            setOf("node-1", "node-2", "node-3", "node-4", "node-5"),
            setOf("node-1", "node-2", "node-3", "node-4"),
            setOf("node-2", "node-4"),
            setOf("only"),
        )
        sets.forEach { nodes ->
            (0 until PARTITIONS).forEach { partition ->
                assignments.ownerOf(partition, nodes).assert().describedAs("$nodes, partition $partition")
                    .isEqualTo(Hrw.owner(partition, nodes, PARTITIONS))
            }
        }
    }

    @Test
    fun `no owner outside the partitions or without members`() {
        val assignments = HrwAssignments(PARTITIONS)
        assignments.ownerOf(-1, setOf("node-1")).assert().isNull()
        assignments.ownerOf(PARTITIONS, setOf("node-1")).assert().isNull()
        assignments.ownerOf(0, emptySet()).assert().isNull()
    }

    private companion object {
        const val PARTITIONS = 64
    }
}
