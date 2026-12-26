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

import me.ahoo.wow.platform.console.relay.IdentityTrust
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse

/**
 * Spring configuration wiring the Wow Insights Federated Dataset BFF (`wow.bff.datasets.*`) and shared [RelayLifecycle]
 * so BFF routes always evaluate before the SPA fallback regardless of configured prefix.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DatasetBffProperties::class)
class DatasetBffConfiguration {
    @Bean
    fun insightsRelayLifecycle(): RelayLifecycle = RelayLifecycle()

    @Bean
    fun insightsDatasetBffOptions(properties: DatasetBffProperties): DatasetBffOptions = properties.toOptions()

    @Bean
    @Order(BFF_ROUTER_ORDER)
    fun insightsDatasetBffRouter(
        options: DatasetBffOptions,
        environment: Environment,
        lifecycle: RelayLifecycle,
        resourceFactory: ObjectProvider<ReactorResourceFactory>,
    ): RouterFunction<ServerResponse> {
        val factory = resourceFactory.ifAvailable
        val forwardsIdentity = IdentityTrust.believesOrForwards(environment)
        val directoryClient = WebClientDatasetDirectoryFetcher.directoryWebClient(options, factory)
        val proxyClient = WebClientDatasetDirectoryFetcher.proxyWebClient(options, factory)
        val fetcher = WebClientDatasetDirectoryFetcher(
            webClient = directoryClient,
            forwardsIdentity = forwardsIdentity,
            timeout = options.timeout,
        )
        return datasetBffRoutes(
            options = options,
            fetcher = fetcher,
            proxyWebClient = proxyClient,
            forwardsIdentity = forwardsIdentity,
            lifecycle = lifecycle,
        )
    }

    internal companion object {
        const val BFF_ROUTER_ORDER: Int = 0
    }
}
