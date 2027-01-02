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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.RejectionLog
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.runtime.CommandFanOut
import me.ahoo.wow.runtime.FanOutExecution
import me.ahoo.wow.runtime.ZeroAwaitingCounter
import me.ahoo.wow.runtime.admission.AdmissionIdentity.BodyId
import me.ahoo.wow.runtime.admission.AdmissionIdentity.OwnId
import me.ahoo.wow.runtime.admission.AdmissionIdentity.bodyId
import me.ahoo.wow.runtime.admission.AdmissionIdentity.callProblem
import me.ahoo.wow.runtime.admission.AdmissionIdentity.callerOf
import me.ahoo.wow.runtime.admission.AdmissionIdentity.headersOf
import me.ahoo.wow.runtime.admission.AdmissionIdentity.identityConflict
import me.ahoo.wow.runtime.admission.AdmissionIdentity.operatorOf
import me.ahoo.wow.runtime.admission.AdmissionIdentity.ownId
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.admissionRejected
import me.ahoo.wow.runtime.wait.commandFunction
import me.ahoo.wow.runtime.wait.isAcceptedOnly
import me.ahoo.wow.runtime.wait.reachedResult
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.observe
import me.ahoo.wow.spi.tenant.TenantPolicy
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/**
 * Admits commands: turns a [ServerCommandRequest] into an immutable [Command] and hands
 * it to the [WaitCoordinator] of its context, which checks its wait plan, routes it and waits for it.
 *
 * Admission runs in this order, and the first step that refuses answers the request:
 *
 * 1. Resolve the command type from [registry], by its model name or the part of it after the aggregate type
 *    (`AddItem` for `shop.cart.AddItem`), or by the class of a command object ([CommandBody.Value]),
 *    among the commands the aggregate decides and those mounted under it: a command this node does not serve is
 *    [FrameworkCodes.COMMAND_UNHANDLED]. An aggregate it does not serve is a peer context's when [peers] knows its contract:
 *    admitted as [PeerAdmission.admitPeer] says and sent to that context's command topic; any other is
 *    [FrameworkCodes.COMMAND_UNHANDLED].
 * 2. Decide the identity, each fact by one rule; a fact given twice, or missing, is
 *    [FrameworkCodes.COMMAND_MALFORMED]:
 *    - the tenant and the scope are the caller's; a [ServerCommandRequest.target] replaces them only for a caller with
 *      [Caller.crossScope][me.ahoo.wow.api.caller.Caller.crossScope], and is [FrameworkCodes.AUTH_FORBIDDEN] for any
 *      other, never ignored;
 *    - an aggregate type whose tenant [tenants] fixes is in that tenant whoever the caller is; a target
 *      that names another tenant for it is [FrameworkCodes.COMMAND_MALFORMED];
 *    - the aggregate id is the request's; a command that may create the aggregate may name none: it is authorized,
 *      read, transformed and validated with the id [UNADDRESSED], and takes its id at step 7, so that a request
 *      admission refuses claims nothing for it, and one it refuses before step 5 reads nothing. A
 *      request of a type one of [transformers] takes, a mounted command among them, may name none: its transformer
 *      finds the aggregate. A command whose body names its aggregate
 *      ([AggregateId][me.ahoo.wow.api.annotation.AggregateId]) has its body decoded here, as step 4 says, and its
 *      aggregate id is the body's: a request that names it too names the same one, and a blank one is
 *      [FrameworkCodes.COMMAND_MALFORMED]; a creation whose body names none is given one as above;
 *    - the command id is always a new global one from [ids]; the request id is the request's, or the command id;
 *    - the operator is the caller's ([me.ahoo.wow.api.caller.Caller.toOperator]): its subject in its
 *      own tenant, marked as acting elsewhere when a target was named; none for an anonymous caller;
 *    - a synchronous call's [ServerCommandRequest.call] is [FrameworkCodes.AUTH_FORBIDDEN] unless the caller
 *      is a [service][me.ahoo.wow.api.caller.Caller.service] identity, and [FrameworkCodes.COMMAND_MALFORMED] beside a target;
 *      from a service, the command's id, tenant, scope, operator, causation and propagating request facts
 *      ([CallContext.facts]) are the call's: a derived command, executed with the
 *      call's wait context as one from another context's command topic, and answered at COMMITTED, apart from
 *      the caller and within the timeout the call states ([ServerCommandRequest.wait], `Wow-Wait-Timeout`), the
 *      default wait timeout when it states none ([WaitCoordinator.call]). A call made for a caller's request
 *      ([CallContext.request]), which names no causation, is that caller's request instead ([CallContext.callerOf]):
 *      admitted by the rules above (#7509), authorized as that caller, one a calling service vouches for
 *      ([CommandAction.vouched]), and recorded with that caller and no causation, so the kernel's owner and space guard
 *      and the access policies decide it for that caller, as at the public port (#7692), whose refusals apply to it
 *      too ([CallContext.isOwn]); its id and wait are the call's;
 *    - a request header in the framework's namespace (`Wow-…`, `wow.…`) is refused: identity, ids and the wait have
 *      fields of their own.
 * 3. Authorize the action with [authorizer], before the body is decoded unless it names the aggregate; without one,
 *    every action is allowed here ([authorizes]), and the public port refuses the built-in aggregates' system commands
 *    itself.
 *    An id longer than 256 characters (a request, aggregate, tenant or space id) is [FrameworkCodes.COMMAND_MALFORMED]
 *    ([AdmissionLimits]).
 * 4. Decode the body as the command type with [mapper]; one that does not decode, or that writes `\u0000` in a string
 *    or a key, which not every store keeps ([AdmissionLimits]), is [FrameworkCodes.COMMAND_MALFORMED]. A command object is
 *    not decoded: it must be of the command type, and is checked as the JSON [mapper] writes it as. A request whose
 *    ref names another tenant than the one decided ([ServerCommandRequest.tenantId]) is [FrameworkCodes.COMMAND_MALFORMED] too.
 * 5. Transform the command with the one of [transformers] that takes its type, if any ([CommandTransformer]). The
 *    command it becomes must be decided by an aggregate this node serves ([FrameworkCodes.COMMAND_UNHANDLED] otherwise)
 *    and is admitted as a request of that type is (#7745), keeping the request's scope, request id, expected version
 *    and wait plan; [authorizer] authorizes it again when the type or the aggregate changed. A result that names no
 *    aggregate gets an id at step 7, as a creation without one does, when it creates its aggregate, and is
 *    [FrameworkCodes.AGGREGATE_NOT_FOUND] otherwise. The command's headers then name the input
 *    ([CommandTransformer.TRANSFORMED_FROM]), and so does every result ([CommandResult.transformedFrom]). A
 *    transformer that throws a [RejectedException] refuses the command with its rejection, as the kernel answers a
 *    decide function's: its code qualified with the input's aggregate type, with its message and extensions. A request
 *    that may have been sent before is looked up in [committed] once its transformer answered: one that committed is
 *    answered by that commit, whatever its transformer makes of it now (#10876, [TransformedRetries]).
 * 6. Validate the [CommandCandidate] with [validators]: their violations, together, are [FrameworkCodes.COMMAND_INVALID].
 *    For an external request that may have been sent before, [committed] is looked up first (#10852, [RefusedRetries]).
 *    For a service's own call, the refusal is proven inside the aggregate's lane ([RefusalProofs], #11185).
 * 7. Give a creation that names no aggregate its id: the id of the aggregate its request id already created in
 *    [committed], within the caller's scope, else a new one from [ids]' generator of the aggregate type, so a retry
 *    keeps it ([CreationIds]). Admission reads a store for a request here and in steps 5 and 6 alone, each at most once
 *    (step 5 once per type served, for one its transformer rejects), and under a generator that cannot aim, the
 *    request's claim is its one write.
 *    Then build the [Command], its wait plan the request's, or [WaitPlan.DEFAULT] within the coordinator's
 *    [default timeout][me.ahoo.wow.runtime.wait.WaitOptions.defaultTimeout] ([defaultWaitTimeout]) when it names none;
 *    its timeout capped by the coordinator's [maximum][me.ahoo.wow.runtime.wait.WaitOptions.maxTimeout].
 *
 * A service's own call (a saga's `context.call`) refused for its form in steps 1, 2 and 4 is proven in the aggregate's
 * lane once authorized ([CallRetries], #11059, #11185); a caller's is refused at ACCEPTED with zero lookups.
 * The coordinator then checks the plan, routes and waits; deduplication and scope checks are the kernel's.
 * Transformers are checked on construction ([Transformations]).
 *
 * A refusal is a result at ACCEPTED, REJECTED with its code, and the only result the flow emits. Until the command
 * is built, it names the facts decided so far; its ref names the aggregate id [UNADDRESSED] when none was decided.
 *
 * A command whose plan has only an ACCEPTED hop is answered once admitted, and runs detached from the request in a
 * supervised scope this gateway owns; it is not durable: [close] waits for the ones running, and a
 * node that stops before running one loses it.
 */
class CommandGateway @InternalWowApi constructor(
    private val registry: ModelRegistry,
    coordinators: Map<String, WaitCoordinator>,
    /** The node's authorizer, the application's or CoSec's; null when it has none. */
    authorizer: CommandAuthorizer? = null,
    transformers: List<CommandTransformer> = emptyList(),
    private val validators: List<CommandValidator> = emptyList(),
    /** The node's id generators: command ids from the global one, new aggregate ids per type. */
    @InternalWowApi
    val ids: IdGenerators = IdGenerators.DEFAULT,
    /** The tenant of each aggregate type: the caller's, unless fixed for the type. */
    @InternalWowApi
    val tenants: TenantPolicy = TenantPolicy.CALLERS,
    private val mapper: JsonMapper = ClusterCodec.mapper,
    private val clock: Clock = Clock.systemUTC(),
    detachedContext: CoroutineContext = Dispatchers.Default,
    /**
     * The streams committed for a request and the claims of creations, which a creation without an id, a command the
     * validators refuse and a retry of a transformed one read first: the node passes its contexts' logs' ([CommittedRequests.of]), with no default, so that no caller forgets them.
     */
    committed: CommittedRequests,
    /**
     * The access policies the node's kernel holds each command to ([WritePolicies]), which admission reads too: a
     * reserved target of another tenant than its caller's opens a type a policy governs only when the policy's write
     * predicate requires the target's owner (#8499). The node passes its own, with no default, so that no caller
     * forgets them.
     */
    private val policies: WritePolicies,
    /** Sees each admission; the admitted command executes in the admission's trace. */
    private val observer: Observer = Observer.NONE,
    /**
     * The commands of peer contexts this gateway sends to their command topics; none by
     * default, and an aggregate this node does not serve is then [FrameworkCodes.COMMAND_UNHANDLED].
     */
    private val peers: PeerCommands? = null,
    /** Whether it admits commands from the start; a node's gateway does not until the node is ready to join. */
    started: Boolean = true,
    /** Boundary port for commands that fan out to multiple child instances under one public address. */
    private val fanOut: CommandFanOut = CommandFanOut.NONE,
) {
    /**
     * Whether one of the node's authorizers decides Wow's operational commands
     * ([CommandAuthorizer.decidesOperational]): without one, the public port refuses the system commands of Wow's
     * built-in aggregates, the jobs' and the snapshot rebuild's, never allowing them by default, whatever the node's
     * other authorizers allow. The node's own code in the process and a service's own call on the internal port are
     * not refused; a caller's request made through a call is, as at the public port (#7692).
     */
    @InternalWowApi
    val decidesOperational: Boolean = authorizer?.decidesOperational == true

    private val authorizer: CommandAuthorizer = authorizer ?: CommandAuthorizer.ALLOW_ALL

    /**
     * Whom the job [job] of [context] runs for, or null for a name none of the context's jobs has: the edge refuses a
     * command to a job of the whole service from a caller confined to one tenant, before an authorizer is asked.
     */
    @InternalWowApi
    fun jobScopeOf(context: String, job: String): JobScope? = fanOut.jobScopeOf(context, job)

    private val creations = CreationIds(ids, committed)
    private val refusalResolver = RefusalResolver(creations)
    private val refusedRetries = RefusedRetries(refusalResolver)
    private val refusalProofs = RefusalProofs(creations, refusalResolver)

    /** How a body is read as its command type. */
    private val bodies = CommandBodies(mapper)

    private val coordinators: Map<String, WaitCoordinator> = coordinators.toMap()
    private val peerCoordinator: WaitCoordinator? = this.coordinators.values.firstOrNull()
    private val detached = CoroutineScope(SupervisorJob() + detachedContext)

    /** The admission of a peer context's command, sent to its command topic; null when no peers are configured. */
    private val peerAdmission: PeerAdmission?

    /** Step 5: the transformers, and the command each makes of the one a request names. */
    private val transformedRetries =
        TransformedRetries(registry, tenants, this.authorizer, policies, refusalResolver, this.coordinators)
    private val transformations =
        Transformations(registry, transformers, tenants, this.authorizer, policies, transformedRetries)

    private val callRetries = CallRetries(
        registry, transformations.transformers.keys, tenants, this.authorizer, policies, refusalResolver,
        this.coordinators, transformedRetries, refusalProofs, fanOut,
    )

    /** Whether the node admits commands now, by its state; the node's lifecycle opens it once the node can join. */
    internal val gate = NodeGate(started)

    /** The requests between their check of the gate's `closed` and the launch of their detached command, if any. */
    private val admissions = ZeroAwaitingCounter()

    init {
        val missing = registry.contexts - this.coordinators.keys
        require(missing.isEmpty()) { "Contexts without a wait coordinator: $missing" }
        require(peers == null || peerCoordinator != null) {
            "Relaying commands to peers requires at least one wait coordinator."
        }
        peerAdmission = peers?.let {
            PeerAdmission(it, validators, this.authorizer, bodies, peerCoordinator!!.options)
        }
    }

    /**
     * The aggregate types that take [command], a command class, for a request that leaves its type out: the ones this
     * node decides or mounts it on, and the ones a peer context's contract lists it for.
     */
    @InternalWowApi
    fun aggregatesOf(command: Class<*>): List<AggregateType> {
        val local = registry.models.filter { model ->
            model.findCommandType(command) != null || model.mountedCommandTypes.any { it.type == command }
        }.map { it.type }
        return (local + peers?.aggregatesOf(command).orEmpty()).distinct()
    }

    /**
     * Admits [request] and emits its results: an admission refusal alone, or what its wait emits for each hop as it is
     * reached (see [WaitCoordinator.stream]); for a plan with only an ACCEPTED hop, that result alone. The command is
     * admitted when the flow is collected.
     */
    fun send(request: ServerCommandRequest): Flow<CommandResult> = flow {
        dispatch(request, streaming = true) { emit(it) }
    }

    /**
     * Admits [request] and hands [emit] what [send] emits; unless [streaming], only the result its wait ends with,
     * without the flow of every hop.
     */
    private suspend fun dispatch(
        received: ServerCommandRequest,
        streaming: Boolean,
        emit: suspend (CommandResult) -> Unit,
    ) {
        val request = named(received)
        val observed = observer.admitting(request.context, request.aggregate, request.command, request.trace)
        // The command executes in the admission's trace.
        val trace = observed.context
        // Counted until a detached command is launched, or a peer's command is sent, so close() waits for it.
        val (admission, accepted) = counted {
            val admission = observed.observe { admitting(request).also { observed.outcome(it.observedName) } }
            admission to traced(trace) { acceptedOnly(admission) }
        }
        when (admission) {
            is Admission.Refused -> emit(observedRefusal(admission.result))
            is Admission.Relayed -> if (accepted != null) emit(accepted) else relay(admission, streaming, trace, emit)
            is Admission.Admitted -> {
                val coordinator = coordinators.getValue(admission.command.ref.type.context)
                val from = admission.transformedFrom
                val tagged: suspend (CommandResult) -> Unit = {
                    emit(if (from == null) it else it.copyWith(transformedFrom = from))
                }
                val expanded = admission.fanOut
                if (expanded != null) {
                    val run: suspend (Command<*>) -> CommandResult = { child ->
                        traced(trace) { executeAdmitted(coordinator, admission.model, child, admission.call) }
                    }
                    dispatchFanOut(coordinator, admission, expanded, accepted, streaming, run, tagged)
                    return
                }
                val call = admission.call
                if (call != null) {
                    // Apart from the caller and bounded by its plan's timeout.
                    val (model, command) = admission.model to admission.command
                    tagged(traced(trace) { executeAdmitted(coordinator, model, command, call, admission.known) })
                } else if (accepted != null) {
                    tagged(accepted)
                } else if (streaming || admission.known != null) {
                    val streamed = streamed(coordinator, admission)
                    val results = if (trace === EmptyCoroutineContext) streamed else streamed.flowOn(trace)
                    if (streaming) results.collect { tagged(it) } else tagged(results.last())
                } else {
                    tagged(traced(trace) { executeAdmitted(coordinator, admission.model, admission.command, null) })
                }
            }
        }
    }

    /** Dispatches a fanning-out command to all child instances and emits the aggregated result on the parent ref. */
    private suspend fun dispatchFanOut(
        coordinator: WaitCoordinator,
        admission: Admission.Admitted,
        expanded: FanOutExecution,
        accepted: CommandResult?,
        streaming: Boolean,
        execute: suspend (Command<*>) -> CommandResult,
        emit: suspend (CommandResult) -> Unit,
    ) {
        val parent = admission.command
        val function = commandFunction(admission.model, parent)
        val committedHop = Hop.committed(parent.ref.type.context)
        if (accepted != null) {
            emit(accepted)
            return
        }
        if (admission.call != null) {
            emit(expanded.run(function, clock, committedHop, execute))
            return
        }
        coordinator.validatePlan(parent)?.let { reason ->
            observer.observed(ObservedEvent.Refused(parent.ref.type, ResultCodes.WAIT_INVALID))
            emit(admissionRejected(parent, function, ResultCodes.WAIT_INVALID, reason, clock.millis()))
            return
        }
        if (streaming) {
            currentCoroutineContext()[StreamedWait]?.accepted?.invoke()
            emit(reachedResult(parent, function, Hop.accepted(parent.ref.type.context), clock.millis()))
        }
        emit(expanded.run(function, clock, committedHop, execute))
    }

    /** The results of [admission]'s command as its wait reaches them: executed, or answered as it is known. */
    private fun streamed(coordinator: WaitCoordinator, admission: Admission.Admitted): Flow<CommandResult> =
        admission.known?.let { coordinator.answer(admission.model, admission.command, it) }
            ?: coordinator.stream(admission.model, admission.command)

    /**
     * [admission]'s result when its plan is ACCEPTED only, run while the admission is counted: a command of this node,
     * accepted, its detached execution launched; a peer's, sent to its command topic. Null for any other plan, which
     * its wait keeps until it ends.
     */
    private suspend fun acceptedOnly(admission: Admission): CommandResult? = when (admission) {
        is Admission.Refused -> null
        // One that committed before does not run: its wait, answered at ACCEPTED, launches nothing.
        is Admission.Admitted -> admission.takeIf {
            it.call == null && it.known == null && it.command.wait.isAcceptedOnly
        }?.let {
            val coordinator = coordinators.getValue(it.command.ref.type.context)
            val expanded = it.fanOut
            if (expanded == null) {
                coordinator.accept(it.model, it.command, detached)
            } else {
                val function = commandFunction(it.model, it.command)
                val acceptedHop = Hop.accepted(it.command.ref.type.context)
                expanded.run(function, clock, acceptedHop) { child -> coordinator.accept(it.model, child, detached) }
            }
        }
        is Admission.Relayed -> admission.takeIf { it.command.wait.isAcceptedOnly }?.let { (command, function, relay) ->
            peerCoordinator!!.acceptRelayed(command, function, relay)
        }
    }

    /** Executes one admitted command on [coordinator], as a synchronous call when [call] is set, or answers it [known]. */
    private suspend fun executeAdmitted(
        coordinator: WaitCoordinator,
        model: AggregateModel<*>,
        command: Command<*>,
        call: CallContext?,
        known: KnownAnswer? = null,
    ): CommandResult = if (call != null) {
        coordinator.call(model, command, call.wait, known)
    } else {
        coordinator.execute(model, command)
    }

    /**
     * [request] naming its command type, when it was built from a command object that names it by its class
     * ([ServerCommandRequest.of]): the type of that class the aggregate decides or mounts, on this node, or
     * the one its peer context's contract lists. A class neither has is left as it is, and admission refuses it.
     */
    private fun named(request: ServerCommandRequest): ServerCommandRequest {
        val value = (request.body as? CommandBody.Value)?.command ?: return request
        val type = value.javaClass
        if (request.command != type.name) {
            return request
        }
        val aggregate = AggregateType(request.context, request.aggregate)
        val name = registry.find(aggregate)?.let { model ->
            (model.findCommandType(type) ?: model.mountedCommandTypes.firstOrNull { it.type == type })?.name
        } ?: peers?.let { peers -> peers.aggregateOf(aggregate)?.let { peers.resolve(aggregate, it, type.name)?.name } }
        return if (name == null) request else request.copyWith(command = name)
    }

    /**
     * Sends [admission], a peer's command whose plan waits past ACCEPTED, through its command topic and hands [emit]
     * its results as [dispatch] does; any coordinator follows its wait, which no execution here is part of. One whose
     * plan is ACCEPTED only is sent while it is counted ([acceptedOnly]).
     */
    private suspend fun relay(
        admission: Admission.Relayed,
        streaming: Boolean,
        trace: CoroutineContext,
        emit: suspend (CommandResult) -> Unit,
    ) {
        val coordinator = peerCoordinator!!
        val (command, function, relay) = admission
        when {
            streaming -> {
                val relayed = coordinator.relay(command, function, relay)
                (if (trace === EmptyCoroutineContext) relayed else relayed.flowOn(trace)).collect { emit(it) }
            }

            else -> emit(traced(trace) { coordinator.executeRelayed(command, function, relay) })
        }
    }

    /**
     * [refused], told to the observer by its code and logged at DEBUG ([RejectionLog]): refusing is ordinary work.
     */
    private fun observedRefusal(refused: CommandResult): CommandResult = refused.also { result ->
        result.error?.let {
            observer.observed(ObservedEvent.Refused(result.ref.type, it.code))
            val type = result.ref.type
            RejectionLog.refused(result.ref, "$type.${result.function.name}", it.code, result.requestId)
        }
    }

    /** Runs [block] in the admission's [trace], switching context only when there is one. */
    private suspend inline fun <T> traced(trace: CoroutineContext, crossinline block: suspend () -> T): T =
        if (trace === EmptyCoroutineContext) block() else withContext(trace) { block() }

    /**
     * The timeout of a command of [context] whose request names none: its coordinator's
     * [default][me.ahoo.wow.runtime.wait.WaitOptions.defaultTimeout], at most its maximum; [WaitPlan.DEFAULT_TIMEOUT]
     * for a context this gateway does not admit. An edge whose request names a plan but no timeout gives the plan
     * this timeout.
     */
    @InternalWowApi
    fun defaultWaitTimeout(context: String): Duration =
        coordinators[context]?.options?.defaultTimeout ?: WaitPlan.DEFAULT_TIMEOUT

    /**
     * Whether the node is on standby ([me.ahoo.wow.runtime.node.ServiceNode.start]): every request is refused with
     * [FrameworkCodes.NODE_STANDBY], before anything of it is read, until the node is activated.
     */
    @InternalWowApi
    var standby: Boolean by gate::standby

    /** Admits [request] and returns the result its wait ends with: the last one [send] emits. */
    suspend fun execute(request: ServerCommandRequest): CommandResult {
        var last: CommandResult? = null
        dispatch(request, streaming = false) { last = it }
        return checkNotNull(last) { "Request ${request.requestId} ended without a result." }
    }

    /**
     * Refuses new requests from now on ([FrameworkCodes.NODE_CLOSING]), waits for the admissions under way and the
     * detached commands accepted before, together at most [timeout] (the node's drain timeout), and closes their scope.
     *
     * An admission ends by its own send's deadline once admitted (`min(plan, wait.maxTimeout)`), but the application's
     * plugins it runs first and a detached command's run (its execution or forward) are bounded by nothing of the
     * gateway's. At [timeout], the detached commands still running are cancelled with the scope, and an admission still
     * under way is refused ([FrameworkCodes.NODE_CLOSING]) once its plugins return: nothing of it is launched or sent.
     */
    @InternalWowApi
    suspend fun close(timeout: Duration) {
        gate.closed = true
        coordinators.values.forEach { it.stopDetached() }
        val ended = withTimeoutOrNull(timeout) {
            // A request counted before it read `closed` launches its detached command, if any, before it is uncounted.
            admissions.awaitZero()
            while (true) {
                val running = detached.coroutineContext.job.children.toList()
                if (running.isEmpty()) {
                    break
                }
                running.joinAll()
            }
        }
        if (ended == null) {
            logger.warn {
                "The gateway closes after $timeout: ${admissions.value} admissions under way are refused when they " +
                    "get past admission, ${detached.coroutineContext.job.children.count()} detached commands running " +
                    "are cancelled."
            }
        }
        detached.cancel()
    }

    /** Runs [block], an admission and the launch of its detached command, counted in [admissions]. */
    private inline fun <T> counted(block: () -> T): T {
        admissions.increment()
        try {
            return block()
        } finally {
            admissions.decrement()
        }
    }

    /**
     * [admit]s [request]; a store that admission reads (the stream its request id committed) and that is unavailable
     * refuses it FAILED with [FrameworkCodes.STORAGE_UNAVAILABLE], and a retry check that cannot be decided answers
     * FAILED with [FrameworkCodes.COMMAND_UNKNOWN]: nothing ran, so a retry with the same request id is safe.
     */
    private suspend fun admitting(request: ServerCommandRequest): Admission {
        val commandId = request.call?.takeIf { request.caller.service }?.commandId ?: ids.global.next()
        val facts = Facts(request, commandId, tenants, clock)
        return try {
            val admission = admit(request, facts).let { callRetries.of(request, facts, it) ?: it }
            if (!detached.isActive && admission !is Admission.Refused) gate.closing(facts) else admission
        } catch (unavailable: StorageUnavailableException) {
            logger.warn(FailureReasons.DEFAULT.forLog(unavailable)) {
                "Request ${facts.requestId} was not admitted: a store is unavailable " +
                    "(${FailureReasons.DEFAULT.reasonOf(unavailable)})."
            }
            facts.refuse(FrameworkCodes.STORAGE_UNAVAILABLE, STORAGE_UNAVAILABLE, CommandResult.Status.FAILED)
        } catch (unknown: RetryCheckUnknownException) {
            logger.warn(FailureReasons.DEFAULT.forLog(unknown)) {
                "Request ${facts.requestId} committed, but its retry could not be decided " +
                    "(${FailureReasons.DEFAULT.reasonOf(unknown)})."
            }
            facts.refuse(FrameworkCodes.COMMAND_UNKNOWN, RETRY_UNKNOWN, CommandResult.Status.FAILED)
        } catch (unproven: UnprovenRefusalException) {
            logger.warn { "Request ${facts.requestId} refusal (${unproven.code}) could not be proven." }
            facts.refuse(FrameworkCodes.COMMAND_UNKNOWN, RETRY_UNKNOWN, CommandResult.Status.FAILED)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun admit(request: ServerCommandRequest, facts: Facts): Admission {
        gate.refusalOf(facts)?.let { return it }
        // 1. The command type.
        val model = registry.find(facts.type) ?: return peerAdmission?.admitPeer(request, facts)
            ?: facts.refuse(FrameworkCodes.COMMAND_UNHANDLED, "No aggregate ${facts.type} is served here.")
        val unhandled = "${facts.type} has no command ${request.command}."
        val commandType = model.commandNamed(request.command)
            ?: return facts.form(facts.refuse(FrameworkCodes.COMMAND_UNHANDLED, unhandled))
        val transformer = transformations.transformers[commandType.name]
        val decider = model.decider(commandType.type)
        if (decider == null && transformer == null) {
            return facts.form(facts.refuse(FrameworkCodes.COMMAND_UNHANDLED, unhandled))
        }
        facts.function = functionOf(facts.type, commandType)
        // 2. The identity.
        val creation = decider?.creation ?: Creation.NONE
        val owned = model.idSource == AggregateIdSource.OWNER
        val fromBody = decider != null && model.idFromBody(commandType.type)
        identityConflict(request, creation, transformed = transformer != null || owned || fromBody)
            ?.let { return facts.malformed(it) }
        val call = request.call
        callProblem(request)?.let { (code, message) -> return facts.refuse(code, message) }
        val root = call?.request
        val sender = if (call != null && !request.derived) call.callerOf(request.caller) else request.caller
        val target = when {
            root != null -> root.target
            call != null -> TargetScope(call.tenantId, call.scope)
            else -> request.targetScope
        }
        val answer = CallerAdmission.admit(
            facts.type,
            model.ownership,
            policies.of(facts.type),
            sender,
            target,
            request.tenantId,
            tenants,
            called = request.derived,
            acting = call?.actingTenant,
        )
        val origin = when (answer) {
            is CallerAdmission.Refused -> return facts.refuse(answer.code, answer.message)
            is CallerAdmission -> answer
        }
        val tenantId = origin.tenantId
        val scope = origin.scope
        // Before any store is read for the request, the creation lookup by its request id included.
        AggregateIds.oversized(facts.requestId, request.aggregateId, tenantId, scope)
            ?.let { return facts.malformed(it) }
        // A command whose body names its aggregate is read now, so that its authorization names that aggregate.
        val early = if (fromBody) {
            bodies.bodyProblem(request.body)?.let { return facts.malformed(it) }
            bodies.decode(request.body, commandType.type)
                .orElse { return facts.form(facts.undecodable(it, commandType.name)) }
        } else {
            null
        }
        val namedId = if (owned) {
            when (val id = ownId(request.aggregateId, scope, sender)) {
                is OwnId.Refused -> {
                    facts.ref = facts.type.ref(tenantId, request.aggregateId ?: UNADDRESSED)
                    val refusal = facts.refuse(id.code, id.message)
                    return if (id.code == FrameworkCodes.COMMAND_MALFORMED) facts.form(refusal) else refusal
                }

                is OwnId.Of -> id.id
            }
        } else if (early != null) {
            val named = bodyId(commandType.name, request.aggregateId, creation) { model.aggregateIdOf(early.value) }
            when (named) {
                is BodyId.Refused -> {
                    facts.ref = facts.type.ref(tenantId, request.aggregateId ?: UNADDRESSED)
                    return facts.malformed(named.message)
                }

                is BodyId.Of -> named.id
            }
        } else {
            request.aggregateId
        }
        // A creation that names no aggregate is authorized as one: its id is chosen once it is admitted, at step 7.
        facts.ref = facts.type.ref(tenantId, namedId ?: UNADDRESSED)
        // 3. Action-level authorization.
        authorizer.refusalOf(sender, CommandAction(commandType, facts.ref, scope, creation, request.vouched))
            ?.let { return facts.refuse(it) }
        facts.authorized = facts.ref
        // 4. The body, unless it was read for its aggregate.
        val decoded = early ?: run {
            bodies.bodyProblem(request.body)?.let { return facts.malformed(it) }
            bodies.decode(request.body, commandType.type)
                .orElse { return facts.form(facts.undecodable(it, commandType.name)) }
        }
        AggregateIds.oversizedBody(decoded.value)?.let { return facts.malformed(it) }
        // 5. The transformation.
        val headers = headersOf(request, origin)
        var command = Resolved(model, commandType, decoded.value, headers)
        val operator = operatorOf(request, origin)
        if (transformer != null) {
            val asked = TransformerRequest(request, facts, commandType, decoded.value, headers, sender, origin)
            command = when (val transformed = transformations.transform(transformer, asked)) {
                is Admission.Refused -> return transformed
                is Admission.Admitted -> return transformed
                is Resolved -> transformed
            }
        }
        // 6. Validation.
        val caller = callerOf(request, sender, facts.ref, scope)
        val targetCoordinator = coordinators.getValue(facts.ref.type.context)
        val drafted = commandOf(request, facts, command, scope, operator, caller, targetCoordinator.options)
        val fansOut = fanOut.fansOut(facts.ref.type, facts.ref.id, command.type.name)
        val violations = validators.violationsOf { candidateOf(command, facts.ref, scope, operator, caller) }
        if (violations.isNotEmpty()) {
            val invalid = "${command.type.name} is invalid."
            val refused = facts.refuse(FrameworkCodes.COMMAND_INVALID, invalid, violations = violations)
            // Fanning-out commands commit under per-child refs/requestIds, never under the parent ref (#11185).
            if (!facts.sentBefore || fansOut || facts.withheld) return refused
            if (request.derived && facts.transformedFrom == null) {
                return refusalProofs.admitIfLocatable(command.model, command.type, drafted, refused, facts, call)
            }
            val transformed = facts.transformedFrom != null
            val retry = refusedRetries.of(
                command.model,
                drafted,
                targetCoordinator,
                allowVoidConflict = !transformed || authorizer === CommandAuthorizer.ALLOW_ALL,
            ) { stream ->
                if (!transformed || authorizer === CommandAuthorizer.ALLOW_ALL) {
                    true
                } else {
                    transformedRetries.allowsCommitted(
                        model = command.model,
                        stream = stream,
                        sender = sender,
                        scope = scope,
                        vouched = request.vouched,
                        alreadyAllowed = { type, ref ->
                            (type == command.type && ref == facts.ref) ||
                                (type == commandType && ref == facts.authorized)
                        },
                        denyUnknown = true,
                    )
                }
            }
            return when (retry) {
                null -> refused
                is RefusedRetry.Voided -> facts.refuse(retry.error.code, retry.error.message)
                is RefusedRetry.Admitted -> {
                    facts.ref = retry.command.ref
                    Admission.Admitted(command.model, retry.command, facts.transformedFrom, call)
                }
            }
        }
        if (facts.withheld) return facts.refuseWithheld()
        // 7. The command. Only now is a claim written, for the id of a creation that names none.
        fanOut.validate(facts.ref, command.type.name, command.body, request.expectedVersion)?.let { problem ->
            val refused = facts.refuse(problem.code, problem.message)
            return if (problem.provable && request.derived && facts.transformedFrom == null) {
                refusalProofs.admitIfLocatable(command.model, command.type, drafted, refused, facts, call)
            } else {
                refused
            }
        }
        val admitted = creations.assign(command.model, drafted)
            ?: return CreationIds.voided(facts.requestId).let { facts.refuse(it.code, it.message) }
        facts.ref = admitted.ref
        val expanded = fanOut.expand(admitted, command.type.name, ids.global::next)
        return Admission.Admitted(command.model, admitted, facts.transformedFrom, call, expanded)
    }

    @InternalWowApi
    companion object {
        /** The aggregate id a refusal's ref names when admission had decided none. */
        @InternalWowApi
        const val UNADDRESSED: String = AggregateRef.UNASSIGNED

        /** Fixed detail when a store is unavailable at admission, keeping backend specifics in the log. */
        private const val STORAGE_UNAVAILABLE: String = "The storage is unavailable."

        /** Fixed detail when a committed retry's duplicate check is undecidable, keeping internals in the log. */
        private const val RETRY_UNKNOWN: String = "The outcome of this request is not known."

        private val logger = KotlinLogging.logger {}
    }
}
