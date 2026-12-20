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

import io.micrometer.observation.ObservationRegistry
import io.netty.handler.codec.http.DefaultHttpHeaders
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spring.boot.AnonymousCallers
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.NO_DEVELOPMENT
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.FactoryBean
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties
import org.springframework.boot.webflux.autoconfigure.WebHttpHandlerBuilderCustomizer
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Scope
import org.springframework.context.support.StaticApplicationContext
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.DispatcherHandler
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.reactive.config.CorsRegistry
import org.springframework.web.reactive.config.WebFluxConfigurer
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.router
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import org.springframework.web.server.adapter.ForwardedHeaderTransformer
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Mono
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext

/**
 * End-to-end activation, live Reactor Netty dispatch, runtime `ExchangeRequiredException` latch, and Startup Safety
 * Guard disable conditions for [FastCommandIngress] (`FastCommandHolder` + `FastCommandActivation`).
 */
class FastCommandIngressTest {
    @Test
    fun `activates on default dev host with ForwardedHeadersFilter and propagates forwarded headers`() {
        startHost(
            sources = listOf(HostTestApp::class.java, ForwardedCaptureConfig::class.java),
        ).use { host ->
            val holder = host.context.getBean(FastCommandHolder::class.java)
            holder.active.assert().isNotNull()

            // Live HTTP command through fast path with DevelopmentCallerResolver + Authorization forwarded header
            val capture = host.context.getBean(ForwardedCapture::class.java)
            val answer = host.post(
                "/bank/account/open-account",
                """{"owner":"alice"}""",
                headers = mapOf(
                    DevelopmentHeaders.USER to "alice",
                    "Authorization" to "Bearer fast-token",
                ),
            )
            answer.status.assert().isEqualTo(200)
            answer.headers.getFirst("X-Content-Type-Options").assert().isEqualTo("nosniff")
            answer.headers.getFirst("X-Frame-Options").assert().isEqualTo("DENY")
            answer.headers.getFirst("Referrer-Policy").assert().isEqualTo("no-referrer")
            answer.headers.getFirst("Content-Security-Policy").assert()
                .isEqualTo("default-src 'none'; frame-ancestors 'none'")
            capture.lastAuth.get().assert().isEqualTo("Bearer fast-token")

            // Request without Authorization allocates no ForwardedHeaders element
            capture.lastAuth.set("stale")
            val noAuth = host.post("/bank/account/open-account", """{"owner":"bob"}""")
            noAuth.status.assert().isEqualTo(200)
            capture.lastAuth.get().assert().isNull()

            // Query/state GET route still works via WebFlux fallback
            val id = answer.body!!["ref"]["id"].asString()
            host.get("/bank/account/$id/state", headers = mapOf(DevelopmentHeaders.USER to "alice"))
                .status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `activates for TransferServer-style custom CallerResolver and AnonymousCallers`() {
        // TransferServer-style BenchCallers (`CallerResolver { TELLER }`, non-dev profile)
        startHost(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            sources = listOf(HostTestApp::class.java, BenchStyleCallers::class.java),
        ).use { host ->
            val holder = host.context.getBean(FastCommandHolder::class.java)
            holder.active.assert().isNotNull()

            val created = host.post("/bank/account/open-account", """{"owner":"bench"}""")
            created.status.assert().isEqualTo(200)
            val id = created.body!!["ref"]["id"].asString()
            val deposited = host.post("/bank/account/$id/deposit", """{"amount":42}""")
            deposited.status.assert().isEqualTo(200)
            deposited.body!!["version"].asInt().assert().isEqualTo(2)
        }

        // CallerResolver.ANONYMOUS
        startHost(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            sources = listOf(HostTestApp::class.java, AnonymousCallers::class.java),
        ).use { host ->
            val holder = host.context.getBean(FastCommandHolder::class.java)
            holder.active.assert().isNotNull()
            host.post("/bank/account/open-account", """{"owner":"anon"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `activates for SignedInCallerResolver wrapping DevelopmentCallerResolver and enforces sign-in`() {
        startHost(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            sources = listOf(HostTestApp::class.java, SignedInDevCallers::class.java),
        ).use { host ->
            val holder = host.context.getBean(FastCommandHolder::class.java)
            holder.active.assert().isNotNull()

            // Missing Wow-User -> 401
            host.post("/bank/account/open-account", """{"owner":"anon"}""").status.assert().isEqualTo(401)
            // With Wow-User -> 200
            host.post(
                "/bank/account/open-account",
                """{"owner":"alice"}""",
                headers = mapOf(DevelopmentHeaders.USER to "alice"),
            ).status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `latches off at runtime and delegates cleanly to WebFlux when custom CallerResolver accesses exchange`() {
        startHost(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            sources = listOf(HostTestApp::class.java, ExchangeRequiringCallers::class.java),
        ).use { host ->
            val holder = host.context.getBean(FastCommandHolder::class.java)
            holder.active.assert().isNotNull()

            // First request hits fast path, throws ExchangeRequiredException, latches active=null,
            // and delegates cleanly to ReactorHttpHandlerAdapter with intact JSON body!
            val first = host.post("/bank/account/open-account", """{"owner":"latched"}""")
            first.status.assert().isEqualTo(200)
            holder.active.assert().isNull()

            // Subsequent request routes directly to WebFlux and succeeds too
            val second = host.post("/bank/account/open-account", """{"owner":"after-latch"}""")
            second.status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `allows RestController and ObservationRegistry NOOP without disabling fast path`() {
        startHost(
            sources = listOf(HostTestApp::class.java, SampleController::class.java, NoopObservationConfig::class.java),
        ).use { host ->
            val holder = host.context.getBean(FastCommandHolder::class.java)
            holder.active.assert().isNotNull()

            host.post("/bank/account/open-account", """{"owner":"ctrl"}""").status.assert().isEqualTo(200)
            host.get("/custom/ping").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when custom WebFilter is present`() {
        startHost(
            sources = listOf(HostTestApp::class.java, CustomWebFilterConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"wf"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when HttpHandlerDecoratorFactory is present`() {
        startHost(
            sources = listOf(HostTestApp::class.java, CustomDecoratorConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"dec"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when ForwardedHeaderTransformer is present`() {
        startHost(
            sources = listOf(HostTestApp::class.java, ForwardedTransformerConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"fht"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when active ObservationRegistry is present including multiple registries without Primary`() {
        startHost(
            sources = listOf(HostTestApp::class.java, ActiveObservationConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"obs"}""").status.assert().isEqualTo(200)
        }

        startHost(
            sources = listOf(HostTestApp::class.java, MultipleObservationConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
        }
    }

    @Test
    fun `disables fast path when WebFluxConfigurer registers CORS mappings on RouterFunctionMapping`() {
        startHost(
            sources = listOf(HostTestApp::class.java, CorsConfigurerConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"cors"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when spring webflux base-path is set via environment or WebFluxProperties`() {
        startHost("spring.webflux.base-path" to "/api").use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/api/bank/account/open-account", """{"owner":"bp"}""").status.assert().isEqualTo(200)
        }

        val ctx = StaticApplicationContext()
        ctx.beanFactory.registerSingleton("webFluxProperties", WebFluxProperties().apply { basePath = "/v1" })
        ctx.refresh()
        startHost().use { host ->
            val holder = FastCommandHolder()
            FastCommandActivation(
                holder = holder,
                beanFactory = ctx.beanFactory,
                environment = StandardEnvironment(),
                manifest = host.context.getBean(me.ahoo.wow.manifest.Manifest::class.java),
                gateway = host.node.gateway,
                callerResolver = CallerResolver.ANONYMOUS,
                options = host.context.getBean(me.ahoo.wow.http.WowHttpOptions::class.java),
                scope = host.context.getBean(me.ahoo.wow.spring.boot.node.RoutesScope::class.java).scope,
                mappers = ctx.beanFactory.getBeanProvider(me.ahoo.wow.api.problem.ProblemMapper::class.java),
                codecConfigurer = ctx.beanFactory.getBeanProvider(ServerCodecConfigurer::class.java),
            ).afterSingletonsInstantiated()
            holder.active.assert().isNull()
        }
        ctx.close()
    }

    @Test
    fun `disables fast path when custom WebExceptionHandler is present`() {
        startHost(
            sources = listOf(HostTestApp::class.java, CustomExceptionHandlerConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"eh"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when custom RouterFunction is present`() {
        startHost(
            sources = listOf(HostTestApp::class.java, CustomRouterConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"rf"}""").status.assert().isEqualTo(200)
        }
    }

    @Test
    fun `disables fast path when high-priority HandlerMapping precedes RouterFunctionMapping or actuator base path collides`() {
        startHost(
            sources = listOf(HostTestApp::class.java, PrecedingHandlerMappingConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"hm"}""").status.assert().isEqualTo(200)
        }

        startHost(
            sources = listOf(HostTestApp::class.java, AnnotatedPrecedingHandlerMappingConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
        }

        startHost(
            sources = listOf(HostTestApp::class.java, UnorderedHandlerMappingConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNotNull()
        }

        startHost("management.endpoints.web.base-path" to "/bank").use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
        }

        startHost("management.endpoints.web.base-path" to "/").use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
        }
    }

    @Test
    fun `disables fast path for CoSecCallerResolver directly or wrapped in DecoratingCallerResolver`() {
        startHost(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            sources = listOf(HostTestApp::class.java, CoSecResolverConfig::class.java),
        ).use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
        }

        FastCommandActivation.isCoSecResolver(CoSecCallerResolver()).assert().isTrue()
        FastCommandActivation.isCoSecResolver(SignedInCallerResolver(CoSecCallerResolver())).assert().isTrue()
        FastCommandActivation.isCoSecResolver(SignedInCallerResolver(DevelopmentCallerResolver())).assert().isFalse()
    }

    @Test
    fun `helper methods cover directCallerOf, forwardedHeadersContributor, resolveMaxInMemorySize, and holder fallback`() {
        // directCallerOf for SignedInCallerResolver wrapping custom resolver returns null
        FastCommandActivation.directCallerOf(SignedInCallerResolver(CallerResolver.ANONYMOUS)).assert().isNull()
        val devDirect = FastCommandActivation.directCallerOf(DevelopmentCallerResolver())!!
        val headers = DefaultHttpHeaders().apply {
            set(DevelopmentHeaders.USER, "u1")
            set(DevelopmentHeaders.ROLES, "admin, teller")
            set(DevelopmentHeaders.TENANT, "t1")
            set(DevelopmentHeaders.OWNER, "o1")
            set(DevelopmentHeaders.APP, "web")
        }
        val caller = devDirect(headers)!!
        caller.subject.assert().isEqualTo("u1")
        caller.tenantId.assert().isEqualTo("t1")
        caller.scope.ownerId.assert().isEqualTo("o1")
        caller.roles.assert().isEqualTo(listOf("admin", "teller"))

        // forwardedHeadersContributor with empty names returns EmptyCoroutineContext
        val emptyContrib = FastCommandActivation.forwardedHeadersContributor(emptyList())
        emptyContrib(DefaultHttpHeaders()).assert().isEqualTo(EmptyCoroutineContext)

        val authContrib = FastCommandActivation.forwardedHeadersContributor(listOf("Authorization", "X-Custom"))
        authContrib(DefaultHttpHeaders()).assert().isEqualTo(EmptyCoroutineContext)
        val multiHeaders = DefaultHttpHeaders().set("Authorization", "Bearer tok").set("X-Custom", "v2")
        authContrib(multiHeaders)[ForwardedHeaders]!!.headers.assert()
            .isEqualTo(mapOf("Authorization" to "Bearer tok", "X-Custom" to "v2"))

        // resolveMaxInMemorySize from ServerCodecConfigurer, codec without ByteArrayDecoder, and Environment fallback
        val customCodec = ServerCodecConfigurer.create().apply { defaultCodecs().maxInMemorySize(128 * 1024) }
        val emptyCodec = ServerCodecConfigurer.create().apply { registerDefaults(false) }
        val env = StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource("test", mapOf("spring.http.codecs.max-in-memory-size" to "64KB")),
            )
        }
        FastCommandActivation.resolveMaxInMemorySize(customCodec, env).assert().isEqualTo(128 * 1024)
        FastCommandActivation.resolveMaxInMemorySize(emptyCodec, env).assert().isEqualTo(64 * 1024)
        FastCommandActivation.resolveMaxInMemorySize(null, env).assert().isEqualTo(64 * 1024)

        val holder = FastCommandHolder()
        val fallbackInvoked = AtomicBoolean(false)
        holder.fallback = { _, _ ->
            fallbackInvoked.set(true)
            Mono.empty()
        }
        val dummyReq = java.lang.reflect.Proxy.newProxyInstance(
            reactor.netty.http.server.HttpServerRequest::class.java.classLoader,
            arrayOf(reactor.netty.http.server.HttpServerRequest::class.java),
        ) { _, _, _ -> null } as reactor.netty.http.server.HttpServerRequest
        val dummyRes = java.lang.reflect.Proxy.newProxyInstance(
            reactor.netty.http.server.HttpServerResponse::class.java.classLoader,
            arrayOf(reactor.netty.http.server.HttpServerResponse::class.java),
        ) { _, _, _ -> null } as reactor.netty.http.server.HttpServerResponse
        holder.matches(dummyReq).assert().isFalse()
        holder.handle(dummyReq, dummyRes).block()
        fallbackInvoked.get().assert().isTrue()
        holder.fallback = null
        holder.handle(dummyReq, dummyRes).block()
    }

    /**
     * What stands in front of the routes is read from what WebFlux built: however a filter or a handler came to it, it
     * answers every command, as it answers every other request.
     */
    @Test
    fun `disables fast path for whatever is in the built chain, however it came there`() {
        listOf(
            CustomizerFilterConfig::class.java,
            CustomizerExceptionHandlerConfig::class.java,
            PrototypeFilterConfig::class.java,
            FactoryFilterConfig::class.java,
            OwnHttpHandlerConfig::class.java,
        ).forEach { config ->
            startHost(sources = listOf(HostTestApp::class.java, config)).use { host ->
                host.context.getBean(FastCommandHolder::class.java).active.assert().describedAs(config.simpleName)
                    .isNull()
                val answer = host.post("/bank/account/open-account", """{"owner":"seen"}""")
                answer.status.assert().describedAs(config.simpleName).isEqualTo(200)
                if (config != CustomizerExceptionHandlerConfig::class.java) {
                    answer.headers.getFirst(SEEN).assert().describedAs(config.simpleName).isEqualTo("yes")
                }
            }
        }
    }

    @Test
    fun `disables fast path when a filter is a parent context's`() {
        val parent = AnnotationConfigApplicationContext(CustomWebFilterConfig::class.java)
        val handler = WebHttpHandlerBuilder.webHandler(DispatcherHandler())
            .filter(parent.getBean(WebFilter::class.java)).build()
        startHost().use { host ->
            activationOf(host, handler).active.assert().isNull()
            // The same chain without it, and a dispatcher that is not WebFlux's own.
            activationOf(host, WebHttpHandlerBuilder.webHandler(DispatcherHandler()).build()).active.assert().isNotNull()
            activationOf(host, WebHttpHandlerBuilder.webHandler { Mono.empty() }.build()).active.assert().isNull()
            activationOf(host, HttpHandler { _, _ -> Mono.empty() }).active.assert().isNull()
            activationOf(host, null).active.assert().isNull()
        }
        parent.close()
    }

    @Test
    fun `a host turns the fast path off by its key`() {
        startHost("wow.http.direct-ingress.enabled" to "false").use { host ->
            host.context.getBean(FastCommandHolder::class.java).active.assert().isNull()
            host.post("/bank/account/open-account", """{"owner":"off"}""").status.assert().isEqualTo(200)
        }
    }

    /** The guard's answer for a host whose server would be given [handler]. */
    private fun activationOf(host: Host, handler: HttpHandler?): FastCommandHolder {
        val ctx = StaticApplicationContext()
        handler?.let { ctx.beanFactory.registerSingleton("httpHandler", it) }
        ctx.refresh()
        val holder = FastCommandHolder()
        FastCommandActivation(
            holder = holder,
            beanFactory = ctx.beanFactory,
            environment = StandardEnvironment(),
            manifest = host.context.getBean(me.ahoo.wow.manifest.Manifest::class.java),
            gateway = host.node.gateway,
            callerResolver = CallerResolver.ANONYMOUS,
            options = host.context.getBean(me.ahoo.wow.http.WowHttpOptions::class.java),
            scope = host.context.getBean(me.ahoo.wow.spring.boot.node.RoutesScope::class.java).scope,
            mappers = ctx.beanFactory.getBeanProvider(me.ahoo.wow.api.problem.ProblemMapper::class.java),
            codecConfigurer = ctx.beanFactory.getBeanProvider(ServerCodecConfigurer::class.java),
        ).afterSingletonsInstantiated()
        ctx.close()
        return holder
    }

    class ForwardedCapture {
        val lastAuth = AtomicReference<String?>()
    }

    @Configuration(proxyBeanMethods = false)
    class ForwardedCaptureConfig {
        @Bean
        fun forwardedCapture(): ForwardedCapture = ForwardedCapture()

        @Bean
        fun captureAuthorizer(capture: ForwardedCapture): CommandAuthorizer = CommandAuthorizer { _, _ ->
            capture.lastAuth.set(currentCoroutineContext()[ForwardedHeaders]?.headers?.get("Authorization"))
            Authorization.Allowed
        }
    }

    @Configuration(proxyBeanMethods = false)
    class BenchStyleCallers {
        @Bean
        fun benchCallerResolver(): CallerResolver = CallerResolver { TELLER }

        private companion object {
            val TELLER = Caller.of(subject = "bench-teller", roles = listOf("teller"))
        }
    }

    @Configuration(proxyBeanMethods = false)
    class SignedInDevCallers {
        @Bean
        fun signedInResolver(): CallerResolver = SignedInCallerResolver(DevelopmentCallerResolver())
    }

    @Configuration(proxyBeanMethods = false)
    class ExchangeRequiringCallers {
        @Bean
        fun exchangeResolver(): CallerResolver = CallerResolver { request ->
            request.exchange().request.id
            Caller.of(subject = "exchange-user")
        }
    }

    @RestController
    class SampleController {
        @GetMapping("/custom/ping")
        fun ping(): Map<String, String> = mapOf("ok" to "true")
    }

    @Configuration(proxyBeanMethods = false)
    class NoopObservationConfig {
        @Bean
        fun noopObservationRegistry(): ObservationRegistry = ObservationRegistry.NOOP
    }

    @Configuration(proxyBeanMethods = false)
    class ActiveObservationConfig {
        @Bean
        fun activeObservationRegistry(): ObservationRegistry = ObservationRegistry.create()
    }

    @Configuration(proxyBeanMethods = false)
    class MultipleObservationConfig {
        @Bean
        fun firstObservationRegistry(): ObservationRegistry = ObservationRegistry.NOOP

        @Bean
        fun secondObservationRegistry(): ObservationRegistry = ObservationRegistry.create()
    }

    @Configuration(proxyBeanMethods = false)
    class CorsConfigurerConfig {
        @Bean
        fun corsWebFluxConfigurer(): WebFluxConfigurer = object : WebFluxConfigurer {
            override fun addCorsMappings(registry: CorsRegistry) {
                registry.addMapping("/**").allowedOrigins("https://app.example")
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomWebFilterConfig {
        @Bean
        fun customWebFilter(): WebFilter = WebFilter { exchange, chain -> chain.filter(exchange) }
    }

    /** Marks each answer it sees. */
    private class SeenFilter : WebFilter {
        override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
            exchange.response.headers.set(SEEN, "yes")
            return chain.filter(exchange)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomizerFilterConfig {
        @Bean
        fun filterCustomizer() = WebHttpHandlerBuilderCustomizer { it.filters { filters -> filters.add(SeenFilter()) } }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomizerExceptionHandlerConfig {
        @Bean
        fun handlerCustomizer() = WebHttpHandlerBuilderCustomizer { builder ->
            builder.exceptionHandler(WebExceptionHandler { _, failure -> Mono.error(failure) })
        }
    }

    @Configuration(proxyBeanMethods = false)
    class PrototypeFilterConfig {
        @Bean
        @Scope("prototype")
        fun prototypeFilter(): WebFilter = SeenFilter()
    }

    @Configuration(proxyBeanMethods = false)
    class FactoryFilterConfig {
        @Bean
        fun factoryFilter(): FactoryBean<WebFilter> = object : FactoryBean<WebFilter> {
            override fun getObject(): WebFilter = SeenFilter()
            override fun getObjectType(): Class<*> = WebFilter::class.java
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnHttpHandlerConfig {
        @Bean
        fun ownHttpHandler(context: ApplicationContext): HttpHandler {
            val built = WebHttpHandlerBuilder.applicationContext(context).build()
            return HttpHandler { request, response ->
                response.headers.set(SEEN, "yes")
                built.handle(request, response)
            }
        }
    }

    private companion object {
        const val SEEN = "X-Seen"
    }

    @Configuration(proxyBeanMethods = false)
    class CustomDecoratorConfig {
        @Bean
        fun customDecorator(): HttpHandlerDecoratorFactory = HttpHandlerDecoratorFactory { it }
    }

    @Configuration(proxyBeanMethods = false)
    class ForwardedTransformerConfig {
        @Bean
        fun forwardedHeaderTransformer(): ForwardedHeaderTransformer = ForwardedHeaderTransformer()
    }

    @Configuration(proxyBeanMethods = false)
    class CustomExceptionHandlerConfig {
        @Bean
        fun customExceptionHandler(): WebExceptionHandler = WebExceptionHandler { _, ex -> Mono.error(ex) }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomRouterConfig {
        @Bean
        fun customAppRouter(): RouterFunction<ServerResponse> = router {
            GET("/custom-router/ping") { ServerResponse.ok().bodyValue("pong") }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class PrecedingHandlerMappingConfig {
        @Bean
        fun precedingMapping(): HandlerMapping = object : HandlerMapping, Ordered {
            override fun getOrder(): Int = -2
            override fun getHandler(exchange: ServerWebExchange): Mono<Any> = Mono.empty()
        }
    }

    @Order(-2)
    class AnnotatedPrecedingMapping : HandlerMapping {
        override fun getHandler(exchange: ServerWebExchange): Mono<Any> = Mono.empty()
    }

    class UnorderedMapping : HandlerMapping {
        override fun getHandler(exchange: ServerWebExchange): Mono<Any> = Mono.empty()
    }

    @Configuration(proxyBeanMethods = false)
    class AnnotatedPrecedingHandlerMappingConfig {
        @Bean
        fun annotatedPrecedingMapping(): HandlerMapping = AnnotatedPrecedingMapping()
    }

    @Configuration(proxyBeanMethods = false)
    class UnorderedHandlerMappingConfig {
        @Bean
        fun unorderedMapping(): HandlerMapping = UnorderedMapping()
    }

    @Configuration(proxyBeanMethods = false)
    class CoSecResolverConfig {
        @Bean
        fun cosecResolver(): CallerResolver = CoSecCallerResolver()
    }
}
