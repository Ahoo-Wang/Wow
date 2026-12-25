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

import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.random.Random

/**
 * Outcome of a rule transition over [FailureLedger] through [ParkedAggregates]: distinguishes an absent entry from
 * a standing entry whose precondition did not hold or needed no change, and returns both the prior and resulting rows
 * when a change landed.
 */
@InternalWowApi
sealed interface Parking {
    /** No parked entry exists for the `(subscription, ref)` key. */
    @InternalWowApi
    data object Absent : Parking

    /** An entry exists as [held], which did not satisfy the operation's precondition or already matched it. */
    @InternalWowApi
    data class Refused(val held: ParkedAggregate) : Parking

    /** The ledger changed from [before] (`null` on insert) to [after] (`null` on delete). */
    @InternalWowApi
    data class Changed(val before: ParkedAggregate?, val after: ParkedAggregate?) : Parking

    /** Whether the ledger row changed. */
    val changed: Boolean get() = this is Changed

    /** The resulting row when this operation inserted or updated one; null on delete, absent, or refused. */
    val afterOrNull: ParkedAggregate? get() = (this as? Changed)?.after

    /** The removed row when this operation deleted one; null otherwise. */
    val removedOrNull: ParkedAggregate? get() = (this as? Changed)?.takeIf { it.after == null }?.before
}

/**
 * The one rule engine of the failure ledger, for every [FailureLedger] backend: parking, adopting, reparking,
 * resolving, and amending parked entries over [FailureLedger.parked], [FailureLedger.replace], and
 * [FailureLedger.hold].
 *
 * Every conditional write reads the standing row, applies a pure transition, and commits via [FailureLedger.replace]
 * guarded by `(partition, failedAt, fromVersion, revision)`. A lost race retries from a fresh read up to [ATTEMPTS]
 * times before throwing [StorageBusyException]. [park] and [adopt] take a 1-RTT `replace(null, initial)` fast path
 * before entering the read-modify-replace loop. [hold] delegates directly to [FailureLedger.hold] in 1 RTT.
 */
@InternalWowApi
class ParkedAggregates(private val ledger: FailureLedger) {
    /** The entry parking [ref] for [subscription], if any. */
    suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        ledger.parked(subscription, ref)

    /**
     * Parks [entry]'s aggregate for its subscription. Inserts [entry] at revision 0 on the 1-RTT fast path when
     * absent. When already parked, keeps the entry with the earlier from version (on a tie, the one already there);
     * a replacing park keeps the standing retry state, clears any operator request, advances `failedAt` by 1 ms on a
     * tie (#8988), increments `revision`, and clears `nextAttemptAt`.
     */
    suspend fun park(entry: ParkedAggregate): Parking {
        val initial = entry.copyWith(revision = 0)
        if (ledger.replace(null, initial)) {
            return Parking.Changed(null, initial)
        }
        return retrying(entry.subscription, entry.ref) {
            val current = ledger.parked(entry.subscription, entry.ref)
            if (current == null) {
                if (ledger.replace(null, initial)) Parking.Changed(null, initial) else null
            } else if (current.fromVersion <= entry.fromVersion) {
                Parking.Refused(current)
            } else {
                val bumped = if (entry.failedAt == current.failedAt) {
                    entry.copyWith(failedAt = current.failedAt + 1)
                } else {
                    entry
                }
                val next = current.placedAs(bumped)
                if (ledger.replace(current, next)) Parking.Changed(current, next) else null
            }
        }
    }

    /**
     * Adopts a parked [entry] (for example from a former member of a shared subscription) under [entry]'s subscription,
     * preserving operator state (including unrecognized requests and recoverability marks) and any claimed request's
     * claim TTL (#8961).
     */
    suspend fun adopt(entry: ParkedAggregate): Parking {
        val initial = entry.asAdopted()
        if (ledger.replace(null, initial)) {
            return Parking.Changed(null, initial)
        }
        return retrying(entry.subscription, entry.ref) {
            val current = ledger.parked(entry.subscription, entry.ref)
            if (current == null) {
                if (ledger.replace(null, initial)) Parking.Changed(null, initial) else null
            } else {
                val merged = current.adoptedWith(initial) ?: return@retrying Parking.Refused(current)
                if (ledger.replace(current, merged)) Parking.Changed(current, merged) else null
            }
        }
    }

    /**
     * Replaces where [entry]'s aggregate is parked and why while it is parked in [from] and at [parking] (any failure
     * time when null). Keeps retry state; keeps an operator request only when `entry.failedAt == current.failedAt`
     * (re-home), clearing it on a different failure time. Unschedules and increments revision.
     */
    suspend fun repark(entry: ParkedAggregate, from: Int = entry.partition, parking: Long? = null): Parking =
        change(entry.subscription, entry.ref) { current ->
            if (current.partition != from || (parking != null && current.failedAt != parking)) {
                null
            } else {
                current.placedAs(entry)
            }
        }

    /**
     * Resolves [ref]'s parking for [subscription] wherever it is parked, while it is at [parking] (any when null).
     */
    suspend fun resolveAnywhere(
        subscription: SubscriptionId,
        ref: AggregateRef,
        parking: Long? = null,
    ): Parking = delete(subscription, ref) { current ->
        parking == null || current.failedAt == parking
    }

    /**
     * Resolves [ref]'s parking for [subscription] while it is parked in [partition], at [parking] (any when null),
     * and at [revision] (any when null).
     */
    suspend fun resolve(
        subscription: SubscriptionId,
        ref: AggregateRef,
        partition: Int,
        parking: Long? = null,
        revision: Long? = null,
    ): Parking {
        require(revision == null || revision >= 0) { "A ledger revision is never negative." }
        return delete(subscription, ref) { current ->
            current.partition == partition &&
                (parking == null || current.failedAt == parking) &&
                (revision == null || current.revision == revision)
        }
    }

    /** Records that a worker holds back an entry behind whichever parking stands ([FailureLedger.hold]). */
    suspend fun hold(subscription: SubscriptionId, ref: AggregateRef): Boolean = ledger.hold(subscription, ref)

    /** Marks the entry [recoverable], fenced by [failedAt] when given, clearing schedule and any unknown mark. */
    suspend fun markRecoverable(
        subscription: SubscriptionId,
        ref: AggregateRef,
        recoverable: Recoverable,
        failedAt: Long? = null,
    ): Parking = change(subscription, ref) { current ->
        if (failedAt != null && current.failedAt != failedAt) null else current.markedRecoverable(recoverable)
    }

    /** Applies [spec] (or clears it when null), fenced by [failedAt] when given, clearing schedule. */
    suspend fun applyRetrySpec(
        subscription: SubscriptionId,
        ref: AggregateRef,
        spec: ParkedRetrySpec?,
        failedAt: Long? = null,
    ): Parking = change(subscription, ref) { current ->
        if (failedAt != null && current.failedAt != failedAt) null else current.withRetrySpec(spec)
    }

    /** Leaves an operator [request] for the partition owner, fenced by [failedAt] when given, clearing schedule. */
    suspend fun request(
        subscription: SubscriptionId,
        ref: AggregateRef,
        request: LedgerRequest,
        failedAt: Long? = null,
    ): Parking = change(subscription, ref) { current ->
        if (failedAt != null && current.failedAt != failedAt) null else current.requested(request)
    }

    /** Claims an automatic retry started [at] while the entry is at [revision] and [failedAt] (when given). */
    suspend fun claimRetry(
        subscription: SubscriptionId,
        ref: AggregateRef,
        revision: Long,
        at: Long,
        failedAt: Long? = null,
    ): Parking {
        require(revision >= 0) { "A ledger revision is never negative." }
        return change(subscription, ref) { current ->
            if (current.revision != revision || (failedAt != null && current.failedAt != failedAt)) {
                null
            } else {
                current.claimedRetry(at)
            }
        }
    }

    /** Schedules the next automatic attempt [at] while the entry is at [revision] and [failedAt] (when given). */
    suspend fun schedule(
        subscription: SubscriptionId,
        ref: AggregateRef,
        revision: Long,
        at: Long,
        failedAt: Long? = null,
    ): Parking {
        require(revision >= 0) { "A ledger revision is never negative." }
        return change(subscription, ref) { current ->
            if (current.revision != revision || (failedAt != null && current.failedAt != failedAt)) {
                null
            } else {
                current.scheduled(at)
            }
        }
    }

    /** Claims an operator request [until] while the entry is at [revision] and [failedAt] (when given). */
    suspend fun claimRequest(
        subscription: SubscriptionId,
        ref: AggregateRef,
        revision: Long,
        until: Long,
        failedAt: Long? = null,
    ): Parking {
        require(revision >= 0) { "A ledger revision is never negative." }
        return change(subscription, ref) { current ->
            if (current.revision != revision || (failedAt != null && current.failedAt != failedAt)) {
                null
            } else {
                current.claimedRequest(until)
            }
        }
    }

    /** Takes off an operator request while the entry is at [revision] and [failedAt] (when given). */
    suspend fun takeRequest(
        subscription: SubscriptionId,
        ref: AggregateRef,
        revision: Long,
        failedAt: Long? = null,
    ): Parking {
        require(revision >= 0) { "A ledger revision is never negative." }
        return change(subscription, ref) { current ->
            if (current.revision != revision || (failedAt != null && current.failedAt != failedAt)) {
                null
            } else {
                current.takenRequest()
            }
        }
    }

    /**
     * Restates why the entry is parked and its retry state while it is at [revision] and [parking] (when given),
     * keeping any standing operator request and clearing the schedule.
     */
    @Suppress("LongParameterList")
    suspend fun restate(
        subscription: SubscriptionId,
        ref: AggregateRef,
        revision: Long,
        reason: String,
        failedAt: Long,
        retries: Int,
        lastRetryAt: Long?,
        retrySpec: ParkedRetrySpec?,
        recoverable: Recoverable,
        parking: Long? = null,
    ): Parking {
        require(revision >= 0) { "A ledger revision is never negative." }
        require(retries >= 0) { "The retries of a parked aggregate are never negative." }
        return change(subscription, ref) { current ->
            if (current.revision != revision || (parking != null && current.failedAt != parking)) {
                null
            } else {
                current.restated(reason, failedAt, retries, lastRetryAt, retrySpec, recoverable)
            }
        }
    }

    private suspend fun change(
        subscription: SubscriptionId,
        ref: AggregateRef,
        transition: (ParkedAggregate) -> ParkedAggregate?,
    ): Parking = retrying(subscription, ref) {
        val current = ledger.parked(subscription, ref) ?: return@retrying Parking.Absent
        val next = transition(current) ?: return@retrying Parking.Refused(current)
        if (ledger.replace(current, next)) Parking.Changed(current, next) else null
    }

    private suspend fun delete(
        subscription: SubscriptionId,
        ref: AggregateRef,
        matches: (ParkedAggregate) -> Boolean,
    ): Parking = retrying(subscription, ref) {
        val current = ledger.parked(subscription, ref) ?: return@retrying Parking.Absent
        if (!matches(current)) return@retrying Parking.Refused(current)
        if (ledger.replace(current, null)) Parking.Changed(current, null) else null
    }

    private suspend fun <T : Any> retrying(
        subscription: SubscriptionId,
        ref: AggregateRef,
        attempt: suspend () -> T?,
    ): T {
        repeat(ATTEMPTS) { tried ->
            if (tried > 0) delay(Random.nextLong(1, MAX_PAUSE_MILLIS + 1))
            attempt()?.let { return it }
        }
        throw StorageBusyException(
            "The parked entry of $ref for $subscription kept changing under a write; retry later.",
        )
    }

    private companion object {
        const val ATTEMPTS = 64
        const val MAX_PAUSE_MILLIS = 20L
    }
}

/**
 * This entry at [entry]'s place (partition, from version, position, topic incarnation, skip-only) and reason/failure
 * time, keeping this entry's retry state at the next revision and unscheduled; an operator's request survives only when
 * `entry.failedAt == failedAt`. A replacing park must first bump [entry]'s failure time on a tie (#8988) so prior
 * requests clear and fences distinguish the two parkings.
 */
@InternalWowApi
fun ParkedAggregate.placedAs(entry: ParkedAggregate): ParkedAggregate = copyWith(
    request = request.takeIf { entry.failedAt == failedAt },
    unknownRequest = unknownRequest.takeIf { entry.failedAt == failedAt },
    partition = entry.partition,
    fromVersion = entry.fromVersion,
    reason = entry.reason,
    failedAt = entry.failedAt,
    fromPosition = entry.fromPosition,
    skipOnly = entry.skipOnly,
    fromIncarnation = entry.fromIncarnation,
    nextAttemptAt = null,
    revision = revision + 1,
)

/**
 * This entry normalized for insertion by [ParkedAggregates.adopt]: revision 0, keeping [ParkedAggregate.nextAttemptAt]
 * only when it carries a known or unrecognized operator request so a claimed request's TTL survives while any
 * automatic-retry schedule is cleared for the adopting subscription.
 */
@InternalWowApi
fun ParkedAggregate.asAdopted(): ParkedAggregate = copyWith(
    nextAttemptAt = nextAttemptAt.takeIf { hasRequest() },
    revision = 0,
)

/**
 * This standing entry merged with an adopted [entry] at the next revision, or null when [entry] changes nothing on
 * this entry: the reference semantics of [ParkedAggregates.adopt] on conflict (#8961).
 */
@InternalWowApi
fun ParkedAggregate.adoptedWith(entry: ParkedAggregate): ParkedAggregate? =
    if (entry.fromVersion < fromVersion) adoptEarlier(entry) else adoptOperatorState(entry)

/** This entry with one more automatic retry claimed, started [at], unscheduled, at the next revision. */
@InternalWowApi
fun ParkedAggregate.claimedRetry(at: Long): ParkedAggregate =
    copyWith(retries = retries + 1, lastRetryAt = at, nextAttemptAt = null, revision = revision + 1)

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

/** This entry restated with a new reason, failure time, and retry state, keeping any request, unscheduled. */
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

private fun ParkedAggregate.adoptEarlier(entry: ParkedAggregate): ParkedAggregate {
    val takeRecoverable = entry.hasRecoverable()
    return copyWith(
        partition = entry.partition,
        fromVersion = entry.fromVersion,
        reason = entry.reason,
        failedAt = if (entry.failedAt == failedAt) failedAt + 1 else entry.failedAt,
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
    if (!adoptRequest && !adoptRecoverable && !adoptSpec) {
        return null
    }
    return copyWith(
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
