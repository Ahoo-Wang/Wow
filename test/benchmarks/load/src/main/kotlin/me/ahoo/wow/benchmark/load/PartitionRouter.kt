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

package me.ahoo.wow.benchmark.load

/** How the load generator chooses which target node receives an operation. */
enum class RoutingMode(val label: String) {
    /** Distribute requests round-robin across target nodes (the default). */
    ROUND_ROBIN("round-robin"),

    /** Route each keyed operation directly to the Wow partition HRW owner node. */
    PARTITION_AWARE("partition-aware"),
    ;

    companion object {
        fun of(value: String): RoutingMode = entries.firstOrNull { it.label.equals(value, ignoreCase = true) }
            ?: throw IllegalArgumentException(
                "Unknown --routing value '$value': one of ${entries.map { it.label }}.",
            )
    }
}

/**
 * Deterministic Wow partition and bounded-load HRW owner router for [TransferApi] accounts, matching
 * `me.ahoo.wow.spi.log.Partitioner.partitionOf` and `me.ahoo.wow.runtime.cluster.Hrw.assignment` bit-for-bit with zero
 * dependencies beyond the Kotlin standard library.
 *
 * Precomputes the partition-to-target index table once for [nodeIds] (aligned positionally with `--targets`) and
 * pre-hashes the fixed `context.aggregate/tenant/` prefix so each routed request hashes only the aggregate id and
 * resolves its owning target index in O(1) with zero heap allocations.
 */
class PartitionRouter(
    val nodeIds: List<String>,
    val partitions: Int = DEFAULT_PARTITIONS,
    val context: String = TransferApi.CONTEXT,
    val aggregate: String = TransferApi.AGGREGATE,
    val tenantId: String = DEFAULT_TENANT,
) {
    init {
        require(nodeIds.isNotEmpty()) { "At least one node id is required." }
        require(nodeIds.all { it.isNotBlank() }) { "Node ids must not be blank." }
        require(nodeIds.toSet().size == nodeIds.size) { "Node ids must be distinct: $nodeIds" }
        requirePartitions(partitions)
    }

    val nodeCount: Int get() = nodeIds.size

    private val prefixHash: Long = run {
        var h = hashUtf8(OFFSET_BASIS, context)
        h = hashByte(h, '.'.code)
        h = hashUtf8(h, aggregate)
        h = hashByte(h, '/'.code)
        h = hashUtf8(h, tenantId)
        hashByte(h, '/'.code)
    }

    private val ownerByPartition: IntArray = hrwAssignment(nodeIds, partitions)

    /** The Wow log partition of [aggregateId] in `0 until` [partitions]. */
    fun partitionOf(aggregateId: String): Int =
        Math.floorMod(mix(hashUtf8(prefixHash, aggregateId)), SLOTS) % partitions

    /** The positional index in [nodeIds] (matching `--targets`) of the HRW owner of [aggregateId]. */
    fun ownerIndex(aggregateId: String): Int = ownerByPartition[partitionOf(aggregateId)]

    /** The node id owning [aggregateId]. */
    fun ownerNodeId(aggregateId: String): String = nodeIds[ownerIndex(aggregateId)]

    /** The positional index in [nodeIds] of the HRW owner of [partition]. */
    fun ownerIndexOfPartition(partition: Int): Int = ownerByPartition[partition]

    companion object {
        /** Fixed hash slots (`Partitioner.SLOTS`). */
        const val SLOTS: Int = 4096

        /** Default Wow log partition count (`WowProperties.DEFAULT_PARTITIONS`). */
        const val DEFAULT_PARTITIONS: Int = 64

        /** Default Wow tenant id (`Caller.DEFAULT_TENANT`). */
        const val DEFAULT_TENANT: String = "(0)"

        private const val OFFSET_BASIS: Long = -0x340d631b7bdddcdbL
        private const val PRIME: Long = 0x100000001b3L
        private const val MIX_1: Long = -0xae502812aa7333L
        private const val MIX_2: Long = -0x3b314601e57a13adL
        private const val MIX_SHIFT: Int = 33

        /** Whether [partitions] is a valid Wow partition count: a power of two dividing [SLOTS]. */
        fun isValidPartitions(partitions: Int): Boolean =
            partitions in 1..SLOTS && partitions and (partitions - 1) == 0

        /** Validates [partitions] as a power of two dividing [SLOTS]. */
        fun requirePartitions(partitions: Int): Int {
            require(isValidPartitions(partitions)) {
                "Invalid --partitions=$partitions: must be a power of two dividing $SLOTS (1, 2, 4, …, $SLOTS)."
            }
            return partitions
        }

        /** Matches `Partitioner.partitionOf(AggregateRef, partitions)` for raw key parts. */
        fun partitionOf(
            context: String,
            aggregate: String,
            tenantId: String,
            id: String,
            partitions: Int = DEFAULT_PARTITIONS,
        ): Int {
            requirePartitions(partitions)
            var h = hashUtf8(OFFSET_BASIS, context)
            h = hashByte(h, '.'.code)
            h = hashUtf8(h, aggregate)
            h = hashByte(h, '/'.code)
            h = hashUtf8(h, tenantId)
            h = hashByte(h, '/'.code)
            return Math.floorMod(mix(hashUtf8(h, id)), SLOTS) % partitions
        }

        /** Matches `Hrw.weight(node, partition)`. */
        fun hrwWeight(node: String, partition: Int): Long =
            mix(hashBytes("$node/$partition".encodeToByteArray()))

        /**
         * Positional indices in [nodes] for every partition in `0 until` [partitions], matching
         * `Hrw.assignment(nodes, partitions)` bit-for-bit using global max-weight greedy bounded-load HRW.
         */
        fun hrwAssignment(nodes: List<String>, partitions: Int): IntArray {
            require(nodes.isNotEmpty()) { "At least one node id is required." }
            if (partitions <= 0) {
                return IntArray(0)
            }
            val sorted = nodes.distinct().sorted()
            val nodeCount = sorted.size
            val originalIndex = IntArray(nodeCount) { nodes.indexOf(sorted[it]) }
            if (nodeCount == 1) {
                return IntArray(partitions) { originalIndex[0] }
            }
            val caps = hrwCaps(sorted, partitions)
            val candidates = Array(partitions * nodeCount) { index ->
                val nodeIndex = index / partitions
                val partition = index % partitions
                Candidate(hrwWeight(sorted[nodeIndex], partition), nodeIndex, partition)
            }
            candidates.sort()
            val loads = IntArray(nodeCount)
            val owners = IntArray(partitions) { -1 }
            var assigned = 0
            for (candidate in candidates) {
                val partition = candidate.partition
                val nodeIndex = candidate.nodeIndex
                if (owners[partition] == -1 && loads[nodeIndex] < caps[nodeIndex]) {
                    owners[partition] = originalIndex[nodeIndex]
                    loads[nodeIndex]++
                    assigned++
                    if (assigned == partitions) {
                        break
                    }
                }
            }
            return owners
        }

        /** Positional index in [nodes] matching `Hrw.owner(partition, nodes, partitions)`. */
        fun hrwOwnerIndex(partition: Int, nodes: List<String>, partitions: Int): Int {
            require(partition in 0 until partitions) { "Partition $partition out of range 0 until $partitions." }
            return hrwAssignment(nodes, partitions)[partition]
        }

        private fun hrwCaps(sorted: List<String>, partitions: Int): IntArray {
            val nodeCount = sorted.size
            val base = partitions / nodeCount
            val remainder = partitions % nodeCount
            val caps = IntArray(nodeCount) { base }
            if (remainder > 0) {
                val nodeHashes = LongArray(nodeCount) { mix(hashBytes(sorted[it].encodeToByteArray())) }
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

        /** MurmurHash3 64-bit finalizer (`fmix64`), identical to `Partitioner.mix`. */
        fun mix(hash: Long): Long {
            var h = hash
            h = h xor (h ushr MIX_SHIFT)
            h *= MIX_1
            h = h xor (h ushr MIX_SHIFT)
            h *= MIX_2
            h = h xor (h ushr MIX_SHIFT)
            return h
        }

        private fun hashBytes(bytes: ByteArray): Long {
            var hash = OFFSET_BASIS
            for (byte in bytes) {
                hash = (hash xor (byte.toLong() and 0xff)) * PRIME
            }
            return hash
        }

        /** 64-bit FNV-1a over UTF-8 bytes of [text] starting from [seed], matching `Partitioner.hash(seed, text)`. */
        internal fun hashUtf8(seed: Long, text: String): Long {
            var hash = seed
            var index = 0
            while (index < text.length) {
                val char = text[index++]
                val code = char.code
                when {
                    code < 0x80 -> hash = hashByte(hash, code)
                    code < 0x800 -> {
                        hash = hashByte(hash, 0xC0 or (code shr 6))
                        hash = hashByte(hash, 0x80 or (code and 0x3F))
                    }
                    char.isHighSurrogate() && index < text.length && text[index].isLowSurrogate() -> {
                        val point = Character.toCodePoint(char, text[index++])
                        hash = hashByte(hash, 0xF0 or (point shr 18))
                        hash = hashByte(hash, 0x80 or ((point shr 12) and 0x3F))
                        hash = hashByte(hash, 0x80 or ((point shr 6) and 0x3F))
                        hash = hashByte(hash, 0x80 or (point and 0x3F))
                    }
                    char.isSurrogate() -> hash = hashByte(hash, '?'.code)
                    else -> {
                        hash = hashByte(hash, 0xE0 or (code shr 12))
                        hash = hashByte(hash, 0x80 or ((code shr 6) and 0x3F))
                        hash = hashByte(hash, 0x80 or (code and 0x3F))
                    }
                }
            }
            return hash
        }

        private fun hashByte(seed: Long, byte: Int): Long = (seed xor byte.toLong()) * PRIME
    }
}
