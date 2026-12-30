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

package me.ahoo.wow.gateway.affinity

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.SearchStrategy
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification
import org.springframework.cloud.loadbalancer.core.ReactorLoadBalancer
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer
import org.springframework.cloud.loadbalancer.core.RoundRobinLoadBalancer
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

private const val DEFAULT_SPECIFICATION_NAME = "default.wowGatewayAffinity"
private const val GATEWAY_LB_FILTER = "org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter"
private const val LB_CLIENT_FACTORY = "org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory"
private const val COSEC_SECURITY_CONTEXT = "me.ahoo.cosec.api.context.SecurityContext"

/**
 * Auto-configuration loaded via `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
 * (compatible with CoSec's `/opt/cosec-gateway-server/plugins` external plugin directory: the gateway brings Spring
 * Boot, this module does not).
 *
 * Registers:
 * - [PassiveRouteTableRegistry] (overridable)
 * - [DefaultServiceInstanceNodeIdResolver] (overridable)
 * - [CoSecGatewayTenantResolver] when CoSec's WebFlux module is present on the classpath (overridable)
 * - `default.wowGatewayAffinity` [LoadBalancerClientSpecification] wrapping the default [RoundRobinLoadBalancer]
 *   unless a service-specific `@LoadBalancerClient` already defines a [ReactorLoadBalancer]
 * - [WowPartitionKeyStripFilter] and [WowRouteHintResponseFilter]
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = [GATEWAY_LB_FILTER, LB_CLIENT_FACTORY])
@ExperimentalWowApi
class WowGatewayAffinityAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowPassiveRouteTableRegistry(): PassiveRouteTableRegistry = PassiveRouteTableRegistry()

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowServiceInstanceNodeIdResolver(): ServiceInstanceNodeIdResolver = DefaultServiceInstanceNodeIdResolver()

    @Bean
    @ConditionalOnClass(name = [COSEC_SECURITY_CONTEXT])
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowCoSecGatewayTenantResolver(): GatewayTenantResolver = CoSecGatewayTenantResolver()

    @Bean
    @InternalWowApi
    fun wowPartitionAffinityLoadBalancerSpecification(): LoadBalancerClientSpecification =
        LoadBalancerClientSpecification(
            DEFAULT_SPECIFICATION_NAME,
            arrayOf(WowPartitionAffinityLoadBalancerClientConfiguration::class.java),
        )

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowPartitionKeyStripFilter(): WowPartitionKeyStripFilter = WowPartitionKeyStripFilter()

    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowRouteHintResponseFilter(registry: PassiveRouteTableRegistry): WowRouteHintResponseFilter =
        WowRouteHintResponseFilter(registry)
}

/**
 * Child-context configuration applied by [LoadBalancerClientFactory] for each load-balanced service.
 *
 * Defers to any per-service `@LoadBalancerClient` defining its own [ReactorLoadBalancer] bean in the child context; one
 * in the gateway's own context is no service's, and does not count.
 */
@Configuration(proxyBeanMethods = false)
@InternalWowApi
class WowPartitionAffinityLoadBalancerClientConfiguration {
    @Bean
    @ConditionalOnMissingBean(ReactorLoadBalancer::class, search = SearchStrategy.CURRENT)
    fun wowPartitionAffinityLoadBalancer(
        environment: Environment,
        clientFactory: LoadBalancerClientFactory,
        registry: PassiveRouteTableRegistry,
        tenantResolverProvider: ObjectProvider<GatewayTenantResolver>,
        nodeIdResolverProvider: ObjectProvider<ServiceInstanceNodeIdResolver>,
    ): ReactorServiceInstanceLoadBalancer {
        val serviceId = environment.getProperty(LoadBalancerClientFactory.PROPERTY_NAME).orEmpty()
        val supplier = clientFactory.getLazyProvider(serviceId, ServiceInstanceListSupplier::class.java)
        val delegate = RoundRobinLoadBalancer(supplier, serviceId)
        val tenantResolver = tenantResolverProvider.getIfAvailable() ?: GatewayTenantResolver { _, _ -> null }
        val nodeIdResolver = nodeIdResolverProvider.getIfAvailable() ?: DefaultServiceInstanceNodeIdResolver()
        return WowPartitionAffinityLoadBalancer(
            serviceId = serviceId,
            serviceInstanceListSupplierProvider = supplier,
            delegate = delegate,
            registry = registry,
            tenantResolver = tenantResolver,
            nodeIdResolver = nodeIdResolver,
        )
    }
}
