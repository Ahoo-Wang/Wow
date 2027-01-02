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

@file:OptIn(ExperimentalWowApi::class, InternalWowApi::class)

package me.ahoo.wow.spring.boot.security

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessAttributes
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.CredentialKind
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.http.internal.accessResolveRoutes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.http.AccessResolveCallerResolver
import me.ahoo.wow.spring.boot.http.NodeInternalPort
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerRequest
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class CoSecAccessResolveDecoratingCallerTest {
    private val baseRunner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(CoSecAutoConfiguration::class.java))

    private val runner = baseRunner.withPropertyValues("cosec.pipeline.mode=gateway")

    private data class TradeOrderState(val id: String = "")

    @Suppress("PropertyName", "VariableNaming")
    private object TradeOrderAccess : AccessAttributes<TradeOrderState>() {
        val SALES_OWNER_ID: AccessAttribute.Single<TradeOrderState, String> =
            AccessAttribute.single("salesOwnerId", String::class.java)
    }

    /** Simulates an application visibility decorator (such as iam-access) wrapping [CoSecCallerResolver]. */
    class VisibilityDecorator(
        override val decorated: CallerResolver,
        private val visibleMembers: List<String>,
    ) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            val base = decorated.resolve(request) ?: return null
            val sanitized = base.attributes - setOf("visibleAll", "visibleMembers")
            return base.toBuilder()
                .attributes(sanitized + ("visibleMembers" to visibleMembers))
                .build()
        }
    }

    /** Outer second-layer decorator proving multi-layer [DecoratingCallerResolver] chains execute in order. */
    class TeamDecorator(
        override val decorated: CallerResolver,
        private val team: String,
    ) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            val inner = decorated.resolve(request) ?: return null
            return inner.toBuilder()
                .attributes(inner.attributes + ("team" to listOf(team)))
                .build()
        }
    }

    /** Decorator that refuses callers (returns null) to verify fail-closed propagation. */
    class DenyingDecorator(override val decorated: CallerResolver) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            decorated.resolve(request) ?: return null
            return null
        }
    }

    /** Decorator that throws a failure to verify fail-closed propagation and attribute cleanup. */
    class FailingDecorator(override val decorated: CallerResolver) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            decorated.resolve(request) ?: return null
            throw IllegalStateException("visibility backend unavailable")
        }
    }

    @AutoConfiguration(after = [CoSecAutoConfiguration::class])
    class DecoratedChainAutoConfig {
        @Bean
        @Primary
        fun visibilityDecorator(decorated: CoSecCallerResolver): VisibilityDecorator =
            VisibilityDecorator(decorated, listOf("member-1", "member-2"))

        @Bean
        fun teamDecoratorPostProcessor(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is VisibilityDecorator) TeamDecorator(bean, "sales-east") else bean
        }
    }

    @AutoConfiguration(after = [CoSecAutoConfiguration::class])
    class DenyingAutoConfig {
        @Bean
        @Primary
        fun denyingDecorator(decorated: CoSecCallerResolver): DenyingDecorator = DenyingDecorator(decorated)
    }

    @AutoConfiguration(after = [CoSecAutoConfiguration::class])
    class FailingAutoConfig {
        @Bean
        @Primary
        fun failingDecorator(decorated: CoSecCallerResolver): FailingDecorator = FailingDecorator(decorated)
    }

    @Configuration(proxyBeanMethods = false)
    class NonCoSecCustomResolverConfig {
        val invocations = AtomicInteger(0)

        @Bean
        fun customCallerResolver(): CallerResolver = CallerResolver { request ->
            invocations.incrementAndGet()
            when (val user = request.headers().firstHeader("X-Session")) {
                null -> null
                "anonymous" -> Caller.ANONYMOUS
                "broken" -> throw IllegalStateException("session store unavailable")
                else -> Caller.of(tenantId = "acme", subject = user)
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class NonCoSecDecoratingResolverConfig {
        val invocations = AtomicInteger(0)

        @Bean
        fun decoratedCustomResolver(): DecoratingCallerResolver = TeamDecorator(
            decorated = CallerResolver { request ->
                invocations.incrementAndGet()
                val user = request.headers().firstHeader("X-Session") ?: return@CallerResolver null
                Caller.of(tenantId = "acme", subject = user)
            },
            team = "unrelated",
        )
    }

    @AutoConfiguration(after = [CoSecAutoConfiguration::class])
    class PrimaryCustomAlongsideCoSecAutoConfig {
        val invocations = AtomicInteger(0)

        @Bean
        @Primary
        fun primaryCustomResolver(): CallerResolver = CallerResolver { request ->
            invocations.incrementAndGet()
            val user = request.headers().firstHeader("X-Session") ?: return@CallerResolver null
            Caller.of(tenantId = "acme", subject = user)
        }
    }

    /** Cyclic [DecoratingCallerResolver] verifying cycle detection terminates without delegating to CoSec. */
    class CyclicDecorator : DecoratingCallerResolver {
        override lateinit var decorated: CallerResolver

        override suspend fun resolve(request: ServerRequest): Caller? = null
    }

    @Configuration(proxyBeanMethods = false)
    class CyclicDecoratorConfig {
        @Bean
        fun cyclicDecorator(): DecoratingCallerResolver = CyclicDecorator().apply { decorated = this }
    }

    @Configuration(proxyBeanMethods = false)
    class NonAutowireCandidateResolverConfig {
        @Bean(autowireCandidate = false)
        fun hiddenResolver(): CallerResolver = CallerResolver {
            Caller.of(tenantId = "acme", subject = "hidden")
        }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomAccessResolveBeanConfig {
        @Bean
        fun appAccessResolveCallerResolver(): AccessResolveCallerResolver = AccessResolveCallerResolver(
            CallerResolver { request ->
                when (val token = request.headers().firstHeader("X-App-Access")) {
                    null -> null
                    "broken" -> throw IllegalStateException("app access resolver failed")
                    else -> Caller.of(tenantId = "acme", subject = token)
                }
            },
        )
    }

    private fun ApplicationContext.accessResolveCallers(): CallerResolver =
        NodeInternalPort.accessResolveCallerResolver(
            getBeanProvider(AccessResolveCallerResolver::class.java).orderedStream().map { it.resolver }.toList(),
            getBeanProvider(CallerResolver::class.java).ifAvailable,
        )

    @Test
    fun `access resolve applies multi-layer DecoratingCallerResolver chain over CoSec-Identity end-to-end`() {
        runner.withConfiguration(AutoConfigurations.of(DecoratedChainAutoConfig::class.java)).run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val primary = context.getBean(CallerResolver::class.java)
            val resolveCaller = NodeInternalPort.accessResolveCallerResolver(listOf(dedicated.resolver), primary)
            val client = accessResolveClient(resolveCaller)

            // Even if CoSec-Identity carries a visibleAll=true claim, VisibilityDecorator strips it
            // and injects authoritative visibleMembers, and TeamDecorator (via BeanPostProcessor) appends team.
            val identityHeader = CoSecIdentity(
                subject = "user-42",
                roles = listOf("(employee)"),
                tenant = "acme",
                app = "web",
                ttl = Duration.ofHours(1),
                attributes = mapOf("visibleAll" to listOf("true")),
            ).header()
            val body = postAccessResolve(client, identityHeader)
                .expectStatus().isOk
                .expectBody(String::class.java)
                .returnResult()
                .responseBody!!
            val result = WowJson.mapper.readTree(body)["results"][0]
            result["authorized"].asBoolean().assert().isTrue()
            val predicate = AccessPredicateJson.fromJsonNode(result["predicate"])
            predicate.assert().isEqualTo(
                AccessPredicate.Comparison(
                    TradeOrderAccess.SALES_OWNER_ID,
                    AccessOperator.IN,
                    listOf("member-1", "member-2"),
                ),
            )

            // Missing or expired CoSec-Identity fails closed with 401.
            postAccessResolve(client, identityHeader = null).expectStatus().isUnauthorized
            val expiredHeader = CoSecIdentity(
                subject = "user-42",
                tenant = "acme",
                ttl = Duration.ofSeconds(-60),
            ).header()
            postAccessResolve(client, expiredHeader).expectStatus().isUnauthorized
        }
    }

    private fun accessResolveClient(resolveCaller: CallerResolver): WebTestClient {
        val orderType = AggregateType("trading", "trade_order")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "trading",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "trade_order",
                            ownership = Ownership.TENANT,
                            state = StateManifest(Manifest.schemaRef("TradeOrder")),
                            access = listOf(
                                AccessAttributeManifest("salesOwnerId", AccessAttributeManifest.Type.STRING),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val policy = accessPolicy<TradeOrderState> {
            read { caller ->
                if (caller.claims("visibleAll").contains("true")) {
                    allowAll()
                } else if (caller.claims("team").contains("sales-east")) {
                    TradeOrderAccess.SALES_OWNER_ID isIn caller.claims("visibleMembers")
                } else {
                    denyAll()
                }
            }
            write { denyAll() }
        }
        val policies = AccessPolicies.of(manifest, setOf("trading"), listOf(policy), { listOf(orderType) })
        return WebTestClient.bindToRouterFunction(
            accessResolveRoutes(manifest = manifest, access = policies, callerResolver = resolveCaller),
        ).build()
    }

    private fun postAccessResolve(client: WebTestClient, identityHeader: String?): WebTestClient.ResponseSpec {
        val spec = client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .contentType(MediaType.APPLICATION_JSON)
            .header(WowHeaders.SERVICE, "analytics-catalog")
        if (identityHeader != null) {
            spec.header(CoSecIdentity.HEADER, identityHeader)
        }
        return spec.bodyValue("""{"requests":[{"aggregate":"trading.trade_order","queryType":"list"}]}""").exchange()
    }

    @Test
    fun `access resolve fails closed when DecoratingCallerResolver denies or throws and cleans up attributes`() {
        val validHeader = CoSecIdentity(
            subject = "user-42",
            tenant = "acme",
            ttl = Duration.ofHours(1),
        ).header()

        runner.withConfiguration(AutoConfigurations.of(DenyingAutoConfig::class.java)).run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val request = mockRequestWithIdentity(validHeader)
            runBlocking { dedicated.resolver.resolve(request) }.assert().isNull()
            request.attributes().assert().isEmpty()
        }

        runner.withConfiguration(AutoConfigurations.of(FailingAutoConfig::class.java)).run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val request = mockRequestWithIdentity(validHeader)
            val error = runCatching { runBlocking { dedicated.resolver.resolve(request) } }.exceptionOrNull()
            error.assert().isInstanceOf(IllegalStateException::class.java)
            error!!.message.assert().contains("visibility backend unavailable")
            request.attributes().assert().isEmpty()
        }
    }

    @Test
    fun `access resolve rejects CoSec-Identity when identity relaying is off`() {
        val validHeader = CoSecIdentity(
            subject = "user-99",
            roles = listOf("analyst"),
            tenant = "acme",
            ttl = Duration.ofHours(1),
        ).header()

        // Default CoSec settings (enforce + credential): plain CoSec does not trust CoSec-Identity.
        baseRunner.run { context ->
            context.getBeansOfType(AccessResolveCallerResolver::class.java).assert().isEmpty()
            val resolveCaller = context.accessResolveCallers()
            runBlocking { resolveCaller.resolve(mockRequestWithIdentity(validHeader)) }.assert().isNull()
        }

        // Default CoSec settings with multi-layer decorated CoSec: route rejects with 401.
        baseRunner.withConfiguration(AutoConfigurations.of(DecoratedChainAutoConfig::class.java)).run { context ->
            context.getBeansOfType(AccessResolveCallerResolver::class.java).assert().isEmpty()
            val client = accessResolveClient(context.accessResolveCallers())
            postAccessResolve(client, validHeader).expectStatus().isUnauthorized
        }

        // Default CoSec settings with custom resolver: only the host's custom resolver decides.
        baseRunner.withUserConfiguration(NonCoSecCustomResolverConfig::class.java).run { context ->
            val config = context.getBean(NonCoSecCustomResolverConfig::class.java)
            context.getBeansOfType(AccessResolveCallerResolver::class.java).assert().isEmpty()
            val resolveCaller = context.accessResolveCallers()
            val caller = runBlocking {
                resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-Session" to "sam"))
            }!!
            caller.subject.assert().isEqualTo("sam")
            config.invocations.get().assert().isEqualTo(1)
        }

        // Default CoSec settings with application's own AccessResolveCallerResolver: it is the sole bean.
        baseRunner.withUserConfiguration(CustomAccessResolveBeanConfig::class.java).run { context ->
            context.getBeansOfType(AccessResolveCallerResolver::class.java).keys.assert()
                .containsExactly("appAccessResolveCallerResolver")
        }
    }

    @Test
    fun `access resolve uses CoSec-Identity for CoSec resolvers and defers to custom non-CoSec resolvers`() {
        val validHeader = CoSecIdentity(
            subject = "user-99",
            roles = listOf("analyst"),
            tenant = "acme",
            ttl = Duration.ofHours(1),
        ).header()

        // Plain CoSecCallerResolver without decorators resolves CoSec-Identity when relaying is on.
        runner.run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val caller = runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }!!
            caller.subject.assert().isEqualTo("user-99")
            caller.tenantId.assert().isEqualTo("acme")
            caller.roles.assert().containsExactly("analyst")
        }

        // Plain custom non-CoSec CallerResolver: CoSec's dedicated resolver returns null, composite falls through once.
        runner.withUserConfiguration(NonCoSecCustomResolverConfig::class.java).run { context ->
            val config = context.getBean(NonCoSecCustomResolverConfig::class.java)
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val resolveCaller = context.accessResolveCallers()

            runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }.assert().isNull()
            config.invocations.get().assert().isEqualTo(0)

            val resolved = runBlocking {
                resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-Session" to "sam"))
            }!!
            resolved.subject.assert().isEqualTo("sam")
            config.invocations.get().assert().isEqualTo(1)

            // Missing custom credential fails closed (null) and invokes the custom resolver only once.
            val missing = runBlocking { resolveCaller.resolve(mockRequestWithIdentity(validHeader)) }
            missing.assert().isNull()
            config.invocations.get().assert().isEqualTo(2)

            // Custom resolver failure propagates rather than falling back to CoSec-Identity.
            val failed = runCatching {
                runBlocking {
                    resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-Session" to "broken"))
                }
            }.exceptionOrNull()
            failed.assert().isInstanceOf(IllegalStateException::class.java)
            failed!!.message.assert().contains("session store unavailable")
            config.invocations.get().assert().isEqualTo(3)

            // Missing or invalid CoSec-Identity does not block the custom resolver's own credentials.
            val withoutIdentity = runBlocking {
                resolveCaller.resolve(mockRequestWithIdentity(header = null, "X-Session" to "sam"))
            }!!
            withoutIdentity.subject.assert().isEqualTo("sam")
            val malformedIdentity = runBlocking {
                resolveCaller.resolve(mockRequestWithIdentity(header = "not-valid-base64", "X-Session" to "sam"))
            }!!
            malformedIdentity.subject.assert().isEqualTo("sam")
        }

        // DecoratingCallerResolver over a non-CoSec base: CoSec's returns null, composite runs the custom chain.
        runner.withUserConfiguration(NonCoSecDecoratingResolverConfig::class.java).run { context ->
            val config = context.getBean(NonCoSecDecoratingResolverConfig::class.java)
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val resolveCaller = context.accessResolveCallers()

            runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }.assert().isNull()
            config.invocations.get().assert().isEqualTo(0)

            val resolved = runBlocking {
                resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-Session" to "sam"))
            }!!
            resolved.subject.assert().isEqualTo("sam")
            resolved.attributes["team"].assert().containsExactly("unrelated")
            config.invocations.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `access resolve handles primary custom, cyclic decorator, and absent CallerResolver safely`() {
        val validHeader = CoSecIdentity(
            subject = "user-99",
            roles = listOf("analyst"),
            tenant = "acme",
            ttl = Duration.ofHours(1),
        ).header()

        // @Primary custom non-CoSec resolver alongside CoSecCallerResolver: host's primary resolver wins.
        runner.withConfiguration(AutoConfigurations.of(PrimaryCustomAlongsideCoSecAutoConfig::class.java))
            .run { context ->
                val config = context.getBean(PrimaryCustomAlongsideCoSecAutoConfig::class.java)
                val resolveCaller = context.accessResolveCallers()
                val resolved = runBlocking {
                    resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-Session" to "sam"))
                }!!
                resolved.subject.assert().isEqualTo("sam")
                config.invocations.get().assert().isEqualTo(1)
                runBlocking { resolveCaller.resolve(mockRequestWithIdentity(validHeader)) }.assert().isNull()
                config.invocations.get().assert().isEqualTo(2)
            }

        // Cyclic DecoratingCallerResolver terminates safely and never trusts CoSec-Identity.
        runner.withUserConfiguration(CyclicDecoratorConfig::class.java).run { context ->
            val resolveCaller = context.accessResolveCallers()
            runBlocking { resolveCaller.resolve(mockRequestWithIdentity(validHeader)) }.assert().isNull()
        }

        // Non-autowire-candidate CallerResolver leaves injected primary null; CoSec's dedicated resolver refuses.
        runner.withUserConfiguration(NonAutowireCandidateResolverConfig::class.java).run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }.assert().isNull()
        }
    }

    @Test
    fun `application AccessResolveCallerResolver runs before CoSec when identity relaying is on`() {
        val validHeader = CoSecIdentity(
            subject = "user-99",
            tenant = "acme",
            ttl = Duration.ofHours(1),
        ).header()

        runner.withUserConfiguration(CustomAccessResolveBeanConfig::class.java).run { context ->
            val resolveCaller = context.accessResolveCallers()

            // Application AccessResolveCallerResolver wins when it returns a caller.
            val fromApp = runBlocking {
                resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-App-Access" to "app-user"))
            }!!
            fromApp.subject.assert().isEqualTo("app-user")

            // When application AccessResolveCallerResolver returns null, CoSec's resolver handles CoSec-Identity.
            val fromCoSec = runBlocking { resolveCaller.resolve(mockRequestWithIdentity(validHeader)) }!!
            fromCoSec.subject.assert().isEqualTo("user-99")

            // When application AccessResolveCallerResolver throws, failure propagates without fallback.
            val failed = runCatching {
                runBlocking {
                    resolveCaller.resolve(mockRequestWithIdentity(validHeader, "X-App-Access" to "broken"))
                }
            }.exceptionOrNull()
            failed.assert().isInstanceOf(IllegalStateException::class.java)
            failed!!.message.assert().contains("app access resolver failed")
        }
    }

    /**
     * Decorator that skips member narrowing for [CredentialKind.WORKLOAD] callers while narrowing persons and unstated
     * callers.
     */
    class WorkloadAwareVisibilityDecorator(
        override val decorated: CallerResolver,
        private val visibleMembers: List<String>,
    ) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            val base = decorated.resolve(request) ?: return null
            val sanitized = base.attributes - setOf("visibleAll", "visibleMembers")
            val attrs = when (base.credentialKind) {
                CredentialKind.WORKLOAD -> sanitized
                else -> sanitized + ("visibleMembers" to visibleMembers)
            }
            return base.toBuilder().attributes(attrs).build()
        }
    }

    @AutoConfiguration(after = [CoSecAutoConfiguration::class])
    class WorkloadAwareChainAutoConfig {
        @Bean
        @Primary
        fun visibilityDecorator(decorated: CoSecCallerResolver): WorkloadAwareVisibilityDecorator =
            WorkloadAwareVisibilityDecorator(decorated, listOf("member-1", "member-2"))

        @Bean
        fun teamDecoratorPostProcessor(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is WorkloadAwareVisibilityDecorator) TeamDecorator(bean, "sales-east") else bean
        }
    }

    private fun workloadPolicyClient(resolveCaller: CallerResolver): WebTestClient {
        val orderType = AggregateType("trading", "trade_order")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "trading",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "trade_order",
                            ownership = Ownership.TENANT,
                            state = StateManifest(Manifest.schemaRef("TradeOrder")),
                            access = listOf(
                                AccessAttributeManifest("salesOwnerId", AccessAttributeManifest.Type.STRING),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val policy = accessPolicy<TradeOrderState> {
            read { caller ->
                when (caller.credentialKind) {
                    CredentialKind.WORKLOAD -> allowIf(caller.hasRole("openapi-reader"))
                    else -> TradeOrderAccess.SALES_OWNER_ID isIn caller.claims("visibleMembers")
                }
            }
            write { denyAll() }
        }
        val policies = AccessPolicies.of(manifest, setOf("trading"), listOf(policy), { listOf(orderType) })
        return WebTestClient.bindToRouterFunction(
            accessResolveRoutes(manifest = manifest, access = policies, callerResolver = resolveCaller),
        ).build()
    }

    @Test
    fun `workload caller skips person member narrowing across decorators while policy still requires its role`() {
        runner.withConfiguration(AutoConfigurations.of(WorkloadAwareChainAutoConfig::class.java)).run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val primary = context.getBean(CallerResolver::class.java)
            val client = workloadPolicyClient(
                NodeInternalPort.accessResolveCallerResolver(listOf(dedicated.resolver), primary),
            )
            fun resolvePredicate(header: String): AccessPredicate {
                val body = postAccessResolve(client, header)
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .returnResult().responseBody!!
                return AccessPredicateJson.fromJsonNode(WowJson.mapper.readTree(body)["results"][0]["predicate"])
            }

            // Authorized workload bypasses member narrowing and both roles and credentialKind survive multi-layer decorators.
            val workloadAllowed = CoSecIdentity(
                subject = "ak-sync",
                roles = listOf("openapi-reader"),
                tenant = "acme",
                credentialKind = CredentialKind.WORKLOAD,
            ).header()
            val resolvedWorkload = runBlocking {
                dedicated.resolver.resolve(mockRequestWithIdentity(workloadAllowed))
            }!!
            resolvedWorkload.roles.assert().containsExactly("openapi-reader")
            resolvedWorkload.attributes["team"].assert().containsExactly("sales-east")
            resolvePredicate(workloadAllowed).assert().isEqualTo(AccessPredicate.Allowed)

            // Workload without the required role is denied: credentialKind never grants access by itself.
            val workloadDenied = CoSecIdentity(
                subject = "ak-other",
                roles = listOf("unrelated"),
                tenant = "acme",
                credentialKind = CredentialKind.WORKLOAD,
            ).header()
            resolvePredicate(workloadDenied).assert().isEqualTo(AccessPredicate.Denied)

            // Human person still gets narrowed to visibleMembers.
            val personHeader = CoSecIdentity(
                subject = "user-42",
                roles = listOf("openapi-reader"),
                tenant = "acme",
                credentialKind = CredentialKind.PERSON,
            ).header()
            resolvePredicate(personHeader).assert().isEqualTo(
                AccessPredicate.Comparison(
                    TradeOrderAccess.SALES_OWNER_ID,
                    AccessOperator.IN,
                    listOf("member-1", "member-2"),
                ),
            )
        }
    }

    @Test
    fun `decorated caller preserves held roles for negated role access policies`() {
        runner.withConfiguration(AutoConfigurations.of(WorkloadAwareChainAutoConfig::class.java)).run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val suspendedPolicy = accessPolicy<TradeOrderState> {
                read(
                    allOf(
                        TradeOrderAccess.SALES_OWNER_ID isIn callerClaims("visibleMembers"),
                        not(callerHasRole("suspended")),
                    ),
                )
                write(denyAll())
            }
            val suspendedHeader = CoSecIdentity(
                subject = "user-suspended",
                roles = listOf("suspended"),
                tenant = "acme",
                credentialKind = CredentialKind.PERSON,
            ).header()
            val resolvedSuspended = runBlocking {
                dedicated.resolver.resolve(mockRequestWithIdentity(suspendedHeader))
            }!!
            resolvedSuspended.roles.assert().containsExactly("suspended")
            suspendedPolicy.read(resolvedSuspended, Ownership.TENANT)
                .allows { if (it == TradeOrderAccess.SALES_OWNER_ID) "member-1" else null }.assert().isFalse()
        }
    }

    private fun mockRequestWithIdentity(
        header: String?,
        vararg extraHeaders: Pair<String, String>,
    ): ServerRequest {
        val httpBuilder = MockServerHttpRequest.post(InternalHttp.ACCESS_RESOLVE_PATH)
        if (header != null) {
            httpBuilder.header(CoSecIdentity.HEADER, header)
        }
        extraHeaders.forEach { (name, value) -> httpBuilder.header(name, value) }
        val exchange = MockServerWebExchange.from(httpBuilder.build())
        val requestBuilder = MockServerRequest.builder()
        if (header != null) {
            requestBuilder.header(CoSecIdentity.HEADER, header)
        }
        extraHeaders.forEach { (name, value) -> requestBuilder.header(name, value) }
        return requestBuilder.exchange(exchange).build()
    }
}
