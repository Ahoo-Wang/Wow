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

import io.netty.channel.ChannelOption
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.client.ExchangeStrategies
import org.springframework.web.reactive.function.client.WebClient
import reactor.netty.http.client.HttpClient
import java.time.Duration

/**
 * Shared Reactor Netty [WebClient] factory used by all platform console hosts (Ops, Analytics Catalog, and Wow
 * Insights) for view-store relays and the Insights federated dataset BFF:
 * - Never follows 3xx redirects (`followRedirect(false)`) so caller credentials and `CoSec-Identity` are never sent to
 *   a redirected target.
 * - Disables transparent decompression (`compress(false)`) so relayed gzip responses preserve raw bytes,
 *   `Content-Encoding`, and `Content-Length`.
 * - Disables JVM system proxies (`noProxy()`) so relayed caller credentials never leak to `-Dhttp.proxyHost`.
 * - Disables Reactor Netty's own retry on a connection reset (`disableRetry(true)`), so whether a request is sent again
 *   is decided in one place: [HttpRelay] sends a `GET` or `HEAD` again once, by its method and within its deadline, and
 *   a dataset directory read, which does not go through it, is never sent again.
 * - Clamps positive connect timeouts to at least 1 ms so sub-millisecond durations never become Netty's `0` (infinite).
 */
object RelayHttpClients {
    val DEFAULT_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)

    internal fun connectTimeoutMillis(connectTimeout: Duration): Int {
        require(!connectTimeout.isZero && !connectTimeout.isNegative) {
            "Relay connect timeout must be positive."
        }
        return connectTimeout.toMillis().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    /** Builds a [ReactorClientHttpConnector] applying identical relay hardening with or without [resourceFactory]. */
    fun connector(
        connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        responseTimeout: Duration? = null,
        resourceFactory: ReactorResourceFactory? = null,
    ): ReactorClientHttpConnector {
        val connectTimeoutMs = connectTimeoutMillis(connectTimeout)
        val configure: (HttpClient) -> HttpClient = { client ->
            var configured = client
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, connectTimeoutMs)
                .followRedirect(false)
                .compress(false)
                .noProxy()
                .disableRetry(true)
            if (responseTimeout != null) {
                configured = configured.responseTimeout(responseTimeout)
            }
            configured
        }
        return if (resourceFactory != null) {
            ReactorClientHttpConnector(resourceFactory, configure)
        } else {
            ReactorClientHttpConnector(configure(HttpClient.create()))
        }
    }

    /** Builds a hardened relay [WebClient], optionally configuring codec [maxInMemorySize]. */
    fun webClient(
        connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        responseTimeout: Duration? = null,
        resourceFactory: ReactorResourceFactory? = null,
        maxInMemorySize: Int? = null,
    ): WebClient {
        val builder = WebClient.builder().clientConnector(connector(connectTimeout, responseTimeout, resourceFactory))
        if (maxInMemorySize != null) {
            builder.exchangeStrategies(
                ExchangeStrategies.builder()
                    .codecs { codecs -> codecs.defaultCodecs().maxInMemorySize(maxInMemorySize) }
                    .build(),
            )
        }
        return builder.build()
    }
}
