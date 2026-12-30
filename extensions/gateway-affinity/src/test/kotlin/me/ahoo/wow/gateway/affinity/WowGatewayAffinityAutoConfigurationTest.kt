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

import io.mockk.every
import io.mockk.mockk
import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.DefaultRequest
import org.springframework.cloud.client.loadbalancer.EmptyResponse
import org.springframework.cloud.client.loadbalancer.Request
import org.springframework.cloud.client.loadbalancer.RequestData
import org.springframework.cloud.client.loadbalancer.RequestDataContext
import org.springframework.cloud.client.loadbalancer.Response
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification
import org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration
import org.springframework.cloud.loadbalancer.core.NoopServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.core.ReactorLoadBalancer
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Duration

@OptIn(ExperimentalWowApi::class)
class WowGatewayAffinityAutoConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                WowGatewayAffinityAutoConfiguration::class.java,
                LoadBalancerAutoConfiguration::class.java,
            ),
        )

    @Test
    fun `auto-configuration registers registry, resolvers, filters and default LoadBalancer specification`() {
        runner.run { context ->
            context.getBean(PassiveRouteTableRegistry::class.java).assert().isNotNull()
            context.getBean(ServiceInstanceNodeIdResolver::class.java)
                .assert().isInstanceOf(DefaultServiceInstanceNodeIdResolver::class.java)
            context.getBean(GatewayTenantResolver::class.java)
                .assert().isInstanceOf(CoSecGatewayTenantResolver::class.java)
            context.getBean(WowPartitionKeyStripFilter::class.java).assert().isNotNull()
            context.getBean(WowRouteHintResponseFilter::class.java).assert().isNotNull()

            val spec = context.getBeansOfType(LoadBalancerClientSpecification::class.java).values
                .firstOrNull { it.name == "default.wowGatewayAffinity" }
            spec.assert().isNotNull()

            val factory = context.getBean(LoadBalancerClientFactory::class.java)
            val lb = factory.getInstance("eshop-ordering-service", ReactorLoadBalancer::class.java)
            lb.assert().isInstanceOf(WowPartitionAffinityLoadBalancer::class.java)
        }
    }

    @Test
    fun `per-service custom LoadBalancerClient coexists without NoUniqueBeanDefinitionException`() {
        runner.withBean(
            "customServiceLoadBalancerSpec",
            LoadBalancerClientSpecification::class.java,
            {
                LoadBalancerClientSpecification(
                    "custom-service",
                    arrayOf(CustomServiceLoadBalancerConfiguration::class.java),
                )
            },
        ).run { context ->
            val factory = context.getBean(LoadBalancerClientFactory::class.java)
            val customLb = factory.getInstance("custom-service", ReactorServiceInstanceLoadBalancer::class.java)
            customLb.assert().isInstanceOf(CustomTestLoadBalancer::class.java)

            val defaultLb = factory.getInstance(
                "eshop-ordering-service",
                ReactorServiceInstanceLoadBalancer::class.java,
            )
            defaultLb.assert().isInstanceOf(WowPartitionAffinityLoadBalancer::class.java)
        }
    }

    @Test
    fun `a LoadBalancer in the gateway's own context does not suppress the affinity one of a service's context`() {
        runner
            .withBean("ownLoadBalancer", ReactorServiceInstanceLoadBalancer::class.java, { CustomTestLoadBalancer() })
            .run { context ->
                context.startupFailure.assert().isNull()
                context.getBean(ReactorServiceInstanceLoadBalancer::class.java)
                    .assert().isInstanceOf(CustomTestLoadBalancer::class.java)
                context.getBean(LoadBalancerClientFactory::class.java)
                    .getInstance("eshop-ordering-service", ReactorServiceInstanceLoadBalancer::class.java)
                    .assert().isInstanceOf(WowPartitionAffinityLoadBalancer::class.java)
            }
    }

    @Test
    fun `user-supplied beans override defaults and conditions back off when gateway or CoSec classes are absent`() {
        val customTenant = GatewayTenantResolver { _, _ -> "custom-tenant" }
        val customRegistry = PassiveRouteTableRegistry()
        val customNodeId = ServiceInstanceNodeIdResolver { "custom-node" }
        val customStrip = WowPartitionKeyStripFilter()
        val customResponse = WowRouteHintResponseFilter(customRegistry)

        runner
            .withBean(GatewayTenantResolver::class.java, { customTenant })
            .withBean(PassiveRouteTableRegistry::class.java, { customRegistry })
            .withBean(ServiceInstanceNodeIdResolver::class.java, { customNodeId })
            .withBean(WowPartitionKeyStripFilter::class.java, { customStrip })
            .withBean(WowRouteHintResponseFilter::class.java, { customResponse })
            .run { context ->
                context.getBean(GatewayTenantResolver::class.java).assert().isSameAs(customTenant)
                context.getBean(PassiveRouteTableRegistry::class.java).assert().isSameAs(customRegistry)
                context.getBean(ServiceInstanceNodeIdResolver::class.java).assert().isSameAs(customNodeId)
                context.getBean(WowPartitionKeyStripFilter::class.java).assert().isSameAs(customStrip)
                context.getBean(WowRouteHintResponseFilter::class.java).assert().isSameAs(customResponse)
            }

        // Without CoSec on classpath, CoSecGatewayTenantResolver backs off while LoadBalancer still wires cleanly.
        runner.withClassLoader(FilteredClassLoader(SecurityContext::class.java)).run { context ->
            context.getBeansOfType(GatewayTenantResolver::class.java).assert().isEmpty()
            val factory = context.getBean(LoadBalancerClientFactory::class.java)
            factory.getInstance("eshop-ordering-service", ReactorServiceInstanceLoadBalancer::class.java)
                .assert().isInstanceOf(WowPartitionAffinityLoadBalancer::class.java)
        }

        // Without Gateway LoadBalancer filter on classpath, entire auto-configuration backs off cleanly.
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WowGatewayAffinityAutoConfiguration::class.java))
            .withClassLoader(FilteredClassLoader(ReactiveLoadBalancerClientFilter::class.java))
            .run { context ->
                context.getBeansOfType(PassiveRouteTableRegistry::class.java).assert().isEmpty()
            }

        // Without LoadBalancerClientFactory on classpath, entire auto-configuration also backs off cleanly.
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WowGatewayAffinityAutoConfiguration::class.java))
            .withClassLoader(FilteredClassLoader(LoadBalancerClientFactory::class.java))
            .run { context ->
                context.getBeansOfType(PassiveRouteTableRegistry::class.java).assert().isEmpty()
            }
    }

    @Test
    fun `DefaultServiceInstanceNodeIdResolver resolves wow-node and Kubernetes pod metadata`() {
        val resolver = DefaultServiceInstanceNodeIdResolver()
        val coskyInstance = org.springframework.cloud.client.DefaultServiceInstance(
            "id-1",
            "svc",
            "10.0.0.1",
            8080,
            false,
            mapOf("wow-node" to "node-a"),
        )
        val k8sPodInstance = org.springframework.cloud.client.DefaultServiceInstance(
            "uid-2",
            "svc",
            "10.0.0.2",
            8080,
            false,
            mapOf("k8s-pod-name" to "ordering-7d8f-abc"),
        )
        val fallbackInstance: ServiceInstance = org.springframework.cloud.client.DefaultServiceInstance(
            "ordering-pod-3",
            "svc",
            "10.0.0.3",
            8080,
            false,
        )

        resolver.resolve(coskyInstance).assert().isEqualTo("node-a")
        resolver.resolve(k8sPodInstance).assert().isEqualTo("ordering-7d8f-abc")
        resolver.resolve(fallbackInstance).assert().isEqualTo("ordering-pod-3")
    }

    @OptIn(InternalWowApi::class)
    @Test
    fun `child LoadBalancer configuration falls back safely when optional resolvers and service name are absent`() {
        val emptyTenantProvider = mockk<ObjectProvider<GatewayTenantResolver>>()
        every { emptyTenantProvider.getIfAvailable() } returns null
        val emptyNodeProvider = mockk<ObjectProvider<ServiceInstanceNodeIdResolver>>()
        every { emptyNodeProvider.getIfAvailable() } returns null
        val supplierProvider = mockk<ObjectProvider<ServiceInstanceListSupplier>>()
        every { supplierProvider.getIfAvailable(any()) } returns NoopServiceInstanceListSupplier()
        val factory = mockk<LoadBalancerClientFactory>()
        every { factory.getLazyProvider("", ServiceInstanceListSupplier::class.java) } returns supplierProvider

        val lb = WowPartitionAffinityLoadBalancerClientConfiguration().wowPartitionAffinityLoadBalancer(
            environment = MockEnvironment(),
            clientFactory = factory,
            registry = PassiveRouteTableRegistry(),
            tenantResolverProvider = emptyTenantProvider,
            nodeIdResolverProvider = emptyNodeProvider,
        )
        lb.assert().isInstanceOf(WowPartitionAffinityLoadBalancer::class.java)

        val route = Route.async().id("r").uri(URI.create("lb://svc")).predicate { true }
            .metadata(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED, true)
            .build()
        val req = MockServerHttpRequest.post("/ctx/agg/id-1/cmd").build()
        val attrs = mutableMapOf<String, Any>(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR to route)
        val resp = lb.choose(DefaultRequest(RequestDataContext(RequestData(req, attrs)))).block(Duration.ofSeconds(5))
        resp!!.hasServer().assert().isFalse()
        attrs[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR].assert().isNull()
    }

    @Configuration(proxyBeanMethods = false)
    internal class CustomServiceLoadBalancerConfiguration {
        @Bean
        fun customLoadBalancer(): ReactorServiceInstanceLoadBalancer = CustomTestLoadBalancer()
    }

    internal class CustomTestLoadBalancer : ReactorServiceInstanceLoadBalancer {
        override fun choose(request: Request<*>): Mono<Response<ServiceInstance>> = Mono.just(EmptyResponse())
    }
}
