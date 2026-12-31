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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.LedgerRetrySpec
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.json.CommandBodyJson
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where and how often a service publishes its failure ledger: to the `parked` aggregate of [context],
 * through its command topic, scanning the ledger every [interval]. [automatic] publishes only while that command topic
 * exists on the broker: the ops service creates it, so it exists once ops is deployed.
 */
@InternalWowApi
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

    @InternalWowApi
    companion object {
        val DEFAULT_INTERVAL: Duration = 30.seconds
    }
}

/** This view's entry, as [service] publishes it at [now]. */
internal fun ParkedView.toLedgerEntry(service: String, now: Long): LedgerEntry = LedgerEntry(
    service = service,
    context = context,
    subscription = entry.subscription.name,
    aggregate = LedgerAggregate.of(entry.ref),
    parkingId = entry.parkingId,
    fromVersion = entry.fromVersion,
    fromPosition = entry.fromPosition,
    skipOnly = entry.skipOnly,
    reason = entry.reason,
    failedAt = entry.failedAt,
    retries = entry.retries,
    lastRetryAt = entry.lastRetryAt,
    retrySpec = LedgerRetrySpec(
        maxRetries = spec.maxRetries,
        initialBackoff = spec.initialBackoff.toIsoString(),
        claimTtl = spec.claimTtl.toIsoString(),
        applied = entry.retrySpec != null,
    ),
    recoverable = WireNames.of(entry.recoverable),
    request = entry.request?.let(WireNames::of) ?: entry.unknownRequest,
    status = WireNames.of(status),
    nextRetryAt = nextRetryAt,
    recordedAt = now,
)

/**
 * An entry as a [LedgerPublisher] published it last: its content, what its request ids are made of, its delivery, and
 * the parkings of it ops was [told] of, this one among them.
 */
internal class Observed(
    val record: LedgerEntry,
    val baseDigest: String,
    val told: ToldParkings,
    val salt: Long = 0L,
    val lastSalt: Long = 0L,
    val prior: HashSet<String>? = null,
    var unanswered: Boolean = false,
    var sentAt: Long? = null,
    var needsConfirm: Boolean = false,
    var confirmAt: Long? = null,
    var pendingAnswer: String? = null,
) {
    /**
     * Whether ops surely has the parking [parkingId] as this node published it: nothing of it is left to send, so
     * another node that runs its partition now goes on alone.
     */
    fun settled(parkingId: String): Boolean =
        record.parkingId == parkingId && sentAt != null && pendingAnswer == null && !needsConfirm

    /** Sends it again as a restart would, under its own request id, and a confirmation still to come after that. */
    fun resend() {
        sentAt = null
        confirmAt = null
    }
}

/**
 * The parkings of one entry a [LedgerPublisher] told ops of, or tried to, and has not told it the end of, in the order
 * it did: whoever told ops of a parking tells it that it ended too, under that parking's own id. One whose send failed
 * is among them, as it may have arrived all the same.
 *
 * Ops holds the last of them that arrived, so an earlier one is forgotten once a later one is [confirmed]. Of more than
 * [LedgerPublisher.MAX_TOLD] the first leaves, for the publisher to end on its own ([add]), but never the last one
 * surely delivered, which ops may still hold.
 */
internal class ToldParkings {
    private val ids = LinkedHashSet<String>()

    /** The last one a send that was delivered told ops of. */
    private var lastDelivered: String? = null

    /** The one told last, once ops surely holds it: its confirmation was delivered, or its first record without one. */
    var confirmed: String? = null
        private set

    fun isEmpty(): Boolean = ids.isEmpty()

    fun toList(): List<String> = ids.toList()

    operator fun contains(parkingId: String): Boolean = parkingId in ids

    /**
     * Ops is told of [parkingId] now. Answers the parkings that leave for it, each of which the publisher ends on its
     * own: one whose send failed may have arrived all the same.
     */
    fun add(parkingId: String): List<String> {
        if (confirmed != parkingId) {
            confirmed = null
        }
        ids -= parkingId
        ids += parkingId
        val evicted = ids.filter { it != lastDelivered && it != parkingId }
            .take((ids.size - LedgerPublisher.MAX_TOLD).coerceAtLeast(0))
        ids -= evicted.toSet()
        return evicted
    }

    /** A record of [parkingId], the one told last, was delivered; [confirms] when ops surely holds it since. */
    fun delivered(parkingId: String, confirms: Boolean) {
        lastDelivered = parkingId
        if (confirms) {
            confirmed = parkingId
            ids.retainAll(setOf(parkingId))
        }
    }

    /** Ops is told that [parkingId] ended. */
    fun remove(parkingId: String) {
        ids -= parkingId
    }
}

/** One parking of an entry: what a resolution ends. */
internal data class ParkingKey(val key: ParkedKey, val parkingId: String)

/** The parking the ledger holds [key] as now, whichever node runs it; null when [key] is not parked. */
internal suspend fun ParkedOps.standing(key: ParkedKey): String? = get(key.subscription, key.ref)?.entry?.parkingId

/** Whether the ledger holds [key] as [parkingId] now: a parking's id is its own, so one that left never comes back. */
internal suspend fun ParkedOps.holds(key: ParkedKey, parkingId: String): Boolean = standing(key) == parkingId

/** Leaves [resolution] of [parking] to the next scan, unless [LedgerPublisher.MAX_PENDING_RESOLUTIONS] others wait. */
internal fun ConcurrentHashMap<ParkingKey, UnsentResolution>.postpone(
    parking: ParkingKey,
    resolution: UnsentResolution,
) {
    if (containsKey(parking) || size < LedgerPublisher.MAX_PENDING_RESOLUTIONS) put(parking, resolution)
}

/**
 * A resolution not delivered yet, as it was built: each send of it is the same [record] under the same [requestId].
 * [slotKey] is what it tells of its entry, the end of a parking or an operator's answer about one: made again while it
 * waits, it is this one still, until [UnsentResolutions.renew] puts one of another request id in its place.
 */
internal class UnsentResolution(
    val key: ParkedKey,
    val record: LedgerResolution,
    val slotKey: String,
    val requestId: String,
)

/**
 * The resolutions a [LedgerPublisher] has not delivered, by entry and in the order they were made: each parking's, and
 * each operator's answer about one, its own, so a later one never takes the place of an earlier one.
 */
internal class UnsentResolutions {
    private val byKey = LinkedHashMap<ParkedKey, LinkedHashMap<String, UnsentResolution>>()

    fun isEmpty(): Boolean = byKey.isEmpty()

    fun toList(): List<UnsentResolution> = byKey.values.flatMap { it.values }

    /** Those of [key]'s parking [parkingId], an operator's answers among them. */
    fun of(key: ParkedKey, parkingId: String): List<UnsentResolution> =
        byKey[key]?.values.orEmpty().filter { it.record.parkingId == parkingId }

    /** Whether [resolution] itself is kept still. */
    operator fun contains(resolution: UnsentResolution): Boolean =
        byKey[resolution.key]?.get(resolution.slotKey) === resolution

    /** Keeps [resolution] until it is delivered; the one of its slot kept already, when there is one. */
    fun keep(resolution: UnsentResolution): UnsentResolution =
        byKey.getOrPut(resolution.key) { LinkedHashMap() }.getOrPut(resolution.slotKey) { resolution }

    /**
     * Puts in the place of each of [key]'s parking [parkingId] the same one under another request id, [requestIdOf] it:
     * ops is told of the parking again, and passes over a request it took before, though the send of that one failed.
     */
    fun renew(key: ParkedKey, parkingId: String, requestIdOf: (UnsentResolution) -> String) {
        of(key, parkingId).forEach {
            byKey.getValue(key)[it.slotKey] = UnsentResolution(key, it.record, it.slotKey, requestIdOf(it))
        }
    }

    /** Forgets [resolution] itself, which was delivered: the next one of its slot has a request id of its own. */
    fun delivered(resolution: UnsentResolution) {
        val kept = byKey[resolution.key] ?: return
        kept.values.removeAll { it === resolution }
        if (kept.isEmpty()) {
            byKey.remove(resolution.key)
        }
    }
}

/**
 * The resolution [outcome] of [key]'s parking [parkingId], which [service] publishes as of [resolvedAt], its request id
 * made of [once], an id new for each; [answering] the id of the operator's action it answers, or null.
 */
internal fun unsentResolutionOf(
    service: String,
    key: ParkedKey,
    parkingId: String,
    outcome: String,
    resolvedAt: Long,
    once: String,
    answering: String? = null,
): UnsentResolution {
    val record = LedgerResolution(
        service = service,
        context = key.subscription.context,
        subscription = key.subscription.name,
        aggregate = LedgerAggregate.of(key.ref),
        parkingId = parkingId,
        outcome = outcome,
        resolvedAt = resolvedAt,
    )
    val slotKey = "resolved:$parkingId" + answering?.let { "\nanswering:$it" }.orEmpty()
    return UnsentResolution(key, record, slotKey, resolutionRequestId(service, key, slotKey, once))
}

/**
 * The request id of [service]'s resolution [slotKey] of [key], made of [once], an id new for each: never one ops took
 * before. Ops remembers only the last parkings it saw resolved, so a late notice of an older one opens it again, and
 * only a request ops did not take ends it then. Told twice, a parking ends once all the same: ops passes over the end
 * of one it holds resolved.
 */
internal fun resolutionRequestId(service: String, key: ParkedKey, slotKey: String, once: String): String =
    ledgerDigest(service, key, "$slotKey\n$once", 0L)

/**
 * Whether an entry whose content changed goes under a request id ops never saw, after it was published as [before]:
 * [answering] an operator's action, or while an answer before was not delivered; or telling ops again of the parking
 * [parkingId] after it was told of another one since, which its first request id, taken already, would not do.
 */
internal fun goesAnew(before: Observed?, parkingId: String, answering: String?): Boolean {
    if (answering != null) return true
    if (before == null) return false
    return before.pendingAnswer != null || before.unanswered ||
        before.record.parkingId != parkingId && parkingId in before.told
}

/** The id of the ops aggregate that [service]'s entry of [key] is. */
internal fun parkedIdOf(service: String, key: ParkedKey): String =
    Ledger.parkedId(service, key.subscription.context, key.subscription.name, key.ref)

/** The ops aggregate, of the ops context [context], that [service]'s entry of [key] is: in the platform's tenant. */
internal fun opsEntryOf(service: String, context: String, key: ParkedKey): AggregateRef =
    AggregateType(context, Ledger.PARKED).ref(Caller.PLATFORM_TENANT, parkedIdOf(service, key))

/** The command [command] of the ops aggregate [target] with [body], the record under its member, as the ledger sends it. */
internal fun ledgerCommandOf(target: AggregateRef, command: String, body: Any, id: String, requestId: String) =
    CommandWire(
        type = "${target.type}.$command",
        id = id,
        requestId = requestId,
        ref = target,
        body = CommandBodyJson.tree(body),
        operator = LedgerPublisher.OPERATOR,
    )

/** The request id of [content] published of [service]'s entry of [key], told by [salt] from the same content before. */
internal fun ledgerDigest(service: String, key: ParkedKey, content: String, salt: Long): String {
    val bytes = MessageDigest.getInstance("SHA-256")
        .digest("${parkedIdOf(service, key)}\n$content\n$salt".toByteArray())
    // The framework's own request id, `wow:ledger:<sha-256>`: no caller's request id may start with it (#7064).
    return "${DerivedIds.PREFIX}ledger:" + bytes.joinToString("") { "%02x".format(it) }
}

/**
 * [key]'s entry with its new [content], after it was [before]: salted when it goes [anew] ([goesAnew]), comes back to a
 * content published before, or is no pure forward retry; [confirms] when its first delivery is sent once more.
 */
internal fun observeEntry(
    service: String,
    key: ParkedKey,
    content: LedgerEntry,
    before: Observed?,
    now: Long,
    anew: Boolean,
    confirms: Boolean,
): Observed {
    val baseDigest = ledgerDigest(service, key, CommandBodyJson.text(content), 0L)
    val earlier = before?.takeIf { it.record.parkingId == content.parkingId }
    val prior = earlier?.let { last ->
        (last.prior ?: HashSet()).also { if (it.size < LedgerPublisher.MAX_PRIOR) it += last.baseDigest }
    }
    val revisited = prior != null && (prior.size >= LedgerPublisher.MAX_PRIOR || baseDigest in prior)
    val reversible = earlier != null && !isForwardRetry(earlier.record, content)
    // Of whichever parking was published last: ops may be told of one again after another.
    val lastSalt = before?.lastSalt ?: 0L
    // Later than any salt before it even when the clock stands still or goes back, and so never 0.
    val salt = if (anew || revisited || reversible) maxOf(now, lastSalt + 1L) else 0L
    val nextLast = maxOf(lastSalt, salt)
    val told = before?.told ?: ToldParkings()
    return Observed(content, baseDigest, told, salt, nextLast, prior, unanswered = anew, needsConfirm = confirms)
}

/** Whether [after] is a pure forward retry progression of [before] on the same parking. */
private fun isForwardRetry(before: LedgerEntry, after: LedgerEntry): Boolean =
    after.retries > before.retries && after.fromVersion >= before.fromVersion &&
        after.recoverable == before.recoverable && after.retrySpec == before.retrySpec &&
        after.request == before.request && after.skipOnly == before.skipOnly &&
        after.reason == before.reason && after.failedAt == before.failedAt

/**
 * The request id [observed] goes under when the publisher [publisherId] sends it: that of an operator's [answer], of a
 * [confirmation], by an id new for each, of a [driftBucket], or its own.
 *
 * - An unsalted content's own is of the content alone, so a restart or another node sends the same.
 * - A salted one names its publisher too: two nodes may salt one content in the same millisecond, and ops would pass
 *   over the later request, though it took another parking in between.
 * - A [confirmation]'s is one no publisher sent before: ops passes over a request it took already, whatever it holds by
 *   now, and one passed over would confirm nothing.
 */
internal fun requestIdOf(
    service: String,
    key: ParkedKey,
    observed: Observed,
    publisherId: String,
    answer: String?,
    confirmation: String?,
    driftBucket: Long?,
): String {
    val sending = when {
        answer != null -> "answering:$answer\npublisher:$publisherId"
        confirmation != null -> "confirm:$confirmation"
        driftBucket != null -> "reconcile:$driftBucket"
        observed.salt != 0L -> "publisher:$publisherId"
        else -> return observed.baseDigest
    }
    val content = "${CommandBodyJson.text(observed.record)}\n$sending"
    return ledgerDigest(service, key, content, if (driftBucket != null) 0L else observed.salt)
}

/**
 * Records in [observed] whether its send at [now], of [effectiveAnswer] if any, was [sent]; [confirms] when it is the
 * confirmation, else that is due [confirm] after the first delivery, and stays due. Only one a scan [read] from the
 * ledger confirms its parking: a notice may come after that one ended.
 */
internal fun recordDelivery(
    observed: Observed,
    now: Long,
    effectiveAnswer: String?,
    sent: Boolean,
    confirms: Boolean,
    read: Boolean,
    confirm: Duration,
) {
    if (sent) {
        observed.sentAt = now
        observed.unanswered = false
        if (confirms && read) {
            observed.confirmAt = null
            observed.needsConfirm = false
        } else if (observed.needsConfirm && observed.confirmAt == null) {
            // Arm the one-shot confirmation from the first successful delivery (plain or operator answer).
            observed.confirmAt = now + confirm.inWholeMilliseconds
        }
        // Another content of a parking ops surely holds needs no confirmation for that.
        val parkingId = observed.record.parkingId
        val held = !observed.needsConfirm || observed.told.confirmed == parkingId
        observed.told.delivered(parkingId, confirms = read && held)
    }
    if (effectiveAnswer != null) {
        observed.pendingAnswer = if (sent) null else effectiveAnswer
    }
}

/** Whether [observed]'s one-shot confirmation is due at [now]. */
internal fun confirmDue(observed: Observed, now: Long): Boolean = observed.confirmAt?.let { now >= it } == true

/** The [reconcile] period [observed] is due to be sent again in at [now], null when it was sent in it already. */
internal fun driftBucketOf(key: ParkedKey, observed: Observed, now: Long, reconcile: Duration): Long? {
    val sentAt = observed.sentAt ?: return null
    if (confirmDue(observed, now)) return null
    val period = reconcile.inWholeMilliseconds
    val phase = Math.floorMod(key.hashCode().toLong(), period)
    val bucket = Math.floorDiv(now + phase, period)
    return bucket.takeIf { it != Math.floorDiv(sentAt + phase, period) }
}
