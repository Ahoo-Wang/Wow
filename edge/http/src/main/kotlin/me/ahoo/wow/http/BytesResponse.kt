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

import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseCookie
import org.springframework.util.CollectionUtils
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * A lightweight [ServerResponse] for pre-serialized JSON bytes: avoids `DefaultServerResponseBuilder`,
 * `DefaultEntityResponseBuilder`, `LinkedCaseInsensitiveMap` header copies, `bodyValueAndAwait` suspension, and
 * WebFlux `HttpMessageWriter` resolution on every response.
 */
internal fun jsonBytesResponse(
    statusCode: HttpStatusCode,
    body: ByteArray,
    extraHeaderName: String? = null,
    extraHeaderValue: String? = null,
): ServerResponse = BytesServerResponse(
    statusCode = statusCode,
    contentType = MediaType.APPLICATION_JSON,
    contentTypeValue = MediaType.APPLICATION_JSON_VALUE,
    body = body,
    extraHeaderName = extraHeaderName,
    extraHeaderValue = extraHeaderValue,
)

/**
 * A lightweight [ServerResponse] for pre-serialized `application/problem+json` bytes with optional extra header
 * (such as `Retry-After`).
 */
internal fun problemBytesResponse(
    statusCode: HttpStatusCode,
    body: ByteArray,
    extraHeaderName: String? = null,
    extraHeaderValue: String? = null,
    secondHeaderName: String? = null,
    secondHeaderValue: String? = null,
): ServerResponse = BytesServerResponse(
    statusCode = statusCode,
    contentType = MediaType.APPLICATION_PROBLEM_JSON,
    contentTypeValue = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
    body = body,
    extraHeaderName = extraHeaderName,
    extraHeaderValue = extraHeaderValue,
    secondHeaderName = secondHeaderName,
    secondHeaderValue = secondHeaderValue,
)

internal class BytesServerResponse(
    private val statusCode: HttpStatusCode,
    private val contentType: MediaType,
    private val contentTypeValue: String,
    private val body: ByteArray,
    private val extraHeaderName: String? = null,
    private val extraHeaderValue: String? = null,
    private val secondHeaderName: String? = null,
    private val secondHeaderValue: String? = null,
) : ServerResponse {
    override fun statusCode(): HttpStatusCode = statusCode

    override fun headers(): HttpHeaders {
        if (extraHeaderName == null && secondHeaderName == null) {
            if (contentType === MediaType.APPLICATION_JSON) return JSON_HEADERS
            if (contentType === MediaType.APPLICATION_PROBLEM_JSON) return PROBLEM_JSON_HEADERS
        }
        val headers = HttpHeaders()
        headers.contentType = contentType
        if (extraHeaderName != null && extraHeaderValue != null) {
            headers.set(extraHeaderName, extraHeaderValue)
        }
        if (secondHeaderName != null && secondHeaderValue != null) {
            headers.set(secondHeaderName, secondHeaderValue)
        }
        return HttpHeaders.readOnlyHttpHeaders(headers)
    }

    override fun cookies(): MultiValueMap<String, ResponseCookie> = EMPTY_COOKIES

    override fun writeTo(exchange: ServerWebExchange, context: ServerResponse.Context): Mono<Void> {
        val response = exchange.response
        response.statusCode = statusCode
        val headers = response.headers
        headers.set(HttpHeaders.CONTENT_TYPE, contentTypeValue)
        if (extraHeaderName != null && extraHeaderValue != null) {
            headers.set(extraHeaderName, extraHeaderValue)
        }
        if (secondHeaderName != null && secondHeaderValue != null) {
            headers.set(secondHeaderName, secondHeaderValue)
        }
        headers.contentLength = body.size.toLong()
        if (exchange.request.method == HttpMethod.HEAD || body.isEmpty()) {
            return response.setComplete()
        }
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)))
    }

    private companion object {
        val JSON_HEADERS: HttpHeaders = HttpHeaders.readOnlyHttpHeaders(
            HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON },
        )
        val PROBLEM_JSON_HEADERS: HttpHeaders = HttpHeaders.readOnlyHttpHeaders(
            HttpHeaders().apply { contentType = MediaType.APPLICATION_PROBLEM_JSON },
        )
        val EMPTY_COOKIES: MultiValueMap<String, ResponseCookie> =
            CollectionUtils.unmodifiableMultiValueMap(LinkedMultiValueMap())
    }
}
