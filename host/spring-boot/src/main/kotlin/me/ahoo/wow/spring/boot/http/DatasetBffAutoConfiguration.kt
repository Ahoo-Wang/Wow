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

import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.client.WowClientOptions
import me.ahoo.wow.http.RelayHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.bff.BffDatasetEntry
import me.ahoo.wow.http.bff.DatasetDirectoryFetcher
import me.ahoo.wow.http.bff.FederatedDatasetBffOptions
import me.ahoo.wow.http.bff.federatedDatasetBffRoutes
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.WowPropertiesBinder
import me.ahoo.wow.spring.boot.node.RoutesScope
import me.ahoo.wow.spring.boot.security.IdentityRelaying
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionOutcome
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.autoconfigure.condition.SpringBootCondition
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse

/**
 * Opt-in Spring Boot auto-configuration for the single-entry Federated Dataset BFF (`wow.bff.datasets.*`): activated
 * only when at least one upstream is configured under `wow.bff.datasets.upstreams`. Uses a user-mode [WowClient]
 * (`UserCredential.FORWARDED`) with `DatasetDirectory` to aggregate `GET /wow/dataset` across upstreams and mounts the
 * transparent proxy routes under `{prefix}/{upstream}/wow/dataset/...`.
 */
@AutoConfiguration(after = [WowAutoConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@Conditional(OnDatasetBffUpstreamsCondition::class)
class DatasetBffAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    internal fun wowDatasetBffProperties(environment: Environment): DatasetBffProperties = WowPropertiesBinder.bind(
        environment,
        ConfigurationPropertyName.of(DatasetBffProperties.PREFIX),
        DatasetBffProperties::class.java,
    )

    @Bean
    @ConditionalOnMissingBean
    internal fun wowDatasetBffOptions(properties: DatasetBffProperties): FederatedDatasetBffOptions =
        properties.toOptions()

    @Bean(name = [BFF_CLIENT_BEAN], destroyMethod = "close")
    @ConditionalOnMissingBean(name = [BFF_CLIENT_BEAN])
    internal fun wowDatasetBffClient(options: FederatedDatasetBffOptions): WowClient = WowClient.user(
        credential = UserCredential.FORWARDED,
        endpoints = EndpointResolver.of(options.upstreams),
        options = WowClientOptions(timeout = options.timeout, connectTimeout = options.connectTimeout),
    )

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    internal fun wowDatasetBffRoutesScope(): RoutesScope = RoutesScope()

    @Bean(name = [BFF_ROUTES_BEAN])
    @ConditionalOnMissingBean(name = [BFF_ROUTES_BEAN])
    @OptIn(InternalWowApi::class)
    internal fun wowDatasetBffRoutes(
        options: FederatedDatasetBffOptions,
        @Qualifier(BFF_CLIENT_BEAN) wowDatasetBffClient: WowClient,
        routes: RoutesScope,
        environment: Environment,
        httpOptions: ObjectProvider<WowHttpOptions>,
        manifest: ObjectProvider<Manifest>,
    ): RouterFunction<ServerResponse> {
        val withheld = IdentityRelaying.withheldHeaders(environment)
        val errorStatusOverrides = httpOptions.ifAvailable?.errorStatuses
            ?: configured("${WowProperties.PREFIX}.http") {
                WowHttpOptions(
                    errorStatuses = WowPropertiesBinder.bind(
                        environment,
                        ConfigurationPropertyName.of("${WowProperties.PREFIX}.http"),
                        HttpProperties::class.java,
                    ).errorStatuses(),
                ).errorStatuses
            }
        val statuses = ErrorStatuses(manifest.getIfAvailable { Manifest() }, errorStatusOverrides)
        val fetcher = DatasetDirectoryFetcher { upstream, _, request, tag ->
            val headers = forwardedHeadersOf(request, withheld)
            withContext(ForwardedHeaders(headers)) {
                val listed = wowDatasetBffClient.datasetsOf(upstream, Caller.ANONYMOUS).list(tag)
                check(listed.missing.isEmpty()) {
                    "Upstream '$upstream' listing is incomplete: missing ${listed.missing}."
                }
                listed.datasets.map { entry ->
                    BffDatasetEntry(
                        name = entry.name,
                        context = entry.context,
                        dataset = entry.dataset,
                        title = entry.title,
                        path = entry.path,
                        description = entry.description,
                        version = entry.version,
                        tags = entry.tags,
                    )
                }
            }
        }
        return federatedDatasetBffRoutes(
            options,
            fetcher,
            scope = routes.scope,
            withheldHeaders = withheld,
            statuses = statuses,
        )
    }

    @OptIn(InternalWowApi::class)
    private fun forwardedHeadersOf(request: ServerRequest, withheld: Set<String>): Map<String, String> {
        val source = request.headers().asHttpHeaders()
        val connectionTokens = RelayHeaders.connectionTokens(source)
        val headers = LinkedHashMap<String, String>()
        source.forEach { name, values ->
            val excluded = RelayHeaders.isHopByHop(name, connectionTokens, DIRECTORY_STRIP_HEADERS) ||
                withheld.any { it.equals(name, ignoreCase = true) }
            if (!excluded && values.isNotEmpty()) {
                headers[name] = values.joinToString(", ")
            }
        }
        return headers
    }

    internal companion object {
        const val BFF_CLIENT_BEAN: String = "wowDatasetBffClient"
        const val BFF_ROUTES_BEAN: String = "wowDatasetBffRoutes"

        @OptIn(InternalWowApi::class)
        private val DIRECTORY_STRIP_HEADERS: Set<String> = RelayHeaders.REQUEST_STRIP_HEADERS + setOf(
            HttpHeaders.ACCEPT.lowercase(),
            HttpHeaders.ACCEPT_ENCODING.lowercase(),
            HttpHeaders.EXPECT.lowercase(),
            HttpHeaders.IF_NONE_MATCH.lowercase(),
        )
    }
}

@OptIn(InternalWowApi::class)
private class OnDatasetBffUpstreamsCondition : SpringBootCondition() {
    override fun getMatchOutcome(context: ConditionContext, metadata: AnnotatedTypeMetadata): ConditionOutcome {
        val properties = WowPropertiesBinder.bind(
            context.environment,
            ConfigurationPropertyName.of(DatasetBffProperties.PREFIX),
            DatasetBffProperties::class.java,
        )
        return if (properties.upstreams.isNotEmpty()) {
            ConditionOutcome.match("wow.bff.datasets.upstreams has ${properties.upstreams.size} upstream(s).")
        } else {
            ConditionOutcome.noMatch("wow.bff.datasets.upstreams is empty.")
        }
    }
}
