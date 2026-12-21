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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.spi.log.Partitioner
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cloud.client.ServiceInstance
import org.springframework.cloud.client.loadbalancer.DefaultResponse
import org.springframework.cloud.client.loadbalancer.EmptyResponse
import org.springframework.cloud.client.loadbalancer.Request
import org.springframework.cloud.client.loadbalancer.RequestDataContext
import org.springframework.cloud.client.loadbalancer.Response
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.cloud.loadbalancer.core.NoopServiceInstanceListSupplier
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer
import org.springframework.cloud.loadbalancer.core.ServiceInstanceListSupplier
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Spring Cloud LoadBalancer wrapper implementing passive mismatch-hint partition affinity.
 *
 * - Non-Wow routes (`route.metadata["wow-affinity"] != true`) pass straight through to [delegate] in O(1).
 * - Verified `tenantId` is read in memory from `RequestData.attributes` (CoSec 8's `SecurityContext.KEY`) via
 *   [tenantResolver] with zero base64/JSON re-decoding.
 * - Retries (`retry_iteration > 0`) bypass affinity and exclude 503-cooled-down instances.
 * - On every eligible write attempt (both cache hit and cold-start RR miss), records [AffinityAttempt] on the shared
 *   exchange attributes map so [WowRouteHintResponseFilter] learns from the first forwarded mismatch hint or cools
 *   down a 503 lifecycle-unavailable instance.
 */
@ExperimentalWowApi
class WowPartitionAffinityLoadBalancer(
    private val serviceId: String,
    private val serviceInstanceListSupplierProvider: ObjectProvider<ServiceInstanceListSupplier>,
    private val delegate: ReactorServiceInstanceLoadBalancer,
    private val registry: PassiveRouteTableRegistry,
    private val tenantResolver: GatewayTenantResolver,
    private val nodeIdResolver: ServiceInstanceNodeIdResolver = DefaultServiceInstanceNodeIdResolver(),
    initialPosition: Int = 0,
    private val nanoTime: () -> Long = System::nanoTime,
) : ReactorServiceInstanceLoadBalancer {
    private val position = AtomicInteger(initialPosition)
    private val lastUnresolvedWarnNanos = AtomicLong(Long.MIN_VALUE)

    override fun choose(request: Request<*>): Mono<Response<ServiceInstance>> {
        val requestData = (request.context as? RequestDataContext)?.clientRequest
            ?: return delegate.choose(request)
        val attributes = requestData.attributes
        val route = attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] as? Route
        if (route == null || !GatewayAffinityConstants.isAffinityEnabled(route)) {
            return delegate.choose(request)
        }
        val retryIteration = (attributes[GatewayAffinityConstants.RETRY_ITERATION_ATTR] as? Number)?.toInt() ?: 0
        if (retryIteration > 0) {
            removeAttempt(attributes)
            return chooseRetryExcludingCooldown(request, attributes)
        }
        val tenantId = tenantResolver.resolve(attributes, route)
            ?: return delegate.choose(request)
        val rawPath = (attributes[ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR] as? URI)?.rawPath
            ?: requestData.url.rawPath
        val key = PartitionKeyExtractor.extract(requestData.httpMethod, rawPath, requestData.headers, route)
            ?: return delegate.choose(request)
        if (registry.isSkipped(serviceId, key.context, key.aggregate)) {
            return delegate.choose(request)
        }
        val slot = if (key.isRequestKey) {
            Partitioner.slotOfRequest(key.context, key.aggregate, tenantId, key.keyValue)
        } else {
            Partitioner.slotOf(key.context, key.aggregate, tenantId, key.keyValue)
        }
        val supplier = serviceInstanceListSupplierProvider.getIfAvailable { NoopServiceInstanceListSupplier() }
        return supplier.get(request).next().map { instances ->
            selectInstance(instances, attributes, key, slot)
        }
    }

    private fun chooseRetryExcludingCooldown(
        request: Request<*>,
        attributes: MutableMap<String, Any>,
    ): Mono<Response<ServiceInstance>> {
        val supplier = serviceInstanceListSupplierProvider.getIfAvailable { NoopServiceInstanceListSupplier() }
        return supplier.get(request).next().map { instances ->
            if (instances.isEmpty()) {
                EmptyResponse()
            } else {
                val healthy = filterCooledDown(instances)
                val chosen = pickRoundRobin(healthy)
                // Record a cooldown-only attempt (slot = -1) so a retry hitting another unavailable node cools it too.
                putAttempt(
                    attributes,
                    AffinityAttempt(
                        serviceId = serviceId,
                        context = "",
                        aggregate = "",
                        slot = -1,
                        chosenNodeId = nodeIdResolver.resolve(chosen),
                        fromHeader = true,
                    ),
                )
                DefaultResponse(chosen)
            }
        }
    }

    private fun selectInstance(
        instances: List<ServiceInstance>,
        attributes: MutableMap<String, Any>,
        key: PartitionKey,
        slot: Int,
    ): Response<ServiceInstance> {
        if (instances.isEmpty()) {
            return EmptyResponse()
        }
        val healthy = filterCooledDown(instances)
        val ownerNode = registry.lookup(serviceId, key.context, slot)
        val matched = if (ownerNode != null) {
            healthy.firstOrNull { nodeIdResolver.resolve(it) == ownerNode }
        } else {
            null
        }
        if (ownerNode != null && matched == null && !registry.isCooledDown(serviceId, ownerNode)) {
            warnUnresolvedOwner()
        }
        val chosen = matched ?: pickRoundRobin(healthy)
        val chosenNodeId = nodeIdResolver.resolve(chosen)
        // Always record AffinityAttempt (hit or cold-start RR miss) so the first forwarded hint warms the table.
        putAttempt(
            attributes,
            AffinityAttempt(
                serviceId = serviceId,
                context = key.context,
                aggregate = key.aggregate,
                slot = slot,
                chosenNodeId = chosenNodeId,
                fromHeader = key.fromHeader,
            ),
        )
        return DefaultResponse(chosen)
    }

    private fun warnUnresolvedOwner() {
        val now = nanoTime()
        val prev = lastUnresolvedWarnNanos.get()
        val elapsed = prev == Long.MIN_VALUE || (now - prev) >= UNRESOLVED_OWNER_WARN_INTERVAL_NANOS
        if (elapsed && lastUnresolvedWarnNanos.compareAndSet(prev, now)) {
            logger.warn {
                "Wow gateway affinity could not resolve cached owner node for service [$serviceId]; " +
                    "falling back to round-robin. Verify ServiceInstanceNodeIdResolver (wow-node / pod name) mapping."
            }
        }
    }

    private fun filterCooledDown(instances: List<ServiceInstance>): List<ServiceInstance> {
        if (!registry.hasCooldowns()) {
            return instances
        }
        val available = instances.filter { instance ->
            val nodeId = nodeIdResolver.resolve(instance)
            nodeId == null || !registry.isCooledDown(serviceId, nodeId)
        }
        return available.ifEmpty { instances }
    }

    private fun pickRoundRobin(candidates: List<ServiceInstance>): ServiceInstance {
        val index = (position.incrementAndGet() and Int.MAX_VALUE) % candidates.size
        return candidates[index]
    }

    private fun putAttempt(attributes: MutableMap<String, Any>, attempt: AffinityAttempt) {
        try {
            attributes[GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR] = attempt
        } catch (_: UnsupportedOperationException) {
            // Read-only attribute map supplied by an external caller: skip recording safely.
        }
    }

    private fun removeAttempt(attributes: MutableMap<String, Any>) {
        try {
            attributes.remove(GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR)
        } catch (_: UnsupportedOperationException) {
            // Read-only attribute map: ignore safely.
        }
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
        private val UNRESOLVED_OWNER_WARN_INTERVAL_NANOS = Duration.ofSeconds(60).toNanos()
    }
}
