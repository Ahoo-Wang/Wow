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
import me.ahoo.wow.runtime.subscription.AggregateLanes.Lane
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
    /** Waits for the stored checkpoint to pass an unrecorded entry before running the next (#8967). */
    private val awaitUnrecorded: suspend (AggregateRef, Lane<LaneItem>, Long, SourcedEntry) -> Unit,
    /** Completes live copies already queued in the lane up to an unrecorded entry before returning to hold (#8967). */
    private val drainRetried: (Lane<LaneItem>, Long, Long) -> List<SourcedEntry>,
    /** Signals wait hops of drained skipped live entries outside the monitor (#8967). */
    private val signalSkipped: (List<SourcedEntry>) -> Unit,
    /** Records the highest ordinal handled by a retry on a repeating source so later duplicates stay skipped (#8426). */
    private val rememberRetried: (AggregateRef, Long) -> Unit,
    /** What the worker holds back, released when a parking that is gone cannot be replayed (#10760). */
    private val heldEntries: HeldEntries,
    private val parking: ParkStates,
    private val lock: Any,
) {
    /**
     * Runs [item] in [ref]'s [lane], returning the sequence of a trailing unrecorded entry whose lane must wait for
     * the stored checkpoint to pass before handling a later live entry (#8967), else null.
     */
    @Suppress("TooGenericExceptionCaught") // The failure goes to the caller of retry; the aggregate stays parked.
    internal suspend fun runRetry(ref: AggregateRef, item: LaneItem.Retry, lane: Lane<LaneItem>): Long? {
        val pass = Pass(ref, item, lane)
        try {
            pass.parked = currentEntry(ref, item, pass) ?: return null
            pass.startOrdinal = source.ordinalOf(pass.parked)
            // At every version, the entries stream on from where they are expected, unless an operator accepts a gap.
            val walk = RetryWalk(pass.parked, source, gaps != null, item.acceptGaps, subscription.name)
            val stopped = try {
                var stoppedAt = walk.run(source.retryEntries(pass.parked), pass::step)
                // Reads on past the entries of the aggregate held while it ran until it holds none past them (#9782).
                while (stoppedAt == null && readsOn(ref, item, walk.retried)) {
                    val through = walk.retried?.ordinal
                    stoppedAt = walk.run(source.retryEntries(pass.readOnFrom()), pass::step)
                    if (stoppedAt == null && walk.retried?.ordinal == through) {
                        return heldUnread(ref, item, pass.parked)
                    }
                }
                // And past those another worker of the partition held back behind the parking meanwhile (#10760).
                while (stoppedAt == null && !pass.resolved()) {
                    stoppedAt = walk.run(source.retryEntries(pass.readOnFrom()), pass::step)
                }
                stoppedAt
            } catch (gone: UnrecoverableException) {
                if (item.replay) {
                    notReplayed(ref, item, gone)
                    return null
                }
                restoreParked(ref, item, writes.unrecoverable(pass.parked, gone))
                item.result.complete(RetryOutcome.PARKED)
                return null
            }
            val retried = walk.retried
            if (stopped != null) {
                pass.parked = finishStopped(ref, item, pass.parked, stopped, retried)
                return null
            }
            return finishResolved(pass, retried)
        } catch (cancelled: CancellationException) {
            restoreParked(ref, item, pass.parked)
            // The lane was cancelled by a stop: the retry answers as stopped here, the aggregate still parked, so its
            // caller leaves the request for the partition's next owner (#9783).
            item.result.complete(RetryOutcome.NOT_HERE)
            throw cancelled
        } catch (failure: Exception) {
            restoreParked(ref, item, pass.parked)
            item.result.completeExceptionally(failure)
            return null
        }
    }

    /** One retry's walk over its aggregate's entries in [lane]: where it is parked from, and where it has come to. */
    private inner class Pass(val ref: AggregateRef, val item: LaneItem.Retry, val lane: Lane<LaneItem>) {
        /** The parking it runs from, moved past an unrecorded entry as it goes. */
        var parked: ParkedAggregate = item.parked

        /** The ordinal of the parking it started from. */
        var startOrdinal: Long = 0

        /** The last entry it handled, when that entry ended unrecorded (nothing written to the log). */
        var unrecorded: SourcedEntry? = null

        /** The revision the ledger held the parking at before the source was last read; null when it held none. */
        var revision: Long? = null

        /** The parking [resolved] took off, as the ledger held it; the retry's own when it held none (a replay's). */
        var removed: ParkedAggregate? = null

        /** Another parking of the aggregate, which stands though this one is retried ([ParkWrites.resolve]). */
        var standing: ParkedAggregate? = null

        /** The last entry it read. */
        private var last: SourcedEntry? = null

        /**
         * Takes the parking off the ledger, every entry read being handled. False when the ledger holds it at another
         * revision than before that read: an entry may be held back behind it since ([ParkWrites.holds]), which no one
         * handles once it is gone, so the retry reads on and tries again.
         */
        suspend fun resolved(): Boolean {
            val left = writes.resolve(parked, revision) { removed = it }
            if (left != null && left.partition == parked.partition && left.failedAt == parked.failedAt) {
                revision = left.revision
                return false
            }
            standing = left
            return true
        }

        /**
         * Handles [entry], or passes over one the subscription does not take. After an unrecorded entry, waits for the
         * stored checkpoint to pass it and moves the parked position past it before running the next entry, so a crash
         * before or after resolve cannot replay it behind a later commit (#7816, #8967).
         */
        suspend fun step(entry: SourcedEntry): Throwable? {
            last = entry
            if (!subscription.takes(entry.stream) || passesOver(entry)) {
                return null
            }
            unrecorded?.let { pending ->
                awaitUnrecorded(ref, lane, startOrdinal, pending)
                if (!item.replay) {
                    parked = writes.advance(parked, entry)
                }
                unrecorded = null
            }
            val handled = handling.handle(entry, lane, replayed = true)
            if (handled.getOrNull()?.unrecorded == true) {
                unrecorded = entry
            }
            return handled.exceptionOrNull()
        }

        /** Where it reads on from (#9782): the last entry it read, which the walk passes over as a copy. */
        fun readOnFrom(): ParkedAggregate = last?.let {
            parked.copyWith(fromVersion = it.stream.version, fromPosition = source.sourcePosition(it))
        } ?: parked
    }

    /**
     * Ends [pass], every entry handled and its parking [Pass.resolved]: restores a standing parking left by another
     * writer (#8834), or clears the park state and drains queued copies through the trailing unrecorded entry before
     * returning its sequence to hold the lane (#8967).
     */
    private fun finishResolved(pass: Pass, retried: RetryWalk.Retried?): Long? {
        val ref = pass.ref
        // In the partition read, and the parking it ran from: an entry re-homed meanwhile stays parked, its entries
        // there unhandled here, and so does one another writer parked the aggregate by while it ran (#8834).
        pass.standing?.let {
            restoreParked(ref, pass.item, it.inPartitionOf(pass.parked))
            pass.item.result.complete(RetryOutcome.PARKED)
            return null
        }
        val signaled = synchronized(lock) {
            // As the ledger held it, for the marks ([ResolutionMarks]).
            parking.resolved(ref, pass.removed ?: pass.parked)
            retried?.let {
                parking.retried(ref, it.ordinal, it.sequence)
                rememberRetried(ref, it.ordinal)
            }
            pass.unrecorded?.let { drainRetried(pass.lane, Long.MIN_VALUE, source.ordinalOf(it)) }.orEmpty()
        }
        signalSkipped(signaled)
        pass.item.result.complete(RetryOutcome.RESOLVED)
        return pass.unrecorded?.position?.sequence
    }

    /**
     * Confirms the entry [item] is about to run against before invoking the handler. When [item] names a parking
     * ([LaneItem.Retry.failedAt]), a disappeared or replaced entry finishes the item with [RetryOutcome.NOT_PARKED] or
     * [RetryOutcome.STALE] (#8996). An unnamed run picks up any newer parking landed while it waited in the lane
     * (#8834). A disappeared entry this worker held entries back by is replayed, named or not, as one found gone a read
     * earlier is (#10760).
     */
    private suspend fun currentEntry(ref: AggregateRef, item: LaneItem.Retry, pass: Pass): ParkedAggregate? {
        val named = item.failedAt
        val current = ledger.parked(subscription.id, ref)
        pass.revision = current?.revision
        if (current == null && !item.replay) {
            if (named != null && !item.held) {
                synchronized(lock) {
                    parking.resolved(ref)
                    heldEntries.releaseLocked(ref)
                }
                item.result.complete(RetryOutcome.NOT_PARKED)
                return null
            }
            item.replay = true
            logger.warn {
                "Subscription ${subscription.name} has no ledger entry of $ref any more: resolved elsewhere. It is " +
                    "replayed from version ${item.parked.fromVersion}, with the entries it held back."
            }
        }
        if (named != null && current != null && current.failedAt != named) {
            restoreParked(ref, item, current.inPartitionOf(item.parked))
            item.result.complete(RetryOutcome.STALE)
            return null
        }
        val runsFrom = if (named == null && current != null && parkedSince(current, item.parked)) current else item.parked
        // While a ledger entry parks the aggregate, its new entries from there on, which the walk reads, are held until
        // the retry reads on to them (#9782). A replay holds nothing.
        if (current != null && !item.replay) {
            val from = maxOf(source.ordinalOf(current), source.ordinalOf(runsFrom))
            synchronized(lock) { parking.holding(ref, item.result, from) }
        }
        return runsFrom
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
        retried: RetryWalk.Retried?,
    ): ParkedAggregate {
        val from = (stopped.failure as? VersionGapException)?.missing ?: stopped.entry.stream.version
        synchronized(lock) {
            // Copies of the entries handled here that the tail delivers later are skipped.
            retried?.let {
                parking.retried(ref, it.ordinal, it.sequence)
                rememberRetried(ref, it.ordinal)
            }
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
        synchronized(lock) {
            parking.resolved(ref)
            heldEntries.releaseLocked(ref)
        }
        logger.warn {
            "Subscription ${subscription.name} has no ledger entry of $ref any more: resolved elsewhere. It is not " +
                "replayed, since it cannot be read again (${gone.message}): the entries it held back before are not " +
                "handled."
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

    /** Whether the retry of [item], having handled through [retried], reads on to entries it held ([ParkStates.readsOn]). */
    private fun readsOn(ref: AggregateRef, item: LaneItem.Retry, retried: RetryWalk.Retried?): Boolean =
        synchronized(lock) { parking.readsOn(ref, item.result, retried?.ordinal) }

    /**
     * A read on found nothing past what the retry handled, though it held an entry past it: the aggregate stays parked
     * by [parked], which still parks what was held, and the next retry reads it from there.
     */
    private fun heldUnread(ref: AggregateRef, item: LaneItem.Retry, parked: ParkedAggregate): Long? {
        logger.warn {
            "Subscription ${subscription.name} keeps $ref parked: its retry read nothing past the entries it handled, " +
                "though it held a later one."
        }
        restoreParked(ref, item, parked)
        item.result.complete(RetryOutcome.PARKED)
        return null
    }

    private fun restoreParked(ref: AggregateRef, item: LaneItem.Retry, parked: ParkedAggregate) = synchronized(lock) {
        parking.parkedAgain(ref, item.result, source.ordinalOf(parked), parked)
    }
}

private val logger = KotlinLogging.logger {}
