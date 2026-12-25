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

package me.ahoo.wow.http

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import org.springframework.http.HttpHeaders

/**
 * Pure header sets and RFC 9110 §7.6.1 hop-by-hop rules shared across the public port, its internal-header filter,
 * and HTTP relays (`FederatedDatasetBff` and `ConsoleViewStoreRoutes`).
 *
 * Each relay keeps its own forwarding policy (denylist in `FederatedDatasetBff`, allowlist in
 * `ConsoleViewStoreRoutes`); only the header sets and `Connection`-nominated hop-by-hop predicate live here.
 */
@InternalWowApi
object RelayHeaders {
    /** The prefix of Wow's headers, which no other header may take on the public port. */
    const val WOW_PREFIX: String = "Wow-"

    /** The `Wow-` headers the public port takes from a client, whatever else a host lists. */
    val PUBLIC_WOW_HEADERS: List<String> = listOf(
        WowHeaders.REQUEST_ID,
        WowHeaders.WAIT,
        WowHeaders.WAIT_TIMEOUT,
        WowHeaders.SCOPE,
        WowHeaders.SPACE,
        DevelopmentHeaders.USER,
        DevelopmentHeaders.OWNER,
        DevelopmentHeaders.ROLES,
        DevelopmentHeaders.TENANT,
        DevelopmentHeaders.APP,
    )

    /** Lowercase [PUBLIC_WOW_HEADERS] for case-insensitive lookup. */
    val PUBLIC_WOW_HEADERS_LOWER: Set<String> = PUBLIC_WOW_HEADERS.mapTo(HashSet()) { it.lowercase() }

    /** The `Wow-` headers taken on the internal port alone, refused on every public route and relay. */
    val INTERNAL_WOW_HEADERS: List<String> = listOf(
        WowHeaders.CALL,
        WowHeaders.REVEAL,
        WowHeaders.SERVICE,
    )

    /** Lowercase [INTERNAL_WOW_HEADERS] for case-insensitive lookup. */
    val INTERNAL_WOW_HEADERS_LOWER: Set<String> = INTERNAL_WOW_HEADERS.mapTo(HashSet()) { it.lowercase() }

    /** RFC 9110 §7.6.1 standard hop-by-hop headers (lowercase) stripped on relayed responses and requests. */
    val HOP_BY_HOP_HEADERS: Set<String> = setOf(
        "connection",
        "keep-alive",
        "proxy-authenticate",
        "proxy-authorization",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
    )

    /**
     * Headers stripped on relayed requests in addition to [HOP_BY_HOP_HEADERS]: `host` (recomputed from the target
     * URI) and `content-length` (recomputed from the relayed body).
     */
    val REQUEST_STRIP_HEADERS: Set<String> = HOP_BY_HOP_HEADERS + setOf("host", "content-length")

    /** Header names nominated by `Connection` headers in [headers] (RFC 9110 §7.6.1), normalized to lowercase. */
    fun connectionTokens(headers: HttpHeaders): Set<String> =
        headers.get(HttpHeaders.CONNECTION)
            .orEmpty()
            .flatMap { it.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    /**
     * Whether [name] (any case) is hop-by-hop given [connectionTokens]: present in [stripSet], prefixed with
     * `proxy-`, or nominated by a `Connection` header.
     */
    fun isHopByHop(
        name: String,
        connectionTokens: Set<String>,
        stripSet: Set<String> = HOP_BY_HOP_HEADERS,
    ): Boolean {
        val lower = name.lowercase()
        return lower in stripSet || lower.startsWith(PROXY_PREFIX) || lower in connectionTokens
    }

    private const val PROXY_PREFIX = "proxy-"
}
