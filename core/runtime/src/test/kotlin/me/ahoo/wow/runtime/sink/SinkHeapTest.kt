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

package me.ahoo.wow.runtime.sink

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** How a node's sinks split the heap their records may take together ([SinkHeap], #10807). */
class SinkHeapTest {
    @Test
    fun `a node's only sink has the whole tenth of the heap, and each of two half of it`() {
        val heap = SinkHeap(maxHeap = 1L shl 30)
        val tenth = (1L shl 30) / 10
        val first = heap.budget()
        first.limit.assert().isEqualTo(tenth)
        // The sinks are counted as the node assembles them: the first gives half up before any of them runs.
        val second = heap.budget()
        listOf(first, second).forEach { it.limit.assert().isEqualTo(tenth / 2) }
        // What one holds takes no room from the other.
        first.tryEnter()!!.built(tenth)
        first.tryEnter().assert().isNull()
        second.tryEnter().assert().isNotNull()
    }

    @Test
    fun `the share has no least size, and lets one record through however small it is`() {
        val heap = SinkHeap(maxHeap = 100)
        val budgets = List(20) { heap.budget() }
        budgets.forEach { budget ->
            budget.limit.assert().isEqualTo(1)
            budget.tryEnter()!!.use { it.built(1_024) }
            budget.heldBytes.assert().isEqualTo(0)
        }
    }

    @Test
    fun `the heap is the JVM's maximum unless given`() {
        SinkHeap().budget().limit.assert()
            .isEqualTo((Runtime.getRuntime().maxMemory() * SinkHeap.HEAP_SHARE).toLong())
    }
}
