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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Hardening tests for the Wow Insights dataset BFF: upstream name validation, fatal JVM error propagation on proxy and
 * directory listing, redacted WARN logs quoting nothing from upstream bodies, `CoSec-Identity` trust policy,
 * `ignoreUnknownFields = false` on `wow.bff.datasets.*`, hop-by-hop header stripping, and router ordering before SPA
 * fallback.
 */
class DatasetBffHardeningTest {
    private fun startBffContext(vararg properties: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatasetBffConfiguration::class.java)
            .web(WebApplicationType.NONE)
            .run(
                "--spring.main.banner-mode=off",
                "--spring.config.name=none",
                *properties.map { "--$it" }.toTypedArray(),
            )

    private fun startPortal(vararg properties: String): ConfigurableApplicationContext =
        SpringApplicationBuilder(AnalyticsInsightsServer::class.java)
            .initializers({ context -> context.beanFactory.addBeanPostProcessor(OwnEventLoops) })
            .run(
                "--spring.main.banner-mode=off",
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--wow.cosec.mode=disabled",
                *properties.map { "--$it" }.toTypedArray(),
            )

    @Test
    fun `upstream names outside RFC 3986 unreserved characters or dot segments are refused`() {
        val base = URI.create("http://127.0.0.1:8080")
        listOf("", ".", "..", "a%b", "a?b", "a;b", "a#b", "a/b", "a\\b", "a b", "目录").forEach { bad ->
            val failure = assertThrows<IllegalArgumentException> {
                DatasetBffOptions(mapOf(bad to base))
            }
            failure.message.assert().describedAs(bad).contains(bad)
        }
        val valid = DatasetBffOptions(mapOf("catalog-1_a.b~2" to base))
        valid.upstreams.keys.assert().containsExactly("catalog-1_a.b~2")
    }

    @Test
    fun `proxy propagates fatal JVM errors instead of translating to 503`() {
        val options = DatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val oomClient = WebClient.builder()
            .exchangeFunction { Mono.error(OutOfMemoryError("bff-proxy-oom")) }
            .build()
        val request = ServerRequest.create(
            MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/datasets/live/wow/dataset/shop/orders/query")
                    .accept(MediaType.APPLICATION_JSON),
            ),
            HandlerStrategies.withDefaults().messageReaders(),
        )
        val fatal = assertThrows<OutOfMemoryError> {
            datasetBffRoutes(options, proxyWebClient = oomClient)
                .route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(5))
        }
        fatal.message.assert().isEqualTo("bff-proxy-oom")

        // Control: IOException still translates to 503.
        val ioClient = WebClient.builder()
            .exchangeFunction { Mono.error(IOException("upstream down")) }
            .build()
        val control = datasetBffRoutes(options, proxyWebClient = ioClient)
            .route(request).flatMap { it.handle(request) }
            .block(Duration.ofSeconds(5))!!
        control.statusCode().value().assert().isEqualTo(503)
    }

    @Test
    fun `directory listing propagates wrapped fatal JVM errors instead of translating to 503`() {
        val options = DatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val listRouter = datasetBffRoutes(
            options = options,
            fetcher = DatasetDirectoryFetcher { _, _, _, _ ->
                Mono.error(IllegalStateException("wrapped", OutOfMemoryError("bff-list-oom")))
            },
        )
        val request = ServerRequest.create(
            MockServerWebExchange.from(MockServerHttpRequest.get("/wow/dataset").accept(MediaType.APPLICATION_JSON)),
            HandlerStrategies.withDefaults().messageReaders(),
        )
        val listFatal = assertThrows<OutOfMemoryError> {
            listRouter.route(request).flatMap { it.handle(request) }.block(Duration.ofSeconds(5))
        }
        listFatal.message.assert().isEqualTo("bff-list-oom")

        // Fatal directly inside WebClientDatasetDirectoryFetcher also propagates untouched.
        val oomClient = WebClient.builder().exchangeFunction { Mono.error(OutOfMemoryError("wc-list-oom")) }.build()
        val wcFatal = assertThrows<OutOfMemoryError> {
            datasetBffRoutes(options, fetcher = WebClientDatasetDirectoryFetcher(oomClient, timeout = options.timeout))
                .route(request).flatMap { it.handle(request) }.block(Duration.ofSeconds(5))
        }
        wcFatal.message.assert().isEqualTo("wc-list-oom")

        // Non-fatal custom fetcher failure degrades to 503.
        val degradedRouter = datasetBffRoutes(
            options = options,
            fetcher = DatasetDirectoryFetcher { _, _, _, _ -> Mono.error(IOException("custom-fail")) },
        )
        degradedRouter.route(request).flatMap { it.handle(request) }.block(Duration.ofSeconds(5))!!
            .statusCode().value().assert().isEqualTo(503)
    }

    @Test
    fun `directory listing and proxy warn without quoting response bodies or exception messages`() {
        val options = DatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val badJsonClient = WebClient.builder()
            .exchangeFunction {
                Mono.just(
                    ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(MARKER)
                        .build(),
                )
            }
            .build()
        val badJsonRoutes = datasetBffRoutes(
            options = options,
            fetcher = WebClientDatasetDirectoryFetcher(badJsonClient, timeout = options.timeout),
        )
        warningOf(
            "me.ahoo.wow.analytics.insights.server",
            badJsonRoutes,
            "/wow/dataset",
            expectedStatus = 503,
        ).assert().contains("'live'", "(line 1, column ")

        val jsonFailure = assertThrows<JacksonException> { WowJson.mapper.readTree(MARKER) }
        val failures = listOf(
            RuntimeException(MARKER, jsonFailure) to "(line 1, column ",
            WebClientResponseException.create(500, MARKER, HttpHeaders(), MARKER.toByteArray(), null) to "HTTP 500",
            IllegalStateException(MARKER) to "java.lang.IllegalStateException",
        )
        failures.forEach { (failure, reason) ->
            val client = WebClient.builder().exchangeFunction { Mono.error(failure) }.build()
            val routes = datasetBffRoutes(
                options = options,
                fetcher = WebClientDatasetDirectoryFetcher(client, timeout = options.timeout),
            )
            warningOf("me.ahoo.wow.analytics.insights.server", routes, "/wow/dataset", expectedStatus = 503)
                .assert().contains("'live'", reason)
        }

        val ioClient = WebClient.builder().exchangeFunction { Mono.error(IOException(MARKER)) }.build()
        val proxyRoutes = datasetBffRoutes(options, proxyWebClient = ioClient)
        warningOf(
            "me.ahoo.wow.platform.console.relay",
            proxyRoutes,
            "/api/datasets/live/wow/dataset/shop/orders/query",
            expectedStatus = 503,
        ).assert().contains("live", "java.io.IOException")
    }

    @Test
    fun `CoSec-Identity is relayed only when trusted or explicitly forwarded, and hop-by-hop headers are stripped`() {
        val seen = CopyOnWriteArrayList<HttpHeaders>()
        val upstreamRoutes = RouterFunctions.route(
            RequestPredicates.GET("/wow/dataset").or(RequestPredicates.GET("/wow/dataset/**")),
        ) { request ->
            seen += request.headers().asHttpHeaders()
            ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONNECTION, "x-resp-hop, , keep-alive")
                .header("X-Resp-Hop", "drop-me")
                .header(HttpHeaders.PROXY_AUTHENTICATE, "Basic")
                .header("X-Resp-Kept", "yes")
                .bodyValue("""{"datasets":[]}""")
        }
        TestUpstreamServer(upstreamRoutes).use { upstream ->
            mapOf(
                "cosec.pipeline.mode=gateway" to "id-1",
                "cosec.pipeline.caller=forwarded-identity" to "id-1",
                "cosec.pipeline.mode=enforce" to null,
                "cosec.enabled=false" to null,
                "wow.peer.forwarded-headers=Authorization, cosec-identity" to "id-1",
            ).forEach { (mode, expectedIdentity) ->
                seen.clear()
                startBffContext(
                    "wow.bff.datasets.upstreams.ordering=${upstream.baseUri}",
                    mode,
                ).use { context ->
                    @Suppress("UNCHECKED_CAST")
                    val routes = context.getBean(
                        "insightsDatasetBffRouter",
                        RouterFunction::class.java,
                    ) as RouterFunction<ServerResponse>
                    val client = WebTestClient.bindToRouterFunction(routes).build()
                    verifyRelayedHeaders(client)
                }
                seen.assert().describedAs(mode).hasSize(2)
                seen.forEach { headers ->
                    headers.getFirst("CoSec-Identity").assert().describedAs(mode).isEqualTo(expectedIdentity)
                    headers.getFirst("traceparent").assert().isEqualTo(TRACEPARENT)
                    // The relay's own HTTP client names itself; the caller's name stays here.
                    headers.getFirst(HttpHeaders.USER_AGENT).assert().isNotEqualTo("spoofed-ua/1.0")
                    STRIPPED_HEADERS.forEach { name ->
                        headers.getFirst(name).assert().describedAs(name).isNull()
                    }
                }
            }
        }
    }

    private fun verifyRelayedHeaders(client: WebTestClient) {
        listOf("/wow/dataset", "/api/datasets/ordering/wow/dataset/shop/orders/query").forEach { path ->
            val res = client.get().uri(path)
                .header("CoSec-Identity", "id-1")
                .header("traceparent", TRACEPARENT)
                .header("X-Trace", "t-1")
                .header(HttpHeaders.COOKIE, "session=secret-cookie")
                .header("X-Real-IP", "198.51.100.9")
                .header("X-Original-URL", "/admin")
                .header("X-Rewrite-URL", "/internal")
                .header("X-Remote-User", "root")
                .header(HttpHeaders.USER_AGENT, "spoofed-ua/1.0")
                .header(HttpHeaders.CONNECTION, "x-req-hop, , keep-alive")
                .header("X-Req-Hop", "drop-req")
                .header("Proxy-Connection", "keep-alive")
                .header("Forwarded", "for=198.51.100.1;proto=https")
                .header("X-Forwarded-For", "198.51.100.1")
                .header("X-Forwarded-Host", "spoofed.example")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Port", "8443")
                .header("X-Forwarded-Prefix", "/spoof")
                .header("X-Forwarded-Custom", "spoofed")
                .exchange()
                .expectStatus().isOk
                .expectBody().returnResult()
            if (path != "/wow/dataset") {
                res.responseHeaders.getFirst("X-Resp-Kept").assert().isEqualTo("yes")
                res.responseHeaders.getFirst("X-Resp-Hop").assert().isNull()
                res.responseHeaders.getFirst(HttpHeaders.PROXY_AUTHENTICATE).assert().isNull()
                res.responseHeaders.getFirst(HttpHeaders.CONNECTION).assert().isNull()
            }
        }
    }

    @Test
    fun `datasetBffRoutes defaults to withholding CoSec-Identity on both listing and proxy`() {
        val seen = CopyOnWriteArrayList<String>()
        val upstreamRoutes = RouterFunctions.route(
            RequestPredicates.GET("/wow/dataset").or(RequestPredicates.GET("/wow/dataset/**")),
        ) { request ->
            seen += request.headers().firstHeader("CoSec-Identity") ?: "none"
            ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue("""{"datasets":[]}""")
        }
        TestUpstreamServer(upstreamRoutes).use { upstream ->
            val options = DatasetBffOptions(mapOf("ordering" to upstream.baseUri))
            val defaultClient = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()
            listOf("/wow/dataset", "/api/datasets/ordering/wow/dataset/shop/orders/query").forEach { path ->
                defaultClient.get().uri(path).header("CoSec-Identity", "id-1").exchange().expectStatus().isOk
            }
            seen.assert().containsExactly("none", "none")

            seen.clear()
            val trustingClient = WebTestClient.bindToRouterFunction(
                datasetBffRoutes(options, forwardsIdentity = true),
            ).build()
            listOf("/wow/dataset", "/api/datasets/ordering/wow/dataset/shop/orders/query").forEach { path ->
                trustingClient.get().uri(path).header("CoSec-Identity", "id-1").exchange().expectStatus().isOk
            }
            seen.assert().containsExactly("id-1", "id-1")
        }
    }

    @Test
    fun `unknown wow bff datasets properties fail binding and custom prefix routes win over SPA fallback`(
        @TempDir tempDir: Path,
    ) {
        assertThrows<Exception> {
            startBffContext("wow.bff.datasets.unknown-option=true").close()
        }

        Files.writeString(tempDir.resolve("index.html"), "<!doctype html><title>SPA</title>")
        val upstreamRoutes = RouterFunctions.route(RequestPredicates.GET("/wow/dataset/shop/orders/query")) {
            ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue("""{"from":"upstream"}""")
        }
        TestUpstreamServer(upstreamRoutes).use { upstream ->
            startPortal(
                "wow.bff.datasets.prefix=/custom-datasets",
                "wow.bff.datasets.upstreams.ordering=${upstream.baseUri}",
                "spring.web.resources.static-locations=${tempDir.toUri()}",
            ).use { context ->
                val client = WebTestClient.bindToApplicationContext(context).build()
                client.get().uri("/custom-datasets/ordering/wow/dataset/shop/orders/query")
                    .accept(MediaType.TEXT_HTML, MediaType.APPLICATION_JSON)
                    .exchange()
                    .expectStatus().isOk
                    .expectBody(String::class.java)
                    .isEqualTo("""{"from":"upstream"}""")
            }
        }
    }

    private fun warningOf(
        loggerName: String,
        routes: RouterFunction<ServerResponse>,
        path: String,
        expectedStatus: Int,
    ): String {
        val logger = LoggerFactory.getLogger(loggerName) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val request = ServerRequest.create(
                MockServerWebExchange.from(MockServerHttpRequest.get(path).accept(MediaType.APPLICATION_JSON)),
                HandlerStrategies.withDefaults().messageReaders(),
            )
            val response = routes.route(request).flatMap { it.handle(request) }.block(Duration.ofSeconds(5))!!
            response.statusCode().value().assert().isEqualTo(expectedStatus)
            val warning = appender.list.single { it.level == Level.WARN }
            warning.formattedMessage.assert().doesNotContain(MARKER)
            assertNoMarker(warning.throwableProxy, MARKER)
            return warning.formattedMessage
        } finally {
            logger.detachAppender(appender)
        }
    }

    private fun assertNoMarker(proxy: IThrowableProxy?, marker: String) {
        if (proxy == null) return
        proxy.message?.assert()?.doesNotContain(marker)
        assertNoMarker(proxy.cause, marker)
        proxy.suppressed?.forEach { assertNoMarker(it, marker) }
    }

    private object OwnEventLoops : BeanPostProcessor {
        override fun postProcessBeforeInitialization(bean: Any, beanName: String): Any {
            if (bean is ReactorResourceFactory) bean.isUseGlobalResources = false
            return bean
        }
    }

    @Test
    fun `proxy and directory listing forward explicit allowlist headers and drop unlisted spoofable headers`() {
        val seen = CopyOnWriteArrayList<HttpHeaders>()
        val upstreamRoutes = RouterFunctions.route(
            RequestPredicates.GET("/wow/dataset").or(RequestPredicates.POST("/wow/dataset/**")),
        ) { request ->
            seen += request.headers().asHttpHeaders()
            ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"datasets":[]}""")
        }
        TestUpstreamServer(upstreamRoutes).use { upstream ->
            val options = DatasetBffOptions(mapOf("ordering" to upstream.baseUri))
            val client = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()

            client.post().uri("/api/datasets/ordering/wow/dataset/shop/orders/query")
                .header(HttpHeaders.AUTHORIZATION, "Bearer tok-1")
                .header("CoSec-Device-Id", "dev-1")
                .header("CoSec-Space-Id", "space-1")
                .header("CoSec-Request-Id", "creq-1")
                .header("Wow-Request-Id", "wreq-1")
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.IF_NONE_MATCH, "\"v1\"")
                .header("Last-Event-ID", "ev-7")
                .header("traceparent", TRACEPARENT)
                .header("tracestate", "vendor=1")
                .header(HttpHeaders.COOKIE, "sid=secret")
                .header("X-Real-IP", "10.0.0.9")
                .header("X-Original-URL", "/secret")
                .header("X-Rewrite-URL", "/secret")
                .header("X-Remote-User", "admin")
                .header("X-Custom-Header", "nope")
                .bodyValue("""{"kind":"list"}""")
                .exchange()
                .expectStatus().isOk

            val proxyHeaders = seen.single()
            proxyHeaders.getFirst(HttpHeaders.AUTHORIZATION).assert().isEqualTo("Bearer tok-1")
            proxyHeaders.getFirst("CoSec-Device-Id").assert().isEqualTo("dev-1")
            proxyHeaders.getFirst("CoSec-Space-Id").assert().isEqualTo("space-1")
            proxyHeaders.getFirst("CoSec-Request-Id").assert().isEqualTo("creq-1")
            proxyHeaders.getFirst("Wow-Request-Id").assert().isEqualTo("wreq-1")
            proxyHeaders.getFirst(HttpHeaders.CONTENT_TYPE).assert().isEqualTo(MediaType.APPLICATION_JSON_VALUE)
            proxyHeaders.getFirst(HttpHeaders.ACCEPT).assert().isEqualTo(MediaType.APPLICATION_JSON_VALUE)
            proxyHeaders.getFirst(HttpHeaders.IF_NONE_MATCH).assert().isEqualTo("\"v1\"")
            proxyHeaders.getFirst("Last-Event-ID").assert().isEqualTo("ev-7")
            proxyHeaders.getFirst("traceparent").assert().isEqualTo(TRACEPARENT)
            proxyHeaders.getFirst("tracestate").assert().isEqualTo("vendor=1")
            listOf("Cookie", "X-Real-IP", "X-Original-URL", "X-Rewrite-URL", "X-Remote-User", "X-Custom-Header")
                .forEach { forbidden ->
                    proxyHeaders.getFirst(forbidden).assert().describedAs(forbidden).isNull()
                }
        }
    }

    private companion object {
        const val MARKER = "SECRETTOKEN4711"
        const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        val STRIPPED_HEADERS = listOf(
            "X-Trace",
            "Cookie",
            "X-Real-IP",
            "X-Original-URL",
            "X-Rewrite-URL",
            "X-Remote-User",
            "X-Req-Hop",
            "Proxy-Connection",
            HttpHeaders.CONNECTION,
            "Forwarded",
            "X-Forwarded-For",
            "X-Forwarded-Host",
            "X-Forwarded-Proto",
            "X-Forwarded-Port",
            "X-Forwarded-Prefix",
            "X-Forwarded-Custom",
        )
    }
}
