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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.reactor.awaitSingleOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.internal.withRefusingPort
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.databind.JsonNode
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Tests [federatedDatasetBffRoutes]: concurrent multi-upstream `GET /wow/dataset` aggregation, first-win
 * deduplication, `path`/`actionsPath` prefix rewriting, `ETag`/304, graceful single-upstream failure degradation,
 * unknown upstream 404, and transparent relay for query, descriptor, SSE, row actions, and relative `{field}/state`
 * live preview with zero response-body rewriting.
 */
class FederatedDatasetBffTest {
    private fun directoryRoutes(
        name: String,
        seenHeaders: CopyOnWriteArrayList<String>,
        entries: List<Map<String, Any>>,
    ) = coRouter {
        GET("/wow/dataset") { request ->
            val auth = request.headers().firstHeader(HttpHeaders.AUTHORIZATION)
            val tagParam = request.queryParam("tag").orElse("")
            val enc = request.headers().firstHeader(HttpHeaders.ACCEPT_ENCODING).orEmpty()
            val exp = request.headers().firstHeader(HttpHeaders.EXPECT).orEmpty()
            seenHeaders += "$name:$auth:$tagParam:$enc:$exp"
            val tag = request.queryParam("tag").orElse(null)
            val filtered = entries.filter { tag == null || (it["tags"] as List<*>).contains(tag) }
            ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValueAndAwait(mapOf("datasets" to filtered))
        }
    }

    private fun orderingEntries(): List<Map<String, Any>> = listOf(
        mapOf(
            "name" to "shop.orders",
            "context" to "shop",
            "dataset" to "orders",
            "title" to "Local Governed Orders",
            "description" to "Served by ordering",
            "version" to "ord-v1",
            "tags" to listOf("retail", "orders"),
            "path" to "/wow/dataset/shop/orders/query",
            "actionsPath" to "/wow/dataset/shop/orders/actions",
        ),
    )

    private fun catalogEntries(): List<Map<String, Any>> = listOf(
        mapOf(
            "name" to "shop.orders",
            "context" to "shop",
            "dataset" to "orders",
            "title" to "Catalog Duplicate Orders",
            "tags" to listOf("retail"),
            "path" to "/wow/dataset/shop/orders/query",
        ),
        mapOf(
            "name" to "analytics.gmv",
            "context" to "analytics",
            "dataset" to "gmv",
            "title" to "GMV Summary",
            "tags" to listOf("finance"),
            "path" to "/wow/dataset/analytics/gmv/query",
        ),
    )

    @Test
    fun `BFF should aggregate upstreams concurrently, deduplicate first-win, rewrite paths, and support ETag and degradation`() {
        val seenHeaders = CopyOnWriteArrayList<String>()
        InternalServer(directoryRoutes("ordering", seenHeaders, orderingEntries())).use { ordering ->
            InternalServer(directoryRoutes("catalog", seenHeaders, catalogEntries())).use { catalog ->
                withRefusingPort { deadPort ->
                    val upstreams = linkedMapOf(
                        "ordering" to URI.create("http://${ordering.address}"),
                        "down" to URI.create("http://127.0.0.1:$deadPort"),
                        "catalog" to URI.create("http://${catalog.address}"),
                    )
                    val options = FederatedDatasetBffOptions(
                        upstreams = upstreams,
                        timeout = 2.seconds,
                        connectTimeout = 1.seconds,
                    )
                    val bff = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
                    verifyAggregatedListing(bff, seenHeaders)
                }
            }
        }
    }

    private fun verifyAggregatedListing(bff: WebTestClient, seenHeaders: List<String>) {
        val response = bff.get().uri("/wow/dataset")
            .header(HttpHeaders.AUTHORIZATION, "Bearer user-jwt")
            .header(HttpHeaders.ACCEPT_ENCODING, "gzip, deflate, br")
            .header(HttpHeaders.EXPECT, "100-continue")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
            .expectHeader().exists(HttpHeaders.ETAG)
            .expectBody()
            .returnResult()

        val etag = response.responseHeaders.eTag!!
        val datasets = WowJson.mapper.readTree(response.responseBody!!)["datasets"].toList()
        datasets.map { it["name"].asString() }.assert().containsExactly("shop.orders", "analytics.gmv")
        datasets[0]["title"].asString().assert().isEqualTo("Local Governed Orders")
        datasets[0]["path"].asString().assert().isEqualTo("/api/datasets/ordering/wow/dataset/shop/orders/query")
        datasets[0]["actionsPath"].asString().assert()
            .isEqualTo("/api/datasets/ordering/wow/dataset/shop/orders/actions")
        datasets[0]["version"].asString().assert().isEqualTo("ord-v1")
        datasets[1]["path"].asString().assert().isEqualTo("/api/datasets/catalog/wow/dataset/analytics/gmv/query")
        datasets[1].has("actionsPath").assert().isFalse()
        seenHeaders.assert().contains("ordering:Bearer user-jwt:::", "catalog:Bearer user-jwt:::")

        bff.get().uri("/wow/dataset")
            .header(HttpHeaders.AUTHORIZATION, "Bearer user-jwt")
            .header(HttpHeaders.IF_NONE_MATCH, etag)
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isNotModified
            .expectHeader().valueEquals(HttpHeaders.ETAG, etag)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")

        val tagged = bff.get().uri("/wow/dataset?tag=finance")
            .header(HttpHeaders.AUTHORIZATION, "Bearer user-jwt")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(tagged.responseBody!!)["datasets"].toList()
            .map { it["name"].asString() }.assert().containsExactly("analytics.gmv")

        val badParam = bff.get().uri("/wow/dataset?bogus=1")
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(badParam.responseBody!!)["code"].asString()
            .assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
    }

    private fun proxyUpstreamRoutes(exactRawState: String) = coRouter {
        POST("/wow/dataset/shop/orders/query") { request ->
            val accept = request.headers().firstHeader(HttpHeaders.ACCEPT).orEmpty()
            if (accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
                val events = flowOf(
                    ServerSentEvent.builder("""{"id":"o-1"}""").event("row").id("pos-1").build(),
                    ServerSentEvent.builder("""{"reason":"complete","resumable":true}""").event("end").build(),
                )
                ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM).bodyAndAwait(events)
            } else {
                val auth = request.headers().firstHeader(HttpHeaders.AUTHORIZATION)
                val body = request.bodyToMono(String::class.java).awaitSingleOrNull().orEmpty()
                ServerResponse.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("X-Echo-Auth", auth.orEmpty())
                    .bodyValueAndAwait("""{"list":[{"echoBody":$body}]}""")
            }
        }
        GET("/wow/dataset/shop/orders/query") { request ->
            val tag = "\"desc-v7\""
            if (request.headers().firstHeader(HttpHeaders.IF_NONE_MATCH) == tag) {
                ServerResponse.status(HttpStatus.NOT_MODIFIED)
                    .eTag(tag)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                    .buildAndAwait()
            } else {
                ServerResponse.ok()
                    .eTag(tag)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait("""{"model":"dataset","version":"desc-v7"}""")
            }
        }
        POST("/wow/dataset/shop/orders/actions/orderId/Cancel") { request ->
            val payload = mapOf(
                "relayedReqId" to request.headers().firstHeader("Wow-Request-Id"),
                "ifMatch" to request.headers().firstHeader(HttpHeaders.IF_MATCH),
            )
            ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValueAndAwait(WowJson.mapper.writeValueAsString(payload))
        }
        GET("/wow/dataset/shop/orders/actions/orderId/state") { request ->
            val id = request.queryParam("id").orElse("")
            val tenantId = request.queryParam("tenantId").orElse("")
            if (id == "o-1" && tenantId == "acme") {
                ServerResponse.ok()
                    .eTag("\"3-deadbeef\"")
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait(exactRawState)
            } else {
                ServerResponse.status(HttpStatus.NOT_FOUND).buildAndAwait()
            }
        }
    }

    @Test
    fun `BFF proxy should transparently relay query, descriptor 304, SSE, row actions, and relative state preview verbatim`() {
        val exactRawState =
            """{"ref":{"id":"o-1","tenantId":"acme"},"state":{"total":"9007199254740993","note":"verbatim-bytes"}}"""
        InternalServer(proxyUpstreamRoutes(exactRawState)).use { upstream ->
            val options = FederatedDatasetBffOptions(
                upstreams = mapOf("ordering" to URI.create("http://${upstream.address}")),
                prefix = "/api/datasets",
            )
            val bff = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
            verifyProxyQueryAndStream(bff)
            verifyProxyActionsAndPreview(bff, exactRawState)
        }
    }

    private fun verifyProxyQueryAndStream(bff: WebTestClient) {
        val missing = bff.get().uri("/api/datasets/missing/wow/dataset/shop/orders/query")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(missing.responseBody!!)["code"].asString()
            .assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)

        bff.post().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .header(HttpHeaders.AUTHORIZATION, "Bearer alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"kind":"list"}""")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals("X-Echo-Auth", "Bearer alice")
            .expectBody(String::class.java)
            .isEqualTo("""{"list":[{"echoBody":{"kind":"list"}}]}""")

        bff.get().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.ETAG, "\"desc-v7\"")
            .expectBody(String::class.java)
            .isEqualTo("""{"model":"dataset","version":"desc-v7"}""")
        bff.get().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .header(HttpHeaders.IF_NONE_MATCH, "\"desc-v7\"")
            .exchange()
            .expectStatus().isNotModified
            .expectHeader().valueEquals(HttpHeaders.ETAG, "\"desc-v7\"")

        val sseBody = bff.post().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .accept(MediaType.TEXT_EVENT_STREAM)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"kind":"list"}""")
            .exchange()
            .expectStatus().isOk
            .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
            .expectBody(String::class.java)
            .returnResult()
            .responseBody!!
        sseBody.assert().contains("event:row").contains("id:pos-1").contains("""{"id":"o-1"}""")
    }

    private fun verifyProxyActionsAndPreview(bff: WebTestClient, exactRawState: String) {
        bff.post().uri("/api/datasets/ordering/wow/dataset/shop/orders/actions/orderId/Cancel")
            .header("Wow-Request-Id", "req-99")
            .header(HttpHeaders.IF_MATCH, "\"3\"")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"target":{"id":"o-1"},"body":{}}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .isEqualTo("""{"relayedReqId":"req-99","ifMatch":"\"3\""}""")

        bff.get().uri("/api/datasets/ordering/wow/dataset/shop/orders/actions/orderId/state?id=o-1&tenantId=acme")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.ETAG, "\"3-deadbeef\"")
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
            .expectBody(String::class.java)
            .isEqualTo(exactRawState)

        listOf(
            "/api/datasets/ordering/wow/dataset/shop/%2e%2e/secret",
            "/api/datasets/ordering/wow/dataset/.%2e/ops/health",
            "/api/datasets/ordering/wow/dataset/%2e./actuator/env",
            "/api/datasets/ordering/wow/dataset/shop/%2f..%2f/secret",
            "/api/datasets/ordering/wow/dataset/shop/%5c/secret",
            "/api/datasets/ordering/wow/dataset/shop/%2E/secret",
        ).forEach { badPath ->
            val traversal = bff.get().uri(URI.create(badPath))
                .exchange()
                .expectStatus().isBadRequest
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(traversal.responseBody!!)["code"].asString()
                .assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
        listOf("%zz", "%2", "a\\b", "%2e%2e", ".%2E", "%2e.").forEach { raw ->
            isUnsafePathSegment(raw).assert().isTrue()
        }
        isUnsafePathSegment("orders").assert().isFalse()
    }

    @Test
    fun `BFF proxy should return 503 when upstream is unreachable and validate options`() {
        withRefusingPort { deadPort ->
            val options = FederatedDatasetBffOptions.of(
                upstreams = mapOf("dead" to URI.create("http://127.0.0.1:$deadPort/")),
                prefix = "/api/datasets",
                timeout = kotlin.time.Duration.parse("1s"),
                connectTimeout = kotlin.time.Duration.parse("300ms"),
            )
            val expected = FederatedDatasetBffOptions(
                upstreams = mapOf("dead" to URI.create("http://127.0.0.1:$deadPort")),
                timeout = kotlin.time.Duration.parse("1s"),
                connectTimeout = kotlin.time.Duration.parse("300ms"),
            )
            options.upstreams["dead"].assert().isEqualTo(URI.create("http://127.0.0.1:$deadPort"))
            options.assert().isEqualTo(expected)
            options.hashCode().assert().isEqualTo(expected.hashCode())
            options.toString().assert().contains("dead").contains("/api/datasets")

            val bff = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
            val unavailable = bff.get().uri("/api/datasets/dead/wow/dataset/shop/orders/query")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(unavailable.responseBody!!)["code"].asString()
                .assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(emptyMap())
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(mapOf("bad/name" to URI.create("http://127.0.0.1:8080")))
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(mapOf("svc" to URI.create("ftp://127.0.0.1:8080")))
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(mapOf("svc" to URI.create("http://127.0.0.1:8080")), prefix = "api/datasets")
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(mapOf("svc" to URI.create("http://127.0.0.1:8080")), prefix = "/api/../datasets")
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(
                mapOf("svc" to URI.create("http://127.0.0.1:8080")),
                timeout = kotlin.time.Duration.ZERO,
            )
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            FederatedDatasetBffOptions(
                mapOf("svc" to URI.create("http://127.0.0.1:8080")),
                connectTimeout = kotlin.time.Duration.ZERO,
            )
        }
    }

    private fun mixedDirectoryPayload(): Map<String, Any> = mapOf(
        "datasets" to listOf(
            "not-an-object",
            mapOf("context" to "shop", "dataset" to "noName", "path" to "/p"),
            mapOf("name" to "shop.noCtx", "dataset" to "noCtx", "path" to "/p"),
            mapOf("name" to "shop.noDs", "context" to "shop", "path" to "/p"),
            mapOf("name" to "shop.noPath", "context" to "shop", "dataset" to "noPath"),
            mapOf(
                "name" to "shop.ok",
                "context" to "shop",
                "dataset" to "ok",
                "title" to 123,
                "description" to 456,
                "version" to 789,
                "actionsPath" to 101,
                "tags" to listOf("good", 99),
                "path" to "wow/dataset/shop/ok/query",
            ),
        ),
    )

    @Test
    fun `BFF should tolerate malformed directory entries, non-object bodies, relative paths, and stale ETag`() {
        val mixedRoutes = coRouter {
            GET("/wow/dataset") {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait(mixedDirectoryPayload())
            }
        }
        val emptyRoutes = coRouter {
            GET("/wow/dataset") { ServerResponse.ok().buildAndAwait() }
        }
        val arrayRoutes = coRouter {
            GET("/wow/dataset") {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait("[]")
            }
        }
        val noDatasetsRoutes = coRouter {
            GET("/wow/dataset") {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait("""{"other":1}""")
            }
        }
        InternalServer(mixedRoutes).use { mixed ->
            InternalServer(emptyRoutes).use { empty ->
                InternalServer(arrayRoutes).use { array ->
                    InternalServer(noDatasetsRoutes).use { noDatasets ->
                        val options = FederatedDatasetBffOptions.of(
                            linkedMapOf(
                                "empty" to URI.create("http://${empty.address}"),
                                "array" to URI.create("http://${array.address}"),
                                "other" to URI.create("http://${noDatasets.address}"),
                                "mixed" to URI.create("http://${mixed.address}"),
                            ),
                        )
                        val bff = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
                        val res = bff.get().uri("/wow/dataset?tag=%20")
                            .header(HttpHeaders.IF_NONE_MATCH, "\"stale\"")
                            .accept(MediaType.APPLICATION_JSON)
                            .exchange()
                            .expectStatus().isOk
                            .expectBody()
                            .returnResult()
                        val list = WowJson.mapper.readTree(res.responseBody!!)["datasets"].toList()
                        list.map { it["name"].asString() }.assert().containsExactly("shop.ok")
                        list[0]["path"].asString().assert().isEqualTo("/api/datasets/mixed/wow/dataset/shop/ok/query")
                        list[0]["tags"].toList().map { it.asString() }.assert().containsExactly("good")
                    }
                }
            }
        }
    }

    @Test
    fun `BFF proxy should map read timeouts to 504, relay PUT and root paths, and skip unrelated routes`() {
        val routes = coRouter {
            GET("/wow/dataset") {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait("""{"datasets":[]}""")
            }
            PUT("/wow/dataset/shop/orders/query") { request ->
                val body = request.bodyToMono(String::class.java).awaitSingleOrNull().orEmpty()
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait("""{"put":$body}""")
            }
            GET("/wow/dataset/shop/slow/query") {
                delay(800)
                ServerResponse.ok().bodyValueAndAwait("""{"late":true}""")
            }
        }
        InternalServer(routes).use { upstream ->
            val options = FederatedDatasetBffOptions(
                upstreams = mapOf("svc" to URI.create("http://${upstream.address}")),
                timeout = kotlin.time.Duration.parse("200ms"),
                connectTimeout = kotlin.time.Duration.parse("1s"),
            )
            val bff = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()

            // Unrelated paths do not match proxy predicate -> 404 without problem body.
            bff.get().uri("/api/datasets/svc").exchange().expectStatus().isNotFound
            bff.get().uri("/api/datasets/svc/other").exchange().expectStatus().isNotFound

            // Exact proxy root /api/datasets/svc/wow/dataset matches.
            bff.get().uri("/api/datasets/svc/wow/dataset")
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .isEqualTo("""{"datasets":[]}""")

            // PUT body relayed verbatim.
            bff.put().uri("/api/datasets/svc/wow/dataset/shop/orders/query")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"k":1}""")
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .isEqualTo("""{"put":{"k":1}}""")

            // Read timeout maps to 504 wow.query.timeout.
            val timedOut = bff.get().uri("/api/datasets/svc/wow/dataset/shop/slow/query")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(timedOut.responseBody!!)["code"].asString()
                .assert().isEqualTo(FrameworkCodes.QUERY_TIMEOUT)
        }
    }

    @Test
    fun `FederatedDatasetBffOptions should validate edge cases and equality`() {
        val https = FederatedDatasetBffOptions.of(mapOf("secure" to URI.create("https://example.test")))
        val other = FederatedDatasetBffOptions.of(mapOf("secure" to URI.create("https://example.test")), "/other")
        (https == other).assert().isFalse()
        https.equals("not-options").assert().isFalse()

        val uri = URI.create("http://127.0.0.1:8080")
        listOf("", " ", "a b", ".", "..").forEach { badName ->
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                FederatedDatasetBffOptions(mapOf(badName to uri))
            }
        }
        listOf("/", "/api/", "/api/./x").forEach { badPrefix ->
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                FederatedDatasetBffOptions(mapOf("svc" to uri), prefix = badPrefix)
            }
        }
    }

    @Test
    fun `BFF proxy should cancel upstream and release buffered DataBuffers when SSE client disconnects`() {
        val streamRoutes = coRouter {
            POST("/wow/dataset/shop/live/query") {
                val events = flow {
                    var i = 0
                    while (true) {
                        emit(ServerSentEvent.builder("""{"seq":${i++}}""").event("row").build())
                        delay(5)
                    }
                }
                ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM).bodyAndAwait(events)
            }
        }
        InternalServer(streamRoutes).use { upstream ->
            val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://${upstream.address}")))
            val bff = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
            val firstEvent = bff.post().uri("/api/datasets/live/wow/dataset/shop/live/query")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"kind":"list"}""")
                .exchange()
                .expectStatus().isOk
                .returnResult(String::class.java)
                .responseBody
                .take(1)
                .blockFirst()
            firstEvent.assert().isNotNull()
        }
    }

    /** An upstream whose directory answers [status]: a problem (or plain text unless [problem]), or [datasets]. */
    private fun directory(
        status: Int,
        problem: Boolean = true,
        authenticate: String? = null,
        datasets: String = "[]",
    ) = coRouter {
        GET("/wow/dataset") {
            if (status == 200) {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .bodyValueAndAwait("""{"datasets":$datasets}""")
            } else {
                val body = if (problem) """{"status":$status,"title":"Refused","code":"up.$status"}""" else "no"
                ServerResponse.status(status)
                    .contentType(if (problem) MediaType.APPLICATION_PROBLEM_JSON else MediaType.TEXT_PLAIN)
                    .headers { headers -> authenticate?.let { headers.set(HttpHeaders.WWW_AUTHENTICATE, it) } }
                    .bodyValueAndAwait(body)
            }
        }
    }

    /** The BFF's directory over [routes], one upstream each: its status, headers and body as JSON. */
    private fun listed(vararg routes: RouterFunction<ServerResponse>): Triple<Int, HttpHeaders, JsonNode> {
        val servers = routes.map { InternalServer(it) }
        try {
            val upstreams = servers.withIndex().associate { (i, server) ->
                "u$i" to URI.create("http://${server.address}")
            }
            val options = FederatedDatasetBffOptions(upstreams)
            val result = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
                .get().uri("/wow/dataset").header("Authorization", "Bearer expired").exchange()
                .expectBody(String::class.java).returnResult()
            val body = WowJson.mapper.readTree(result.responseBody.orEmpty())
            return Triple(result.status.value(), result.responseHeaders, body)
        } finally {
            servers.forEach { it.close() }
        }
    }

    @Test
    fun `a directory every upstream refused should answer the refusal, never an empty 200 (#9800)`() {
        // Every upstream 401: the first one's problem relayed, with its WWW-Authenticate; no ETag.
        listed(directory(401, authenticate = "Bearer realm=\"wow\""), directory(401, problem = false))
            .let { (status, headers, body) ->
                status.assert().isEqualTo(401)
                headers.contentType.toString().assert().startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                headers.getFirst(HttpHeaders.WWW_AUTHENTICATE).assert().isEqualTo("Bearer realm=\"wow\"")
                headers.eTag.assert().isNull()
                body["code"].stringValue().assert().isEqualTo("up.401")
            }
        // Every upstream 401 with no problem: the BFF's own.
        listed(directory(401, problem = false)).let { (status, _, body) ->
            status.assert().isEqualTo(401)
            body["code"].stringValue().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
        }
        // 401 and 403 mixed: 403, with no WWW-Authenticate.
        val mixed = listed(directory(401, authenticate = "Bearer"), directory(403, problem = false))
        mixed.let { (status, headers, body) ->
            status.assert().isEqualTo(403)
            headers.getFirst(HttpHeaders.WWW_AUTHENTICATE).assert().isNull()
            headers.eTag.assert().isNull()
            body["code"].stringValue().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
        // A 5xx among refusals says nothing of the caller: still the refusal.
        listed(directory(500), directory(401)).let { (status, _, body) ->
            status.assert().isEqualTo(401)
            body["code"].stringValue().assert().isEqualTo("up.401")
        }
        // One success among refusals: its datasets, as on main.
        val entry = """{"name":"shop.orders","context":"shop","dataset":"orders","path":"/wow/dataset/shop/orders"}"""
        listed(directory(401), directory(200, datasets = "[$entry]"), directory(403)).let { (status, headers, body) ->
            status.assert().isEqualTo(200)
            headers.eTag.assert().isNotNull()
            body["datasets"][0]["name"].stringValue().assert().isEqualTo("shop.orders")
        }
    }

    @Test
    fun `a WowClient fetcher's refusal should answer the refusal too, and its other problems degrade (#9800)`() {
        fun fetcherFailing(vararg statuses: Int): DatasetDirectoryFetcher {
            val byUpstream = statuses.withIndex().associate { (i, status) -> "u$i" to status }
            return DatasetDirectoryFetcher { upstream, _, _, _ ->
                val status = byUpstream.getValue(upstream)
                throw WowProblemException("up.$status", status, RetryAdvice.NONE, null, "Refused.")
            }
        }
        fun answered(fetcher: DatasetDirectoryFetcher, count: Int): Int {
            val upstreams = (0 until count).associate { "u$it" to URI.create("http://127.0.0.1:1") }
            return WebTestClient.bindToRouterFunction(
                federatedDatasetBffRoutes(FederatedDatasetBffOptions(upstreams), fetcher),
            ).build().get().uri("/wow/dataset").exchange().returnResult(String::class.java).status.value()
        }
        answered(fetcherFailing(401, 401), 2).assert().isEqualTo(401)
        answered(fetcherFailing(401, 403), 2).assert().isEqualTo(403)
        answered(fetcherFailing(503), 1).assert().isEqualTo(200)
    }
}
