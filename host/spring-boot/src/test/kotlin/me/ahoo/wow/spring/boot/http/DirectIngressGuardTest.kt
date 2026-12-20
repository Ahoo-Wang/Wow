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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spring.boot.Answer
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.NO_DEVELOPMENT
import me.ahoo.wow.spring.boot.answer
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.FactoryBean
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.webflux.autoconfigure.WebHttpHandlerBuilderCustomizer
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Scope
import org.springframework.core.Ordered
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.HandlerAdapter
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.reactive.HandlerResult
import org.springframework.web.reactive.HandlerResultHandler
import org.springframework.web.reactive.config.ApiVersionConfigurer
import org.springframework.web.reactive.config.WebFluxConfigurer
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.support.HandlerFunctionAdapter
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping
import org.springframework.web.reactive.function.server.support.ServerResponseResultHandler
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import org.springframework.web.server.WebHandler
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import org.springframework.web.server.handler.ResponseStatusExceptionHandler
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * The direct path of the public port's commands is taken only where nothing of the application's own acts on a command
 * through WebFlux, however it came there: each row is a part that marks every answer it sees, and a command's answer
 * carries the mark.
 */
class DirectIngressGuardTest {
    private fun Host.isDirect(): Boolean = context.getBean(FastCommandHolder::class.java).active != null

    private fun Host.command(): Answer = post("/bank/account/open-account", """{"owner":"seen"}""")

    @Test
    fun `a part of the application's own that acts on a command keeps every command on WebFlux`() {
        listOf(
            CustomizerFilter::class.java,
            PrototypeFilter::class.java,
            FactoryFilter::class.java,
            OwnHttpHandler::class.java,
            WrappedDispatcher::class.java,
            WrappedRouterMapping::class.java,
            RouterMappingInFront::class.java,
            PrototypeMappingInFront::class.java,
            OwnHandlerAdapter::class.java,
            OwnResultHandler::class.java,
        ).forEach { config ->
            startHost(sources = listOf(HostTestApp::class.java, config)).use { host ->
                host.isDirect().assert().describedAs(config.simpleName).isFalse()
                host.command().headers.getFirst(SEEN).assert().describedAs(config.simpleName).isEqualTo("yes")
            }
        }
    }

    @Test
    fun `what a parent context has acts on every command too`() {
        startHost(parent = PrototypeFilter::class.java).use { host ->
            host.isDirect().assert().isFalse()
            host.command().headers.getFirst(SEEN).assert().isEqualTo("yes")
        }
        startHost(parent = PrototypeMappingInFront::class.java).use { host ->
            host.isDirect().assert().isFalse()
            host.command().headers.getFirst(SEEN).assert().isEqualTo("yes")
        }
        startHost(parent = ParentRouter::class.java).use { host -> host.isDirect().assert().isFalse() }
        startHost(parent = Nothing::class.java).use { host -> host.isDirect().assert().isTrue() }
    }

    @Test
    fun `an exception handler or an observation registry a customizer gives, and an API version, are seen`() {
        listOf(
            CustomizerExceptionHandler::class.java,
            OwnStatusHandler::class.java,
            CustomizerObservation::class.java,
        ).forEach { config ->
            startHost(sources = listOf(HostTestApp::class.java, config)).use { host ->
                host.isDirect().assert().describedAs(config.simpleName).isFalse()
                host.command().status.assert().describedAs(config.simpleName).isEqualTo(200)
            }
        }
        startHost(sources = listOf(HostTestApp::class.java, VersionRequired::class.java)).use { host ->
            host.isDirect().assert().isFalse()
            // The version the application requires of every request, a command among them.
            host.command().status.assert().isEqualTo(400)
        }
    }

    @Test
    fun `a host turns the direct path off by its key`() {
        startHost().use { host -> host.isDirect().assert().isTrue() }
        startHost("wow.http.direct-ingress.enabled" to "false").use { host ->
            host.isDirect().assert().isFalse()
            host.command().status.assert().isEqualTo(200)
        }
    }

    /**
     * A management server of its own serves the application's routes too, through a chain of its own that the guard does
     * not judge, so it must not take the direct path. The caller resolver tells the two ways apart: it turns the direct
     * one off as that reaches it.
     */
    @Test
    fun `a command sent to a separate management port goes through WebFlux`() {
        startHost(
            NO_DEVELOPMENT,
            "wow.backend" to "memory",
            "management.server.port" to "0",
            "management.server.address" to "127.0.0.1",
            sources = listOf(HostTestApp::class.java, FastCommandIngressTest.ExchangeRequiringCallers::class.java),
        ).use { host ->
            val management = host.context.environment.getRequiredProperty("local.management.port").toInt()
            management.assert().isNotEqualTo(host.publicPort)
            val command = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:$management")
                .responseTimeout(Duration.ofSeconds(30)).build()
                .post().uri("/bank/account/open-account").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"owner":"seen"}""").answer()
            command.status.assert().isEqualTo(200)
            host.isDirect().assert().isTrue()

            host.command().status.assert().isEqualTo(200)
            host.isDirect().assert().isFalse()
        }
    }

    /** A configuration that gives nothing. */
    @Configuration(proxyBeanMethods = false)
    class Nothing

    /** Marks each answer it sees. */
    private class SeenFilter : WebFilter {
        override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
            exchange.response.headers.set(SEEN, "yes")
            return chain.filter(exchange)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomizerFilter {
        @Bean
        fun filterCustomizer() = WebHttpHandlerBuilderCustomizer { it.filters { filters -> filters.add(SeenFilter()) } }
    }

    @Configuration(proxyBeanMethods = false)
    class PrototypeFilter {
        @Bean
        @Scope("prototype")
        fun prototypeFilter(): WebFilter = SeenFilter()
    }

    @Configuration(proxyBeanMethods = false)
    class FactoryFilter {
        @Bean
        fun factoryFilter(): FactoryBean<WebFilter> = object : FactoryBean<WebFilter> {
            override fun getObject(): WebFilter = SeenFilter()
            override fun getObjectType(): Class<*> = WebFilter::class.java
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnHttpHandler {
        @Bean
        fun ownHttpHandler(context: ApplicationContext): HttpHandler {
            val built = WebHttpHandlerBuilder.applicationContext(context).build()
            return HttpHandler { request, response ->
                response.headers.set(SEEN, "yes")
                built.handle(request, response)
            }
        }
    }

    /** Puts a handler of its own around a bean of WebFlux's, the innermost layer of the chain or the routes' mapping. */
    private class Wrapping(private val name: String, private val wrap: (Any) -> Any) : BeanPostProcessor {
        override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
            if (beanName == name) wrap(bean) else bean
    }

    @Configuration(proxyBeanMethods = false)
    class WrappedDispatcher {
        @Bean
        fun wrappingDispatcher(): BeanPostProcessor = Wrapping("webHandler") { own ->
            WebHandler { exchange ->
                exchange.response.headers.set(SEEN, "yes")
                (own as WebHandler).handle(exchange)
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class WrappedRouterMapping {
        @Bean
        fun wrappingMapping(): BeanPostProcessor = Wrapping("routerFunctionMapping") { own ->
            object : HandlerMapping, Ordered {
                override fun getOrder(): Int = (own as Ordered).order
                override fun getHandler(exchange: ServerWebExchange): Mono<Any> {
                    exchange.response.headers.set(SEEN, "yes")
                    return (own as HandlerMapping).getHandler(exchange)
                }
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class RouterMappingInFront {
        /** Serves every request in front of the routes. */
        @Bean
        fun gate(): RouterFunctionMapping = RouterFunctionMapping(
            RouterFunctions.route({ true }) { ServerResponse.ok().header(SEEN, "yes").build() },
        ).apply { order = -10 }
    }

    @Configuration(proxyBeanMethods = false)
    class PrototypeMappingInFront {
        /** Sees every request and serves none. */
        @Bean
        @Scope("prototype")
        fun watcher(): HandlerMapping = object : HandlerMapping, Ordered {
            override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE
            override fun getHandler(exchange: ServerWebExchange): Mono<Any> {
                exchange.response.headers.set(SEEN, "yes")
                return Mono.empty()
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnHandlerAdapter {
        @Bean
        fun checkingAdapter(): HandlerAdapter = object : HandlerAdapter, Ordered {
            private val own = HandlerFunctionAdapter()
            override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE
            override fun supports(handler: Any): Boolean = handler is HandlerFunction<*>
            override fun handle(exchange: ServerWebExchange, handler: Any): Mono<HandlerResult> {
                exchange.response.headers.set(SEEN, "yes")
                return own.handle(exchange, handler)
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnResultHandler {
        @Bean
        fun markingResults(own: ServerResponseResultHandler): HandlerResultHandler =
            object : HandlerResultHandler, Ordered {
                override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE
                override fun supports(result: HandlerResult): Boolean = own.supports(result)
                override fun handleResult(exchange: ServerWebExchange, result: HandlerResult): Mono<Void> {
                    exchange.response.headers.set(SEEN, "yes")
                    return own.handleResult(exchange, result)
                }
            }
    }

    @Configuration(proxyBeanMethods = false)
    class ParentRouter {
        @Bean
        fun parentRoutes() = RouterFunctions.route({ false }) { ServerResponse.ok().build() }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomizerExceptionHandler {
        @Bean
        fun handlerCustomizer() = WebHttpHandlerBuilderCustomizer { builder ->
            builder.exceptionHandlers { handlers -> handlers.add { _, failure -> Mono.error(failure) } }
        }
    }

    /** An application's subclass of WebFlux's own. */
    @Configuration(proxyBeanMethods = false)
    class OwnStatusHandler {
        @Bean
        fun statusHandler(): WebExceptionHandler = object : ResponseStatusExceptionHandler() {}
    }

    @Configuration(proxyBeanMethods = false)
    class CustomizerObservation {
        @Bean
        fun observing() = WebHttpHandlerBuilderCustomizer { it.observationRegistry(ObservationRegistry.create()) }
    }

    @Configuration(proxyBeanMethods = false)
    class VersionRequired : WebFluxConfigurer {
        override fun configureApiVersioning(configurer: ApiVersionConfigurer) {
            configurer.useRequestHeader("X-Version").addSupportedVersions("1")
        }
    }

    private companion object {
        const val SEEN = "X-Seen"
    }
}
