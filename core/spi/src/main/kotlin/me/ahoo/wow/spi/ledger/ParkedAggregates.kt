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
 * Every conditional write reads the standing row, validates its [ParkingToken], applies a pure transition
 * (`ParkedTransitions.kt`), and commits via [FailureLedger.replace] guarded by `(parkingId, revision)`. A lost race
 * retries from a fresh read up to [ATTEMPTS] times before throwing [StorageBusyException]. [park], [parkOver], and
 * [adopt] take a 1-RTT `replace(null, initial)` fast path before entering the read-modify-replace loop. [hold]
 * delegates directly to [FailureLedger.hold] in 1 RTT.
 */
@InternalWowApi
class ParkedAggregates(private val ledger: FailureLedger) {
    /** The entry parking [ref] for [subscription], if any. */
    suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        ledger.parked(subscription, ref)

    /**
     * Parks [entry]'s aggregate for its subscription. Inserts [entry] at revision 0 on the 1-RTT fast path when
     * absent. When already parked, keeps the entry with the earlier from version (on a tie, the one already there);
     * a replacing park keeps the standing retry state, takes [entry]'s `parkingId` (clearing any prior operator
     * request), increments `revision`, and clears `nextAttemptAt`.
     */
    suspend fun park(entry: ParkedAggregate): Parking = parkOver(entry) { current, incoming ->
        if (current.fromVersion <= incoming.fromVersion) null else current.placedAs(incoming)
    }

    /**
     * Parks [entry]'s aggregate on the 1-RTT insert fast path when absent, or merges [entry] onto the standing row via
     * [merge] when present (returning [Parking.Refused] when [merge] returns null).
     */
    suspend fun parkOver(
        entry: ParkedAggregate,
        merge: (current: ParkedAggregate, incoming: ParkedAggregate) -> ParkedAggregate?,
    ): Parking {
        val initial = entry.copyWith(revision = 0)
        if (ledger.replace(null, initial)) {
            return Parking.Changed(null, initial)
        }
        return retrying(entry.subscription, entry.ref) {
            val current = ledger.parked(entry.subscription, entry.ref)
            if (current == null) {
                if (ledger.replace(null, initial)) Parking.Changed(null, initial) else null
            } else {
                val next = merge(current, entry) ?: return@retrying Parking.Refused(current)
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
     * Replaces where [token]'s aggregate is parked and why while the standing entry matches [token]. Keeps retry
     * state; keeps an operator request only when `entry.parkingId == current.parkingId` (re-home or advance), clearing
     * it on a new parking id. Unschedules and increments revision.
     */
    suspend fun repark(token: ParkingToken, entry: ParkedAggregate): Parking {
        require(token.subscription == entry.subscription && token.ref == entry.ref) {
            "A repark token (${token.subscription}, ${token.ref}) must match entry (${entry.subscription}, ${entry.ref})."
        }
        return change(token) { current -> current.placedAs(entry) }
    }

    /** Resolves [token]'s parking while the standing entry matches [token]. */
    suspend fun resolve(token: ParkingToken): Parking = delete(token)

    /** Records that a worker holds back an entry behind whichever parking stands ([FailureLedger.hold]). */
    suspend fun hold(subscription: SubscriptionId, ref: AggregateRef): Boolean = ledger.hold(subscription, ref)

    /** Marks [token]'s entry [recoverable], clearing schedule and any unknown mark. */
    suspend fun markRecoverable(token: ParkingToken, recoverable: Recoverable): Parking =
        change(token) { current -> current.markedRecoverable(recoverable) }

    /** Applies [spec] (or clears it when null) to [token]'s entry, clearing schedule. */
    suspend fun applyRetrySpec(token: ParkingToken, spec: ParkedRetrySpec?): Parking =
        change(token) { current -> current.withRetrySpec(spec) }

    /** Leaves an operator [request] on [token]'s entry, clearing schedule. */
    suspend fun request(token: ParkingToken, request: LedgerRequest): Parking =
        change(token) { current -> current.requested(request) }

    /**
     * Leases an automatic retry [until] while the entry matches [token] (revision required). It spends none of the
     * entry's retries: [countRetry] does, as the retry's handler starts.
     */
    suspend fun claimRetry(token: ParkingToken, until: Long): Parking {
        requireRevision(token)
        return change(token) { current -> current.claimedRetry(until) }
    }

    /**
     * Counts the retry leased [until] ([claimRetry]) as started [at], while the entry matches [token] and still carries
     * that lease, and takes the lease off, so one lease starts one run. Refused once another owner leased or counted a
     * retry, or an operator changed the entry: each clears or replaces the lease. A [token] without a revision lets a
     * [hold] come in between, which changes the revision alone.
     */
    suspend fun countRetry(token: ParkingToken, until: Long, at: Long): Parking =
        change(token) { current -> current.countedRetry(until, at) }

    /** Schedules the next automatic attempt [at] while the entry matches [token] (revision required). */
    suspend fun schedule(token: ParkingToken, at: Long): Parking {
        requireRevision(token)
        return change(token) { current -> current.scheduled(at) }
    }

    /** Claims an operator request [until] while the entry matches [token] (revision required). */
    suspend fun claimRequest(token: ParkingToken, until: Long): Parking {
        requireRevision(token)
        return change(token) { current -> current.claimedRequest(until) }
    }

    /** Takes off an operator request while the entry matches [token] (revision required). */
    suspend fun takeRequest(token: ParkingToken): Parking {
        requireRevision(token)
        return change(token) { current -> current.takenRequest() }
    }

    /**
     * Restates why [token]'s entry is parked and its retry state while it matches [token] (revision required), keeping
     * its `parkingId` and any standing operator request and clearing the schedule.
     */
    @Suppress("LongParameterList")
    suspend fun restate(
        token: ParkingToken,
        reason: String,
        failedAt: Long,
        retries: Int,
        lastRetryAt: Long?,
        retrySpec: ParkedRetrySpec?,
        recoverable: Recoverable,
    ): Parking {
        requireRevision(token)
        require(retries >= 0) { "The retries of a parked aggregate are never negative." }
        return change(token) { current ->
            current.restated(reason, failedAt, retries, lastRetryAt, retrySpec, recoverable)
        }
    }

    private fun requireRevision(token: ParkingToken) {
        require(token.revision != null) { "This transition requires a revision-fenced ParkingToken." }
    }

    private suspend fun change(
        token: ParkingToken,
        transition: (ParkedAggregate) -> ParkedAggregate?,
    ): Parking = retrying(token.subscription, token.ref) {
        val current = ledger.parked(token.subscription, token.ref) ?: return@retrying Parking.Absent
        if (!token.matches(current)) return@retrying Parking.Refused(current)
        val next = transition(current) ?: return@retrying Parking.Refused(current)
        if (ledger.replace(current, next)) Parking.Changed(current, next) else null
    }

    private suspend fun delete(token: ParkingToken): Parking = retrying(token.subscription, token.ref) {
        val current = ledger.parked(token.subscription, token.ref) ?: return@retrying Parking.Absent
        if (!token.matches(current)) return@retrying Parking.Refused(current)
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
