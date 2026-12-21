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
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification
import org.springframework.cloud.loadbalancer.core.ReactorLoadBalancer
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer
import org.springframework.cloud.loadbalancer.core.RoundRobinLoadBalancer
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.ConfigurationCondition
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.util.ClassUtils

/**
 * Plain Spring auto-configuration loaded via
 * `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` (imports no Spring Boot type,
 * compatible with CoSec's `/opt/cosec-gateway-server/plugins` external plugin directory).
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
@Conditional(WowGatewayAffinityAutoConfiguration.HasGatewayAndLoadBalancer::class)
@ExperimentalWowApi
class WowGatewayAffinityAutoConfiguration {
    @Bean
    @Conditional(MissingPassiveRouteTableRegistry::class)
    @InternalWowApi
    fun wowPassiveRouteTableRegistry(): PassiveRouteTableRegistry = PassiveRouteTableRegistry()

    @Bean
    @Conditional(MissingNodeIdResolver::class)
    @InternalWowApi
    fun wowServiceInstanceNodeIdResolver(): ServiceInstanceNodeIdResolver = DefaultServiceInstanceNodeIdResolver()

    @Bean
    @Conditional(HasCoSecWebFlux::class, MissingGatewayTenantResolver::class)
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
    @Conditional(MissingPartitionKeyStripFilter::class)
    @InternalWowApi
    fun wowPartitionKeyStripFilter(): WowPartitionKeyStripFilter = WowPartitionKeyStripFilter()

    @Bean
    @Conditional(MissingRouteHintResponseFilter::class)
    @InternalWowApi
    fun wowRouteHintResponseFilter(registry: PassiveRouteTableRegistry): WowRouteHintResponseFilter =
        WowRouteHintResponseFilter(registry)

    internal class HasGatewayAndLoadBalancer : Condition {
        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
            ClassUtils.isPresent(GATEWAY_LB_FILTER, context.classLoader) &&
                ClassUtils.isPresent(LB_CLIENT_FACTORY, context.classLoader)
    }

    internal class HasCoSecWebFlux : Condition {
        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
            ClassUtils.isPresent(COSEC_SECURITY_CONTEXT, context.classLoader)
    }

    internal class MissingPassiveRouteTableRegistry : MissingBeanCondition(PassiveRouteTableRegistry::class.java)

    internal class MissingNodeIdResolver : MissingBeanCondition(ServiceInstanceNodeIdResolver::class.java)

    internal class MissingGatewayTenantResolver : MissingBeanCondition(GatewayTenantResolver::class.java)

    internal class MissingPartitionKeyStripFilter : MissingBeanCondition(WowPartitionKeyStripFilter::class.java)

    internal class MissingRouteHintResponseFilter : MissingBeanCondition(WowRouteHintResponseFilter::class.java)

    private companion object {
        const val DEFAULT_SPECIFICATION_NAME = "default.wowGatewayAffinity"
        const val GATEWAY_LB_FILTER = "org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter"
        const val LB_CLIENT_FACTORY = "org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory"
        const val COSEC_SECURITY_CONTEXT = "me.ahoo.cosec.api.context.SecurityContext"
    }
}

internal open class MissingBeanCondition(private val type: Class<*>) : ConfigurationCondition {
    override fun getConfigurationPhase(): ConfigurationCondition.ConfigurationPhase =
        ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN

    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
        context.beanFactory?.getBeanNamesForType(type, true, false).isNullOrEmpty()
}

internal class MissingReactorLoadBalancer : MissingBeanCondition(ReactorLoadBalancer::class.java)

/**
 * Child-context configuration applied by [LoadBalancerClientFactory] for each load-balanced service.
 *
 * Defers to any per-service `@LoadBalancerClient` defining its own [ReactorLoadBalancer] bean in the child context.
 */
@Configuration(proxyBeanMethods = false)
@InternalWowApi
class WowPartitionAffinityLoadBalancerClientConfiguration {
    @Bean
    @Conditional(MissingReactorLoadBalancer::class)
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
