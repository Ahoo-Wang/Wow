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

import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.WowHttpOptions
import org.junit.jupiter.api.Test
import org.springframework.core.MethodParameter
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.BindingContext
import reactor.test.StepVerifier
import reactor.util.context.Context
import java.util.Optional
import kotlin.coroutines.coroutineContext

/** [CallerResolver.resolve] on `ServerWebExchange` and [CallerArgumentResolver]. */
class CallerArgumentResolverTest {
    private class SampleHandlers {
        fun required(caller: Caller): Caller = caller

        fun nullable(caller: Caller?): Caller? = caller

        fun optional(caller: Optional<Caller>): Optional<Caller> = caller

        fun other(name: String): String = name

        fun optionalOther(name: Optional<String>): Optional<String> = name

        fun callerList(callers: List<Caller>): List<Caller> = callers
    }

    private fun parameter(name: String): MethodParameter {
        val method = SampleHandlers::class.java.declaredMethods.single { it.name == name }
        return MethodParameter(method, 0)
    }

    private fun exchange(vararg headers: Pair<String, String>): MockServerWebExchange {
        val request = MockServerHttpRequest.get("/custom/items")
        headers.forEach { (name, value) -> request.header(name, value) }
        return MockServerWebExchange.from(request)
    }

    @Test
    fun `CallerResolver resolve with ServerWebExchange delegates headers and exchange attributes`() = runTest {
        val resolver = CallerResolver { request ->
            val user = request.headers().firstHeader("X-User") ?: return@CallerResolver null
            val tenant = request.exchange().attributes["tenant"] as String
            Caller.of(tenant, Scope(ownerId = user), subject = user)
        }
        val ex = exchange("X-User" to "alice").apply { attributes["tenant"] = "acme" }
        val caller = resolver.resolve(ex)
        caller.assert().isEqualTo(Caller.of("acme", Scope(ownerId = "alice"), subject = "alice"))

        resolver.resolve(exchange()).assert().isNull()
        CallerResolver.ANONYMOUS.resolve(exchange()).assert().isEqualTo(Caller.ANONYMOUS)
    }

    @Test
    fun `supportsParameter matches Caller, Caller nullable, and Optional Caller alone`() {
        val resolver = CallerArgumentResolver(CallerResolver.ANONYMOUS)
        resolver.supportsParameter(parameter("required")).assert().isTrue()
        resolver.supportsParameter(parameter("nullable")).assert().isTrue()
        resolver.supportsParameter(parameter("optional")).assert().isTrue()
        resolver.supportsParameter(parameter("other")).assert().isFalse()
        resolver.supportsParameter(parameter("optionalOther")).assert().isFalse()
        resolver.supportsParameter(parameter("callerList")).assert().isFalse()
    }

    @Test
    fun `resolves required, nullable, and Optional Caller for authenticated requests`() {
        val expected = Caller.of("acme", Scope(ownerId = "alice", spaceId = "sp-1"), subject = "alice")
        val resolver = CallerArgumentResolver(CallerResolver { expected })
        val ex = exchange(WowHeaders.SPACE to "sp-1")

        StepVerifier.create(resolver.resolveArgument(parameter("required"), BindingContext(), ex))
            .expectNext(expected)
            .verifyComplete()

        StepVerifier.create(resolver.resolveArgument(parameter("nullable"), BindingContext(), ex))
            .expectNext(expected)
            .verifyComplete()

        StepVerifier.create(resolver.resolveArgument(parameter("optional"), BindingContext(), ex))
            .expectNext(Optional.of(expected))
            .verifyComplete()
    }

    @Test
    fun `handles unauthenticated requests by throwing 401 for required Caller and empty for optional ones`() {
        val resolver = CallerArgumentResolver(CallerResolver { null })
        val ex = exchange()

        StepVerifier.create(resolver.resolveArgument(parameter("required"), BindingContext(), ex))
            .expectErrorSatisfies { error ->
                error.assert().isInstanceOf(WowProblemException::class.java)
                val problem = error as WowProblemException
                problem.code.assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
                problem.status.assert().isEqualTo(401)
                problem.retry.assert().isEqualTo(RetryAdvice.NONE)
                problem.message.assert().isEqualTo("The request carries no credentials accepted here.")
            }
            .verify()

        StepVerifier.create(resolver.resolveArgument(parameter("nullable"), BindingContext(), ex))
            .verifyComplete()

        StepVerifier.create(resolver.resolveArgument(parameter("optional"), BindingContext(), ex))
            .expectNext(Optional.empty<Caller>())
            .verifyComplete()

        val overridden = CallerArgumentResolver(
            CallerResolver { null },
            WowHttpOptions(errorStatuses = mapOf(FrameworkCodes.AUTH_UNAUTHENTICATED to 418)),
        )
        StepVerifier.create(overridden.resolveArgument(parameter("required"), BindingContext(), ex))
            .expectErrorSatisfies { error ->
                val problem = error as WowProblemException
                problem.code.assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
                problem.status.assert().isEqualTo(418)
            }
            .verify()
    }

    @Test
    fun `refuses service identity, reserved subject, platform role outside platform tenant, and wrong space with 403`() {
        val serviceCaller = Caller.ofService("billing")
        assertForbidden(CallerArgumentResolver(CallerResolver { serviceCaller }), exchange()) { detail ->
            detail.assert().contains("service identity")
        }

        val reservedCaller = Caller.of("acme", Scope(ownerId = "u-1"), subject = "system:probe")
        assertForbidden(CallerArgumentResolver(CallerResolver { reservedCaller }), exchange()) { detail ->
            detail.assert().contains("system:")
        }

        val platformOptions = WowHttpOptions(platformRoles = PlatformRoles.of("ops.admin"))
        val tenantCallerWithPlatformRole = Caller.of("acme", Scope(), subject = "mallory", roles = listOf("ops.admin"))
        val platformResolver = CallerArgumentResolver(
            CallerResolver { tenantCallerWithPlatformRole },
            platformOptions,
        )
        assertForbidden(platformResolver, exchange()) {
            it.assert().contains("ops.admin")
        }

        val spaceCaller = Caller.of("acme", Scope(ownerId = "alice", spaceId = "sp-1"), subject = "alice")
        assertForbidden(
            CallerArgumentResolver(CallerResolver { spaceCaller }),
            exchange(WowHeaders.SPACE to "sp-2"),
        ) {
            it.assert().isEqualTo("The caller does not act in space 'sp-2'.")
        }

        val customOptions = WowHttpOptions(
            spaceHeader = "X-Space",
            errorStatuses = mapOf(FrameworkCodes.AUTH_FORBIDDEN to 451),
        )
        StepVerifier.create(
            CallerArgumentResolver(CallerResolver { spaceCaller }, customOptions)
                .resolveArgument(parameter("required"), BindingContext(), exchange("X-Space" to "other")),
        ).expectErrorSatisfies { error ->
            val problem = error as WowProblemException
            problem.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            problem.status.assert().isEqualTo(451)
        }.verify()
    }

    @Test
    fun `propagates Reactor Context into CallerResolver`() {
        val resolver = CallerArgumentResolver(
            CallerResolver {
                val user = coroutineContext[ReactorContext]?.context?.getOrEmpty<String>("user")?.orElse(null)
                    ?: return@CallerResolver null
                Caller.of("acme", Scope(ownerId = user), subject = user)
            },
        )
        val mono = resolver.resolveArgument(parameter("required"), BindingContext(), exchange())
            .contextWrite(Context.of("user", "carol"))

        StepVerifier.create(mono)
            .expectNext(Caller.of("acme", Scope(ownerId = "carol"), subject = "carol"))
            .verifyComplete()
    }

    private fun assertForbidden(
        resolver: CallerArgumentResolver,
        ex: MockServerWebExchange,
        verifyDetail: (String) -> Unit,
    ) {
        StepVerifier.create(resolver.resolveArgument(parameter("required"), BindingContext(), ex))
            .expectErrorSatisfies { error ->
                error.assert().isInstanceOf(WowProblemException::class.java)
                val problem = error as WowProblemException
                problem.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                problem.status.assert().isEqualTo(403)
                problem.retry.assert().isEqualTo(RetryAdvice.NONE)
                verifyDetail(problem.message.orEmpty())
            }
            .verify()
    }
}
