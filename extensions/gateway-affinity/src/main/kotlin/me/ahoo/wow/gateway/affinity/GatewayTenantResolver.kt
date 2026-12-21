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

import me.ahoo.cosec.api.context.SecurityContext
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import org.springframework.cloud.gateway.route.Route

/**
 * Resolves the verified Wow tenant id for a gateway request from trusted in-memory exchange [attributes].
 *
 * Implementations MUST fail closed (return `null`) when the caller is unauthenticated or its identity cannot be
 * proven, and MUST NOT read unverified client headers.
 */
@ExperimentalWowApi
fun interface GatewayTenantResolver {
    /** Returns the verified tenant id, or `null` to fall back to round-robin routing. */
    fun resolve(attributes: Map<String, Any>, route: Route): String?
}

/**
 * Default [GatewayTenantResolver] backed by CoSec 8's verified in-memory [SecurityContext] stored on
 * `ServerWebExchange.attributes` under [SecurityContext.KEY] (zero base64/JSON re-decoding).
 *
 * Trust prerequisite (CoSec `PIP-27` boundary): CoSec's `PipelineGatewayFilter` runs strictly before Spring Cloud
 * Gateway routing and load balancing (`AUTHORIZATION_GATEWAY_FILTER_ORDER < 10000 < 10150`) and binds the verified
 * [SecurityContext] onto the exchange attribute map forwarded via `RequestData.attributes`; no untrusted in-process
 * filter may overwrite [SecurityContext.KEY].
 *
 * Fails closed when no security context is present, when the principal is unauthenticated, or when its id is blank.
 * Maps CoSec's default tenant `(0)` to the route's `wow-default-tenant` metadata or [defaultTenant].
 */
@ExperimentalWowApi
class CoSecGatewayTenantResolver(
    private val defaultTenant: String = Caller.DEFAULT_TENANT,
) : GatewayTenantResolver {
    init {
        require(defaultTenant.isNotBlank()) { "The default tenant must not be blank." }
    }

    override fun resolve(attributes: Map<String, Any>, route: Route): String? {
        val context = attributes[SecurityContext.KEY] as? SecurityContext ?: return null
        val principal = context.principal
        if (!principal.authenticated || principal.id.isBlank()) {
            return null
        }
        val fallback = GatewayAffinityConstants.defaultTenant(route, defaultTenant)
        return context.tenantId.takeUnless { it == SecurityContext.DEFAULT_TENANT_ID } ?: fallback
    }
}
