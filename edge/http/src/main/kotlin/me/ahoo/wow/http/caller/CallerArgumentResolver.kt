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
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.suspendMonoOrEmpty
import org.springframework.core.MethodParameter
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.BindingContext
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.Optional

/**
 * Resolves [Caller] (`Caller`, `Caller?`, or `Optional<Caller>`) parameters of Spring WebFlux `@RestController`
 * methods through the host's [CallerResolver], applying the same public-port identity guardrails as Wow's own routes:
 *
 * - An unauthenticated request (`resolve` returns `null`) throws a 401 [WowProblemException]
 *   (`wow.auth.unauthenticated`, rendered by `GlobalErrors` as RFC 9457 `application/problem+json`) for a required
 *   `Caller` parameter, and yields `null` (empty [Mono]) or [Optional.empty] for an optional parameter (`Caller?`,
 *   `@Nullable Caller`, a parameter with a Kotlin default value, or `Optional<Caller>`).
 * - A resolved caller that violates public-port rules (a service identity, a reserved subject prefix, a platform role
 *   held outside the platform tenant, or a space header mismatch) is refused with a 403 [WowProblemException]
 *   (`wow.auth.forbidden`).
 */
@InternalWowApi
class CallerArgumentResolver(
    resolver: () -> CallerResolver,
    options: () -> WowHttpOptions = { WowHttpOptions() },
) : HandlerMethodArgumentResolver {
    constructor(
        resolver: CallerResolver,
        options: WowHttpOptions = WowHttpOptions(),
    ) : this({ resolver }, { options })

    private val resolvedCaller: CallerResolver by lazy(resolver)
    private val resolvedOptions: WowHttpOptions by lazy(options)

    override fun supportsParameter(parameter: MethodParameter): Boolean = when (parameter.parameterType) {
        Caller::class.java -> true
        Optional::class.java -> parameter.nestedIfOptional().nestedParameterType == Caller::class.java
        else -> false
    }

    override fun resolveArgument(
        parameter: MethodParameter,
        bindingContext: BindingContext,
        exchange: ServerWebExchange,
    ): Mono<Any> {
        val optionalWrapper = parameter.parameterType == Optional::class.java
        val optional = optionalWrapper || parameter.isOptional
        return suspendMonoOrEmpty(exchange) { currentExchange ->
            val currentOptions = resolvedOptions
            val caller = resolvedCaller.resolve(currentExchange)
            if (caller == null) {
                if (!optional) {
                    throw WowProblemException(
                        code = FrameworkCodes.AUTH_UNAUTHENTICATED,
                        status = currentOptions.errorStatuses[FrameworkCodes.AUTH_UNAUTHENTICATED]
                            ?: HttpStatus.UNAUTHORIZED.value(),
                        retry = RetryAdvice.NONE,
                        retryAfter = null,
                        message = UNAUTHENTICATED_DETAIL,
                    )
                }
                return@suspendMonoOrEmpty if (optionalWrapper) Optional.empty<Caller>() else null
            }
            forbidden(currentExchange, caller, currentOptions)?.let { detail ->
                throw WowProblemException(
                    code = FrameworkCodes.AUTH_FORBIDDEN,
                    status = currentOptions.errorStatuses[FrameworkCodes.AUTH_FORBIDDEN]
                        ?: HttpStatus.FORBIDDEN.value(),
                    retry = RetryAdvice.NONE,
                    retryAfter = null,
                    message = detail,
                )
            }
            if (optionalWrapper) Optional.of(caller) else caller
        }
    }

    private fun forbidden(exchange: ServerWebExchange, caller: Caller, options: WowHttpOptions): String? {
        if (caller.service) {
            return serviceRefused(caller)
        }
        Caller.reservedSubjectRefusal(caller)?.let { return it }
        options.platformRoles.refusalOf(caller)?.let { return it }
        val space = exchange.request.headers.getFirst(options.spaceHeader)
        return "The caller does not act in space '${space?.trim()}'."
            .takeIf { space != null && space.trim() != caller.scope.spaceId }
    }

    private companion object {
        private const val UNAUTHENTICATED_DETAIL = "The request carries no credentials accepted here."
    }
}
