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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.server.HandlerStrategies
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import java.io.IOException
import java.net.URI
import java.time.Duration

/** Upstream name validation and fatal JVM error propagation on [FederatedDatasetBff]. */
class FederatedDatasetBffHardeningTest {
    @Test
    fun `upstream names outside RFC 3986 unreserved characters or dot segments are refused at construction`() {
        val base = URI.create("http://127.0.0.1:8080")
        listOf("", ".", "..", "a%b", "a?b", "a;b", "a#b", "a/b", "a\\b", "a b", "目录").forEach { bad ->
            val failure = assertThrows<IllegalArgumentException> {
                FederatedDatasetBffOptions(mapOf(bad to base))
            }
            failure.message.assert().describedAs(bad).contains(bad)
        }
        val valid = FederatedDatasetBffOptions(mapOf("catalog-1_a.b~2" to base))
        valid.upstreams.keys.assert().containsExactly("catalog-1_a.b~2")
    }

    @Test
    fun `BFF proxy propagates fatal JVM errors instead of translating to 503`() {
        val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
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
        val escaped = CompletableDeferred<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, failure ->
                escaped.complete(failure)
            },
        )
        try {
            val proxyFatal = assertThrows<OutOfMemoryError> {
                federatedDatasetBffRoutes(options, webClient = oomClient, scope = scope)
                    .route(request).flatMap { it.handle(request) }
                    .block(Duration.ofSeconds(5))
            }
            proxyFatal.message.assert().isEqualTo("bff-proxy-oom")
            val relayed = runBlocking { withTimeout(5_000) { escaped.await() } }
            relayed.assert().isInstanceOf(OutOfMemoryError::class.java)
            relayed.message.assert().isEqualTo("bff-proxy-oom")

            // Control: IOException on proxy still answers 503.
            val ioClient = WebClient.builder()
                .exchangeFunction { Mono.error(IOException("upstream down")) }
                .build()
            val control = federatedDatasetBffRoutes(options, webClient = ioClient, scope = scope)
                .route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(5))!!
            control.statusCode().value().assert().isEqualTo(503)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `BFF directory listing propagates wrapped fatal JVM errors instead of translating to 503`() {
        val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val listRouter = federatedDatasetBffRoutes(
            options = options,
            fetcher = DatasetDirectoryFetcher { _, _, _, _ ->
                throw IllegalStateException("wrapped", OutOfMemoryError("bff-list-oom"))
            },
        )
        val request = ServerRequest.create(
            MockServerWebExchange.from(
                MockServerHttpRequest.get("/wow/dataset").accept(MediaType.APPLICATION_JSON),
            ),
            HandlerStrategies.withDefaults().messageReaders(),
        )
        val listFatal = assertThrows<OutOfMemoryError> {
            listRouter.route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(5))
        }
        listFatal.message.assert().isEqualTo("bff-list-oom")
    }

    @Test
    fun `BFF directory listing redacts JacksonException response tokens at WARN`() {
        val marker = "SECRETTOKEN4711"
        val logger = LoggerFactory.getLogger("me.ahoo.wow.http.bff") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
            val badJsonClient = WebClient.builder()
                .exchangeFunction {
                    Mono.just(
                        ClientResponse.create(HttpStatus.OK)
                            .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                            .body(marker)
                            .build(),
                    )
                }
                .build()
            val request = ServerRequest.create(
                MockServerWebExchange.from(
                    MockServerHttpRequest.get("/wow/dataset").accept(MediaType.APPLICATION_JSON),
                ),
                HandlerStrategies.withDefaults().messageReaders(),
            )
            val response = federatedDatasetBffRoutes(options, webClient = badJsonClient)
                .route(request).flatMap { it.handle(request) }
                .block(Duration.ofSeconds(5))!!
            response.statusCode().value().assert().isEqualTo(503)
            appender.list.assert().isNotEmpty()
            appender.list.forEach { event ->
                event.formattedMessage.assert().doesNotContain(marker)
                assertNoMarker(event.throwableProxy, marker)
            }
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `BFF directory listing warns of why an upstream failed, quoting nothing it answered`() {
        val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val json = assertThrows<JacksonException> { WowJson.mapper.readTree(MARKER) }
        val failures = listOf(
            RuntimeException(MARKER, json) to "(line 1, column ",
            WebClientResponseException.create(500, MARKER, HttpHeaders(), MARKER.toByteArray(), null) to "HTTP 500",
            WowProblemException("wow.peer.unavailable", 503, RetryAdvice.NONE, null, MARKER) to
                "wow.peer.unavailable, HTTP 503",
            IllegalStateException(MARKER) to "java.lang.IllegalStateException",
        )
        failures.forEach { (failure, reason) ->
            val routes = federatedDatasetBffRoutes(
                options = options,
                fetcher = DatasetDirectoryFetcher { _, _, _, _ -> throw failure },
            )
            warningOf(routes, "/wow/dataset").assert().contains("'live'", reason)
        }
    }

    @Test
    fun `BFF proxy warns of why an upstream failed, quoting nothing of the failure's message`() {
        val options = FederatedDatasetBffOptions(mapOf("live" to URI.create("http://upstream.test")))
        val client = WebClient.builder()
            .exchangeFunction { Mono.error(IOException(MARKER)) }
            .build()
        val routes = federatedDatasetBffRoutes(options, webClient = client)
        warningOf(routes, "/api/datasets/live/wow/dataset/shop/orders/query")
            .assert().contains("'live'", "java.io.IOException")
    }

    /** Answers a GET of [path] by [routes], and the one warning logged meanwhile, which holds no [MARKER] anywhere. */
    private fun warningOf(routes: RouterFunction<ServerResponse>, path: String): String {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.http.bff") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val request = ServerRequest.create(
                MockServerWebExchange.from(MockServerHttpRequest.get(path).accept(MediaType.APPLICATION_JSON)),
                HandlerStrategies.withDefaults().messageReaders(),
            )
            routes.route(request).flatMap { it.handle(request) }.block(Duration.ofSeconds(5))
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

    private companion object {
        const val MARKER = "SECRETTOKEN4711"
    }
}
