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
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.tenant.TenantConflictException
import me.ahoo.wow.spi.tenant.TenantPolicy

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
 *    violations in is refused as [FrameworkCodes.COMMAND_INVALID], listing them ([invalid]).
 * 4. One that names no aggregate whose id is its owner's, and has no owner, or whose owner is an id admission refuses,
 *    is refused as admission refuses its request; so is one that names no aggregate and does not create one, as
 *    [FrameworkCodes.COMMAND_MALFORMED], "`<command type>` needs an aggregate id.", the gateway's words
 *    ([AdmissionIdentity.unaddressed]).
 * 5. It is sent in that tenant, and a creation that names no aggregate takes the id its request created, or a new
 *    one, from [creations].
 *
 * A refusal ([refusalOf]) is answered by the caller before any aggregate decides the command, as its path answers
 * one: a saga's rejected command, a timer's rejected command, or the intake's rejection receipt; an admitted command
 * then takes its tenant and its id ([assign]).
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
     * Why [command], of [model], sent for the [acting] tenant (null when none is known), is refused (1 to 4), or null
     * when it is admitted, to [assign] its tenant and its id next. It does not suspend: a saga's and a timer's caller
     * answers a refusal before its first suspension, and keeps no more across it than before. The intake has asked
     * [callerRefusalOf] first, whose authorizer may have suspended.
     */
    fun refusalOf(model: AggregateModel<*>, command: Command<*>, acting: String?): ErrorInfo? {
        val ref = try {
            refOf(command, acting)
        } catch (conflict: TenantConflictException) {
            return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, conflict.message!!)
        }
        AggregateIds.oversized(
            command.requestId,
            ref.id.takeIf { ref.isAssigned },
            ref.tenantId,
            command.scope,
            command.body,
        )?.let { return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, it) }
        invalid(model, command, ref)?.let { return it }
        // One that names none and cannot be given one (no owner to take it from, or no creation) is the sender's mistake.
        unaddressed(model, command)?.let { return it }
        return null
    }

    /**
     * [command], of [model], sent for the [acting] tenant and admitted ([refusalOf]), in its tenant and with its aggregate
     * id assigned when it names none (5): a creation that names no aggregate takes the id its request created, or a new
     * one. Null when such a creation's request was voided: its caller refuses it as it refuses what [refusalOf] answers,
     * with [CreationIds.voided].
     */
    suspend fun <C : Any> assign(model: AggregateModel<*>, command: Command<C>, acting: String?): Command<C>? {
        val ref = refOf(command, acting)
        return creations.assign(model, if (ref === command.ref) command else command.copyWith(ref = ref))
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
     *    as the relaying node authenticated it, its attributes (roles included) as that node resolved them, told that
     *    it is one a calling service vouches for ([CommandAction.vouched]); the ref in the tenant step 1 decided, the
     *    aggregate id the record names ([me.ahoo.wow.runtime.admission.CommandGateway.UNADDRESSED] for a creation that
     *    names none), the scope step 1 decided, and the creation of its decide function. A denial is answered with its
     *    own code and words, as the port answers it. The relaying node authorized it too, by its own authorizer; its
     *    answer decides nothing here.
     *
     * It differs from the port's authorization in three things. The aggregate id's length is checked after the
     * authorizer here ([refusalOf], 2), before it at the port. A type whose body names its aggregate is authorized
     * here on the id the record names, before the body is read, where the port reads the body first for it; the
     * intake never compares the two. The port authorizes a transformation's result again, and the intake runs no
     * transformer.
     *
     * A failure of the authorizer fails that request alone ([CallerRefusal.failed]):
     * [FrameworkCodes.STORAGE_UNAVAILABLE] for a store's outage (a [StorageUnavailableException], busy included, direct
     * or among the causes), as at the port; [FrameworkCodes.COMMAND_FAILED] naming its class alone (#6796) for anything
     * else, an `Error` included, which the port answers as an unexpected error, a 500 with no Wow code (or an
     * application mapper's). Nothing is retried, paused or parked for it. A relayed request whose plan ends at ACCEPTED
     * is not run while the authorizer fails and leaves a WARN line, as a denial of one does. The subscription's own
     * per-attempt timeout of `wow.commands`, where one is set, is the only thing that retries and parks an entry for its
     * authorizer, one that hangs; with none, a slow authorizer holds its aggregate's lane and its partition's checkpoint,
     * while that partition's other aggregates go on, up to the subscription's `maxInFlight` entries. A stop of the lane
     * and a node's fatal error (below) leave the entry for a redelivery. A redelivery of a record whose request was
     * answered FAILED asks the authorizer again and may commit.
     *
     * Thrown instead, as the subscription does with them: a node's fatal error ([NodeFatals.isFatal]), which stops the
     * lane, and the caller's own cancellation, checked whatever reached the catch. A cancellation of the authorizer's
     * own, the caller still active (a timeout of its own), is a failure. A lane cancelled after that check (a stop) may
     * still settle the entry as failed.
     *
     * A record no relaying node marked (the service's own topic-routed command, a saga's, a timer's, a producer's, an
     * older relaying node's) is not authorized here, whatever caller it carries; neither is a marked one with no
     * caller, which is no caller's request. A command with no caller is admitted: null. A caller [Caller] itself
     * refuses (a blank tenant or subject, a service with no subject) is the sender's mistake, refused with
     * [FrameworkCodes.COMMAND_MALFORMED] and its own message, as the command's build refuses it (#8089). So is a marked
     * record whose caller is a service acting as itself: only a caller's request is relayed, so no node writes one.
     */
    suspend fun callerRefusalOf(model: AggregateModel<*>, type: CommandType, wire: CommandWire): CallerRefusal? {
        val caller = try {
            wire.caller?.caller()
        } catch (refused: IllegalArgumentException) {
            val message = refused.message ?: "Its caller is refused."
            return CallerRefusal(ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, message))
        } ?: return null
        if (wire.relayed && caller.service) {
            val message = "It is marked as a caller's request a service relayed, and its caller ${caller.subject} is a " +
                "service acting as itself."
            return CallerRefusal(ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, message))
        }
        callPermitRefusal(model, type, caller)?.let { return it }
        if (wire.relayed) {
            // The port's refusals of the caller before admission, in its order (Authenticator, #7786).
            (Caller.reservedSubjectRefusal(caller) ?: platformRoles.refusalOf(caller))?.let {
                return CallerRefusal(ErrorInfo(FrameworkCodes.AUTH_FORBIDDEN, it))
            }
        }
        val origin = when (val answer = callerAnswerOf(model, wire.ref, caller, wire.target, wire.actingTenant)) {
            is CallerAdmission.Refused -> return CallerRefusal(ErrorInfo(answer.code, answer.message))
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

    /** [authorizer]'s answer for [caller] and [action], as [callerRefusalOf] says: a denial, a failure, or null. */
    @Suppress("TooGenericExceptionCaught") // Whatever the authorizer throws fails this request alone.
    private suspend fun authorizationOf(caller: Caller, action: CommandAction): CallerRefusal? {
        val denied = try {
            authorizer.refusalOf(caller, action)
        } catch (failure: Throwable) {
            if (NodeFatals.isFatal(failure)) {
                throw failure
            }
            // The caller's own cancellation propagates, whatever reached here.
            currentCoroutineContext().ensureActive()
            return CallerRefusal.failed(failure)
        }
        return denied?.let { CallerRefusal(ErrorInfo(it.code, it.message)) }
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
     * The error of [command] when the node's [validators] find violations in its body, sent to [ref],
     * [FrameworkCodes.COMMAND_INVALID] listing them, as the gateway refuses an admitted command; null when it is valid.
     */
    private fun invalid(model: AggregateModel<*>, command: Command<*>, ref: AggregateRef): ErrorInfo? {
        val type = model.commandType(command.body.javaClass)
        val violations = validators.violationsOf {
            CommandCandidate(type, command.body, ref, command.scope, command.operator, command.caller)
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
    ): CallerRefusal? {
        if (!caller.service || isOwnService(caller)) {
            return null
        }
        val reason = callPermits.refusal(caller, model.type.context, model.type.name, commandNameOf(type))
            ?: return null
        return CallerRefusal(ErrorInfo(FrameworkCodes.CALL_COMMAND_FORBIDDEN, reason))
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
 * Why [ServiceCommandAdmission.callerRefusalOf] does not admit a command: [error], refused (REJECTED), or, with a [cause],
 * the authorizer failed with it and so did the request (FAILED).
 */
internal class CallerRefusal(val error: ErrorInfo, val cause: Throwable? = null) {
    companion object {
        /**
         * The authorizer failed with [cause]: [FrameworkCodes.STORAGE_UNAVAILABLE] in the store's own words for an
         * outage among its causes, as the port answers one (the gateway a direct one at admission, the HTTP layer one
         * among the causes); [FrameworkCodes.COMMAND_FAILED] naming the class alone for anything else, which the port
         * answers as an unexpected error.
         */
        fun failed(cause: Throwable): CallerRefusal {
            val unavailable = causesOf(cause).firstOrNull { it is StorageUnavailableException }
            val error = if (unavailable != null) {
                ErrorInfo(FrameworkCodes.STORAGE_UNAVAILABLE, unavailable.message ?: unavailable.javaClass.name)
            } else {
                ErrorInfo(
                    FrameworkCodes.COMMAND_FAILED,
                    "The command was not authorized: this node's authorizer failed (${cause.javaClass.name}).",
                )
            }
            return CallerRefusal(error, cause)
        }
    }
}
