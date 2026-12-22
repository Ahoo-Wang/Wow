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

package me.ahoo.wow.http.command

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.AcceptPolicy
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.handingOver
import me.ahoo.wow.http.jsonBytesResponse
import me.ahoo.wow.http.ops.refuseConfinedJobCommand
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.receiveBefore
import me.ahoo.wow.http.withKeepAlive
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.RoutingHintSlot
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The command a route sends: [command] of [aggregate] in [context], to the aggregate of the path variable
 * [idVariable] when non-null, or to the aggregate [id] when the route names it (a built-in aggregate's instance, such
 * as the snapshot rebuild's).
 */
internal data class CommandTarget(
    val context: String,
    val aggregate: String,
    val command: String,
    val idVariable: String? = null,
    val id: String? = null,
    /** Whether the command always creates its aggregate ([me.ahoo.wow.api.aggregate.Creation.REQUIRED]). */
    val creates: Boolean = false,
    /** Whether the command is internal (`@InternalCommand`), which the internal port alone serves. */
    val internal: Boolean = false,
    /**
     * Whether a route of the Manifest carries it; false on the internal port's catch-all routes, which take a service's
     * own call by a name no route of the Manifest carries, the path's command name.
     */
    val routed: Boolean = true,
) {
    /**
     * Whether the command is an operational one ([SystemCommandGroups.OPERATIONAL]), a job's or the snapshot rebuild
     * on this port, which the public port refuses on a node without an authorizer.
     */
    val operational: Boolean get() = command in SystemCommandGroups.OPERATIONAL

    companion object {
        /** Builds a [CommandTarget] for a Manifest command of [aggregate] in [context]. */
        fun forManifest(
            context: String,
            aggregate: String,
            command: CommandManifest,
            idVariable: String?,
        ): CommandTarget = if (command.system) {
            system(context, aggregate, command.name, idVariable)
        } else {
            CommandTarget(
                context = context,
                aggregate = aggregate,
                command = command.name,
                idVariable = idVariable,
                creates = command.creation == Creation.REQUIRED,
                internal = command.internal,
            )
        }

        /**
         * The command the route of the system command [name] sends, of [aggregate] (null for a context's command) in
         * [context]: a lifecycle command to the aggregate of the path's id; the snapshot rebuild to the instance of the
         * built-in rebuild aggregate named by [aggregate], whose snapshots it rebuilds; a job command to the instance
         * of the built-in job aggregate the path's id names.
         */
        fun system(
            context: String,
            aggregate: String?,
            name: String,
            idVariable: String? = CommandHandler.ID,
        ): CommandTarget = when {
            name == SnapshotRebuilds.REBUILD_SNAPSHOT -> CommandTarget(
                context = context,
                aggregate = SnapshotRebuilds.AGGREGATE,
                command = name,
                idVariable = null,
                id = checkNotNull(aggregate),
            )

            name in ScheduleJobs.COMMANDS -> CommandTarget(
                context = context,
                aggregate = ScheduleJobs.AGGREGATE,
                command = name,
                idVariable = idVariable,
            )

            else -> CommandTarget(
                context = context,
                aggregate = checkNotNull(aggregate) { "The system command $name has no aggregate." },
                command = name,
                idVariable = idVariable,
            )
        }
    }
}

/**
 * Sends the command of a route through [gateway]:
 *
 * - the caller from [authenticator]; the wait (a plan that names no timeout waits the gateway's
 *   [default][CommandGateway.defaultWaitTimeout]), the target scope, the expected version and the request id from the Wow
 *   headers; the request facts [WowHttpOptions.requestFacts] lists as the command's headers; an empty body is `{}`;
 * - the W3C trace context headers (`traceparent`, `tracestate`, `baggage`) as the request's trace,
 *   which the command's admission continues;
 * - an operational command ([CommandTarget.operational]), a job's or the snapshot rebuild: on the public port, refused (403
 *   `wow.auth.forbidden`) unless one of the node's authorizers decides them ([CommandGateway.decidesOperational]),
 *   never allowed by default, and authorized by the node's authorizers otherwise, as any command; with `If-Match`
 *   refused on either port (400 `wow.request.malformed`), since the version it names is a built-in instance's; and a
 *   command to a job that runs for every tenant refused to a caller confined to one ([refuseConfinedJobCommand]);
 * - `Wow-Call`, the root command of a service's synchronous call: refused (403) on the public port;
 *   on the internal port (`internal`) required, from a service identity only, for a command [permits] lets it call
 *   (403 [CallPermits.COMMAND_FORBIDDEN] otherwise), and answered once its command is committed, never
 *   as an event stream. A call made for a caller's request, any but the service's own
 *   ([me.ahoo.wow.runtime.admission.CallContext.isOwn]), meets the public port's refusals with the same answers
 *   (#7692): an operational command as above, and an internal command ([CommandTarget.internal]), which the public
 *   port does not serve, the 404 problem of a path it has no route for, as is a path no route of the Manifest names
 *   ([CommandTarget.routed]);
 * - without `Accept: text/event-stream`, the result the wait ends with: 200, or 202 for a plan that ends at ACCEPTED,
 *   with the [CommandResult]; a problem with the result when it did not succeed;
 * - with it, the head waits for the command to be accepted ([StreamedWait]): a refusal before that (an admission
 *   refusal, a full node, an invalid plan, a command topic that did not take it: a result at ACCEPTED that did not
 *   succeed) is a problem with its status and `Retry-After`; once it is accepted, 200, whatever hop the plan names
 *   first, then one event per result, its id the result's index, its name the hop's stage, its data the result, as
 *   each hop is reached, until the wait ends. A rejection, a timeout or a failure after the head is the stream's last
 *   event, and so is a chain that ended before its plan did, its result marked `chainEnded` with the hops not reached
 *   as `pending`, which is also the result answered without the event stream. After that last result, one more event,
 *   `end` with `{"reason":"complete","resumable":false}`, says the stream is whole, in a streamed list's `end`'s
 *   shape: a reader that does
 *   not get it before the stream ends, however cleanly, has an unknown outcome, and never infers the end from the plan
 *   (#6808). It follows only results that ended as the wait did: a stream whose results fail or are cancelled (the
 *   node stopping, its routes' scope cancelled) has no `end`. A comment (`: keep-alive`) is written at once, which
 *   sends the head, then every [KEEP_ALIVE], so a gateway's idle timeout does not close the stream (#6817); a reader
 *   of server-sent events skips comments.
 *
 * The SSE results are collected in [scope], apart from the request, and handed over as the response is written; a
 * client that goes away, or a response that is never written, cancels the collection. The collection keeps the
 * request's Reactor context, which the request's filters wrote (CoSec's security context among them), so the
 * command is admitted with the same context as one answered without the event stream.
 */
internal class CommandHandler(
    private val gateway: CommandGateway,
    private val authenticator: Authenticator,
    private val headers: RequestHeaders,
    private val statuses: ErrorStatuses,
    private val options: WowHttpOptions,
    private val scope: CoroutineScope,
    /** Whether this is the internal port's handler, of the services' synchronous calls alone. */
    private val internal: Boolean = false,
    /** The commands each service may call on the internal port; every one without. */
    private val permits: CallPermits? = null,
) {
    /** Admits the internal caller and `Wow-Call` header without executing a command, for excluded catch-all paths. */
    suspend fun authenticateCall(request: ServerRequest) {
        val caller = authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        headers.call(request, caller, internal)
    }

    suspend fun handle(request: ServerRequest, target: CommandTarget): ServerResponse {
        // Content negotiation is deferred to Negotiation.negotiateEventStream after route/permit checks.
        val caller = authenticator.authenticate(request, AcceptPolicy.DEFERRED)
        val call = headers.call(request, caller, internal)
        // Every request but the service's own call meets the public port's refusals, with the same answers (#7692): a
        // path that port has no route for first, before anything of the request is read, as there.
        val asThePublicPort = call?.isOwn != true
        if (asThePublicPort) {
            refuseUnrouted(request, target)
        }
        refuseQueryParameters(request)
        if (asThePublicPort) {
            refuseOperational(target)
            val job = target.id ?: target.idVariable?.let(request::pathVariable)
            statuses.refuseConfinedJobCommand(gateway, target, job, call?.callerOf(caller) ?: caller)
        }
        if (internal) {
            permits?.refusal(caller, target.context, target.aggregate, target.command)?.let { refusal ->
                throw ProblemException(
                    Problem(
                        HttpStatus.FORBIDDEN.value(),
                        "The service may not call this command.",
                        refusal,
                        CallPermits.COMMAND_FORBIDDEN
                    ),
                )
            }
        }
        val eventStream = Negotiation.negotiateEventStream(request, allowEventStream = call == null)
        // A POST takes its type with no body too, which a cross-site page cannot send without a preflight (#7331).
        Negotiation.checkJsonBody(request, typeRequired = request.method() == HttpMethod.POST)
        refuseIfMatch(request, target)
        val expectedVersion = headers.expectedVersion(request, target.context, target.creates)
        val command = ServerCommandRequest(
            context = target.context,
            aggregate = target.aggregate,
            command = target.command,
            body = CommandBody.Bytes(request.awaitBytesOrNull()?.takeIf { it.isNotEmpty() } ?: EMPTY_BODY),
            caller = caller,
            aggregateId = target.id ?: target.idVariable?.let(request::pathVariable),
            targetScope = headers.target(request),
            requestId = headers.requestId(request, options.requestIdHeaders),
            expectedVersion = expectedVersion,
            headers = headers.facts(request, options.requestFacts),
            wait = headers.wait(request, gateway.defaultWaitTimeout(target.context)),
            trace = traceOf(request),
            call = call,
            // A request id the calling service's client derived, which its root marks (#7692).
            frameworkRequestId = call?.request?.frameworkRequestId == true,
        )
        val ifMatch = request.headers().firstHeader(WowHeaders.IF_MATCH) != null
        return if (eventStream) stream(command, ifMatch) else execute(command, ifMatch)
    }

    /**
     * The 404 of a path the public port has no route for, which a caller's request made through a call meets as there
     * (#7692): an internal command's route, which that port does not serve, and a path no route of the Manifest
     * carries, a catch-all route's ([CommandTarget.routed]), where a command named by its name or a former name, an
     * internal one among them, is none of that port's routes. Deciding on the path needs no list of the internal
     * commands.
     */
    private fun refuseUnrouted(request: ServerRequest, target: CommandTarget) {
        if (target.internal || !target.routed) {
            throw ProblemException(
                Problem.ofStatus(HttpStatus.NOT_FOUND, "No route ${request.method()} ${request.path()}."),
            )
        }
    }

    /**
     * The public port's 403 of an operational command none of the node's authorizers decides, which a caller's request
     * made through a call meets as there (#7692).
     */
    private fun refuseOperational(target: CommandTarget) {
        if (target.operational && !gateway.decidesOperational) {
            throw ProblemException(
                statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, refusedWithoutAuthorizer(target, internal)),
            )
        }
    }

    /**
     * A built-in aggregate's command, a job's or the snapshot rebuild ([CommandTarget.operational]), takes no `If-Match`,
     * on either port: the version it would compare is the built-in instance's, which no state read shows, not that of an
     * aggregate the caller sees (the rebuild names the user's aggregates in its body, a sharded job is an instance per
     * partition). It is refused, naming the header, rather than taken as a condition the caller cannot mean.
     */
    private fun refuseIfMatch(request: ServerRequest, target: CommandTarget) {
        if (!target.operational || request.headers().header(WowHeaders.IF_MATCH).isEmpty()) return
        throw ProblemException(
            statuses.problemOf(
                FrameworkCodes.REQUEST_MALFORMED,
                "${target.command} takes no ${WowHeaders.IF_MATCH}: it acts on Wow's built-in ${target.aggregate} " +
                    "aggregate, whose version no state read shows.",
            ),
        )
    }

    /**
     * A command route takes no query parameter, on either port (#7053): one is refused, naming it, so that nothing a
     * client sends outside the body is dropped (a misspelled parameter, or one a proxy appends), and no parameter can
     * later be given a meaning that changes what a request already does.
     */
    private fun refuseQueryParameters(request: ServerRequest) {
        val params = request.queryParams()
        if (params.isEmpty()) return
        val name = params.keys.firstOrNull() ?: return
        val detail = "'$name' is a query parameter, which no command route takes: a command reads its body and its " +
            "headers alone."
        throw ProblemException(
            statuses.problemOf(FrameworkCodes.REQUEST_MALFORMED, detail)
                .copyWith(violations = listOf(Violation(name, FrameworkCodes.REQUEST_MALFORMED, detail))),
        )
    }

    private suspend fun execute(command: ServerCommandRequest, ifMatch: Boolean): ServerResponse {
        val hintSlot = if (!internal && options.routeHint) RoutingHintSlot() else null
        val result = if (hintSlot != null) {
            withContext(hintSlot) { gateway.execute(command) }
        } else {
            gateway.execute(command)
        }
        if (result.status != CommandResult.Status.SUCCEEDED) {
            return problemResponse(result, ifMatch)
        }
        val accepted = result.hop.stage == Stage.ACCEPTED
        val status = if (accepted) HttpStatus.ACCEPTED else HttpStatus.OK
        val hint = if (accepted) null else hintSlot?.value
        return jsonBytesResponse(
            status,
            HttpJson.write(result),
            extraHeaderName = if (hint != null) RoutingHintSlot.HEADER else null,
            extraHeaderValue = hint,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class) // produce: the results of one collection, handed to the response.
    private suspend fun stream(command: ServerCommandRequest, ifMatch: Boolean): ServerResponse {
        val request = currentCoroutineContext()[ReactorContext] ?: EmptyCoroutineContext
        val accepted = CompletableDeferred<Unit>()
        val streamed = StreamedWait { accepted.complete(Unit) }
        val results = scope.produce(request + streamed) { gateway.send(command).collect { send(it) } }
        // The head goes out once the command is accepted: a result before it is a refusal, a problem with its status,
        // or the one result of a plan answered on acceptance alone.
        val first = results.receiveBefore(accepted)
        if (first == null) {
            check(accepted.isCompleted) { "The command's results ended without one." }
        } else if (first.isAdmissionRefusal) {
            results.cancel()
            return problemResponse(first, ifMatch)
        }
        val events = flow {
            first?.let { emit(it) }
            emitAll(results)
        }.withIndex().map { (index, result) ->
            ServerSentEvent.builder(HttpJson.writeString(result))
                .id(index.toString())
                .event(WireNames.of(result.hop.stage))
                .build()
        }.onCompletion { failure ->
            // After the last result alone: results that failed or were cancelled leave the outcome unknown.
            if (failure == null) emit(COMPLETE)
        }.withKeepAlive(KEEP_ALIVE, KEEP_ALIVE_COMMENT)
        return results.handingOver(events) {
            ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM).bodyAndAwait(it)
        }
    }

    private fun problemResponse(result: CommandResult, ifMatch: Boolean): ServerResponse {
        val problem = statuses.problemOf(result, ifMatch)
        return if (!internal && options.routeHint && isNodeUnavailable(result)) {
            problem.toResponse(RoutingHintSlot.HEADER, RoutingHintSlot.UNAVAILABLE_VALUE)
        } else {
            problem.toResponse()
        }
    }

    companion object {
        /**
         * Whether [result] is a node-level lifecycle `503` refusal (`standby`, `starting`, or `closing`), as opposed
         * to transient storage unavailability or domain failures.
         */
        internal fun isNodeUnavailable(result: CommandResult): Boolean = when (result.error?.code) {
            FrameworkCodes.NODE_STANDBY,
            FrameworkCodes.NODE_STARTING,
            FrameworkCodes.NODE_CLOSING,
            -> true

            else -> false
        }

        /**
         * Why a request of [target], a built-in aggregate's system command, is refused on a node without an
         * authorizer: on the public port, or as a caller's request through a call on the [internal] port.
         */
        internal fun refusedWithoutAuthorizer(target: CommandTarget, internal: Boolean): String =
            "${target.command} is refused ${if (internal) "to a caller's request" else "on the public port"}: no " +
                "CommandAuthorizer of the service decides Wow's operational commands (CommandAuthorizer.operational, " +
                "or CoSec's with wow.cosec.authorizer.enabled)."

        private val CommandResult.isAdmissionRefusal: Boolean
            get() = hop.stage == Stage.ACCEPTED && status != CommandResult.Status.SUCCEEDED

        /** How often a command's event stream writes a comment, events or not: below common idle timeouts. */
        val KEEP_ALIVE: Duration = 15.seconds

        /** The event a command's event stream ends with, after its last result: the stream is whole. */
        const val END_EVENT: String = "end"

        private val COMPLETE: ServerSentEvent<String> =
            ServerSentEvent.builder("{\"reason\":\"complete\",\"resumable\":false}").event(END_EVENT).build()

        /** The comment it writes, which a reader of server-sent events skips. */
        private val KEEP_ALIVE_COMMENT: ServerSentEvent<String> =
            ServerSentEvent.builder<String>().comment("keep-alive").build()

        /** The path variable of the aggregate id. */
        const val ID: String = "id"

        /** The W3C trace context header that names the caller's span; without it a request carries no trace. */
        const val TRACEPARENT: String = "traceparent"

        /** The W3C trace context headers that go with [TRACEPARENT]. */
        private val TRACE_STATE = listOf("tracestate", "baggage")

        /** The W3C trace context [request] carries; empty without a [TRACEPARENT]. */
        internal fun traceOf(request: ServerRequest): Map<String, String> {
            val headers = request.headers()
            val parent = headers.firstHeader(TRACEPARENT) ?: return emptyMap()
            return buildMap {
                put(TRACEPARENT, parent)
                TRACE_STATE.forEach { name -> headers.firstHeader(name)?.let { put(name, it) } }
            }
        }

        private val EMPTY_BODY = "{}".toByteArray()
    }
}
