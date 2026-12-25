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
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.suspendMonoOrEmpty
import org.springframework.core.MethodParameter
import org.springframework.web.reactive.BindingContext
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.Optional

/**
 * Adapts [PublicCallers] to Spring WebFlux's [HandlerMethodArgumentResolver] for [Caller] (`Caller`, `Caller?`, or
 * `Optional<Caller>`) parameters on custom `@RestController` methods:
 *
 * - Required `Caller` parameters delegate to [PublicCallers.callerOf] (401 `wow.auth.unauthenticated` when no
 *   credentials are accepted, 403 `wow.auth.forbidden` when refused by public-port guardrails).
 * - Optional parameters (`Caller?`, `@Nullable Caller`, a parameter with a Kotlin default value, or `Optional<Caller>`)
 *   delegate to [PublicCallers.callerOrNull], yielding empty [Mono] or [Optional.empty] on missing credentials while
 *   keeping 403 refusals as 403.
 */
@InternalWowApi
class CallerArgumentResolver(
    private val callers: PublicCallers,
) : HandlerMethodArgumentResolver {
    constructor(
        resolver: CallerResolver,
        options: WowHttpOptions = WowHttpOptions(),
    ) : this(PublicCallers(resolver, options))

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
            val caller = if (optional) callers.callerOrNull(currentExchange) else callers.callerOf(currentExchange)
            if (optionalWrapper) Optional.ofNullable(caller) else caller
        }
    }
}
