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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.security.MessageDigest
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Publishes a service's failure ledger to the ops context: each entry as a
 * [LedgerEntry] to the ops aggregate [Ledger.parkedId] names, through the command topic of
 * [LedgerPublishing.context] ([send]), and each entry that is no longer parked as a [LedgerResolution].
 *
 * - **Where**: the ops aggregate is in the platform's tenant ([Caller.PLATFORM_TENANT]), whatever the tenant of the
 *   aggregate that parked: the entries of every tenant are one place an operator of the platform reads (#7510), never
 *   a tenant's own.
 * - **When**: at once when an entry parks or spends its retries (the node's [ParkedNotifier]), when a retry resolves
 *   one ([resolvedAutomatic]), and when an operator's ledger command acts on one ([parked], [resolved]); of the first
 *   two, what comes while [MAX_QUEUED_NOTICES] wait behind a send that stalls is left to the scans. And on every
 *   [scan], every [LedgerPublishing.interval], the reconciliation loop: every new, changed, or unacknowledged entry
 *   whose partition this node runs ([ParkedOps.owns]) is published, each newly observed or changed entry gets a
 *   one-shot confirmation re-send after [confirm] (healing short cross-node clock skew where ops ignored an older
 *   `recordedAt`), unchanged delivered entries are re-sent once per [reconcile] period (phase-spread by key so
 *   steady-state drift reconciles never burst in one tick; initial scan, restart, and gate reopen still publish all
 *   standing entries), and an entry this node published that has since left the ledger, not to another owner, is
 *   published as resolved. Entries of [LedgerPublishing.context] itself are never self-published by scans, notices or
 *   retries (explicit operator answers still go out and remain tracked until resolved). A
 *   record that is lost (the broker down, the node killed) is retried on the next scan or healed on drift
 *   reconciliation; one entry's failure does not stop the others. A resolution whose send failed is kept in memory as
 *   it was and sent again by each scan of this node, whether or not it still runs the partition, until it is delivered,
 *   the aggregate is published parked again first, or the node stops.
 * - **Idempotence**: a record's request id is a digest of the entry's ops id and its content alone (no wall-clock time
 *   or ledger revision), so a standing entry or pure forward retry progression sent again after a restart or rebalance
 *   reuses the request ops committed already when ops first committed it unsalted (#10711). Witnessed reversible
 *   changes on the same parking (marks, specs, requests), revisited contents, contents past [MAX_PRIOR], and operator
 *   answers (including undelivered answers across a content change) are salted monotonically so ops applies them at
 *   once; each [reconcile] period salts its drift re-send by its restart-stable period bucket so cross-restart or
 *   config-rollback reversions still self-heal within one period. Entries ops committed under a salted id yield no
 *   change once per restart when re-sent unsalted. The ops aggregate ignores a record that changes nothing.
 * - **Operator**: the records are a framework component's, `system:ledger`.
 *
 * After a restart the node no longer knows what it published, nor the resolutions it had not sent yet: an entry
 * resolved while it was down, or whose resolution it had not delivered, stays parked in the ops view until an operator
 * acts on it there, which the owning service answers with [LedgerResolution.NOT_PARKED].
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
    /** One-shot confirmation delay after a new or changed entry is first published, to heal cross-node clock skew. */
    private val confirm: Duration = CONFIRM_DELAY,
) {
    init {
        require(reconcile >= 1.milliseconds) { "Drift reconciliation interval must be at least 1ms." }
        require(!confirm.isNegative()) { "Confirmation delay must not be negative." }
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

    private class Observed(
        val record: LedgerEntry,
        val baseDigest: String,
        val salt: Long = 0L,
        val lastSalt: Long = 0L,
        val prior: HashSet<String>? = null,
        var unanswered: Boolean = false,
        var sentAt: Long? = null,
        var needsConfirm: Boolean = false,
        var confirmAt: Long? = null,
        var pendingAnswer: String? = null,
    )

    /**
     * The resolutions not delivered, their send failed or cut short, by key, each as it was built: every scan sends
     * them again, the same record under the same request id, until one is delivered or the aggregate is published
     * parked again. In memory only: a restart forgets them (see the class).
     */
    private val unsent = HashMap<ParkedKey, Unsent>()

    private class Unsent(val record: LedgerResolution, val requestId: String)

    /** What the records the [scan] under way could not send failed with; null between scans. Under [lock]. */
    private var undelivered: MutableList<Exception>? = null

    /** The places of the notices and the retries' resolutions that wait for their turn to be sent ([queued]). */
    private val queue = Semaphore(MAX_QUEUED_NOTICES)

    /** Hears when an entry parks or spends its retries, and publishes it as it now stands. */
    val notifier: ParkedNotifier = ParkedNotifier { notice: ParkedNotice ->
        queued { parked(ParkedView(notice.entry, notice.spec, notice.group)) }
    }

    /** Runs [publish], or drops it at once while the [queue] is full: the next [scan] tells what the ledger holds. */
    private suspend inline fun queued(publish: () -> Unit) {
        if (!queue.tryAcquire()) return
        try {
            publish()
        } finally {
            queue.release()
        }
    }

    /**
     * Publishes [view]'s entry as parked; [answering], the id of the operator's action this publishes the outcome of,
     * or null. An entry the action left as it was goes under a request id of its own to that action, so ops takes it
     * as the answer it is, not as the entry's first publication again.
     */
    @InternalWowApi
    suspend fun parked(view: ParkedView, answering: String? = null) {
        if (answering == null && view.context == options.context) return
        if (open) lock.withLock { publishParked(view, answering) }
    }

    /** Publishes that [subscription] no longer parks [ref], since [outcome]; [failedAt] and [parkingId] when known. */
    @InternalWowApi
    suspend fun resolved(
        subscription: SubscriptionId,
        ref: AggregateRef,
        outcome: String,
        failedAt: Long? = null,
        parkingId: String? = null,
    ) {
        if (!open) return
        lock.withLock {
            val key = ParkedKey(subscription, ref)
            val known = published.remove(key)?.record
            publishResolved(
                key,
                failedAt ?: known?.failedAt,
                parkingId ?: known?.parkingId?.takeIf { it.isNotEmpty() },
                outcome,
            )
        }
    }

    /**
     * Publishes that a retry resolved [entry], before that retry is answered, so a node that stops before its next
     * [scan] has told of it (#10656). An operator's action that asked for the retry, or waits for it, still holds the
     * entry then ([acting]) and publishes its own outcome: asked again under [lock], as one may begin while this waits.
     */
    internal suspend fun resolvedAutomatic(entry: ParkedAggregate) {
        val key = ParkedKey(entry.subscription, entry.ref)
        if (!open || acting.containsKey(key)) return
        queued {
            lock.withLock {
                val own = entry.subscription.context == options.context
                if (acting.containsKey(key) || own && key !in published) return
                published.remove(key)
                val parkingId = entry.parkingId.takeIf { it.isNotEmpty() }
                publishResolved(key, entry.failedAt, parkingId, LedgerResolution.RESOLVED)
            }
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
        // An ops-only host (such as ops-server) skips ledger reads completely while no operator answer is tracked.
        if (published.isEmpty() && unsent.isEmpty() && parked.subscriptions.all { it.context == options.context }) {
            return
        }
        val seen = HashSet<ParkedKey>()
        var after: ParkedKey? = null
        do {
            val page = parked.list(after = after, limit = ParkedOps.MAX_LIMIT)
            page.entries.forEach { view ->
                val key = ParkedKey(view.id, view.entry.ref)
                if (view.context == options.context && key !in published) return@forEach
                if (view.context == options.context || parked.owns(view)) {
                    seen += key
                    if (!acting.containsKey(key)) {
                        publishParked(view)
                    }
                }
            }
            after = page.next
        } while (after != null)
        (unsent.keys - acting.keys).forEach { key ->
            val resolution = unsent.getValue(key)
            val body = mapOf(Ledger.RESOLUTION to resolution.record)
            if (trySend(key, Ledger.RECORD_RESOLVED, body, resolution.requestId)) {
                unsent.remove(key)
            }
        }
        reconcileUnseen(seen)
    }

    private suspend fun reconcileUnseen(seen: Set<ParkedKey>) {
        (published.keys - seen - acting.keys).forEach { key ->
            val observed = published.getValue(key)
            val current = parked.get(key.subscription, key.ref)
            when {
                current == null -> {
                    publishResolved(
                        key,
                        observed.record.failedAt,
                        observed.record.parkingId.takeIf { it.isNotEmpty() },
                        LedgerResolution.RESOLVED,
                    )
                    published.remove(key)
                }
                observed.pendingAnswer != null || observed.sentAt == null -> {
                    // Retry an undelivered operator answer or send even when another node owns the partition;
                    // once delivered, hand tracking back to that owner.
                    publishParked(current)
                    if (published[key]?.let { it.pendingAnswer == null && it.sentAt != null } == true) {
                        published.remove(key)
                    }
                }
                else -> published.remove(key)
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
                published.values.forEach { it.sentAt = null }
                open = true
            }
            logger.info { "${options.context} takes the failure ledger now: $service publishes it (the ops publication)." }
            scanRound()
        } else {
            open = false
            logger.info { "${options.context} does not take the failure ledger: $service stops publishing it." }
        }
    }

    private suspend fun publishParked(view: ParkedView, answering: String? = null) {
        val key = ParkedKey(view.id, view.entry.ref)
        val now = clock.millis()
        val record = view.toLedgerEntry(service, now)
        // A parking published after a resolution not sent yet is a later one, which supersedes it.
        unsent.remove(key)
        val content = record.copyWith(recordedAt = 0)
        val before = published[key]
        val unchanged = before?.takeIf { it.record == content }
        val answers = answering != null || before != null && (before.pendingAnswer != null || before.unanswered)
        val observed = unchanged ?: observe(key, content, before, now, answers)
        published[key] = observed
        // The scans publish an unchanged entry under the request id of its first publication: ops passes them over.
        // An operator answer whose send failed stays pending on the entry until a scan delivers it (#9042).
        val effectiveAnswer = if (unchanged != null) answering ?: unchanged.pendingAnswer else null
        val driftBucket = if (effectiveAnswer == null) driftBucketOf(key, observed, now) else null
        val sendDue = observed.sentAt == null || confirmDue(observed, now) || driftBucket != null
        if (effectiveAnswer == null && !sendDue) {
            return
        }
        val requestId = requestIdOf(key, observed, effectiveAnswer, driftBucket)
        val sent = trySend(key, Ledger.RECORD_PARKED, mapOf(Ledger.ENTRY to record), requestId)
        recordDelivery(observed, now, effectiveAnswer, sent)
    }

    private fun observe(
        key: ParkedKey,
        content: LedgerEntry,
        before: Observed?,
        now: Long,
        answers: Boolean,
    ): Observed {
        val baseDigest = digest(key, CommandBodyJson.text(content), 0L)
        val earlier = before?.takeIf { it.record.parkingId == content.parkingId }
        val prior = earlier?.let { last ->
            (last.prior ?: HashSet()).also { if (it.size < MAX_PRIOR) it += last.baseDigest }
        }
        val revisited = prior != null && (prior.size >= MAX_PRIOR || baseDigest in prior)
        val reversible = earlier != null && !isForwardRetry(earlier.record, content)
        val lastSalt = earlier?.lastSalt ?: 0L
        // Later than any salt before it even when the clock stands still or goes back, and so never 0.
        val salt = if (answers || revisited || reversible) maxOf(now, lastSalt + 1L) else 0L
        val nextLast = maxOf(lastSalt, salt)
        return Observed(content, baseDigest, salt, nextLast, prior, answers, needsConfirm = confirm.isPositive())
    }

    /** Whether [after] is a pure forward retry progression of [before] on the same parking. */
    private fun isForwardRetry(before: LedgerEntry, after: LedgerEntry): Boolean =
        after.retries > before.retries && after.fromVersion >= before.fromVersion &&
            after.recoverable == before.recoverable && after.retrySpec == before.retrySpec &&
            after.request == before.request && after.skipOnly == before.skipOnly &&
            after.reason == before.reason && after.failedAt == before.failedAt

    /** The request id [observed] is published under: its own, an operator [answer]'s, or a [driftBucket]'s. */
    private fun requestIdOf(key: ParkedKey, observed: Observed, answer: String?, driftBucket: Long?): String {
        if (answer == null && driftBucket == null && observed.salt == 0L) {
            return observed.baseDigest
        }
        val text = CommandBodyJson.text(observed.record)
        val payload = when {
            answer != null -> "$text\nanswering:$answer"
            driftBucket != null -> "$text\nreconcile:$driftBucket"
            else -> text
        }
        return digest(key, payload, if (driftBucket != null) 0L else observed.salt)
    }

    private fun recordDelivery(observed: Observed, now: Long, effectiveAnswer: String?, sent: Boolean) {
        if (sent) {
            observed.sentAt = now
            observed.unanswered = false
            if (observed.needsConfirm) {
                val confirmAt = observed.confirmAt
                if (confirmAt == null) {
                    // Arm the one-shot confirmation from the first successful delivery (plain or operator answer).
                    observed.confirmAt = now + confirm.inWholeMilliseconds
                } else if (effectiveAnswer == null && now >= confirmAt) {
                    observed.confirmAt = null
                    observed.needsConfirm = false
                }
            }
        }
        if (effectiveAnswer != null) {
            observed.pendingAnswer = if (sent) null else effectiveAnswer
        }
    }

    private fun confirmDue(observed: Observed, now: Long): Boolean = observed.confirmAt?.let { now >= it } == true

    private fun driftBucketOf(key: ParkedKey, observed: Observed, now: Long): Long? {
        val sentAt = observed.sentAt ?: return null
        if (confirmDue(observed, now)) return null
        val period = reconcile.inWholeMilliseconds
        val phase = Math.floorMod(key.hashCode().toLong(), period)
        val bucket = Math.floorDiv(now + phase, period)
        return bucket.takeIf { it != Math.floorDiv(sentAt + phase, period) }
    }

    private suspend fun publishResolved(key: ParkedKey, failedAt: Long?, parkingId: String?, outcome: String) {
        val record = LedgerResolution(
            service = service,
            context = key.subscription.context,
            subscription = key.subscription.name,
            aggregate = LedgerAggregate.of(key.ref),
            failedAt = failedAt,
            outcome = outcome,
            resolvedAt = clock.millis(),
            parkingId = parkingId,
        )
        // A parking is resolved once; its parkingId (or failure time fallback) tells it from the next one.
        val requestId = digest(key, "resolved:${parkingId ?: failedAt ?: record.resolvedAt}", 0)
        // The entry is gone from the ledger and from [published]: only this keeps the resolution to send again, kept
        // before the send, which a stop may cut short.
        unsent[key] = Unsent(record, requestId)
        if (trySend(key, Ledger.RECORD_RESOLVED, mapOf(Ledger.RESOLUTION to record), requestId)) {
            unsent.remove(key)
        }
    }

    /**
     * Sends [body], the record under its member, as the command [command] of [key]'s ops aggregate; false when it
     * failed, which is logged: the next scan sends it again. Only the caller's own cancellation passes: a send that
     * ends with one of its own, a timeout in it say, failed as any other.
     */
    private suspend fun trySend(key: ParkedKey, command: String, body: Any, requestId: String): Boolean {
        val target = AggregateType(options.context, Ledger.PARKED)
            .ref(Caller.PLATFORM_TENANT, parkedIdOf(key))
        return try {
            send(
                CommandWire(
                    type = "${target.type}.$command",
                    id = ids.next(),
                    requestId = requestId,
                    ref = target,
                    body = CommandBodyJson.tree(body),
                    operator = OPERATOR,
                ),
            )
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

    private fun parkedIdOf(key: ParkedKey): String =
        Ledger.parkedId(service, key.subscription.context, key.subscription.name, key.ref)

    private fun digest(key: ParkedKey, content: String, salt: Long): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("${parkedIdOf(key)}\n$content\n$salt".toByteArray())
        // The framework's own request id, `wow:ledger:<sha-256>`: no caller's request id may start with it (#7064).
        return "${DerivedIds.PREFIX}ledger:" + bytes.joinToString("") { "%02x".format(it) }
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

        /** How many contents of one parking are remembered to tell one that comes back; past it, each may be one. */
        internal const val MAX_PRIOR: Int = 64

        /** How many notices and retries' resolutions wait behind a send that stalls; past it, they are the scans'. */
        internal const val MAX_QUEUED_NOTICES: Int = 64

        private val logger = KotlinLogging.logger {}
    }
}
