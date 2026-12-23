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

package me.ahoo.wow.http.ops

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.awaitBytesOrNull
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.http.problem.describe
import me.ahoo.wow.spi.json.JsonReadFailure
import org.springframework.web.reactive.function.server.ServerRequest
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/**
 * What every operator's route reads of its request: the caller [authenticator] resolves, and the members of its JSON
 * body. An action runs as its body asks or not at all, so a member the route does not take is refused before it
 * authorizes or does anything, and so is a `Wow-Scope`: a misspelt filter would run a job for every aggregate (#10441),
 * and a tenant named in the header, which these routes take in the body, would run it for every tenant (#10442). The
 * headers of a command (`Wow-Request-Id`, `Wow-Wait`, `If-Match`) are neither read nor refused here.
 */
internal class OperatorRequests(
    private val authenticator: Authenticator,
    private val statuses: ErrorStatuses,
) {
    /**
     * The caller of [request], to a route whose body has the [members], none for a route without a body: refused with
     * 400 `wow.request.malformed` when it carries a `Wow-Scope`, whatever that names, the caller's own tenant included.
     */
    suspend fun caller(request: ServerRequest, members: Set<String> = emptySet()): Caller {
        val caller = authenticator.authenticate(request)
        if (request.headers().header(WowHeaders.SCOPE).isNotEmpty()) {
            val instead = if (TENANT in members) {
                "name the tenant in the body's $TENANT."
            } else {
                "it concerns every tenant its caller reaches, and takes none."
            }
            throw ProblemException(
                statuses.problemOf(
                    FrameworkCodes.REQUEST_MALFORMED,
                    "This route does not read ${WowHeaders.SCOPE}: $instead",
                ),
            )
        }
        return caller
    }

    /**
     * The caller of [request] and its body, an object that holds none but the [members] the route takes, empty when the
     * request has none. Another member, one that holds `null` too, is refused with 400 `wow.command.malformed`, named in
     * the detail and a violation; so is a body that is no JSON object, its detail saying where it goes wrong.
     */
    suspend fun read(request: ServerRequest, members: Set<String>): Pair<Caller, JsonNode> =
        caller(request, members) to body(request, members)

    private suspend fun body(request: ServerRequest, members: Set<String>): JsonNode {
        Negotiation.checkJsonBody(request, "The body", typeRequired = true)
        val body = request.awaitBytesOrNull()?.takeIf { it.isNotEmpty() }?.let(::objectOf) ?: return EMPTY
        val unknown = body.propertyNames().firstOrNull { it !in members } ?: return body
        val detail = "'$unknown' is no member of this route's body, which takes ${members.joinToString()}."
        throw malformed(detail, Violation.of(unknown, JsonReadFailure.Reason.UNKNOWN_PROPERTY.code, detail))
    }

    private fun objectOf(bytes: ByteArray): JsonNode {
        val json = try {
            HttpJson.failures.requestReader.readTree(bytes)
        } catch (malformed: JacksonException) {
            throw malformed(malformed.describe("The body", bytes))
        }
        return json.takeIf { it.isObject } ?: throw malformed("The body is a JSON object.")
    }

    private fun malformed(detail: String, vararg violations: Violation) = ProblemException(
        statuses.problemOf(FrameworkCodes.COMMAND_MALFORMED, detail).copyWith(violations = violations.toList()),
    )

    companion object {
        /** The member that names the tenant a route acts in. */
        const val TENANT: String = "tenantId"
        private val EMPTY: JsonNode = HttpJson.mapper.createObjectNode()
    }
}
