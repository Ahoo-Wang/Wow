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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.Partitioner

/**
 * Bounded-load highest random weight (rendezvous) assignment of partitions to nodes. Every node computes the same
 * assignment from the same member set without a leader, balancing partitions so every node holds within one of an
 * equal share (`max - min <= 1`), while keeping churn near `P / N` when a member joins or leaves.
 *
 * The weight is part of the cluster protocol, so nodes of adjacent versions agree: the 64-bit FNV-1a hash the
 * log partitions by ([Partitioner.hash]) of `node/partition`, finished with MurmurHash3's 64-bit mixer
 * ([Partitioner.mix]) so that keys differing only in their last characters still spread over all bits.
 *
 * Assignment (`B-exact`, global max-weight greedy):
 * 1. Deduplicate and sort `nodes` (`N` distinct members). Give each node a base cap `P / N`; rank the sorted nodes by
 *    `Partitioner.mix(Partitioner.hash(node))` unsigned descending (tie-breaking on smaller node id) and give the top
 *    `P % N` nodes `base + 1`.
 * 2. Sort all `P * N` `(weight(node, partition), node, partition)` candidates by `(weight unsigned descending,
 *    node ascending, partition ascending)` and greedily assign each unassigned partition to the first node still below
 *    its cap until all `P` partitions are assigned.
 */
@InternalWowApi
object Hrw {
    /** The weight of [node] for [partition]. */
    fun weight(node: String, partition: Int): Long = Partitioner.mix(Partitioner.hash("$node/$partition"))

    /** The owner of [partition] among [partitions] when [nodes] are the members, or null when none applies. */
    fun owner(partition: Int, nodes: Collection<String>, partitions: Int): String? {
        if (partition !in 0 until partitions || nodes.isEmpty()) {
            return null
        }
        return assign(nodes, partitions)[partition]
    }

    /** The partitions among [partitions] that [node] owns when [nodes] are the members. */
    fun partitionsOf(node: String, nodes: Collection<String>, partitions: Int): Set<Int> {
        val owners = assign(nodes, partitions)
        return buildSet {
            for (partition in owners.indices) {
                if (owners[partition] == node) {
                    add(partition)
                }
            }
        }
    }

    /** The owner of every partition among [partitions] when [nodes] are the members. */
    fun assignment(nodes: Collection<String>, partitions: Int): Map<Int, String> {
        val owners = assign(nodes, partitions)
        if (owners.isEmpty()) {
            return emptyMap()
        }
        return LinkedHashMap<Int, String>(owners.size).apply {
            for (partition in owners.indices) {
                put(partition, owners[partition])
            }
        }
    }

    private fun assign(nodes: Collection<String>, partitions: Int): Array<String> {
        if (nodes.isEmpty() || partitions <= 0) {
            return emptyArray()
        }
        val sorted = nodes.distinct().sorted()
        val nodeCount = sorted.size
        if (nodeCount == 1) {
            val only = sorted[0]
            return Array(partitions) { only }
        }
        val caps = capsOf(sorted, partitions)
        val candidates = Array(partitions * nodeCount) { index ->
            val nodeIndex = index / partitions
            val partition = index % partitions
            Candidate(weight(sorted[nodeIndex], partition), nodeIndex, partition)
        }
        candidates.sort()
        val loads = IntArray(nodeCount)
        val owners = arrayOfNulls<String>(partitions)
        var assigned = 0
        for (candidate in candidates) {
            val partition = candidate.partition
            val nodeIndex = candidate.nodeIndex
            if (owners[partition] == null && loads[nodeIndex] < caps[nodeIndex]) {
                owners[partition] = sorted[nodeIndex]
                loads[nodeIndex]++
                assigned++
                if (assigned == partitions) {
                    break
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        return owners as Array<String>
    }

    private fun capsOf(sorted: List<String>, partitions: Int): IntArray {
        val nodeCount = sorted.size
        val base = partitions / nodeCount
        val remainder = partitions % nodeCount
        val caps = IntArray(nodeCount) { base }
        if (remainder > 0) {
            val nodeHashes = LongArray(nodeCount) { Partitioner.mix(Partitioner.hash(sorted[it])) }
            val ranked = Array(nodeCount) { it }
            ranked.sortWith { a, b ->
                val order = java.lang.Long.compareUnsigned(nodeHashes[b], nodeHashes[a])
                if (order != 0) order else a.compareTo(b)
            }
            for (i in 0 until remainder) {
                caps[ranked[i]] = base + 1
            }
        }
        return caps
    }

    private class Candidate(val weight: Long, val nodeIndex: Int, val partition: Int) : Comparable<Candidate> {
        override fun compareTo(other: Candidate): Int {
            val weightOrder = java.lang.Long.compareUnsigned(other.weight, weight)
            if (weightOrder != 0) return weightOrder
            val nodeOrder = nodeIndex.compareTo(other.nodeIndex)
            if (nodeOrder != 0) return nodeOrder
            return partition.compareTo(other.partition)
        }
    }
}

/**
 * [Hrw]'s assignment of [partitions] to the member set asked last, kept until another set is asked: an owner looked up
 * once per command or notification costs one assignment per membership, not one each (#9762).
 */
internal class HrwAssignments(private val partitions: Int) {
    private class Entry(val nodes: Set<String>, val owners: Map<Int, String>)

    @Volatile
    private var last: Entry? = null

    /** The owner of [partition] when [nodes] are the members, or null when none applies, as [Hrw.owner]. */
    fun ownerOf(partition: Int, nodes: Set<String>): String? {
        if (partition !in 0 until partitions || nodes.isEmpty()) {
            return null
        }
        val entry = last?.takeIf { it.nodes == nodes } ?: Entry(nodes, Hrw.assignment(nodes, partitions)).also {
            last = it
        }
        return entry.owners[partition]
    }
}
