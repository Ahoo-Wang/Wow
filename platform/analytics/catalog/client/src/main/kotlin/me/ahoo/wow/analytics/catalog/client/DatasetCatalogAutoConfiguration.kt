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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.observability.HealthAutoConfiguration
import me.ahoo.wow.spring.boot.query.QueryAutoConfiguration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

private const val HEALTH_INDICATOR = "org.springframework.boot.health.contributor.HealthIndicator"

/** The host's bean of the node's health, there when `wow.health.enabled` is not off. */
private const val NODE_HEALTH_CONTRIBUTOR = "wowHealthContributor"

/**
 * Subscribes the node's datasets to an analytics catalog when `wow.query.dataset.catalog.enabled=true`. An application
 * subscribes by adding this module; the host knows nothing of the catalog. A node that can query no dataset, for want of
 * a dataset backend or with `wow.query.enabled=false`, refuses to start: it would subscribe and serve nothing.
 */
@AutoConfiguration(after = [QueryAutoConfiguration::class, HealthAutoConfiguration::class])
@ConditionalOnProperty(prefix = DatasetCatalogProperties.CATALOG_PREFIX, name = ["enabled"], havingValue = "true")
@ConditionalOnBean(ServiceNode::class)
internal class DatasetCatalogAutoConfiguration {
    /** Bound as the host binds its own: by Spring Boot's conversions alone, never an application's converters. */
    @Bean
    fun wowDatasetCatalogProperties(environment: Environment): DatasetCatalogProperties =
        Binder.get(environment).bindOrCreate(
            DatasetCatalogProperties.PREFIX,
            Bindable.of(DatasetCatalogProperties::class.java)
                .withBindRestrictions(Bindable.BindRestriction.NO_DIRECT_PROPERTY),
        )

    /** [queries] is looked up so that the node's query engine is built before the first publication arrives. */
    @Bean
    fun wowDatasetCatalogSubscriber(
        properties: DatasetCatalogProperties,
        node: ServiceNode,
        datasets: ObjectProvider<QueryDatasets>,
        gateways: ObjectProvider<DatasetQueryGateways>,
        queries: ObjectProvider<NodeQueryApi>,
    ): DatasetCatalogSubscriber {
        val options = DatasetCatalogOptions.from(properties)
        val registered = datasets.ifAvailable
        if (queries.ifAvailable == null || registered == null) throw queryPlaneOff()
        val served = gateways.ifAvailable
        if (served == null || served === DatasetQueryGateways.NONE) throw noDatasetBackend()
        return DatasetCatalogSubscriber(
            datasets = registered,
            options = options,
            launch = node::launchWorker,
        )
    }

    private fun queryPlaneOff(): WowConfigurationException = WowConfigurationException(
        "${DatasetCatalogProperties.CATALOG_PREFIX}.enabled",
        "true",
        "The node subscribes to an analytics catalog, but the query plane (wow.query.enabled) is off.",
        "Turn wow.query.enabled on with a dataset backend, or turn ${DatasetCatalogProperties.CATALOG_PREFIX}.enabled off.",
    )

    private fun noDatasetBackend(): WowConfigurationException = WowConfigurationException(
        "${DatasetCatalogProperties.CATALOG_PREFIX}.enabled",
        "true",
        "The node subscribes to an analytics catalog, but no dataset backend is active.",
        "Turn a dataset backend on (wow.clickhouse.dataset.enabled), or turn the subscription off and " +
            "list the peer that hosts the datasets under wow.peers.<context>.datasets.",
    )

    /** The subscription's health, the Actuator component `wowDatasetCatalog`, on with the node's health. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = [HEALTH_INDICATOR])
    @ConditionalOnBean(name = [NODE_HEALTH_CONTRIBUTOR])
    internal class SubscriptionHealth {
        @Bean
        fun wowDatasetCatalogHealthIndicator(subscriber: DatasetCatalogSubscriber): HealthIndicator =
            HealthIndicator { datasetCatalogHealth(subscriber) }
    }
}
