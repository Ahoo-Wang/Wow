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

package me.ahoo.wow.platform.console

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.spi.json.WowJson
import org.springframework.core.env.Environment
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
object ConsoleViewStoreRoutes {
    const val CONFIG_PATH: String = "/console-config.json"
    const val VIEW_STORE_PATH: String = "/view-store"

    /**
     * The routes of a console server of [environment]. The relay is a route of its public port: it forwards the
     * headers it names and no other, refuses a `Wow-` header it does not name, such as the internal port's, and
     * leaves out the `CoSec-Identity` of a request unless the server believes it itself, behind a CoSec gateway
     * (`cosec.pipeline.mode=gateway`) or as a host whose callers come from it (`cosec.pipeline.caller=forwarded-identity`):
     * anywhere else it is the client's own.
     */
    fun router(
        properties: ConsoleProperties,
        webClient: WebClient,
        environment: Environment,
    ): RouterFunction<ServerResponse> {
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
        val relay = ViewStoreRelay(upstreamUrl, webClient, viewStore.timeout, believesIdentity(environment))
        val relayRoute = RouterFunctions.route(
            RequestPredicates.path(VIEW_STORE_PATH).or(RequestPredicates.path("$VIEW_STORE_PATH/**")),
            relay::forward,
        )
        return configRoute.and(relayRoute)
    }

    private fun believesIdentity(environment: Environment): Boolean {
        fun letters(value: String?) = value.orEmpty().filter(Char::isLetterOrDigit).lowercase()
        fun holds(key: String, value: String) = letters(environment.getProperty(key)) == letters(value)
        return environment.getProperty("cosec.enabled", "true").equals("true", ignoreCase = true) &&
            (holds("cosec.pipeline.mode", "gateway") || holds("cosec.pipeline.caller", "forwarded-identity"))
    }
}

/**
 * Relays `/view-store/...` requests to an internal view store service while forwarding the caller headers and the `Wow-`
 * headers a client may send, refusing any other `Wow-` header as a service's public port does, stripping hop-by-hop headers, streaming upstream responses without buffering them in memory, bounding upstream
 * calls in time, and answering unreachable or timed-out upstreams with `502 Bad Gateway` `application/problem+json`.
 */
internal class ViewStoreRelay(
    private val upstreamUrl: String,
    private val webClient: WebClient,
    private val timeout: Duration = ConsoleProperties.ViewStore.DEFAULT_TIMEOUT,
    /** Whether the `CoSec-Identity` of a request is forwarded: the server takes its callers from it. */
    private val forwardsIdentity: Boolean = false,
) {
    private val upstreamBaseUri: URI = URI.create(upstreamUrl)
    private val expectedPathPrefix: String =
        "${upstreamBaseUri.rawPath.orEmpty().trimEnd('/')}${ConsoleViewStoreRoutes.VIEW_STORE_PATH}"

    fun forward(request: ServerRequest): Mono<ServerResponse> {
        val rawPath = request.uri().rawPath
        val targetUri = resolveTargetUri(rawPath, request.uri().rawQuery)
            ?: return problemResponse(HttpStatus.BAD_REQUEST, "Invalid view store path.")
        val source = request.headers().asHttpHeaders()
        refusedHeader(source)?.let { name ->
            // As the public port of a service answers it: the internal port's are forbidden, any other is a mistake.
            return if (name.lowercase() in INTERNAL_WOW_HEADERS) {
                refusal(
                    HttpStatus.FORBIDDEN,
                    FrameworkCodes.AUTH_FORBIDDEN,
                    "$name is taken on the internal port alone."
                )
            } else {
                val detail = "$name is not a header of Wow's that a client sends."
                refusal(HttpStatus.BAD_REQUEST, FrameworkCodes.REQUEST_MALFORMED, detail)
            }
        }
        val method = request.method()
        val spec = webClient
            .method(method)
            .uri(targetUri)
            .headers { copyRequestHeaders(source, it) }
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

    private fun copyRequestHeaders(source: HttpHeaders, target: HttpHeaders) {
        val connectionTokens = connectionHeaderTokens(source)
        source.forEach { name, values ->
            val lower = name.lowercase()
            val forwarded = lower in FORWARDED_REQUEST_HEADERS || forwardsIdentity && lower == IDENTITY_HEADER
            if (forwarded && !isHopByHop(lower, connectionTokens)) {
                target.addAll(name, values)
            }
        }
    }

    /** The first `Wow-` header of [source] that is not forwarded, hop-by-hop ones aside; null when there is none. */
    private fun refusedHeader(source: HttpHeaders): String? {
        val connectionTokens = connectionHeaderTokens(source)
        return source.headerNames().firstOrNull { name ->
            val lower = name.lowercase()
            lower.startsWith(WOW_HEADER_PREFIX) && lower !in FORWARDED_WOW_HEADERS && !isHopByHop(lower, connectionTokens)
        }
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

    private fun refusal(status: HttpStatus, code: String, detail: String): Mono<ServerResponse> {
        val problem = Problem.of(status.value(), status.reasonPhrase, detail, code)
        return ServerResponse.status(problem.status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .bodyValue(problem.body())
    }

    companion object {
        private val logger = KotlinLogging.logger {}
        private val EMPTY_BODY = ByteArray(0)
        private const val WOW_HEADER_PREFIX = "wow-"
        private const val IDENTITY_HEADER = "cosec-identity"

        /** The `Wow-` headers the public port of a service takes from a client: no other is forwarded. */
        private val FORWARDED_WOW_HEADERS: Set<String> = listOf(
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
        ).mapTo(HashSet()) { it.lowercase() }

        /** The headers a service takes on its internal port alone. */
        private val INTERNAL_WOW_HEADERS: Set<String> =
            listOf(WowHeaders.CALL, WowHeaders.REVEAL, WowHeaders.SERVICE).mapTo(HashSet()) { it.lowercase() }

        private val FORWARDED_REQUEST_HEADERS: Set<String> = FORWARDED_WOW_HEADERS + setOf(
            "authorization",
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
