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

package me.ahoo.wow.test

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.kernel.CommandCalls
import me.ahoo.wow.kernel.route.RouteCallCommands
import me.ahoo.wow.kernel.route.RouteCallQueries
import me.ahoo.wow.kernel.route.RouteCallRefusals
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.call.requestIdOf
import me.ahoo.wow.spi.tenant.TenantPolicy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A call of a service route as a test gives it to the handler: [caller], acting in [target] (null for [caller]'s own
 * tenant and scope), under [requestId], its reads on [queries] and its commands through [commands].
 *
 * The call acts in its caller's own tenant and scope unless [target] names others, as a node's call acts in the
 * `Wow-Scope` target of a caller that may name one: [RouteCall.caller] stays the caller in its own tenant and scope. A
 * caller that may not name [target] is refused when the call is built, with the node's `403 wow.auth.forbidden`
 * ([WowProblemException]), as a service route refuses the request before its handler runs.
 * Its reads are [queries], the query side before a caller is chosen (what `memoryQueries` gives), asked as [caller] in
 * [target]; its commands are [commands] sending as [caller], in [target] for what a request leaves out. Both by the
 * rules a node applies to them ([RouteCallQueries], [RouteCallCommands]).
 *
 * A command it sends with no request id of its own takes one derived from [requestId], as a node's call does (#8973):
 * a call is one `routeCall`, so a test that calls a handler again under the same request id, as a retrying caller
 * would, builds another with that id, and sees each command sent under the same id while its request names the
 * aggregate it named in the first call, or again names none, and sends the same command type. Any other takes another
 * id, with which a node commits on two aggregates, or on one aggregate twice, such as when the first call named none
 * and created the aggregate the retry names (#10899).
 *
 * Left at a default: the anonymous caller ([Caller.ANONYMOUS]), its own tenant and scope, the request id
 * `request-1`, and neither queries nor commands. A handler that reads or sends then fails the test, naming what to
 * give `routeCall`; an [answeringCommandClient] answers the commands, and `memoryQueries` of `wow-test-query` serves
 * the reads.
 */
fun routeCall(
    caller: Caller = Caller.ANONYMOUS,
    target: TargetScope? = null,
    queries: QueryApi? = null,
    commands: CommandClient? = null,
    requestId: String = "request-1",
    platformRoles: PlatformRoles = PlatformRoles.NONE,
): RouteCall = TestRouteCall(
    caller = caller,
    givenTarget = target,
    platformRoles = platformRoles,
    tenants = TenantPolicy.CALLERS,
    givenQueries = queries,
    givenCommands = commands,
    requestId = requestId,
)

/**
 * A call of a service route acting in [target] (null for [caller]'s own tenant and scope), with [reserved] as the
 * targets the service reserves ([ReservedTargets]): the call's target is decided by the node's own rule
 * ([TenantPolicy.targetOf]), so a target that names no tenant keeps none on the commands it sends (landing in a
 * type's fixed tenant), and a target named exactly as [reserved] stays a target even when it is [caller]'s own tenant
 * and scope.
 */
@ExperimentalWowApi
fun routeCall(
    caller: Caller = Caller.ANONYMOUS,
    target: TargetScope? = null,
    reserved: ReservedTargets,
    queries: QueryApi? = null,
    commands: CommandClient? = null,
    requestId: String = "request-1",
    platformRoles: PlatformRoles = PlatformRoles.NONE,
): RouteCall = TestRouteCall(
    caller = caller,
    givenTarget = target,
    platformRoles = platformRoles,
    tenants = TenantPolicy.CALLERS.withReserved(reserved.targets),
    givenQueries = queries,
    givenCommands = commands,
    requestId = requestId,
)

private class TestRouteCall(
    override val caller: Caller,
    givenTarget: TargetScope?,
    private val platformRoles: PlatformRoles,
    private val tenants: TenantPolicy,
    private val givenQueries: QueryApi?,
    private val givenCommands: CommandClient?,
    override val requestId: String,
) : RouteCall {
    /**
     * Where the call acts, as a `Wow-Scope` naming it would put it, by the node's own rule ([TenantPolicy.targetOf]):
     * none when it acts in the caller's own tenant and scope without being named exactly as reserved.
     */
    private val target: TargetScope? = tenants.targetOf(caller, givenTarget)

    init {
        // Admitted before anything of the call is used, as a service route refuses before its handler runs, in its
        // order: the caller (#10042), its target (#9864), then its request id (#10042).
        RouteCallRefusals.callerOf(caller, platformRoles)?.let { throw problem(FrameworkCodes.AUTH_FORBIDDEN, it) }
        admitTarget()
        RouteCallRefusals.requestIdOf(requestId)?.let { throw problem(FrameworkCodes.REQUEST_MALFORMED, it) }
    }

    override val tenantId: String = target?.tenantId ?: caller.tenantId

    override val scope: Scope = target?.scope ?: caller.scope

    /**
     * The request ids of the commands the call sends with none of their own, derived from [requestId] as a node derives
     * them (#8973): a test calling a handler twice with one request id sees it send the same ids while each request
     * names the same aggregate, or again none (#10899). The call names no route, so they are not the ids a node gives
     * the same call.
     */
    private val requests = RouteCallRequests(
        "",
        caller,
        target,
        requestId,
        ClassPathCommandTypes.of().routeCommandNames(),
    )

    override val queries: Queries
        get() {
            return RouteCallQueries.of(
                checkNotNull(givenQueries) { "The route call has no queries: give routeCall(queries = ...)." },
                caller,
                caller.copyWith(tenantId = tenantId, scope = scope),
                target,
            )
        }
    override val commands: CommandClient
        get() = RouteCallCommands.of(
            checkNotNull(givenCommands) {
                "The route call has no commands: give routeCall(commands = answeringCommandClient { ... })."
            },
            caller,
            target,
            requests,
        )

    /** Takes what the handler reports and keeps none of it: no answer is written that would carry it. */
    override val freshness: FreshnessListener = FreshnessListener { }

    /**
     * Admits [target] for [caller] as a service route does (`QueryTargets.acting`): only a cross-scope caller or a
     * target reserved by [tenants] may act outside the caller's own scope.
     */
    private fun admitTarget() {
        val named = target ?: return
        if (!caller.crossScope && !tenants.reserves(caller, named)) {
            throw problem(FrameworkCodes.AUTH_FORBIDDEN, TenantPolicy.CANNOT_ACT_ELSEWHERE)
        }
    }

    /** The node's problem of [code], `wow.request.malformed` at 400 and any other at 403, saying [message]. */
    private fun problem(code: String, message: String): WowProblemException = WowProblemException(
        code = code,
        status = if (code == FrameworkCodes.REQUEST_MALFORMED) BAD_REQUEST_STATUS else FORBIDDEN_STATUS,
        retry = RetryAdvice.NONE,
        retryAfter = null,
        message = message,
    )

    private companion object {
        private const val BAD_REQUEST_STATUS = 400
        private const val FORBIDDEN_STATUS = 403
    }
}

/**
 * A command client a test answers, as a specification answers a saga's calls ([ProcessorSpec.answerCalls]): every
 * request it takes ([send], [wait], [stream], as [of] a caller or not) goes to [answer], and it keeps each in [calls].
 * As a real client does ([CommandClient]): [send] and [wait] throw an answer whose result is REJECTED as a
 * [CommandRejectedException], and one that FAILED as a [me.ahoo.wow.api.problem.WowProblemException], each naming the
 * call's [CommandCall.requestId]; [stream] emits every answer, whatever its status. [answer] may also throw one, as a
 * target that is down does.
 */
fun answeringCommandClient(answer: suspend (CommandCall) -> CommandResult): AnsweringCommandClient =
    AnsweringCommandClient(answer, null, CopyOnWriteArrayList())

/** The [CommandClient] of [answeringCommandClient]: [calls] holds every request it took, in order. */
class AnsweringCommandClient internal constructor(
    private val answer: suspend (CommandCall) -> CommandResult,
    private val caller: Caller?,
    private val taken: MutableList<CommandCall>,
) : CommandClient {
    /** Every call it took, in order, of this client and of every client [of] gave. */
    val calls: List<CommandCall> get() = taken.toList()

    /** This client sending as [caller]: what it takes goes to the same [answer] and the same [calls]. */
    override fun of(caller: Caller): AnsweringCommandClient = AnsweringCommandClient(answer, caller, taken)

    override suspend fun send(request: CommandRequest<*>): CommandResult = answered(request)

    override suspend fun wait(request: CommandRequest<*>): CommandResult = answered(request)

    /** Emits the answer, whatever its status, as a real client's stream emits every result. */
    override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow { emit(answer(take(request))) }

    private suspend fun answered(request: CommandRequest<*>): CommandResult {
        val call = take(request)
        val result = answer(call)
        return when (result.status) {
            CommandResult.Status.REJECTED -> throw CommandRejectedException(result, call.requestId)
            CommandResult.Status.FAILED -> throw CommandCalls.failure(
                "${result.ref} failed the command.",
                result = result,
                requestId = call.requestId,
            )
            else -> result
        }
    }

    /**
     * [request] as a call, kept in [calls]. Sent while a decide function decides, a request that gives no id takes the
     * one a node's client gives it ([requestIdOf]): its command's next call, the same at every attempt, a call that
     * changes at a later attempt failing the command as on a node. Sent through a route call's commands ([routeCall]),
     * it takes the call's next id for its target, the same for every call of one request id and caller (#8973).
     */
    private suspend fun take(request: CommandRequest<*>): CommandCall =
        CommandCall(caller, request, currentCoroutineContext().requestIdOf(request)).also { taken += it }
}

/**
 * A request an [AnsweringCommandClient] took: the [caller] it was sent as (null for a client no [CommandClient.of]
 * gave), and the [request]. Its results are the ones a target answers it with, on [ref]: the request's aggregate when
 * it names its type and id, else the ref the test gives.
 */
class CommandCall internal constructor(
    val caller: Caller?,
    val request: CommandRequest<*>,
    /**
     * The request id the call was sent under: the request's own, else, sent while a decide function decides, the one
     * a node's client derives from the command being decided and the call's index, else, sent through a route call's
     * commands, the one that call derives (#8973); null for none.
     */
    val requestId: String? = request.requestId,
) {
    /** The request's aggregate, when it names its type and id, in its target tenant or the caller's. */
    val ref: AggregateRef?
        get() {
            val type = request.type ?: return null
            val id = request.aggregateId ?: return null
            return type.ref(request.targetScope?.tenantId ?: caller?.tenantId ?: Caller.DEFAULT_TENANT, id)
        }

    /**
     * The result of the call when its target committed it at [version], on [ref], with the values its decision answered
     * ([results]), which the caller reads from [CommandResult.results].
     */
    fun committed(
        version: Int = 1,
        ref: AggregateRef = required(),
        results: Map<String, Any> = emptyMap(),
    ): CommandResult = committedResult(commandOf(ref), version, results = results)

    /**
     * The result of the call when its target refused it with [code] and [message], on [ref], naming the fields the
     * command broke ([violations]) and the rejection's structured [extensions]: the caller reads them from the
     * [CommandRejectedException] it gets ([CommandRejectedException.violations], [CommandRejectedException.error]).
     */
    fun rejected(
        code: String,
        message: String = code,
        ref: AggregateRef = required(),
        violations: List<Violation> = emptyList(),
        extensions: Map<String, Any?> = emptyMap(),
    ): CommandResult = rejectedResult(commandOf(ref), code, message, violations, extensions)

    /** The result of the call when its target failed it for a technical reason [code], on [ref]. */
    fun failed(code: String, message: String = code, ref: AggregateRef = required()): CommandResult =
        failedResult(commandOf(ref), code, message)

    private fun required(): AggregateRef = checkNotNull(ref) {
        "The request names no aggregate (type and id): give the result its ref."
    }

    private fun commandOf(ref: AggregateRef): Command<*> {
        val id = requestId ?: "request-of-${ref.id}"
        return Command(id, id, ref, request.command)
    }

    /** Names the request's command as a failing check does ([StructuralDiff.text]): never a write-only value. */
    override fun toString(): String =
        "CommandCall(caller=$caller, ref=$ref, requestId=$requestId, command=${StructuralDiff.text(request.command)})"
}
