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
import org.springframework.cloud.gateway.route.Route

/**
 * Shared header names, Spring Cloud Gateway route metadata keys and exchange attribute keys for
 * passive mismatch-hint partition affinity.
 */
@ExperimentalWowApi
object GatewayAffinityConstants {
    /** Optional client-supplied partition key header (consumed and stripped by the gateway by default). */
    const val PARTITION_KEY_HEADER: String = "Wow-Partition-Key"

    /** Internal slow-path mismatch response header emitted by Wow nodes and stripped unconditionally by the gateway. */
    const val ROUTE_HINT_HEADER: String = "Wow-Route-Hint"

    /** Route metadata key opting a route into Wow partition affinity (`true`). */
    const val METADATA_AFFINITY_ENABLED: String = "wow-affinity"

    /** Optional route metadata key overriding the default tenant mapped from CoSec's `(0)` tenant. */
    const val METADATA_DEFAULT_TENANT: String = "wow-default-tenant"

    /** Optional route metadata key controlling affinity for `Accept: text/event-stream` command requests (default `true`). */
    const val METADATA_SSE_ENABLED: String = "wow-affinity-sse"

    /** Optional route metadata key listing comma-separated or list path prefixes excluded from affinity. */
    const val METADATA_EXCLUDE_PATHS: String = "wow-affinity-exclude-paths"

    /** Optional route metadata key controlling whether [PARTITION_KEY_HEADER] is stripped before forwarding (default `true`). */
    const val METADATA_STRIP_PARTITION_KEY: String = "wow-affinity-strip-key"

    /** Exchange attribute storing the active [AffinityAttempt] shared between LoadBalancer and response filter. */
    const val AFFINITY_ATTEMPT_ATTR: String = "me.ahoo.wow.gateway.affinity.ATTEMPT"

    /** Spring Cloud Gateway `RetryGatewayFilterFactory` attribute tracking the current retry iteration. */
    internal const val RETRY_ITERATION_ATTR: String = "retry_iteration"

    internal fun isAffinityEnabled(route: Route): Boolean =
        parseBoolean(route.metadata[METADATA_AFFINITY_ENABLED], defaultValue = false)

    internal fun shouldStripPartitionKey(route: Route): Boolean =
        parseBoolean(route.metadata[METADATA_STRIP_PARTITION_KEY], defaultValue = true)

    internal fun isSseAffinityEnabled(route: Route): Boolean =
        parseBoolean(route.metadata[METADATA_SSE_ENABLED], defaultValue = true)

    internal fun defaultTenant(route: Route, fallback: String): String =
        (route.metadata[METADATA_DEFAULT_TENANT] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

    internal fun excludedPathPrefixes(route: Route): List<String> = when (val raw = route.metadata[METADATA_EXCLUDE_PATHS]) {
        is Collection<*> -> raw.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        is String -> raw.split(',').map(String::trim).filter(String::isNotEmpty)
        else -> emptyList()
    }

    private fun parseBoolean(value: Any?, defaultValue: Boolean): Boolean = when (value) {
        is Boolean -> value
        is String -> when {
            value.equals("true", ignoreCase = true) -> true
            value.equals("false", ignoreCase = true) -> false
            else -> defaultValue
        }
        else -> defaultValue
    }
}
