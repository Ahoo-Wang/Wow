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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.EmptyResponse
import org.springframework.cloud.client.loadbalancer.Request
import org.springframework.cloud.client.loadbalancer.Response
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification
import org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration
import org.springframework.cloud.loadbalancer.core.ReactorLoadBalancer
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import reactor.core.publisher.Mono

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
    fun `user-supplied GatewayTenantResolver overrides default CoSec resolver`() {
        val custom = GatewayTenantResolver { _, _ -> "custom-tenant" }
        runner.withBean(GatewayTenantResolver::class.java, { custom }).run { context ->
            context.getBean(GatewayTenantResolver::class.java).assert().isSameAs(custom)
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

    @Configuration(proxyBeanMethods = false)
    internal class CustomServiceLoadBalancerConfiguration {
        @Bean
        fun customLoadBalancer(): ReactorServiceInstanceLoadBalancer = CustomTestLoadBalancer()
    }

    internal class CustomTestLoadBalancer : ReactorServiceInstanceLoadBalancer {
        override fun choose(request: Request<*>): Mono<Response<ServiceInstance>> = Mono.just(EmptyResponse())
    }
}
