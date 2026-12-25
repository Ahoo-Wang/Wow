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

package me.ahoo.wow.http.bff

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/** The headers the BFF's routes take, refuse and forward: they are routes of the public port that relay a request. */
class FederatedDatasetBffHeadersTest {
    private val seen = CopyOnWriteArrayList<HttpHeaders>()
    private val upstreamRoutes = coRouter {
        GET("/wow/dataset/**") { request ->
            seen += request.headers().asHttpHeaders()
            ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONNECTION, "x-resp-hop, , keep-alive")
                .header("X-Resp-Hop", "drop-me")
                .header(HttpHeaders.PROXY_AUTHENTICATE, "Basic")
                .header("X-Resp-Kept", "yes")
                .bodyValueAndAwait("""{"datasets":[]}""")
        }
    }

    /** [use] of the BFF of [routes] over one upstream that records the headers it is sent. */
    private fun bff(
        routes: (FederatedDatasetBffOptions) -> RouterFunction<ServerResponse>,
        use: (WebTestClient) -> Unit,
    ) = InternalServer(upstreamRoutes).use { upstream ->
        val options = FederatedDatasetBffOptions(mapOf("ordering" to URI.create("http://${upstream.address}")))
        use(WebTestClient.bindToRouterFunction(routes(options)).build())
    }

    @Test
    fun `the headers of the internal port alone are refused on both routes before an upstream is called`() =
        bff({ federatedDatasetBffRoutes(it) }) { client ->
            PATHS.forEach { path ->
                listOf("Wow-Service", "Wow-Call", "wow-reveal").forEach { header ->
                    val refused = client.get().uri(path).header(header, "x").exchange()
                        .expectStatus().isForbidden
                        .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                        .expectBody().returnResult()
                    WowJson.mapper.readTree(refused.responseBody!!)["code"].asString().assert()
                        .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                }
            }
            seen.assert().isEmpty()
            PATHS.forEach { path ->
                client.get().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer a").exchange()
                    .expectStatus().isOk
                    .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            }
            seen.map { it.getFirst(HttpHeaders.AUTHORIZATION) }.assert().containsExactly("Bearer a", "Bearer a")
        }

    @Test
    fun `the proxy leaves out the headers its host withholds, whatever their case`() = bff(
        { options ->
            federatedDatasetBffRoutes(
                options,
                DatasetDirectoryFetcher { _, _, _, _ -> emptyList() },
                withheldHeaders = setOf("CoSec-Identity"),
            )
        },
    ) { client ->
        client.get().uri(PATHS.last()).header("cosec-identity", "id-1").header("X-Other", "kept").exchange()
            .expectStatus().isOk
        seen.single().getFirst("CoSec-Identity").assert().isNull()
        seen.single().getFirst("X-Other").assert().isEqualTo("kept")
    }

    @Test
    fun `directory and proxy strip Connection-nominated and proxy-prefixed hop-by-hop headers (RFC 9110)`() =
        bff({ federatedDatasetBffRoutes(it) }) { client ->
            PATHS.forEach { path ->
                val result = client.get().uri(path)
                    .header(HttpHeaders.CONNECTION, "x-req-hop, , keep-alive")
                    .header("X-Req-Hop", "drop-req")
                    .header("Proxy-Connection", "keep-alive")
                    .header("X-Req-Kept", "kept")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody().returnResult()
                if (path == PATHS.last()) {
                    result.responseHeaders.getFirst("X-Resp-Kept").assert().isEqualTo("yes")
                    result.responseHeaders.getFirst("X-Resp-Hop").assert().isNull()
                    result.responseHeaders.getFirst(HttpHeaders.PROXY_AUTHENTICATE).assert().isNull()
                    result.responseHeaders.getFirst(HttpHeaders.CONNECTION).assert().isNull()
                }
            }
            seen.assert().hasSize(2)
            seen.forEach { headers ->
                headers.getFirst("X-Req-Kept").assert().isEqualTo("kept")
                headers.getFirst("X-Req-Hop").assert().isNull()
                headers.getFirst("Proxy-Connection").assert().isNull()
                headers.getFirst(HttpHeaders.CONNECTION).assert().isNull()
            }
        }

    @Test
    fun `configured ErrorStatuses apply to both RelayedRequests refusals and BFF handler problems`() = bff(
        { options ->
            val statuses = ErrorStatuses(
                Manifest(),
                mapOf(
                    FrameworkCodes.AUTH_FORBIDDEN to 451,
                    FrameworkCodes.QUERY_INVALID to 422,
                    FrameworkCodes.PEER_UNAVAILABLE to 502,
                ),
            )
            federatedDatasetBffRoutes(
                options,
                DatasetDirectoryFetcher { _, _, _, _ -> error("upstream down") },
                statuses = statuses,
            )
        },
    ) { client ->
        val refused = client.get().uri("/wow/dataset").header("Wow-Call", "x").exchange()
            .expectStatus().isEqualTo(451)
            .expectBody().returnResult()
        WowJson.mapper.readTree(refused.responseBody!!)["code"].asString().assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        val invalid = client.get().uri("/wow/dataset?unknown=1").exchange()
            .expectStatus().isEqualTo(422)
            .expectBody().returnResult()
        WowJson.mapper.readTree(invalid.responseBody!!)["code"].asString().assert()
            .isEqualTo(FrameworkCodes.QUERY_INVALID)

        val degraded = client.get().uri("/wow/dataset").exchange()
            .expectStatus().isEqualTo(502)
            .expectBody().returnResult()
        WowJson.mapper.readTree(degraded.responseBody!!)["code"].asString().assert()
            .isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
    }

    private companion object {
        val PATHS = listOf("/wow/dataset", "/api/datasets/ordering/wow/dataset/shop/orders/query")
    }
}
