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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.ledger.replaying
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/**
 * The snapshots [SnapshotMaintenance]'s rebuilds write, each from an aggregate's whole log in [log], replayed by
 * [kernel] and encoded by [codec] at its model's state revision.
 */
internal class RebuiltSnapshots(private val kernel: Kernel, private val codec: EventCodec, private val log: EventLog) {
    /**
     * The snapshot of [ref] rebuilt from its whole log, at [model]'s state revision; null when the log holds no stream
     * of [ref]. Fails as unreplayable when the log holds streams whose history is not contiguous or cannot be replayed.
     */
    suspend fun recordOf(model: AggregateModel<*>, ref: AggregateRef): SnapshotRecord? {
        val streams = log.read(ref).toList()
        val state = replaying(ref) { kernel.replay(model, ref, streams) } ?: return null
        return recordOf(model, ref, streams, state)
    }

    /** The snapshot of [ref] from [streams], its whole log, replayed as [state]; with no store, so a [replaying]. */
    fun recordOf(
        model: AggregateModel<*>,
        ref: AggregateRef,
        streams: List<EventStreamRecord>,
        state: CachedState,
    ): SnapshotRecord = replaying(ref) {
        val first = streams.first()
        val last = streams.last()
        codec.snapshotOf(
            model,
            ref,
            codec.stateText(state.state),
            last.version,
            state.scope,
            first.commitTime,
            last.commitTime,
            state.deleted,
            last.operator,
            first.operator,
            state.schedules,
            codec.accessOf(model, state.state),
        )
    }
}
