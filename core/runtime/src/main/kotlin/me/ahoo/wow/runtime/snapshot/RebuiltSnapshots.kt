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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ReplayedHistory
import me.ahoo.wow.kernel.replay
import me.ahoo.wow.kernel.streamFrom
import me.ahoo.wow.runtime.ledger.replaying
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/** Result of attempting to derive a pending snapshot's new record from its stored state without replaying the log. */
internal sealed interface Rederivation {
    /** Derived in O(1) from the stored snapshot's decoded state under the target claim epoch. */
    class Derived(val record: SnapshotRecord) : Rederivation

    /** Only a full log replay can rebuild this snapshot. */
    data object Replay : Rederivation

    /** The row was deleted or its tag moved between scan and load; skip without replaying. */
    data object Skip : Rederivation
}

/**
 * Attempts to derive what [stored] becomes under claim [epoch] without replaying its log:
 * - [Rederivation.Skip] when [stored] is absent or its tag already moved from [pending]'s;
 * - [Rederivation.Replay] when [pending] carries a stale mark, [stored] is incomplete or of another state revision,
 *   [Kernel.snapshotState] rejects or fails to decode its state, or, for a store [apart] from its log, the log does
 *   not hold the stream it was taken of ([goesWithLog]): the new epoch would say of a lost commit that it was checked;
 * - [Rederivation.Derived] with refreshed access attributes and [epoch] otherwise.
 *
 * It reads the log only for a store [apart] from it, one stream. What fails over the snapshot's own data is a
 * [replaying] of it; what the log's read throws is thrown as it is, for an outage parks no aggregate.
 */
internal suspend fun <S : Any> rederived(
    kernel: Kernel,
    model: AggregateModel<S>,
    pending: PendingSnapshot,
    stored: SnapshotRecord?,
    epoch: Int,
    apart: Boolean = false,
): Rederivation {
    if (stored == null || stored.tag != pending.tag) return Rederivation.Skip
    if (pending.tag.staleVersion != null || stored.incomplete) return Rederivation.Replay
    if (stored.stateRevision != model.stateRevision) return Rederivation.Replay
    val derived = replaying(stored.ref) {
        kernel.snapshotState(model, stored)?.let {
            stored.copyWith(access = kernel.accessOf(model, it.state), epoch = epoch)
        }
    }
    if (derived == null || (apart && !kernel.goesWithLog(stored))) return Rederivation.Replay
    return Rederivation.Derived(derived)
}

/**
 * Whether the log holds, at [snapshot]'s version, the stream it was taken of ([Kernel.snapshotMatches]), by one read: not
 * when its log ends before that version, nor when it lost that one and goes on past it.
 */
internal suspend fun Kernel.goesWithLog(snapshot: SnapshotRecord): Boolean =
    streamFrom(snapshot.ref, snapshot.version)?.let { snapshotMatches(snapshot, it) } == true

/**
 * The snapshots [SnapshotMaintenance]'s rebuilds write, each from an aggregate's whole log in [log], replayed by
 * [kernel] and encoded by [codec] at its model's state revision.
 */
internal class RebuiltSnapshots(private val kernel: Kernel, private val codec: EventCodec, private val log: EventLog) {
    /** Whether the log holds no stream of [ref]: one read, which replays nothing. */
    suspend fun holdsNone(ref: AggregateRef): Boolean = kernel.streamFrom(ref, 1) == null

    /**
     * The snapshot of [ref] rebuilt from its whole log, at [model]'s state revision; null when the log holds no stream
     * of [ref]. Fails as unreplayable when the log holds streams whose history is not contiguous or cannot be replayed.
     */
    suspend fun recordOf(model: AggregateModel<*>, ref: AggregateRef): SnapshotRecord? {
        val replayed = kernel.replay(model, ref, log.read(ref)) { replaying(ref, it) } ?: return null
        return recordOf(model, ref, replayed)
    }

    /**
     * The snapshot of [ref] from [history], its whole log streamed and replayed; with no store, so a [replaying]. Its
     * access attributes are its state's, or, where that lacks a field of the events, its last stream's ([snapshotAccess]).
     */
    fun recordOf(
        model: AggregateModel<*>,
        ref: AggregateRef,
        history: ReplayedHistory,
    ): SnapshotRecord = replaying(ref) {
        val state = history.state
        val first = history.first
        val last = history.last
        codec.snapshotOf(
            model,
            ref,
            codec.stateText(state.state),
            last.version,
            state.scope,
            first.commitTime,
            last.commitTime,
            last.appendId,
            state.deleted,
            last.operator,
            first.operator,
            state.schedules,
            model.snapshotAccess(last, state.leftOut) { codec.accessOf(model, state.state) },
            state.leftOut,
        )
    }
}
