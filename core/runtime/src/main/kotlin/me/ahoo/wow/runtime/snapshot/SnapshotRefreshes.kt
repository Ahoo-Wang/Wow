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
 * that a rewrite may help ([misfitOf]). Gated on live model membership and re-reads the table claim from each store
 * before rewriting via tag compare-and-set.
 */
internal suspend fun SnapshotMaintenance.refresh(
    model: AggregateModel<*>,
    ref: AggregateRef,
    codec: EventCodec,
    gate: ReplayGate,
): Boolean {
    if (!membershipHeld || gate.pressed(ref.type)) return false
    val placement = targets.placementOf(ref.type)
    if (!needsPrimaryRefresh(model, ref, codec)) return false
    val record = gate.replay(ref) { records.recordOf(model, ref) } ?: return false
    var primaryWritten = false
    for (name in placement.targets.asReversed()) {
        if (!membershipHeld) return false
        val written = refreshTarget(name, ref, record)
        if (name == placement.store) {
            primaryWritten = written
        }
    }
    return primaryWritten
}

private suspend fun SnapshotMaintenance.needsPrimaryRefresh(
    model: AggregateModel<*>,
    ref: AggregateRef,
    codec: EventCodec,
): Boolean {
    val primaryStore = targets.primaryOf(ref.type)
    val primaryTable = primaryStore.rebuilds.table(ref.type) ?: return false
    if (primaryTable.removed || !matchesModel(ref.type, primaryTable)) return false
    val stored = primaryStore.load(ref) ?: return false
    return codec.misfitOf(model, stored)?.rewritten == true
}

private suspend fun SnapshotMaintenance.refreshTarget(
    name: String,
    ref: AggregateRef,
    record: SnapshotRecord,
): Boolean {
    val store = targets.stores.getValue(name)
    val table = store.rebuilds.table(ref.type) ?: return false
    if (table.removed || !matchesModel(ref.type, table)) return false
    val current = store.load(ref) ?: return false
    if (record.incomplete && keepsFrom(current, record)) return false
    if (current.tag.epoch > table.epoch) return false
    val written = store.rebuilds.rewrite(record.copyWith(epoch = table.epoch), current.tag)
    if (written && record.incomplete) {
        SnapshotTableMarks.markTable(store.rebuilds, ref.type, table)
    }
    return written
}

/** Whether [stored] stays instead of [replayed] (incomplete): lacks less at a version and state revision no lower. */
private fun keepsFrom(stored: SnapshotRecord, replayed: SnapshotRecord): Boolean =
    stored.lacksLessThan(replayed) && stored.version >= replayed.version &&
        stored.stateRevision >= replayed.stateRevision
