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

package me.ahoo.wow.client

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.hopPastCommit
import me.ahoo.wow.api.client.sendable
import me.ahoo.wow.api.client.targetTenantOf
import me.ahoo.wow.api.client.typeOf
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.checkUse
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.api.wire.WowStreamEvents
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.call.RouteCallRequest
import me.ahoo.wow.spi.call.requestIdOf
import me.ahoo.wow.spi.id.GlobalIdGenerator
import tools.jackson.core.JacksonException
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The [CommandClient] of the peers' HTTP command routes: each command goes, as JSON, to
 * the route its contract gives it (`POST /{context}/{aggregate}/{id}/{command}`, or without the id for a request
 * that names none: a creation, an unaddressed command, or any command of an aggregate whose id is its owner's, which
 * goes to the caller's own; and for a command whose body names its aggregate, whose body names the request's, as
 * [CommandBodies] writes it), named by [names] from its class and the request's type (the
 * one whose contract lists the class when the request leaves it out), on the port [transport]'s mode calls, as
 * [caller]:
 *
 * - in service mode, on the internal port with `Wow-Call`: the caller's own tenant, scope, operator and application as
 *   the root context, a new command id its own root, and beside them its reach across scopes and the
 *   [CommandRequest.targetScope] it names ([rootOf]): the peer decides it as that caller's request by its own rules,
 *   where it lands, the aggregate's owner, space, access policy and authorizer, and its public port's refusals (#7509,
 *   #7692); a caller that is this client's own service identity sends the service's own call instead, which the peer
 *   trusts as a saga's; the peer answers once the command is committed, so [send], [wait] and [stream] answer that
 *   one result, and a wait plan past the commit ([hopPastCommit]) is refused before the command is sent,
 *   `wow.wait.invalid`: [wait] throws the rejection, [stream] emits it;
 * - in user mode, on the public routes with the forwarded credential: the wait plan as `Wow-Wait` ([send] waits for
 *   ACCEPTED), the target scope as `Wow-Scope`, and [stream] reads the results as server-sent events, one per hop; a
 *   command a decide function sends with no request id of its own is refused before it is sent, since the id derived
 *   for it is one the public port refuses (#9009).
 *
 * In either mode the plan's timeout goes as `Wow-Wait-Timeout`, and the request waits for its answer that long and
 * [RESPONSE_GRACE] more, whatever the transport's timeout (`wow.peer.timeout`), which bounds what has no wait: the
 * peer answers 504 at the wait's end, so a peer that has not answered by then never will, and a request sent on a
 * connection to a node that is gone without closing it ends then instead of at the transport's timeout (#6517).
 *
 * Every command carries its request id (`Wow-Request-Id`, the request's or a new one, kept by every retry; over HTTP
 * it must be printable ASCII with no space at either end, else it is refused before anything is sent,
 * `wow.command.malformed`, #11023) and its expected version (`If-Match`). A problem the peer answers is a
 * [CommandRejectedException] when the command was rejected, a [me.ahoo.wow.api.problem.WowProblemException] otherwise,
 * with the retry of its code; one a retry with the same request id may get past is retried first, as the transport's
 * [RetryPolicy] says (never a 504). A connection that cannot be made is `wow.peer.unavailable` once the retries are
 * spent, one lost before the answer `wow.command.unknown`; so is an answer too large to read, and a user-mode [stream]
 * whose connection is lost after its head, that passes its bound, whose event holds no result, or that ends, however
 * cleanly, without a result or without the `end` event its peer writes after the last one once the stream is whole
 * (#6808): the client reads results until `end` and emits results alone, never inferring the end from the plan. A
 * context the endpoints give no URL is an [IllegalStateException].
 *
 * A peer described by its Manifest alone ([WowClientOptions.manifestPeers]) takes [NamedCommand]s, named by their
 * type and checked against its Manifest before any request; a command object to it is a configuration error.
 */
internal class HttpCommandClient(
    private val transport: HttpTransport,
    private val names: CommandIndex,
    private val ids: GlobalIdGenerator,
    private val caller: Caller = Caller.ANONYMOUS,
    /** The peers described by their Manifest alone, which take [NamedCommand]s only. */
    private val described: ManifestPeers? = null,
) : CommandClient {
    /** The peer contexts described by their Manifest alone ([WowClientOptions.manifestPeers]). */
    internal val manifestPeers: Set<String> get() = described?.contexts.orEmpty()

    override fun of(caller: Caller): CommandClient = HttpCommandClient(transport, names, ids, caller, described)

    override suspend fun send(request: CommandRequest<*>): CommandResult {
        val peer = peerRequestOf(sendable(request), WaitPlan.ACCEPTED.within(request.timeout ?: ACCEPT_TIMEOUT))
        return settled(peer, exchange(peer))
    }

    override suspend fun wait(request: CommandRequest<*>): CommandResult {
        val peer = peerRequestOf(request, request.plan)
        return settled(peer, exchange(peer))
    }

    override fun stream(request: CommandRequest<*>): Flow<CommandResult> = flow {
        val peer = peerRequestOf(request, request.plan)
        peer.refused?.let {
            emit(it)
            return@flow
        }
        if (transport.mode is ClientMode.Service) {
            emit(resultOf(peer, exchange(peer)))
            return@flow
        }
        when (val answer = transport.streamOrWhole(peer.http, Exchange.COMMAND)) {
            is Answer.Ok -> {
                val results = when (val body = answer.value) {
                    is StreamBody.Whole -> flow { emit(decode(peer, body.body)) }
                    is StreamBody.Lines -> streamResults(peer, body.lines)
                }
                emitAll(answer.open?.let { results.unlessOpen(it, peer) } ?: results)
            }
            is Answer.Problem -> emit(answer.problem.result ?: throw peer.failure(answer.problem))
        }
    }

    /**
     * The results of a command the client sent again itself, after an attempt that [open] left unknown, which its caller
     * cannot know (#10749): once one tells what came of it, all of them; else the first that says that its own attempt
     * committed nothing fails as that attempt, still unknown, as [wait] does. A stream without any is unknown itself
     * ([streamResults]).
     */
    private fun Flow<CommandResult>.unlessOpen(open: PeerProblem, peer: Sent): Flow<CommandResult> = flow {
        var told = false
        collect { result ->
            told = told || PeerProblem.tellsOutcome(result)
            if (!told && !PeerProblem.mayHaveCommitted(result)) throw peer.failure(open)
            emit(result)
        }
    }

    /** The answer to [peer], or its refusal ([Sent.refused]), as its target would answer it, with nothing sent. */
    private suspend fun exchange(peer: Sent): Answer<ByteArray> = peer.refused?.let { refused ->
        val error = refused.error!!
        Answer.Problem(PeerProblem(HttpTransport.BAD_REQUEST, error.code, error.message, refused, RetryAdvice.NONE, null))
    } ?: transport.exchange(peer.http, Exchange.COMMAND)

    /**
     * Reads named stage result events from an SSE [lines] stream for [peer] — both stages this client knows and newer
     * stages whose JSON `hop.stage` matches `event.event` — skipping unnamed (`message`) and non-result events, and
     * requiring a result and then an `end` event with reason `complete` (#8187).
     */
    private fun streamResults(peer: Sent, lines: Flow<String>): Flow<CommandResult> = flow {
        // The stream's `end` event, after its last result, and its reason: `complete` says it is whole.
        var ended = false
        var reason: String? = null
        var told = false
        lines.serverSentEvents(transport.maxResponseBytes)
            .takeWhile { event ->
                (event.event != WowStreamEvents.END).also { going -> if (!going) reason = reasonOf(event.data) }
                    .also { going -> ended = !going }
            }
            // A result is a known stage's event or a named event whose JSON hop.stage matches its event name;
            // unnamed (`message`) or non-result events are skipped cleanly.
            .filter(::isResultEvent)
            .map { event -> decode(peer, event.data.toByteArray()) }
            // Upstream of the collector: past an oversized line or event, or a lost connection, the outcome is unknown.
            .catch { lost ->
                throw when (lost) {
                    is ResponseTooLargeException -> peer.failure(PeerProblem.tooLarge(Exchange.COMMAND, lost))
                    is IOException -> peer.failure(unknown(peer, lost))
                    else -> lost
                }
            }
            .collect { result ->
                told = true
                emit(result)
            }
        when {
            !ended -> throw peer.failure(unknown(peer, IOException("The stream ended without its end event.")))
            reason != WowStreamEvents.COMPLETE ->
                throw peer.failure(endedUntold(peer, "for a reason this client does not know (${reason ?: "none"})"))
            !told -> throw peer.failure(endedUntold(peer, "without a result"))
        }
    }

    /**
     * The problem of a command whose stream of results failed after its head ([lost]), or ended without its `end`
     * event: it was taken, and whether it committed is unknown, as a command whose answer was lost is
     * (`wow.command.unknown`, a retry with its request id is safe). A caller sees one kind of failure, whatever met it.
     */
    private fun unknown(peer: Sent, lost: IOException): PeerProblem = PeerProblem.of(
        FrameworkCodes.COMMAND_UNKNOWN,
        "The stream of results of the command sent to ${peer.http.context} was lost (${lost.javaClass.name}): " +
            "whether it committed is unknown.",
        lost,
    )

    /**
     * The problem of a command whose stream ended, [how] says so, without telling what came of it: for a reason other
     * than `complete`, one a newer server added, or `complete` without a result. Whether it committed is unknown, as
     * for a stream lost after its head (`wow.command.unknown`, a retry with its request id is safe).
     */
    private fun endedUntold(peer: Sent, how: String): PeerProblem = PeerProblem.of(
        FrameworkCodes.COMMAND_UNKNOWN,
        "The stream of results of the command sent to ${peer.http.context} ended $how: " +
            "whether it committed is unknown.",
        IOException("The stream ended $how."),
    )

    /** The result [answer] holds, of whatever status, or the exception of a problem that holds none. */
    private fun resultOf(peer: Sent, answer: Answer<ByteArray>): CommandResult = when (answer) {
        is Answer.Ok -> decode(peer, answer.value)
        is Answer.Problem -> answer.problem.result ?: throw peer.failure(answer.problem)
    }

    /**
     * The result [answer] holds when it succeeded; else the exception that says why it did not. A status this client
     * does not know, a newer peer's, is known neither to have succeeded nor to have failed: whether the command
     * committed is unknown (`wow.command.unknown`), and it may be sent again with its request id alone (#10379).
     */
    private fun settled(peer: Sent, answer: Answer<ByteArray>): CommandResult = when (answer) {
        is Answer.Ok -> decode(peer, answer.value).also { result ->
            when (result.status) {
                CommandResult.Status.REJECTED -> throw CommandRejectedException(result, peer.requestId)
                CommandResult.Status.UNKNOWN -> throw peer.failure(
                    PeerProblem.of(
                        FrameworkCodes.COMMAND_UNKNOWN,
                        "The result has a status this client does not know, so whether the command committed is " +
                            "unknown: the peer is newer than this client, so upgrade it.",
                        IOException("The result has a status this client does not know."),
                        result,
                    ),
                )
                else -> Unit
            }
        }
        is Answer.Problem -> throw peer.failure(answer.problem)
    }

    /** The HTTP request of a command, with what a problem names it by. */
    private class Sent(
        private val request: PeerRequest?,
        val what: String,
        /** The request id it goes with, given, derived or drawn: its headers', never a result's. */
        val requestId: String,
        /** The refusal of the command's request id, its path id, or its wait plan; null when it is sent. */
        val refused: CommandResult? = null,
    ) {
        /** The HTTP request to send; only read when [refused] is null. */
        val http: PeerRequest get() = checkNotNull(request)

        /** The exception [problem] of this command is thrown as, whatever met it: it names the [requestId] (#10682). */
        fun failure(problem: PeerProblem): RuntimeException = problem.exception(what, requestId)
    }

    private suspend fun peerRequestOf(request: CommandRequest<*>, plan: WaitPlan?): Sent {
        val context = currentCoroutineContext()
        requireDecidingIdSendable(request, context)
        val command = request.command
        val type = aggregateTypeOf(request)
        val targetTenant = targetTenantOf(request, caller.tenantId)
        val id = request.aggregateId
        val what = "The command ${nameOf(command)} to $type${id?.let { "/$it" }.orEmpty()}"
        uncarriedRequestIdOf(request, type, targetTenant ?: caller.tenantId, what)?.let { return it }
        val targeted = targetTenant != null || request.targetScope?.scope != null
        // The target as the client names it on either port: its tenant, unless the caller's own with no scope.
        val target = if (targeted) TargetScope(targetTenant, request.targetScope?.scope) else null
        val root = (transport.mode as? ClientMode.Service)?.let { rootOf(target, it.service) }
        val declared = declaredOf(request, type, root)
        // A command whose body names its aggregate goes to its route without an id, the body naming the request's.
        val byId = id != null && declared.idProperty == null
        val route = routeOf(declared.name, byId, declared.routes(byId))
        // The request's id, else one derived from the command being decided when sent from a decide function, or from
        // the call of a service route sending it (#8973), which a caller's request marks as the framework's (#7692),
        // else a new one. User mode has no root to mark it, and the peer's public port refuses an unmarked derived id:
        // a route call's is not taken there, so its command takes a new id and a retry of the call is decided again; a
        // decide function's is refused above (#9009).
        val given = givenRequestIdOf(request, context)
        val requestId = given ?: ids.next()
        val headers = headersOf(request, plan, target, requestId)
        val body = if (command is NamedCommand) command.body else command
        val http = PeerRequest(
            context = type.context,
            path = CommandRoutes.pathOf(route, id?.takeIf { byId }?.let(HttpTransport::encode)),
            method = route.method,
            caller = caller,
            call = root?.markingDerivedId(request.requestId == null && given != null),
            headers = headers,
            body = CommandBodies.of(declared.name, body, declared.idProperty, id),
            // A command with a wait is answered within it: the peer answers 504 at its end, so the request waits no
            // longer, whatever the transport's timeout. wow.peer.timeout bounds what has no wait.
            timeout = plan?.timeout?.let { it + RESPONSE_GRACE },
        )
        val refused = refusalOf(type, id?.takeIf { byId }, plan)
            ?.let { refusedOf(request, type, targetTenant ?: caller.tenantId, requestId, it) }
        return Sent(http, what, requestId, refused)
    }

    /** The caller's or derived request id of [request] in [context], or null to draw a new one. */
    private fun givenRequestIdOf(request: CommandRequest<*>, context: CoroutineContext): String? =
        if (transport.mode is ClientMode.User) {
            context.minusKey(RouteCallRequest).requestIdOf(request)
        } else {
            context.requestIdOf(request)
        }

    /**
     * The refusal of [request]'s explicit request id when `Wow-Request-Id` cannot carry it as given (#11023); null
     * when none was given or it is carried unchanged. Checked before [declaredOf] so not even a peer's Manifest is
     * read.
     */
    private fun uncarriedRequestIdOf(
        request: CommandRequest<*>,
        type: AggregateType,
        tenant: String,
        what: String,
    ): Sent? {
        val requestId = request.requestId ?: return null
        val refusal = RequestIds.uncarried(requestId) ?: return null
        val refused = refusedOf(request, type, tenant, requestId, ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, refusal))
        return Sent(null, what, requestId, refused)
    }

    /** The answer to [request], whose request id is [requestId], refused for [refusal] with nothing sent. */
    private fun refusedOf(
        request: CommandRequest<*>,
        type: AggregateType,
        tenant: String,
        requestId: String,
        refusal: ErrorInfo,
    ): CommandResult = HttpTransport.refusedCommand(
        ids.next(),
        requestId,
        request.aggregateId?.let { type.ref(tenant, it) } ?: type.unassigned(tenant),
        nameOf(request.command),
        refusal.message,
        System.currentTimeMillis(),
        refusal.code,
    )

    /**
     * Why a command of [type] waiting with [plan], whose path names its aggregate [pathId], is refused before it is
     * sent; null when it is sent: for an id no path carries, first, as its target decides them; else, in service mode,
     * for a plan past the commit, where the internal port answers whatever the plan.
     */
    private fun refusalOf(type: AggregateType, pathId: String?, plan: WaitPlan?): ErrorInfo? {
        pathId?.let(HttpTransport::unsendable)?.let { return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, it) }
        if (transport.mode !is ClientMode.Service) return null
        val hop = hopPastCommit(type, plan) ?: return null
        return ErrorInfo(
            FrameworkCodes.WAIT_INVALID,
            "A command of $type goes to the internal port of the service that serves it, which answers at its " +
                "COMMITTED; hop $hop is not followed. Wait for COMMITTED, then read state(id, minVersion) with the " +
                "version of its result.",
        )
    }

    /**
     * The headers of [request] waiting with [plan]: its [requestId] and expected version; in user mode its wait and the
     * scope it targets.
     */
    private fun headersOf(
        request: CommandRequest<*>,
        plan: WaitPlan?,
        target: TargetScope?,
        requestId: String,
    ): Map<String, String> = buildMap {
        put(WowHeaders.REQUEST_ID, requestId)
        request.expectedVersion?.let { put(WowHeaders.IF_MATCH, "\"$it\"") }
        // The wait the request is bounded by, stated so the peer answers within it, on either port.
        plan?.timeout?.let { put(WowHeaders.WAIT_TIMEOUT, WaitHeader.formatTimeout(it)) }
        if (transport.mode is ClientMode.User) {
            // The default plan sends no wait: the service picks it, the snapshot or the commit where there is none.
            plan?.takeUnless { it.isDefault }?.let { put(WowHeaders.WAIT, WaitHeader.format(it)) }
            caller.scopeHeaderOf(target)?.let { put(WowHeaders.SCOPE, it) }
        }
    }

    /**
     * The aggregate type [request] goes to: its own; a [NamedCommand]'s, which its full type name gives; else the one
     * whose contract lists its command's class.
     */
    private fun aggregateTypeOf(request: CommandRequest<*>): AggregateType {
        val command = request.command
        if (request.type == null && command is NamedCommand) {
            return aggregateTypeOf(command.aggregateType)
        }
        return typeOf(request) { names.aggregatesOfClass(it.name).map(::aggregateTypeOf) }
    }

    /** The aggregate type `context.aggregate` names. */
    private fun aggregateTypeOf(name: String) = AggregateType(name.substringBefore('.'), name.substringAfter('.'))

    /** The Manifest of [context], a peer described by its Manifest alone, read as this client's caller. */
    internal suspend fun manifestOf(context: String): Manifest {
        val peers = described ?: throw Misuse.Argument(
            "$context is not described by its Manifest: list it in wow.peers with contract: manifest.",
        )
        val call = (transport.mode as? ClientMode.Service)?.let { rootOf(target = null, it.service) }
        return peers.manifestOf(context, caller, call)
    }

    /**
     * The command [name], the property its body names its aggregate in ([idProperty], null for none), and its route
     * [routes] gives, to an aggregate by its id or without one, as its contract lists them.
     */
    private class Declared(val name: String, val idProperty: String?, val routes: (byId: Boolean) -> RouteManifest?)

    /**
     * The command of [request] to [type] as its contract declares it: a [NamedCommand], once the Manifest of its peer
     * declares it; a command object, as the contract on the class path names it. A peer described by its Manifest takes
     * named commands alone, and a named command goes only to such a peer.
     */
    private suspend fun declaredOf(request: CommandRequest<*>, type: AggregateType, call: CallWire?): Declared {
        val command = request.command
        val manifestPeer = described?.describes(type.context) == true
        if (command is NamedCommand) {
            requireUse(manifestPeer) {
                "${type.context} is not described by its Manifest: a named command goes only to a context of " +
                    "wow.peers with contract: manifest."
            }
            val declared = described.commandOf(command, type, caller, call, request.requestId)
            val name = "$type.${declared.name}"
            requireSendable(name, declared.internal, call)
            return Declared(name, declared.idProperty) { CommandRoutes.routeOf(declared.routes, it) }
        }
        checkUse(!manifestPeer) {
            "${type.context} is described by its Manifest alone (contract: manifest): send it a NamedCommand, not " +
                "the command object ${command.javaClass.name}."
        }
        val name = names.commandTypeOf(type.toString(), command.javaClass)
            // A system command by the system name a contract lists it under: its lifecycle, its rebuild, a job's.
            ?: SystemCommandGroups.LISTED_BY_A_CONTRACT.nameOf(command.javaClass)
                ?.let { names.systemCommandTypeOf(type.toString(), it) }
            ?: throw Misuse.Argument(
                "No contract names the command ${command.javaClass.name} of $type: depend on the api module of " +
                    "${type.context}, whose jar carries its contract, or send a NamedCommand of the full type " +
                    "name to a peer described by its Manifest.",
            )
        requireSendable(name, names.isInternal(name), call)
        return Declared(name, names.idPropertyOf(name)) { names.routeOf(name, it) }
    }

    /**
     * Refuses an [internal] command [name] before it is sent, in user mode and for a caller's request in service mode
     * (a [call] that names its request): the peer takes it on its internal port alone, as a service's own call, and
     * answers a caller's request for it as its public routes do, which do not serve it (#7692).
     */
    private fun requireSendable(name: String, internal: Boolean, call: CallWire?) {
        requireUse(!internal || transport.mode !is ClientMode.User) {
            "$name is an internal command, which its service takes on its internal port alone: a user-mode client " +
                "does not send it; a service sends it in service mode, as itself."
        }
        requireUse(call?.request == null || !internal) {
            "$name is an internal command, which its service takes from another service's own call alone, never as " +
                "a caller's request: send it as this service, commands.of(Caller.ofService(<its wow.service>))."
        }
    }

    /**
     * Refuses, in user mode, a [request] a decide function sends with no request id of its own, before anything is
     * sent and before it takes an index of the decision's calls (#9009). Its id would be the one derived from the
     * command being decided ([DecidingCommand.nextRequestId]), in the framework's namespace, which user mode has no
     * root to mark as the framework's and the peer's public port refuses unmarked (400 `wow.command.malformed`). A new
     * id instead would not hold across the decision's attempts: a decision decided again, after a version conflict or
     * for a caller's retry, would send the peer the same command again, and the peer would run it twice.
     */
    private fun requireDecidingIdSendable(request: CommandRequest<*>, context: CoroutineContext) {
        if (transport.mode !is ClientMode.User || request.requestId != null) return
        val deciding = DecidingCommand.decidingIn(context) ?: return
        throw Misuse.Argument(
            "${deciding.ref}, deciding request ${deciding.requestId}, sends the command ${nameOf(request.command)} " +
                "with no request id: a user-mode client cannot send the request id derived from the command being " +
                "decided, which the peer's public port refuses. Either give it a business request id, the same in " +
                "every attempt of the decision, or call the peer as this service, mode: service in wow.peers.",
        )
    }

    /** [route], the route of the command [name], or why its contract lists none. */
    private fun routeOf(name: String, byId: Boolean, route: RouteManifest?): RouteManifest =
        route ?: throw Misuse.Argument(
            if (byId) {
                "The contract of $name lists no route to an aggregate by its id: send it without an id."
            } else {
                "The contract of $name lists no route without an aggregate id: send it to an aggregate by its id."
            },
        )

    /**
     * The root context a command of this client, in service mode as [service], asserts
     * ([rootOf][me.ahoo.wow.client.rootOf]): the caller's request, or the service's own call for its own identity, in
     * [target] when it names one, a command id its own root.
     */
    private fun rootOf(target: TargetScope?, service: String?): CallWire = caller.rootOf(ids.next(), target, service)

    private companion object {
        /** The default SSE event name assigned to unnamed events (`data:` without `event:`). */
        const val UNNAMED_EVENT = "message"

        /**
         * The wire names of the stages this client knows. A named non-`end` event outside this set is still read as a
         * result when its JSON carries `hop.stage == event.event` (a stage a newer server added); unnamed
         * (`message`) and non-result events are skipped (#8187).
         */
        val RESULTS: Set<String> = Stage.entries
            .filter { it != Stage.UNKNOWN }
            .mapTo(HashSet()) { WireNames.of(it) }

        /** Whether [event] is a command result: a known stage, or a named newer stage whose JSON `hop.stage` matches. */
        fun isResultEvent(event: ServerSentEvent): Boolean = when {
            event.event in RESULTS -> true
            event.event.isEmpty() || event.event == UNNAMED_EVENT -> false
            else -> stageOf(event.data) == event.event
        }

        /** The `hop.stage` wire name in [data], or null when [data] is not a JSON object naming one. */
        fun stageOf(data: String): String? = try {
            ClientJson.mapper.readTree(data)
                ?.takeIf { it.isObject }
                ?.get("hop")
                ?.takeIf { it.isObject }
                ?.get("stage")
                ?.takeIf { it.isString }
                ?.asString()
        } catch (_: JacksonException) {
            null
        }

        /** The `reason` of an `end` event's [data], null when it names none or does not read. */
        fun reasonOf(data: String): String? = try {
            ClientJson.mapper.readTree(data)?.get(WowStreamEvents.REASON)?.takeIf { it.isString }?.asString()
        } catch (_: JacksonException) {
            null
        }

        /** What a problem or a refusal names [command] by: a [NamedCommand]'s name, else its class's simple name. */
        fun nameOf(command: Any): String = if (command is NamedCommand) command.name else command.javaClass.simpleName

        /** How long [send] waits for the peer to accept a command whose request names no timeout. */
        val ACCEPT_TIMEOUT = 10.seconds

        /** What a response may take beyond its wait's timeout, which the peer answers at (504). */
        val RESPONSE_GRACE = 5.seconds

        /**
         * The result [body] holds, the answer to [peer]. An answer that holds none, or holds one of a format this
         * client does not read, is the wire's or the peer's fault, as an answer that never came is:
         * `wow.command.unknown`, whether the command committed unknown, which the same request id may be sent again
         * for.
         */
        fun decode(peer: Sent, body: ByteArray): CommandResult = try {
            CommandResults.read(body)
        } catch (invalid: JacksonException) {
            throw peer.failure(
                PeerProblem.of(
                    FrameworkCodes.COMMAND_UNKNOWN,
                    "The answer holds no result (${invalid.javaClass.name}): whether the command committed is unknown.",
                    invalid,
                ),
            )
        } catch (unreadable: IllegalArgumentException) {
            throw peer.failure(
                PeerProblem.of(
                    FrameworkCodes.COMMAND_UNKNOWN,
                    "The answer holds no result this client reads (${unreadable.message}): whether the command " +
                        "committed is unknown.",
                    unreadable,
                ),
            )
        }
    }
}
