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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.kernel.misfitOf
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The aggregates of [context] whose one snapshot is to be written again, since a load or a history read replayed the
 * log past it: the state gained a field at the same state revision, say, and no commit wrote the snapshot since. The
 * context's kernel offers them, before that replay; its [SnapshotMaintenance] writes them ([refresh]), one at a time.
 *
 * A snapshot is a cache and the next load offers it again, so nothing here is kept: an aggregate that finds no room
 * among [capacity], or whose refresh fails, is dropped, and a stopped node forgets the rest. Nothing limits how often
 * one aggregate is written: while two releases run side by side each writes its own shape over the other's, after loads
 * that replayed anyway, and a limit would leave an older node's last write in place after the rollout. An older node
 * that leaves out a field of the events is the exception: it writes over no snapshot that lacks less ([refresh]).
 *
 * After a refresh that fails, of a store that is down or a gate that refuses its replay, the next one waits
 * [failureBackoff], so those queued do not all press that store at once. The first failure is logged as a warning, the
 * later ones at debug level, until a snapshot is written again.
 */
@InternalWowApi
class SnapshotRefreshes(
    private val context: String,
    capacity: Int = CAPACITY,
    private val failureBackoff: Duration = DEFAULT_FAILURE_BACKOFF,
) {
    /** The aggregates queued or being written: a load meanwhile adds no second refresh. */
    private val held: MutableSet<AggregateRef> = ConcurrentHashMap.newKeySet()

    /** One handed to the loop just as [stop] cancels it is lost, and held no longer, so it may be offered again. */
    private val queue = Channel<AggregateRef>(capacity, onUndeliveredElement = { held.remove(it) })

    @Volatile
    private var loop: Job? = null

    /** Whether a failure was warned of since a snapshot was last written; the loop's alone. */
    private var warned = false

    /** Queues [ref], unless it is [held] or there is no room; it never waits, for a command's load calls it. */
    fun offer(ref: AggregateRef) {
        if (held.add(ref) && !queue.trySend(ref).isSuccess) {
            held.remove(ref)
        }
    }

    /**
     * Runs [refresh] in [scope] for each aggregate offered, before this too, one after another until [stop]. It answers
     * whether it wrote the snapshot, rather than left it as it is.
     */
    internal fun start(scope: CoroutineScope, refresh: suspend (AggregateRef) -> Boolean) {
        loop = scope.launchLoop("snapshot refreshes of $context") {
            if (!refreshed(queue.receive(), refresh)) {
                delay(failureBackoff)
            }
        }
    }

    /** Runs [refresh] of [ref], held no longer after it; false when it failed in a way that waiting may mend. */
    private suspend fun refreshed(ref: AggregateRef, refresh: suspend (AggregateRef) -> Boolean): Boolean {
        try {
            if (refresh(ref)) {
                warned = false
            }
            return true
        } catch (cancelled: CancellationException) {
            // The loop's own stop goes on; a cancellation out of the refresh alone is a failure of it.
            currentCoroutineContext().ensureActive()
            failed(ref, cancelled)
        } catch (failure: UnreplayableHistoryException) {
            // The aggregate's own data, no outage. The read that offered it may have asked for an earlier version only.
            logger.debug(failure) {
                "The snapshot of $ref is not written again: its log does not replay to its end, which fails every " +
                    "load of its latest state from the log too."
            }
            return true
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the stores throw, the snapshot is offered again.
            failure: Exception,
        ) {
            failed(ref, failure)
        } finally {
            held.remove(ref)
        }
        return false
    }

    private fun failed(ref: AggregateRef, failure: Exception) {
        if (warned) {
            logger.debug(failure) { "Writing the snapshot of $ref again failed; the next load asks again." }
        } else {
            warned = true
            logger.warn(failure) {
                "Writing the snapshot of $ref again failed; the next load asks again. Later failures are logged at " +
                    "debug level until a snapshot is written again."
            }
        }
    }

    /** Stops the refreshes, the one running included. */
    internal suspend fun stop() {
        loop?.cancelAndJoin()
        loop = null
    }

    @InternalWowApi
    companion object {
        /** The most aggregates that wait: each is a reference, and what finds no room is offered again. */
        const val CAPACITY: Int = 1_024

        /** How long the next refresh waits after one that failed. */
        val DEFAULT_FAILURE_BACKOFF: Duration = 1.seconds

        private val logger = KotlinLogging.logger {}
    }
}

/**
 * Writes the snapshot of [ref], an aggregate of [model], again from its log, when its type's own store still holds one
 * that a rewrite may help ([misfitOf]): a commit, another node or the snapshot subscription may have written it
 * meanwhile. Whether it was written, rather than left as it is.
 *
 * - Only while the store's table, as this node last saw it, is claimed at the node's state revision: a rollout's or a
 *   rollback's rebuild writes the snapshots of another one, and a removed table or a store without a rebuild control
 *   plane takes no rewrite.
 * - Not while the writes of the type's log store are pressed ([ReplayGate.pressed]): the next load offers it again. The
 *   replay alone runs under [gate], so no permit of the log store's is held while the snapshot is written.
 * - The queries' copy is written first, and the type's own store last: a load looks at that one alone, so a refresh
 *   that fails, or that a stop cuts short, leaves it as it was, and the next load offers the aggregate again. A copy in
 *   a store without a rebuild control plane is left as it is: the node said so as it prepared.
 * - An incomplete replay ([SnapshotRecord.incomplete]) is written over no snapshot of its version that lacks less, own
 *   or copy ([keepsFrom]), above all no complete one: a node of a newer release computed it with fields this node leaves
 *   out, and this node goes on replaying the log past it. Over another incomplete one it is written, still pending as
 *   it is stored: that one may name fields by classes that have moved since, and this node goes on only from its own
 *   names of them.
 */
internal suspend fun SnapshotMaintenance.refresh(
    model: AggregateModel<*>,
    ref: AggregateRef,
    codec: EventCodec,
    gate: ReplayGate,
): Boolean {
    if (gate.pressed(ref.type)) return false
    val placement = targets.placementOf(ref.type)
    val table = tables()[placement.store to ref.type] ?: return false
    if (table.removed || table.revision != model.stateRevision) return false
    val stored = targets.primaryOf(ref.type).load(ref) ?: return false
    if (codec.misfitOf(model, stored)?.rewritten != true) return false
    val record = gate.replay(ref) { records.recordOf(model, ref) } ?: return false
    val written = placement.targets.filter {
        val store = targets.stores.getValue(it)
        store.rebuilds != null && !store.keepsFrom(record)
    }
    if (placement.store !in written) return false
    rewrite(model, record, written.asReversed())
    return true
}

/**
 * Whether the snapshot this store holds of [replayed]'s aggregate stays, since it lacks less than [replayed]
 * ([lacksLessThan]), at a version and a state revision no lower; so does one this node cannot read. A complete replay is
 * kept from none. The snapshot is read after the replay, which may have taken long enough for a newer node to write it.
 * One written between this read and the rewrite is lost to it, but stale in its place and its table marked, so the
 * newer node writes it again.
 */
private suspend fun SnapshotStore.keepsFrom(replayed: SnapshotRecord): Boolean {
    if (!replayed.incomplete) return false
    val stored = load(replayed.ref) ?: return true
    return stored.lacksLessThan(replayed) && stored.version >= replayed.version &&
        stored.stateRevision >= replayed.stateRevision
}
