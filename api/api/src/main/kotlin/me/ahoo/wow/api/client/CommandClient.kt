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

package me.ahoo.wow.api.client

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan

/**
 * Sends command objects to aggregates, wherever they are served: the same calls reach an
 * aggregate of this service in process, without encoding the command, and one of a peer context, known from the
 * contract its api jar carries, through that context's command topic, or over HTTP with the HTTP
 * implementation.
 *
 * Each call takes one [CommandRequest]: the command object, the aggregate it goes to (its
 * [aggregateId][CommandRequest.aggregateId] and, unless the command's class says, its [type][CommandRequest.type]), and
 * how it is sent. The tenant and scope are the caller's, or the target's a cross-scope caller names
 * ([CommandRequest.targetScope], whose scope left out keeps the caller's own);
 * a target tenant that is the caller's own is the caller's, so a request built from a ref of the caller's tenant
 * (`toCommandRequest(to = event.ref)` in a saga) is an ordinary one. Shorthands take the command itself, its id and
 * a block of the request's other fields (`client.wait(command, id) { wait(WaitPlan.COMMITTED) }`, imported from
 * `me.ahoo.wow.api.client`).
 *
 * A client sends as one caller ([of]); the host's client sends as an anonymous one until [of] gives it another.
 * Commands have no trusted mode by design: a write always carries an accountable caller and goes through the
 * authorizer, so a system or service sender passes its own service caller.
 *
 * - [send] answers once the command is accepted: durable for a peer's command, whose topic acknowledged it, within the
 *   request's [timeout][CommandRequest.timeout]. A request whose wait plan waits for more fails before it is sent:
 *   [wait] answers with that plan's result.
 * - [wait] answers with the result the request's wait plan ([CommandRequest.wait]) ends with, the default plan
 *   ([WaitPlan.DEFAULT]) when it names none.
 * - [stream] emits each result of that plan's hops as each is reached, the last one the result [wait] would answer
 *   with; collecting the flow sends the command.
 *
 * A command to another service is followed to its commit and no further, through its command topic and over HTTP to its
 * internal port (service mode, a peer's default) alike:
 *
 * - One that names no plan is answered at its commit, not at its snapshot. To see the write, read the state at the
 *   result's version (`state(id, minVersion)`): a list may not hold it yet.
 * - One whose plan goes past the commit, with a hop a subscription handles (`snapshot` among them) or a hop in another
 *   context, is rejected before it is sent, `wow.wait.invalid`.
 * - Over the internal port every answer comes at the commit: [send] answers there too, and [stream] emits that one
 *   result.
 *
 * Over HTTP to its public routes (user mode) its whole plan is followed, the default one to its snapshot.
 *
 * [send] and [wait] answer only a result that succeeded, and map what a command is answered by the result's status,
 * not by where it was refused (`@ahoo-wang/wow-client`'s `CommandClient` maps it the same way):
 *
 * - a result that succeeded: returned;
 * - a rejected result: a [CommandRejectedException];
 * - a problem whose result is rejected, an admission refusal (an unknown command, an invalid one, a forbidden
 *   caller): a [CommandRejectedException];
 * - a result of a status this client does not know, a newer peer's: a [WowProblemException] `wow.command.unknown`,
 *   safe to send again with the same request id alone;
 * - any other problem, refused before admission (a body that does not parse), a technical failure (a busy or closing
 *   node, a store or a broker that is down, a wait that timed out) or a failed result: a [WowProblemException], with
 *   its result when the peer sent one, and what a retry may do ([WowProblemException.retry]).
 *
 * [stream] emits every result, whatever its status: of a command sent again after an unknown outcome, a rejection at
 * ACCEPTED says nothing of the attempt before it. Where the client sent that attempt itself, the flow fails with its
 * problem, still unknown, in place of such a result. A request whose aggregate type the client cannot derive from its
 * command's class fails before anything is sent.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 * A test builds one with `answeringCommandClient { ... }` of `wow-test`; a test that writes its own fake opts in with
 * `@OptIn(InternalWowApi::class)` on its class, and breaks when Wow adds a member.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface CommandClient {
    /** This client sending as [caller]. */
    fun of(caller: Caller): CommandClient

    /** Sends [request], which waits for no more than acceptance, and answers once its command is accepted. */
    suspend fun send(request: CommandRequest<*>): CommandResult

    /** Sends [request], and answers with the result its wait plan ends with. */
    suspend fun wait(request: CommandRequest<*>): CommandResult

    /** The results of [request]'s wait, sent when the flow is collected, in order. */
    fun stream(request: CommandRequest<*>): Flow<CommandResult>
}

/**
 * The command was rejected ([CommandResult.Status.REJECTED]): by its aggregate, a business outcome with the domain's
 * [code], or at admission (an unknown command, a malformed or invalid one, a forbidden caller), with the fields it broke
 * ([violations]). Sending it again with the same request id is rejected again.
 *
 * A wait that goes on past the commit ends with it too when a handler of the commit, or a command a saga derived from
 * it, was rejected. The [result]'s hop is then `HANDLED`, or its `commandId` is not its `correlationId`: the command
 * itself has committed, and sent again as a new request it is carried out twice.
 */
class CommandRejectedException @InternalWowApi constructor(
    val result: CommandResult,
    /**
     * The request id the client sent the command over HTTP with, as [WowProblemException.requestId]; null for a command
     * sent otherwise. The [result]'s is the derived command's when that one was rejected.
     */
    val requestId: String?,
) : RuntimeException("${result.ref} rejected the command: ${result.error?.code} ${result.error?.message}") {
    /** The rejection [result] tells, its [requestId] null. */
    constructor(result: CommandResult) : this(result, requestId = null)

    init {
        require(result.status == CommandResult.Status.REJECTED) { "A rejection has a REJECTED result." }
    }

    /** Why the command was rejected: the [result]'s error, which a rejected result always has. */
    val error: ErrorInfo = result.error!!

    /** The rejection's error code. */
    val code: String get() = error.code

    /** The fields the command broke, each with its path, code and message: its [error]'s, none when it names none. */
    val violations: List<Violation> get() = error.violations
}
