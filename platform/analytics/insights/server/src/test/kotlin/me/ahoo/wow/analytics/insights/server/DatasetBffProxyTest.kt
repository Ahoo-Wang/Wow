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

package me.ahoo.wow.analytics.insights.server

import io.netty.buffer.UnpooledByteBufAllocator
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.platform.console.relay.RelayPaths
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.NettyDataBuffer
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerSentEvent
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.result.view.ViewResolver
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.io.IOException
import java.net.URI
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Tests transparent proxying in [datasetBffRoutes]: query, descriptor 304, SSE, PUT/DELETE, verbatim bytes, unknown
 * upstream 404, 503 unreachable, 504 timeout, matrix params reaching guard as 400 (never 404), #9801 unwritten
 * stream cleanup and buffer release, and shutdown abortion via [RelayLifecycle].
 */
class DatasetBffProxyTest {
    private fun proxyUpstreamRoutes(exactRaw: String) =
        RouterFunctions.route(RequestPredicates.POST("/wow/dataset/shop/orders/query")) { request ->
            val accept = request.headers().firstHeader(HttpHeaders.ACCEPT).orEmpty()
            if (accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE)) {
                val events = Flux.just(
                    ServerSentEvent.builder("""{"id":"o-1"}""").event("row").id("pos-1").build(),
                    ServerSentEvent.builder("""{"reason":"complete","resumable":true}""").event("end").build(),
                )
                ServerResponse.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(BodyInserters.fromServerSentEvents(events))
            } else {
                val auth = request.headers().firstHeader(HttpHeaders.AUTHORIZATION).orEmpty()
                request.bodyToMono(String::class.java).defaultIfEmpty("").flatMap { body ->
                    ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Echo-Auth", auth)
                        .header("Wow-Request-Id", "resp-req-7")
                        .bodyValue("""{"list":[{"echoBody":$body}]}""")
                }
            }
        }
            .andRoute(RequestPredicates.GET("/wow/dataset/shop/orders/query")) { request ->
                val tag = "\"desc-v7\""
                if (request.headers().firstHeader(HttpHeaders.IF_NONE_MATCH) == tag) {
                    ServerResponse.status(HttpStatus.NOT_MODIFIED).eTag(tag)
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-cache").build()
                } else {
                    ServerResponse.ok().eTag(tag).header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue("""{"model":"dataset","version":"desc-v7"}""")
                }
            }
            .andRoute(RequestPredicates.PUT("/wow/dataset/shop/orders/query")) { request ->
                request.bodyToMono(String::class.java).defaultIfEmpty("").flatMap { body ->
                    ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue("""{"put":$body}""")
                }
            }
            .andRoute(RequestPredicates.GET("/wow/dataset")) {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue("""{"datasets":[]}""")
            }
            .andRoute(RequestPredicates.GET("/wow/dataset/shop/orders/other")) { request ->
                val ok = request.queryParam("id").orElse("") == "o-1" &&
                    request.queryParam("tenantId").orElse("") == "acme"
                if (ok) {
                    ServerResponse.ok()
                        .eTag("\"3-deadbeef\"")
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(exactRaw)
                } else {
                    ServerResponse.notFound().build()
                }
            }
            .andRoute(RequestPredicates.GET("/wow/dataset/shop/slow/query")) {
                Mono.delay(Duration.ofSeconds(2))
                    .flatMap { ServerResponse.ok().bodyValue("""{"late":true}""") }
            }

    @Test
    fun `proxy relays query, descriptor 304, SSE, PUT, root path, and verbatim bytes, and refuses matrix params with 400`() {
        val exactRaw =
            """{"ref":{"id":"o-1","tenantId":"acme"},"state":{"total":"9007199254740993","note":"verbatim-bytes"}}"""
        TestUpstreamServer(proxyUpstreamRoutes(exactRaw)).use { upstream ->
            val options = DatasetBffOptions(
                upstreams = mapOf("ordering" to upstream.baseUri),
                prefix = "/api/datasets",
                timeout = Duration.ofSeconds(5),
                connectTimeout = Duration.ofSeconds(2),
            )
            val bff = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()
            verifyProxyQueryAndSse(bff)
            verifyProxyEdgeCasesAndMatrixParams(bff, exactRaw)

            val shortOptions = DatasetBffOptions(
                upstreams = mapOf("ordering" to upstream.baseUri),
                prefix = "/api/datasets",
                timeout = Duration.ofMillis(250),
                connectTimeout = Duration.ofSeconds(2),
            )
            val timedOut = WebTestClient.bindToRouterFunction(datasetBffRoutes(shortOptions)).build()
                .get().uri("/api/datasets/ordering/wow/dataset/shop/slow/query")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(timedOut.responseBody!!)["code"].asString()
                .assert().isEqualTo(FrameworkCodes.QUERY_TIMEOUT)
        }
    }

    private fun verifyProxyQueryAndSse(bff: WebTestClient) {
        val missing = bff.get().uri("/api/datasets/missing/wow/dataset/shop/orders/query")
            .exchange()
            .expectStatus().isNotFound
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(missing.responseBody!!)["code"].asString()
            .assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)

        bff.get().uri("/api/datasets/ordering").exchange().expectStatus().isNotFound
        bff.get().uri("/api/datasets/ordering/other").exchange().expectStatus().isNotFound

        bff.get().uri("/api/datasets/ordering/wow/dataset")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .isEqualTo("""{"datasets":[]}""")

        bff.post().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .header(HttpHeaders.AUTHORIZATION, "Bearer alice")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"kind":"list"}""")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals("X-Echo-Auth", "Bearer alice")
            .expectHeader().valueEquals("Wow-Request-Id", "resp-req-7")
            .expectBody(String::class.java)
            .isEqualTo("""{"list":[{"echoBody":{"kind":"list"}}]}""")

        bff.get().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.ETAG, "\"desc-v7\"")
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

    private fun verifyProxyEdgeCasesAndMatrixParams(bff: WebTestClient, exactRaw: String) {
        bff.put().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"k":1}""")
            .exchange()
            .expectStatus().isOk
            .expectBody(String::class.java)
            .isEqualTo("""{"put":{"k":1}}""")

        bff.get().uri("/api/datasets/ordering/wow/dataset/shop/orders/other?id=o-1&tenantId=acme")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.ETAG, "\"3-deadbeef\"")
            .expectBody(String::class.java)
            .isEqualTo(exactRaw)

        listOf(
            "/api/datasets/ordering/wow/dataset;x=1/shop/orders/query",
            "/api/datasets/ordering;x=1/wow/dataset/shop/orders/query",
            "/api/datasets/ordering/wow/dataset/shop/orders;a=1/query",
            "/api/datasets/ordering/wow/dataset/shop/%2e%2e/secret",
            "/api/datasets/ordering/wow/dataset/.%2e/ops/health",
            "/api/datasets/ordering/wow/dataset/%2e./actuator/env",
            "/api/datasets/ordering/wow/dataset/shop/%2f..%2f/secret",
            "/api/datasets/ordering/wow/dataset/shop/%5c/secret",
            "/api/datasets/ordering/wow/dataset/shop/%2E/secret",
            "/api/datasets/ordering/wow/dataset/..;x/ops/health",
            "/api/datasets/ordering/wow/dataset/%2e%2e%3bx/ops/health",
            "/api/datasets/ordering/wow/dataset/shop/orders%00/query",
        ).forEach { badPath ->
            val refused = bff.get().uri(URI.create(badPath))
                .exchange()
                .expectStatus().isBadRequest
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(refused.responseBody!!)["code"].asString()
                .assert().describedAs(badPath).isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
    }

    @Test
    fun `proxy returns 503 with Retry-After when upstream is unreachable and RelayPaths rejects bad queries`() {
        withRefusingPort { deadPort ->
            val options = DatasetBffOptions(
                upstreams = mapOf("dead" to URI.create("http://127.0.0.1:$deadPort")),
                timeout = Duration.ofSeconds(1),
                connectTimeout = Duration.ofMillis(300),
            )
            val bff = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()
            val unavailable = bff.get().uri("/api/datasets/dead/wow/dataset/shop/orders/query")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().exists(HttpHeaders.RETRY_AFTER)
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(unavailable.responseBody!!)["code"].asString()
                .assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }

        val base = URI.create("http://127.0.0.1:8080")
        val suffix = "/wow/dataset/shop/orders/query"
        RelayPaths.target(base, suffix, "a={1}").assert().isNull()
        RelayPaths.target(base, suffix, "a=1 2").assert().isNull()
        RelayPaths.target(base, suffix, "a=%zz").assert().isNull()
        RelayPaths.target(base, "/wow/dataset/..;x/ops", null).assert().isNull()
        RelayPaths.target(base, suffix, "")
            .assert().isEqualTo(URI.create("http://127.0.0.1:8080/wow/dataset/shop/orders/query"))
        RelayPaths.target(base, suffix, "id=o-1&tenantId=acme")
            .assert().isEqualTo(URI.create("http://127.0.0.1:8080/wow/dataset/shop/orders/query?id=o-1&tenantId=acme"))
    }

    @Test
    fun `relayed stream dropped unwritten stops upstream read and releases all DataBuffers (#9801)`() {
        val upstreamEnded = CountDownLatch(1)
        val streamRoutes = RouterFunctions.route(RequestPredicates.POST("/wow/dataset/shop/live/query")) {
            val events = Flux.interval(Duration.ofMillis(5))
                .map { seq -> ServerSentEvent.builder("""{"seq":$seq}""").event("row").build() }
                .doOnCancel { upstreamEnded.countDown() }
            ServerResponse.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(BodyInserters.fromServerSentEvents(events))
        }
        TestUpstreamServer(streamRoutes).use { upstream ->
            val options = DatasetBffOptions(mapOf("live" to upstream.baseUri))
            val exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/datasets/live/wow/dataset/shop/live/query")
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""{"kind":"list"}"""),
            )
            val request = ServerRequest.create(exchange, HandlerStrategies.withDefaults().messageReaders())
            val response = datasetBffRoutes(options).route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(10))!!
            response.statusCode().assert().isEqualTo(HttpStatus.OK)

            val dropped = MockServerWebExchange.from(MockServerHttpRequest.get("/"))
            dropped.response.setComplete().block()
            runCatching { response.writeTo(dropped, WRITE_CONTEXT).block(Duration.ofSeconds(10)) }
            upstreamEnded.await(10, TimeUnit.SECONDS).assert().isTrue()
        }
        verifyUnwrittenPooledBuffersReleased()
    }

    private fun verifyUnwrittenPooledBuffersReleased() {
        val allocator = UnpooledByteBufAllocator(false)
        val factory = NettyDataBufferFactory(allocator)
        val read = CopyOnWriteArrayList<NettyDataBuffer>()
        val idleCancelled = CountDownLatch(1)
        fun buffer(): DataBuffer =
            factory.wrap(allocator.buffer(16).writeBytes("data: {}\n\n".toByteArray())).also { read += it }
        val bodies = mapOf(
            "fast" to Flux.generate<DataBuffer> { sink -> sink.next(buffer()) },
            "idle" to Flux.concat(Mono.fromCallable(::buffer), Flux.never<DataBuffer>())
                .doOnCancel { idleCancelled.countDown() },
        )
        for ((case, body) in bodies) {
            val webClient = WebClient.builder()
                .exchangeFunction {
                    Mono.just(
                        ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                            .body(body)
                            .build(),
                    )
                }
                .build()
            val options = DatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
            val exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/datasets/live/wow/dataset/shop/live/query")
                    .accept(MediaType.TEXT_EVENT_STREAM)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("""{"kind":"list"}"""),
            )
            val request = ServerRequest.create(exchange, HandlerStrategies.withDefaults().messageReaders())
            val response = datasetBffRoutes(options, proxyWebClient = webClient).route(request)
                .flatMap { it.handle(request) }
                .block(Duration.ofSeconds(10))!!
            val dropped = MockServerWebExchange.from(MockServerHttpRequest.get("/"))
            dropped.response.setComplete().block()
            runCatching { response.writeTo(dropped, WRITE_CONTEXT).block(Duration.ofSeconds(10)) }
            if (case == "idle") {
                idleCancelled.await(10, TimeUnit.SECONDS).assert().isTrue()
            }
            read.filter { it.nativeBuffer.refCnt() > 0 }.size.assert().describedAs(case).isZero()
            read.clear()
        }
    }

    @Test
    fun `RelayLifecycle stop aborts an active BFF proxy stream with an error instead of truncating cleanly`() {
        val lifecycle = RelayLifecycle().apply { start() }
        val upstreamCancelled = AtomicBoolean(false)
        val allocator = UnpooledByteBufAllocator(false)
        val factory = NettyDataBufferFactory(allocator)
        val firstChunk = Mono.fromCallable<DataBuffer> {
            factory.wrap(allocator.buffer(16).writeBytes("data: 1\n\n".toByteArray()))
        }
        val stream = Flux.concat(firstChunk, Flux.never()).doOnCancel { upstreamCancelled.set(true) }
        val webClient = WebClient.builder()
            .exchangeFunction {
                Mono.just(
                    ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(stream)
                        .build(),
                )
            }
            .build()
        val options = DatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val request = ServerRequest.create(
            MockServerWebExchange.from(MockServerHttpRequest.get("/api/datasets/live/wow/dataset/shop/live/query")),
            HandlerStrategies.withDefaults().messageReaders(),
        )
        val response = datasetBffRoutes(options, proxyWebClient = webClient, lifecycle = lifecycle)
            .route(request).flatMap { it.handle(request) }.block(Duration.ofSeconds(5))!!

        val failure = AtomicReference<Throwable>()
        val clean = AtomicBoolean(false)
        val done = CountDownLatch(1)
        val writeExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/"))
        val disposable = response.writeTo(writeExchange, WRITE_CONTEXT)
            .doOnSuccess { clean.set(true) }
            .doOnError { failure.set(it) }
            .doFinally { done.countDown() }
            .subscribe()
        try {
            lifecycle.stop()
            done.await(5, TimeUnit.SECONDS).assert().isTrue()
            clean.get().assert().isFalse()
            failure.get().assert().isInstanceOf(IOException::class.java)
            upstreamCancelled.get().assert().isTrue()
        } finally {
            disposable.dispose()
        }
    }

    private companion object {
        val WRITE_CONTEXT = object : ServerResponse.Context {
            override fun messageWriters() = HandlerStrategies.withDefaults().messageWriters()
            override fun viewResolvers(): List<ViewResolver> = emptyList()
        }
    }
}
