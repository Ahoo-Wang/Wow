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

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.server.HandlerFilterFunction
import org.springframework.web.reactive.function.server.HandlerFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.TreeSet

/**
 * Shared public-port request guard and security-header wrapper for platform relays:
 *
 * Refusal order is fixed so header iteration order never changes the response:
 * 1. Any [WowHeaders.INTERNAL] header (case-insensitive, even if nominated in `Connection`): 403 `wow.auth.forbidden`.
 * 2. Any other `Wow-` header not in [WowHeaders.CLIENT] (case-insensitive, even if nominated in `Connection`):
 *    400 `wow.request.malformed`.
 * 3. Any duplicate `Wow-` header other than `Wow-Scope`: 400 `wow.request.malformed`.
 * 4. Unsafe raw path or matrix parameter ([RelayPaths.isUnsafe]): 400 `wow.request.malformed`.
 *
 * Every response (normal and refused) receives default security headers (`X-Content-Type-Options`, `X-Frame-Options`,
 * `Referrer-Policy`, `Content-Security-Policy`) when absent, and forwards discard cleanup for unwritten bodies.
 */
class RelayGuard(
    private val invalidPathDetail: String = "Invalid relay path.",
) : HandlerFilterFunction<ServerResponse, ServerResponse> {
    override fun filter(request: ServerRequest, next: HandlerFunction<ServerResponse>): Mono<ServerResponse> {
        val refusal = refusalOf(request)
        val response = refusal ?: next.handle(request)
        return response
            .map(::wrapSecurityHeaders)
            .doOnDiscard(ServerResponse::class.java) { (it as? DiscardableResponse)?.discardBody() }
    }

    private fun refusalOf(request: ServerRequest): Mono<ServerResponse>? {
        val headers = request.headers().asHttpHeaders()
        val headerNames = headers.headerNames()
        headerNames.firstOrNull { it in INTERNAL_HEADERS }?.let { name ->
            return RelayProblems.respondCode(
                FrameworkCodes.AUTH_FORBIDDEN,
                "$name is taken on the internal port alone, never on the public one.",
            )
        }
        headerNames.firstOrNull { name ->
            name.startsWith(RelayHeaders.WOW_PREFIX, ignoreCase = true) && name !in CLIENT_HEADERS
        }?.let { name ->
            return RelayProblems.respondCode(
                FrameworkCodes.REQUEST_MALFORMED,
                "$name is not a header of Wow's that a client sends.",
            )
        }
        headerNames.firstOrNull { name ->
            name.startsWith(RelayHeaders.WOW_PREFIX, ignoreCase = true) &&
                !name.equals(WowHeaders.SCOPE, ignoreCase = true) &&
                (headers[name]?.size ?: 0) > 1
        }?.let { name ->
            val lines = headers[name]?.size ?: 0
            return RelayProblems.respondCode(
                FrameworkCodes.REQUEST_MALFORMED,
                "$name is given $lines times; it is given once.",
            )
        }
        if (RelayPaths.isUnsafe(request.uri().rawPath)) {
            return RelayProblems.respondCode(FrameworkCodes.REQUEST_MALFORMED, invalidPathDetail)
        }
        return null
    }

    companion object {
        private const val CONTENT_TYPE_OPTIONS = "X-Content-Type-Options"
        private const val CONTENT_TYPE_OPTIONS_VALUE = "nosniff"
        private const val FRAME_OPTIONS = "X-Frame-Options"
        private const val FRAME_OPTIONS_VALUE = "DENY"
        private const val REFERRER_POLICY = "Referrer-Policy"
        private const val REFERRER_POLICY_VALUE = "no-referrer"
        private const val CONTENT_SECURITY_POLICY = "Content-Security-Policy"
        private const val CONTENT_SECURITY_POLICY_VALUE = "default-src 'none'; frame-ancestors 'none'"

        private val INTERNAL_HEADERS: Set<String> =
            WowHeaders.INTERNAL.toCollection(TreeSet(String.CASE_INSENSITIVE_ORDER))

        private val CLIENT_HEADERS: Set<String> =
            WowHeaders.CLIENT.toCollection(TreeSet(String.CASE_INSENSITIVE_ORDER))

        /** Applies default security headers to [headers] when absent. */
        fun applySecurityHeaders(headers: HttpHeaders) {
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

        /** Wraps [response] so default security headers appear on both its headers view and written exchange. */
        fun wrapSecurityHeaders(response: ServerResponse): ServerResponse =
            if (response is SecurityHeadersResponse) response else SecurityHeadersResponse(response)
    }
}

private class SecurityHeadersResponse(
    private val delegate: ServerResponse,
) : ServerResponse by delegate, DiscardableResponse {
    override fun discardBody() {
        (delegate as? DiscardableResponse)?.discardBody()
    }

    override fun headers(): HttpHeaders = HttpHeaders().apply {
        addAll(delegate.headers())
        RelayGuard.applySecurityHeaders(this)
    }

    override fun writeTo(exchange: ServerWebExchange, context: ServerResponse.Context): Mono<Void> {
        exchange.response.beforeCommit {
            RelayGuard.applySecurityHeaders(exchange.response.headers)
            Mono.empty()
        }
        return delegate.writeTo(exchange, context)
    }
}
