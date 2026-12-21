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
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ServerWebExchange

/**
 * Response-side counterpart to [WowPartitionAffinityLoadBalancer]:
 *
 * 1. **Unconditionally strips `Wow-Route-Hint`** across every route and status code so internal node identifiers
 *    never leak to external clients.
 * 2. On `503 Service Unavailable` accompanied by `Wow-Route-Hint: state=unavailable` (covering `wow.node.standby`,
 *    `wow.node.starting`, `wow.node.closing`), cools down the attempted node for a short window without updating the
 *    route table. Transient storage/backend 503s without `state=unavailable` do not cool down the node.
 * 3. On `200 OK` with a single valid `Wow-Route-Hint` (`c=<context>;s=<slot>;m=<modulus>;o=<ownerNode>`), enforces
 *    the anti-poisoning invariant `hint.context == attempt.context && hint.slot == attempt.slot` before updating
 *    [PassiveRouteTableRegistry]; mismatches discard the hint and — only when extracted from the URL path rather
 *    than a client-supplied `Wow-Partition-Key` header — place `(serviceId, context, aggregate)` into the bounded
 *    short-TTL skip set.
 */
@ExperimentalWowApi
class WowRouteHintResponseFilter(
    private val registry: PassiveRouteTableRegistry,
) : HttpHeadersFilter, Ordered {
    override fun filter(input: HttpHeaders, exchange: ServerWebExchange): HttpHeaders {
        val hintValues = input[GatewayAffinityConstants.ROUTE_HINT_HEADER]
        val attempt = exchange.getAttribute<AffinityAttempt>(GatewayAffinityConstants.AFFINITY_ATTEMPT_ATTR)
        if (attempt != null) {
            processAttempt(attempt, hintValues, exchange)
        }
        if (hintValues == null) {
            return input
        }
        val headers = HttpHeaders()
        headers.putAll(input)
        headers.remove(GatewayAffinityConstants.ROUTE_HINT_HEADER)
        return headers
    }

    private fun processAttempt(
        attempt: AffinityAttempt,
        hintValues: List<String>?,
        exchange: ServerWebExchange,
    ) {
        val statusCode = exchange.response.statusCode?.value()
        if (statusCode == HttpStatus.SERVICE_UNAVAILABLE.value()) {
            if (hintValues != null && hintValues.any(RouteHintParser::isUnavailableState)) {
                attempt.chosenNodeId?.let { nodeId ->
                    registry.markCooledDown(attempt.serviceId, nodeId)
                }
            }
            return
        }
        if (statusCode != HttpStatus.OK.value() || attempt.slot < 0) {
            return
        }
        val rawHint = hintValues?.singleOrNull() ?: return
        val hint = RouteHintParser.parse(rawHint) ?: return
        if (hint.context == attempt.context && hint.slot == attempt.slot) {
            registry.record(attempt.serviceId, attempt.context, hint.slot, hint.modulus, hint.ownerNode)
        } else if (!attempt.fromHeader) {
            // Only pure path-extracted mismatches (fixed tenant, custom default tenant, OWNER id) enter the skip set;
            // client-supplied Wow-Partition-Key headers must never evict a real aggregate's affinity via the skip set.
            registry.markSkipped(attempt.serviceId, attempt.context, attempt.aggregate)
        }
    }

    override fun supports(type: HttpHeadersFilter.Type): Boolean = type == HttpHeadersFilter.Type.RESPONSE

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE - 10
}
