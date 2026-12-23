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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.LedgerRetrySpec
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.security.MessageDigest
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Where and how often a service publishes its failure ledger: to the `parked` aggregate of [context],
 * through its command topic, scanning the ledger every [interval]. [automatic] publishes only while that command topic
 * exists on the broker: the ops service creates it, so it exists once ops is deployed.
 */
@Poko
class LedgerPublishing @InternalWowApi constructor(
    val context: String = Ledger.OPS_CONTEXT,
    val interval: Duration = DEFAULT_INTERVAL,
    val automatic: Boolean = false,
) {
    init {
        require(context.isNotBlank()) { "The ledger is published to a context." }
        require(interval.isPositive()) { "The ledger is scanned at a positive interval." }
    }

    companion object {
        /** A LedgerPublishing of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            context: String = Ledger.OPS_CONTEXT,
            interval: Duration = DEFAULT_INTERVAL,
            automatic: Boolean = false
        ): LedgerPublishing = LedgerPublishing(
            context,
            interval,
            automatic
        )

        val DEFAULT_INTERVAL: Duration = 30.seconds
    }
}

/**
 * Publishes a service's failure ledger to the ops context: each entry as a
 * [LedgerEntry] to the ops aggregate [Ledger.parkedId] names, through the command topic of
 * [LedgerPublishing.context] ([send]), and each entry that is no longer parked as a [LedgerResolution].
 *
 * - **Where**: the ops aggregate is in the platform's tenant ([Caller.PLATFORM_TENANT]), whatever the tenant of the
 *   aggregate that parked: the entries of every tenant are one place an operator of the platform reads (#7510), never
 *   a tenant's own.
 * - **When**: at once when an entry parks or spends its retries (the node's [ParkedNotifier]), and when an operator's
 *   ledger command acts on one ([parked], [resolved]); and on every [scan], every [LedgerPublishing.interval], the
 *   reconciliation loop: every entry whose partition this node runs ([ParkedOps.owns]) that changed, was not
 *   delivered yet, has a pending operator answer, or is due for periodic drift reconciliation
 *   ([DEFAULT_DRIFT_RECONCILE_INTERVAL]) is published, and an entry this node published that has since left the
 *   ledger, not to another owner, is published as resolved. Unchanged entries already delivered are skipped between
 *   drift reconciliations, avoiding repeated redundant writes to `wow.ops.commands`, and delivery marks are cleared
 *   whenever ops availability transitions back to open so recovery after a broker or ops reset stays intact. A record
 *   that is lost (the broker down, the node killed) is so published again; one entry's failure does not stop the
 *   others. A resolution whose send failed is kept in memory as it was and sent again by each scan of this node,
 *   whether or not it still runs the partition, until it is delivered, the aggregate is published parked again first,
 *   or the node stops.
 * - **Idempotence**: a record's request id is deterministic: a digest of the entry's ops id and its content, and of
 *   when this node first saw that content, so a record sent twice is one request to the ops aggregate, while an entry
 *   that comes back to an earlier content (an operator's request taken, say) is a new request. The ops aggregate
 *   ignores a record that changes nothing, so the records a scan sends again leave its log as it is.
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
    /** How often an unchanged delivered entry is re-published as a slow drift reconciliation. */
    private val driftReconcileInterval: Duration = DEFAULT_DRIFT_RECONCILE_INTERVAL,
) {
    private val lock = Mutex()

    /** Whether the records are sent: always without [available], else as it last said. */
    @Volatile
    var open: Boolean = available == null
        private set

    @Volatile
    private var gate: Job? = null

    /** The entries this node published as parked, by key: what it published and when it first saw that content. */
    private val published = HashMap<ParkedKey, Observed>()

    /**
     * The entries an operator's action is acting on ([acting]), with how many actions: a scan leaves them to the
     * action, which publishes what came of it.
     */
    private val acting = ConcurrentHashMap<ParkedKey, Int>()

    @Volatile
    private var loop: Job? = null

    private class Observed(
        val record: LedgerEntry,
        val at: Long,
        var delivered: Boolean = false,
        var deliveredAt: Long = 0L,
        var pendingAnswer: String? = null,
    )

    /**
     * The resolutions whose send failed, by key, each as it was built: every scan sends them again, the same record
     * under the same request id, until one is delivered or the aggregate is published parked again. In memory only: a
     * restart forgets them (see the class).
     */
    private val unsent = HashMap<ParkedKey, Unsent>()

    private class Unsent(val record: LedgerResolution, val requestId: String)

    /** Hears when an entry parks or spends its retries, and publishes it as it now stands. */
    val notifier: ParkedNotifier = ParkedNotifier { notice: ParkedNotice ->
        parked(ParkedView(notice.entry, notice.spec, notice.group))
    }

    /**
     * Publishes [view]'s entry as parked; [answering], the id of the operator's action this publishes the outcome of,
     * or null. An entry the action left as it was goes under a request id of its own to that action, so ops takes it
     * as the answer it is, not as the entry's first publication again.
     */
    @InternalWowApi
    suspend fun parked(view: ParkedView, answering: String? = null) {
        if (open) lock.withLock { publishParked(view, answering) }
    }

    /** Publishes that [subscription] no longer parks [ref], since [outcome]; [failedAt] the parking's, when known. */
    @InternalWowApi
    suspend fun resolved(
        subscription: SubscriptionId,
        ref: AggregateRef,
        outcome: String,
        failedAt: Long? = null,
    ) {
        if (!open) return
        lock.withLock {
            val key = ParkedKey(subscription, ref)
            val known = published.remove(key)?.record
            publishResolved(key, failedAt ?: known?.failedAt, outcome)
        }
    }

    /**
     * Runs [action], an operator's action on [subscription]'s entry of [ref] that publishes what came of it, while
     * the scans leave the entry alone: a scan between the action resolving the entry and publishing its outcome would
     * otherwise publish it as [LedgerResolution.RESOLVED] first, and the ops view keeps the first resolution.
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
     * Publishes every entry whose partition this node runs, and as resolved each one it published before that has
     * left the ledger since; an entry an operator's action is acting on is the action's to publish.
     */
    suspend fun scan() {
        if (!open) return
        lock.withLock {
            val seen = HashSet<ParkedKey>()
            var after: ParkedKey? = null
            do {
                val page = parked.list(after = after, limit = ParkedOps.MAX_LIMIT)
                page.entries.forEach { view ->
                    val key = ParkedKey(view.id, view.entry.ref)
                    if (parked.owns(key.subscription, key.ref)) {
                        seen += key
                        if (!acting.containsKey(key)) {
                            publishParked(view, fromScan = true)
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
            (published.keys - seen - acting.keys).forEach { key ->
                val gone = published.getValue(key).record
                // An entry whose partition moved to another node is that node's to publish now.
                if (parked.get(key.subscription, key.ref) == null) {
                    publishResolved(key, gone.failedAt, LedgerResolution.RESOLVED)
                }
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
                refresh(ask)
                delay(availability)
            }
        }
        loop = CoroutineScope(context).launchLoop("ledger scan of $service") {
            try {
                scan()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                logger.warn(failure) { "Failed to scan the ledger of $service for ${options.context}." }
            }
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

    /** Asks [ask] whether the ops context can take the records, opening or closing the gate; scans once it opens. */
    @Suppress("TooGenericExceptionCaught") // A failed check keeps the gate as it is; the next one asks again.
    internal suspend fun refresh(ask: suspend () -> Boolean) {
        val now = try {
            ask()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to check whether ${options.context} takes the ledger of $service." }
            return
        }
        if (now == open) {
            return
        }
        open = now
        if (now) {
            logger.info { "${options.context} takes the failure ledger now: $service publishes it (the ops publication)." }
            // Reset delivery tracking on false -> true so every currently parked entry re-syncs after ops returns.
            lock.withLock { published.values.forEach { it.delivered = false } }
            try {
                scan()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(failure) { "Failed to scan the ledger of $service for ${options.context}." }
            }
        } else {
            logger.info { "${options.context} does not take the failure ledger: $service stops publishing it." }
        }
    }

    private suspend fun publishParked(view: ParkedView, answering: String? = null, fromScan: Boolean = false) {
        val entry = view.entry
        val key = ParkedKey(view.id, entry.ref)
        val now = clock.millis()
        val record = LedgerEntry(
            service = service,
            context = view.context,
            subscription = entry.subscription.name,
            aggregate = LedgerAggregate.of(entry.ref),
            fromVersion = entry.fromVersion,
            fromPosition = entry.fromPosition,
            skipOnly = entry.skipOnly,
            reason = entry.reason,
            failedAt = entry.failedAt,
            retries = entry.retries,
            lastRetryAt = entry.lastRetryAt,
            retrySpec = LedgerRetrySpec(
                maxRetries = view.spec.maxRetries,
                initialBackoff = view.spec.initialBackoff.toIsoString(),
                claimTtl = view.spec.claimTtl.toIsoString(),
                applied = entry.retrySpec != null,
            ),
            recoverable = WireNames.of(entry.recoverable),
            request = entry.request?.let(WireNames::of) ?: entry.unknownRequest,
            status = WireNames.of(view.status),
            nextRetryAt = view.nextRetryAt,
            recordedAt = now,
        )
        // A parking published after a resolution not sent yet is a later one, which supersedes it.
        unsent.remove(key)
        val content = record.copyWith(recordedAt = 0)
        val unchanged = published[key]?.takeIf { it.record == content }
        val observed = unchanged ?: Observed(content, now)
        published[key] = observed
        // An operator answer whose send failed stays pending on the entry until a scan delivers it (#9042).
        val effectiveAnswer = if (unchanged != null) answering ?: unchanged.pendingAnswer else null
        if (fromScan && shouldSkipUnchanged(unchanged, effectiveAnswer, now)) {
            return
        }
        val answer = if (effectiveAnswer != null) "\nanswering:$effectiveAnswer" else ""
        // The text the record is sent as ([trySend]), so an unchanged record keeps its request id.
        val requestId = digest(key, CommandBodyJson.text(content) + answer, observed.at)
        val sent = trySend(key, Ledger.RECORD_PARKED, mapOf(Ledger.ENTRY to record), requestId)
        observed.delivered = sent
        if (sent) {
            observed.deliveredAt = now
        }
        if (effectiveAnswer != null) {
            observed.pendingAnswer = if (sent) null else effectiveAnswer
        }
    }

    private fun shouldSkipUnchanged(unchanged: Observed?, effectiveAnswer: String?, now: Long): Boolean {
        if (unchanged == null || !unchanged.delivered || effectiveAnswer != null) {
            return false
        }
        val elapsed = now - unchanged.deliveredAt
        return elapsed >= 0L && elapsed < driftReconcileInterval.inWholeMilliseconds
    }

    private suspend fun publishResolved(key: ParkedKey, failedAt: Long?, outcome: String) {
        val record = LedgerResolution(
            service = service,
            context = key.subscription.context,
            subscription = key.subscription.name,
            aggregate = LedgerAggregate.of(key.ref),
            failedAt = failedAt,
            outcome = outcome,
            resolvedAt = clock.millis(),
        )
        // A parking is resolved once; its failure time tells it from the next one of the same aggregate.
        val requestId = digest(key, "resolved:${failedAt ?: record.resolvedAt}", 0)
        unsent.remove(key)
        if (!trySend(key, Ledger.RECORD_RESOLVED, mapOf(Ledger.RESOLUTION to record), requestId)) {
            // The entry is gone from the ledger and from [published]: only this keeps the resolution to send again.
            unsent[key] = Unsent(record, requestId)
        }
    }

    /**
     * Sends [body], the record under its member, as the command [command] of [key]'s ops aggregate; false when it
     * failed, which is logged: the next scan sends it again.
     */
    private suspend fun trySend(key: ParkedKey, command: String, body: Any, requestId: String): Boolean {
        val target = AggregateType(options.context, Ledger.PARKED)
            .ref(Caller.PLATFORM_TENANT, parkedIdOf(key))
        val wire = CommandWire(
            type = "${target.type}.$command",
            id = ids.next(),
            requestId = requestId,
            ref = target,
            body = CommandBodyJson.tree(body),
            operator = OPERATOR,
        )
        return try {
            send(wire)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            logger.warn(failure) { "Failed to publish $command of ${key.ref} by ${key.subscription} to $target." }
            false
        }
    }

    private fun parkedIdOf(key: ParkedKey): String =
        Ledger.parkedId(service, key.subscription.context, key.subscription.name, key.ref)

    private fun digest(key: ParkedKey, content: String, at: Long): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest("${parkedIdOf(key)}\n$content\n$at".toByteArray())
        // The framework's own request id, `wow:ledger:<sha-256>`: no caller's request id may start with it (#7064).
        return "${DerivedIds.PREFIX}ledger:" + bytes.joinToString("") { "%02x".format(it) }
    }

    @InternalWowApi
    companion object {
        /** The operator of the records: the ledger, a framework component. */
        @JvmField
        val OPERATOR: Operator = Operator.system("ledger")

        /** How often an unchanged delivered entry is re-published to heal broker or ops resets. */
        val DEFAULT_DRIFT_RECONCILE_INTERVAL: Duration = 1.hours

        private val logger = KotlinLogging.logger {}
    }
}
