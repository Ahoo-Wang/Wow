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

package me.ahoo.wow.http.caller

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.manifest.Manifest
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ServerWebExchange

/**
 * Resolves and checks the [Caller] of a request on the public port for application code outside Wow's own routes
 * (custom `@RestController`s, `WebFilter`s, and functional routers).
 *
 * Every call asks the host's [CallerResolver] (including any `DecoratingCallerResolver` wrappers) and applies the
 * same public-port identity guardrails as Wow's own routes ([verifyCaller]):
 * - an unauthenticated request (the resolver accepts no credentials and returns `null`) fails with the 401
 *   [WowProblemException] (`wow.auth.unauthenticated`) Wow's own routes answer, or returns `null` from [callerOrNull];
 * - a resolved caller that violates public-port rules (a service identity, a reserved subject prefix, a platform
 *   role held outside the platform tenant, or a space header mismatch) fails with the 403 [WowProblemException]
 *   (`wow.auth.forbidden`), including from [callerOrNull];
 * - status overrides configured under `wow.http.errors` apply as on Wow's own routes;
 * - any exception thrown by the resolver propagates untouched so `GlobalErrors` renders it through the same
 *   problem pipeline (`FailureProblems`) as Wow's own routes.
 *
 * Applications inject this bean from the host rather than calling [CallerResolver.resolve] directly.
 */
class PublicCallers @InternalWowApi constructor(
    resolver: () -> CallerResolver,
    options: () -> WowHttpOptions,
    manifest: () -> Manifest,
) {
    @InternalWowApi
    constructor(resolver: CallerResolver) : this({ resolver }, { WowHttpOptions() }, { Manifest() })

    @InternalWowApi
    constructor(resolver: CallerResolver, options: WowHttpOptions) : this({ resolver }, { options }, { Manifest() })

    @InternalWowApi
    constructor(
        resolver: CallerResolver,
        options: WowHttpOptions,
        manifest: Manifest,
    ) : this({ resolver }, { options }, { manifest })

    private val resolvedCaller: CallerResolver by lazy(resolver)
    private val resolvedOptions: WowHttpOptions by lazy(options)
    private val statuses: ErrorStatuses by lazy { ErrorStatuses(manifest(), resolvedOptions.errorStatuses) }

    /**
     * Returns the verified caller of [request], or fails with the 401 or 403 [WowProblemException] Wow's own routes
     * answer.
     */
    suspend fun callerOf(request: ServerRequest): Caller =
        verify(resolvedCaller.resolve(request), request)

    /**
     * Returns the verified caller of [exchange], or fails with the 401 or 403 [WowProblemException] Wow's own routes
     * answer.
     */
    suspend fun callerOf(exchange: ServerWebExchange): Caller =
        callerOf(requestOf(exchange))

    /**
     * Returns the verified caller of [exchange], or `null` only when the resolver accepts no credentials (where
     * [callerOf] answers 401). A 403 refusal stays a 403 [WowProblemException].
     */
    suspend fun callerOrNull(exchange: ServerWebExchange): Caller? {
        val request = requestOf(exchange)
        val caller = resolvedCaller.resolve(request) ?: return null
        return verify(caller, request)
    }

    private fun verify(caller: Caller?, request: ServerRequest): Caller {
        val currentOptions = resolvedOptions
        return try {
            verifyCaller(
                caller = caller,
                spaceHeaderValue = request.headers().firstHeader(currentOptions.spaceHeader),
                statuses = statuses,
                internalPort = false,
                platformRoles = currentOptions.platformRoles,
            )
        } catch (refused: ProblemException) {
            val problem = refused.problem
            throw WowProblemException(
                code = requireNotNull(problem.code),
                status = problem.status,
                retry = problem.retry,
                retryAfter = problem.retryAfter,
                message = problem.detail ?: problem.title,
            )
        }
    }

    private fun requestOf(exchange: ServerWebExchange): ServerRequest =
        ServerRequest.create(exchange, emptyList())
}
