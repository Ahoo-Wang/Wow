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

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Mono
import java.util.Optional

/**
 * Custom WebFlux `@RestController` handlers receive [Caller], `Caller?`, and `Optional<Caller>` resolved through the
 * host's [CallerResolver] chain and guarded by the public port's rules (#9713).
 */
class CallerArgumentResolverAutoConfigurationTest {
    @RestController
    class CustomCallerController {
        @GetMapping("/app/caller/suspend-required", produces = [MediaType.APPLICATION_JSON_VALUE])
        suspend fun suspendRequired(caller: Caller): Map<String, Any?> = callerBody(caller)

        @GetMapping("/app/caller/suspend-optional", produces = [MediaType.APPLICATION_JSON_VALUE])
        suspend fun suspendOptional(caller: Caller?): Map<String, Any?> = callerBody(caller)

        @GetMapping("/app/caller/mono-required", produces = [MediaType.APPLICATION_JSON_VALUE])
        fun monoRequired(caller: Caller): Mono<Map<String, Any?>> = Mono.just(callerBody(caller))

        @GetMapping("/app/caller/mono-optional", produces = [MediaType.APPLICATION_JSON_VALUE])
        fun monoOptional(caller: Caller?): Mono<Map<String, Any?>> = Mono.just(callerBody(caller))

        @GetMapping("/app/caller/java-optional", produces = [MediaType.APPLICATION_JSON_VALUE])
        fun javaOptional(caller: Optional<Caller>): Map<String, Any?> = callerBody(caller.orElse(null))

        private fun callerBody(caller: Caller?): Map<String, Any?> = mapOf(
            "authenticated" to (caller != null),
            "subject" to caller?.subject,
            "tenant" to caller?.tenantId,
            "owner" to caller?.scope?.ownerId,
            "space" to caller?.scope?.spaceId,
        )
    }

    @Configuration(proxyBeanMethods = false)
    class ControllerApp {
        @Bean
        fun customCallerController(): CustomCallerController = CustomCallerController()

        @Bean
        fun signedInCallers(): CallerResolver = SignedInCallerResolver(
            CallerResolver { request ->
                val resolved = DevelopmentCallerResolver().resolve(request)
                val space = request.headers().firstHeader("X-Resolved-Space")
                if (space != null) {
                    Caller.of(
                        tenantId = resolved.tenantId,
                        scope = Scope(ownerId = resolved.scope.ownerId, spaceId = space),
                        subject = resolved.subject,
                        roles = resolved.roles,
                    )
                } else {
                    resolved
                }
            },
        )

        @Bean
        fun customPlatformRoles(): PlatformRoles = PlatformRoles.of("platform.auditor")
    }

    private fun authHeaders(
        user: String = "alice",
        tenant: String = "acme",
        roles: String? = null,
        resolvedSpace: String? = null,
        wowSpace: String? = null,
    ): Map<String, String> = buildMap {
        put(DevelopmentHeaders.USER, user)
        put(DevelopmentHeaders.OWNER, user)
        put(DevelopmentHeaders.TENANT, tenant)
        roles?.let { put(DevelopmentHeaders.ROLES, it) }
        resolvedSpace?.let { put("X-Resolved-Space", it) }
        wowSpace?.let { put(WowHeaders.SPACE, it) }
    }

    @Test
    fun `custom RestController methods resolve required, nullable, and Optional Caller for suspend and Mono handlers`() {
        startHost(sources = listOf(HostTestApp::class.java, ControllerApp::class.java)).use { host ->
            val headers = authHeaders(resolvedSpace = "sp-1", wowSpace = "sp-1")
            listOf(
                "/app/caller/suspend-required",
                "/app/caller/suspend-optional",
                "/app/caller/mono-required",
                "/app/caller/mono-optional",
                "/app/caller/java-optional",
            ).forEach { path ->
                val response = host.get(path, headers)
                response.status.assert().isEqualTo(200)
                response.body!!["authenticated"].asBoolean().assert().isTrue()
                response.body!!["subject"].asString().assert().isEqualTo("alice")
                response.body!!["tenant"].asString().assert().isEqualTo("acme")
                response.body!!["owner"].asString().assert().isEqualTo("alice")
                response.body!!["space"].asString().assert().isEqualTo("sp-1")
            }
        }
    }

    @Test
    fun `unauthenticated requests answer 401 problem for required Caller and pass null or empty for optional Caller`() {
        startHost(sources = listOf(HostTestApp::class.java, ControllerApp::class.java)).use { host ->
            listOf("/app/caller/suspend-required", "/app/caller/mono-required").forEach { path ->
                val refused = host.get(path)
                refused.status.assert().isEqualTo(401)
                refused.contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
                refused.body!!["detail"].asString().assert()
                    .isEqualTo("The request carries no credentials accepted here.")
            }

            listOf(
                "/app/caller/suspend-optional",
                "/app/caller/mono-optional",
                "/app/caller/java-optional",
            ).forEach { path ->
                val ok = host.get(path)
                ok.status.assert().isEqualTo(200)
                ok.body!!["authenticated"].asBoolean().assert().isFalse()
            }
        }
    }

    @Test
    fun `public-port platform role and space guardrails refuse invalid callers with 403 problem`() {
        startHost(sources = listOf(HostTestApp::class.java, ControllerApp::class.java)).use { host ->
            val wrongTenantRole = host.get(
                "/app/caller/suspend-required",
                authHeaders(tenant = "acme", roles = "platform.auditor"),
            )
            wrongTenantRole.status.assert().isEqualTo(403)
            wrongTenantRole.contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            wrongTenantRole.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

            val wrongSpace = host.get(
                "/app/caller/mono-optional",
                authHeaders(resolvedSpace = "sp-1", wowSpace = "sp-2"),
            )
            wrongSpace.status.assert().isEqualTo(403)
            wrongSpace.contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            wrongSpace.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }
}
