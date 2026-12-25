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
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.PublicCallers
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.security.DecoratingCallerResolver
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.CoWebFilterChain
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter

/**
 * End-to-end parity across Wow's own routes, a `@RestController` with a `Caller` parameter, a `WebFilter` using
 * [PublicCallers], and a functional router using [PublicCallers] (#10499), plus default host bean availability and
 * [DecoratingCallerResolver] visibility without eager initialization.
 */
class PublicCallersParityTest {
    private class MappedAuthFailure : RuntimeException("upstream identity provider failed")

    private class DecoratingTagResolver(
        override val decorated: CallerResolver,
        private val tag: String,
    ) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            val base = decorated.resolve(request) ?: return null
            return Caller(
                tenantId = base.tenantId,
                scope = base.scope,
                subject = base.subject,
                crossScope = base.crossScope,
                attributes = base.attributes + ("decorated" to listOf(tag)),
                service = base.service,
            )
        }
    }

    @RestController
    class ParityController {
        @GetMapping(CONTROLLER_PATH, produces = [MediaType.APPLICATION_JSON_VALUE])
        suspend fun caller(caller: Caller): Map<String, Any?> = callerMap(caller)
    }

    @Configuration(proxyBeanMethods = false)
    class ParityApp {
        @Bean
        fun parityController(): ParityController = ParityController()

        @Bean
        fun parityRouter(publicCallers: PublicCallers): RouterFunction<ServerResponse> = coRouter {
            GET(ROUTER_PATH) { request ->
                val caller = publicCallers.callerOf(request)
                ServerResponse.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait(callerMap(caller))
            }
            GET(FILTER_PATH) { request ->
                val caller = request.exchange().attributes[FILTER_CALLER_ATTR] as Caller?
                ServerResponse.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait(callerMap(caller))
            }
            GET(FILTER_OPTIONAL_PATH) { request ->
                val caller = request.exchange().attributes[FILTER_CALLER_ATTR] as Caller?
                ServerResponse.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait(callerMap(caller))
            }
        }

        @Bean
        fun parityWebFilter(publicCallers: PublicCallers): WebFilter = object : CoWebFilter() {
            override suspend fun filter(exchange: ServerWebExchange, chain: CoWebFilterChain) {
                val path = exchange.request.path.value()
                if (path == FILTER_PATH) {
                    exchange.attributes[FILTER_CALLER_ATTR] = publicCallers.callerOf(exchange)
                } else if (path == FILTER_OPTIONAL_PATH) {
                    publicCallers.callerOrNull(exchange)?.let { exchange.attributes[FILTER_CALLER_ATTR] = it }
                }
                chain.filter(exchange)
            }
        }

        @Bean
        fun parityCallerResolver(): CallerResolver = DecoratingTagResolver(
            decorated = CallerResolver { request ->
                when (request.headers().firstHeader(MODE_HEADER)) {
                    "valid" -> Caller.of(
                        tenantId = "acme",
                        scope = Scope(ownerId = "alice", spaceId = "sp-1"),
                        subject = "alice",
                    )
                    "none" -> null
                    "service" -> Caller.ofService("billing")
                    "reserved" -> Caller.of("acme", Scope(ownerId = "u-1"), subject = "system:probe")
                    "platform-role" -> Caller.of(
                        tenantId = "acme",
                        scope = Scope(ownerId = "mallory"),
                        subject = "mallory",
                        roles = listOf("platform.auditor"),
                    )
                    "wrong-space" -> Caller.of(
                        tenantId = "acme",
                        scope = Scope(ownerId = "alice", spaceId = "sp-1"),
                        subject = "alice",
                    )
                    "unexpected-failure" -> error("auth backend exploded")
                    "storage-unavailable" -> throw StorageUnavailableException("auth store unavailable")
                    "mapped-failure" -> throw MappedAuthFailure()
                    else -> null
                }
            },
            tag = "parity-decorator",
        )

        @Bean
        fun parityPlatformRoles(): PlatformRoles = PlatformRoles.of("platform.auditor")

        @Bean
        fun parityProblemMapper(): ProblemMapper = ProblemMapper { failure ->
            if (failure is MappedAuthFailure) {
                WowProblemException(
                    code = MAPPED_AUTH_CODE,
                    status = HttpStatus.SERVICE_UNAVAILABLE.value(),
                    retry = RetryAdvice.NEW_REQUEST,
                    retryAfter = null,
                    message = "Identity provider temporarily unavailable.",
                )
            } else {
                null
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class DecoratedDevApp {
        @Bean
        fun decoratedRouter(publicCallers: PublicCallers): RouterFunction<ServerResponse> = coRouter {
            GET("/app/decorated") { request ->
                val caller = publicCallers.callerOf(request)
                ServerResponse.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait(callerMap(caller))
            }
        }

        @Bean
        fun platformRoles(): PlatformRoles = PlatformRoles.of("platform.auditor")

        companion object {
            @Bean
            @JvmStatic
            fun decorateDevResolver(): BeanPostProcessor = object : BeanPostProcessor {
                override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                    if (bean is DevelopmentCallerResolver) {
                        DecoratingTagResolver(bean, "post-processed")
                    } else {
                        bean
                    }
            }
        }
    }

    private data class RequestCase(
        val name: String,
        val headers: Map<String, String>,
        val expectedStatus: Int,
        val expectedCode: String?,
    )

    private fun parityCases(validHeaders: Map<String, String>): List<RequestCase> = listOf(
        RequestCase("valid caller", validHeaders, 200, null),
        RequestCase("no credentials", mapOf(MODE_HEADER to "none"), 401, FrameworkCodes.AUTH_UNAUTHENTICATED),
        RequestCase("service identity", mapOf(MODE_HEADER to "service"), 403, FrameworkCodes.AUTH_FORBIDDEN),
        RequestCase("reserved subject", mapOf(MODE_HEADER to "reserved"), 403, FrameworkCodes.AUTH_FORBIDDEN),
        RequestCase(
            "platform role outside platform tenant",
            mapOf(MODE_HEADER to "platform-role"),
            403,
            FrameworkCodes.AUTH_FORBIDDEN,
        ),
        RequestCase(
            "space mismatch",
            mapOf(MODE_HEADER to "wrong-space", WowHeaders.SPACE to "sp-2"),
            403,
            FrameworkCodes.AUTH_FORBIDDEN,
        ),
        RequestCase("unexpected resolver failure", mapOf(MODE_HEADER to "unexpected-failure"), 500, null),
        RequestCase(
            "storage unavailable resolver failure",
            mapOf(MODE_HEADER to "storage-unavailable"),
            503,
            FrameworkCodes.STORAGE_UNAVAILABLE,
        ),
        RequestCase("mapped resolver failure", mapOf(MODE_HEADER to "mapped-failure"), 503, MAPPED_AUTH_CODE),
    )

    @Test
    fun `one table of requests gets the same status and code from Wow routes, controller, WebFilter, and router`() {
        startHost(sources = listOf(HostTestApp::class.java, ParityApp::class.java)).use { host ->
            val validHeaders = mapOf(MODE_HEADER to "valid", WowHeaders.SPACE to "sp-1")
            val opened = host.post("/bank/account/open-account", """{"owner":"alice"}""", validHeaders)
            opened.status.assert().isEqualTo(200)
            val wowRoute = "/bank/account/${opened.body!!["ref"]["id"].asString()}/state"
            val targets = listOf(wowRoute, CONTROLLER_PATH, FILTER_PATH, ROUTER_PATH)
            parityCases(validHeaders).forEach { case ->
                val observed = targets.map { path ->
                    val response = host.get(path, case.headers)
                    val code = response.body?.get("code")?.takeIf { !it.isNull }?.asString()
                    response.status.assert().describedAs("${case.name} on $path").isEqualTo(case.expectedStatus)
                    code.assert().describedAs("${case.name} code on $path").isEqualTo(case.expectedCode)
                    if (case.expectedStatus >= 400) {
                        response.contentType.assert().describedAs("${case.name} contentType on $path")
                            .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                    } else if (path != wowRoute) {
                        response.body!!["decorated"].asString().assert().isEqualTo("parity-decorator")
                    }
                    response.status to code
                }
                observed.distinct().assert().describedAs("${case.name} parity across all 4 targets").hasSize(1)
            }

            // callerOrNull returns null on 401 (no credentials) and preserves 403 on every forbidden case.
            val unauthenticatedOptional = host.get(FILTER_OPTIONAL_PATH, mapOf(MODE_HEADER to "none"))
            unauthenticatedOptional.status.assert().isEqualTo(200)
            unauthenticatedOptional.body!!["authenticated"].asBoolean().assert().isFalse()

            listOf(
                mapOf(MODE_HEADER to "service"),
                mapOf(MODE_HEADER to "reserved"),
                mapOf(MODE_HEADER to "platform-role"),
                mapOf(MODE_HEADER to "wrong-space", WowHeaders.SPACE to "sp-2"),
            ).forEach { forbiddenHeaders ->
                val refused = host.get(FILTER_OPTIONAL_PATH, forbiddenHeaders)
                refused.status.assert().isEqualTo(403)
                refused.contentType.assert().isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }
        }
    }

    @Test
    fun `status overrides under wow http errors apply identically across all four targets`() {
        startHost(
            "wow.http.errors.[wow.auth.unauthenticated].status" to 418,
            "wow.http.errors.[wow.auth.forbidden].status" to 451,
            sources = listOf(HostTestApp::class.java, ParityApp::class.java),
        ).use { host ->
            val targets = listOf("/bank/account/missing/state", CONTROLLER_PATH, FILTER_PATH, ROUTER_PATH)
            targets.forEach { path ->
                val unauth = host.get(path, mapOf(MODE_HEADER to "none"))
                unauth.status.assert().describedAs("unauth override on $path").isEqualTo(418)
                unauth.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)

                val forbidden = host.get(path, mapOf(MODE_HEADER to "reserved"))
                forbidden.status.assert().describedAs("forbidden override on $path").isEqualTo(451)
                forbidden.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }

            // Even with 401 overridden to 418, callerOrNull still treats missing credentials as null.
            val optionalUnauth = host.get(FILTER_OPTIONAL_PATH, mapOf(MODE_HEADER to "none"))
            optionalUnauth.status.assert().isEqualTo(200)
            optionalUnauth.body!!["authenticated"].asBoolean().assert().isFalse()

            val optionalForbidden = host.get(FILTER_OPTIONAL_PATH, mapOf(MODE_HEADER to "reserved"))
            optionalForbidden.status.assert().isEqualTo(451)
            optionalForbidden.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }

    @Test
    fun `a started host provides PublicCallers without extra configuration and sees decorating resolvers`() {
        startHost().use { host ->
            host.context.getBean(PublicCallers::class.java).assert().isNotNull()
        }

        startHost(sources = listOf(HostTestApp::class.java, DecoratedDevApp::class.java)).use { host ->
            host.context.getBean(PublicCallers::class.java).assert().isNotNull()

            val ok = host.get(
                "/app/decorated",
                mapOf(DevelopmentHeaders.USER to "alice", DevelopmentHeaders.TENANT to "acme"),
            )
            ok.status.assert().isEqualTo(200)
            ok.body!!["subject"].asString().assert().isEqualTo("alice")
            ok.body!!["decorated"].asString().assert().isEqualTo("post-processed")

            // Confirms PublicCallers did not eagerly resolve WowHttpOptions before wowPlatformRoles ran.
            val refused = host.get(
                "/app/decorated",
                mapOf(
                    DevelopmentHeaders.USER to "mallory",
                    DevelopmentHeaders.TENANT to "acme",
                    DevelopmentHeaders.ROLES to "platform.auditor",
                ),
            )
            refused.status.assert().isEqualTo(403)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }

    private companion object {
        const val MODE_HEADER = "X-Test-Caller-Mode"
        const val MAPPED_AUTH_CODE = "app.auth.provider-down"
        const val CONTROLLER_PATH = "/app/parity/controller"
        const val FILTER_PATH = "/app/parity/filter"
        const val FILTER_OPTIONAL_PATH = "/app/parity/filter-optional"
        const val FILTER_CALLER_ATTR = "parity.filter.caller"
        const val ROUTER_PATH = "/app/parity/router"

        fun callerMap(caller: Caller?): Map<String, Any?> = mapOf(
            "authenticated" to (caller != null),
            "subject" to caller?.subject,
            "tenant" to caller?.tenantId,
            "decorated" to caller?.attributes?.get("decorated")?.firstOrNull(),
        )
    }
}
