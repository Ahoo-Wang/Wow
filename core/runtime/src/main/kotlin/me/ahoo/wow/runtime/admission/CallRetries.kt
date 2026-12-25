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
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.RetryCheckUnknownException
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
 * The commit of a service's own call (a saga's `context.call`, [ServerCommandRequest.derived]) that [CommandGateway]
 * refuses for its form ([Facts.form], #11059): a body it no longer reads, an id too long by now, a command type it no
 * longer has. The first attempt may have committed before a release changed that, its answer lost: refused, the calling
 * saga's `@OnRejected` handler would undo what stands. The request of a caller, at a port or made for it by a service
 * ([ServerCommandRequest.vouched]), is looked up nowhere, and learns nothing by it.
 *
 * It is told of the commit only when it passes what the first attempt did before its body was read: the call is a
 * service's, its caller is admitted ([CallerAdmission.admit]), and [authorizer] allows the command on its aggregate. It
 * is asked first what step 3 asks, unless it was; where the aggregate is not known without the commit (`@AggregateId`
 * in an unread body, a non-creating command naming no aggregate, or an owner-id aggregate with no owner), it is asked
 * about the one that committed once that is found and before anything is told of it. A denial keeps the refusal of the
 * form, word for word. A command type the node does not have cannot be authorized: with an authorizer, the outcome of
 * one that committed is unknown.
 *
 * A type a transformer takes is [TransformedRetries]' alone, by the input its commit records (adding or dropping a
 * transformer, or dropping its input type, is not matched here). In-flight attempts not yet committed are not looked up.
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
) {
    /** How [request] ends when [refusal] refuses its form and its request committed or was voided; null when it stands. */
    suspend fun of(request: ServerCommandRequest, facts: Facts, refusal: Admission): Admission? {
        if (refusal !is Admission.Refused || !refusal.form) return null
        val asked = askedOf(request, facts) ?: return null
        val type = asked.type
        // Whom the authorizer refuses learns nothing, and nothing is looked up, where it can be asked before.
        if (type != null && !asked.unread && !allows(asked, type, asked.ref)) return null
        return if (type != null && type.name in transformed) ofTransformed(asked, type) else ofCommitted(asked)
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
        return Asked(request, call, facts, model, origin).takeIf { findable(it.ref, facts.requestId) }
    }

    /** What [asked], of a [type] a transformer takes, committed as, by the input the commit records. */
    private suspend fun ofTransformed(asked: Asked, type: CommandType): Admission? {
        if (asked.unread && !allows(asked, type, asked.ref)) return null
        val (request, facts, origin) = Triple(asked.request, asked.facts, asked.origin)
        // Allowed just now, or at step 3.
        facts.ref = asked.ref
        val headers = AdmissionIdentity.headersOf(request, origin)
        val input = TransformerRequest(request, facts, type, Unit, headers, request.caller, origin)
        return transformedRetries.ofRejected(input) as Admission?
    }

    /** What [asked] committed as, looked up where its aggregate is, or across the type when the request names none. */
    private suspend fun ofCommitted(asked: Asked): Admission? {
        val (ref, facts) = asked.ref to asked.facts
        val held = findOrUnknown {
            if (ref.isAssigned) {
                committed.find(ref, facts.requestId)
            } else {
                committed.find(ref.type, ref.tenantId, facts.requestId)
            }
        }
        return when (held) {
            null -> null
            RequestLookup.Voided -> CreationIds.voided(facts.requestId).let { facts.refuse(it.code, it.message) }
            is EventStreamRecord -> answer(asked, held)
        }
    }

    /** [asked] answered by [held], when the kernel would and its sender may be told of it; null else. */
    private suspend fun answer(asked: Asked, held: EventStreamRecord): Admission? {
        val (type, name) = asked.type to asked.request.command
        if (type != null && asked.unread && !allows(asked, type, held.ref)) return null
        if (type == null) {
            val committed = asked.model.knownCommandType(held.commandType)
            if (committed != null && !allows(asked, committed, held.ref)) return null
        }
        val coordinator = coordinators.getValue(held.ref.type.context)
        val sent = type?.name ?: if ('.' in name) name else "${asked.model.type}.$name"
        val retry = coordinator.unreadRetryOf(asked.model, sent, asked.unreadCommand(coordinator), held)
            ?: return null
        if (type == null && authorizer !== CommandAuthorizer.ALLOW_ALL) {
            val gone = "${held.ref.type} has no command $name, which committed: nobody can authorize its retry."
            throw RetryCheckUnknownException(IllegalStateException(gone))
        }
        asked.facts.ref = held.ref
        return Admission.Admitted(asked.model, retry.command, null, asked.call, known = retry.known)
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

        /** The command it is, without its body and what a command's build may refuse. */
        fun unreadCommand(coordinator: WaitCoordinator): Command<Unit> = Command(
            id = facts.commandId,
            requestId = facts.requestId,
            ref = ref,
            body = Unit,
            scope = origin.scope,
            causation = call.causation,
            operator = call.operator,
            wait = planOf(request, coordinator.options),
        )
    }
}
