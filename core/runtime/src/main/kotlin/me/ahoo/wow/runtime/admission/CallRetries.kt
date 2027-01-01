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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.SourceCommits
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.runtime.admission.CommandGateway.Companion.UNADDRESSED
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.tenant.TenantPolicy

/** The command [name] names on this model, by its full name or without the aggregate type's: decided or mounted. */
internal fun AggregateModel<*>.commandNamed(name: String): CommandType? =
    findCommandType(name)
        ?: findCommandType("$type.$name")
        ?: findMountedCommandType(name)
        ?: findMountedCommandType("$type.$name")

/**
 * Proves form refusals ([Facts.form]) of a service's own call (`context.call`, [ServerCommandRequest.derived]) through
 * the aggregate's lane (#11185, #11059) once authorized. A caller's request — its own or one a service vouches for
 * ([ServerCommandRequest.vouched]) — is untouched and learns nothing.
 *
 * - Where the target lane is known (named aggregate, owner-id aggregate with owner, or readable id-less creation) and
 *   [authorizer] allows the command (or the type is dropped and no authorizer is configured), the refusal is routed
 *   through [RefusalProofs] as a [RefusedCommand] so the kernel proves it at `COMMITTED` (or returns an earlier commit).
 * - Where the aggregate cannot be located before lookup (`@AggregateId` in an unread body, non-creating command naming
 *   none, owner-id without owner, or dropped type without an id), an existing commit is checked and authorized on
 *   `held.ref` before routing to its lane; if nothing is found, the refusal stays at `ACCEPTED`, which the calling saga
 *   reads as unknown rather than final.
 * - Any authorizer denial, a dropped command type when an authorizer is configured, or a sharded schedule job command
 *   (whose commits land under per-shard refs/request ids, never the parent job ref) stays at `ACCEPTED` with zero log
 *   lookups, so nothing leaks and the calling saga retries instead of running `@OnRejected`.
 * - Adding or removing a [CommandTransformer] across a rolling upgrade, or dropping a transformer's input type, is
 *   outside form-refusal proof.
 */
internal class CallRetries(
    private val registry: ModelRegistry,
    private val transformed: Set<String>,
    private val tenants: TenantPolicy,
    private val authorizer: CommandAuthorizer,
    private val policies: WritePolicies,
    private val committed: CommittedRequests,
    private val coordinators: Map<String, WaitCoordinator>,
    private val transformedRetries: TransformedRetries,
    private val refusalProofs: RefusalProofs,
    private val shardedJobs: ShardedJobs,
) {
    /** How [request] ends when [refusal] refuses its form; null when the refusal stays at `ACCEPTED`. */
    suspend fun of(request: ServerCommandRequest, facts: Facts, refusal: Admission): Admission? {
        if (refusal !is Admission.Refused || !refusal.form) return null
        val error = refusal.result.error ?: return null
        val asked = askedOf(request, facts) ?: return null
        if (isShardedJob(asked)) return null
        val type = asked.type
        if (type == null && authorizer !== CommandAuthorizer.ALLOW_ALL) return null
        if (type != null && !asked.unread && !allows(asked, type, asked.ref)) return null
        if (type != null && type.name in transformed) return ofTransformed(asked, type)
        return if (asked.unread) ofUnread(asked, error) else proveInLane(asked, error)
    }

    private fun isShardedJob(asked: Asked): Boolean =
        asked.model.type.name == ScheduleJobs.AGGREGATE &&
            shardedJobs.find(asked.model.type.context, asked.ref.id) != null

    /** Routes a locatable own-call refusal through [RefusalProofs] into its aggregate's lane. */
    private suspend fun proveInLane(asked: Asked, error: ErrorInfo): Admission {
        val coordinator = coordinators.getValue(asked.model.type.context)
        val draft = asked.draftCommand(coordinator)
        val sent = asked.sentName()
        return when (val proof = refusalProofs.prove(asked.model, sent, draft, error, asked.creation)) {
            is RefusalProof.Routed -> {
                asked.facts.ref = proof.command.ref
                Admission.Admitted(asked.model, proof.command, null, asked.call)
            }

            is RefusalProof.Known -> {
                asked.facts.ref = proof.command.ref
                Admission.Admitted(asked.model, proof.command, null, asked.call, known = proof.known)
            }
        }
    }

    /** [request], a service's own call its caller is admitted for, as steps 1 and 2 decide it; null for any other. */
    private fun askedOf(request: ServerCommandRequest, facts: Facts): Asked? {
        val model = registry.find(facts.type)
        val call = request.call?.takeIf { it.isOwn && AdmissionIdentity.callProblem(request) == null }
        if (model == null || call == null) return null
        val origin = CallerAdmission.admit(
            facts.type,
            model.ownership,
            policies.of(facts.type),
            request.caller,
            TargetScope(call.tenantId, call.scope),
            request.tenantId,
            tenants,
            called = true,
            acting = call.actingTenant,
        ) as? CallerAdmission ?: return null
        return Asked(request, call, facts, model, origin)
    }

    /** What [asked], of a [type] a transformer takes, committed as, by the input the commit records. */
    private suspend fun ofTransformed(asked: Asked, type: CommandType): Admission? {
        if (!findable(asked.ref, asked.facts.requestId)) return null
        if (asked.unread && !allows(asked, type, asked.ref)) return null
        val (request, facts, origin) = Triple(asked.request, asked.facts, asked.origin)
        facts.ref = asked.ref
        val headers = AdmissionIdentity.headersOf(request, origin)
        val input = TransformerRequest(request, facts, type, Unit, headers, request.caller, origin)
        return transformedRetries.ofRejected(input) as Admission?
    }

    /**
     * What an unlocatable [asked] committed as: checks if an earlier attempt already committed, authorizes on
     * `held.ref`, and routes to its lane so the kernel settles it; otherwise returns null so it stays at `ACCEPTED`
     * (treated as unknown by the calling saga).
     */
    private suspend fun ofUnread(asked: Asked, error: ErrorInfo): Admission? {
        val (ref, facts) = asked.ref to asked.facts
        if (!findable(ref, facts.requestId)) return null
        val held = findOrUnknown {
            if (ref.isAssigned) {
                committed.find(ref, facts.requestId)
            } else {
                committed.find(ref.type, ref.tenantId, facts.requestId)
            }
        }
        return when (held) {
            null -> null
            is RequestLookup.Voided -> if (authorizer === CommandAuthorizer.ALLOW_ALL) {
                // Only here: with an authorizer, what holds the request is not told, and neither is its source.
                SourceCommits.check(asked.draftCommand(coordinators.getValue(ref.type.context)), held)
                CreationIds.voided(facts.requestId).let { facts.refuse(it.code, it.message) }
            } else {
                null
            }

            is EventStreamRecord -> answerCommitted(asked, held, error)
        }
    }

    /** Routes [asked] to [held]'s lane once authorized on [held]'s aggregate; null if denied. */
    private suspend fun answerCommitted(asked: Asked, held: EventStreamRecord, error: ErrorInfo): Admission? {
        val type = asked.type
        if (type != null && !allows(asked, type, held.ref)) return null
        val coordinator = coordinators.getValue(held.ref.type.context)
        val body = RefusedCommand(asked.sentName(), error)
        val command = asked.draftCommand(coordinator).asRefused(held.ref, body)
        asked.facts.ref = held.ref
        return Admission.Admitted(asked.model, command, null, asked.call)
    }

    /** Whether [authorizer] allows [asked]'s command, of [type], on [ref], unless it was asked just that (step 3). */
    private suspend fun allows(asked: Asked, type: CommandType, ref: AggregateRef): Boolean {
        val creation = asked.model.decider(type.type)?.creation ?: Creation.NONE
        val action = CommandAction(type, ref, asked.origin.scope, creation)
        return ref == asked.facts.authorized || authorizer.refusalOf(asked.request.caller, action) == null
    }

    /** A service's own [call], [request], to an aggregate of [model], its caller admitted as [origin]. */
    private class Asked(
        val request: ServerCommandRequest,
        val call: CallContext,
        val facts: Facts,
        val model: AggregateModel<*>,
        val origin: CallerAdmission,
    ) {
        /** Null when [model] has no command of the name any more. */
        val type: CommandType? = model.commandNamed(request.command)

        /** Whether [type] may create its aggregate; [Creation.NONE] when gone or mounted. */
        val creation: Creation = type?.let { model.decider(it.type)?.creation } ?: Creation.NONE

        /** The aggregate it names, beside its body: by its id, or as its owner's; unassigned when it names none. */
        val ref: AggregateRef = model.keyRefOf(
            facts.type.ref(origin.tenantId, request.aggregateId?.takeIf { it.isNotBlank() } ?: UNADDRESSED),
            origin.scope,
        )

        /**
         * Whether the aggregate is not known before the commit is found: a dropped type, a body id, a non-creating
         * command naming none, or an owner-id aggregate with no owner.
         */
        val unread: Boolean = !ref.isAssigned && (
            type == null ||
                model.idFromBody(type.type) ||
                creation == Creation.NONE ||
                model.idSource == AggregateIdSource.OWNER
            )

        fun sentName(): String =
            type?.name ?: if ('.' in request.command) request.command else "${model.type}.${request.command}"

        /** The command it is, without its body and what a command's build may refuse. */
        fun draftCommand(coordinator: WaitCoordinator): Command<Unit> = Command(
            id = facts.commandId,
            requestId = facts.requestId,
            ref = ref,
            body = Unit,
            scope = origin.scope,
            causation = call.causation,
            operator = call.operator,
            wait = planOf(request, coordinator.options),
            sourceAppendId = facts.sourceAppendId,
        )
    }
}
