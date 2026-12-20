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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerArgumentResolver
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.ops.QueryIndexDrops
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.queryIndexRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.problem.GlobalErrors
import me.ahoo.wow.http.problem.LingeringClose
import me.ahoo.wow.http.problem.ReadTimeouts
import me.ahoo.wow.http.problem.ServerRefusals
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.http.wowFallbackRoutes
import me.ahoo.wow.http.wowRoutes
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import me.ahoo.wow.spring.boot.node.RoutesScope
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.node.platformRolesOf
import me.ahoo.wow.spring.boot.openapi.WowOpenApiSecurity
import me.ahoo.wow.spring.boot.query.QueryAutoConfiguration
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.reactor.netty.NettyRouteProvider
import org.springframework.boot.reactor.netty.NettyServerCustomizer
import org.springframework.boot.web.server.autoconfigure.ServerProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.env.Environment
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.util.unit.DataSize
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.reactive.accept.ApiVersionStrategy
import org.springframework.web.reactive.config.CorsRegistry
import org.springframework.web.reactive.config.WebFluxConfigurer
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import reactor.netty.http.HttpDecoderSpec
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * The node's public port, on the application's WebFlux server: its routes ([wowRoutes]) and the operator's routes of the
 * parked entries ([parkedRoutes]), the callers they serve ([CallerResolver]), the options they answer by
 * ([WowHttpOptions]), their global errors and the masks of what they return ([PayloadMasks]). Imported by
 * [WowAutoConfiguration], whose order and conditions it shares.
 */
@Configuration(proxyBeanMethods = false)
internal class NodePublicPort {
    /**
     * The public server's own refusals as problems ([ServerRefusals], #6956): a request line past
     * `server.netty.max-initial-line-length`, a header block past `server.max-http-request-header-size`, or malformed
     * HTTP, each a problem of Reactor Netty's status naming the limit and its key; and a connection that closes after
     * an answer written before its request's body was read lingers, so the answer is not reset away ([LingeringClose]).
     */
    @Bean
    @InternalWowApi
    fun wowServerRefusals(
        environment: Environment,
        serverProperties: ObjectProvider<ServerProperties>,
    ): NettyServerCustomizer {
        val limits = limitsOf(environment, serverProperties.ifAvailable)
        return NettyServerCustomizer { server -> LingeringClose.of(ServerRefusals.of(server, limits)) }
    }

    /**
     * The public server's read timeout (`wow.http.read-timeout`, [ReadTimeouts]): a request whose body stalls longer
     * between two reads is answered 408 and its connection closed, as is a connection whose body stalls as long once
     * its request is answered. It holds from the request's headers to its body's end, never over the answer.
     */
    @Bean
    @InternalWowApi
    fun wowReadTimeout(properties: WowProperties): NettyServerCustomizer {
        val timeout = properties.http.checkedReadTimeout()
        return NettyServerCustomizer { server -> ReadTimeouts.of(server, timeout) }
    }

    /**
     * The callers of a node without a `CallerResolver` bean, for development alone: a deployment maps the identity its
     * gateway asserts through one (CoSec's, with wow-cosec and `cosec.enabled`, or the application's), and an
     * intentionally anonymous service declares one that returns [CallerResolver.ANONYMOUS].
     *
     * - In a profile of `wow.dev-profiles`, the callers the request's identity headers name
     *   ([DevelopmentCallerResolver]): an explicit choice to run for development, so a client may name any caller.
     * - Otherwise the node refuses to start, whatever address its ports bind: a loopback internal port says nothing of
     *   who reaches the public one.
     */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowCallerResolver(
        properties: WowProperties,
        development: DevelopmentMode,
        environment: Environment,
    ): CallerResolver {
        configCheck(
            development.active,
            "wow.dev-profiles",
            null,
            "Turn CoSec on (wow-cosec with cosec.enabled, such as a cosec profile) or declare a CallerResolver bean " +
                "that maps the identity your gateway asserts; for a local run, activate a profile of " +
                "wow.dev-profiles (dev). An intentionally anonymous service declares one returning " +
                "CallerResolver.ANONYMOUS.",
        ) {
            "No CallerResolver bean, and the node is not in development (no profile of wow.dev-profiles): the " +
                "public port would have no caller to serve."
        }
        val tenant = properties.tenant.checkedDefault()
        logger.warn {
            "No CallerResolver bean, in the development profile ${development.profiles.joinToString()}: the public port " +
                "takes its callers from the ${DevelopmentHeaders.USER}, ${DevelopmentHeaders.OWNER}, " +
                "${DevelopmentHeaders.ROLES}, ${DevelopmentHeaders.TENANT} and " +
                "${DevelopmentHeaders.APP} headers any client sets, and serves a request without " +
                "${DevelopmentHeaders.USER} as the anonymous caller of tenant $tenant." +
                exposure(environment.getProperty(SERVER_ADDRESS))
        }
        return DevelopmentCallerResolver(tenant)
    }

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowHttpOptions(
        properties: WowProperties,
        environment: Environment,
        contracts: ObjectProvider<ContractDirectory>,
    ): WowHttpOptions {
        val strategy = ForwardHeadersEnvironmentPostProcessor.inEffect(environment)
        logger.info {
            "The public port reads the client's address with $strategy: " +
                "the gateway in front of it must overwrite X-Forwarded-For."
        }
        contracts.ifAvailable?.let { directory -> warnUndeclared(properties.http, directory) }
        return configured("wow.http") {
            WowHttpOptions(
                requestFacts = properties.http.requestFactNames(),
                errorStatuses = properties.http.errorStatuses(),
                manifestEndpoint = properties.http.manifest.enabled,
                openApiEndpoint = properties.http.openapi.enabled,
                clientFacts = properties.http.clientFacts.enabled,
                opsEndpoints = properties.http.ops.enabled,
            )
        }
    }

    /**
     * The error handling of the application's own routes: their failures answered as the
     * framework routes' problem+json, a failure of the application's own by its [ProblemMapper]s in their order, unless
     * `wow.http.global-errors.enabled` is off.
     */
    @Bean
    @ConditionalOnProperty(
        prefix = "${WowProperties.PREFIX}.http",
        name = ["global-errors.enabled"],
        havingValue = "true",
        matchIfMissing = true,
    )
    @InternalWowApi
    fun wowGlobalErrors(
        manifest: Manifest,
        options: WowHttpOptions,
        mappers: ObjectProvider<ProblemMapper>,
    ): GlobalErrors = GlobalErrors(manifest, options, mappers.orderedStream().toList())

    /**
     * The response masks of the state reads and the `events` model: the Manifest's sensitive fields, with
     * the application's [MaskStrategyResolver] for its custom strategies, as the snapshot queries mask them; a
     * schedule's command by its command type's schema, the peer contracts' for a command of another context. Each own
     * payload's masks are compiled as it is built ([PayloadMasks.requireCompiled]), so one no read could answer fails
     * the start.
     */
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowPayloadMasks(
        manifest: Manifest,
        contracts: ContractDirectory,
        strategies: ObjectProvider<MaskStrategyResolver>,
    ): PayloadMasks = PayloadMasks(
        manifest,
        strategies.getIfAvailable { MaskStrategyResolver.NONE },
        contracts.peers.map { it.manifest },
        // The masks of every own payload, compiled now with the application's strategies: a payload no read could
        // answer fails the start, read or published (#7725).
    ).also(PayloadMasks::requireCompiled)

    /**
     * The security schemes the caller resolver accepts ([WowOpenApiSecurity.of]), which `GET /wow/openapi` declares,
     * and springdoc's documents with it when the bridge is on: one document, the same schemes, with or without
     * springdoc (#7317). An application that authenticates otherwise gives its own bean.
     */
    @Bean
    @ConditionalOnMissingBean
    fun wowOpenApiSecurity(callers: CallerResolver): WowOpenApiSecurity = WowOpenApiSecurity.of(callers).also {
        if (it.schemes.isEmpty()) {
            logger.info {
                "The OpenAPI documents declare no security scheme for the caller resolver " +
                    "${callers.javaClass.name}: give a WowOpenApiSecurity bean to have a client send an identity."
            }
        }
    }

    /**
     * The public routes, served by the application's WebFlux server; the query routes when [QueryAutoConfiguration]
     * gives them; the service routes the modules' model providers bind, each handler's instance its
     * bean, every call asked of the application's [ServiceRouteAuthorizer]s, and the handlers' commands sent through
     * the node's [CommandClient]; a failure of the application's own answered by its [ProblemMapper]s in their order.
     */
    @Bean
    @InternalWowApi
    fun wowRouterFunction(
        manifest: Manifest,
        node: ServiceNode,
        reads: StateReads,
        callers: CallerResolver,
        options: WowHttpOptions,
        queries: ObjectProvider<HttpQueries>,
        masks: PayloadMasks,
        routes: RoutesScope,
        models: WowModels,
        dependencies: Dependencies,
        routeAuthorizers: ObjectProvider<ServiceRouteAuthorizer>,
        commands: ObjectProvider<CommandClient>,
        queryApi: ObjectProvider<NodeQueryApi>,
        mappers: ObjectProvider<ProblemMapper>,
        security: WowOpenApiSecurity,
    ): RouterFunction<ServerResponse> {
        manifest.refusedWithoutAuthorizer(node.gateway.decidesOperational)?.let { notice -> logger.info { notice } }
        return wowRoutes(
            manifest,
            node.gateway,
            reads,
            callers,
            options,
            queries.getIfAvailable { HttpQueries.NONE },
            masks,
            routes.scope,
            ServiceRoutes(
                handlers = models.providers.flatMap { it.routes(dependencies) },
                authorizers = routeAuthorizers.orderedStream().toList(),
                commands = commands.getIfAvailable(),
                queries = queryApi.getIfAvailable(),
            ),
            mappers.orderedStream().toList(),
            security.schemes,
            includeFallback = false,
        )
    }

    /**
     * The context 404 fallback routes ([wowFallbackRoutes]), registered as a [HandlerMapping] ordered after Spring
     * WebFlux's `RequestMappingHandlerMapping` (`0`) and before static resource handling: custom `@RestController` and
     * functional routes under a context path match first, while genuinely unmatched context paths still receive Wow's
     * 404 `application/problem+json` response and `PublicRequests` header checks, once their caller is
     * authenticated by the host's [CallerResolver], as on Wow's routes. Active only in a reactive web application, and
     * falls back to [ServerCodecConfigurer.create] when no [ServerCodecConfigurer] bean is present (for example in a
     * sliced context without `WebFluxAutoConfiguration`, #9221). It takes the CORS mappings and the API version strategy
     * WebFlux gives the mapping of Wow's routes, so that they act alike on a path that has a route and one that has none.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @InternalWowApi
    fun wowFallbackHandlerMapping(
        manifest: Manifest,
        options: WowHttpOptions,
        callers: CallerResolver,
        mappers: ObjectProvider<ProblemMapper>,
        codecConfigurer: ObjectProvider<ServerCodecConfigurer>,
        configurers: ObjectProvider<WebFluxConfigurer>,
        @Qualifier("webFluxApiVersionStrategy") versions: ObjectProvider<ApiVersionStrategy>,
    ): HandlerMapping {
        val fallback = wowFallbackRoutes(manifest, callers, options, mappers.orderedStream().toList())
        val cors = ConfiguredCors().also { registry ->
            configurers.orderedStream().forEach {
                it.addCorsMappings(
                    registry
                )
            }
        }
        val delegate = RouterFunctionMapping(fallback).apply {
            setMessageReaders(codecConfigurer.getIfAvailable { ServerCodecConfigurer.create() }.readers)
            setCorsConfigurations(cors.configurations())
            versions.ifAvailable?.let(::setApiVersionStrategy)
        }
        return object : HandlerMapping, Ordered {
            override fun getOrder(): Int = FALLBACK_HANDLER_ORDER
            override fun getHandler(exchange: ServerWebExchange): Mono<Any> = delegate.getHandler(exchange)
        }
    }

    /**
     * Resolves [me.ahoo.wow.api.caller.Caller] (`Caller`, `Caller?`, and `Optional<Caller>`) parameters on custom
     * WebFlux `@RestController` methods through the host's [CallerResolver], applying the public port's identity
     * guardrails ([CallerArgumentResolver]). Dependencies are resolved lazily through [ObjectProvider] so registering
     * this [WebFluxConfigurer] does not force eager initialization of [CallerResolver] or [WowHttpOptions] before
     * `BeanPostProcessor`s such as [wowPlatformRoles] run.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @InternalWowApi
    fun wowCallerWebFluxConfigurer(
        callers: ObjectProvider<CallerResolver>,
        options: ObjectProvider<WowHttpOptions>,
    ): WebFluxConfigurer = object : WebFluxConfigurer {
        override fun configureArgumentResolvers(configurer: ArgumentResolverConfigurer) {
            configurer.addCustomResolver(
                CallerArgumentResolver(
                    resolver = { callers.getObject() },
                    options = { options.getIfAvailable { WowHttpOptions() } },
                ),
            )
        }
    }

    /**
     * The operator's routes over the parked entries, when `wow.http.ops.enabled`: authenticated by the
     * application's [CallerResolver], each caller kept in its tenant, their actions authorized by its
     * [CommandAuthorizer]s, and refused when none of them decides operational commands.
     */
    @Bean
    @ConditionalOnProperty(prefix = "${WowProperties.PREFIX}.http.ops", name = ["enabled"], havingValue = "true")
    @InternalWowApi
    fun wowParkedRouterFunction(
        manifest: Manifest,
        node: ServiceNode,
        callers: CallerResolver,
        options: WowHttpOptions,
        authorizers: ObjectProvider<CommandAuthorizer>,
        mappers: ObjectProvider<ProblemMapper>,
    ): RouterFunction<ServerResponse> {
        val authorizer = authorizers.orderedStream().toList().takeIf { it.isNotEmpty() }?.let(CommandAuthorizer::allOf)
        if (authorizer?.decidesOperational != true) {
            logger.warn {
                "wow.http.ops.enabled, but no CommandAuthorizer decides Wow's operational commands: the operator's " +
                    "actions on parked entries are refused (403) until the application gives one " +
                    "(CommandAuthorizer.operational, or CoSec's with wow.cosec.authorizer.enabled)."
            }
        }
        val own = mappers.orderedStream().toList()
        return parkedRoutes(node.parked, manifest, authorizer, callers, options, own, node.schedules::jobScopeOf)
    }

    /**
     * The operator's drop of an aggregate type's unplanned query indexes, when `wow.http.ops.enabled` and the host
     * manages indexes under `auto` (a [QueryIndexDrops] bean): authenticated and authorized as the parked entries'
     * routes are. Where it does not, the route is not served, and answers as any route that is not.
     */
    @Bean
    @ConditionalOnProperty(prefix = "${WowProperties.PREFIX}.http.ops", name = ["enabled"], havingValue = "true")
    @InternalWowApi
    fun wowQueryIndexRouterFunction(
        manifest: Manifest,
        drops: ObjectProvider<QueryIndexDrops>,
        callers: CallerResolver,
        options: WowHttpOptions,
        authorizers: ObjectProvider<CommandAuthorizer>,
        mappers: ObjectProvider<ProblemMapper>,
    ): RouterFunction<ServerResponse> {
        val served = drops.ifAvailable ?: return RouterFunction { Mono.empty() }
        val authorizer = authorizers.orderedStream().toList().takeIf { it.isNotEmpty() }?.let(CommandAuthorizer::allOf)
        return queryIndexRoutes(served, manifest, authorizer, callers, options, mappers.orderedStream().toList())
    }

    /**
     * The operator's routes for immediately triggering `@OnSchedule` jobs and aggregate pending timers, when
     * `wow.http.ops.enabled`: authenticated and authorized as the parked entries' routes are.
     */
    @Bean
    @ConditionalOnProperty(prefix = "${WowProperties.PREFIX}.http.ops", name = ["enabled"], havingValue = "true")
    @InternalWowApi
    fun wowScheduleOpsRouterFunction(
        manifest: Manifest,
        node: ServiceNode,
        callers: CallerResolver,
        options: WowHttpOptions,
        authorizers: ObjectProvider<CommandAuthorizer>,
        mappers: ObjectProvider<ProblemMapper>,
    ): RouterFunction<ServerResponse> {
        val authorizer = authorizers.orderedStream().toList().takeIf { it.isNotEmpty() }?.let(CommandAuthorizer::allOf)
        return scheduleOpsRoutes(
            node.schedules,
            manifest,
            authorizer,
            callers,
            options,
            mappers.orderedStream().toList()
        )
    }

    /**
     * Holder for the direct Reactor Netty public command ingress fast path ([FastCommandHolder]): registered without
     * eager dependencies so `NettyReactiveWebServerFactory` can mount [wowFastCommandRouteProvider] during
     * `onRefresh()` before singleton initialization finishes.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @ConditionalOnClass(NettyRouteProvider::class)
    @InternalWowApi
    fun wowFastCommandHolder(): FastCommandHolder = FastCommandHolder()

    /**
     * Mounts the direct Reactor Netty public command ingress route ahead of WebFlux's `ReactorHttpHandlerAdapter`.
     * Stays a no-op until [wowFastCommandActivation] publishes an active handler after passing the Startup Safety Guard.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @ConditionalOnClass(NettyRouteProvider::class)
    @InternalWowApi
    fun wowFastCommandRouteProvider(holder: FastCommandHolder): NettyRouteProvider =
        NettyRouteProvider { routes -> routes.route(holder::matches, holder::handle) }

    /**
     * Evaluates the Startup Safety Guard once all singletons and `BeanPostProcessor`s have initialized and activates
     * the direct Reactor Netty public command ingress handler on [holder] when safe.
     */
    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
    @ConditionalOnClass(NettyRouteProvider::class)
    @InternalWowApi
    fun wowFastCommandActivation(
        properties: WowProperties,
        holder: FastCommandHolder,
        beanFactory: ListableBeanFactory,
        environment: Environment,
        manifest: Manifest,
        node: ServiceNode,
        callers: CallerResolver,
        options: WowHttpOptions,
        routes: RoutesScope,
        mappers: ObjectProvider<ProblemMapper>,
        codecConfigurer: ObjectProvider<ServerCodecConfigurer>,
    ): SmartInitializingSingleton = FastCommandActivation(
        holder = holder,
        beanFactory = beanFactory,
        environment = environment,
        manifest = manifest,
        gateway = node.gateway,
        callerResolver = callers,
        options = options,
        scope = routes.scope,
        mappers = mappers,
        codecConfigurer = codecConfigurer,
        enabled = properties.http.directIngress.enabled,
    )

    internal companion object {
        /**
         * Unites every [PlatformRoles] bean, each service's declaration and an integration's, into the edge's options
         * ([WowHttpOptions.platformRoles]), whoever defines them, beside the roles the options were built with: a
         * caller of another tenant than the platform's that holds one is refused on every route (#7346). The beans'
         * roles are the set the node's intake takes too ([platformRolesOf], #7786); the options' own are the edge's
         * alone.
         */
        @Bean
        @JvmStatic
        @InternalWowApi
        fun wowPlatformRoles(roles: ObjectProvider<PlatformRoles>): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
                if (bean !is WowHttpOptions) {
                    return bean
                }
                return bean.copyWith(platformRoles = bean.platformRoles + platformRolesOf(roles))
            }
        }

        /** Spring Boot's key of the public server's request line limit, and its default: Reactor Netty's. */
        const val MAX_INITIAL_LINE_LENGTH: String = "server.netty.max-initial-line-length"
        private val DEFAULT_MAX_INITIAL_LINE_LENGTH: DataSize =
            DataSize.ofBytes(HttpDecoderSpec.DEFAULT_MAX_INITIAL_LINE_LENGTH.toLong())

        /** Spring Boot's key of the public server's header block limit, and its default. */
        const val MAX_HEADER_SIZE: String = "server.max-http-request-header-size"
        private val DEFAULT_MAX_HEADER_SIZE: DataSize = DataSize.ofKilobytes(8)

        /**
         * The public server's limits as its refusals name them ([ServerRefusals.Limits]): the request line's as the
         * environment sets its key; the header block's as the server is built with it, from the bound [server]
         * properties, which another configuration may set after binding (CoSec's gateway mode derives 16 KB there,
         * `IDN-43`), and from the environment's key only on a host without them.
         */
        internal fun limitsOf(environment: Environment, server: ServerProperties?): ServerRefusals.Limits {
            val binder = Binder.get(environment)
            fun bound(key: String, default: DataSize): DataSize =
                binder.bind(key, DataSize::class.java).orElse(null) ?: default
            fun named(key: String, size: DataSize): String = "${size.toBytes()} bytes ($key)"
            val headers: DataSize = if (server != null) {
                server.maxHttpRequestHeaderSize
            } else {
                bound(MAX_HEADER_SIZE, DEFAULT_MAX_HEADER_SIZE)
            }
            val requestLine = bound(MAX_INITIAL_LINE_LENGTH, DEFAULT_MAX_INITIAL_LINE_LENGTH)
            return ServerRefusals.Limits(named(MAX_INITIAL_LINE_LENGTH, requestLine), named(MAX_HEADER_SIZE, headers))
        }

        /**
         * The operational commands ([SystemCommandGroups.OPERATIONAL]) the Manifest routes, by their names: a context's
         * jobs and an aggregate type's snapshot rebuild, which the public port refuses unless an authorizer decides them.
         */
        internal fun Manifest.operationalCommands(): Set<String> = contexts.flatMap { context ->
            context.commands + context.aggregates.flatMap { it.commands }
        }.map { it.name }.filter { it in SystemCommandGroups.OPERATIONAL }.toSortedSet()

        /**
         * The startup notice of a public port that refuses the operational commands the Manifest routes, for want of an
         * authorizer that decides them; null when one of the node's authorizers [decides] them or it routes none.
         */
        internal fun Manifest.refusedWithoutAuthorizer(decides: Boolean): String? {
            val operational = operationalCommands().takeUnless { decides || it.isEmpty() } ?: return null
            return "No CommandAuthorizer decides Wow's operational commands: the public port refuses " +
                "$operational with 403 until the application gives one (CommandAuthorizer.operational, or CoSec's " +
                "with wow.cosec.authorizer.enabled), and so does the internal port to a caller's request made through " +
                "a call; the jobs, the sagas and a service's own calls send them as before."
        }

        /** The error codes [contracts] declare: each Manifest's framework table and its contexts' tables. */
        internal fun declaredErrorCodes(contracts: ContractDirectory): Set<String> =
            contracts.fragments.flatMapTo(HashSet()) { fragment ->
                fragment.manifest.errors.map { it.code } +
                    fragment.manifest.contexts.flatMap { context -> context.errors.map { it.code } }
            }

        /**
         * One warning for each code of `wow.http.errors` outside `wow.` that [contracts] do not declare: a mistyped
         * code's status is never used, but a code may be right that no Manifest declares.
         */
        internal fun warnUndeclared(http: HttpProperties, contracts: ContractDirectory) {
            http.undeclaredErrorCodes(declaredErrorCodes(contracts)).forEach { code ->
                logger.warn {
                    "wow.http.errors.[$code] names a code that neither this service's Manifest nor a peer contract on " +
                        "the class path declares: if it is mistyped, its status is never used. It may still be " +
                        "right: a domain rejection's code that no @ErrorCode declares, a ProblemMapper's, or a peer's " +
                        "whose contract is not on the class path."
                }
            }
        }

        /** Spring Boot's key of the address the public server binds. */
        private const val SERVER_ADDRESS = "server.address"

        /** After WebFlux's `RequestMappingHandlerMapping` (`0`) and before static resource handling. */
        private const val FALLBACK_HANDLER_ORDER = 1

        /**
         * What a development node's startup line adds about where its public port listens, at [address]
         * (`server.address`, null when not set): which address other machines reach it at, so a developer on a shared
         * network reads that any of them names its caller; nothing when it listens on the loopback interface alone.
         */
        internal fun exposure(address: String?): String {
            val bound = address?.takeIf { it.isNotBlank() }
            if (bound != null && isLoopback(bound)) {
                return ""
            }
            val where = bound ?: "every interface ($SERVER_ADDRESS is not set)"
            return " The public port listens on $where: any machine that reaches it names its caller; set " +
                "$SERVER_ADDRESS=127.0.0.1 to keep it to this one."
        }

        private fun isLoopback(host: String): Boolean = try {
            InetAddress.getByName(host).isLoopbackAddress
        } catch (_: UnknownHostException) {
            false
        }

        /** The host's log category: the lines that moved here from [WowAutoConfiguration] keep it. */
        private val logger = KotlinLogging.logger(WowAutoConfiguration::class.java.name)
    }
}

/** The CORS mappings the application's `WebFluxConfigurer`s add, as WebFlux reads them for its own handler mappings. */
private class ConfiguredCors : CorsRegistry() {
    fun configurations(): Map<String, CorsConfiguration> = corsConfigurations
}
