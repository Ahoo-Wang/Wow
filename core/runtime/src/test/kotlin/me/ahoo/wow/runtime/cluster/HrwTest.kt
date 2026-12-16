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

/** The HRW assignment (decision D70) is part of the cluster protocol: every node and version computes the same. */
class HrwTest {
    private val three = listOf("node-1", "node-2", "node-3")

    @Test
    fun `weights are pinned across JVMs and versions`() {
        // Computed independently: FNV-1a 64 of "node/partition", then MurmurHash3's fmix64.
        Hrw.weight("node-1", 0).assert().isEqualTo(170397259082157690L)
        Hrw.weight("node-2", 0).assert().isEqualTo(2095258359307605711L)
        Hrw.weight("node-3", 7).assert().isEqualTo(4354308686818417113L)
        Hrw.weight("10.0.0.1:7070", 31).assert().isEqualTo(8480216236261337056L)
        Hrw.weight("[::1]:7070", 255).assert().isEqualTo(9055810079653919429L)
        Hrw.weight("node-1", 1).assert().isEqualTo(-3955977779785158679L)
        Hrw.weight("node-a/zone-1", 1024).assert().isEqualTo(4511210827148722486L)
    }

    @Test
    fun `the assignment is pinned`() {
        (0 until 16).map { Hrw.owner(it, three, 16)!!.removePrefix("node-") }.joinToString("")
            .assert().isEqualTo("3113322231121132")
        val assignment64 = Hrw.assignment(three, 64)
        assignment64.size.assert().isEqualTo(64)
        three.map { node -> assignment64.values.count { it == node } }.assert().containsExactly(22, 21, 21)
        three.map { Hrw.partitionsOf(it, three, 64).size }.assert().containsExactly(22, 21, 21)
        (0 until 64).forEach { partition ->
            Hrw.owner(partition, three, 64).assert().isEqualTo(assignment64[partition])
        }
    }

    @Test
    fun `the owner does not depend on the order or duplication of the members`() {
        val expected = Hrw.assignment(three, 64)
        val permuted = listOf("node-3", "node-1", "node-2")
        val duplicated = listOf("node-2", "node-1", "node-3", "node-1", "node-2")
        Hrw.assignment(three.reversed(), 64).assert().isEqualTo(expected)
        Hrw.assignment(permuted, 64).assert().isEqualTo(expected)
        Hrw.assignment(duplicated, 64).assert().isEqualTo(expected)
        (0 until 64).forEach { partition ->
            Hrw.owner(partition, three.reversed(), 64).assert().isEqualTo(expected[partition])
            Hrw.owner(partition, duplicated, 64).assert().isEqualTo(expected[partition])
        }
        Hrw.owner(0, emptyList(), 16).assert().isNull()
        Hrw.owner(-1, three, 16).assert().isNull()
        Hrw.owner(16, three, 16).assert().isNull()
        Hrw.owner(5, listOf("only"), 16).assert().isEqualTo("only")
        Hrw.assignment(emptyList(), 16).assert().isEmpty()
        Hrw.assignment(three, 0).assert().isEmpty()
    }

    @Test
    fun `every assignment balances partitions with max minus min at most one across 1 to 10 nodes and 1 to 256 partitions`() {
        for (nodeCount in 1..10) {
            val nodes = (1..nodeCount).map { "node-$it" }
            for (partitions in 1..256) {
                val assignment = Hrw.assignment(nodes, partitions)
                assignment.size.assert().isEqualTo(partitions)
                val counts = nodes.map { node -> assignment.values.count { it == node } }
                counts.sum().assert().isEqualTo(partitions)
                (counts.max() - counts.min()).assert().isLessThanOrEqualTo(1)
            }
        }
    }

    @Test
    fun `a joining node takes its bounded share with bounded churn`() {
        val afterNodes = three + "node-4"
        for (partitions in listOf(64, 256)) {
            val before = Hrw.assignment(three, partitions)
            val after = Hrw.assignment(afterNodes, partitions)
            val moved = (0 until partitions).filter { before[it] != after[it] }
            val taken = Hrw.partitionsOf("node-4", afterNodes, partitions)
            taken.size.assert().isEqualTo(partitions / afterNodes.size)
            moved.toSet().assert().containsAll(taken)
            val rebalanced = moved.count { after[it] != "node-4" }
            rebalanced.assert().isLessThanOrEqualTo(partitions / 32)
            moved.size.assert().isBetween(taken.size, taken.size + partitions / 32)
            val counts = afterNodes.map { node -> after.values.count { it == node } }
            (counts.max() - counts.min()).assert().isLessThanOrEqualTo(1)
        }
    }

    @Test
    fun `a leaving node's partitions spread over the others with exact balance and bounded churn`() {
        val afterNodes = three - "node-2"
        for (partitions in listOf(64, 256)) {
            val before = Hrw.assignment(three, partitions)
            val after = Hrw.assignment(afterNodes, partitions)
            val left = Hrw.partitionsOf("node-2", three, partitions)
            left.forEach { after[it].assert().isNotEqualTo("node-2") }
            val moved = (0 until partitions).filter { before[it] != after[it] }
            moved.toSet().assert().containsAll(left)
            val rebalanced = moved.count { before[it] != "node-2" }
            rebalanced.assert().isLessThanOrEqualTo(partitions / 32)
            val counts = afterNodes.map { node -> after.values.count { it == node } }
            (counts.max() - counts.min()).assert().isLessThanOrEqualTo(1)
        }
    }
}
