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
import me.ahoo.wow.spi.ledger.SkippedRange
import me.ahoo.wow.spi.ledger.tokenInPartition

/**
 * The retry of a parked aggregate in its lane, which [SubscriptionWorker.retry] queues there: it streams the
 * aggregate's entries from where it is parked, handles them in order without materializing the whole history
 * ([RetryWalk]), does what the subscription does after them ([Subscription.afterRetry]), and resolves the ledger entry,
 * or parks the aggregate again from the entry that still fails. The park state is the worker's ([parking]), read and
 * changed under the worker's monitor ([lock]), as the worker's own paths do.
 *
 * What an operator skipped of the aggregate before ([ParkedAggregate.skipped]) it passes over as it reads, and leaves
 * in the ledger as it ends (#10763): a parking may stand below it, since a rejection of an earlier version comes late.
 *
 * An automatic retry ([LaneItem.Retry.leasedUntil]) is counted in the ledger just before its handler first runs, the
 * partition's pause and throttle passed and, for a sink's, room for its record had ([RecordBudget]), not when it is
 * queued: one whose source cannot be read, or that a stop cancels before that, a wait for any of these included, spends
 * none of the entry's retries, and one whose lease is gone handles nothing (#10767). One that ends with no handler run,
 * at a gap or since the source dropped its entries, is counted as it ends.
 *
 * What a saga sends to other contexts as the entry it is parked at is handled again, the parking awaits the receipts of
 * from before it is sent, and goes on doing so as an entry that parks nothing once the retry ends it: a rejection that
 * comes then, on whichever node, parks the aggregate again with the retries it had.
 */
internal class ParkedRetryRun(
    private val subscription: Subscription,
    private val source: EntrySource,
    private val ledger: FailureLedger,
    private val writes: ParkWrites,
    private val handling: EntryHandling,
    private val gaps: VersionGaps?,
    private val passesOver: (SourcedEntry) -> Boolean,
    /** Tells of where a replay parked its aggregate, as a live park's: the console may show the parking resolved. */
    private val tellParked: (ParkedAggregate) -> Unit,
    /** Told of each parking a retry took off, before the retry is answered; what fails there is its own to handle. */
    private val onResolved: suspend (ParkedAggregate) -> Unit,
    /** Waits for the stored checkpoint to pass an unrecorded entry before running the next (#8967). */
    private val awaitUnrecorded: suspend (AggregateRef, Lane<LaneItem>, Long, SourcedEntry) -> Unit,
    /** Completes live copies already queued in the lane up to an unrecorded entry before returning to hold (#8967). */
    private val drainRetried: (Lane<LaneItem>, Long, Long) -> Unit,
    /** Signals wait hops for entries this retry handles, passes over, or stops at (#10766). */
    private val hops: WaitHops,
    /** Records the highest ordinal handled by a retry on a repeating source so later duplicates stay skipped (#8426). */
    private val rememberRetried: (AggregateRef, Long) -> Unit,
    /** What the worker holds back, released when a retry's parking is gone that the worker did not hold (#10760). */
    private val heldEntries: HeldEntries,
    /** What a skip left of a parking the ledger holds no more (#10877). */
    private val places: ParkedPlaces,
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
        val handled = try {
            currentEntry(pass) ?: return null
            val walk = pass.walk()
            val stopped = try {
                var stoppedAt = read(pass, walk, pass.parked)
                // Reads on past the entries of the aggregate held while it ran until it holds none past them (#9782).
                while (stoppedAt == null && readsOn(ref, item, walk.retried)) {
                    val through = walk.retried?.ordinal
                    stoppedAt = read(pass, walk, pass.readOnFrom())
                    if (stoppedAt == null && walk.retried?.ordinal == through) {
                        if (!source.holdsHistory) return heldUnread(ref, item, pass.named())
                        stoppedAt = walk.endedEarly()
                    }
                }
                stoppedAt ?: resolve(pass, walk)
            } catch (gone: UnrecoverableException) {
                sourceGone(pass, gone)
                return null
            }
            val retried = walk.retried
            if (stopped != null) {
                handleStopped(pass, pass.endedAt(stopped), retried)
                return null
            }
            retried
        } catch (cancelled: CancellationException) {
            restoreParked(ref, item, pass.parked, unchanged = pass.parked === item.parked)
            // The lane was cancelled by a stop: the retry answers as stopped here, the aggregate still parked, so its
            // caller leaves the request for the partition's next owner (#9783).
            item.result.complete(RetryOutcome.NOT_HERE)
            throw cancelled
        } catch (failure: Exception) {
            restoreParked(ref, item, pass.parked, unchanged = pass.parked === item.parked)
            item.result.completeExceptionally(failure)
            return null
        }
        // Past the catches above: the ledger holds the parking no more, so nothing from here on parks it here again.
        return finishResolved(pass, handled)
    }

    /**
     * One read of [pass]'s entries, from [from] on, through [walk]. Where that stopped: also where the log ended before
     * an entry the parking held back or covers, or before the one it is parked from.
     */
    private suspend fun read(pass: Pass, walk: RetryWalk, from: ParkedAggregate): RetryStopped? =
        walk.run(source.retryEntries(from), pass::step)
            ?: walk.endedBefore(pass.heldThrough, pass.covered.maxOrNull() ?: 0)

    /**
     * Does what comes after the entries [walk] read, then takes [pass]'s parking off, reading on past those another
     * worker of the partition held back behind it meanwhile (#10760). Where that stopped, null once it is taken off.
     */
    private suspend fun resolve(pass: Pass, walk: RetryWalk): RetryStopped? {
        var stoppedAt = pass.ended()
        while (stoppedAt == null && !pass.resolved()) {
            stoppedAt = read(pass, walk, pass.readOnFrom()) ?: pass.ended()
        }
        return stoppedAt
    }

    private suspend fun handleStopped(pass: Pass, stopped: RetryStopped, retried: RetryWalk.Retried?) {
        // Stopped at a gap with no handler run, it is a retry made as well: a gap no retry closes exhausts them.
        if (stopped.failure is LeaseLostException || !pass.countsUnhandled()) {
            leaseLost(pass)
            return
        }
        finishStopped(pass, stopped, retried)
    }

    /**
     * The source does not hold what [pass] is parked from any more ([gone]): the aggregate can only be skipped from now
     * on ([ParkWrites.unrecoverable]). It is a retry made as well, so the last one is told as exhausted; one whose
     * lease is gone leaves the entry to its owner now.
     */
    private suspend fun sourceGone(pass: Pass, gone: UnrecoverableException) {
        if (!pass.countsUnhandled()) {
            leaseLost(pass)
            return
        }
        val skipOnly = writes.unrecoverable(pass.named(), gone).also { pass.parked = it }
        restoreParked(pass.ref, pass.item, skipOnly)
        pass.item.result.complete(RetryOutcome.PARKED)
    }

    /** One retry's walk over its aggregate's entries in [lane]: where it is parked from, and where it has come to. */
    private inner class Pass(val ref: AggregateRef, val item: LaneItem.Retry, val lane: Lane<LaneItem>) {
        /** The parking it runs from, moved past an unrecorded entry as it goes. Read under the worker's monitor too. */
        @Volatile
        var parked: ParkedAggregate = item.parked

        /** The ordinal of the parking it started from. */
        var startOrdinal: Long = 0

        /** Whether the entry at [startOrdinal] is to be handled: not a skipped one, parked at since the log lost it. */
        var startOwed = true

        /** What an operator skipped of the aggregate before, which it passes over; null for nothing. */
        var skipped: SkippedRange? = null

        /**
         * Later versions of this log aggregate whose rejections were absorbed into this parking
         * ([me.ahoo.wow.spi.ledger.AwaitedReceipts.coveredVersions]): a skipped range must not pass over them.
         */
        var covered: Set<Int> = emptySet()

        /**
         * The versions of this log aggregate an operator skipped a parking from
         * ([me.ahoo.wow.spi.ledger.AwaitedReceipts.skippedVersions]): [skipped] may end before one the log had lost by
         * then, whose sequence nobody knew. Empty for a topic, as [covered] is.
         */
        var skippedVersions: Set<Int> = emptySet()

        /** The sequence the parking held back through before the last read, in the ledger or here; 0 for none. */
        var heldThrough = 0L

        /** The last entry it handled, when that entry ended unrecorded (nothing written to the log). */
        var unrecorded: SourcedEntry? = null

        /** The revision the ledger held the parking at before the source was last read. */
        var revision = 0L

        /** The automatic retries the ledger counts of the parking, this one among them once [starts] counted it. */
        var retries = item.parked.retries

        /** The parking [resolved] took off, as the ledger held it; null when it held none any more. */
        var removed: ParkedAggregate? = null

        /** Another parking of the aggregate, which stands though this one is retried ([ParkWrites.resolve]). */
        var standing: ParkedAggregate? = null

        /** The last entry it read, handled or passed over. */
        private var last: SourcedEntry? = null

        /** The last entry it handled, never one it [passes] over. */
        private var lastHandled: SourcedEntry? = null

        /** Whether it handled an entry since [ended] did what comes after them. */
        private var owing = false

        /** Whether [starts] counted this retry in the ledger. */
        private var counted = false

        /**
         * The lease [starts] is still to spend: null once it did, and for an operator's retry and a replay, which spend
         * none of the entry's retries.
         */
        private val unspent: Long? get() = item.leasedUntil.takeUnless { counted || item.replay }

        /** At every version, the entries stream on from where they are expected, unless an operator accepts a gap. */
        fun walk() = RetryWalk(parked, source, gaps != null, item.acceptGaps, subscription.name, ::passes, ::owes)

        /**
         * Whether the handler may run, asked right before it does ([EntryHandling.handle]). An automatic retry spends
         * its lease the first time ([ParkWrites.countRetry]); false when the lease is gone, so of two owners one alone
         * runs the handler. Any other retry may always.
         *
         * [revision] moves past the count only when nothing else changed the entry since it was read: an entry held
         * back behind the parking in between ([ParkWrites.holds]) must still keep [resolved] from taking it off unread.
         */
        suspend fun starts(): Boolean {
            val until = unspent ?: return true
            val after = writes.countRetry(parked, until) ?: return false
            counted = true
            retries = after.retries
            advanceTo(after)
            return true
        }

        /** Moves [revision] past this retry's own write, which left [after], unless another came between the two. */
        private fun advanceTo(after: ParkedAggregate) {
            if (after.revision == revision + 1) revision = after.revision
        }

        /**
         * What [entry]'s handler tells the commands it is about to send to other contexts, so that the parking awaits
         * their receipts and keeps the [retries] made ([ParkWrites.awaitCommands]); an operator's retry and a replay
         * spend none of them, so their rejection exhausts none. Only for the entry the saga is parked at, which its
         * retries are counted for: a later one is handled for the first time. Null for any other entry, and for one of a
         * topic, whose saga no receipt parks.
         *
         * A parking that is not this retry's any more is left as it is, [revision] too: [resolved] finds it.
         */
        private fun awaitsOf(entry: SourcedEntry): (suspend (Set<String>) -> Unit)? {
            if (!subscription.parkedByReceipts(source) || source.ordinalOf(entry) != startOrdinal) return null
            val automatic = item.leasedUntil != null && !item.replay
            return { commands ->
                writes.awaitCommands(named(), entry.stream.version, retries, automatic, commands)?.let(::advanceTo)
            }
        }

        /**
         * [starts], for a retry that ends with no handler run. It waits for a paused partition to run first, as the
         * write that parks the aggregate again does: a stop during that wait then spends no retry either.
         */
        suspend fun countsUnhandled(): Boolean {
            if (unspent != null) writes.awaitRunning()
            return starts()
        }

        /**
         * [parked], by the `parkingId` the ledger holds it at: another once it went from there behind this worker,
         * which put it back ([WorkerParkCoordinator.putBack]) at its first revision. What the retry writes names it.
         */
        suspend fun named(): ParkedAggregate {
            val again = synchronized(lock) { parking.putBackOf(ref, item.result) }?.await()
            if (again != null && again.parkingId != parked.parkingId) {
                parked = parked.copyWith(parkingId = again.parkingId, failedAt = again.failedAt)
                retries = again.retries
                revision = 0
            }
            return parked
        }

        /**
         * Takes the parking off the ledger, every entry read being handled. False when the ledger holds it at another
         * revision than before that read: an entry may be held back behind it since ([ParkWrites.holds]), which no one
         * handles once it is gone, so the retry reads on and tries again.
         */
        suspend fun resolved(): Boolean {
            val left = writes.resolve(named(), revision, subscription.parkedByReceipts(source)) { removed = it }
            if (left != null && left.partition == parked.partition && left.parkingId == parked.parkingId) {
                revision = left.revision
                heldThrough = maxOf(heldThrough, left.heldThrough ?: 0L)
                return false
            }
            standing = left
            return true
        }

        /**
         * Whether an operator skipped [entry]: in [skippedVersions] (even if a stale owner put its parking back), or in
         * [skipped] unless it is the owed start ([startOwed]) or absorbed into this parking ([covered]).
         */
        private fun passesSkipped(entry: SourcedEntry): Boolean {
            val version = entry.stream.version
            if (version in skippedVersions) return true
            val ordinal = source.ordinalOf(entry)
            if (startOwed && ordinal == startOrdinal || version in covered) return false
            return skipped?.covers(ordinal, entry.position.sequence) == true
        }

        /**
         * Whether the log's [version] is still to be handled ([passesSkipped]); [sequence] is a duplicate's own or the
         * lowest a lost version can have after the last sequence read.
         */
        fun owes(version: Int, sequence: Long): Boolean {
            if (version in skippedVersions) return false
            return startOwed && version.toLong() == startOrdinal || version in covered ||
                skipped?.covers(version.toLong(), sequence) != true
        }

        /** Whether [entry] is passed over: an operator skipped it, or the subscription does not take it. */
        fun passes(entry: SourcedEntry): Boolean =
            passesSkipped(entry) || !subscription.takes(entry.stream) || passesOver(entry)

        /**
         * Handles [entry], or passes over it ([passes]). After an unrecorded entry, waits for the stored checkpoint to
         * pass it and moves the parked position past it before running the next entry, so a crash before or after
         * resolve cannot replay it behind a later commit (#7816, #8967); its handler ran, so the retry is counted by
         * then. Stops the walk with a [LeaseLostException] when the handler may not run ([starts]).
         */
        suspend fun step(entry: SourcedEntry): Throwable? {
            last = entry
            if (passes(entry)) {
                // One an operator skipped reached no hop: nothing answers its wait.
                if (!passesSkipped(entry)) hops.signal(entry, Result.success(HandledEntry.NOTHING))
                return null
            }
            lastHandled = entry
            unrecorded?.let { pending ->
                awaitUnrecorded(ref, lane, startOrdinal, pending)
                parked = writes.advance(named(), entry)
                unrecorded = null
            }
            owing = true
            val awaits = awaitsOf(entry)
            val handled =
                handling.handle(entry, lane, parkedRetry = true, beforeFirstAttempt = ::starts, awaitCommands = awaits)
            if (handled.isSuccess) hops.signal(entry, handled)
            if (handled.getOrNull()?.unrecorded == true) unrecorded = entry
            return handled.exceptionOrNull()
        }

        /**
         * Does what the subscription does once the entries read are handled ([Subscription.afterRetry]), the parking
         * still on the ledger, so a retry cut short before does it when it runs again; nothing when a read on found no
         * other. Its failure stops the retry at the last entry handled, so the next one handles it and does this again:
         * one passed over after it is handled by no retry, and an undecodable one's version is a placeholder.
         */
        suspend fun ended(): RetryStopped? {
            val entry = lastHandled?.takeIf { owing } ?: return null
            owing = false
            val failure = handling.afterRetry(entry, lane).exceptionOrNull() ?: return null
            return RetryStopped(entry, failure, source.sourcePosition(entry))
        }

        /**
         * Where the retry that [stopped] parks the aggregate again. At a gap, it first does what comes after the
         * entries before it ([ended]), which the next retry starts past: where that fails, at the last of them.
         */
        suspend fun endedAt(stopped: RetryStopped): RetryStopped =
            (if (stopped.atGap) ended() else null)?.notPast(stopped) ?: stopped

        /**
         * Where it reads on from (#9782): the last entry it read, which the walk passes over as a copy, or once more
         * when it is an undecodable one skipped. That one's version is a placeholder, so the version is the last
         * handled entry's then.
         */
        fun readOnFrom(): ParkedAggregate = last?.let {
            val version = if (UndecodableMessage.isUndecodable(it)) {
                lastHandled?.stream?.version ?: parked.fromVersion
            } else {
                it.stream.version
            }
            parked.copyWith(fromVersion = version, fromPosition = source.sourcePosition(it))
        } ?: parked
    }

    /**
     * Ends [pass], every entry handled and its parking [Pass.resolved]: restores a standing parking left by another
     * writer (#8834), or clears the park state and drains queued copies through the trailing unrecorded entry before
     * returning its sequence to hold the lane (#8967).
     *
     * [onResolved] hears of it before the retry is answered: an operator's action that waits for the retry still holds
     * the entry then, so the action alone publishes it (#10656). The answer is given whatever comes of that, a stop
     * that cancels it included.
     */
    private suspend fun finishResolved(pass: Pass, retried: RetryWalk.Retried?): Long? {
        val ref = pass.ref
        // In the partition read, and the parking it ran from: an entry parked in another partition meanwhile stays
        // parked, its entries there unhandled here, and so does one another writer parked it by while it ran (#8834).
        pass.standing?.let {
            restoreParked(ref, pass.item, it.inPartitionOf(pass.parked))
            pass.item.result.complete(RetryOutcome.PARKED)
            return null
        }
        // As the ledger held it, for the marks ([ResolutionMarks]).
        val resolved = pass.removed ?: pass.parked
        synchronized(lock) {
            parking.resolved(ref, resolved)
            retried?.let {
                parking.retried(ref, it.ordinal, it.sequence)
                rememberRetried(ref, it.ordinal)
            }
            pass.unrecorded?.let { drainRetried(pass.lane, Long.MIN_VALUE, source.ordinalOf(it)) }
        }
        try {
            onResolved(resolved)
        } finally {
            pass.item.result.complete(RetryOutcome.RESOLVED)
        }
        return pass.unrecorded?.position?.sequence
    }

    /**
     * Confirms the entry [pass] is about to run from before invoking the handler, null when it runs nothing. When its
     * item names a parking ([LaneItem.Retry.parkingId]), a disappeared or replaced entry finishes the item with
     * [RetryOutcome.NOT_PARKED] or [RetryOutcome.STALE] (#8996). An unnamed run picks up any newer parking landed while
     * it waited in the lane (#8834). A disappeared entry this worker held entries back by is put back first, named or
     * not, as one found gone a read earlier is (#10760), unless a skip took it ([parkingGone]).
     */
    private suspend fun currentEntry(pass: Pass): ParkedAggregate? {
        val ref = pass.ref
        val item = pass.item
        var named = item.parkingId
        var from = item.parked
        var current = ledger.parked(subscription.id, ref)
        if (current == null) {
            from = parkingGone(ref, item) ?: return null
            named = null
            item.replay = true
        }
        while (current == null) {
            val held = synchronized(lock) { parking.heldThrough(ref) }
            current = writes.putBack(from, held) ?: ledger.parked(subscription.id, ref)
        }
        if (named != null && current.parkingId != named) {
            restoreParked(ref, item, current.inPartitionOf(item.parked))
            item.result.complete(RetryOutcome.STALE)
            return null
        }
        pass.revision = current.revision
        pass.retries = current.retries
        if (named == null && (from !== item.parked || parkedSince(current, item.parked))) pass.parked = current
        pass.startOrdinal = source.ordinalOf(pass.parked)
        pass.startOwed = !VersionGaps.isSkippedHistoryPark(pass.parked)
        val here = current.takeIf { it.partition == pass.parked.partition }
        pass.skipped = here?.skipped
        val awaited = here?.awaited?.takeIf { source.topic == null }
        pass.covered = awaited?.coveredVersions.orEmpty()
        pass.skippedVersions = awaited?.skippedVersions.orEmpty()
        // The ledger entry parks the aggregate meanwhile: its new entries from there on, which the walk reads, are held
        // until the retry reads on to them (#9782).
        val holdFrom = maxOf(source.ordinalOf(current), pass.startOrdinal)
        synchronized(lock) {
            // What this worker holds back may not have reached the ledger yet ([HeldEntries]).
            pass.heldThrough = maxOf(here?.heldThrough ?: 0L, parking.heldThrough(ref))
            parking.discard(ref, pass.skipped)
            parking.holding(ref, item.result, holdFrom) { pass.parked }
        }
        return pass.parked
    }

    /**
     * The ledger parks [ref] no more as [item]'s run starts: the parking to put back and run from, or null when it runs
     * nothing, [item] answered with [RetryOutcome.NOT_PARKED]: a skip took the parking ([ParkedPlaces.skipOf]), be its
     * answer lost (#10877), or [item] names one this worker holds nothing back by. What waits for the ledger is then
     * handled as it comes, but for what the skip discarded.
     */
    private suspend fun parkingGone(ref: AggregateRef, item: LaneItem.Retry): ParkedAggregate? {
        val held = synchronized(lock) { parking.parkingOf(ref) }
        val skip = places.skipOf(held?.entry ?: item.parked)
        val from = if (skip != null) skip.rest else item.parked.takeIf { held != null || item.parkingId == null }
        if (from != null) return from
        synchronized(lock) {
            parking.resolved(ref)
            parking.discard(ref, skip?.range)
            heldEntries.releaseLocked(ref, skip?.range?.through)
        }
        item.result.complete(RetryOutcome.NOT_PARKED)
        return null
    }

    /**
     * Persists a retry or replay of [pass] that stopped at [stopped], updates [Pass.parked] before any further
     * suspension so a late stop keeps the reparked row, restores its parked state, completes the item, emits a
     * live-park notice when a replay created a new parking (#8119), and signals [stopped]'s wait hop (#10766).
     */
    private suspend fun finishStopped(pass: Pass, stopped: RetryStopped, retried: RetryWalk.Retried?) {
        val ref = pass.ref
        val item = pass.item
        val parked = pass.named()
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
        // Its position is the lowest unhandled offset across a state topic's buffered window (#8230).
        val (reparked, changed) =
            writes.repark(ref, stopped.failure, parked.tokenInPartition, stopped.from, stopped.position)
        pass.parked = reparked
        restoreParked(ref, item, reparked)
        item.result.complete(RetryOutcome.PARKED)
        if (item.replay && changed) {
            tellParked(reparked)
        }
        stopped.entry?.let { hops.signal(it, Result.failure(stopped.failure)) }
    }

    /**
     * Whether [stored], read as the run starts, is a parking made since [parked] was read: from a lower entry, or in its
     * place with another `parkingId`. Its rejections read before now are of what this run handles again.
     */
    private fun parkedSince(stored: ParkedAggregate, parked: ParkedAggregate): Boolean {
        val ordinal = source.ordinalOf(stored)
        val read = source.ordinalOf(parked)
        return ordinal < read ||
            ordinal == read && stored.partition == parked.partition && stored.parkingId != parked.parkingId
    }

    /** This entry when it stands in [parked]'s partition (parked anew by another writer); [parked] when in another. */
    private fun ParkedAggregate.inPartitionOf(parked: ParkedAggregate): ParkedAggregate =
        if (partition == parked.partition) this else parked

    /** Whether the retry of [item], having handled through [retried], reads on to entries it held ([ParkStates.readsOn]). */
    private fun readsOn(ref: AggregateRef, item: LaneItem.Retry, retried: RetryWalk.Retried?): Boolean =
        synchronized(lock) { parking.readsOn(ref, item.result, retried?.ordinal) }

    /**
     * A read on of a topic found nothing past what the retry handled, though it held an entry past it: the aggregate
     * stays parked by [parked], which still parks what was held, and the next retry reads it from there. The log, which
     * holds every version, ended too early then ([RetryWalk.endedEarly]).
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

    /**
     * The automatic retry [pass] runs lost its lease before its handler ran ([Pass.starts]): the aggregate stays parked
     * as it is, for whoever changed the entry, or for a later scan. It answers as not this owner's to run, so an
     * operator's retry that joined it goes to the ledger as a request.
     */
    private suspend fun leaseLost(pass: Pass): Long? {
        logger.info {
            "Subscription ${subscription.name} leaves ${pass.ref} parked: another owner took its retry over, or its " +
                "entry changed, before the retry started."
        }
        val parked = pass.named()
        restoreParked(pass.ref, pass.item, parked, unchanged = parked === pass.item.parked)
        pass.item.result.complete(RetryOutcome.NOT_HERE)
        return null
    }

    private fun restoreParked(
        ref: AggregateRef,
        item: LaneItem.Retry,
        parked: ParkedAggregate,
        unchanged: Boolean = false,
    ) = synchronized(lock) { parking.parkedAgain(ref, item.result, source.ordinalOf(parked), parked, unchanged) }
}

/**
 * What stops the walk of an automatic retry whose lease is gone before its handler ran, the result of handling its
 * first entry ([EntryHandling.handle]): never thrown, nor recorded.
 */
internal class LeaseLostException : IllegalStateException("The lease of the retry is gone.")

private val logger = KotlinLogging.logger {}
