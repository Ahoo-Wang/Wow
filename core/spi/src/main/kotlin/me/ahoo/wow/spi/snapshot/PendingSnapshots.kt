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

package me.ahoo.wow.spi.snapshot

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * [SnapshotRebuildStore.pending] of a store that has no index of the pending snapshots, so finds them by reading along
 * its key: in steps, each a bounded read of its own. One statement that looks for the next pending snapshot reads every
 * one already rewritten before it, the whole table once a rebuild is done, and past the store's operation timeout the
 * rebuild never ends (#10695). [SnapshotRebuildStore.committedAfter] of such a store takes the same steps ([scanRefs]).
 */
@InternalWowApi
object PendingSnapshots {
    /**
     * How many keys each step after the first asks for: few enough that a step ends well within a store's operation
     * timeout (30 seconds by default), many enough that passing a million keys takes hundreds of steps, not one a page.
     */
    const val STEP: Int = 2_000

    /** A key a step read, and its [tag] when its snapshot is pending; null when not pending. */
    @InternalWowApi
    class Key(val ref: AggregateRef, val tag: SnapshotTag?)

    /** A key a step of [scanRefs] read, and whether it is [listed]: one the scan looks for. */
    @InternalWowApi
    class RefKey(val ref: AggregateRef, val listed: Boolean)

    /**
     * At most [limit] pending snapshots after [after], in key order: [step] reads the next keys after the one given
     * (null: from the first), at most as many as it is told to, whether pending or not, and the next step goes on after
     * the last it read. The scan ends with [limit] pending snapshots, or with a step that read fewer keys than asked.
     * The first step asks for [limit] keys, all it takes while every snapshot is pending, each further one for [STEP].
     *
     * A step that answers null found the table removed: it holds nothing, so what earlier steps found is dropped.
     */
    suspend fun scan(
        after: AggregateRef?,
        limit: Int,
        step: suspend (after: AggregateRef?, keys: Int) -> List<Key>?,
    ): List<PendingSnapshot> = steps(after, limit, step, { it.ref }) { key ->
        key.tag?.let { PendingSnapshot(key.ref, it) }
    }

    /** At most [limit] refs after [after], in key order, of the keys [step] says are [RefKey.listed]: steps as [scan]. */
    suspend fun scanRefs(
        after: AggregateRef?,
        limit: Int,
        step: suspend (after: AggregateRef?, keys: Int) -> List<RefKey>?,
    ): List<AggregateRef> = steps(after, limit, step, { it.ref }) { key -> key.ref.takeIf { key.listed } }

    /** The steps of [scan] and [scanRefs]: [refOf] a key read, and what the scan [finds] at it, null for nothing. */
    private suspend fun <K, T : Any> steps(
        after: AggregateRef?,
        limit: Int,
        step: suspend (after: AggregateRef?, keys: Int) -> List<K>?,
        refOf: (K) -> AggregateRef,
        finds: (K) -> T?,
    ): List<T> {
        require(limit >= 1) { "A page holds at least one ref." }
        val found = ArrayList<T>()
        var last = after
        var keys = limit
        while (true) {
            val read = step(last, keys) ?: return emptyList()
            read.asSequence()
                .mapNotNull(finds)
                .take(limit - found.size)
                .toCollection(found)
            if (found.size == limit || read.size < keys) return found
            last = refOf(read.last())
            keys = STEP
        }
    }
}
