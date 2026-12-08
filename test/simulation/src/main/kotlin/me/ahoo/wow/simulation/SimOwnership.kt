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

import kotlinx.coroutines.delay

/**
 * Who holds each partition's lease, as the run draws it, in place of the node's `PartitionOwnership` until the
 * simulation runs whole nodes. A partition moves at a drawn time ([move]); the new holder drops the partition's cached
 * states as it acquires it, and the old one as it lets it go, as a node does when a partition changes hands on it.
 *
 * The old holder may let go late: for a drawn window after the move it still runs the partition's commands under the
 * lease, as a node whose drain timeout passed with commands still running does, or one whose clock is behind.
 * Both nodes then hold it at once.
 */
class SimOwnership(
    private val sim: Sim,
    owners: IntArray,
    private val nodes: List<SimNode>,
) {
    private val owners = owners.copyOf()
    private val partitions = owners.size
    private val stale = IntArray(partitions) { NONE }
    private val staleUntil = LongArray(partitions)

    /** The node that holds [partition] now. */
    fun ownerOf(partition: Int): Int = owners[partition]

    /** Whether [node] runs [partition]'s commands under the lease: it holds it, or lets it go late. */
    fun holds(node: Int, partition: Int): Boolean =
        owners[partition] == node || stale[partition] == node && sim.now < staleUntil[partition]

    /** Moves [partition] to node [to]; the old holder lets it go after [window] milliseconds. */
    suspend fun move(partition: Int, to: Int, window: Long) {
        val from = owners[partition]
        if (from == to) return
        owners[partition] = to
        sim.record { step, at -> Fault(step, at, to, "acquired partition $partition from node $from") }
        nodes[to].invalidate(partition, partitions)
        if (window > 0) {
            stale[partition] = from
            staleUntil[partition] = sim.now + window
            delay(window)
        }
        sim.record { step, at -> Fault(step, at, from, "let partition $partition go") }
        nodes[from].invalidate(partition, partitions)
        if (stale[partition] == from) stale[partition] = NONE
    }

    private companion object {
        const val NONE = -1
    }
}
