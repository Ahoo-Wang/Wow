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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate

/**
 * The retry of a parked aggregate in its lane, which [SubscriptionWorker.retry] queues there: it streams the
 * aggregate's entries from where it is parked, handles them in order without materializing the whole history
 * ([RetryWalk]), and resolves the ledger entry, or parks the aggregate again from the entry that still fails. The park
 * state is the worker's ([parking]), read and changed under the worker's monitor ([lock]), as the worker's own paths
 * do.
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
    internal suspend fun runRetry(ref: AggregateRef, item: LaneItem.Retry, lane: AttemptSlot) {
        var parked = item.parked
        try {
            parked = currentEntry(ref, item) ?: return
            // At every version, the entries stream on from where they are expected, unless an operator accepts a gap.
            val walk = RetryWalk(parked, source, gaps != null, item.acceptGaps, subscription.name)
            // After an unrecorded entry (nothing written to the log), move the parked position past it before running
            // the next entry so a crash before resolve cannot replay it behind a later commit (#7816).
            var unrecorded = false
            val stopped = try {
                walk.run(source.retryEntries(parked)) { entry ->
                    if (!subscription.takes(entry.stream) || passesOver(entry)) {
                        return@run null
                    }
                    if (unrecorded) {
                        if (!item.replay) {
                            parked = writes.advance(parked, entry)
                        }
                        unrecorded = false
                    }
                    val handled = handling.handle(entry, lane)
                    if (handled.getOrNull()?.unrecorded == true) {
                        unrecorded = true
                    }
                    handled.exceptionOrNull()
                }
            } catch (gone: UnrecoverableException) {
                if (item.replay) {
                    notReplayed(ref, item, gone)
                    return
                }
                restoreParked(ref, item, writes.unrecoverable(parked, gone))
                item.result.complete(RetryOutcome.PARKED)
                return
            }
            val last = walk.last
            if (stopped != null) {
                parked = finishStopped(ref, item, parked, stopped, last)
                return
            }
            // In the partition read, and the parking it ran from: an entry re-homed meanwhile stays parked, its entries
            // there unhandled here, and so does one another writer parked the aggregate by while it ran (#8834). An
            // entry gone already, a replay's, is resolved.
            val standing = writes.resolve(parked)
            if (standing != null) {
                restoreParked(ref, item, standing.inPartitionOf(parked))
                item.result.complete(RetryOutcome.PARKED)
                return
            }
            synchronized(lock) {
                parking.resolved(ref)
                parking.retried(ref, last)
            }
            item.result.complete(RetryOutcome.RESOLVED)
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
     * Confirms the entry [item] is about to run against before invoking the handler. When [item] names a parking
     * ([LaneItem.Retry.failedAt]), a disappeared or replaced entry finishes the item with [RetryOutcome.NOT_PARKED] or
     * [RetryOutcome.STALE] (#8996). An unnamed run picks up any newer parking landed while it waited in the lane
     * (#8834).
     */
    private suspend fun currentEntry(ref: AggregateRef, item: LaneItem.Retry): ParkedAggregate? {
        val named = item.failedAt
        val current = ledger.parked(subscription.id, ref)
        if (named != null) {
            if (current == null) {
                synchronized(lock) { parking.resolved(ref) }
                item.result.complete(RetryOutcome.NOT_PARKED)
                return null
            }
            if (current.failedAt != named) {
                restoreParked(ref, item, current.inPartitionOf(item.parked))
                item.result.complete(RetryOutcome.STALE)
                return null
            }
        } else if (current != null && parkedSince(current, item.parked)) {
            return current
        }
        return item.parked
    }

    /**
     * Persists a retry or replay that stopped at [stopped], restores its parked state, completes [item], and emits
     * a live-park notice after state restoration when a replay created a new parking (#8119).
     */
    private suspend fun finishStopped(
        ref: AggregateRef,
        item: LaneItem.Retry,
        parked: ParkedAggregate,
        stopped: RetryStopped,
        last: Long?,
    ): ParkedAggregate {
        val from = (stopped.failure as? VersionGapException)?.missing ?: stopped.entry.stream.version
        synchronized(lock) {
            // Copies of the entries handled here that the tail delivers later are skipped.
            parking.retried(ref, last)
            if (item.replay) {
                // Once the new parking is visible in the ledger, a retry starts its own run (#8119).
                parking.stopping(ref)
            }
        }
        val (reparked, notify) = parkedAgain(item, stopped, parked, from)
        restoreParked(ref, item, reparked)
        item.result.complete(RetryOutcome.PARKED)
        if (notify) {
            tellParked(reparked)
        }
        return reparked
    }

    /**
     * [stopped]'s entry still fails: reparked from [from] in place of [parked], or parked anew by a replay, which has no
     * entry to repark. Returns the entry that parks the aggregate now (another writer's, when it parked the aggregate
     * anew while the retry ran) and whether a live-park notice should be emitted after the state is restored (#8119).
     */
    private suspend fun parkedAgain(
        item: LaneItem.Retry,
        stopped: RetryStopped,
        parked: ParkedAggregate,
        from: Int,
    ): Pair<ParkedAggregate, Boolean> = if (item.replay) {
        // A parking an operator sees, retried and requested as any, told as a live park is: the console may show the
        // one before resolved. Preserve `position` (`stopped.position`) so a state-topic replay keeps the lowest
        // unhandled offset across buffered window entries (#8230).
        writes.park(stopped.entry, stopped.failure, from, stopped.position)
    } else {
        writes.repark(stopped.entry, stopped.failure, parked.partition, parked.failedAt, from, stopped.position) to false
    }

    /** A replay of [ref]'s parking, resolved elsewhere, that the source cannot read again: nothing to replay. */
    private fun notReplayed(ref: AggregateRef, item: LaneItem.Retry, gone: UnrecoverableException) {
        synchronized(lock) { parking.resolved(ref) }
        logger.warn {
            "Subscription ${subscription.name} has no ledger entry of $ref any more: resolved elsewhere. It is not " +
                "replayed, since it cannot be read again (${gone.message}): the entries it held back are not handled."
        }
        item.result.complete(RetryOutcome.PARKED)
    }

    /**
     * Whether [stored], read as the run starts, is a parking made since [parked] was read: from a lower entry, or in its
     * place at another failure time. Its rejections read before now are of what this run handles again.
     */
    private fun parkedSince(stored: ParkedAggregate, parked: ParkedAggregate): Boolean {
        val ordinal = source.ordinalOf(stored)
        val read = source.ordinalOf(parked)
        return ordinal < read ||
            ordinal == read && stored.partition == parked.partition && stored.failedAt != parked.failedAt
    }

    /** This entry when it stands in [parked]'s partition (parked anew by another writer); [parked] when re-homed. */
    private fun ParkedAggregate.inPartitionOf(parked: ParkedAggregate): ParkedAggregate =
        if (partition == parked.partition) this else parked

    private fun restoreParked(ref: AggregateRef, item: LaneItem.Retry, parked: ParkedAggregate) = synchronized(lock) {
        parking.parkedAgain(ref, item.result, source.ordinalOf(parked), parked)
    }
}

private val logger = KotlinLogging.logger {}
