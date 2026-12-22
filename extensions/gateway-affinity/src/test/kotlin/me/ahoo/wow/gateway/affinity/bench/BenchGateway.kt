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

package me.ahoo.wow.gateway.affinity.bench

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.gateway.affinity.GatewayAffinityConstants
import me.ahoo.wow.gateway.affinity.GatewayTenantResolver
import me.ahoo.wow.gateway.affinity.WowGatewayAffinityAutoConfiguration
import me.ahoo.wow.gateway.affinity.WowPartitionKeyStripFilter
import me.ahoo.wow.gateway.affinity.WowRouteHintResponseFilter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cloud.client.DefaultServiceInstance
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.gateway.config.GatewayLoadBalancerProperties
import org.springframework.cloud.gateway.config.HttpClientProperties
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.NettyRoutingFilter
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.handler.FilteringWebHandler
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClientSpecification
import org.springframework.cloud.loadbalancer.config.LoadBalancerAutoConfiguration
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebHandler
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import reactor.core.publisher.Flux
import reactor.netty.DisposableServer
import reactor.netty.http.client.HttpClient
import reactor.netty.http.server.HttpServer
import reactor.netty.resources.ConnectionProvider
import java.net.URI
import java.util.concurrent.atomic.LongAdder
import java.util.function.Supplier

/**
 * The gateway the end-to-end benchmark puts before its nodes (`bench.sh --gateway=round-robin|affinity`): Spring Cloud
 * Gateway's own filters over the load balancer of `wow-gateway-affinity`, one route to every node.
 *
 * Both modes run the same filters and the same load balancer; `affinity` alone marks the route, so what differs
 * between two arms is the choice of the node. It authenticates no one: the benchmark's servers give every caller the
 * default tenant, and so does [GatewayTenantResolver] here. The cost of a CoSec pipeline is in neither arm.
 *
 * It prints, each second, the commands answered so far and those of them a node had to forward (the answers that
 * carried `Wow-Route-Hint`; only where the nodes run with `wow.http.route-hint.enabled=true`).
 */
fun main(args: Array<String>) {
    val options = args.associate { it.removePrefix("--").substringBefore('=') to it.substringAfter('=') }
    val port = options.getValue("port").toInt()
    val affinity = when (val mode = options.getValue("mode")) {
        "round-robin" -> false
        "affinity" -> true
        else -> throw IllegalArgumentException("--mode is round-robin or affinity, not $mode")
    }
    BenchNodes.instances = options.getValue("nodes").split(',').map { node ->
        val uri = URI.create(node.substringAfter('='))
        val id = node.substringBefore('=')
        DefaultServiceInstance(id, SERVICE, uri.host, uri.port, false, mapOf("wow-node" to id))
    }
    val forwarded = ForwardCount()
    val server = serve(port, affinity, loadBalancerContext(), forwarded)
    println("bench-gateway ready port=$port affinity=$affinity nodes=${BenchNodes.instances.map { it.instanceId }}")
    while (!server.isDisposed) {
        Thread.sleep(REPORT_MILLIS)
        println("bench-gateway commands=${forwarded.commands.sum()} forwarded=${forwarded.hints.sum()}")
    }
}

/** The plugin's auto-configuration over the benchmark's nodes, each caller of the default tenant. */
private fun loadBalancerContext(): AnnotationConfigApplicationContext {
    val context = AnnotationConfigApplicationContext()
    context.registerBean(
        "benchNodesSpecification",
        LoadBalancerClientSpecification::class.java,
        Supplier { LoadBalancerClientSpecification(SERVICE, arrayOf(BenchNodes::class.java)) },
    )
    context.registerBean(
        "benchTenantResolver",
        GatewayTenantResolver::class.java,
        Supplier { GatewayTenantResolver { _, _ -> Caller.DEFAULT_TENANT } },
    )
    context.register(WowGatewayAffinityAutoConfiguration::class.java, LoadBalancerAutoConfiguration::class.java)
    context.refresh()
    return context
}

/** The gateway on [port]: one route to every node, marked for affinity when [affinity] is on. */
private fun serve(
    port: Int,
    affinity: Boolean,
    context: AnnotationConfigApplicationContext,
    forwarded: ForwardCount,
): DisposableServer {
    val filters = FixedProvider(
        listOf(
            forwarded,
            context.getBean(WowPartitionKeyStripFilter::class.java),
            context.getBean(WowRouteHintResponseFilter::class.java),
        ),
    )
    val client = HttpClient.create(
        ConnectionProvider.builder("bench-gateway").maxConnections(Int.MAX_VALUE).pendingAcquireMaxCount(-1).build(),
    )
    val handler = FilteringWebHandler(
        listOf<GlobalFilter>(
            RouteToRequestUrlFilter(),
            ReactiveLoadBalancerClientFilter(
                context.getBean(LoadBalancerClientFactory::class.java),
                GatewayLoadBalancerProperties(),
            ),
            NettyRoutingFilter(client, filters, HttpClientProperties()),
            NettyWriteResponseFilter(emptyList(), filters),
        ),
        true,
    )
    val route = Route.async()
        .id("bench")
        .uri(URI.create("lb://$SERVICE"))
        .predicate { true }
        .metadata(GatewayAffinityConstants.METADATA_AFFINITY_ENABLED, affinity)
        .build()
    val gateway = WebHandler { exchange ->
        exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route
        handler.handle(exchange)
    }
    return HttpServer.create()
        .host("127.0.0.1")
        .port(port)
        .handle(ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.webHandler(gateway).build()))
        .bindNow()
}

private const val SERVICE = "bench-service"
private const val REPORT_MILLIS = 1_000L

/** Counts the answered commands and the answers that carry a hint, before the affinity filter strips it. */
private class ForwardCount : HttpHeadersFilter {
    val commands = LongAdder()
    val hints = LongAdder()

    override fun filter(input: HttpHeaders, exchange: ServerWebExchange): HttpHeaders {
        if (exchange.request.method != HttpMethod.GET) {
            commands.increment()
            if (input.getFirst(GatewayAffinityConstants.ROUTE_HINT_HEADER) != null) hints.increment()
        }
        return input
    }

    override fun supports(type: HttpHeadersFilter.Type): Boolean = type == HttpHeadersFilter.Type.RESPONSE
}

private class FixedProvider(private val filters: List<HttpHeadersFilter>) : ObjectProvider<List<HttpHeadersFilter>> {
    override fun getObject(): List<HttpHeadersFilter> = filters
}

@Configuration(proxyBeanMethods = false)
internal class BenchNodes {
    @Bean
    fun benchNodesSupplier(): ServiceInstanceListSupplier = object : ServiceInstanceListSupplier {
        override fun getServiceId(): String = SERVICE
        override fun get(): Flux<List<ServiceInstance>> = Flux.just(instances)
    }

    companion object {
        @Volatile
        var instances: List<ServiceInstance> = emptyList()
    }
}
