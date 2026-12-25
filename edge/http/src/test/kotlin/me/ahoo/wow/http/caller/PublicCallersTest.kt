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
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.server.ServerRequest
import java.util.concurrent.atomic.AtomicInteger

/** Unit contract tests for [PublicCallers] (#10499). */
class PublicCallersTest {
    private fun exchange(vararg headers: Pair<String, String>): MockServerWebExchange {
        val request = MockServerHttpRequest.get("/app/custom")
        headers.forEach { (name, value) -> request.header(name, value) }
        return MockServerWebExchange.from(request)
    }

    private fun serverRequest(vararg headers: Pair<String, String>): ServerRequest =
        ServerRequest.create(exchange(*headers), emptyList())

    private fun publicCallers(
        resolver: CallerResolver,
        options: WowHttpOptions = WowHttpOptions(),
        manifest: Manifest = Manifest(),
    ): PublicCallers = PublicCallers({ resolver }, { options }, { manifest })

    @Test
    fun `callerOf and callerOrNull resolve valid callers across ServerRequest and ServerWebExchange`() = runTest {
        val expected = Caller.of("acme", Scope(ownerId = "alice", spaceId = "sp-1"), subject = "alice")
        val resolver = CallerResolver { request ->
            val user = request.headers().firstHeader("X-User") ?: return@CallerResolver null
            val tenant = request.exchange().attributes["tenant"] as String
            Caller.of(tenant, Scope(ownerId = user, spaceId = "sp-1"), subject = user)
        }
        val callers = publicCallers(resolver)

        val ex = exchange("X-User" to "alice", WowHeaders.SPACE to "sp-1").apply { attributes["tenant"] = "acme" }
        callers.callerOf(ex).assert().isEqualTo(expected)
        callers.callerOrNull(ex).assert().isEqualTo(expected)
        callers.callerOf(ServerRequest.create(ex, emptyList())).assert().isEqualTo(expected)
    }

    private inline fun <reified T : Throwable> failsWith(block: () -> Unit): T {
        val failure = runCatching(block).exceptionOrNull()
        failure.assert().isInstanceOf(T::class.java)
        return failure as T
    }

    @Test
    fun `unauthenticated request fails with 401 in callerOf and returns null in callerOrNull even with overridden status`() =
        runTest {
            val defaultCallers = publicCallers(CallerResolver { null })
            val ex = exchange()

            val problem = failsWith<WowProblemException> { defaultCallers.callerOf(ex) }
            problem.code.assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
            problem.status.assert().isEqualTo(401)
            problem.retry.assert().isEqualTo(RetryAdvice.NONE)
            problem.message.assert().isEqualTo("The request carries no credentials accepted here.")

            failsWith<WowProblemException> { defaultCallers.callerOf(serverRequest()) }
                .status.assert().isEqualTo(401)
            defaultCallers.callerOrNull(ex).assert().isNull()

            val overridden = publicCallers(
                CallerResolver { null },
                WowHttpOptions(errorStatuses = mapOf(FrameworkCodes.AUTH_UNAUTHENTICATED to 418)),
                Manifest(),
            )
            failsWith<WowProblemException> { overridden.callerOf(ex) }.also { refused ->
                refused.code.assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
                refused.status.assert().isEqualTo(418)
            }
            overridden.callerOrNull(ex).assert().isNull()
        }

    @Test
    fun `callerOf and callerOrNull refuse service identity, reserved subject, platform role, and space mismatch with 403`() =
        runTest {
            val platformOptions = WowHttpOptions(platformRoles = PlatformRoles.of("ops.admin"))
            val cases = listOf(
                Triple(
                    Caller.ofService("billing"),
                    WowHttpOptions(),
                    exchange(),
                ) to "service identity",
                Triple(
                    Caller.of("acme", Scope(ownerId = "u-1"), subject = "system:probe"),
                    WowHttpOptions(),
                    exchange(),
                ) to "system:",
                Triple(
                    Caller.of("acme", Scope(), subject = "mallory", roles = listOf("ops.admin")),
                    platformOptions,
                    exchange(),
                ) to "ops.admin",
                Triple(
                    Caller.of("acme", Scope(ownerId = "alice", spaceId = "sp-1"), subject = "alice"),
                    WowHttpOptions(),
                    exchange(WowHeaders.SPACE to "sp-2"),
                ) to "The caller does not act in space 'sp-2'.",
            )
            cases.forEach { (input, detailFragment) ->
                val (caller, options, ex) = input
                val publicCallers = publicCallers(CallerResolver { caller }, options)
                val req = ServerRequest.create(ex, emptyList())
                listOf(
                    failsWith<WowProblemException> { publicCallers.callerOf(req) },
                    failsWith<WowProblemException> { publicCallers.callerOf(ex) },
                    failsWith<WowProblemException> { publicCallers.callerOrNull(ex) },
                ).forEach { refused ->
                    refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    refused.status.assert().isEqualTo(403)
                    refused.retry.assert().isEqualTo(RetryAdvice.NONE)
                    refused.message.orEmpty().assert().contains(detailFragment)
                }
            }

            val spaceCaller = Caller.of("acme", Scope(ownerId = "alice", spaceId = "sp-1"), subject = "alice")
            val custom = publicCallers(
                CallerResolver { spaceCaller },
                WowHttpOptions(
                    spaceHeader = "X-Space",
                    errorStatuses = mapOf(FrameworkCodes.AUTH_FORBIDDEN to 451),
                ),
            )
            val wrongSpace = exchange("X-Space" to "other")
            failsWith<WowProblemException> { custom.callerOf(wrongSpace) }.status.assert().isEqualTo(451)
            failsWith<WowProblemException> { custom.callerOrNull(wrongSpace) }.status.assert().isEqualTo(451)
        }

    @Test
    fun `resolver exceptions propagate untouched from callerOf and callerOrNull`() = runTest {
        val failure = IllegalStateException("resolver boom")
        val callers = publicCallers(CallerResolver { throw failure })
        val ex = exchange()

        failsWith<IllegalStateException> { callers.callerOf(ServerRequest.create(ex, emptyList())) }
            .assert().isSameAs(failure)
        failsWith<IllegalStateException> { callers.callerOf(ex) }.assert().isSameAs(failure)
        failsWith<IllegalStateException> { callers.callerOrNull(ex) }.assert().isSameAs(failure)
    }

    @Test
    fun `lazy constructor defers building CallerResolver, WowHttpOptions, and Manifest until first use`() = runTest {
        val resolverBuilds = AtomicInteger(0)
        val optionsBuilds = AtomicInteger(0)
        val manifestBuilds = AtomicInteger(0)

        val callers = PublicCallers(
            resolver = {
                resolverBuilds.incrementAndGet()
                CallerResolver.ANONYMOUS
            },
            options = {
                optionsBuilds.incrementAndGet()
                WowHttpOptions()
            },
            manifest = {
                manifestBuilds.incrementAndGet()
                Manifest()
            },
        )
        resolverBuilds.get().assert().isEqualTo(0)
        optionsBuilds.get().assert().isEqualTo(0)
        manifestBuilds.get().assert().isEqualTo(0)

        callers.callerOf(exchange()).assert().isEqualTo(Caller.ANONYMOUS)
        resolverBuilds.get().assert().isEqualTo(1)
        optionsBuilds.get().assert().isEqualTo(1)
        manifestBuilds.get().assert().isEqualTo(1)
    }
}
