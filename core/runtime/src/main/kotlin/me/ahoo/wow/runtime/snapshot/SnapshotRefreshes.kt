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
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.isUndecodable
import me.ahoo.wow.kernel.lacksLessThan
import me.ahoo.wow.kernel.misfitOf
import me.ahoo.wow.kernel.streamFrom
import me.ahoo.wow.runtime.health.currentReport
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The aggregates of [context] whose one snapshot is to be written again, since a load or a history read replayed the
 * log past it: the state gained a field at the same state revision, say, or the snapshot does not decode or go with the
 * log, and no commit wrote it since. The context's kernel offers them, before that replay ([discarded]); its
 * [SnapshotMaintenance] writes them ([refresh]), one at a time.
 *
 * A snapshot is a cache and the next load offers it again, so nothing here is kept: an aggregate that finds no room
 * among [capacity], or whose refresh fails, is dropped, and a stopped node forgets the rest. One that a replay does not
 * mend is remembered instead, as many as [capacity], and left alone until its row changes ([isUnfixable]). Nothing
 * limits how often another is written: while two releases run side by side each writes its own shape over the other's,
 * after loads that replayed anyway, and a limit would leave an older node's last write in place after the rollout. An
 * older node that leaves out a field of the events is the exception: it writes over no snapshot that lacks less
 * ([refresh]).
 *
 * After a refresh that fails, of a store that is down or a gate that refuses its replay, the next one waits
 * [failureBackoff], so those queued do not all press that store at once. The loop fails from its first failure until a
 * snapshot is written again ([me.ahoo.wow.runtime.health.LoopReport]); a log that does not replay is no failure of it.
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

    /** The aggregates whose snapshot no replay mends on this node, by the tag of the row found so ([isUnfixable]). */
    private val unfixable = LruMap<AggregateRef, SnapshotTag>(capacity)

    @Volatile
    private var loop: Job? = null

    /** Queues [ref], unless it is [held] or there is no room; it never waits, for a command's load calls it. */
    fun offer(ref: AggregateRef) {
        if (held.add(ref) && !queue.trySend(ref).isSuccess) {
            held.remove(ref)
        }
    }

    /**
     * What the context's kernel tells of each snapshot a read gave up: one rejected for a reason is counted by
     * [observer] ([SnapshotRejected]), named by its type's own store in [targets]; every one is offered ([offer]).
     */
    internal fun discarded(
        observer: Observer,
        targets: SnapshotTargets?,
    ): (AggregateRef, SnapshotRejected.Reason?) -> Unit = { ref, reason ->
        if (reason != null) {
            val store = targets?.placementOf(ref.type)?.store ?: SnapshotTargets.DEFAULT_STORE
            observer.observed(SnapshotRejected(ref.type, store, reason))
        }
        offer(ref)
    }

    /**
     * Whether a replay of [ref] was found not to mend its snapshot while that had [tag]: every load offers it, and each
     * refresh would replay the whole log for nothing.
     */
    internal fun isUnfixable(ref: AggregateRef, tag: SnapshotTag): Boolean = unfixable[ref] == tag

    /** Remembers that a replay of [ref] does not mend its snapshot of [tag] ([isUnfixable]), until that changes. */
    internal fun rememberUnfixable(ref: AggregateRef, tag: SnapshotTag) {
        unfixable[ref] = tag
    }

    /**
     * Runs [refresh] in [scope] for each aggregate offered, before this too, one after another until [stop]. It answers
     * whether it wrote the snapshot, rather than left it as it is.
     */
    internal fun start(scope: CoroutineScope, refresh: suspend (AggregateRef) -> Boolean) {
        loop = scope.launchLoop("snapshot refreshes of $context", onDemand = true) {
            if (!refreshed(queue.receive(), refresh)) {
                delay(failureBackoff)
            }
        }
    }

    /** Runs [refresh] of [ref], held no longer after it; false when it failed in a way that waiting may mend. */
    private suspend fun refreshed(ref: AggregateRef, refresh: suspend (AggregateRef) -> Boolean): Boolean {
        val action = "rewrite the snapshot of $ref"
        val report = currentReport(action)
        try {
            if (refresh(ref)) {
                report.succeeded()
            }
            return true
        } catch (cancelled: CancellationException) {
            // The loop's own stop goes on; a cancellation out of the refresh alone is a failure of it.
            currentCoroutineContext().ensureActive()
            report.failed(action, cancelled)
        } catch (failure: UnreplayableHistoryException) {
            // The aggregate's own data, no outage. The read that offered it may have asked for an earlier version only.
            if (logger.isDebugEnabled()) {
                logger.debug(FailureReasons.DEFAULT.forLog(failure)) {
                    "The snapshot of $ref is not written again: its log does not replay to its end, which fails every " +
                        "load of its latest state from the log too."
                }
            }
            return true
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the stores throw, the snapshot is offered again.
            failure: Exception,
        ) {
            report.failed(action, failure)
        } finally {
            held.remove(ref)
        }
        return false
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
 * Mends the snapshot of [ref], an aggregate of [model], when its type's own store still holds one that needs it, without
 * waiting for a commit. Gated on live model membership and re-reads the table claim from each store before writing.
 *
 * - One that a rewrite may have fit ([misfitOf]), that is of another history than its log's, or that does not decode is
 *   written again from the log, via tag compare-and-set. When the state replayed does not decode either, a row that only
 *   did not decode is left as it is, while one of another shape or history is still written: the queries read it. Either
 *   is then remembered by its tag, so that the loads that go on offering it have nothing replayed until it changes.
 * - One past the end of its log is marked stale, without a replay, and its table for the rebuild. No store lowers a
 *   version, so the rebuild parks it, once ([SnapshotRebuildLoop]), and it stays as it is, until the log reaches its
 *   version and the subscription checks it, or a later repair takes it back. One the rebuild parked is not marked again.
 * - One at a version its log lost, while the log goes on past it, is not past its end: the replay fails on the gap
 *   ([UnreplayableHistoryException]), and nothing is marked or written.
 *
 * Whether the one in the type's own store was written or marked.
 */
internal suspend fun SnapshotMaintenance.refresh(
    model: AggregateModel<*>,
    ref: AggregateRef,
    codec: EventCodec,
    gate: ReplayGate,
): Boolean {
    if (!membershipHeld || gate.pressed(ref.type)) return false
    val stored = mendable(model, ref, codec) ?: return false
    val stream = kernel.streamFrom(ref, stored.version)
        ?: return eachTarget(ref) { name, store -> markTargetAhead(name, store, ref, stored.version) }
    // A stream of a later version matches nothing: the replay meets the gap.
    val goesWithLog = codec.misfitOf(model, stored) == null && kernel.snapshotMatches(stored, stream)
    if (goesWithLog && !codec.isUndecodable(model, stored)) return false
    val record = gate.replay(ref) { records.recordOf(model, ref) } ?: return false
    val undecodable = codec.isUndecodable(model, record)
    if (undecodable && goesWithLog) {
        refreshes.rememberUnfixable(ref, stored.tag)
        return false
    }
    val written = eachTarget(ref) { _, store -> refreshTarget(store, ref, record) }
    if (written && undecodable) rememberWritten(ref, record)
    return written
}

/** Remembers the row of [record] just written in [ref]'s own store, which does not decode, unless another took its place. */
private suspend fun SnapshotMaintenance.rememberWritten(ref: AggregateRef, record: SnapshotRecord) {
    val row = targets.primaryOf(ref.type).load(ref) ?: return
    if (row.version == record.version && row.schemaFingerprint == record.schemaFingerprint) {
        refreshes.rememberUnfixable(ref, row.tag)
    }
}

/**
 * [ref]'s snapshot in its type's own store; null when there is none, or none this node may mend: its table is not
 * claimed for [model], a rewrite does not have it fit ([misfitOf]), or a replay was found not to mend it before.
 */
private suspend fun SnapshotMaintenance.mendable(
    model: AggregateModel<*>,
    ref: AggregateRef,
    codec: EventCodec,
): SnapshotRecord? {
    val store = targets.primaryOf(ref.type)
    claimedTable(store, ref) ?: return null
    return store.load(ref)?.takeUnless {
        refreshes.isUnfixable(ref, it.tag) || codec.misfitOf(model, it)?.rewritten == false
    }
}

/** The table of [ref]'s type in [store], when it is claimed for this node's model and not removed. */
private suspend fun SnapshotMaintenance.claimedTable(store: SnapshotStore, ref: AggregateRef): SnapshotTable? =
    store.rebuilds.table(ref.type)?.takeIf { !it.removed && matchesModel(ref.type, it) }

/**
 * Runs [mend] for each store that keeps [ref]'s snapshot, by its name, its type's own last: a load looks at that one
 * alone, so what fails before it is offered again. Whether [mend] did so there; false once the model membership is lost.
 */
private suspend fun SnapshotMaintenance.eachTarget(
    ref: AggregateRef,
    mend: suspend (name: String, store: SnapshotStore) -> Boolean,
): Boolean {
    val placement = targets.placementOf(ref.type)
    var primaryMended = false
    for (name in placement.targets.asReversed()) {
        if (!membershipHeld) return false
        val mended = mend(name, targets.stores.getValue(name))
        if (name == placement.store) {
            primaryMended = mended
        }
    }
    return primaryMended
}

/**
 * Marks [ref]'s snapshot in [store], named [name], stale when it is past the log's end too, as one of version [ahead] is,
 * then its table for the rebuild. A row marked before is not marked again, but its table is when the mark between the
 * two failed: it is not rebuilding, and the rebuild did not park the row.
 */
private suspend fun SnapshotMaintenance.markTargetAhead(
    name: String,
    store: SnapshotStore,
    ref: AggregateRef,
    ahead: Int,
): Boolean {
    val table = claimedTable(store, ref) ?: return false
    val current = store.load(ref) ?: return false
    if (current.tag.epoch > table.epoch) return false
    if (current.staleVersion != null) {
        if (table.rebuilding || skips[name]?.parked(ref) == true) return false
    } else {
        if (current.version != ahead && kernel.streamFrom(ref, current.version) != null) return false
        if (!store.rebuilds.markStale(ref)) return false
    }
    SnapshotTableMarks.markTable(store.rebuilds, ref.type, table)
    return true
}

private suspend fun SnapshotMaintenance.refreshTarget(
    store: SnapshotStore,
    ref: AggregateRef,
    record: SnapshotRecord,
): Boolean {
    val table = claimedTable(store, ref) ?: return false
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
