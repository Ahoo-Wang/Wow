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

package me.ahoo.wow.analytics.insights.server

import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.platform.console.ConsoleViewStoreRoutes
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.web.WebProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.core.io.Resource
import org.springframework.core.io.ResourceLoader
import org.springframework.http.CacheControl
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse

/**
 * Wiring for the thin Wow Insights portal host:
 * - Runtime console configuration (`GET /console-config.json`) and optional `/view-store/...` relay via `:console-relay`.
 * - Static SPA fallback serving `index.html` from `spring.web.resources.static-locations` for browser routes, ordered
 *   after the dataset BFF and view-store routers.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsoleProperties::class)
class AnalyticsInsightsConfiguration {
    @Bean
    @Order(CONSOLE_ROUTER_ORDER)
    fun insightsConsoleViewStoreRouter(
        consoleProperties: ConsoleProperties,
        resourceFactory: ObjectProvider<ReactorResourceFactory>,
        environment: Environment,
        lifecycle: RelayLifecycle,
    ): RouterFunction<ServerResponse> = ConsoleViewStoreRoutes.router(
        consoleProperties,
        RelayHttpClients.webClient(
            responseTimeout = consoleProperties.viewStore.timeout,
            resourceFactory = resourceFactory.ifAvailable,
        ),
        environment,
        lifecycle,
    )

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    fun insightsSpaFallbackRouter(
        webProperties: WebProperties,
        resourceLoader: ResourceLoader,
    ): RouterFunction<ServerResponse> {
        val locations = webProperties.resources.staticLocations
        return RouterFunctions.route(SpaRoutePredicate) {
            resolveIndexResource(locations, resourceLoader)?.let { index ->
                ServerResponse.ok()
                    .contentType(MediaType.TEXT_HTML)
                    .cacheControl(CacheControl.noCache())
                    .bodyValue(index)
            } ?: ServerResponse.notFound().build()
        }
    }

    private fun resolveIndexResource(locations: Array<String>, resourceLoader: ResourceLoader): Resource? =
        locations.asSequence()
            .map { location ->
                val normalized = if (location.endsWith("/")) location else "$location/"
                resourceLoader.getResource("${normalized}index.html")
            }
            .firstOrNull { it.exists() && it.isReadable }

    private object SpaRoutePredicate : RequestPredicate {
        override fun test(request: ServerRequest): Boolean {
            if (request.method() != HttpMethod.GET) return false
            val path = request.path()
            if (path == "/") return true
            if (RESERVED_PREFIXES.any { prefix -> path == prefix || path.startsWith("$prefix/") }) {
                return false
            }
            val lastSegment = path.substringAfterLast('/')
            if (lastSegment.contains('.')) return false
            return request.headers().accept().any { mediaType ->
                mediaType.isCompatibleWith(MediaType.TEXT_HTML)
            }
        }
    }

    internal companion object {
        private const val CONSOLE_ROUTER_ORDER: Int = 10
        private val RESERVED_PREFIXES: List<String> = listOf(
            "/wow",
            "/api",
            "/view-store",
            "/actuator",
            "/console-config.json",
        )
    }
}
