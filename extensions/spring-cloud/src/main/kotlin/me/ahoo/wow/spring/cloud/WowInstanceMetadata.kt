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

import me.ahoo.wow.api.annotation.ExperimentalWowApi
import org.springframework.cloud.client.ServiceInstance
import java.net.URI
import java.net.URISyntaxException

/**
 * The metadata a Wow node's instance carries in a Spring Cloud service registry: the [SERVICE] it is a
 * node of, and the [INTERNAL_HOST] and [INTERNAL_PORT] of the address it advertises to the nodes of its service, where
 * its internal port takes its peers' calls, so the registry and the node's membership name one address. The keys have
 * dashes, not dots: Consul takes no dot in a metadata key.
 *
 * A node of a service with wow-spring-cloud on its class path registers them itself; an instance registered otherwise
 * names them in its registry's own metadata configuration (`cosky.registry.metadata.*`,
 * `spring.cloud.consul.discovery.metadata.*`, `eureka.instance.metadata-map.*`,
 * `spring.cloud.nacos.discovery.metadata.*`, ...).
 */
@ExperimentalWowApi
object WowInstanceMetadata {
    /** The service the instance is a node of, its `wow.service` (else `spring.application.name`). */
    const val SERVICE: String = "wow-service"

    /** The node id of the instance (`wow.node.id`), so peers resolve a wait's origin directly by node id (#7856). */
    const val NODE: String = "wow-node"

    /** The host of the node's internal address, `wow.node.address`'s or its default; the instance's host when absent. */
    const val INTERNAL_HOST: String = "wow-internal-host"

    /** The port of the node's internal address. */
    const val INTERNAL_PORT: String = "wow-internal-port"

    private const val MAX_PORT = 65535

    /**
     * The metadata of a node of [service] whose internal [address] is `host:port` or `[ipv6]:port`, and optional
     * [node] id.
     */
    @JvmStatic
    @JvmOverloads
    fun of(service: String, address: String, node: String? = null): Map<String, String> {
        val (host, port) = parseAddress(address)
            ?: throw IllegalArgumentException("A node's internal address is host:port: $address")
        return linkedMapOf(SERVICE to service, INTERNAL_HOST to host, INTERNAL_PORT to port.toString()).apply {
            node?.trim()?.takeIf { it.isNotEmpty() }?.let { put(NODE, it) }
        }
    }

    /** The node id [instance] registered in its metadata ([NODE]), or null when absent or blank. */
    @JvmStatic
    fun nodeOf(instance: ServiceInstance): String? =
        instance.metadata.orEmpty()[NODE]?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * The base URL of the internal port of [instance], `http://host:port`: the host its metadata names, else the
     * instance's own, and the port its metadata names; null when its metadata names no valid port or host.
     */
    @JvmStatic
    fun internalUrlOf(instance: ServiceInstance): URI? {
        val metadata = instance.metadata.orEmpty()
        val port = metadata[INTERNAL_PORT]?.let(::portOf) ?: return null
        val host = (metadata[INTERNAL_HOST]?.takeIf { it.isNotBlank() } ?: instance.host)
            .trim().removePrefix("[").removeSuffix("]").takeIf { it.isNotEmpty() }
            ?: return null
        // The constructor brackets an IPv6 literal; a malformed or non-server host returns null.
        return try {
            URI("http", null, host, port, null, null, null)
                .takeIf { it.userInfo == null && it.host != null }
        } catch (_: URISyntaxException) {
            null
        }
    }

    private fun parseAddress(address: String): Pair<String, Int>? = try {
        val uri = URI("http://$address")
        val host = uri.host?.removePrefix("[")?.removeSuffix("]")
        val valid = uri.rawAuthority == address && uri.rawUserInfo == null
        if (valid && !host.isNullOrBlank() && uri.port in 1..MAX_PORT) {
            host to uri.port
        } else {
            null
        }
    } catch (_: URISyntaxException) {
        null
    }

    private fun portOf(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..MAX_PORT }
}
