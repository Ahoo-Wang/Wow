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

package me.ahoo.wow.ops.domain.parked

import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.ops.api.parked.ActionRefused
import me.ahoo.wow.ops.api.parked.ApplyRetrySpec
import me.ahoo.wow.ops.api.parked.ApplyRetrySpecRequested
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.MarkRecoverable
import me.ahoo.wow.ops.api.parked.MarkRecoverableRequested
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedRecorded
import me.ahoo.wow.ops.api.parked.ParkedResolved
import me.ahoo.wow.ops.api.parked.RecordActionRefused
import me.ahoo.wow.ops.api.parked.RecordParked
import me.ahoo.wow.ops.api.parked.RecordResolved
import me.ahoo.wow.ops.api.parked.Retry
import me.ahoo.wow.ops.api.parked.RetryRequested
import me.ahoo.wow.ops.api.parked.Skip
import me.ahoo.wow.ops.api.parked.SkipRequested
import java.time.Instant

/**
 * One service's entry of one parked aggregate, its id a hash of the entry's service, context, subscription and
 * aggregate (`Ledger.parkedId`): the read model of the owning service's failure ledger, and where an operator acts on it.
 *
 * - **Records**: the owning service publishes the entry as it stands ([RecordParked]), on changes and on periodic
 *   drift reconciliation, and that it is resolved ([RecordResolved]). A record that says what the entry holds already
 *   changes nothing, so drift reconciliations leave the log as it is; a record of a parking at or before the latest
 *   one resolved (one sent before the resolution, delivered after it), and one published before the record the entry
 *   holds, change nothing either.
 *   A record, the parking or the resolution, whose service, context, subscription and aggregate do not hash to the
 *   entry's id, or that names another entry than the one recorded under that id, is refused
 *   ([ParkedRejections.MISMATCHED]): two entries never merge.
 * - **Actions**: [Retry], [Skip], [MarkRecoverable] and [ApplyRetrySpec] record the operator's request
 *   ([RetryRequested], ...), which [ParkedOperationSaga] sends to the owning service; what came of it arrives as the
 *   service's next record, or, when the service refuses the request, as the saga's [RecordActionRefused]
 *   ([ActionRefused]). A resolved entry takes no action: there is nothing parked to act on. An entry that can only be
 *   skipped (`state.skipOnly`) takes no [Retry] ([ParkedRejections.SKIP_ONLY]).
 *
 * An entry is a resource of its tenant ([Ownership.TENANT]), the platform's, `(platform)`, where every service's ledger
 * publishes it whatever the tenant of the aggregate that parked (#7510): the ledger records it without an owner,
 * and every operator of that tenant, a tenant-level caller, reads it; each action is authorized as the ledger's system
 * command of its name. It has no lifecycle command: it mirrors the owning service's ledger, which alone
 * resolves it.
 */
@AggregateRoot(lifecycle = [], ownership = Ownership.TENANT)
@Description("One service's parked entry, as its failure ledger publishes it, and an operator's actions on it")
class Parked(private val state: ParkedState) {
    fun onCommand(command: Command<RecordParked>): ParkedRecorded? {
        val entry = command.body.entry
        rejectMismatched(command.ref.id, entry.service, entry.context, entry.subscription, entry.aggregate)
        return recorded(entry)
    }

    /**
     * Refuses a record that is not this entry's, whichever record it is: the [service], [context], [subscription] and
     * [aggregate] it names hash to another id than [id] (`Ledger.parkedId`), or the entry recorded under [id] is
     * another one, which only a hash collision could bring.
     */
    private fun rejectMismatched(
        id: String,
        service: String,
        context: String,
        subscription: String,
        aggregate: EntryAggregate,
    ) {
        val named = runCatching {
            Ledger.parkedId(service, context, subscription, aggregate.toRef())
        }.getOrElse { reject(ParkedRejections.INVALID, it.message ?: "Not a ledger entry.") }
        if (named != id) {
            reject(
                ParkedRejections.MISMATCHED,
                "The entry of $service's $subscription on ${aggregate.toRef()} is named $named, " +
                    "not $id: it is recorded under its own id.",
            )
        }
        if (state.service.isNotEmpty() && !state.names(service, context, subscription, aggregate)) {
            reject(
                ParkedRejections.MISMATCHED,
                "$id records ${state.service}'s ${state.subscription} on ${state.aggregate.toRef()}, not " +
                    "$service's $subscription on ${aggregate.toRef()}.",
            )
        }
    }

    private fun recorded(entry: ParkedEntry): ParkedRecorded? = when {
        // The service published the entry again, as it was, in answer to the request pending: the request is done.
        state.holds(entry) ->
            ParkedRecorded(entry).takeIf { state.requested != null && entry.recordedAt > state.recordedAt }

        state.resolved -> ParkedRecorded(entry).takeUnless { isStaleAfterResolved(entry) }
        entry.recordedAt < state.recordedAt -> null
        else -> ParkedRecorded(entry)
    }

    private fun isStaleAfterResolved(entry: ParkedEntry): Boolean {
        val storedId = state.parkingId
        if (entry.parkingId.isNotEmpty() && !storedId.isNullOrEmpty()) {
            if (entry.parkingId == storedId || entry.failedAt < state.failedAt) return true
            return entry.failedAt == state.failedAt && entry.recordedAt <= (state.resolvedAt ?: 0L)
        }
        return entry.failedAt <= state.failedAt
    }

    /**
     * Resolves the entry: the parking the resolution names ([command]`.body.resolution.parkingId` / `failedAt`), or,
     * unnamed, the one it holds. A resolution of another entry is refused, as a parking record of one is. A resolution
     * of a parking older than the one recorded, or of one resolved already, changes nothing; one of a later parking
     * than the one resolved (its record never arrived, or not yet) is recorded, so that parking's late record changes
     * nothing either.
     */
    fun onCommand(command: Command<RecordResolved>): ParkedResolved? {
        val resolution = command.body.resolution
        with(resolution) { rejectMismatched(command.ref.id, service, context, subscription, aggregate) }
        val parkingId = resolution.parkingId?.takeIf { it.isNotEmpty() }
        if (isStaleResolution(resolution.failedAt, parkingId, resolution.resolvedAt)) {
            return null
        }
        return ParkedResolved(resolution.outcome, resolution.failedAt, resolution.resolvedAt, parkingId)
    }

    private fun isStaleResolution(failedAt: Long?, parkingId: String?, resolvedAt: Long): Boolean {
        val storedId = state.parkingId
        if (parkingId != null && !storedId.isNullOrEmpty()) {
            if (parkingId == storedId) return state.resolved
            if (failedAt == null || failedAt < state.failedAt) return true
            val bound = if (state.resolved) state.resolvedAt ?: 0L else state.recordedAt
            return failedAt == state.failedAt && resolvedAt <= bound
        }
        if (failedAt == null) return state.resolved
        return failedAt < state.failedAt || state.resolved && failedAt == state.failedAt
    }

    /** The owning service refused the last request; a resolved entry has none to refuse. */
    fun onCommand(command: RecordActionRefused): ActionRefused? =
        if (state.resolved) null else ActionRefused(command.action, command.code, command.reason)

    fun onCommand(command: Retry): RetryRequested {
        rejectResolved()
        rejectStale(command.failedAt)
        if (state.skipOnly) {
            reject(
                ParkedRejections.SKIP_ONLY,
                "${state.subscription} cannot retry ${state.aggregate.id}, only skip it: the entry's reason says why.",
            )
        }
        return RetryRequested(command.reason, state.failedAt)
    }

    fun onCommand(command: Skip): SkipRequested {
        rejectResolved()
        rejectStale(command.failedAt)
        return SkipRequested(command.reason, state.failedAt)
    }

    /**
     * Refuses an action on the parking at [failedAt], the one the operator saw, when the entry now records
     * another: a retry, a skip, a mark or a retry spec acts on the parking the operator looked at, or not at all.
     */
    private fun rejectStale(failedAt: Long?) {
        if (failedAt != null && failedAt != state.failedAt) {
            reject(
                ParkedRejections.STALE,
                "${state.subscription} parked ${state.aggregate.id} again at ${Instant.ofEpochMilli(state.failedAt)}, " +
                    "after the parking at ${Instant.ofEpochMilli(failedAt)} the action names; read the entry again.",
            )
        }
    }

    fun onCommand(command: MarkRecoverable): MarkRecoverableRequested {
        rejectResolved()
        rejectStale(command.failedAt)
        val recoverable = command.recoverable
        if (recoverable !in RECOVERABLES) {
            reject(
                ParkedRejections.INVALID,
                "Not a recoverable: '${command.recoverable}'; one of ${RECOVERABLES.joinToString()}."
            )
        }
        return MarkRecoverableRequested(recoverable, state.failedAt)
    }

    /** Its count and durations are the command's input, checked at admission (`ApplyRetrySpec`'s constraints). */
    fun onCommand(command: ApplyRetrySpec): ApplyRetrySpecRequested {
        rejectResolved()
        rejectStale(command.failedAt)
        return ApplyRetrySpecRequested(command.maxRetries, command.initialBackoff, command.claimTtl, state.failedAt)
    }

    /** Refuses an operator's action on a resolved entry. */
    private fun rejectResolved() {
        if (state.resolved) {
            reject(ParkedRejections.RESOLVED, "${state.subscription} no longer parks ${state.aggregate.id}.")
        }
    }

    private companion object {
        val RECOVERABLES = listOf("recoverable", "unrecoverable", ParkedEntry.UNKNOWN)
    }
}
