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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.platform.console

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.platform.console.relay.HttpRelay
import me.ahoo.wow.platform.console.relay.IdentityTrust
import me.ahoo.wow.platform.console.relay.RelayGuard
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.platform.console.relay.RelayPaths
import me.ahoo.wow.platform.console.relay.RelayProblems
import me.ahoo.wow.platform.console.relay.RelayTimeout
import me.ahoo.wow.spi.json.WowJson
import org.springframework.core.env.Environment
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import java.net.URI
import java.time.Duration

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
    ): RouterFunction<ServerResponse> = router(properties, webClient, environment, RelayLifecycle.NONE)

    /** Overload accepting a managed [lifecycle] whose stop signal aborts open relay streams on shutdown. */
    fun router(
        properties: ConsoleProperties,
        webClient: WebClient,
        environment: Environment,
        lifecycle: RelayLifecycle,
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
        val relay = ViewStoreRelay(
            upstreamUrl = upstreamUrl,
            webClient = webClient,
            timeout = viewStore.timeout,
            forwardsIdentity = IdentityTrust.believes(environment),
            lifecycle = lifecycle,
        )
        val relayRoute = RouterFunctions.route(
            RequestPredicates.path(VIEW_STORE_PATH).or(RequestPredicates.path("$VIEW_STORE_PATH/**")),
            relay::forward,
        ).filter(RelayGuard(INVALID_PATH_DETAIL))
        return configRoute.and(relayRoute)
    }

    internal const val INVALID_PATH_DETAIL: String = "Invalid view store path."
}

/**
 * Relays `/view-store/...` requests to an internal view store service through [HttpRelay], forwarding an explicit
 * header allowlist, bounding total call duration, and answering unreachable or timed-out upstreams with `502 Bad
 * Gateway` `application/problem+json`. A write the view store may have taken and did not answer is not one of those:
 * [HttpRelay] answers that its outcome is unknown, `503 wow.command.unknown` when the request carried a
 * `Wow-Request-Id`.
 */
internal class ViewStoreRelay(
    upstreamUrl: String,
    webClient: WebClient,
    timeout: Duration = ConsoleProperties.ViewStore.DEFAULT_TIMEOUT,
    /** Whether the `CoSec-Identity` of a request is forwarded: the server takes its callers from it. */
    private val forwardsIdentity: Boolean = false,
    lifecycle: RelayLifecycle = RelayLifecycle.NONE,
) {
    private val upstreamBaseUri: URI = URI.create(upstreamUrl.trimEnd('/'))

    private val httpRelay: HttpRelay = HttpRelay(
        webClient = webClient,
        timeout = RelayTimeout.Total(timeout),
        forwardsHeader = ::shouldForwardHeader,
        mapFailure = { _, failure ->
            val detail = if (HttpRelay.isTimeout(failure)) {
                "The view store service timed out."
            } else {
                "The view store service is unreachable."
            }
            RelayProblems.respondStatus(HttpStatus.BAD_GATEWAY, detail)
        },
        stopped = lifecycle.stopped,
    )

    fun forward(request: ServerRequest): Mono<ServerResponse> {
        val rawPath = request.uri().rawPath
        val targetUri = resolveTargetUri(rawPath, request.uri().rawQuery)
            ?: return RelayProblems.respondCode(
                FrameworkCodes.REQUEST_MALFORMED,
                ConsoleViewStoreRoutes.INVALID_PATH_DETAIL,
            )
        return httpRelay.forward(request, targetUri, rawPath)
    }

    internal fun resolveTargetUri(rawPath: String, rawQuery: String?): URI? {
        if (rawPath != ConsoleViewStoreRoutes.VIEW_STORE_PATH &&
            !rawPath.startsWith("${ConsoleViewStoreRoutes.VIEW_STORE_PATH}/")
        ) {
            return null
        }
        return RelayPaths.target(upstreamBaseUri, rawPath, rawQuery)
    }

    private fun shouldForwardHeader(name: String): Boolean {
        val lower = name.lowercase()
        return lower in FORWARDED_REQUEST_HEADERS || (forwardsIdentity && lower == IDENTITY_HEADER_LOWER)
    }

    companion object {
        private val IDENTITY_HEADER_LOWER: String = IdentityTrust.IDENTITY_HEADER.lowercase()

        private val FORWARDED_REQUEST_HEADERS: Set<String> =
            WowHeaders.CLIENT.mapTo(HashSet()) { it.lowercase() } + setOf(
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
    }
}
