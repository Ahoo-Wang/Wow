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

package me.ahoo.wow.spring.cloud

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.reactive.awaitFirstOrNull
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.Port
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.Response
import org.springframework.cloud.client.loadbalancer.reactive.ReactiveLoadBalancer
import java.net.URI
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * The endpoints of a [me.ahoo.wow.client.WowClient] in an application that is no Wow service, each context's service
 * named `lb://<service>` and its instance chosen by Spring Cloud LoadBalancer on every attempt, so a
 * retry may reach another one: a context's public routes at the chosen instance's URI, its internal port at the
 * internal address its [WowInstanceMetadata] names, which a node of a service with wow-spring-cloud registers.
 *
 * ```kotlin
 * val endpoints = LoadBalancedEndpoints.of(loadBalancers, mapOf("bank" to URI.create("lb://bank-service")))
 * WowClient.service("teller-app", endpoints)
 * ```
 *
 * [loadBalancers] is the application's `ReactiveLoadBalancer.Factory<ServiceInstance>`, the bean
 * spring-cloud-starter-loadbalancer gives. A context that is not listed has no endpoint: the call fails as the code's
 * mistake. A listed service with no instance to choose, whose lookup fails, or whose chosen instance names no internal
 * port, is an outage for the moment: the call fails as `wow.peer.unavailable` and is retried.
 *
 * Cancelling the coroutine that looks an instance up cancels the subscription to the load balancer's `Publisher`: a
 * client that gives up a lookup past its bound leaves none behind.
 */
@ExperimentalWowApi
class LoadBalancedEndpoints private constructor(
    private val loadBalancers: ReactiveLoadBalancer.Factory<ServiceInstance>,
    private val services: Map<String, String>,
) : EndpointResolver {
    private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override suspend fun resolve(context: String, port: Port): URI? {
        val service = services[context] ?: return null
        val chosen = choose(service)
        val instance = chosen?.takeIf { it.hasServer() }?.server ?: return null
        return when (port) {
            Port.PUBLIC -> instance.uri
            Port.INTERNAL -> WowInstanceMetadata.internalUrlOf(instance).also {
                if (it == null && warned.add(service)) {
                    logger.warn {
                        "Instance ${instance.instanceId} of $service names no internal port (metadata " +
                            "${WowInstanceMetadata.INTERNAL_PORT}), so context $context cannot be called in service " +
                            "mode through it: register the nodes of $service with wow-spring-cloud on their class path."
                    }
                }
            }
        }
    }

    /** An instance of [service] chosen by the load balancer; null when none is listed or choosing fails. */
    @Suppress("TooGenericExceptionCaught") // Whatever the load balancer fails with is an outage for the moment.
    private suspend fun choose(service: String): Response<ServiceInstance>? = try {
        loadBalancers.getInstance(service)?.choose()?.awaitFirstOrNull()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.debug(failure) { "Choosing an instance of $service failed." }
        null
    }

    /** Whether [context] is listed, without choosing an instance: a listed service need not be up at startup. */
    override suspend fun reaches(context: String, port: Port): Boolean = context in services

    companion object {
        private val logger = KotlinLogging.logger {}

        /** The scheme of a service's URI. */
        const val SCHEME: String = "lb"

        /**
         * The endpoints of each context of [services] at the service its `lb://<service>` URI names, through
         * [loadBalancers]; a URI of another scheme, or with user info, port, path, query or fragment, is refused.
         */
        @JvmStatic
        fun of(
            loadBalancers: ReactiveLoadBalancer.Factory<ServiceInstance>,
            services: Map<String, URI>
        ): LoadBalancedEndpoints =
            LoadBalancedEndpoints(
                loadBalancers,
                services.mapValues { (context, uri) ->
                    val service = serviceIdOf(uri)
                    require(service != null) {
                        "The service of context $context must be lb://<service> with no user info, port, path, " +
                            "query or fragment; the URI is not shown, as a URL may hold a credential."
                    }
                    service
                },
            )

        private fun serviceIdOf(uri: URI): String? {
            if (uri.scheme != SCHEME) return null
            val raw = uri.rawAuthority
            val decoded = uri.authority
            if (raw.isNullOrBlank() || decoded.isNullOrBlank()) return null
            if (!isPlainServiceName(raw) || !isPlainServiceName(decoded)) return null
            if (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return null
            return raw
        }

        private fun isPlainServiceName(name: String): Boolean =
            '@' !in name && ':' !in name && name.none(Char::isWhitespace)
    }
}
