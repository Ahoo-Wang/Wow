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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CallerAnswer
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.runtime.admission.AdmissionIdentity.actingCaller
import me.ahoo.wow.runtime.admission.AdmissionIdentity.unaddressed
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.admittedSource
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.tenant.TenantConflictException
import me.ahoo.wow.spi.tenant.TenantPolicy

/** The outcome of [ServiceCommandAdmission.admit] or [ServiceCommandAdmission.proveUnread]. */
internal sealed interface AdmittedCommand {
    /** Ready to forward through its aggregate's lane (either the command itself or a [me.ahoo.wow.kernel.RefusedCommand]). */
    class Run(val command: Command<*>) : AdmittedCommand

    /** Already settled without entering a lane (`!findable` id or already voided request). */
    class Answered(val command: Command<*>, val known: KnownAnswer) : AdmittedCommand

    /** Refused at `ACCEPTED` (only for non-server-owned records, such as relayed caller requests). */
    class Refused(val error: ErrorInfo) : AdmittedCommand
}

/**
 * The admission of a command the service made itself, which no caller's request admitted: one a saga derived to an
 * aggregate of its own context ([me.ahoo.wow.runtime.binding.DerivedCommands]), one a timer sends to one
 * ([me.ahoo.wow.runtime.timer.ContextTimerFirer]), and one its context's command topic delivered
 * ([me.ahoo.wow.runtime.command.CommandIntake]). Each is sent for an acting tenant, the tenant of what made it (the
 * execution's that derived it, the scheduling aggregate's), or none known (one the topic delivered). A caller's request
 * another service relayed through the topic is admitted as that caller's first ([callerRefusalOf], [asItsCallers],
 * #7676), and one a relaying node marked as one is held to the node's [platformRoles] (#7786) and authorized by its
 * [authorizer] as a caller a calling service vouches for (#7739), all before its body is read. Before the command runs,
 * in this order:
 *
 * 1. Its tenant is [tenants]' ([TenantPolicy.tenantOf], the one rule of every path): the tenant its ref names counts
 *    as named unless it is the acting one. One that names another tenant than its type's fixed one is refused as
 *    [FrameworkCodes.COMMAND_MALFORMED], as the gateway refuses a request that does.
 * 2. One whose ids admission refuses ([AggregateIds.oversized]: an oversized request, aggregate, tenant, scope, or
 *    transfer id, or an aggregate id no route by its id reaches) is refused as [FrameworkCodes.COMMAND_MALFORMED], as
 *    the gateway refuses a request naming them.
 * 3. The node's [validators] (the gateway's) check its body, sent to its aggregate in that tenant: one they find
 *    violations in is refused as [FrameworkCodes.COMMAND_INVALID], listing them ([invalid]), unless its request already
 *    committed: then it goes on, to be answered by that commit, never as refused ([RefusedRetries], #10852). For a
 *    server-owned command, the refusal is routed into the aggregate's lane via [RefusalProofs] (#11185).
 * 4. One that names no aggregate whose id is its owner's, and has no owner, or whose owner is an id admission refuses,
 *    is refused as admission refuses its request; so is one that names no aggregate and does not create one, as
 *    [FrameworkCodes.COMMAND_MALFORMED], "`<command type>` needs an aggregate id.", the gateway's words
 *    ([AdmissionIdentity.unaddressed]).
 * 5. It is sent in that tenant, and a creation that names no aggregate takes the id its request created, or a new
 *    one, from [creations].
 *
 * A server-owned command ([isTheServersOwn], carrying no caller) refused by 1, 2, 3 or 4 — or whose command type or
 * body the intake no longer reads ([proveUnread]) — is routed through [RefusalProofs] so the kernel proves the refusal
 * in the aggregate's lane (or returns an earlier commit, #11185, #11059). An unlocatable command with no prior commit
 * throws [UnprovenRefusalException] so the caller retries and parks instead of acting on an unproven refusal.
 *
 * All of it is one step ([admit]), whose refusal is answered by the caller before any aggregate decides the command, as
 * its path answers one: a saga's rejected command, a timer's rejected command, or the intake's rejection receipt.
 */
internal class ServiceCommandAdmission(
    /** The node's command validators, the gateway's. */
    private val validators: List<CommandValidator>,
    private val creations: CreationIds,
    /** The tenant of each aggregate type: the node's ([me.ahoo.wow.runtime.node.AdmissionPlugins.tenants]). */
    private val tenants: TenantPolicy,
    /**
     * The node's command authorizer, the gateway's ([me.ahoo.wow.runtime.node.AdmissionPlugins.authorizer],
     * [CommandAuthorizer.ALLOW_ALL] when it has none): asked only about a caller's request a relaying node marked as
     * one ([callerRefusalOf], #7739).
     */
    private val authorizer: CommandAuthorizer,
    /**
     * The service's platform roles, its `PlatformRoles` declarations
     * ([me.ahoo.wow.runtime.node.AdmissionPlugins.platformRoles]): a caller's request a relaying node marked as one is
     * refused when its caller holds one outside the platform tenant ([callerRefusalOf], #7786).
     */
    private val platformRoles: PlatformRoles,
    /**
     * The access policies the node's kernel holds each command to
     * ([me.ahoo.wow.runtime.node.AdmissionPlugins.policies]): a relayed caller's request is admitted by its type's, as
     * the gateway admits it (#8499).
     */
    private val policies: WritePolicies,
    /** This node's service name: a service caller naming this service itself is exempt from [callPermits]. */
    private val service: String = "",
    /**
     * The commands other services may send as themselves (`wow.callers.<service>.commands`,
     * [me.ahoo.wow.runtime.node.AdmissionPlugins.callPermits], #7741).
     */
    private val callPermits: CommandPermits = CommandPermits.ALLOW_ALL,
) {
    private val refusalResolver = RefusalResolver(creations)
    private val refusedRetries = RefusedRetries(refusalResolver)
    private val refusalProofs = RefusalProofs(creations, refusalResolver)

    /** Returns a copy for a context's command intake, checking service callers against [callPermits] for [service]. */
    fun withCallPermits(service: String, callPermits: CommandPermits): ServiceCommandAdmission =
        ServiceCommandAdmission(
            validators,
            creations,
            tenants,
            authorizer,
            platformRoles,
            policies,
            service,
            callPermits,
        )

    /**
     * Admits [command] of [model], sent for the [acting] tenant (null when none is known).
     *
     * For server-owned commands ([isTheServersOwn], with [proveInLane] true), every refusal (tenant, oversized id,
     * validator, unaddressed) is routed through [RefusalProofs] so the kernel proves it inside the aggregate's lane
     * ([AdmittedCommand.Run]) or settles an unfindable/already-voided request ([AdmittedCommand.Answered]), throwing
     * [UnprovenRefusalException] if no lane can be located.
     *
     * For non-server-owned commands (relayed caller requests on the command topic, or commands carrying a caller),
     * form refusals stay at `ACCEPTED` ([AdmittedCommand.Refused]) with zero log lookups, and validator refusals check
     * committed requests via [RefusedRetries.of] without disclosing other callers' commits.
     */
    suspend fun <C : Any> admit(
        model: AggregateModel<*>,
        command: Command<C>,
        acting: String?,
        coordinator: WaitCoordinator,
        isServerOwn: Boolean = command.isTheServersOwn,
    ): AdmittedCommand {
        val own = isServerOwn
        val type = model.commandType(command.body.javaClass)
        val creation = model.decider(command.body.javaClass)?.creation ?: Creation.NONE
        malformed(command, acting)?.let { malformed ->
            if (!own) return AdmittedCommand.Refused(malformed)
            val sent = command.copyWith(ref = targetOf(command, acting) ?: command.ref)
            return prove(model, type.name, sent, malformed, creation)
        }
        val ref = refOf(command, acting)
        val sent = if (ref === command.ref) command else command.copyWith(ref = ref)
        invalid(model, sent)?.let { invalid ->
            if (own) return prove(model, type.name, sent, invalid, creation)
            return when (val retry = refusedRetries.of(model, sent, coordinator)) {
                null -> AdmittedCommand.Refused(invalid)
                is RefusedRetry.Voided -> AdmittedCommand.Refused(retry.error)
                is RefusedRetry.Admitted -> AdmittedCommand.Run(retry.command)
            }
        }
        unaddressed(model, sent)?.let { unaddressed ->
            if (!own) return AdmittedCommand.Refused(unaddressed)
            return prove(model, type.name, sent, unaddressed, creation)
        }
        val assigned = creations.assign(model, sent)
        if (assigned == null) {
            val voided = CreationIds.voided(sent.requestId)
            val body = me.ahoo.wow.kernel.RefusedCommand(type.name, voided)
            val wrapped = sent.asRefused(body = body)
            val known = KnownAnswer(
                me.ahoo.wow.kernel.CommandOutcome.Rejected(body.toRejection()),
                RefusalProofs.commandFunctionOf(model.type, type.name),
            )
            return AdmittedCommand.Answered(wrapped, known)
        }
        return AdmittedCommand.Run(assigned)
    }

    /**
     * Proves [error] for an unread or unknown-type command [wire] of [model] (`type` null when the type is unknown):
     * for server-owned records (`!wire.relayed && wire.caller == null && wire.causation != null`), routes through
     * [RefusalProofs] so the kernel proves the refusal in the lane (or answers a prior commit); returns
     * [AdmittedCommand.Refused] for non-server-owned records or blank ids. The command it proves keeps the source commit
     * it was sent from, as one that is read does ([admittedSource]), its causation and its headers: the node that owns
     * the aggregate, to which the refusal may be forwarded, tells a saga's or a timer's command by them, and compares its
     * source there.
     */
    suspend fun proveUnread(
        model: AggregateModel<*>,
        type: CommandType?,
        wire: CommandWire,
        error: ErrorInfo,
        isServerOwn: Boolean = !wire.relayed && wire.caller == null && (wire.causation != null || wire.replyTo != null),
    ): AdmittedCommand {
        val named = wire.id.isNotBlank() && wire.requestId.isNotBlank() && wire.sourceAppendId?.isBlank() != true
        if (!isServerOwn || !named) return AdmittedCommand.Refused(error)
        val unread = Command(
            id = wire.id,
            requestId = wire.requestId,
            ref = wire.ref,
            body = Unit,
            scope = wire.scope,
            headers = wire.headers,
            causation = wire.causation ?: Causation(wire.id, wire.id),
            operator = wire.operator,
            assigned = wire.assigned,
            sourceAppendId = wire.admittedSource(),
        )
        val target = targetOf(unread, wire.actingTenant) ?: wire.ref
        val creation = type?.let { model.decider(it.type)?.creation } ?: Creation.NONE
        val idFromBody = type != null && model.idFromBody(type.type)
        return prove(model, type?.name ?: wire.type, unread.copyWith(ref = target), error, creation, idFromBody)
    }

    private suspend fun prove(
        model: AggregateModel<*>,
        typeName: String,
        command: Command<*>,
        refusal: ErrorInfo,
        creation: Creation,
        idFromBody: Boolean = false,
    ): AdmittedCommand {
        val proof = refusalProofs.prove(model, typeName, command, refusal, creation, idFromBody)
        return when (proof) {
            is RefusalProof.Routed -> AdmittedCommand.Run(proof.command)
            is RefusalProof.Known -> AdmittedCommand.Answered(proof.command, proof.known)
        }
    }

    /** Why [command], sent for the [acting] tenant, is malformed (1 and 2); null when it is not. */
    private fun malformed(command: Command<*>, acting: String?): ErrorInfo? {
        val ref = try {
            refOf(command, acting)
        } catch (conflict: TenantConflictException) {
            return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, conflict.message!!)
        }
        val oversized = AggregateIds.oversized(
            command.requestId,
            ref.id.takeIf { ref.isAssigned },
            ref.tenantId,
            command.scope,
            command.body,
        )
        return oversized?.let { ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, it) }
    }

    /**
     * Why the command [wire] holds, of [type] of [model], is refused by this node's caller admission (#7676) or, for a
     * caller's request a relaying node marked as one ([CommandWire.relayed]), by its [platformRoles] (#7786) or its
     * [authorizer] (#7739); null when none refuses it. All are decided from what the record says beside its body, before
     * its body is read.
     *
     * 0. A marked one whose caller is of another tenant than the platform's and holds one of this node's [platformRoles]
     *    is refused with [FrameworkCodes.AUTH_FORBIDDEN], naming the rule ([PlatformRoles.refusalOf]), as this node's
     *    port refuses that caller before admission, a subject the framework reserves refused first as there: the
     *    serving service's platform roles decide, whatever the relaying node's are, since a role it declares grants
     *    power by this node's authorizer and access policies alone. A record no relaying node marked is not held to
     *    them here, as it is not authorized here (below).
     * 1. A command that carries a caller is admitted by [CallerAdmission.admit] with [tenants], as this node's port
     *    admits that caller, the caller acting in the target its request named ([CommandWire.target]), and its ref
     *    naming its tenant unless that is the one it was sent for ([CommandWire.actingTenant]). So a target the caller
     *    may not name, a tenant its type does not take, the platform tenant from a caller of another, a ref naming
     *    another tenant and a subject the framework reserves are refused here, by this node's policy, whatever the
     *    relaying node's is. A command with no target is admitted with its caller as written, an older relaying node's
     *    caller moved to where it acts or a producer's, whose reach is not checked again.
     * 2. A marked one is then authorized as this node's port authorizes a caller's request
     *    ([me.ahoo.wow.runtime.admission.CommandGateway], step 3), and as a call in service mode is (#7692): the caller
     *    as the relaying node authenticated it, its roles and attributes as that node resolved them, told that
     *    it is one a calling service vouches for ([CommandAction.vouched]); the ref in the tenant step 1 decided, the
     *    aggregate id the record names ([me.ahoo.wow.runtime.admission.CommandGateway.UNADDRESSED] for a creation that
     *    names none), the scope step 1 decided, and the creation of its decide function. A denial is answered with its
     *    own code and words, as the port answers it. The relaying node authorized it too, by its own authorizer; its
     *    answer decides nothing here.
     *
     * It differs from the port's authorization in three things. The aggregate id's length is checked after the
     * authorizer here ([admit], 2), before it at the port. A type whose body names its aggregate is authorized
     * here on the id the record names, before the body is read, where the port reads the body first for it; the
     * intake never compares the two. The port authorizes a transformation's result again, and the intake runs no
     * transformer.
     *
     * An authorizer that fails gives no answer, which refuses nothing and allows nothing: it is thrown as an
     * [AuthorizerFailedException], for the intake's subscription to ask again, pause the partition or park the
     * aggregate, by what it failed with. So is a cancellation of the authorizer's own, the caller still active (a
     * timeout of its own). A node's fatal error ([Fatals.fatalIn]) and the caller's own cancellation, checked
     * whatever reached the catch, are thrown as they are.
     *
     * A record no relaying node marked (the service's own topic-routed command, a saga's, a timer's, a producer's, an
     * older relaying node's) is not authorized here, whatever caller it carries; neither is a marked one with no
     * caller, which is no caller's request. A command with no caller is admitted: null. A caller [Caller] itself
     * refuses (a blank tenant or subject, a service with no subject) is the sender's mistake, refused with
     * [FrameworkCodes.COMMAND_MALFORMED] and its own message, as the command's build refuses it (#8089). So is a marked
     * record whose caller is a service acting as itself: only a caller's request is relayed, so no node writes one.
     */
    suspend fun callerRefusalOf(model: AggregateModel<*>, type: CommandType, wire: CommandWire): ErrorInfo? {
        val caller = try {
            wire.caller?.caller()
        } catch (refused: IllegalArgumentException) {
            val message = refused.message ?: "Its caller is refused."
            return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, message)
        } ?: return null
        if (wire.relayed && caller.service) {
            val message = "It is marked as a caller's request a service relayed, and its caller ${caller.subject} is a " +
                "service acting as itself."
            return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, message)
        }
        callPermitRefusal(model, type, caller)?.let { return it }
        if (wire.relayed) {
            // The port's refusals of the caller before admission, in its order (Authenticator, #7786).
            (Caller.reservedSubjectRefusal(caller) ?: platformRoles.refusalOf(caller))?.let {
                return ErrorInfo(FrameworkCodes.AUTH_FORBIDDEN, it)
            }
        }
        val origin = when (val answer = callerAnswerOf(model, wire.ref, caller, wire.target, wire.actingTenant)) {
            is CallerAdmission.Refused -> return ErrorInfo(answer.code, answer.message)
            is CallerAdmission -> answer
        }
        if (!wire.relayed) {
            return null
        }
        val ref = wire.ref.type.ref(origin.tenantId, wire.ref.id)
        val creation = model.decider(type.type)?.creation ?: Creation.NONE
        val action = CommandAction(type, ref, origin.scope, creation, vouched = true)
        return authorizationOf(caller, action)
    }

    /** [authorizer]'s denial of [caller]'s [action], null when it allows it; fails when it gives no answer. */
    @Suppress("TooGenericExceptionCaught") // Whatever the authorizer throws is no answer.
    private suspend fun authorizationOf(caller: Caller, action: CommandAction): ErrorInfo? {
        val denied = try {
            authorizer.refusalOf(caller, action)
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            // The caller's own cancellation propagates, whatever reached here.
            currentCoroutineContext().ensureActive()
            throw AuthorizerFailedException(failure)
        }
        return denied?.let { ErrorInfo(it.code, it.message) }
    }

    /**
     * [command] to an aggregate of [model], a relayed caller's request [callerRefusalOf] admits, in the tenant and scope
     * that admission decides, recording the caller acting there ([AdmissionIdentity.actingCaller]). With a [target], its
     * operator is the one
     * that admission decides, acting elsewhere only when this node keeps the target (one of the caller's own tenant and
     * scope is none unless this node reserves it, #7498). With none, its operator stays the one its sender recorded: a
     * command this service routed through its own topic keeps the one its own admission decided alike. A relaying
     * node's of an older version keeps the original caller's operator: acting elsewhere, beside a caller moved to where
     * it acts, when that node kept a target, which this admission would not give it; for an untargeted request not
     * acting elsewhere, as this admission gives it (in the original caller's tenant, which differs from the moved
     * caller's only where that node's own policy fixed the type's tenant). Its request facts stay its sender's. A command with no
     * caller is itself.
     */
    fun <C : Any> asItsCallers(
        model: AggregateModel<*>,
        command: Command<C>,
        target: TargetScope?,
        acting: String?,
    ): Command<C> {
        val caller = command.caller ?: return command
        val origin = callerAnswerOf(model, command.ref, caller, target, acting) as CallerAdmission
        val ref = command.ref.type.ref(origin.tenantId, command.ref.id)
        return command.copyWith(
            ref = ref,
            scope = origin.scope,
            operator = if (target != null) origin.operator else command.operator,
            caller = actingCaller(caller, ref, origin.scope),
        )
    }

    /**
     * Whether [type] is an internal command (`@InternalCommand`, its class's own mark), which this context answers as
     * one it does not have to a caller's request a relaying node relayed (#7676).
     */
    fun internal(type: CommandType): Boolean = type.type.isAnnotationPresent(InternalCommand::class.java)

    /**
     * [CallerAdmission.admit] of [caller], sending a command to [ref], an aggregate of [model], for the [acting] tenant,
     * acting in [target].
     */
    private fun callerAnswerOf(
        model: AggregateModel<*>,
        ref: AggregateRef,
        caller: Caller,
        target: TargetScope?,
        acting: String?,
    ): CallerAnswer {
        val named = ref.tenantId.takeUnless { it == acting }
        return CallerAdmission.admit(ref.type, model.ownership, policies.of(ref.type), caller, target, named, tenants)
    }

    /**
     * The aggregate [command], sent for the [acting] tenant, goes to: its ref in the tenant [tenants] gives it; null
     * when it is refused for naming another tenant than its type's fixed one.
     */
    fun targetOf(command: Command<*>, acting: String?): AggregateRef? = try {
        refOf(command, acting)
    } catch (_: TenantConflictException) {
        null
    }

    /** [command]'s ref, in the tenant [tenants] gives it for the [acting] tenant: itself when its tenant is that one. */
    private fun refOf(command: Command<*>, acting: String?): AggregateRef {
        val ref = command.ref
        val tenantId = tenants.tenantOf(ref.type, ref.tenantId, acting)
        return if (tenantId == ref.tenantId) ref else ref.type.ref(tenantId, ref.id)
    }

    /**
     * The error of [command], in its tenant, when the node's [validators] find violations in its body,
     * [FrameworkCodes.COMMAND_INVALID] listing them, as the gateway refuses an admitted command; null when it is valid.
     */
    private fun invalid(model: AggregateModel<*>, command: Command<*>): ErrorInfo? {
        val type = model.commandType(command.body.javaClass)
        val violations = validators.violationsOf {
            CommandCandidate(type, command.body, command.ref, command.scope, command.operator, command.caller)
        }
        return if (violations.isEmpty()) {
            null
        } else {
            ErrorInfo(
                FrameworkCodes.COMMAND_INVALID,
                "${type.name} is invalid.",
                violations
            )
        }
    }

    private fun callPermitRefusal(
        model: AggregateModel<*>,
        type: CommandType,
        caller: Caller,
    ): ErrorInfo? {
        if (!caller.service || isOwnService(caller)) {
            return null
        }
        val reason = callPermits.refusal(caller, model.type.context, model.type.name, commandNameOf(type))
            ?: return null
        return ErrorInfo(FrameworkCodes.CALL_COMMAND_FORBIDDEN, reason)
    }

    private fun isOwnService(caller: Caller): Boolean =
        service.isNotBlank() && caller.subject == "${Caller.SERVICE_SUBJECT_PREFIX}$service"

    private fun commandNameOf(type: CommandType): String =
        if (type.name.startsWith(SYSTEM_PREFIX)) type.name else type.name.substringAfterLast('.')

    private companion object {
        const val SYSTEM_PREFIX = "wow."
    }
}

/**
 * This node's command authorizer gave no answer on a relayed caller's request ([ServiceCommandAdmission.callerRefusalOf]):
 * it failed with [cause], which classifies the failure (a store's outage pauses the partition, a busy one pushes back)
 * and which the message names by its class alone, since its own message may carry the values it failed on (#6796).
 */
internal class AuthorizerFailedException(cause: Throwable) :
    RuntimeException("The command was not authorized: this node's authorizer failed (${cause.javaClass.name}).", cause)
