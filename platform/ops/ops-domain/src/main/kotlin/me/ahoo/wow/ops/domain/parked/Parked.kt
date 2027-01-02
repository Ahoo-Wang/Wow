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

/**
 * One service's entry of one parked aggregate, its id a hash of the entry's service, context, subscription and
 * aggregate (`Ledger.parkedId`): the read model of the owning service's failure ledger, and where an operator acts on it.
 *
 * - **Records**: the owning service publishes the entry as it stands ([RecordParked]), on changes and on periodic
 *   drift reconciliation, and that it is resolved ([RecordResolved]). One parking is told from another by its
 *   `parkingId` alone, never by a time, which two of them may share and a clock may set back: a record of another
 *   parking than the one the entry holds takes its place, and a resolution ends the one it names and no other. Within
 *   one parking, records are ordered by their monotonic ledger `revision`, never by `recordedAt`: a record of an older
 *   revision changes nothing, a record of a higher revision advances the stored revision fence even when visible fields
 *   are unchanged (preserving any pending request when no answer is carried), and a record at the same revision with
 *   unchanged visible fields changes nothing unless it carries an explicit `answering` token matching the current
 *   pending request; a record of a parking resolved already (one sent before the resolution, delivered after it)
 *   changes nothing either.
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
@AggregateRoot(lifecycle = [], ownership = Ownership.TENANT, published = false)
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
        // Sent before the parking's resolution, delivered after it.
        entry.parkingId in state.resolvedParkingIds -> null
        // The first, a new, or another parking, whatever the clocks or revisions say.
        entry.parkingId != state.parkingId -> ParkedRecorded(entry)
        // Late record of an earlier ledger revision of the same parking, regardless of clocks.
        entry.revision < state.revision -> null
        // Higher revision advances the revision fence even when visible fields match (e.g. A0 -> B1 -> A2).
        entry.revision > state.revision -> ParkedRecorded(entry)
        // Same revision with unchanged visible fields: record only when answering the current pending request.
        state.holds(entry) -> ParkedRecorded(entry).takeIf { state.requested != null && state.answersCurrent(entry) }
        // Same revision with different visible fields (e.g. host retry-spec config change).
        else -> ParkedRecorded(entry)
    }

    /**
     * Resolves the entry when the resolution names the parking it holds ([command]`.body.resolution.parkingId`); one of
     * any other parking, or of one resolved already, changes nothing. A resolution of another entry is refused, as a
     * parking record of one is.
     */
    fun onCommand(command: Command<RecordResolved>): ParkedResolved? {
        val resolution = command.body.resolution
        with(resolution) { rejectMismatched(command.ref.id, service, context, subscription, aggregate) }
        if (state.resolved || resolution.parkingId != state.parkingId) {
            return null
        }
        return ParkedResolved(resolution.outcome, resolution.resolvedAt, resolution.parkingId)
    }

    /**
     * The owning service refused a request of the entry's, which the history keeps; the state shows it only when no later
     * request was made since ([ParkedState.requestVersion]). A resolved entry has no request to refuse.
     */
    fun onCommand(command: RecordActionRefused): ActionRefused? = if (state.resolved) {
        null
    } else {
        ActionRefused(command.requestVersion, command.action, command.code, command.reason)
    }

    fun onCommand(command: Retry): RetryRequested {
        rejectResolved()
        rejectOther(command.parkingId)
        if (state.skipOnly) {
            reject(
                ParkedRejections.SKIP_ONLY,
                "${state.subscription} cannot retry ${state.aggregate.id}, only skip it: the entry's reason says why.",
            )
        }
        return RetryRequested(command.reason, state.parkingId)
    }

    fun onCommand(command: Skip): SkipRequested {
        rejectResolved()
        rejectOther(command.parkingId)
        return SkipRequested(command.reason, state.parkingId)
    }

    /**
     * Refuses an action on [parkingId], the parking the operator saw, when the entry now holds another: a retry, a
     * skip, a mark or a retry spec acts on the parking the operator looked at, or not at all. A blank one names none,
     * which the host refuses at admission already.
     */
    private fun rejectOther(parkingId: String?) {
        if (parkingId == null || parkingId == state.parkingId) {
            return
        }
        if (parkingId.isBlank()) {
            reject(ParkedRejections.INVALID, "A parking id is never blank.")
        }
        reject(
            ParkedRejections.STALE,
            "${state.subscription} parked ${state.aggregate.id} again: the entry holds the parking ${state.parkingId} " +
                "now, not $parkingId, which the action names; read the entry again.",
        )
    }

    fun onCommand(command: MarkRecoverable): MarkRecoverableRequested {
        rejectResolved()
        rejectOther(command.parkingId)
        val recoverable = command.recoverable
        if (recoverable !in RECOVERABLES) {
            reject(
                ParkedRejections.INVALID,
                "Not a recoverable: '${command.recoverable}'; one of ${RECOVERABLES.joinToString()}."
            )
        }
        return MarkRecoverableRequested(recoverable, state.parkingId)
    }

    /** Its count and durations are the command's input, checked at admission (`ApplyRetrySpec`'s constraints). */
    fun onCommand(command: ApplyRetrySpec): ApplyRetrySpecRequested {
        rejectResolved()
        rejectOther(command.parkingId)
        return ApplyRetrySpecRequested(command.maxRetries, command.initialBackoff, command.claimTtl, state.parkingId)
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
