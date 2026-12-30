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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.LedgerRetrySpec
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.runtime.node.ParkedKey
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.json.CommandBodyJson
import java.security.MessageDigest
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
    parkingId = entry.parkingId,
)

/** An entry as a [LedgerPublisher] published it last: its content, what its request ids are made of, its delivery. */
internal class Observed(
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

/** A resolution not delivered yet, as it was built: each send of it is the same [record] under the same [requestId]. */
internal class UnsentResolution(val record: LedgerResolution, val requestId: String)

/** The resolution [outcome] of [key]'s entry, which [service] publishes as of [resolvedAt]. */
internal fun unsentResolutionOf(
    service: String,
    key: ParkedKey,
    failedAt: Long?,
    parkingId: String?,
    outcome: String,
    resolvedAt: Long,
): UnsentResolution {
    val record = LedgerResolution(
        service = service,
        context = key.subscription.context,
        subscription = key.subscription.name,
        aggregate = LedgerAggregate.of(key.ref),
        failedAt = failedAt,
        outcome = outcome,
        resolvedAt = resolvedAt,
        parkingId = parkingId,
    )
    // A parking is resolved once; its parkingId (or failure time fallback) tells it from the next one.
    return UnsentResolution(record, ledgerDigest(service, key, "resolved:${parkingId ?: failedAt ?: resolvedAt}", 0L))
}

/** The id of the ops aggregate that [service]'s entry of [key] is. */
internal fun parkedIdOf(service: String, key: ParkedKey): String =
    Ledger.parkedId(service, key.subscription.context, key.subscription.name, key.ref)

/** The request id of [content] published of [service]'s entry of [key], told by [salt] from the same content before. */
internal fun ledgerDigest(service: String, key: ParkedKey, content: String, salt: Long): String {
    val bytes = MessageDigest.getInstance("SHA-256")
        .digest("${parkedIdOf(service, key)}\n$content\n$salt".toByteArray())
    // The framework's own request id, `wow:ledger:<sha-256>`: no caller's request id may start with it (#7064).
    return "${DerivedIds.PREFIX}ledger:" + bytes.joinToString("") { "%02x".format(it) }
}

/**
 * [key]'s entry with its new [content], after it was [before]: salted when it [answers] an operator, comes back to a
 * content published before, or is no pure forward retry; [confirms] when its first delivery is sent once more.
 */
internal fun observeEntry(
    service: String,
    key: ParkedKey,
    content: LedgerEntry,
    before: Observed?,
    now: Long,
    answers: Boolean,
    confirms: Boolean,
): Observed {
    val baseDigest = ledgerDigest(service, key, CommandBodyJson.text(content), 0L)
    val earlier = before?.takeIf { it.record.parkingId == content.parkingId }
    val prior = earlier?.let { last ->
        (last.prior ?: HashSet()).also { if (it.size < LedgerPublisher.MAX_PRIOR) it += last.baseDigest }
    }
    val revisited = prior != null && (prior.size >= LedgerPublisher.MAX_PRIOR || baseDigest in prior)
    val reversible = earlier != null && !isForwardRetry(earlier.record, content)
    val lastSalt = earlier?.lastSalt ?: 0L
    // Later than any salt before it even when the clock stands still or goes back, and so never 0.
    val salt = if (answers || revisited || reversible) maxOf(now, lastSalt + 1L) else 0L
    val nextLast = maxOf(lastSalt, salt)
    return Observed(content, baseDigest, salt, nextLast, prior, answers, needsConfirm = confirms)
}

/** Whether [after] is a pure forward retry progression of [before] on the same parking. */
private fun isForwardRetry(before: LedgerEntry, after: LedgerEntry): Boolean =
    after.retries > before.retries && after.fromVersion >= before.fromVersion &&
        after.recoverable == before.recoverable && after.retrySpec == before.retrySpec &&
        after.request == before.request && after.skipOnly == before.skipOnly &&
        after.reason == before.reason && after.failedAt == before.failedAt

/** The request id [observed] is published under: its own, an operator [answer]'s, or a [driftBucket]'s. */
internal fun requestIdOf(
    service: String,
    key: ParkedKey,
    observed: Observed,
    answer: String?,
    driftBucket: Long?,
): String {
    if (answer == null && driftBucket == null && observed.salt == 0L) {
        return observed.baseDigest
    }
    val text = CommandBodyJson.text(observed.record)
    val payload = when {
        answer != null -> "$text\nanswering:$answer"
        driftBucket != null -> "$text\nreconcile:$driftBucket"
        else -> text
    }
    return ledgerDigest(service, key, payload, if (driftBucket != null) 0L else observed.salt)
}

/** Records in [observed] whether its send at [now], of [effectiveAnswer] if any, was [sent]. */
internal fun recordDelivery(observed: Observed, now: Long, effectiveAnswer: String?, sent: Boolean, confirm: Duration) {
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
