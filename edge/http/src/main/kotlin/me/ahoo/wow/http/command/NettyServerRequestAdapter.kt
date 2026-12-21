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

package me.ahoo.wow.http.command

import io.netty.handler.codec.http.HttpHeaderNames
import me.ahoo.wow.api.annotation.InternalWowApi
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpCookie
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRange
import org.springframework.http.MediaType
import org.springframework.http.codec.HttpMessageReader
import org.springframework.http.codec.multipart.Part
import org.springframework.http.server.RequestPath
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.util.CollectionUtils
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.WebDataBinder
import org.springframework.web.reactive.accept.ApiVersionStrategy
import org.springframework.web.reactive.function.BodyExtractor
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebSession
import org.springframework.web.util.UriBuilder
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServerRequest
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.Charset
import java.security.Principal
import java.util.Locale
import java.util.Optional
import java.util.OptionalLong
import java.util.function.Consumer
import io.netty.handler.codec.http.HttpHeaders as NettyHttpHeaders

/**
 * Thrown by [NettyServerRequestAdapter] when a custom `CallerResolver` accesses a WebFlux exchange-backed feature
 * (`exchange()`, `session()`, `principal()`, body/form/multipart readers). Caught by [FastCommandHandler] before the
 * request body is read so the host can latch the fast path off and delegate cleanly to WebFlux.
 */
@InternalWowApi
class ExchangeRequiredException : RuntimeException("WebFlux ServerWebExchange is required.", null, false, false)

/**
 * Lightweight [ServerRequest] adapter over a Reactor Netty [HttpServerRequest] for custom `CallerResolver`s on the
 * fast command ingress path. Supports headers, method, URI/path, path variables, cookies, and remote/local addresses
 * with lazy allocations; any call requiring a WebFlux [ServerWebExchange] throws [ExchangeRequiredException].
 */
internal class NettyServerRequestAdapter(
    private val request: HttpServerRequest,
    private val idVariable: String?,
    private val aggregateId: String?,
) : ServerRequest {
    private var cachedHeaders: ServerRequest.Headers? = null
    private var cachedUri: URI? = null
    private var cachedCookies: MultiValueMap<String, HttpCookie>? = null
    private var cachedAttributes: MutableMap<String, Any>? = null
    private var cachedPathVariables: Map<String, String>? = null

    override fun method(): HttpMethod = HttpMethod.valueOf(request.method().name())

    override fun path(): String = request.uri()

    override fun uri(): URI = cachedUri ?: buildUri().also { cachedUri = it }

    override fun uriBuilder(): UriBuilder = UriComponentsBuilder.fromUri(uri())

    override fun requestPath(): RequestPath = RequestPath.parse(request.uri(), "")

    override fun headers(): ServerRequest.Headers = cachedHeaders ?: NettyHeadersAdapter(request.requestHeaders())
        .also { cachedHeaders = it }

    override fun cookies(): MultiValueMap<String, HttpCookie> = cachedCookies ?: buildCookies().also {
        cachedCookies = it
    }

    override fun remoteAddress(): Optional<InetSocketAddress> = Optional.ofNullable(request.remoteAddress())

    override fun localAddress(): Optional<InetSocketAddress> = Optional.ofNullable(request.hostAddress())

    override fun attributes(): MutableMap<String, Any> = cachedAttributes ?: LinkedHashMap<String, Any>()
        .also { cachedAttributes = it }

    override fun queryParams(): MultiValueMap<String, String> = EMPTY_QUERY_PARAMS

    override fun pathVariables(): Map<String, String> = cachedPathVariables ?: (
        if (idVariable != null && aggregateId != null) {
            mapOf(idVariable to aggregateId)
        } else {
            emptyMap()
        }
        ).also { cachedPathVariables = it }

    override fun apiVersionStrategy(): ApiVersionStrategy? = null

    override fun messageReaders(): List<HttpMessageReader<*>> = throw ExchangeRequiredException()

    override fun <T : Any> body(extractor: BodyExtractor<T, in ServerHttpRequest>): T =
        throw ExchangeRequiredException()

    override fun <T : Any> body(
        extractor: BodyExtractor<T, in ServerHttpRequest>,
        hints: Map<String, Any>,
    ): T = throw ExchangeRequiredException()

    override fun <T : Any> bodyToMono(elementClass: Class<out T>): Mono<T> = throw ExchangeRequiredException()

    override fun <T : Any> bodyToMono(typeReference: ParameterizedTypeReference<T>): Mono<T> =
        throw ExchangeRequiredException()

    override fun <T : Any> bodyToFlux(elementClass: Class<out T>): Flux<T> = throw ExchangeRequiredException()

    override fun <T : Any> bodyToFlux(typeReference: ParameterizedTypeReference<T>): Flux<T> =
        throw ExchangeRequiredException()

    override fun <T : Any> bind(bindType: Class<T>, dataBinderCustomizer: Consumer<WebDataBinder>): Mono<T> =
        throw ExchangeRequiredException()

    override fun session(): Mono<WebSession> = throw ExchangeRequiredException()

    override fun principal(): Mono<out Principal> = throw ExchangeRequiredException()

    override fun formData(): Mono<MultiValueMap<String, String>> = throw ExchangeRequiredException()

    override fun multipartData(): Mono<MultiValueMap<String, Part>> = throw ExchangeRequiredException()

    override fun exchange(): ServerWebExchange = throw ExchangeRequiredException()

    private fun buildUri(): URI {
        val host = request.requestHeaders().get(HttpHeaderNames.HOST)
        val scheme = request.scheme()
        return if (!host.isNullOrBlank()) {
            URI.create("$scheme://$host${request.uri()}")
        } else {
            URI.create(request.uri())
        }
    }

    private fun buildCookies(): MultiValueMap<String, HttpCookie> {
        val nettyCookies = request.cookies()
        if (nettyCookies.isEmpty()) return EMPTY_COOKIES
        val map = LinkedMultiValueMap<String, HttpCookie>(nettyCookies.size)
        for ((name, set) in nettyCookies) {
            val cookieName = name.toString()
            for (cookie in set) {
                map.add(cookieName, HttpCookie(cookieName, cookie.value()))
            }
        }
        return CollectionUtils.unmodifiableMultiValueMap(map)
    }

    private class NettyHeadersAdapter(
        private val headers: NettyHttpHeaders,
    ) : ServerRequest.Headers {
        private var springHeaders: HttpHeaders? = null

        override fun firstHeader(headerName: String): String? = headers.get(headerName)

        override fun header(headerName: String): List<String> = headers.getAll(headerName)

        override fun asHttpHeaders(): HttpHeaders = springHeaders ?: HttpHeaders().apply {
            val iterator = headers.iteratorAsString()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                add(entry.key, entry.value)
            }
        }.let(HttpHeaders::readOnlyHttpHeaders).also { springHeaders = it }

        override fun accept(): List<MediaType> = asHttpHeaders().accept

        override fun acceptCharset(): List<Charset> = asHttpHeaders().acceptCharset

        override fun acceptLanguage(): List<Locale.LanguageRange> = asHttpHeaders().acceptLanguage

        override fun contentLength(): OptionalLong {
            val len = asHttpHeaders().contentLength
            return if (len >= 0) OptionalLong.of(len) else OptionalLong.empty()
        }

        override fun contentType(): Optional<MediaType> = Optional.ofNullable(asHttpHeaders().contentType)

        override fun host(): InetSocketAddress? = asHttpHeaders().host

        override fun range(): List<HttpRange> = asHttpHeaders().range
    }

    private companion object {
        val EMPTY_QUERY_PARAMS: MultiValueMap<String, String> =
            CollectionUtils.unmodifiableMultiValueMap(LinkedMultiValueMap())
        val EMPTY_COOKIES: MultiValueMap<String, HttpCookie> =
            CollectionUtils.unmodifiableMultiValueMap(LinkedMultiValueMap())
    }
}
