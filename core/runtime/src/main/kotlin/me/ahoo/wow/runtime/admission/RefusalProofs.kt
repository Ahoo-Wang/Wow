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

package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.SourceCommits
import me.ahoo.wow.kernel.isDerived
import me.ahoo.wow.kernel.reachesWholeTenant
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup

/**
 * Whether the server itself made this command and no caller is in it: one a saga or a timer derived, or a service's own
 * call. Admission proves refusals of such commands inside the aggregate's lane (#11185, #11059) so an attempt still in
 * flight or already committed is never answered as a final rejection. Of a command that carries a caller, whoever wrote
 * it, nothing extra is looked up.
 */
internal val Command<*>.isTheServersOwn: Boolean get() = isDerived && caller == null

/**
 * Whether a log can hold a stream of [requestId] on [ref]: not under an id with a NUL or an unpaired surrogate, which a
 * store refuses as a key. Looking one up would fail, and retry, then park, a command that is cleanly refused.
 */
internal fun findable(ref: AggregateRef, requestId: String): Boolean =
    listOf(requestId, ref.id, ref.tenantId).none { '\u0000' in it || AggregateIds.hasLoneSurrogate(it) }

/**
 * Where an append of a command to [ref] in [scope] met its request key: [ref], or, when it names no aggregate of a type
 * whose id is its owner's, that owner's, whether or not admission takes the id by now.
 */
internal fun AggregateModel<*>.keyRefOf(ref: AggregateRef, scope: Scope): AggregateRef {
    val owner = scope.ownerId?.takeIf { !ref.isAssigned && idSource == AggregateIdSource.OWNER && it.isNotBlank() }
    return if (owner == null) ref else ref.type.ref(ref.tenantId, owner)
}

/**
 * An admission refusal ([code]) of a server-owned command could not be proven against the aggregate's log in its lane
 * (for example, an unknown aggregate type, an unlocatable aggregate id, or a command topic record with `replyTo` left
 * refused at `ACCEPTED`). Retried within the subscription's budget, then parked — never answered as a final rejection
 * (#11185, #11059).
 */
@InternalWowApi
class UnprovenRefusalException(val code: String) :
    RuntimeException("The refusal ($code) could not be proven against the aggregate's log."),
    AggregateOwnFailure

/** How a server-owned command's admission refusal is proven (#11185, #11059). */
internal sealed interface RefusalProof {
    /** Routed through its aggregate's lane as a [RefusedCommand] so the kernel proves or deduplicates it there. */
    class Routed(val command: Command<RefusedCommand>) : RefusalProof

    /** Already proven without entering a lane: an unfindable id (`!findable`) or a request already voided. */
    class Known(val command: Command<RefusedCommand>, val known: KnownAnswer) : RefusalProof
}

/**
 * Locates the aggregate lane to prove an admission refusal of a server-owned command (#11185, #11059):
 *
 * - An addressed aggregate, or an owner-id aggregate whose owner is known, routes [RefusedCommand] into that
 *   aggregate's lane.
 * - A readable id-less creation obtains an id from [CreationIds.idOf] with `assigned = true` so the kernel voids the
 *   request atomically (or returns an earlier winner); when already voided, the refusal is already final ([RefusalProof.Known]).
 * - An id no log can hold (`!findable`) is final without touching a store ([RefusalProof.Known]).
 * - Any other unlocatable command (a non-creation naming no aggregate, an id inside an unread body, an unknown command
 *   type naming no aggregate) checks whether a prior commit or void already exists; if found, routes to that
 *   aggregate's lane (or answers voided), otherwise throws [UnprovenRefusalException] so the caller retries and parks.
 *
 * A commit or a void is an answer only to a command of its own source: another's is thrown ([SourceCommits]) as soon as
 * it is found, before any lane is entered, and outside the lookup whose failures are read as unknown ([findOrUnknown]).
 */
internal class RefusalProofs(private val creations: CreationIds) {
    suspend fun prove(
        model: AggregateModel<*>,
        typeName: String,
        command: Command<*>,
        refusal: ErrorInfo,
        creation: Creation = Creation.NONE,
        idFromBody: Boolean = false,
    ): RefusalProof {
        val ref = model.keyRefOf(command.ref, command.scope)
        val body = RefusedCommand(typeName, refusal)
        val function = commandFunctionOf(model.type, typeName)
        if (!findable(ref, command.requestId)) {
            return knownRefusal(command, ref, body, function)
        }
        if (ref.isAssigned) {
            return RefusalProof.Routed(command.asRefused(ref, body))
        }
        if (creation != Creation.NONE && !idFromBody && model.idSource != AggregateIdSource.OWNER) {
            return proveCreation(model, command, ref, body, function)
        }
        // Unlocatable without a prior commit: check if an earlier attempt already committed or voided.
        return when (val held = heldOf(command, ref)) {
            is EventStreamRecord -> RefusalProof.Routed(command.asRefused(held.ref, body))
            is RequestLookup.Voided -> knownRefusal(command, ref, body, function)
            null -> throw UnprovenRefusalException(refusal.code)
        }
    }

    private suspend fun proveCreation(
        model: AggregateModel<*>,
        command: Command<*>,
        ref: AggregateRef,
        body: RefusedCommand,
        function: FunctionInfo,
    ): RefusalProof {
        if (AggregateIds.oversized(command.requestId, null, ref.tenantId, Scope.NONE) != null) {
            return when (val held = heldOf(command, ref)) {
                is EventStreamRecord -> RefusalProof.Routed(command.asRefused(held.ref, body))
                is RequestLookup.Voided, null -> knownRefusal(command, ref, body, function)
            }
        }
        val located = findOrUnknown {
            creations.locate(
                ref.type,
                ref.tenantId,
                command.requestId,
                command.scope,
                model.ownership,
                command.reachesWholeTenant,
            )
        }
        // Before the id, which a generator may fail to draw: that leaves the refusal unknown, and a conflict is known.
        located.held?.let { SourceCommits.check(command, it) }
        val id = findOrUnknown { creations.idOf(located) } ?: return knownRefusal(command, ref, body, function)
        return RefusalProof.Routed(command.asRefused(ref.type.ref(ref.tenantId, id), body, assigned = true))
    }

    /** Proves [refusal] for a service's own call and returns its [Admission.Admitted] for the gateway. */
    suspend fun admit(
        model: AggregateModel<*>,
        type: me.ahoo.wow.kernel.CommandType,
        drafted: Command<*>,
        refusal: ErrorInfo,
        facts: Facts,
        call: CallContext?,
    ): Admission.Admitted {
        val creation = model.decider(type.type)?.creation ?: Creation.NONE
        return when (val proof = prove(model, type.name, drafted, refusal, creation)) {
            is RefusalProof.Routed -> {
                facts.ref = proof.command.ref
                Admission.Admitted(model, proof.command, facts.transformedFrom, call)
            }

            is RefusalProof.Known -> {
                facts.ref = proof.command.ref
                Admission.Admitted(model, proof.command, facts.transformedFrom, call, known = proof.known)
            }
        }
    }

    /** Proves [refused] for a service's own call when locatable (assigned or id-less creation); else leaves [refused]. */
    suspend fun admitIfLocatable(
        model: AggregateModel<*>,
        type: me.ahoo.wow.kernel.CommandType,
        drafted: Command<*>,
        refused: Admission.Refused,
        facts: Facts,
        call: CallContext?,
    ): Admission {
        val error = refused.result.error ?: return refused
        val creation = model.decider(type.type)?.creation ?: Creation.NONE
        val ref = model.keyRefOf(drafted.ref, drafted.scope)
        val locatable = !findable(ref, drafted.requestId) ||
            ref.isAssigned ||
            (creation != Creation.NONE && !model.idFromBody(type.type) && model.idSource != AggregateIdSource.OWNER)
        return if (locatable) admit(model, type, drafted, error, facts, call) else refused
    }

    /** Refuses or proves an invalid job name / sharded job problem at step 7 of [CommandGateway]. */
    suspend fun jobRefusal(
        job: Boolean,
        sharded: ShardedJobs.Entry?,
        request: ServerCommandRequest,
        command: Resolved,
        drafted: Command<*>,
        facts: Facts,
        call: CallContext?,
    ): Admission? {
        if (job && !ScheduleJobs.isJobName(facts.ref.id)) {
            val refused = facts.refuse(
                FrameworkCodes.SCHEDULE_JOB_INVALID,
                "A job command addresses a job by its name, not ${facts.ref.id}.",
            )
            return if (request.derived && facts.transformedFrom == null) {
                admitIfLocatable(command.model, command.type, drafted, refused, facts, call)
            } else {
                refused
            }
        }
        // Sharded jobs commit under per-shard refs/requestIds, so parent-ref lane proof cannot settle them.
        return sharded?.let { ShardedJobs.problemOf(facts.ref, command.body, request.expectedVersion, it) }
            ?.let { (code, message) -> facts.refuse(code, message) }
    }

    /** What holds the request key of [command] where [ref] meets it, once the two are known to be of one source. */
    private suspend fun heldOf(command: Command<*>, ref: AggregateRef): RequestLookup? {
        val held = findOrUnknown { creations.find(ref, command.requestId) }
        held?.let { SourceCommits.check(command, it) }
        return held
    }

    private fun knownRefusal(
        command: Command<*>,
        ref: AggregateRef,
        body: RefusedCommand,
        function: FunctionInfo,
    ): RefusalProof.Known {
        val wrapped = command.asRefused(ref, body)
        return RefusalProof.Known(wrapped, KnownAnswer(CommandOutcome.Rejected(body.toRejection()), function))
    }

    companion object {
        fun commandFunctionOf(type: AggregateType, commandName: String): FunctionInfo = FunctionInfo(
            FunctionKind.COMMAND,
            type.context,
            type.name,
            commandName.substringAfterLast('.').ifBlank { commandName },
        )
    }
}

/** Replaces this command's body with [body] on [ref] (preserving all other envelope fields). */
internal fun Command<*>.asRefused(
    ref: AggregateRef = this.ref,
    body: RefusedCommand,
    assigned: Boolean = this.assigned,
): Command<RefusedCommand> = Command(
    id = id,
    requestId = requestId,
    ref = ref,
    body = body,
    expectedVersion = expectedVersion,
    scope = scope,
    headers = headers,
    causation = causation,
    operator = operator,
    wait = wait,
    caller = caller,
    assigned = assigned,
    decidedAt = decidedAt,
    sourceAppendId = sourceAppendId,
)
