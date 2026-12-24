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
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.misfitOf
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.ReplayGate
import java.util.concurrent.ConcurrentHashMap

/**
 * The aggregates of [context] whose one snapshot is to be written again, since a load or a history read replayed the
 * log past it: the state gained a field at the same state revision, say, and no commit wrote the snapshot since. The
 * context's kernel offers them, before that replay; its [SnapshotMaintenance] writes them ([refresh]), one at a time.
 *
 * A snapshot is a cache and the next load offers it again, so nothing here is kept: an aggregate that finds no room
 * among [capacity], or whose refresh fails, is dropped, and a stopped node forgets the rest. Nothing limits how often
 * one aggregate is written: while two releases run side by side each writes its own shape over the other's, after loads
 * that replayed anyway, and a limit would leave an older node's last write in place after the rollout.
 */
@InternalWowApi
class SnapshotRefreshes(private val context: String, capacity: Int = CAPACITY) {
    /** The aggregates queued or being written: a load meanwhile adds no second refresh. */
    private val held: MutableSet<AggregateRef> = ConcurrentHashMap.newKeySet()

    /** One handed to the loop just as [stop] cancels it is lost, and held no longer, so it may be offered again. */
    private val queue = Channel<AggregateRef>(capacity, onUndeliveredElement = { held.remove(it) })

    @Volatile
    private var loop: Job? = null

    /** Queues [ref], unless it is [held] or there is no room; it never waits, for a command's load calls it. */
    fun offer(ref: AggregateRef) {
        if (held.add(ref) && !queue.trySend(ref).isSuccess) {
            held.remove(ref)
        }
    }

    /** Runs [refresh] in [scope] for each aggregate offered, before this too, one after another until [stop]. */
    internal fun start(scope: CoroutineScope, refresh: suspend (AggregateRef) -> Unit) {
        loop = scope.launchLoop("snapshot refreshes of $context") {
            val ref = queue.receive()
            try {
                refresh(ref)
            } catch (cancelled: CancellationException) {
                // The loop's own stop goes on; a cancellation out of the refresh alone is a failure of it.
                currentCoroutineContext().ensureActive()
                logger.warn(cancelled) { "Writing the snapshot of $ref again was cancelled; the next load asks again." }
            } catch (failure: UnreplayableHistoryException) {
                // The load that asked for it failed the same way, and said so.
                logger.debug(failure) { "The snapshot of $ref is not written again: its history does not replay." }
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever the stores throw, the snapshot stays as it was.
                failure: Exception,
            ) {
                logger.warn(failure) { "Writing the snapshot of $ref again failed; the next load asks again." }
            } finally {
                held.remove(ref)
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

        private val logger = KotlinLogging.logger {}
    }
}

/**
 * Writes the snapshot of [ref], an aggregate of [model], again from its log ([SnapshotMaintenance.rebuild]), its replay
 * under [gate], when its type's own store still holds one that this node goes on from once it is written again
 * ([misfitOf]): a commit, another node or the snapshot subscription may have written it meanwhile.
 *
 * Only while the store's table, as this node last saw it, is claimed at the node's state revision: a rollout's or a
 * rollback's rebuild writes the snapshots of another one, and a removed table or a store without a rebuild control plane
 * takes no rewrite.
 */
internal suspend fun SnapshotMaintenance.refresh(
    model: AggregateModel<*>,
    ref: AggregateRef,
    codec: EventCodec,
    gate: ReplayGate,
) {
    val table = tables()[targets.placementOf(ref.type).store to ref.type] ?: return
    if (table.removed || table.revision != model.stateRevision) return
    val stored = targets.primaryOf(ref.type).load(ref) ?: return
    if (codec.misfitOf(model, stored)?.rewritten == true) {
        gate.replay(ref) { rebuild(ref) }
    }
}
