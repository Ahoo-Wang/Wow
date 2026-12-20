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
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.boot.autoconfigure.web.WebProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.io.Resource
import org.springframework.core.io.ResourceLoader
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.RequestPredicate
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse

/**
 * Wiring for the thin Wow Insights portal host:
 * - Runtime console configuration (`GET /console-config.json`) and optional `/view-store/...` relay via `:console-relay`.
 * - Empty `GET /wow/dataset` directory fallback when no `wow.bff.datasets.upstreams` are configured yet (automatically
 *   stepping aside when `DatasetBffAutoConfiguration` activates).
 * - Static SPA fallback serving `index.html` from `spring.web.resources.static-locations` for browser routes.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsoleProperties::class)
class AnalyticsInsightsConfiguration {
    @Bean
    fun insightsConsoleViewStoreRouter(
        consoleProperties: ConsoleProperties,
        webClientBuilder: ObjectProvider<WebClient.Builder>,
        environment: Environment,
    ): RouterFunction<ServerResponse> = ConsoleViewStoreRoutes.router(
        consoleProperties,
        (webClientBuilder.ifAvailable ?: WebClient.builder()).build(),
        environment,
    )

    @Bean
    @Conditional(NoDatasetBffUpstreamsCondition::class)
    fun insightsEmptyDatasetDirectoryRouter(): RouterFunction<ServerResponse> =
        RouterFunctions.route(RequestPredicates.GET(DATASET_DIRECTORY_PATH)) { request ->
            val ifNoneMatch = request.headers().firstHeader(HttpHeaders.IF_NONE_MATCH)?.trim()
            if (ifNoneMatch == EMPTY_DIRECTORY_ETAG || ifNoneMatch == "*") {
                ServerResponse.status(HttpStatus.NOT_MODIFIED)
                    .eTag(EMPTY_DIRECTORY_ETAG)
                    .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_PRIVATE_NO_CACHE)
                    .build()
            } else {
                ServerResponse.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .eTag(EMPTY_DIRECTORY_ETAG)
                    .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL_PRIVATE_NO_CACHE)
                    .bodyValue(EMPTY_DIRECTORY_BODY)
            }
        }

    @Bean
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
        const val DATASET_DIRECTORY_PATH: String = "/wow/dataset"
        const val EMPTY_DIRECTORY_ETAG: String = "\"empty-datasets\""
        private const val CACHE_CONTROL_PRIVATE_NO_CACHE: String = "private, no-cache"
        private val EMPTY_DIRECTORY_BODY: ByteArray = """{"datasets":[]}""".toByteArray()
        private val RESERVED_PREFIXES: List<String> = listOf(
            "/wow",
            "/api",
            "/view-store",
            "/actuator",
            "/console-config.json",
        )
    }
}

private class NoDatasetBffUpstreamsCondition : SpringBootCondition() {
    override fun getMatchOutcome(context: ConditionContext, metadata: AnnotatedTypeMetadata): ConditionOutcome {
        val upstreams = Binder.get(context.environment)
            .bind("wow.bff.datasets.upstreams", Bindable.mapOf(String::class.java, String::class.java))
            .orElse(emptyMap())
        return if (upstreams.isNullOrEmpty()) {
            ConditionOutcome.match("wow.bff.datasets.upstreams is empty; registering empty directory fallback.")
        } else {
            ConditionOutcome.noMatch(
                "wow.bff.datasets.upstreams is configured; DatasetBffAutoConfiguration owns /wow/dataset.",
            )
        }
    }
}
