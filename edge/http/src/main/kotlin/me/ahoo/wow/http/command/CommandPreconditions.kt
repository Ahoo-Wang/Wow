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

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * What a command route refuses of a request before it reads the body, whoever sends it: the one statement of these
 * refusals and of their order, which [CommandHandler] asks on either port and [CallChecks] for a fake of a peer.
 */
internal class CommandPreconditions(
    private val statuses: ErrorStatuses,
    private val headers: RequestHeaders,
) {
    /**
     * A command route takes no query parameter, on either port (#7053): one is refused, naming it, so that nothing a
     * client sends outside the body is dropped (a misspelled parameter, or one a proxy appends), and no parameter can
     * later be given a meaning that changes what a request already does.
     */
    fun refuseQueryParameters(request: ServerRequest) {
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

    /**
     * The expected version of a request that sends [target] ([RequestHeaders.expectedVersion]), once its
     * `Content-Type` is JSON ([Negotiation.checkJsonBody]) and it gives no `If-Match` to an operational command.
     */
    fun beforeBody(request: ServerRequest, target: CommandTarget): Int? {
        // A POST takes its type with no body too, which a cross-site page cannot send without a preflight (#7331).
        Negotiation.checkJsonBody(request, typeRequired = request.method() == HttpMethod.POST)
        refuseIfMatch(request, target)
        return headers.expectedVersion(request, target.context, target.creates)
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
}
