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
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.web.server.ServerWebExchange

/**
 * Strips `Wow-Partition-Key` from outbound requests after [WowPartitionAffinityLoadBalancer] has consumed it,
 * preventing older Wow nodes (`PublicRequests` strict `Wow-*` prefix validation) from rejecting the header with 400.
 *
 * Runs at `Ordered.LOWEST_PRECEDENCE - 10` so it executes strictly before CoSec's `IdentityHeadersFilter`
 * (`Ordered.LOWEST_PRECEDENCE`).
 *
 * Enabled by default on every route; opt out per route via `metadata["wow-affinity-strip-key"] = false`.
 */
@ExperimentalWowApi
class WowPartitionKeyStripFilter : HttpHeadersFilter, Ordered {
    override fun filter(input: HttpHeaders, exchange: ServerWebExchange): HttpHeaders {
        if (input[GatewayAffinityConstants.PARTITION_KEY_HEADER] == null) {
            return input
        }
        val route = exchange.getAttribute<Route>(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR)
        if (route != null && !GatewayAffinityConstants.shouldStripPartitionKey(route)) {
            return input
        }
        val headers = HttpHeaders()
        headers.putAll(input)
        headers.remove(GatewayAffinityConstants.PARTITION_KEY_HEADER)
        return headers
    }

    override fun supports(type: HttpHeadersFilter.Type): Boolean = type == HttpHeadersFilter.Type.REQUEST

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE - 10
}
