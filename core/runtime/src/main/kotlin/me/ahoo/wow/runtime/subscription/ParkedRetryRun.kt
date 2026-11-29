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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate

/**
 * The retry of a parked aggregate in its lane, which [SubscriptionWorker.retry] queues there: it re-scans the
 * aggregate's entries from where it is parked, handles them in order, and resolves the ledger entry, or parks the
 * aggregate again from the entry that still fails. The park state is the worker's ([parking]), read and changed under
 * the worker's monitor ([lock]), as the worker's own paths do.
 */
internal class ParkedRetryRun(
    private val subscription: Subscription,
    private val source: EntrySource,
    private val ledger: FailureLedger,
    private val writes: ParkWrites,
    private val handling: EntryHandling,
    private val gaps: VersionGaps?,
    private val passesOver: (SourcedEntry) -> Boolean,
    /** Tells of a parking the run made anew, as a live park's: a replay's, which has no entry to repark. */
    private val tellParked: (ParkedAggregate) -> Unit,
    private val parking: ParkStates,
    private val lock: Any,
) {
    @Suppress("TooGenericExceptionCaught") // The failure goes to the caller of retry; the aggregate stays parked.
    internal suspend fun runRetry(ref: AggregateRef, item: LaneItem.Retry) {
        var parked = item.parked
        try {
            // A lower entry may have failed and been parked while this retry waited in the lane.
            ledger.parked(subscription.id, ref)?.takeIf { source.ordinalOf(it) < source.ordinalOf(parked) }?.let {
                parked = it
            }
            val scanned = try {
                source.retryEntries(parked).toList()
            } catch (gone: UnrecoverableException) {
                if (item.replay) {
                    notReplayed(ref, item, gone)
                    return
                }
                writes.unrecoverable(parked, gone)
                restoreParked(ref, item, parked)
                item.result.complete(false)
                return
            }
            // At every version, the entries run on from where they are expected, unless an operator accepts a gap.
            val walk = RetryWalk(scanned, parked, gaps != null, item.acceptGaps, subscription.name)
            var last: Long? = null
            for (entry in walk.entries) {
                val ordinal = source.ordinalOf(entry)
                if (last != null && ordinal <= last) {
                    // A copy the topic holds twice.
                    continue
                }
                val failure = retried(entry, walk)
                if (failure != null) {
                    // Still failing: the entries before this one are handled, so the aggregate stays parked from
                    // this one, with the new reason; a resolve that raced it leaves nothing to update.
                    val from = (failure as? VersionGapException)?.missing ?: entry.stream.version
                    val position = walk.positionFrom(entry, source::sourcePosition)
                    parked = parkedAgain(item, entry, failure, parked.partition, from, position)
                    if (last != null) {
                        // Copies of the entries handled here that the tail delivers later are skipped.
                        synchronized(lock) { parking.retried(ref, last) }
                    }
                    restoreParked(ref, item, parked)
                    item.result.complete(false)
                    return
                }
                last = ordinal
            }
            // In the partition read: an entry re-homed meanwhile stays parked, its entries there unhandled here. An
            // entry gone already, a replay's, is resolved.
            if (!writes.resolve(ref, parked.partition)) {
                restoreParked(ref, item, parked)
                item.result.complete(false)
                return
            }
            synchronized(lock) {
                parking.resolved(ref)
                parking.retried(ref, last)
            }
            item.result.complete(true)
        } catch (cancelled: CancellationException) {
            restoreParked(ref, item, parked)
            item.result.cancel(cancelled)
            throw cancelled
        } catch (failure: Exception) {
            restoreParked(ref, item, parked)
            item.result.completeExceptionally(failure)
        }
    }

    /**
     * Retries [entry]: what it failed with, the gap before it on [walk] or its handler's failure; null when it was
     * handled, or is one the subscription does not take or passes over.
     */
    private suspend fun retried(entry: SourcedEntry, walk: RetryWalk): Throwable? {
        walk.gapBefore(entry)?.let { return VersionGapException(it) }
        if (!subscription.takes(entry.stream) || passesOver(entry)) {
            return null
        }
        return handling.handle(entry).exceptionOrNull()
    }

    /** [entry] still fails: reparked from [from], or parked anew by a replay, which has no entry to repark. */
    private suspend fun parkedAgain(
        item: LaneItem.Retry,
        entry: SourcedEntry,
        failure: Throwable,
        partition: Int,
        from: Int,
        position: Long?,
    ): ParkedAggregate = if (item.replay) {
        // A parking an operator sees, retried and requested as any, told as a live park is: the console may show the
        // one before resolved.
        val (parked, changed) = writes.park(entry, failure, from)
        if (changed) tellParked(parked)
        parked
    } else {
        writes.repark(entry, failure, partition, from, position)
    }

    /** A replay of [ref]'s parking, resolved elsewhere, that the source cannot read again: nothing to replay. */
    private fun notReplayed(ref: AggregateRef, item: LaneItem.Retry, gone: UnrecoverableException) {
        synchronized(lock) { parking.resolved(ref) }
        logger.warn {
            "Subscription ${subscription.name} has no ledger entry of $ref any more: resolved elsewhere. It is not " +
                "replayed, since it cannot be read again (${gone.message}): the entries it held back are not handled."
        }
        item.result.complete(false)
    }

    private fun restoreParked(ref: AggregateRef, item: LaneItem.Retry, parked: ParkedAggregate) = synchronized(lock) {
        parking.parkedAgain(ref, item.result, source.ordinalOf(parked), parked)
    }
}

private val logger = KotlinLogging.logger {}
