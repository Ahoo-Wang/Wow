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
    /**
     * No parked entry exists for the `(subscription, ref)` key: none at all, or, to an operation on a parking, one
     * that parks nothing any more ([ParkedAggregates.row] tells which).
     */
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
 * resolving, amending and collecting entries over [FailureLedger.row], [FailureLedger.parked],
 * [FailureLedger.replace], and [FailureLedger.hold].
 *
 * Every conditional write reads the standing row, validates its [ParkingToken], applies a pure transition
 * (`ParkedTransitions.kt`, `RemainsTransitions.kt`), and commits via [FailureLedger.replace] guarded by
 * `(parkingId, revision)`. A lost race retries from a fresh read up to [ATTEMPTS] times before throwing
 * [StorageBusyException]. [park], [parkOver], [adopt], and [takeOverRejection] take a 1-RTT `replace(null, initial)`
 * fast path before entering the read-modify-replace loop. [hold] delegates directly to [FailureLedger.hold] in 1 RTT.
 *
 * An entry that parks nothing ([ParkedAggregate.parked] is false) is no parking: an operation that names one by its
 * token finds it [Parking.Absent], so nothing an operator or a late retry does acts on it. A new parking takes it over
 * in its place, passing over what was skipped as before. [settleCommand], [clearSkipped], [clearAwaited] and [collect]
 * alone reduce it.
 */
@InternalWowApi
class ParkedAggregates(private val ledger: FailureLedger) {
    /** The entry parking [ref] for [subscription], if any. */
    suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        ledger.parked(subscription, ref)

    /** The entry of [ref] for [subscription], whether or not it parks the aggregate, if any ([FailureLedger.row]). */
    suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
        ledger.row(subscription, ref)

    /**
     * Parks [entry]'s aggregate for its subscription. Inserts [entry] at revision 0 on the 1-RTT fast path when
     * absent. When already parked, keeps the entry with the earlier from version (on a tie, the one already there);
     * a replacing park keeps the standing retry state, takes [entry]'s `parkingId` (clearing any prior operator
     * request), increments `revision`, and clears `nextAttemptAt`. An entry that parks nothing is taken over
     * ([takenOverWith]).
     */
    suspend fun park(entry: ParkedAggregate): Parking = parkOver(entry) { current, incoming ->
        if (current.fromVersion <= incoming.fromVersion) null else current.placedAs(incoming)
    }

    /**
     * Parks [entry]'s aggregate on the 1-RTT insert fast path when absent, or merges [entry] onto the standing parking
     * via [merge] when there is one (returning [Parking.Refused] when [merge] returns null). An entry that parks
     * nothing is taken over ([takenOverWith]), and never given to [merge].
     */
    suspend fun parkOver(
        entry: ParkedAggregate,
        merge: (current: ParkedAggregate, incoming: ParkedAggregate) -> ParkedAggregate?,
    ): Parking {
        requireParked(entry)
        return insertOr(entry.copyWith(revision = 0)) { current ->
            if (current.parked) merge(current, entry) else current.takenOverWith(entry)
        }
    }

    /**
     * Adopts a parked [entry] (for example from a former member of a shared subscription) under [entry]'s subscription,
     * preserving operator state (including unrecognized requests and recoverability marks) and any claimed request's
     * claim TTL (#8961). What [entry] skipped and awaits is adopted with it, also of one that parks nothing.
     */
    suspend fun adopt(entry: ParkedAggregate): Parking {
        val initial = entry.asAdopted()
        return insertOr(initial) { current -> current.adoptedWith(initial) }
    }

    /**
     * Parks [entry]'s aggregate because a command its execution sent to another context was rejected, the receipt read
     * at [receipt] (null when that is not known, and a copy cannot be told): the one step for any entry there may be
     * ([rejectedAt]). Pass [entry] with no retry spent: an execution that was awaited brings the retries it spent.
     *
     * [Parking.Refused] says that nothing had to change. When the entry held remembers this very [receipt], an earlier
     * try of the caller landed though its answer was lost, or it is a copy of the last one answered. When it names
     * [entry]'s version as skipped ([AwaitedReceipts.skippedVersions]), an operator skipped that execution.
     *
     * [displacedOwed] tells whether the version of a later parking that [entry] displaces is still to be handled, so
     * that the parking covers it. It is asked of each entry read, so what it says is of the one replaced.
     */
    suspend fun takeOverRejection(
        entry: ParkedAggregate,
        receipt: ReceiptMark?,
        displacedOwed: (ParkedAggregate) -> Boolean = { true },
    ): Parking {
        requireParked(entry)
        return insertOr(entry.asRejected(receipt)) { current ->
            current.rejectedAt(entry, receipt, displacedOwed(current))
        }
    }

    /**
     * Replaces where [token]'s aggregate is parked and why while the standing entry matches [token]. Keeps retry
     * state, and keeps the standing entry's recoverability unless [unrecoverable] marks the failure
     * [Recoverable.UNRECOVERABLE] in the same write (clearing any unrecognized recoverability mark); keeps an operator
     * request only when `entry.parkingId == current.parkingId` (re-home or advance), clearing it on a new parking id.
     * Unschedules and increments revision.
     */
    suspend fun repark(
        token: ParkingToken,
        entry: ParkedAggregate,
        unrecoverable: Boolean = false,
    ): Parking {
        require(token.subscription == entry.subscription && token.ref == entry.ref) {
            "A repark token (${token.subscription}, ${token.ref}) must match entry (${entry.subscription}, ${entry.ref})."
        }
        return change(token) { current ->
            val placed = current.placedAs(entry)
            if (unrecoverable) {
                placed.copyWith(recoverable = Recoverable.UNRECOVERABLE, unknownRecoverable = null)
            } else {
                placed
            }
        }
    }

    /**
     * Resolves [token]'s parking while the standing entry matches [token], and deletes the entry with all it holds,
     * what was skipped included: for an entry that goes for good, adopted elsewhere or of an earlier incarnation. A
     * retry that handled what the parking held back ends it by [handOver], and an operator's skip by [skipTo].
     */
    suspend fun resolve(token: ParkingToken): Parking = end(token) { null }

    /**
     * Ends [token]'s parking by an operator's skip of [rangeOf] the standing entry ([skippedTo]): the entry stays, to
     * tell what was skipped to whoever reads the source below it, until [clearSkipped] or [collect]. [expiresAt] is
     * until when a receipt may still park the aggregate, null where none does.
     *
     * [rangeOf] is asked again of each entry read, so it must give what is held back by then: an entry held back
     * behind the parking ([hold]) after it was asked fails the write, and one that comes after the write finds the
     * aggregate not parked, and is handled.
     */
    suspend fun skipTo(
        token: ParkingToken,
        expiresAt: Long? = null,
        rangeOf: (ParkedAggregate) -> SkippedRange,
    ): Parking = end(token) { current -> current.skippedTo(rangeOf(current), expiresAt) }

    /**
     * Has [token]'s parking await the receipts of [commands] ([awaiting]), before a retry of its execution at [version]
     * sends them: a receipt then finds the command awaited however early it comes. [Parking.Refused] with an entry
     * [token] matches says that they are awaited already.
     */
    suspend fun awaitCommands(
        token: ParkingToken,
        version: Int,
        retries: Int,
        automatic: Boolean,
        commands: Set<String>,
    ): Parking = change(token) { current -> current.awaiting(version, retries, automatic, commands) }

    /**
     * Ends [token]'s parking by a retry that handled all it held back ([handedOver]): deletes the entry when it
     * neither skipped nor awaits anything, else leaves what remains, awaiting its receipts until [expiresAt], and what
     * was skipped kept until [skippedUntil] at least (null: until the checkpoint is past it). Name the revision read
     * before the source was last read, so an entry held back since keeps the parking.
     */
    suspend fun handOver(token: ParkingToken, expiresAt: Long, skippedUntil: Long? = null): Parking =
        end(token) { current -> current.handedOver(expiresAt, skippedUntil) }

    /**
     * Takes note that the receipt of [commandId] came and asks nothing more of [ref]: it is awaited no more, and an
     * entry that parks nothing and awaited it alone goes. It names no parking, since the receipt knows of none.
     * [Parking.Absent] or [Parking.Refused] when it was not awaited, as for a command no retry sent, after one read.
     */
    suspend fun settleCommand(subscription: SubscriptionId, ref: AggregateRef, commandId: String): Parking =
        reduce(
            subscription,
            ref,
            accepts = { current -> commandId in current.awaited?.commands.orEmpty() },
            reduced = { current -> current.settled(commandId) },
        )

    /**
     * Takes off what [token]'s entry skipped (revision required), whether or not it parks its aggregate, and the entry
     * with it when nothing else remains. Only once the stored checkpoint has passed the range, no parking below it is
     * left to retry, and none is expected ([ParkedAggregate.nextAttemptAt]).
     */
    suspend fun clearSkipped(token: ParkingToken): Parking {
        requireRevision(token)
        return reduce(
            token.subscription,
            token.ref,
            accepts = { current -> token.matches(current) && current.skipped != null },
            reduced = { current -> current.withoutSkipped() },
        )
    }

    /**
     * Has [token]'s entry await nothing any more (revision required), whether or not it parks its aggregate, and takes
     * it off when nothing else remains.
     */
    suspend fun clearAwaited(token: ParkingToken): Parking {
        requireRevision(token)
        return reduce(
            token.subscription,
            token.ref,
            accepts = { current -> token.matches(current) && current.awaited != null },
            reduced = { current -> current.withoutAwaited() },
        )
    }

    /** Deletes [token]'s entry (revision required), which parks nothing, with all that remains in it. */
    suspend fun collect(token: ParkingToken): Parking {
        requireRevision(token)
        return reduce(
            token.subscription,
            token.ref,
            accepts = { current -> token.matches(current) && !current.parked },
            reduced = { null },
        )
    }

    /**
     * Records that a worker holds back entries, the last at the sequence [through], behind whichever parking stands
     * ([FailureLedger.hold]).
     */
    suspend fun hold(subscription: SubscriptionId, ref: AggregateRef, through: Long): Boolean =
        ledger.hold(subscription, ref, through)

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
     * [hold] come in between, which changes no more than the revision and how far entries are held back.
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

    private fun requireParked(entry: ParkedAggregate) {
        require(entry.parked) { "Only an entry that parks its aggregate is parked, not what remains of a parking." }
    }

    /** Inserts [initial] when there is no entry, or stores what [merge] makes of the one there; null refuses. */
    private suspend fun insertOr(
        initial: ParkedAggregate,
        merge: (ParkedAggregate) -> ParkedAggregate?,
    ): Parking {
        if (ledger.replace(null, initial)) {
            return Parking.Changed(null, initial)
        }
        return retrying(initial.subscription, initial.ref) {
            val current = ledger.row(initial.subscription, initial.ref)
            if (current == null) {
                if (ledger.replace(null, initial)) Parking.Changed(null, initial) else null
            } else {
                val next = merge(current) ?: return@retrying Parking.Refused(current)
                if (ledger.replace(current, next)) Parking.Changed(current, next) else null
            }
        }
    }

    /** Stores what [transition] makes of [token]'s parking; null refuses. */
    private suspend fun change(
        token: ParkingToken,
        transition: (ParkedAggregate) -> ParkedAggregate?,
    ): Parking = retrying(token.subscription, token.ref) {
        val current = ledger.parked(token.subscription, token.ref) ?: return@retrying Parking.Absent
        if (!token.matches(current)) return@retrying Parking.Refused(current)
        val next = transition(current) ?: return@retrying Parking.Refused(current)
        if (ledger.replace(current, next)) Parking.Changed(current, next) else null
    }

    /** Ends [token]'s parking, storing what [remains] of it; null deletes the entry. */
    private suspend fun end(
        token: ParkingToken,
        remains: (ParkedAggregate) -> ParkedAggregate?,
    ): Parking = retrying(token.subscription, token.ref) {
        val current = ledger.parked(token.subscription, token.ref) ?: return@retrying Parking.Absent
        if (!token.matches(current)) return@retrying Parking.Refused(current)
        val next = remains(current)
        if (ledger.replace(current, next)) Parking.Changed(current, next) else null
    }

    /** Stores what [reduced] leaves of the entry, parked or not, while it [accepts] it; null deletes the entry. */
    private suspend fun reduce(
        subscription: SubscriptionId,
        ref: AggregateRef,
        accepts: (ParkedAggregate) -> Boolean,
        reduced: (ParkedAggregate) -> ParkedAggregate?,
    ): Parking = retrying(subscription, ref) {
        val current = ledger.row(subscription, ref) ?: return@retrying Parking.Absent
        if (!accepts(current)) return@retrying Parking.Refused(current)
        val next = reduced(current)
        if (ledger.replace(current, next)) Parking.Changed(current, next) else null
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
