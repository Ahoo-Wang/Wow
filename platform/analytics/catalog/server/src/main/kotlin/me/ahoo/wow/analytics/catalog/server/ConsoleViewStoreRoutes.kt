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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.spi.json.WowJson
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeoutException

/** Runtime configuration served to the browser at `GET /console-config.json`. Never exposes `upstreamUrl`. */
internal data class ConsoleConfigResponse(
    val viewStore: ViewStoreConfigResponse,
)

/** Public view store settings read by the browser console. */
internal data class ViewStoreConfigResponse(
    val enabled: Boolean,
    val basePath: String,
)

/**
 * Unauthenticated runtime console config (`GET /console-config.json`) and optional server-side `/view-store/...` relay
 * (registered only when `wow.console.view-store.enabled` is true and `wow.console.view-store.upstream-url` is set).
 */
internal object ConsoleViewStoreRoutes {
    const val CONFIG_PATH: String = "/console-config.json"
    const val VIEW_STORE_PATH: String = "/view-store"

    fun router(properties: ConsoleProperties, webClient: WebClient): RouterFunction<ServerResponse> {
        val viewStore = properties.viewStore
        viewStore.validate()
        val basePath = viewStore.normalizedBasePath()
        val upstreamUrl = viewStore.normalizedUpstreamUrl()
        val configPayload = WowJson.mapper.writeValueAsBytes(
            ConsoleConfigResponse(
                viewStore = ViewStoreConfigResponse(
                    enabled = viewStore.enabled,
                    basePath = basePath,
                ),
            ),
        )
        val configRoute = RouterFunctions.route(RequestPredicates.GET(CONFIG_PATH)) {
            ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .bodyValue(configPayload)
        }
        if (!viewStore.enabled || upstreamUrl == null) {
            return configRoute
        }
        val relay = ViewStoreRelay(upstreamUrl, webClient, viewStore.timeout)
        val relayRoute = RouterFunctions.route(
            RequestPredicates.path(VIEW_STORE_PATH).or(RequestPredicates.path("$VIEW_STORE_PATH/**")),
            relay::forward,
        )
        return configRoute.and(relayRoute)
    }
}

/**
 * Relays `/view-store/...` requests to an internal view store service while forwarding caller and Wow headers,
 * stripping hop-by-hop headers, streaming upstream responses without buffering them in memory, bounding upstream
 * calls in time, and answering unreachable or timed-out upstreams with `502 Bad Gateway` `application/problem+json`.
 */
internal class ViewStoreRelay(
    private val upstreamUrl: String,
    private val webClient: WebClient,
    private val timeout: Duration = ConsoleProperties.ViewStore.DEFAULT_TIMEOUT,
) {
    private val upstreamBaseUri: URI = URI.create(upstreamUrl)
    private val expectedPathPrefix: String =
        "${upstreamBaseUri.rawPath.orEmpty().trimEnd('/')}${ConsoleViewStoreRoutes.VIEW_STORE_PATH}"

    fun forward(request: ServerRequest): Mono<ServerResponse> {
        val rawPath = request.uri().rawPath
        val targetUri = resolveTargetUri(rawPath, request.uri().rawQuery)
            ?: return problemResponse(HttpStatus.BAD_REQUEST, "Invalid view store path.")
        val method = request.method()
        val spec = webClient
            .method(method)
            .uri(targetUri)
            .headers { copyRequestHeaders(request.headers().asHttpHeaders(), it) }
        if (method == HttpMethod.GET || method == HttpMethod.HEAD || method == HttpMethod.OPTIONS) {
            return sendUpstream(spec, method, rawPath)
        }
        return request.bodyToMono(ByteArray::class.java)
            .defaultIfEmpty(EMPTY_BODY)
            .flatMap { body ->
                val withBody = if (body.isNotEmpty()) spec.bodyValue(body) else spec
                sendUpstream(withBody, method, rawPath)
            }
    }

    internal fun resolveTargetUri(rawPath: String, rawQuery: String?): URI? {
        if (!isSafeViewStorePath(rawPath)) return null
        val candidate = if (rawQuery != null) "$upstreamUrl$rawPath?$rawQuery" else "$upstreamUrl$rawPath"
        val targetUri = runCatching { URI.create(candidate) }.getOrNull() ?: return null
        val normalized = targetUri.normalize()
        val normalizedPath = normalized.rawPath ?: return null
        val contained = normalized.scheme == upstreamBaseUri.scheme &&
            normalized.host == upstreamBaseUri.host &&
            normalized.port == upstreamBaseUri.port &&
            (normalizedPath == expectedPathPrefix || normalizedPath.startsWith("$expectedPathPrefix/"))
        return targetUri.takeIf { contained }
    }

    private fun sendUpstream(
        spec: WebClient.RequestHeadersSpec<*>,
        method: HttpMethod,
        rawPath: String,
    ): Mono<ServerResponse> {
        val deadlineNanos = System.nanoTime() + timeout.toNanos()
        val remaining: () -> Mono<Long> = {
            val leftNanos = deadlineNanos - System.nanoTime()
            if (leftNanos <= 0L) {
                Mono.error(TimeoutException("The view store service timed out."))
            } else {
                Mono.delay(Duration.ofNanos(leftNanos))
            }
        }
        return spec.retrieve()
            .onStatus({ true }) { Mono.empty() }
            .toEntityFlux(DataBuffer::class.java)
            .timeout(Mono.defer(remaining))
            .flatMap { upstream -> toServerResponse(method, rawPath, upstream, remaining) }
            .onErrorResume { failure ->
                logger.warn(failure) { "View store relay failed for $method $rawPath" }
                val detail = if (failure is TimeoutException) {
                    "The view store service timed out."
                } else {
                    "The view store service is unreachable."
                }
                problemResponse(HttpStatus.BAD_GATEWAY, detail)
            }
    }

    private fun toServerResponse(
        method: HttpMethod,
        rawPath: String,
        upstream: ResponseEntity<Flux<DataBuffer>>,
        remaining: () -> Mono<Long>,
    ): Mono<ServerResponse> {
        val status = upstream.statusCode
        val builder = ServerResponse.status(status)
            .headers { copyResponseHeaders(upstream.headers, it) }
        val body = upstream.body
        if (body == null || hasNoResponseBody(method, status)) {
            return (body?.doOnNext(DataBufferUtils::release)?.then()?.timeout(Mono.defer(remaining)) ?: Mono.empty())
                .then(builder.build())
        }
        val bounded = body
            .timeout(Mono.defer(remaining)) { Mono.defer(remaining) }
            .doOnError { failure ->
                logger.warn(failure) { "View store relay stream failed for $method $rawPath" }
            }
            .doOnDiscard(DataBuffer::class.java, DataBufferUtils::release)
        return builder.body(BodyInserters.fromDataBuffers(bounded))
    }

    private fun hasNoResponseBody(method: HttpMethod, status: HttpStatusCode): Boolean =
        method == HttpMethod.HEAD ||
            status.isSameCodeAs(HttpStatus.NO_CONTENT) ||
            status.isSameCodeAs(HttpStatus.NOT_MODIFIED)

    private fun problemResponse(status: HttpStatus, detail: String): Mono<ServerResponse> {
        val problem = Problem.ofStatus(status, detail)
        return ServerResponse.status(problem.status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .bodyValue(problem.body())
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private val EMPTY_BODY = ByteArray(0)
        private const val WOW_HEADER_PREFIX = "wow-"

        private val FORWARDED_REQUEST_HEADERS: Set<String> = setOf(
            "authorization",
            "cosec-identity",
            "cosec-device-id",
            "cosec-space-id",
            "content-type",
            "accept",
            "if-match",
            "if-none-match",
            "last-event-id",
            "traceparent",
            "tracestate",
        )

        private val HOP_BY_HOP_HEADERS: Set<String> = setOf(
            "host",
            "connection",
            "keep-alive",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "content-length",
        )

        private fun isHopByHop(lowerName: String, connectionTokens: Set<String>): Boolean =
            lowerName in HOP_BY_HOP_HEADERS ||
                lowerName.startsWith("proxy-") ||
                lowerName in connectionTokens

        private fun connectionHeaderTokens(headers: HttpHeaders): Set<String> =
            headers.get(HttpHeaders.CONNECTION)
                .orEmpty()
                .flatMap { it.split(',') }
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()

        private fun copyRequestHeaders(source: HttpHeaders, target: HttpHeaders) {
            val connectionTokens = connectionHeaderTokens(source)
            source.forEach { name, values ->
                val lower = name.lowercase()
                if (isHopByHop(lower, connectionTokens)) return@forEach
                if (lower in FORWARDED_REQUEST_HEADERS || lower.startsWith(WOW_HEADER_PREFIX)) {
                    target.addAll(name, values)
                }
            }
        }

        private fun copyResponseHeaders(source: HttpHeaders, target: HttpHeaders) {
            val connectionTokens = connectionHeaderTokens(source)
            source.forEach { name, values ->
                if (!isHopByHop(name.lowercase(), connectionTokens)) {
                    target.addAll(name, values)
                }
            }
        }

        private fun isSafeViewStorePath(rawPath: String): Boolean {
            if (rawPath != ConsoleViewStoreRoutes.VIEW_STORE_PATH &&
                !rawPath.startsWith("${ConsoleViewStoreRoutes.VIEW_STORE_PATH}/")
            ) {
                return false
            }
            if (rawPath.contains('\\') || rawPath.any { it.isISOControl() }) {
                return false
            }
            return rawPath.split('/').all { segment ->
                val decoded = runCatching {
                    URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8)
                }.getOrNull() ?: return false
                val base = decoded.substringBefore(';')
                base != ".." &&
                    base != "." &&
                    !decoded.contains('/') &&
                    !decoded.contains('\\') &&
                    decoded.none { it.isISOControl() }
            }
        }
    }
}
