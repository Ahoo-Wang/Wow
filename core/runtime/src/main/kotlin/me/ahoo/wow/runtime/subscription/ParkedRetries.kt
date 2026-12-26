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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.scheduled
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * The long-horizon retries of one [SubscriptionRuntime]'s parked entries (9.x `CompensationScheduler`),
 * run by the node that owns each entry's partition, where the entry's aggregate lane is.
 *
 * Each [scan] reads, for each of the runtime's subscriptions, only the entries due in the partitions it runs here
 * ([FailureLedger.due]): those the ledger holds no next attempt for, and those whose next attempt has come. For each:
 *
 * - an operator's request is claimed in the ledger for the entry's claim TTL ([ParkedAggregates.claimRequest]) and
 *   run: a skip, or a retry, which runs whatever the retry spec says and spends none of its retries. The request stays
 *   on the entry until what it asks settles it (a skip resolves the entry, a retry resolves it or parks it anew), so a
 *   run that a stop cancels, a node that dies, or a partition that stops before it acts leaves it to the next owner,
 *   which runs it once the claim has lapsed; a retry of an entry that can only be skipped is refused, its request taken
 *   off ([ParkedAggregates.takeRequest]);
 * - otherwise, once its next retry is due ([ParkedAggregate.nextRetryAt]), the retry is leased in the ledger for the
 *   entry's claim TTL ([ParkedAggregates.claimRetry]) and the aggregate retried; it is counted as its handler starts
 *   ([ParkedAggregates.countRetry]). A retry that fails again leaves the entry parked from where it failed; when that
 *   was the last retry the spec allows, the entry is exhausted, and the notifier hears it;
 * - an entry whose retry is not due yet, or that is not retried automatically, is scheduled
 *   ([ParkedAggregates.schedule]): its next retry, or [ParkedAggregate.NEVER], so the next scans pass it over until
 *   then, or until an operator changes it. Its worker is told first that it is parked; one whose worker is not here to
 *   be told stays unscheduled, for the next scan to tell.
 *
 * An entry that parks nothing ([ParkedAggregate.parked]) is none of these, whatever its next attempt says: it is
 * neither run nor scheduled, nor is a worker told of it. What it keeps is taken off once it is of no more use
 * ([collectRemains]).
 *
 * **Bounds.** A worker runs at most its in-flight bound (`maxInFlight`) of parked entries at once, a retry, a
 * requested retry or a skip each holding one of its retry permits ([SubscriptionWorker.retryPermits]) from before
 * anything is claimed or read until it ends. These are apart from the permits its live entries hold, so a backlog of
 * live entries never keeps a retry from starting, nor a recovery after an outage a live entry from being admitted:
 * a partition holds at most `maxInFlight` live entries and `maxInFlight` parked ones in hand. An entry due when no
 * retry permit is free is left as read, neither leased nor its request taken, so no lease or claim runs out while it
 * waits; the next scan starts it once one is. So is one of a paused partition, until the partition runs again; its
 * worker is told that it is parked when it has no next attempt yet. Live handlings and parked retries each have their
 * own [PartitionThrottle] ([PartitionThrottles]), so a hanging parked retry never holds up live entries when a
 * throttle narrows to one (#10337), while the records of both, for a sink's subscription, stay under its one
 * [RecordBudget], the bound on the memory they hold.
 *
 * An entry whose aggregate has events before it still to be handled ([SubscriptionWorker.hasHandledTo]: an import from
 * 9.x, or a restart below it, whose backlog comes first) is left as read as well, its retry asked for or due: the first
 * scan after they are handled starts it (#10759). So is a skip asked for before its worker read up to it
 * ([ParkedPlaces.hasReadTo]), which could not tell yet what the parking holds back (#10763).
 *
 * Leases, claims, takes and schedules apply only to the entry as read ([ParkedAggregate.revision]), and a count only
 * to the lease it was given, which it takes off. So when an owner hands a partition off while it retries, the next
 * owner neither runs the same retry again nor a request twice, and a schedule never covers an operator's change or a
 * repark made since the read: those clear the entry's schedule, so the next scan reads it again. The next owner starts
 * the next retry once its backoff and the last one's claim TTL have passed.
 *
 * **What counts as a retry (#10767).** One whose handler started, the partition's pause and throttle passed and, for a
 * sink's subscription, room for its record had; and one that found a gap, an entry it cannot read, or its source
 * without its entries any more, even when a stop cancels it then. One that failed to read its entries, or that a stop
 * cancelled before, a wait for a paused or throttled partition or for record room included, spends none: the entry is
 * due again when its lease ends. A count whose answer is lost is asked once more, so a retry that was counted runs its
 * handler ([ParkWrites.countRetry]). One entry is run at most once at a time on a node.
 */
internal class ParkedRetries(
    /** The group its notices name, read at each: the runtime's as it is shown ([SubscriptionRuntime.shown]). */
    private val group: () -> CheckpointGroup,
    private val ledger: FailureLedger,
    private val options: ParkedRetryOptions,
    private val clock: Clock,
    private val notifier: ParkedNotifier,
    /** The runtime's marks of the parkings its workers resolve while a page is read (#9781). */
    private val marks: ResolutionMarks = ResolutionMarks(),
) {
    private val entries = ParkedAggregates(ledger)
    private val running: MutableSet<Pair<SubscriptionId, AggregateRef>> = ConcurrentHashMap.newKeySet()

    /**
     * Reads [subscriptions]' entries due in [partitions] and, in [scope], runs those due here: each one whose worker
     * [workersOf] finds in the partition it is parked in, where its aggregate's later entries are, asked once for the
     * entries of a page that run and once for those to tell their workers of, paused ones included; schedules the
     * others. An entry's retry spec is its subscription's
     * ([ParkedRetryOptions.specOf]), and its notices are of its subscription's context.
     *
     * What remains of an entry that parks nothing counts for the partition the entry names, whose worker [workerIn]
     * gives, wherever the aggregate's later entries are by now.
     */
    suspend fun scan(
        scope: CoroutineScope,
        subscriptions: Collection<SubscriptionId>,
        partitions: Set<Int>,
        workerIn: (entry: ParkedAggregate) -> SubscriptionWorker? = { null },
        workersOf: suspend (entries: List<ParkedAggregate>) -> List<SubscriptionWorker?>,
    ) {
        if (partitions.isEmpty() || subscriptions.isEmpty()) {
            return
        }
        val active = activeSubscriptions(subscriptions)
        for (subscription in active) {
            val now = clock.millis()
            var after: DueCursor? = null
            do {
                // A park the page gives is dropped where the worker resolved the aggregate since the read (#9781).
                val page = marks.reading { mark ->
                    val page = ledger.due(subscription, partitions, now, after)
                    val (run, rest) = page.filter { it.parked }.partition { runsNow(it, now) }
                    if (run.isNotEmpty()) {
                        run.zip(workersOf(run)).forEach { (entry, worker) -> runDue(scope, worker, entry, mark) }
                    }
                    val (untold, told) = rest.partition {
                        it.nextAttemptAt == null && it.subscription to it.ref !in running
                    }
                    told.forEach { schedule(it) }
                    if (untold.isNotEmpty()) {
                        untold.zip(workersOf(untold)).forEach { (entry, worker) ->
                            // Scheduled, no scan before its retry gives it again: its worker is told first (#10767).
                            worker?.let {
                                it.parkedExternally(entry, mark)
                                schedule(entry)
                            }
                        }
                    }
                    page
                }
                collectRemains(page, workerIn, now)
                after = page.lastOrNull()?.let(DueCursor::of)
            } while (page.size == FailureLedger.DEFAULT_PAGE)
        }
    }

    /** Takes off what the entries of [page] that park nothing keep past its use, each by its worker ([workerIn]). */
    private suspend fun collectRemains(
        page: List<ParkedAggregate>,
        workerIn: (entry: ParkedAggregate) -> SubscriptionWorker?,
        now: Long,
    ) {
        for (entry in page) {
            if (!entry.parked) entries.collectRemains(entry, workerIn(entry), now)
        }
    }

    /**
     * Returns only the subscriptions in [subscriptions] that hold at least one parked entry via
     * [FailureLedger.parkedSubscriptions].
     */
    private suspend fun activeSubscriptions(subscriptions: Collection<SubscriptionId>): Collection<SubscriptionId> {
        if (subscriptions.size <= 1) {
            return subscriptions
        }
        val nonEmpty = ledger.parkedSubscriptions(subscriptions)
        return subscriptions.filter { it in nonEmpty }
    }

    /** Whether [entry] runs at [now]: an operator asked for it, or its retry is due; unknown requests are skipped. */
    private fun runsNow(entry: ParkedAggregate, now: Long): Boolean {
        if (entry.unknownRequest != null) {
            return false
        }
        val next = entry.nextRetryAt(options.specOf(entry))
        return entry.request != null || next != null && now >= next
    }

    /** Schedules [entry], not due yet or not retried automatically, at its next retry ([ParkedAggregate.NEVER]). */
    private suspend fun schedule(entry: ParkedAggregate) {
        if (entry.unknownRequest != null || entry.request != null) {
            // An operator request (known or from a later minor): leave its schedule alone.
            return
        }
        if (entry.subscription to entry.ref in running) {
            // A retry of it runs, or is about to: a schedule now would take its lease off.
            return
        }
        val at = entry.nextRetryAt(options.specOf(entry)) ?: ParkedAggregate.NEVER
        if (entry.nextAttemptAt != at) {
            ledger.replace(entry, entry.scheduled(at))
        }
    }

    /**
     * Runs [entry], due now, on [worker], unless its partition is paused: it would fail the same way, and the ledger
     * may be down. It is left as read then, due for the scans after the pause. One not scheduled yet may have been
     * parked elsewhere, the notice of it lost: its worker is told that it is parked, or the aggregate's later entries
     * would go before it once the pause ends. [mark] is the page's, read before the worker may have resolved it.
     */
    private fun runDue(scope: CoroutineScope, worker: SubscriptionWorker?, entry: ParkedAggregate, mark: Long) {
        if (worker == null) {
            return
        }
        if (worker.paused == null) {
            dispatch(scope, worker, entry)
        } else if (entry.nextAttemptAt == null) {
            worker.parkedExternally(entry, mark)
        }
    }

    /**
     * Runs [entry] on [worker] when one of the worker's retry permits is free; otherwise leaves it as read, claimed
     * by nothing and its request not taken, due for the next scan. The permit and the entry's mark as running are
     * given back as the run's job ends, whether it ran or was cancelled before it started (a stop): the entry stays
     * due for a later scan, of this run of the runtime or the next.
     */
    private fun dispatch(scope: CoroutineScope, worker: SubscriptionWorker, entry: ParkedAggregate) {
        val key = entry.subscription to entry.ref
        if (!running.add(key)) {
            return
        }
        if (!worker.retryPermits.tryAcquire()) {
            running.remove(key)
            return
        }
        // Given back however the job ends: one cancelled before it starts never runs its body, nor a finally in it.
        scope.launch { run(worker, entry) }.invokeOnCompletion {
            worker.retryPermits.release()
            running.remove(key)
        }
    }

    @Suppress("TooGenericExceptionCaught") // A retry that fails to run is tried again on a later scan.
    private suspend fun run(worker: SubscriptionWorker, entry: ParkedAggregate) {
        if (entry.unknownRequest != null) {
            return
        }
        try {
            when (entry.request) {
                LedgerRequest.SKIP -> skip(worker, entry)
                LedgerRequest.RETRY -> retryOnRequest(worker, entry)
                null -> retry(worker, entry)
            }
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                throw cancelled
            }
            // The partition was handed off or stopped while it ran: the entry stays parked for its next owner.
            logger.info { "The retry of ${entry.ref} by ${entry.subscription} was abandoned: ${cancelled.message}" }
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to retry ${entry.ref} parked by ${entry.subscription}; trying again later." }
        }
    }

    private suspend fun skip(worker: SubscriptionWorker, entry: ParkedAggregate) {
        // The skip settles the request, naming the parking read (#8949, #8988). A retry of it running here, or the
        // partition stopped here, leaves it to a scan once the claim lapses: of this owner, or of the next. Not claimed
        // before the worker can run it, so the first scan once it can does (#10763).
        if (worker.places.hasReadTo(entry) && claim(entry)) {
            worker.skip(entry.ref, entry.parkingId)
        }
    }

    private suspend fun retryOnRequest(worker: SubscriptionWorker, entry: ParkedAggregate) {
        if (entry.skipOnly) {
            // What it asks can never run: the request is refused, taken off as read.
            amend(entry) { entries.takeRequest(entry.token.atRevision(it)) }
            return
        }
        if (worker.hasHandledTo(entry) && claim(entry)) {
            logger.info { "Subscription ${entry.subscription} retries ${entry.ref} as an operator asked." }
            // An operator's retry, asked of this owner through the ledger: it accepts a gap and names the parking read
            // (#8996). Its resolve or repark settles the request; the partition stopped here leaves it to the next
            // owner once the claim lapses.
            worker.retry(entry.ref, acceptGaps = true, parkingId = entry.parkingId)
        }
    }

    /**
     * Claims the request of [entry], as read, for the entry's claim TTL: false when the entry changed since, or another
     * owner's scan claimed it first.
     */
    private suspend fun claim(entry: ParkedAggregate): Boolean {
        val until = leaseEnd(entry)
        return amend(entry) { entries.claimRequest(entry.token.atRevision(it), until) } != null
    }

    /** When a claim on [entry] made now ends: another owner may act on it from then on. */
    private fun leaseEnd(entry: ParkedAggregate): Long =
        clock.millis() + options.specOf(entry).claimTtl.inWholeMilliseconds

    /**
     * Applies [change] decided on [entry], as read, at the revision the ledger holds it at: what the worker held
     * back behind the parking since the read changed that and how far, no more ([FailureLedger.hold]). A busy
     * aggregate's entries come one after another, and would put its retry or its request off as long. Null when
     * anything else changed.
     */
    private suspend fun amend(
        entry: ParkedAggregate,
        change: suspend (Long) -> Parking,
    ): ParkedAggregate? {
        var revision = entry.revision
        repeat(MAX_AMEND_ATTEMPTS) {
            when (val outcome = change(revision)) {
                is Parking.Changed -> return outcome.after
                Parking.Absent -> return null
                is Parking.Refused -> {
                    val held = outcome.held
                    val asRead = held.copyWith(revision = entry.revision, heldThrough = entry.heldThrough)
                    if (held.revision == revision || asRead != entry) return null
                    revision = held.revision
                }
            }
        }
        return null
    }

    private suspend fun retry(worker: SubscriptionWorker, entry: ParkedAggregate) {
        if (!worker.hasHandledTo(entry)) {
            return
        }
        val until = leaseEnd(entry)
        val leased = amend(entry) { entries.claimRetry(entry.token.atRevision(it), until) }
            ?: return
        logger.info {
            "Subscription ${entry.subscription} retries ${entry.ref}: retry ${leased.retries + 1} of " +
                "${options.specOf(entry).maxRetries}."
        }
        val outcome = worker.retry(entry.ref, acceptGaps = false, parkingId = entry.parkingId, until = until)
        if (outcome != RetryOutcome.PARKED) {
            // Resolved, or not run here: nothing to tell.
            return
        }
        // Read after the run: it counted the retry only if it got as far as the handler, or ended with none to run.
        val exhausted = ledger.parked(entry.subscription, entry.ref) ?: return
        val spec = options.specOf(exhausted)
        if (!exhausted.exhausted(spec)) {
            return
        }
        logger.warn {
            "Subscription ${entry.subscription} spent the ${spec.maxRetries} retries of ${entry.ref}: it waits for " +
                "an operator."
        }
        notifier.notifyIsolated(ParkedNotice(ParkedNotice.Kind.EXHAUSTED, group(), exhausted, spec, clock.millis()))
    }
}

private const val MAX_AMEND_ATTEMPTS = 64
private val logger = KotlinLogging.logger {}
