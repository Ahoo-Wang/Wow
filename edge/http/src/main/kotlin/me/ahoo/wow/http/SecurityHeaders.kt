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

import io.netty.util.AsciiString
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders

/**
 * Default security response headers emitted directly by Wow's public HTTP routes and global error handler (#9268).
 * Each header is applied only when absent so an explicit header set by a route or upstream filter is preserved.
 *
 * `Strict-Transport-Security` is intentionally omitted here because transport security depends on the deployment's TLS
 * boundary (gateway or Ingress).
 */
internal object SecurityHeaders {
    const val CONTENT_TYPE_OPTIONS: String = "X-Content-Type-Options"
    const val CONTENT_TYPE_OPTIONS_VALUE: String = "nosniff"
    const val FRAME_OPTIONS: String = "X-Frame-Options"
    const val FRAME_OPTIONS_VALUE: String = "DENY"
    const val REFERRER_POLICY: String = "Referrer-Policy"
    const val REFERRER_POLICY_VALUE: String = "no-referrer"
    const val CONTENT_SECURITY_POLICY: String = "Content-Security-Policy"
    const val CONTENT_SECURITY_POLICY_VALUE: String = "default-src 'none'; frame-ancestors 'none'"

    val DEFAULTS: Map<String, String> = linkedMapOf(
        CONTENT_TYPE_OPTIONS to CONTENT_TYPE_OPTIONS_VALUE,
        FRAME_OPTIONS to FRAME_OPTIONS_VALUE,
        REFERRER_POLICY to REFERRER_POLICY_VALUE,
        CONTENT_SECURITY_POLICY to CONTENT_SECURITY_POLICY_VALUE,
    )

    private val CONTENT_TYPE_OPTIONS_ASCII = AsciiString.cached(CONTENT_TYPE_OPTIONS)
    private val CONTENT_TYPE_OPTIONS_VALUE_ASCII = AsciiString.cached(CONTENT_TYPE_OPTIONS_VALUE)
    private val FRAME_OPTIONS_ASCII = AsciiString.cached(FRAME_OPTIONS)
    private val FRAME_OPTIONS_VALUE_ASCII = AsciiString.cached(FRAME_OPTIONS_VALUE)
    private val REFERRER_POLICY_ASCII = AsciiString.cached(REFERRER_POLICY)
    private val REFERRER_POLICY_VALUE_ASCII = AsciiString.cached(REFERRER_POLICY_VALUE)
    private val CONTENT_SECURITY_POLICY_ASCII = AsciiString.cached(CONTENT_SECURITY_POLICY)
    private val CONTENT_SECURITY_POLICY_VALUE_ASCII = AsciiString.cached(CONTENT_SECURITY_POLICY_VALUE)

    /** Sets each default security header on [headers] that is not already present. */
    fun applyDefaults(headers: HttpHeaders) {
        if (headers.getFirst(CONTENT_TYPE_OPTIONS) == null) {
            headers.set(CONTENT_TYPE_OPTIONS, CONTENT_TYPE_OPTIONS_VALUE)
        }
        if (headers.getFirst(FRAME_OPTIONS) == null) {
            headers.set(FRAME_OPTIONS, FRAME_OPTIONS_VALUE)
        }
        if (headers.getFirst(REFERRER_POLICY) == null) {
            headers.set(REFERRER_POLICY, REFERRER_POLICY_VALUE)
        }
        if (headers.getFirst(CONTENT_SECURITY_POLICY) == null) {
            headers.set(CONTENT_SECURITY_POLICY, CONTENT_SECURITY_POLICY_VALUE)
        }
    }

    /** Sets the default security headers on a fresh Reactor Netty response [headers] with cached [AsciiString]s. */
    fun setDefaults(headers: NettyHttpHeaders) {
        headers.set(CONTENT_TYPE_OPTIONS_ASCII, CONTENT_TYPE_OPTIONS_VALUE_ASCII)
        headers.set(FRAME_OPTIONS_ASCII, FRAME_OPTIONS_VALUE_ASCII)
        headers.set(REFERRER_POLICY_ASCII, REFERRER_POLICY_VALUE_ASCII)
        headers.set(CONTENT_SECURITY_POLICY_ASCII, CONTENT_SECURITY_POLICY_VALUE_ASCII)
    }

    /** Wraps [response] so [DEFAULTS] are present in both its [ServerResponse.headers] and the written exchange. */
    fun wrap(response: ServerResponse): ServerResponse =
        if (response is SecurityHeadersResponse) response else SecurityHeadersResponse(response, privateAnswer = false)

    /**
     * [wrap] of the answer of a read (`GET`, `HEAD`), which a cache may keep by a freshness of its own when no header
     * says otherwise (RFC 9111, 4.2.2): one that sets no `Cache-Control` is its caller's, [EntityTags.CACHE_CONTROL].
     */
    fun wrapRead(response: ServerResponse): ServerResponse = SecurityHeadersResponse(response, privateAnswer = true)

    /** Whether [method] is a read's, whose answer a cache may keep: `GET` or `HEAD`. */
    fun isRead(method: HttpMethod): Boolean = method == HttpMethod.GET || method == HttpMethod.HEAD

    /** [applyDefaults], and the `Cache-Control` of a [privateAnswer] that sets none. */
    internal fun applyDefaults(headers: HttpHeaders, privateAnswer: Boolean) {
        applyDefaults(headers)
        if (privateAnswer && headers.getFirst(HttpHeaders.CACHE_CONTROL) == null) {
            headers.set(HttpHeaders.CACHE_CONTROL, EntityTags.CACHE_CONTROL)
        }
    }
}

private class SecurityHeadersResponse(
    private val delegate: ServerResponse,
    private val privateAnswer: Boolean,
) : ServerResponse by delegate {
    override fun headers(): HttpHeaders = HttpHeaders().apply {
        addAll(delegate.headers())
        SecurityHeaders.applyDefaults(this, privateAnswer)
    }

    override fun writeTo(exchange: ServerWebExchange, context: ServerResponse.Context): Mono<Void> {
        exchange.response.beforeCommit {
            SecurityHeaders.applyDefaults(exchange.response.headers, privateAnswer)
            Mono.empty()
        }
        return delegate.writeTo(exchange, context)
    }
}
