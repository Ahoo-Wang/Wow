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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.manifest.CommandManifest
import org.springframework.web.reactive.function.server.ServerRequest
import kotlin.time.Duration.Companion.seconds

/**
 * The internal port's refusals of a service's synchronous call that need no node, for a fake of a peer (the test
 * server's `FakePeer`), which so refuses a request as the peer's own port does, by the same code (#10565): each
 * answers the problem that port answers, or null when it takes the request that far.
 *
 * That port asks [call], then [queryParameters], then the calling service's permits
 * ([me.ahoo.wow.http.caller.CallPermits]), then [command]; the caller asks them in the same order.
 */
@InternalWowApi
class CallChecks(private val statuses: ErrorStatuses) {
    private val headers = RequestHeaders(statuses)
    private val preconditions = CommandPreconditions(statuses, headers)

    /**
     * The refusal of a [request] that names no service (`Wow-Service`) or no root command (`Wow-Call`), or whose
     * `Wow-Call` does not parse. A wait of another service's origin is no refusal, and is not logged here.
     */
    fun call(request: ServerRequest): Problem? = refusalOf {
        // A request that names no service is no service identity: the anonymous caller's, as on the internal port.
        val caller = DeclaredServices.nameOf(request)?.let { DeclaredServices.callerOf(it) } ?: Caller.ANONYMOUS
        headers.parseInternalCall(request, caller)
    }

    /** The refusal of a [request] with a query parameter, which no command route takes. */
    fun queryParameters(request: ServerRequest): Problem? = refusalOf { preconditions.refuseQueryParameters(request) }

    /**
     * The refusal of a [request] that sends [command] of [aggregate] in [context] by its headers: its `Content-Type`,
     * `If-Match`, `Wow-Scope`, `Wow-Wait` and `Wow-Wait-Timeout`, in the order the port reads them.
     */
    fun command(request: ServerRequest, context: String, aggregate: String, command: CommandManifest): Problem? =
        refusalOf {
            // Whether the route names the aggregate's id decides none of these refusals.
            preconditions.beforeBody(request, CommandTarget.forManifest(context, aggregate, command, byId = false))
            headers.target(request)
            // The plan is checked and dropped: any timeout does for one that names none.
            headers.wait(request, 1.seconds)
        }

    private inline fun refusalOf(check: () -> Unit): Problem? = try {
        check()
        null
    } catch (refused: ProblemException) {
        refused.problem
    }
}
