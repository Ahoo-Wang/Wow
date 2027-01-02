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

package me.ahoo.wow.runtime.ledger

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.kernel.isolatedFailure
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Publishes a service's failure ledger to the ops context: each entry as a
 * [LedgerEntry] to the ops aggregate [Ledger.parkedId] names, through the command topic of
 * [LedgerPublishing.context] ([send]), and each entry that is no longer parked as a [LedgerResolution].
 *
 * - **Where**: the ops aggregate is in the platform's tenant ([Caller.PLATFORM_TENANT]), whatever the tenant of the
 *   aggregate that parked: the entries of every tenant are one place an operator of the platform reads (#7510), never
 *   a tenant's own.
 * - **When**: at once when an entry parks or spends its retries (the node's [ParkedNotifier]), when a retry resolves
 *   one ([resolvedAutomatic]), and when an operator's ledger command acts on one ([parked], [resolved]); a notice that
 *   comes while [MAX_QUEUED_NOTICES] wait behind a send that stalls is left to the scans, and so is a retry's
 *   resolution that finds another publication running or is not sent within [immediateTimeout]. And on every
 *   [scan], every [LedgerPublishing.interval], the reconciliation loop: every new, changed, or unacknowledged entry
 *   whose partition this node runs ([ParkedOps.owns]) is published, each newly observed or changed entry gets a
 *   one-shot confirmation re-send after [confirm] (healing lost or reordered records), unchanged delivered entries are
 *   re-sent once per [reconcile] period (phase-spread by key so steady-state drift reconciles never burst in one tick;
 *   initial scan, restart, and gate reopen still publish all standing entries), and an entry this node published that
 *   has since left the ledger, not to another owner, is published as resolved. Entries of [LedgerPublishing.context]
 *   itself are never self-published by scans, notices or retries (explicit operator answers still go out and remain
 *   tracked until resolved). A
 *   record that is lost (the broker down, the node killed) is retried on the next scan or healed on drift
 *   reconciliation; one entry's failure does not stop the others. A resolution whose send failed is kept in memory as
 *   it was and sent again by each scan of this node, whether or not it still runs the partition, until it is delivered
 *   or the node stops, whatever parked since: ops passes over the end of a parking it does not hold.
 * - **Which parking ended**: a resolution ends the one parking it names, so whoever told ops of a parking also tells it
 *   that it ended, under that parking's own id ([ToldParkings]). A retry that fails again parks the aggregate anew, and
 *   ops may still hold the parking before when the record of the new one did not arrive: the node remembers each it
 *   told of, or tried to, until the confirmation of a later one is delivered, and once the entry leaves the ledger it
 *   resolves them all; of more than [MAX_TOLD], it resolves the first once that is gone. Another node that takes the
 *   partition over takes the entry over once it is confirmed too, and no parking before is ended until then.
 * - **Idempotence & ordering**: each [LedgerEntry] carries the ledger's monotonic [LedgerEntry.revision] for its
 *   `parkingId` and, when answering an operator command, [LedgerEntry.answering]. A plain standing entry's request id
 *   is a digest of the ops id, its visible content, and its ledger `revision` (no wall-clock time), so restarts and
 *   rebalances at the same revision deduplicate in ops while any ledger mutation (including reversible transitions such
 *   as `A -> B -> A`) naturally advances `revision` and yields a distinct request id. An operator answer carries the ops
 *   `Parked` request commit version (`replyTo.version`) in both the entry (`answering`) and request id; a parking told
 *   again after another one goes under a
 *   fresh one-shot nonce; each confirmation goes under a fresh id of its own; and each [reconcile] period uses its
 *   restart-stable period bucket so host config rollbacks self-heal within one period. The ops aggregate orders
 *   records of the same parking by `revision` alone (never `recordedAt`), ignores unchanged non-answer records, and
 *   clears a pending request on an explicit `answering` reply even when visible content did not change. A resolution
 *   keeps its request id until it is delivered or ops is told of its parking again, and has another after that, so it
 *   ends a parking that a late notice opened again in ops.
 * - **Operator**: the records are a framework component's, `system:ledger`.
 *
 * After a restart the node no longer knows what it published, nor the resolutions it had not sent yet: an entry
 * resolved while it was down, or whose resolution it had not delivered, stays parked in the ops view until an operator
 * acts on it there, which the owning service answers with [LedgerResolution.NOT_PARKED]. So does one whose partition
 * moved, when the new owner ends a parking, by a queued skip or a retry, before a scan of its own listed that parking.
 *
 * With [available] (an [LedgerPublishing.automatic] publishing), it publishes only while [available]
 * says the ops context can take the records: asked at [start] and every [availability] after. While it cannot,
 * nothing is sent and the entries stay in the ledger; once it can, a [scan] at once publishes them all. Each change is
 * logged once.
 */
@InternalWowApi
class LedgerPublisher internal constructor(
    private val service: String,
    private val options: LedgerPublishing,
    private val parked: ParkedOps,
    private val send: suspend (CommandWire) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    private val ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7,
    /** Where the reconciliation loop runs. */
    private val context: CoroutineContext = Dispatchers.Default,
    /** Whether the ops context can take the records now; null when it always can. */
    private val available: (suspend () -> Boolean)? = null,
    /** How often [available] is asked. */
    private val availability: Duration = options.interval,
    /** How often an unchanged delivered entry is re-sent for drift reconciliation. */
    private val reconcile: Duration = RECONCILE_INTERVAL,
    /** One-shot confirmation delay after a new or changed entry is first published, to heal lost or reordered records and host config rollbacks. */
    private val confirm: Duration = CONFIRM_DELAY,
    /** How long [resolvedAutomatic] waits for its send, holding the lane of the aggregate a retry resolved. */
    private val immediateTimeout: Duration = IMMEDIATE_TIMEOUT,
) {
    init {
        require(reconcile >= 1.milliseconds) { "Drift reconciliation interval must be at least 1ms." }
        require(!confirm.isNegative()) { "Confirmation delay must not be negative." }
        require(immediateTimeout.isPositive()) { "The timeout of an immediate resolution must be positive." }
    }
    private val lock = Mutex()

    /** Whether the records are sent: always without [available], else as it last said. */
    @Volatile
    var open: Boolean = available == null
        private set

    @Volatile
    private var gate: Job? = null

    /** The entries this node published as parked, by key: what it published last, and under which request id. */
    private val published = HashMap<ParkedKey, Observed>()

    /**
     * The entries an operator's action is acting on ([acting]), with how many actions: a scan and
     * [resolvedAutomatic] leave them to the action, which publishes what came of it.
     */
    private val acting = ConcurrentHashMap<ParkedKey, Int>()

    @Volatile
    private var loop: Job? = null

    /**
     * The resolutions not delivered, their send failed or cut short, each as it was built: every scan that finds its
     * parking gone sends one again, the same record under the same request id, until it is delivered; under another id
     * once ops is told of its parking again. In memory only: a restart forgets them (see the class). Under [lock].
     */
    private val unsent = UnsentResolutions()

    /**
     * The retries' resolutions that found the [lock] held, or the ledger not answering ([resolvedAutomatic]), by the
     * parking each ends, at most [MAX_PENDING_RESOLUTIONS]: the next scan moves them to [unsent]. In memory only too.
     */
    private val pending = ConcurrentHashMap<ParkingKey, UnsentResolution>()

    /** What the records the [scan] under way could not send failed with; null between scans. Under [lock]. */
    private var undelivered: MutableList<Exception>? = null

    /** The places of the notices that wait for their turn to be sent ([notifier]). */
    private val queue = Semaphore(MAX_QUEUED_NOTICES)

    /**
     * Hears when an entry parks or spends its retries, and publishes it as it now stands; while the [queue] is full it
     * drops the notice at once, as the next [scan] tells what the ledger holds.
     */
    val notifier: ParkedNotifier = ParkedNotifier { notice: ParkedNotice ->
        if (queue.tryAcquire()) {
            try {
                parked(ParkedView(notice.entry, notice.spec, notice.group))
            } finally {
                queue.release()
            }
        }
    }

    /**
     * Publishes [view]'s entry as parked; [answering], the token of the operator's action this publishes the outcome
     * of, or null. A blank [answering] is ignored so accepted blank-id ledger commands never fail after mutating the
     * ledger. While publication is closed, an explicit [answering] is retained so the catch-up scan on reopen delivers
     * it.
     */
    @InternalWowApi
    suspend fun parked(view: ParkedView, answering: String? = null) {
        val answer = answering?.takeIf { it.isNotBlank() }
        if (answer == null && view.context == options.context) return
        lock.withLock {
            if (!open) {
                if (answer != null) {
                    rememberPendingAnswer(view, answer)
                }
                return
            }
            publishParked(view, answer, read = false)
        }
    }

    /** Keeps an explicit operator [answer] while the publication gate is closed so the reopen scan delivers it. */
    private fun rememberPendingAnswer(view: ParkedView, answer: String) {
        val key = ParkedKey(view.id, view.entry.ref)
        val content = view.toLedgerEntry(service, 0L).copyWith(recordedAt = 0, revision = 0, answering = null)
        val before = published[key]
        val observed = before?.takeIf { it.record == content } ?: observeEntry(
            content = content,
            revision = view.entry.revision,
            before = before,
            nonce = null,
            confirms = confirm.isPositive(),
        )
        observed.revision = maxOf(observed.revision, view.entry.revision)
        observed.pendingAnswer = PendingAnswer(answer, view.entry.revision)
        observed.told.add(view.entry.parkingId).flatMap { endOf(key, it) }.forEach { unsent.keep(it) }
        published[key] = observed
    }

    /**
     * Publishes that [subscription] no longer parks [ref] as [parkingId], since [outcome]; [answering], the token of
     * the operator's action this publishes the outcome of, or null. While publication is closed, an explicit
     * [answering] resolution is kept in [unsent] so the reopen scan delivers it. Another parking of [ref] ops was told
     * of is left as it is.
     */
    @InternalWowApi
    suspend fun resolved(
        subscription: SubscriptionId,
        ref: AggregateRef,
        outcome: String,
        parkingId: String,
        answering: String? = null,
    ) {
        val answer = answering?.takeIf { it.isNotBlank() }
        lock.withLock {
            val key = ParkedKey(subscription, ref)
            if (!open) {
                if (answer != null) {
                    forgetTold(key, parkingId)
                    unsent.keep(unsentOf(key, parkingId, outcome, answer))
                }
                return
            }
            forgetTold(key, parkingId)
            publishResolved(unsentOf(key, parkingId, outcome, answer))
        }
    }

    /**
     * Publishes that a retry resolved [entry], before that retry is answered, so a node that stops before its next
     * [scan] has told of it (#10656). It holds the retry's lane, so it takes no longer than [immediateTimeout]: a
     * resolution that finds another publication running, or whose ledger read or send fails or takes longer, is the
     * next [scan]'s. An operator's action that asked for the retry, or waits for it, still holds the entry then
     * ([acting]) and publishes its own outcome.
     */
    internal suspend fun resolvedAutomatic(entry: ParkedAggregate) {
        val parking = ParkingKey(ParkedKey(entry.subscription, entry.ref), entry.parkingId)
        val key = parking.key
        if (!open || acting.containsKey(key)) return
        val resolution = unsentOf(key, parking.parkingId, LedgerResolution.RESOLVED)
        if (!lock.tryLock()) {
            pending.postpone(parking, resolution)
            return
        }
        try {
            if (shouldSkipAutomatic(key)) return
            // The next scan's until it is concluded, which takes it out: the ledger may fail to answer in time.
            pending.postpone(parking, resolution)
            val inTime = withTimeoutOrNull(immediateTimeout) {
                val ended = sendResolutionIsolated(key) { conclude(resolution, parked.standing(key)) }
                ended?.forEach { if (sendResolutionIsolated(key) { sendResolution(it) } == true) unsent.delivered(it) }
                true
            }
            if (inTime == null) {
                logger.warn {
                    "Publishing that ${key.ref} is resolved by ${key.subscription} took longer than " +
                        "$immediateTimeout: the next scan sends it again."
                }
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * Runs [action], an operator's action on [subscription]'s entry of [ref] that publishes what came of it, while
     * the scans and [resolvedAutomatic] leave the entry alone: one between the action resolving the entry and
     * publishing its outcome would otherwise publish it as [LedgerResolution.RESOLVED] first, and the ops view keeps
     * the first resolution.
     */
    @InternalWowApi
    suspend fun <T> acting(subscription: SubscriptionId, ref: AggregateRef, action: suspend () -> T): T {
        val key = ParkedKey(subscription, ref)
        acting.merge(key, 1, Int::plus)
        try {
            return action()
        } finally {
            acting.computeIfPresent(key) { _, count -> (count - 1).takeIf { it > 0 } }
        }
    }

    /**
     * Publishes every new, changed, unacknowledged, or due-for-reconciliation entry whose partition this node runs,
     * retries undelivered resolutions and operator answers, and publishes as resolved each entry it published before
     * that has left the ledger since; an entry an operator's action is acting on is the action's to publish.
     */
    suspend fun scan() {
        if (open) scanned()
    }

    /** [scan], a round of a loop: it fails when it left records undelivered, which the next one sends again. */
    private suspend fun scanRound() {
        if (!open) return
        val undelivered = scanned()
        undelivered.firstOrNull()?.let { throw RoundFailure("${undelivered.size} records left undelivered", it) }
    }

    /** Publishes what [scan] says; returns what each record it could not send failed with. */
    private suspend fun scanned(): List<Exception> = lock.withLock {
        val failed = ArrayList<Exception>()
        undelivered = failed
        try {
            publishStanding()
        } finally {
            undelivered = null
        }
        failed
    }

    private suspend fun publishStanding() {
        if (isIdleOpsHost()) return
        val standing = HashMap<ParkedKey, String>()
        var after: ParkedKey? = null
        do {
            val page = parked.list(after = after, limit = ParkedOps.MAX_LIMIT)
            page.entries.forEach { view ->
                val key = ParkedKey(view.id, view.entry.ref)
                if (isUntrackedOwn(key)) return@forEach
                if (view.context == options.context || parked.owns(view)) {
                    standing[key] = view.entry.parkingId
                    if (!acting.containsKey(key)) {
                        publishParked(view)
                    }
                }
            }
            after = page.next
        } while (after != null)
        drainPending(standing)
        val kept = unsent.toList()
        reconcileUnseen(standing)
        // The end of a parking that left for later ones ([ToldParkings]) waits while the ledger holds that one still.
        kept.filter { it in unsent && !acting.containsKey(it.key) && !parked.holds(it.key, it.record.parkingId) }
            .forEach { publishResolved(it) }
    }

    /** Whether this is an ops-only host (such as ops-server) with nothing tracked: a scan then reads no ledger. */
    private fun isIdleOpsHost(): Boolean =
        published.isEmpty() && unsent.isEmpty() && pending.isEmpty() &&
            parked.subscriptions.all { it.context == options.context }

    /**
     * Moves the [pending] resolutions to [unsent], without those of a parking the ledger still held ([standing]): one a
     * scan read just before a retry took it off is told still, and the next scan finds it gone.
     */
    private suspend fun drainPending(standing: Map<ParkedKey, String>) {
        for (parking in pending.keys) {
            // The scan lists no entry another node runs, which stands all the same.
            val held = standing[parking.key] ?: parked.standing(parking.key)
            val resolution = pending.remove(parking) ?: continue
            if (held != parking.parkingId && !shouldSkipAutomatic(parking.key)) conclude(resolution, held)
        }
    }

    /**
     * Whether a retry's resolution of [key] is not this node's to publish: an operator's action publishes the entry, or
     * ops is never told of it. Another parking this node told of last is no reason: ops may have heard of the one that
     * ended from another node since. Under [lock].
     */
    private fun shouldSkipAutomatic(key: ParkedKey): Boolean = acting.containsKey(key) || isUntrackedOwn(key)

    /** Whether [key]'s entry is the ops context's own, and no operator's answer about it is tracked. Under [lock]. */
    private fun isUntrackedOwn(key: ParkedKey): Boolean =
        key.subscription.context == options.context && key !in published

    /**
     * Keeps [resolution] in [unsent], and, when it ends the parking published last, those of the ones ops was told of
     * before: it may still hold any of them. A parking published last that it does not end stays told, and so does the
     * one [standing] in the ledger, which a late notice of the one that ended may have followed. Under [lock].
     */
    private fun conclude(resolution: UnsentResolution, standing: String?): List<UnsentResolution> {
        val key = resolution.key
        val ended = resolution.record.parkingId
        val observed = published[key]?.takeIf { it.record.parkingId == ended }
        val earlier = observed?.told?.toList().orEmpty().filter { it != ended && it != standing }
        val resolutions = listOf(resolution) + earlier.flatMap { endOf(key, it) }
        return resolutions.map {
            forgetTold(key, it.record.parkingId)
            unsent.keep(it)
        }
    }

    /** Forgets that ops was told of [key]'s [parkingId], which a resolution ends, and the entry with the last one. */
    private fun forgetTold(key: ParkedKey, parkingId: String) {
        pending.remove(ParkingKey(key, parkingId))
        val told = published[key]?.told ?: return
        told.remove(parkingId)
        if (told.isEmpty()) published.remove(key)
    }

    /**
     * Settles the entries this node published that it no longer sees ([standing]). Of one that left the ledger, each
     * parking ops was told of is resolved. One that stands is another node's to publish now, which goes on alone once ops
     * surely has it. Until then this node does not stop at a record that did not arrive, an operator's answer among
     * them, puts the parking that stands in the place of the one it told of before, and ends none of those: ops may
     * hold one still, and would show the entry resolved while it is parked.
     */
    private suspend fun reconcileUnseen(standing: Map<ParkedKey, String>) {
        (published.keys - standing.keys - acting.keys).forEach { key ->
            val observed = published.getValue(key)
            val current = parked.get(key.subscription, key.ref)
            if (current == null) {
                observed.told.toList().forEach { ended ->
                    forgetTold(key, ended)
                    endOf(key, ended).forEach { publishResolved(it) }
                }
                return@forEach
            }
            val parkingId = current.entry.parkingId
            if (!observed.settled(parkingId)) {
                publishParked(current, anew = observed.record.parkingId != parkingId)
            }
            // Read again: one that ended while it was sent may be open in ops again, and stays told for the next scan.
            if (published[key]?.settled(parkingId) == true && parked.holds(key, parkingId)) {
                published.remove(key)
            }
        }
    }

    /**
     * Starts the reconciliation loop: a [scan] now and every [LedgerPublishing.interval]; with [available], asks it now
     * and every [availability] first.
     */
    fun start() {
        check(loop == null) { "The ledger of $service is published already." }
        available?.let { ask ->
            gate = CoroutineScope(context).launchLoop("ops availability of $service") {
                reportRound("check whether ${options.context} takes the ledger, and publish it once it does") {
                    refresh(ask)
                }
                delay(availability)
            }
        }
        loop = CoroutineScope(context).launchLoop("ledger scan of $service") {
            reportRound("publish the ledger to ${options.context}") { scanRound() }
            delay(options.interval)
        }
    }

    /** Stops the reconciliation loop, waiting for a scan that is running. */
    suspend fun stop() {
        gate?.cancelAndJoin()
        gate = null
        loop?.cancelAndJoin()
        loop = null
    }

    /**
     * Asks [ask] whether the ops context can take the records, opening or closing the gate; scans once it opens. A
     * check that fails keeps the gate as it is, and the next one asks again; a scan that fails is the scans' to make
     * again.
     */
    internal suspend fun refresh(ask: suspend () -> Boolean) {
        val now = ask()
        if (now == open) {
            return
        }
        if (now) {
            // Reset delivery timestamps (without dropping keys) so standing entries re-publish at once on catch-up
            // while entries resolved while closed still emit RecordResolved (#10711).
            lock.withLock {
                published.values.forEach { it.resend() }
                open = true
            }
            logger.info { "${options.context} takes the failure ledger now: $service publishes it (the ops publication)." }
            scanRound()
        } else {
            open = false
            logger.info { "${options.context} does not take the failure ledger: $service stops publishing it." }
        }
    }

    /**
     * Publishes [view]'s entry when it is new, changed or due, [answering] an operator's action or none; [anew] under a
     * request id ops never saw, whatever this node knows of it. One a scan [read] from the ledger just now
     * may confirm its parking; a notice may come after its end, when ops passes over the parking as one resolved. What
     * waits to end the parking, an operator's answer say, waits still: a parking that left the ledger never comes back.
     */
    private suspend fun publishParked(
        view: ParkedView,
        answering: String? = null,
        anew: Boolean = false,
        read: Boolean = true,
    ) {
        val key = ParkedKey(view.id, view.entry.ref)
        val parkingId = view.entry.parkingId
        val before = published[key]
        if (isStaleRevisionNotice(before, parkingId, view.entry.revision, answering, anew)) return
        val now = clock.millis()
        val effectiveAnswer = pendingAnswerOf(before, parkingId, view.entry.revision, answering)
        val record = view.toLedgerEntry(service, now, effectiveAnswer?.id)
        val content = record.copyWith(recordedAt = 0, revision = 0, answering = null)
        val observed = before?.takeIf { it.record == content } ?: observeEntry(
            content = content,
            revision = record.revision,
            before = before,
            nonce = if (anew || retellsEarlierParking(before, parkingId)) ids.next() else null,
            confirms = confirm.isPositive(),
        )
        observed.revision = maxOf(observed.revision, record.revision)
        published[key] = observed
        // Before the send: one that fails may have arrived all the same.
        observed.told.add(parkingId).flatMap { endOf(key, it) }.forEach { unsent.keep(it) }
        val confirms = effectiveAnswer == null && confirmDue(observed, now)
        val driftBucket = if (effectiveAnswer == null) driftBucketOf(key, observed, now, reconcile) else null
        val sendDue = observed.sentAt == null || confirms || driftBucket != null
        if (effectiveAnswer == null && !sendDue) return
        // Before the send too: ops may have taken what waits to end the parking, and now opens it again.
        unsent.renew(key, parkingId) { resolutionRequestId(service, key, it.slotKey, ids.next()) }
        val confirmation = if (confirms) ids.next() else null
        val requestId = requestIdOf(service, key, record, observed, effectiveAnswer?.id, confirmation, driftBucket)
        val sent = trySend(key, Ledger.RECORD_PARKED, mapOf(Ledger.ENTRY to record), requestId)
        recordDelivery(observed, now, effectiveAnswer, sent, confirms, read, confirm)
    }

    private suspend fun publishResolved(resolution: UnsentResolution) {
        // The parking is gone from the ledger and from [published]: only this keeps the resolution to send again, kept
        // before the send, which a stop may cut short.
        val kept = unsent.keep(resolution)
        if (sendResolution(kept)) unsent.delivered(kept)
    }

    private fun unsentOf(key: ParkedKey, parkingId: String, outcome: String, answering: String? = null) =
        unsentResolutionOf(service, key, parkingId, outcome, clock.millis(), ids.next(), answering)

    /** What ends [key]'s [parkingId]: the resolutions of it that wait, an operator's answer say, else a plain one. */
    private fun endOf(key: ParkedKey, parkingId: String): List<UnsentResolution> =
        unsent.of(key, parkingId).ifEmpty { listOf(unsentOf(key, parkingId, LedgerResolution.RESOLVED)) }

    private suspend fun sendResolution(resolution: UnsentResolution): Boolean =
        with(resolution) { trySend(key, Ledger.RECORD_RESOLVED, mapOf(Ledger.RESOLUTION to record), requestId) }

    /**
     * [step], a [sendResolution] of [key] or the ledger read before it, for a retry's lane, which only a fatal error
     * and the caller's own cancellation reach: any other failure, an [Error] or a coroutine the step launched included,
     * is logged and answers null.
     */
    private suspend fun <T> sendResolutionIsolated(key: ParkedKey, step: suspend () -> T): T? {
        var done: T? = null
        val failure = isolatedFailure { done = step() } ?: return done
        Fatals.fatalIn(failure)?.let { throw it }
        if (failure is CancellationException) {
            currentCoroutineContext().ensureActive()
        }
        logger.warn(failure.redacted()) {
            "Failed to publish that ${key.ref} is resolved by ${key.subscription}: the next scan sends it again."
        }
        return null
    }

    /**
     * Sends [body], the record under its member, as the command [command] of [key]'s ops aggregate; false when it
     * failed, which is logged: the next scan sends it again. Only the caller's own cancellation passes: a send that
     * ends with one of its own, a timeout in it say, failed as any other.
     */
    private suspend fun trySend(key: ParkedKey, command: String, body: Any, requestId: String): Boolean {
        val target = opsEntryOf(service, options.context, key)
        return try {
            send(ledgerCommandOf(target, command, body, ids.next(), requestId))
            true
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            currentCoroutineContext().ensureActive()
            val what = { "Failed to publish $command of ${key.ref} by ${key.subscription} to $target." }
            // A scan's round tells of its records together, once while they keep failing.
            val scan = undelivered
            if (scan == null) {
                logger.warn(failure.redacted(), what)
            } else {
                scan += failure
                logger.debug(failure.redacted(), what)
            }
            false
        }
    }

    @InternalWowApi
    companion object {
        /** The operator of the records: the ledger, a framework component. */
        @JvmField
        val OPERATOR: Operator = Operator.system("ledger")

        /** How often an unchanged delivered entry is re-sent for drift reconciliation (#10711). */
        val RECONCILE_INTERVAL: Duration = 24.hours

        /** One-shot confirmation delay after a new or changed entry is first published (#10711). */
        val CONFIRM_DELAY: Duration = 5.minutes

        /** How many parkings of one entry ops was told of are remembered until a later one is confirmed. */
        internal const val MAX_TOLD: Int = 16

        /** How many notices wait behind a send that stalls; past it, they are the scans'. */
        internal const val MAX_QUEUED_NOTICES: Int = 64

        /** How long a retry's resolution holds its aggregate's lane to be sent at once; past it, it is the scans'. */
        internal val IMMEDIATE_TIMEOUT: Duration = 1.seconds

        /** How many retries' resolutions wait for the next scan; past it, the scans find published entries gone. */
        internal const val MAX_PENDING_RESOLUTIONS: Int = 4_096

        private val logger = KotlinLogging.logger {}
    }
}
