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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.runtime.admission.AdmissionIdentity.BodyId
import me.ahoo.wow.runtime.admission.AdmissionIdentity.OwnId
import me.ahoo.wow.runtime.admission.AdmissionIdentity.actingCaller
import me.ahoo.wow.runtime.admission.AdmissionIdentity.bodyId
import me.ahoo.wow.runtime.admission.AdmissionIdentity.headersOf
import me.ahoo.wow.runtime.admission.AdmissionIdentity.identityConflict
import me.ahoo.wow.runtime.admission.AdmissionIdentity.ownId
import me.ahoo.wow.runtime.admission.CommandGateway.Companion.UNADDRESSED
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.json.BodyAggregateIds
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * The admission of a command of a peer context's aggregate, which this node does not serve but sends to that context's
 * command topic ([admitPeer]); [CommandGateway] admits it in place of its own aggregates' commands.
 */
internal class PeerAdmission(
    private val peers: PeerCommands?,
    private val tenants: TenantPolicy,
    private val validators: List<CommandValidator>,
    private val authorizer: CommandAuthorizer,
    private val bodies: CommandBodies,
    private val coordinators: Map<String, WaitCoordinator>,
) {
    /**
     * Admits [request] for an aggregate this node does not serve: one of a peer context
     * whose contract the class path carries ([peers]) is checked as a command of this node is, up to its wait plan, and
     * sent to that context's command topic; any other is [FrameworkCodes.COMMAND_UNHANDLED]. Its command type is resolved
     * from the contract; its identity is decided as for this node's own aggregates, an aggregate id left out only for
     * a command that creates its aggregate, which the peer's intake then gives one, or for one of an aggregate whose id
     * is its owner's ([AdmissionIdentity.ownId], the contract's `idSource`), and read from the body by the
     * property the contract names for a command whose body names its aggregate; the caller is
     * authorized and the body decoded and validated here. The peer runs no transformer of this node, and a synchronous
     * call goes to the context that serves the aggregate, not through here. Its plan
     * ([peerPlanProblem]) waits for ACCEPTED, or for the peer's COMMITTED, the default.
     *
     * Both ends decide whether its caller may send it (#7676): this node admits the caller's request by its own
     * tenant policy and reserved targets ([CallerAdmission.admit]), as for its own aggregates, refusing at once what
     * that refuses, and authorizes and validates it in the tenant and scope that admission decides. It relays the
     * caller as authenticated and the target its request named, apart
     * ([me.ahoo.wow.runtime.cluster.CommandWire.target]), marked as a caller's request
     * ([me.ahoo.wow.runtime.cluster.CommandWire.relayed]), and the peer's intake admits it again by its own tenant
     * policy and reserved targets, as its port admits that caller, which decides where it lands: what only the peer refuses (a tenant
     * its type does not take, a target only this node reserves) is answered here through the wait. So a target only
     * the peer reserves is refused here to a caller without reach, until no node of an earlier release is supported
     * (#7740).
     *
     * Both ends authorize it too (#7739): this node's [authorizer] here, as before, the caller as it authenticated it
     * and not vouched for ([CommandAction.vouched] false), in the tenant and scope its own admission decided; and the
     * peer's intake again by the peer's authorizers, told that the caller is one a calling service vouches for, in the
     * tenant and scope the peer's admission decided, which may differ. A refusal here is answered at once, whatever
     * the plan; one only the peer gives comes back through the wait, as above, and a plan that ends at ACCEPTED does
     * not see it. The service as itself is not marked, and the peer authorizes none of its relays.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    internal suspend fun admitPeer(request: ServerCommandRequest, facts: Facts): Admission {
        val type = facts.type
        val aggregate = peers?.aggregateOf(type)
            ?: return facts.refuse(FrameworkCodes.COMMAND_UNHANDLED, "No aggregate $type is served here.")
        val peer = peers.resolve(type, aggregate, request.command)
            ?: return facts.refuse(FrameworkCodes.COMMAND_UNHANDLED, "$type has no command ${request.command}.")
        // A peer's internal command is none of its commands to a caller's request: refused as one the contract does not
        // list, before anything is written and before its function is known, so that the answer is an unknown
        // command's in every member, a former name's included (#7676). The service as itself relays it.
        if (peer.internal && !request.caller.service) {
            return facts.refuse(FrameworkCodes.COMMAND_UNHANDLED, "$type has no command ${request.command}.")
        }
        facts.function = FunctionInfo(FunctionKind.COMMAND, type.context, type.name, peer.name.substringAfterLast('.'))
        if (peer.builtIn) {
            return facts.refuse(
                FrameworkCodes.COMMAND_UNHANDLED,
                "${peer.name} is a command of ${type.context}'s built-in aggregates, which this node does not relay " +
                    "to a peer: send it to ${type.context}'s service.",
            )
        }
        val commandType = peer.commandType ?: return facts.refuse(
            FrameworkCodes.COMMAND_UNHANDLED,
            "The class of ${peer.name} is not on the class path: depend on the api module of ${type.context}, whose " +
                "jar carries its contract and its commands.",
        )
        // The peer decides the tenant of its type, which this node cannot know: it is told the tenant the caller acts
        // for when the request names none, its own target's or its ref's, so a type it fixes lands in its fixed tenant.
        // A target of the caller's own tenant and scope is none, as admission keeps it (#7498), unless the peer
        // reserves it, which only the peer knows: this node takes it so for the tenant the caller acts for, and relays
        // the target as named, which the peer's admission keeps or drops (#7676).
        val target = request.targetScope
        val named = target?.elsewhereFor(request.caller)
        val acting = request.caller.tenantId.takeIf { named?.tenantId == null && request.tenantId == null }
        // A caller's request is marked as one, which the peer's intake reads (#7676); the service as itself is not.
        val relay = peers.relayOf(type.context, peer.name, acting, target, requested = !request.caller.service)
            ?: return facts.refuse(
                FrameworkCodes.COMMAND_UNHANDLED,
                "$type is of context ${type.context}, which another service serves: its commands go through its " +
                    "command topic, and this node has no command transport.",
            )
        // 2. The identity.
        val idProperty = peer.idProperty
        val owned = aggregate.idSource == AggregateIdSource.OWNER
        identityConflict(request, peer.creation, transformed = idProperty != null || owned)?.let {
            return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, it)
        }
        if (request.call != null) {
            return facts.refuse(
                FrameworkCodes.COMMAND_MALFORMED,
                "A synchronous call goes to the service of ${type.context}, which serves $type.",
            )
        }
        // Both ends decide (#7676): this node admits the caller by its own policy, as before, and the peer's intake
        // admits it again by its own, which decides.
        val answer = CallerAdmission.admit(type, request.caller, target, request.tenantId, tenants)
        val origin = when (answer) {
            is CallerAdmission.Refused -> return facts.refuse(answer.code, answer.message)
            is CallerAdmission -> answer
        }
        val tenantId = origin.tenantId
        val scope = origin.scope
        facts.ref = type.ref(tenantId, request.aggregateId ?: UNADDRESSED)
        // An aggregate whose id is its owner's, as this node's own: the id decided here, before anything is relayed.
        if (owned) {
            when (val id = ownId(request.aggregateId, scope, request.caller)) {
                is OwnId.Refused -> return facts.refuse(id.code, id.message)
                is OwnId.Of -> facts.ref = type.ref(tenantId, id.id)
            }
        }
        // A command whose body names its aggregate is read now, by the property its contract names.
        val early = if (idProperty != null) {
            bodies.bodyProblem(request.body)?.let { return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, it) }
            val decoded = bodies.decode(request.body, commandType.type)
                .orElse { return facts.undecodable(it, peer.name) }
            val named = bodyId(peer.name, request.aggregateId, peer.creation) {
                BodyAggregateIds.ofCommand(decoded.value, idProperty)
            }
            when (named) {
                is BodyId.Refused -> return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, named.message)
                // A creation that names none is given its id by the peer's intake.
                is BodyId.Of -> named.id?.let { facts.ref = type.ref(tenantId, it) }
            }
            decoded
        } else {
            null
        }
        AggregateIds.oversized(facts.requestId, facts.ref.id, tenantId, scope)
            ?.let { return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, it) }
        // 3. Action-level authorization.
        authorizer.refusalOf(request.caller, CommandAction(commandType, facts.ref, scope, peer.creation))
            ?.let { return facts.refuse(it) }
        // 4. The body, unless it was read for its aggregate.
        val decoded = early ?: run {
            bodies.bodyProblem(request.body)?.let { return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, it) }
            bodies.decode(request.body, commandType.type).orElse { return facts.undecodable(it, peer.name) }
        }
        AggregateIds.oversizedBody(decoded.value)?.let { return facts.refuse(FrameworkCodes.COMMAND_MALFORMED, it) }
        // 6. Validation.
        val caller = actingCaller(request.caller, facts.ref, scope)
        val violations = validators.violationsOf {
            CommandCandidate(commandType, decoded.value, facts.ref, scope, origin.operator, caller)
        }
        if (violations.isNotEmpty()) {
            return facts.refuse(FrameworkCodes.COMMAND_INVALID, "${peer.name} is invalid.", violations = violations)
        }
        // 7. The command.
        val options = coordinators.values.first().options
        val wait = request.wait
        peerPlanProblem(type, wait)?.let { return facts.refuse(FrameworkCodes.WAIT_INVALID, it) }
        val plan = if (wait == null || wait.isDefault) {
            WaitPlan.COMMITTED.within(wait?.timeout ?: options.defaultTimeout)
        } else {
            wait
        }
        val admitted = Command(
            id = facts.commandId,
            requestId = facts.requestId,
            ref = facts.ref,
            body = decoded.value,
            expectedVersion = request.expectedVersion,
            scope = scope,
            headers = headersOf(request, origin),
            operator = origin.operator,
            wait = plan.within(minOf(plan.timeout, options.maxTimeout)),
            // As authenticated, the target apart: the peer moves it to where it acts once it admits it there.
            caller = request.caller,
        )
        return Admission.Relayed(admitted, facts.function, relay)
    }

    /**
     * Why [wait] is not a plan a command of the peer aggregate [type] may have, or null when it is one: the command
     * topic's path delivers ACCEPTED, once the broker acknowledged the command, and the peer's COMMITTED, which its
     * intake signals back; a later hop is not followed across services.
     */
    private fun peerPlanProblem(type: AggregateType, wait: WaitPlan?): String? {
        if (wait == null || wait.isDefault) {
            return null
        }
        val hop = wait.hops.firstOrNull { hop ->
            hop.stage == Stage.HANDLED || hop.context != null && hop.context != type.context
        } ?: return null
        return "A command of $type, a context another service serves, goes through its command topic, which answers " +
            "at ACCEPTED or at its COMMITTED; hop $hop is not followed. Wait for COMMITTED, or read " +
            "the peer's state afterwards."
    }
}
