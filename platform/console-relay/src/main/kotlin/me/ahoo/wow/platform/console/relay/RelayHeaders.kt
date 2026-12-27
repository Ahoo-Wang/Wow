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

package me.ahoo.wow.platform.console.relay

import org.springframework.http.HttpHeaders

/**
 * Shared RFC 9110 §7.6.1 hop-by-hop header handling for HTTP relays (console view-store relay and Insights dataset
 * BFF). Requests strip `host`, `content-length` and the forwarding headers (`Forwarded` and every `X-Forwarded-*`) in
 * addition to hop-by-hop headers; responses keep `content-length` and strip only hop-by-hop headers (plus `proxy-*` and
 * `Connection`-nominated headers).
 *
 * The forwarding headers say where a request came from. What a client of the relay wrote there is no fact the relay
 * vouches for, and the upstream, which trusts the relay, would take it for one: it never leaves the relay.
 */
object RelayHeaders {
    /** Prefix reserved for Wow protocol headers. */
    const val WOW_PREFIX: String = "Wow-"

    /** RFC 9110 §7.6.1 standard hop-by-hop headers (lowercase) stripped on relayed requests and responses. */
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
     * Headers stripped on relayed requests in addition to [HOP_BY_HOP_HEADERS]: `host` (recomputed from target URI),
     * `content-length` (recomputed from relayed body), and the forwarding headers a client may have written,
     * `Forwarded` (RFC 7239) and the common `X-Forwarded-*` ones; [copyRequest] strips any other `X-Forwarded-*` by its
     * prefix.
     */
    val REQUEST_STRIP_HEADERS: Set<String> = HOP_BY_HOP_HEADERS + setOf(
        "host",
        "content-length",
        "forwarded",
        "x-forwarded-for",
        "x-forwarded-host",
        "x-forwarded-proto",
        "x-forwarded-port",
        "x-forwarded-prefix",
    )

    private const val PROXY_PREFIX = "proxy-"
    private const val FORWARDED_PREFIX = "x-forwarded-"

    /** Header names nominated by `Connection` headers in [headers] (RFC 9110 §7.6.1), normalized to lowercase. */
    fun connectionTokens(headers: HttpHeaders): Set<String> =
        headers.get(HttpHeaders.CONNECTION)
            .orEmpty()
            .flatMap { it.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    /**
     * Whether [name] (any case) is hop-by-hop given [connectionTokens]: present in [stripSet], prefixed with `proxy-`,
     * or nominated by a `Connection` header.
     */
    fun isHopByHop(
        name: String,
        connectionTokens: Set<String>,
        stripSet: Set<String> = HOP_BY_HOP_HEADERS,
    ): Boolean {
        val lower = name.lowercase()
        return lower in stripSet || lower.startsWith(PROXY_PREFIX) || lower in connectionTokens
    }

    /**
     * Copies request headers from [source] to [target] when allowed by [forwards] and not stripped
     * ([REQUEST_STRIP_HEADERS], hop-by-hop headers and every `X-Forwarded-*`, whatever [forwards] says).
     */
    fun copyRequest(source: HttpHeaders, target: HttpHeaders, forwards: (String) -> Boolean) {
        val connectionTokens = connectionTokens(source)
        source.forEach { name, values ->
            val stripped = isHopByHop(name, connectionTokens, REQUEST_STRIP_HEADERS) ||
                name.startsWith(FORWARDED_PREFIX, ignoreCase = true)
            if (forwards(name) && !stripped) {
                target.addAll(name, values)
            }
        }
    }

    /** Copies response headers from [source] to [target], stripping hop-by-hop headers while keeping `Content-Length`. */
    fun copyResponse(source: HttpHeaders, target: HttpHeaders) {
        val connectionTokens = connectionTokens(source)
        source.forEach { name, values ->
            if (!isHopByHop(name, connectionTokens, HOP_BY_HOP_HEADERS)) {
                target.addAll(name, values)
            }
        }
    }
}
