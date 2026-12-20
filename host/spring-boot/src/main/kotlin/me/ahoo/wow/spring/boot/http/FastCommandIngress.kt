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
import io.micrometer.observation.ObservationRegistry
import kotlinx.coroutines.CoroutineScope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.command.FastCommandHandler
import me.ahoo.wow.http.problem.GlobalErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.spring.boot.openapi.WowOpenApiSecurity
import me.ahoo.wow.spring.boot.security.DecoratingCallerResolver
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import org.springframework.beans.factory.BeanFactoryUtils
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties
import org.springframework.core.codec.ByteArrayDecoder
import org.springframework.core.env.Environment
import org.springframework.http.codec.DecoderHttpMessageReader
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.util.ClassUtils
import org.springframework.util.ReflectionUtils
import org.springframework.web.reactive.DispatcherHandler
import org.springframework.web.reactive.HandlerAdapter
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.reactive.HandlerResultHandler
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping
import org.springframework.web.reactive.handler.AbstractHandlerMapping
import org.springframework.web.server.WebExceptionHandler
import org.springframework.web.server.WebFilter
import org.springframework.web.server.adapter.HttpWebHandlerAdapter
import org.springframework.web.server.handler.ExceptionHandlingWebHandler
import org.springframework.web.server.handler.FilteringWebHandler
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerRequest
import reactor.netty.http.server.HttpServerResponse
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders

/**
 * Indirection holder published to Reactor Netty via `NettyRouteProvider` before singleton initialization completes.
 * [FastCommandActivation] populates [active] once every singleton and `BeanPostProcessor` is ready and the Startup
 * Safety Guard passes; otherwise [active] stays null so all requests flow through WebFlux untouched.
 */
internal class FastCommandHolder {
    @Volatile
    var active: FastCommandHandler? = null

    @Volatile
    var fallback: ((HttpServerRequest, HttpServerResponse) -> Mono<Void>)? = null

    fun matches(request: HttpServerRequest): Boolean = active?.matches(request) == true

    fun handle(request: HttpServerRequest, response: HttpServerResponse): Mono<Void> {
        val handler = active
        if (handler != null) {
            return handler.handle(request, response)
        }
        return fallback?.invoke(request, response) ?: Mono.empty()
    }
}

/**
 * What WebFlux built to answer a request with, read from the server's own [HttpHandler]: the [filters] and
 * [exceptionHandlers] it runs and the handler mappings its [dispatcher] asks, in its order, as instances, however each
 * came to it (a bean of any scope or of a parent context, a `FactoryBean`'s, one a `WebHttpHandlerBuilderCustomizer`
 * added).
 */
private class BuiltChain(
    val adapter: HttpWebHandlerAdapter,
    val filters: List<WebFilter>,
    val exceptionHandlers: List<WebExceptionHandler>,
    val dispatcher: DispatcherHandler,
) {
    companion object {
        /**
         * The chain [handler] is when every part of it is WebFlux's own: the adapter, its exception handling, its
         * filtering and the dispatcher of the handler mappings, each by its exact class; null when any other handler
         * stands among them, which the direct ingress would go around.
         */
        fun of(handler: HttpHandler): BuiltChain? {
            val adapter = (handler as? HttpWebHandlerAdapter)?.takeIf { it.isExactly<HttpWebHandlerAdapter>() }
            val handling = (adapter?.delegate as? ExceptionHandlingWebHandler)
                ?.takeIf { it.isExactly<ExceptionHandlingWebHandler>() }
            val filtering = (handling?.delegate as? FilteringWebHandler)?.takeIf { it.isExactly<FilteringWebHandler>() }
            val dispatcher = (filtering?.delegate as? DispatcherHandler)?.takeIf { it.isExactly<DispatcherHandler>() }
                ?: return null
            return BuiltChain(adapter, filtering.filters, handling.exceptionHandlers, dispatcher)
        }

        private inline fun <reified T : Any> Any.isExactly(): Boolean = javaClass == T::class.java
    }
}

/**
 * Evaluates the Startup Safety Guard once all singletons are instantiated (after `BeanPostProcessor`s such as
 * `wowPlatformRoles` and before `WebServerStartStopLifecycle` binds the Netty socket) and activates
 * [FastCommandHandler] on [holder] when safe.
 *
 * The direct ingress goes around WebFlux, so it is on only when nothing but what Wow knows acts on a command of its
 * routes there. The guard judges what was built ([BuiltChain]): the server's handler and its layers, each filter and
 * exception handler, each handler mapping the dispatcher asks before the one that serves Wow's routes, and that one
 * itself. What the dispatcher does not show it reads as the beans it takes them from, of any scope and of a parent
 * context too: handler adapters, result handlers and router functions. [enabled] (`wow.http.direct-ingress.enabled`)
 * turns it off.
 */
internal class FastCommandActivation(
    private val holder: FastCommandHolder,
    private val beanFactory: ListableBeanFactory,
    private val environment: Environment,
    private val manifest: Manifest,
    private val gateway: CommandGateway,
    private val callerResolver: CallerResolver,
    private val options: WowHttpOptions,
    private val scope: CoroutineScope,
    private val mappers: ObjectProvider<ProblemMapper>,
    private val codecConfigurer: ObjectProvider<ServerCodecConfigurer>,
    private val enabled: Boolean = true,
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        val forwardedNames = LinkedHashSet<String>()
        var httpHandler: HttpHandler? = null
        // The handler is read last: reading it builds it, which nothing else did yet in a lazy context.
        val refusal = checkSwitch()
            ?: checkCallerResolver()
            ?: checkBasePath()
            ?: checkHandlerDecorators()
            ?: checkObservationRegistry()
            ?: checkRouters()
            ?: checkDispatch()
            ?: checkBuiltChain(
                beanFactory.getBeanProvider(HttpHandler::class.java).ifUnique.also { httpHandler = it },
                forwardedNames,
            )

        if (refusal != null) {
            holder.active = null
            logger.info { "Direct Reactor Netty public command ingress disabled: $refusal" }
            return
        }

        val maxInMemorySize = resolveMaxInMemorySize(codecConfigurer.ifAvailable, environment)
        val forwardedList = forwardedNames.toList()
        val adapter = ReactorHttpHandlerAdapter(checkNotNull(httpHandler) { "The guard passes no chain without one." })
        val fallback: (HttpServerRequest, HttpServerResponse) -> Mono<Void> = { req, res -> adapter.apply(req, res) }
        holder.fallback = fallback
        holder.active = FastCommandHandler(
            manifest = manifest,
            gateway = gateway,
            callerResolver = callerResolver,
            options = options,
            scope = scope,
            mappers = mappers.orderedStream().toList(),
            maxInMemorySize = maxInMemorySize,
            directCaller = directCallerOf(callerResolver),
            contextContributor = forwardedHeadersContributor(forwardedList),
            onExchangeRequired = {
                if (holder.active != null) {
                    holder.active = null
                    logger.warn {
                        "Direct Reactor Netty public command ingress disabled at runtime: CallerResolver " +
                            "${callerResolver.javaClass.name} requires WebFlux ServerWebExchange; falling back to WebFlux."
                    }
                }
            },
            fallback = fallback,
        )
        logger.info {
            "Direct Reactor Netty public command ingress enabled (maxInMemorySize=$maxInMemorySize, " +
                "callerResolver=${callerResolver.javaClass.name}, forwardedHeaders=${forwardedList.size})."
        }
    }

    private fun checkSwitch(): String? = if (enabled) null else "$SWITCH is false"

    private fun checkBuiltChain(handler: HttpHandler?, forwardedNames: MutableSet<String>): String? {
        if (handler == null) {
            return "the context has no HttpHandler bean, or several"
        }
        val chain = BuiltChain.of(handler)
            ?: return "a handler that is not WebFlux's own is in the HttpHandler (${handler.javaClass.name})"
        return checkFilters(chain.filters, forwardedNames)
            ?: checkExceptionHandlers(chain.exceptionHandlers)
            ?: chain.adapter.forwardedHeaderTransformer?.let {
                "a ForwardedHeaderTransformer (${it.javaClass.name}) is present"
            }
            ?: checkObservation(chain.adapter)
            ?: checkMappings(chain.dispatcher)
    }

    /** One the builder was given, which no bean here may be: a parent context's, a customizer's. */
    private fun checkObservation(adapter: HttpWebHandlerAdapter): String? =
        if (ClassUtils.isPresent(OBSERVATION_REGISTRY_CLASS, beanFactory.javaClass.classLoader)) {
            ObservationGuard.registryOf(
                adapter
            )?.let { "active ObservationRegistry (${it.javaClass.name}) is built in" }
        } else {
            null
        }

    /** The mapping that serves Wow's routes is WebFlux's own, and the dispatcher asks no unknown one before it. */
    private fun checkMappings(dispatcher: DispatcherHandler): String? {
        val mappings = dispatcher.handlerMappings.orEmpty()
        val routes = ROUTER_FUNCTION_MAPPING.takeIf(beanFactory::containsBean)?.let(beanFactory::getBean)
        val position = mappings.indexOfFirst { it === routes }
        if (position < 0 || routes !is RouterFunctionMapping || routes.javaClass != RouterFunctionMapping::class.java) {
            return "WebFlux's own $ROUTER_FUNCTION_MAPPING does not serve the routes"
        }
        mappings.subList(0, position).firstOrNull { !isSafePrecedingHandlerMapping(it) }?.let {
            return "a HandlerMapping (${it.javaClass.name}) precedes $ROUTER_FUNCTION_MAPPING"
        }
        return when {
            hasCorsConfiguration(routes) -> "$ROUTER_FUNCTION_MAPPING has CORS configuration"
            routes.apiVersionStrategy != null -> "$ROUTER_FUNCTION_MAPPING has an API version strategy"
            else -> null
        }
    }

    private fun checkFilters(filters: List<WebFilter>, forwardedNames: MutableSet<String>): String? {
        for (filter in filters) {
            if (filter !is ForwardedHeadersFilter) {
                return "a custom WebFilter (${filter.javaClass.name}) is present"
            }
            filter.names.map(String::trim).filterTo(forwardedNames) { it.isNotEmpty() }
        }
        return null
    }

    private fun checkExceptionHandlers(handlers: List<WebExceptionHandler>): String? {
        for (handler in handlers) {
            val allowed = handler is GlobalErrors || handler.javaClass.name in ALLOWED_EXCEPTION_HANDLERS
            if (!allowed) {
                return "a custom WebExceptionHandler (${handler.javaClass.name}) is present"
            }
        }
        return null
    }

    private fun checkHandlerDecorators(): String? {
        val decorators = BeanFactoryUtils.beanNamesForTypeIncludingAncestors(
            beanFactory,
            HttpHandlerDecoratorFactory::class.java,
        )
        return if (decorators.isEmpty()) {
            null
        } else {
            "HttpHandlerDecoratorFactory bean(s) present: ${decorators.joinToString()}"
        }
    }

    private fun checkObservationRegistry(): String? {
        if (!ClassUtils.isPresent(OBSERVATION_REGISTRY_CLASS, beanFactory.javaClass.classLoader)) {
            return null
        }
        val registry = ObservationGuard.activeRegistry(beanFactory) ?: return null
        return "active ObservationRegistry (${registry.javaClass.name}) is present"
    }

    private fun checkBasePath(): String? {
        val envBasePath = environment.getProperty(WEBFLUX_BASE_PATH)
        if (!envBasePath.isNullOrBlank()) {
            return "$WEBFLUX_BASE_PATH='$envBasePath' is configured"
        }
        val propsBasePath = beanFactory.getBeanProvider(WebFluxProperties::class.java).ifAvailable?.basePath
        if (!propsBasePath.isNullOrBlank()) {
            return "$WEBFLUX_BASE_PATH='$propsBasePath' is configured"
        }
        return null
    }

    private fun checkRouters(): String? =
        BeanFactoryUtils.beanNamesForTypeIncludingAncestors(beanFactory, RouterFunction::class.java)
            .firstOrNull { it !in ALLOWED_ROUTER_BEANS }
            ?.let { "custom RouterFunction bean '$it' is present" }

    /** One of WebFlux's own classes, and no proxy of it, which an aspect acts through. */
    private fun Any.isWebFluxOwn(): Boolean =
        javaClass.name.startsWith(WEBFLUX_PACKAGE) && ClassUtils.CGLIB_CLASS_SEPARATOR !in javaClass.name

    /** What the dispatcher runs a route's handler and writes its answer with, which it shows to no one. */
    private fun checkDispatch(): String? =
        listOf(HandlerAdapter::class.java, HandlerResultHandler::class.java).firstNotNullOfOrNull { type ->
            BeanFactoryUtils.beansOfTypeIncludingAncestors(beanFactory, type, true, false).values
                .firstOrNull { !it.isWebFluxOwn() }
                ?.let { "a custom ${type.simpleName} (${it.javaClass.name}) is present" }
        }

    private fun isSafePrecedingHandlerMapping(mapping: HandlerMapping): Boolean {
        val className = mapping.javaClass.name
        if (className == ADDITIONAL_HEALTH_MAPPING) {
            return true
        }
        if (className in ACTUATOR_BASE_PATH_MAPPINGS) {
            val basePath = environment.getProperty(ACTUATOR_BASE_PATH)?.trim().orEmpty()
                .ifEmpty { DEFAULT_ACTUATOR_BASE_PATH }
            val normalized = basePath.trimStart('/')
            if (normalized.isEmpty()) return false
            val firstSegment = normalized.substringBefore('/')
            return manifest.contexts.none { it.name == firstSegment }
        }
        return false
    }

    private fun checkCallerResolver(): String? {
        if (isCoSecResolver(callerResolver)) {
            return "CoSecCallerResolver is active"
        }
        return null
    }

    internal companion object {
        private const val SWITCH = "wow.http.direct-ingress.enabled"
        private const val WEBFLUX_BASE_PATH = "spring.webflux.base-path"
        private const val ACTUATOR_BASE_PATH = "management.endpoints.web.base-path"
        private const val DEFAULT_ACTUATOR_BASE_PATH = "/actuator"
        private const val ROUTER_FUNCTION_MAPPING = "routerFunctionMapping"
        private const val WEBFLUX_PACKAGE = "org.springframework.web.reactive."
        private const val OBSERVATION_REGISTRY_CLASS = "io.micrometer.observation.ObservationRegistry"
        private const val ADDITIONAL_HEALTH_MAPPING =
            "org.springframework.boot.webflux.actuate.endpoint.web.AdditionalHealthEndpointPathsWebFluxHandlerMapping"

        private val ACTUATOR_BASE_PATH_MAPPINGS = setOf(
            "org.springframework.boot.webflux.actuate.endpoint.web.WebFluxEndpointHandlerMapping",
            "org.springframework.boot.webflux.actuate.endpoint.web.ControllerEndpointHandlerMapping",
        )

        private val ALLOWED_EXCEPTION_HANDLERS = setOf(
            "org.springframework.web.server.handler.ResponseStatusExceptionHandler",
            "org.springframework.web.reactive.handler.WebFluxResponseStatusExceptionHandler",
            // WebFlux's own, which marks where an error passed through.
            "org.springframework.web.server.handler.ExceptionHandlingWebHandler\$CheckpointInsertingHandler",
            "org.springframework.boot.webflux.autoconfigure.error.DefaultErrorWebExceptionHandler",
            "org.springframework.boot.autoconfigure.web.reactive.error.DefaultErrorWebExceptionHandler",
            "org.springframework.boot.webflux.autoconfigure.ProblemDetailsExceptionHandler",
            "org.springframework.boot.autoconfigure.web.reactive.ProblemDetailsExceptionHandler",
        )

        private val ALLOWED_ROUTER_BEANS = setOf(
            "wowRouterFunction",
            "wowSubscriptionsRouterFunction",
            "wowParkedRouterFunction",
            "wowQueryIndexRouterFunction",
            "wowScheduleOpsRouterFunction",
            "wowDatasetBffRoutes",
            "wowDatasetBffRouterFunction",
            "welcomePageRouterFunction",
        )

        private val logger = KotlinLogging.logger {}

        internal fun hasCorsConfiguration(mapping: AbstractHandlerMapping): Boolean {
            val method = ReflectionUtils.findMethod(
                AbstractHandlerMapping::class.java,
                "hasCorsConfigurationSource",
                Any::class.java,
            ) ?: return true
            ReflectionUtils.makeAccessible(method)
            return method.invoke(mapping, Unit) == true
        }

        internal fun isCoSecResolver(resolver: CallerResolver): Boolean {
            var current: CallerResolver? = resolver
            val seen = HashSet<CallerResolver>()
            while (current != null && seen.add(current)) {
                if (current.javaClass.name == WowOpenApiSecurity.COSEC_CALLER_RESOLVER) {
                    return true
                }
                current = (current as? DecoratingCallerResolver)?.decorated
            }
            return false
        }

        internal fun directCallerOf(resolver: CallerResolver): ((NettyHttpHeaders) -> Caller?)? = when (resolver) {
            is DevelopmentCallerResolver -> { headers ->
                resolver.resolveDirect { headers.get(it) }
            }
            is SignedInCallerResolver -> {
                val inner = directCallerOf(resolver.decorated)
                if (inner != null) {
                    { headers -> inner(headers)?.takeIf { it.subject != null } }
                } else {
                    null
                }
            }
            else -> null
        }

        internal fun forwardedHeadersContributor(names: List<String>): (NettyHttpHeaders) -> CoroutineContext {
            if (names.isEmpty()) {
                return { EmptyCoroutineContext }
            }
            return { headers ->
                var forwarded: LinkedHashMap<String, String>? = null
                for (i in names.indices) {
                    val name = names[i]
                    val value = headers.get(name) ?: continue
                    val target = forwarded ?: LinkedHashMap<String, String>(names.size)
                    forwarded = target
                    target[name] = value
                }
                val result = forwarded
                if (result == null) EmptyCoroutineContext else ForwardedHeaders(result)
            }
        }

        internal fun resolveMaxInMemorySize(
            codecConfigurer: ServerCodecConfigurer?,
            environment: Environment,
        ): Int {
            if (codecConfigurer != null) {
                for (reader in codecConfigurer.readers) {
                    if (reader is DecoderHttpMessageReader<*>) {
                        val decoder = reader.decoder
                        if (decoder is ByteArrayDecoder) {
                            return decoder.maxInMemorySize
                        }
                    }
                }
            }
            return NodeInternalPort.publicCodecLimit(environment)
        }
    }
}

/** Isolates the optional `io.micrometer.observation.ObservationRegistry` class reference from [FastCommandActivation]. */
private object ObservationGuard {
    fun activeRegistry(beanFactory: ListableBeanFactory): ObservationRegistry? =
        beanFactory.getBeansOfType(ObservationRegistry::class.java, false, false)
            .values
            .firstOrNull { it !== ObservationRegistry.NOOP }

    /** The registry [adapter] observes each request with; null for none. */
    fun registryOf(adapter: HttpWebHandlerAdapter): ObservationRegistry? =
        adapter.observationRegistry?.takeIf { it !== ObservationRegistry.NOOP }
}
