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
import java.util.concurrent.atomic.AtomicBoolean

class CoSecAccessResolveDecoratingCallerTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(CoSecAutoConfiguration::class.java))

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
            return Caller.of(
                tenantId = base.tenantId,
                scope = base.scope,
                subject = base.subject,
                crossScope = base.crossScope,
                attributes = sanitized + ("visibleMembers" to visibleMembers),
                service = base.service,
            )
        }
    }

    /** Outer second-layer decorator proving multi-layer [DecoratingCallerResolver] chains execute in order. */
    class TeamDecorator(
        override val decorated: CallerResolver,
        private val team: String,
    ) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            val inner = decorated.resolve(request) ?: return null
            return Caller.of(
                tenantId = inner.tenantId,
                scope = inner.scope,
                subject = inner.subject,
                crossScope = inner.crossScope,
                attributes = inner.attributes + ("team" to listOf(team)),
                service = inner.service,
            )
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
        val invoked = AtomicBoolean(false)

        @Bean
        fun customCallerResolver(): CallerResolver = CallerResolver {
            invoked.set(true)
            Caller.ANONYMOUS
        }
    }

    @Configuration(proxyBeanMethods = false)
    class NonCoSecDecoratingResolverConfig {
        val invoked = AtomicBoolean(false)

        @Bean
        fun decoratedCustomResolver(): DecoratingCallerResolver = TeamDecorator(
            decorated = CallerResolver {
                invoked.set(true)
                Caller.ANONYMOUS
            },
            team = "unrelated",
        )
    }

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
    fun `access resolve uses plain CoSec-Identity directly when no CoSec DecoratingCallerResolver is registered`() {
        val validHeader = CoSecIdentity(
            subject = "user-99",
            roles = listOf("analyst"),
            tenant = "acme",
            ttl = Duration.ofHours(1),
        ).header()

        // Plain CoSecCallerResolver without decorators.
        runner.run { context ->
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val caller = runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }!!
            caller.subject.assert().isEqualTo("user-99")
            caller.tenantId.assert().isEqualTo("acme")
            caller.roles.assert().containsExactly("analyst")
        }

        // Custom non-CoSec CallerResolver: CoSec-Identity resolves directly without invoking the unrelated resolver.
        runner.withUserConfiguration(NonCoSecCustomResolverConfig::class.java).run { context ->
            val config = context.getBean(NonCoSecCustomResolverConfig::class.java)
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val caller = runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }!!
            caller.subject.assert().isEqualTo("user-99")
            config.invoked.get().assert().isFalse()
        }

        // DecoratingCallerResolver wrapping a non-CoSec base is also skipped for CoSec-Identity resolution.
        runner.withUserConfiguration(NonCoSecDecoratingResolverConfig::class.java).run { context ->
            val config = context.getBean(NonCoSecDecoratingResolverConfig::class.java)
            val dedicated = context.getBean(AccessResolveCallerResolver::class.java)
            val caller = runBlocking { dedicated.resolver.resolve(mockRequestWithIdentity(validHeader)) }!!
            caller.subject.assert().isEqualTo("user-99")
            caller.attributes["team"].assert().isNull()
            config.invoked.get().assert().isFalse()
        }
    }

    /** Decorator that skips member narrowing for [CredentialKind.WORKLOAD] callers while narrowing persons and unstated callers. */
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
            return Caller.of(
                tenantId = base.tenantId,
                scope = base.scope,
                subject = base.subject,
                crossScope = base.crossScope,
                attributes = attrs,
                service = base.service,
            )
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
                    CredentialKind.WORKLOAD -> if (caller.hasRole("openapi-reader")) allowAll() else denyAll()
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

            // Authorized workload bypasses member narrowing and credentialKind survives multi-layer Caller.of rebuilds.
            val workloadAllowed = CoSecIdentity(
                subject = "ak-sync",
                roles = listOf("openapi-reader"),
                tenant = "acme",
                credentialKind = CredentialKind.WORKLOAD,
            ).header()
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

    private fun mockRequestWithIdentity(header: String): ServerRequest {
        val exchange = MockServerWebExchange.from(
            MockServerHttpRequest.post(InternalHttp.ACCESS_RESOLVE_PATH)
                .header(CoSecIdentity.HEADER, header)
                .build(),
        )
        return MockServerRequest.builder()
            .header(CoSecIdentity.HEADER, header)
            .exchange(exchange)
            .build()
    }
}
