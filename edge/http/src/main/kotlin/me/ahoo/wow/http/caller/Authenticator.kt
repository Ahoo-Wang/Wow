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

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.PublicRequests
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.command.Negotiation
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.http.problem.ProblemException
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * The `Accept` media-type check [Authenticator.authenticate] enforces once the caller is authenticated.
 *
 * Defaults to [JSON] so no route can silently omit `406 Not Acceptable`. Routes that negotiate SSE or must hide
 * route/dataset existence behind a 404/403 check before negotiating content explicitly pass [DEFERRED].
 */
internal enum class AcceptPolicy {
    /** Answer is JSON only (`Negotiation.checkAcceptable(request, alsoEventStream = false)`). */
    JSON,

    /** Answer may be JSON or SSE (`Negotiation.checkAcceptable(request, alsoEventStream = true)`). */
    JSON_OR_SSE,

    /** Route defers or skips content negotiation (404 fallbacks, SSE negotiation, or visibility-before-406 checks). */
    DEFERRED,
}

/**
 * The caller of a route: [resolver]'s, or a 401 problem when it accepts no credentials; a 403 problem when the request
 * named a space ([spaceHeader], `Wow-Space` by default) the caller does not act in.
 *
 * A [service][Caller.service] identity is taken on the [internal port][internalPort] alone, where a service names
 * itself and only the platform's own services reach: on any other route (the public routes, the operator's routes, the
 * subscription routes) a resolver's service identity is refused with 403 `wow.auth.forbidden`, so no request to them
 * is trusted as a service, whatever its resolver says. A service's own code in the process is no request and passes
 * through none of these.
 *
 * A caller of another tenant than the platform's ([Caller.PLATFORM_TENANT]) that holds one of [platformRoles] is
 * refused with 403 `wow.auth.forbidden`, naming the rule, whichever resolver gave it: a platform role counts only for a
 * caller of the platform tenant, and one held elsewhere is refused rather than dropped, so its holder learns why
 * (#7346). The rule is [PlatformRoles.refusalOf], which the command intake asks too, of a caller's request another
 * service relayed (#7786). A service identity holds no role.
 *
 * A caller that is not a service identity whose subject starts with a prefix the framework reserves (`service:`,
 * `system:`, in any letter case) is refused with 403 `wow.auth.forbidden` too, naming the rule
 * ([Caller.reservedSubjectRefusal], #7364): a resolver's caller never passes for a service or a component of the
 * framework's.
 *
 * What the public port's filter refuses of a request by its route ([PublicRequests.heldFor]) is refused here, once the
 * caller is known, so that a request without credentials is answered 401 on every path. So is a [resolver] that fails
 * answered alike on every path of a context, by [failed], whatever its route makes of a failure of its own.
 */
internal class Authenticator(
    private val resolver: CallerResolver,
    private val statuses: ErrorStatuses,
    /** Whether these are the internal port's routes, which alone take a service identity. */
    private val internalPort: Boolean = false,
    /** The roles that count only for a caller of the platform tenant ([WowHttpOptions.platformRoles]). */
    private val platformRoles: PlatformRoles = PlatformRoles.NONE,
    /** The header that selects the caller's own space ([WowHttpOptions.spaceHeader]). */
    private val spaceHeader: String = WowHeaders.SPACE,
    /** The problem of a [resolver] that fails, the same on every route; null leaves the failure to the route. */
    private val failed: ((Throwable) -> Problem)? = null,
) {
    suspend fun authenticate(request: ServerRequest, accept: AcceptPolicy = AcceptPolicy.JSON): Caller {
        val caller = verifyCaller(
            caller = resolve(request),
            spaceHeaderValue = request.headers().firstHeader(spaceHeader),
            statuses = statuses,
            internalPort = internalPort,
            platformRoles = platformRoles,
        )
        PublicRequests.heldFor(request)?.let { throw ProblemException(it) }
        when (accept) {
            AcceptPolicy.JSON -> Negotiation.checkAcceptable(request, alsoEventStream = false)
            AcceptPolicy.JSON_OR_SSE -> Negotiation.checkAcceptable(request, alsoEventStream = true)
            AcceptPolicy.DEFERRED -> Unit
        }
        return caller
    }

    @Suppress("TooGenericExceptionCaught") // Whatever fails an application's resolver is answered by its problem.
    private suspend fun resolve(request: ServerRequest): Caller? = try {
        resolver.resolve(request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw failed?.let { ProblemException(it(failure)) } ?: failure
    }

    companion object {
        /**
         * An authenticator of the public port's routes, with [options]'s platform roles and space header, answering a
         * resolver that fails by [problems].
         */
        fun public(
            resolver: CallerResolver,
            statuses: ErrorStatuses,
            options: WowHttpOptions,
            problems: FailureProblems? = null,
        ): Authenticator = Authenticator(
            resolver,
            statuses,
            platformRoles = options.platformRoles,
            spaceHeader = options.spaceHeader,
            failed = problems?.let { known -> { failure -> known.problemOf(failure) } },
        )
    }
}

/**
 * Verifies [caller] against [statuses], [internalPort], [platformRoles], and the request's [spaceHeaderValue]:
 * throws 401 when null, or 403 when a service identity arrives outside the internal port, the subject uses a reserved
 * prefix, a platform role is held outside the platform tenant, or the named space does not match.
 */
internal fun verifyCaller(
    caller: Caller?,
    spaceHeaderValue: String?,
    statuses: ErrorStatuses,
    internalPort: Boolean = false,
    platformRoles: PlatformRoles = PlatformRoles.NONE,
): Caller {
    if (caller == null) {
        throw ProblemException(
            statuses.problemOf(
                FrameworkCodes.AUTH_UNAUTHENTICATED,
                "The request carries no credentials accepted here.",
            ),
        )
    }
    val forbidden = forbiddenCaller(caller, spaceHeaderValue, internalPort, platformRoles)
    if (forbidden != null) {
        throw ProblemException(statuses.problemOf(FrameworkCodes.AUTH_FORBIDDEN, forbidden))
    }
    return caller
}

/** Why [caller] may not make the request here, or null when it may. */
private fun forbiddenCaller(
    caller: Caller,
    spaceHeaderValue: String?,
    internalPort: Boolean,
    platformRoles: PlatformRoles,
): String? {
    if (caller.service && !internalPort) {
        return serviceRefused(caller)
    }
    // A subject the framework reserves for its own, in any letter case (#7364).
    Caller.reservedSubjectRefusal(caller)?.let { return it }
    // A platform role held outside the platform tenant (#7346), the intake's rule too (#7786).
    platformRoles.refusalOf(caller)?.let { return it }
    val trimmed = spaceHeaderValue?.trim()
    return "The caller does not act in space '$trimmed'."
        .takeIf { trimmed != null && trimmed != caller.scope.spaceId }
}

/** Why [caller], a service identity a resolver gave a request outside the internal port, is refused. */
internal fun serviceRefused(caller: Caller): String =
    "The caller resolved for this request is a service identity (${caller.subject}), which is taken on the " +
        "internal port alone: a client of this port is an ordinary caller, with its roles " +
        "(Caller.of(subject = ..., roles = ...))."
