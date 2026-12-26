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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable

/**
 * This entry at [entry]'s place (parking id, partition, from version, reason, failure time, position, topic
 * incarnation, skip-only), keeping this entry's retry state at the next revision and unscheduled; an operator's
 * request survives only when [entry]'s [ParkedAggregate.parkingId] matches this entry's (re-home or advance), clearing
 * it whenever a new parking id replaces the prior parking. What was skipped stays skipped, and what was held back stays
 * held back, while [entry] is in the same partition and topic incarnation ([skippedAt], [heldAt]); what is awaited stays
 * awaited.
 */
@InternalWowApi
fun ParkedAggregate.placedAs(entry: ParkedAggregate): ParkedAggregate {
    val sameParking = entry.parkingId == parkingId
    return copyWith(
        parkingId = entry.parkingId,
        request = request.takeIf { sameParking },
        unknownRequest = unknownRequest.takeIf { sameParking },
        partition = entry.partition,
        fromVersion = entry.fromVersion,
        reason = entry.reason,
        failedAt = if (sameParking) entry.failedAt else maxOf(entry.failedAt, failedAt + 1),
        fromPosition = entry.fromPosition,
        skipOnly = entry.skipOnly,
        fromIncarnation = entry.fromIncarnation,
        nextAttemptAt = null,
        revision = revision + 1,
        skipped = skippedAt(entry),
        awaited = awaitedPlacedAs(entry),
        heldThrough = furthest(heldAt(entry), entry.heldThrough),
    )
}

/**
 * This entry normalized for insertion by [ParkedAggregates.adopt]: revision 0, keeping [ParkedAggregate.nextAttemptAt]
 * only when it carries a known or unrecognized operator request so a claimed request's TTL survives while any
 * automatic-retry schedule is cleared for the adopting subscription. One that parks nothing keeps it: it is no
 * schedule, but how long the entry awaits its receipts.
 */
@InternalWowApi
fun ParkedAggregate.asAdopted(): ParkedAggregate = copyWith(
    nextAttemptAt = nextAttemptAt.takeIf { !parked || hasRequest() },
    revision = 0,
)

/**
 * This standing entry merged with an adopted [entry] at the next revision, or null when [entry] changes nothing on
 * this entry: the reference semantics of [ParkedAggregates.adopt] on conflict (#8961). What either skipped stays
 * skipped, what either held back stays held back, and this entry's awaited receipts come before [entry]'s. An [entry]
 * that parks nothing adds only what it skipped and awaits, and one that parks its aggregate takes over an entry that
 * does not ([takenOverWith]).
 */
@InternalWowApi
fun ParkedAggregate.adoptedWith(entry: ParkedAggregate): ParkedAggregate? = when {
    !entry.parked -> withRemainsOf(entry)
    !parked -> takenOverWith(entry)
    entry.fromVersion < fromVersion -> adoptEarlier(entry)
    else -> adoptOperatorState(entry)
}

/** This entry with its next automatic retry leased [until], none spent yet, at the next revision. */
@InternalWowApi
fun ParkedAggregate.claimedRetry(until: Long): ParkedAggregate =
    copyWith(nextAttemptAt = until, revision = revision + 1)

/**
 * This entry with the retry leased [until] spent, started [at], its lease taken off, at the next revision; null when it
 * does not carry that lease, or carries an operator's request, whose claim is no lease of a retry.
 */
@InternalWowApi
fun ParkedAggregate.countedRetry(until: Long, at: Long): ParkedAggregate? =
    if (nextAttemptAt != until || hasRequest()) {
        null
    } else {
        copyWith(retries = retries + 1, lastRetryAt = at, nextAttemptAt = null, revision = revision + 1)
    }

/** This entry marked [recoverable], clearing any unrecognized mark and schedule, at the next revision. */
@InternalWowApi
fun ParkedAggregate.markedRecoverable(recoverable: Recoverable): ParkedAggregate = copyWith(
    recoverable = recoverable,
    unknownRecoverable = null,
    nextAttemptAt = null,
    revision = revision + 1,
)

/** This entry with [spec] applied (or cleared when null), unscheduled, at the next revision. */
@InternalWowApi
fun ParkedAggregate.withRetrySpec(spec: ParkedRetrySpec?): ParkedAggregate =
    copyWith(retrySpec = spec, nextAttemptAt = null, revision = revision + 1)

/** This entry carrying operator [request], clearing any unrecognized request and schedule, at the next revision. */
@InternalWowApi
fun ParkedAggregate.requested(request: LedgerRequest): ParkedAggregate = copyWith(
    request = request,
    unknownRequest = null,
    nextAttemptAt = null,
    revision = revision + 1,
)

/** This entry scheduled for its next automatic attempt [at], at the next revision. */
@InternalWowApi
fun ParkedAggregate.scheduled(at: Long): ParkedAggregate = copyWith(nextAttemptAt = at, revision = revision + 1)

/** This entry with its operator request (known or unrecognized) taken off, at the next revision. */
@InternalWowApi
fun ParkedAggregate.takenRequest(): ParkedAggregate =
    copyWith(request = null, unknownRequest = null, revision = revision + 1)

/** This entry with its operator request claimed [until], at the next revision. */
@InternalWowApi
fun ParkedAggregate.claimedRequest(until: Long): ParkedAggregate =
    copyWith(nextAttemptAt = until, revision = revision + 1)

/** This entry restated with a new reason, failure time, and retry state, keeping its parking id and any request. */
@InternalWowApi
@Suppress("LongParameterList")
fun ParkedAggregate.restated(
    reason: String,
    failedAt: Long,
    retries: Int,
    lastRetryAt: Long?,
    retrySpec: ParkedRetrySpec?,
    recoverable: Recoverable,
): ParkedAggregate {
    require(retries >= 0) { "The retries of a parked aggregate are never negative." }
    return copyWith(
        reason = reason,
        failedAt = failedAt,
        retries = retries,
        lastRetryAt = lastRetryAt,
        retrySpec = retrySpec,
        recoverable = recoverable,
        unknownRecoverable = null,
        nextAttemptAt = null,
        revision = revision + 1,
    )
}

private fun ParkedAggregate.hasRequest(): Boolean = request != null || unknownRequest != null

private fun ParkedAggregate.hasRecoverable(): Boolean =
    recoverable != Recoverable.UNKNOWN || unknownRecoverable != null

/** This entry with the retry spec and the mark an operator gave [held], where it has none of its own. */
internal fun ParkedAggregate.keepingSettingsOf(held: ParkedAggregate): ParkedAggregate {
    val marked = hasRecoverable()
    return copyWith(
        retrySpec = retrySpec ?: held.retrySpec,
        recoverable = if (marked) recoverable else held.recoverable,
        unknownRecoverable = if (marked) unknownRecoverable else held.unknownRecoverable,
    )
}

private fun ParkedAggregate.adoptEarlier(entry: ParkedAggregate): ParkedAggregate {
    val takeRecoverable = entry.hasRecoverable()
    return copyWith(
        skipped = entry.skipped?.mergedWith(skippedAt(entry)) ?: skippedAt(entry),
        awaited = awaitedWith(entry, place = entry),
        heldThrough = furthest(heldAt(entry), entry.heldThrough),
        parkingId = entry.parkingId,
        partition = entry.partition,
        fromVersion = entry.fromVersion,
        reason = entry.reason,
        failedAt = if (entry.parkingId == parkingId) entry.failedAt else maxOf(entry.failedAt, failedAt + 1),
        fromPosition = entry.fromPosition,
        skipOnly = entry.skipOnly,
        retries = entry.retries,
        lastRetryAt = entry.lastRetryAt,
        retrySpec = entry.retrySpec ?: retrySpec,
        recoverable = if (takeRecoverable) entry.recoverable else recoverable,
        unknownRecoverable = if (takeRecoverable) entry.unknownRecoverable else unknownRecoverable,
        request = entry.request,
        unknownRequest = entry.unknownRequest,
        nextAttemptAt = entry.nextAttemptAt.takeIf { entry.hasRequest() },
        revision = revision + 1,
        fromIncarnation = entry.fromIncarnation,
    )
}

private fun ParkedAggregate.adoptOperatorState(entry: ParkedAggregate): ParkedAggregate? {
    val adoptRequest = !hasRequest() && entry.hasRequest()
    val adoptRecoverable = !hasRecoverable() && entry.hasRecoverable()
    val adoptSpec = retrySpec == null && entry.retrySpec != null
    val merged = withRemainsOf(entry)
    if (!adoptRequest && !adoptRecoverable && !adoptSpec) {
        return merged
    }
    return (merged ?: this).copyWith(
        retrySpec = if (adoptSpec) entry.retrySpec else retrySpec,
        recoverable = if (adoptRecoverable) entry.recoverable else recoverable,
        unknownRecoverable = if (adoptRecoverable) entry.unknownRecoverable else unknownRecoverable,
        request = if (adoptRequest) entry.request else request,
        unknownRequest = if (adoptRequest) entry.unknownRequest else unknownRequest,
        nextAttemptAt = adoptedNextAttempt(entry, adoptRequest),
        revision = revision + 1,
    )
}

private fun ParkedAggregate.adoptedNextAttempt(entry: ParkedAggregate, adoptRequest: Boolean): Long? = when {
    hasRequest() -> nextAttemptAt
    adoptRequest -> entry.nextAttemptAt
    else -> null
}
