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

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Runtime console view-store configuration (`GET /console-config.json`) and optional `/view-store/...` relay:
 * unauthenticated config with `Cache-Control: no-store` and no upstream URL leak, fail-fast validation, disabled
 * relay by default, and full method/path/query/body/header forwarding with 502 problem JSON on failure.
 */
class ConsoleViewStoreRoutesTest {
    private data class Captured(
        val method: String,
        val path: String,
        val query: String?,
        val headers: Map<String, List<String>>,
        val body: String,
    )

    @Test
    fun `console properties should normalize valid values and reject invalid base-path or upstream-url`() {
        val defaults = ConsoleProperties()
        defaults.viewStore.enabled.assert().isFalse()
        defaults.viewStore.normalizedBasePath().assert().isEqualTo("")
        defaults.viewStore.normalizedUpstreamUrl().assert().isNull()
        defaults.viewStore.timeout.assert().isEqualTo(ConsoleProperties.ViewStore.DEFAULT_TIMEOUT)

        ConsoleProperties(ConsoleProperties.ViewStore(timeout = Duration.ofSeconds(5))).viewStore.validate()
        listOf(Duration.ZERO, Duration.ofMillis(-1)).forEach { bad ->
            assertThrows<IllegalArgumentException> {
                ConsoleProperties(ConsoleProperties.ViewStore(timeout = bad)).viewStore.validate()
            }
        }

        ConsoleProperties(ConsoleProperties.ViewStore(basePath = "/")).viewStore.normalizedBasePath()
            .assert().isEqualTo("")
        ConsoleProperties(ConsoleProperties.ViewStore(basePath = " /api/v1/ ")).viewStore.normalizedBasePath()
            .assert().isEqualTo("/api/v1")
        ConsoleProperties(ConsoleProperties.ViewStore(upstreamUrl = " http://view-store:8086/ "))
            .viewStore.normalizedUpstreamUrl().assert().isEqualTo("http://view-store:8086")
        ConsoleProperties(ConsoleProperties.ViewStore(upstreamUrl = "https://vs.internal/sub/"))
            .viewStore.normalizedUpstreamUrl().assert().isEqualTo("https://vs.internal/sub")

        listOf(
            "api",
            "http://evil.example",
            "https://evil.example/vs",
            "//evil.example/vs",
            "/foo://bar",
            "/\\evil.example",
            "/api?x=1",
            "/api#frag",
            "/api path",
            "/api\u0007",
        ).forEach { bad ->
            assertThrows<IllegalArgumentException> {
                ConsoleProperties(ConsoleProperties.ViewStore(basePath = bad)).viewStore.validate()
            }
        }

        listOf(
            "ftp://view-store:8086",
            "/view-store",
            "http://",
            "http:///no-host",
            "http://bad host:8086",
            "http://view-store:8086?x=1",
            "http://view-store:8086#frag",
            "http://admin:secret@view-store:8086",
            "https://user@view-store:8086",
            "http://@view-store:8086",
            "http://user:pass@[::1]:8086",
        ).forEach { bad ->
            assertThrows<IllegalArgumentException> {
                ConsoleProperties(ConsoleProperties.ViewStore(upstreamUrl = bad)).viewStore.validate()
            }
        }
    }

    @Test
    fun `refusing invalid console view-store urls or base-path must not echo credentials in message or cause`() {
        val secret = "s3cret-relay-pw"
        val token = "tok-9911"
        listOf(
            "syntax" to "http://admin:$secret@bad host:8086",
            "scheme" to "ftp://admin:$secret@view-store:8086",
            "user-info" to "https://admin:$secret@view-store:8086",
            "user-info-no-host" to "http://admin:$secret@/path",
            "query" to "https://view-store:8086?apiKey=$token",
            "fragment" to "https://view-store:8086#$token",
            "user-info-and-query" to "https://admin:$secret@view-store:8086?apiKey=$token",
        ).forEach { (kind, badUrl) ->
            val failure = assertThrows<IllegalArgumentException> {
                ConsoleProperties(ConsoleProperties.ViewStore(upstreamUrl = badUrl)).viewStore.validate()
            }
            failure.cause.assert().describedAs("$kind cause must be omitted").isNull()
            val exposed = generateSequence<Throwable>(failure) { it.cause }
                .joinToString("\n") { it.message.orEmpty() }
            exposed.assert()
                .describedAs("Validation failure for upstream-url ($kind)")
                .doesNotContain(secret, token, "view-store:8086", "bad host")
        }

        val basePathSecret = "s3cret-basepath-pw"
        val basePathFailure = assertThrows<IllegalArgumentException> {
            ConsoleProperties(
                ConsoleProperties.ViewStore(basePath = "https://admin:$basePathSecret@view-store.internal/vs"),
            ).viewStore.validate()
        }
        basePathFailure.cause.assert().isNull()
        basePathFailure.message.orEmpty().assert()
            .describedAs("Validation failure for wow.console.view-store.base-path")
            .doesNotContain(basePathSecret, "view-store.internal")
    }

    @Test
    fun `starting host with an invalid upstream-url must not leak credentials in the startup exception chain`() {
        val secret = "s3cret-startup-pw"
        val token = "tok-startup-42"
        listOf(
            "https://admin:$secret@view-store:8086?token=$token",
            "https://admin:$secret@view-store:8086",
            "http://admin:$secret@bad host:8086",
        ).forEach { badUrl ->
            val failure = assertThrows<Exception> {
                startConsoleRelay(
                    "wow.console.view-store.enabled" to true,
                    "wow.console.view-store.upstream-url" to badUrl,
                )
            }
            val chain = generateSequence<Throwable>(failure) { it.cause }
                .joinToString("\n") { it.message.orEmpty() }
            chain.assert()
                .describedAs("console-relay startup failure chain for invalid wow.console.view-store.upstream-url")
                .doesNotContain(secret, token)
        }
    }

    @Test
    fun `console-config should be unauthenticated with no-store and relay disabled by default`() {
        startConsoleRelay().use { server ->
            val config = server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
            config.header(HttpHeaders.CONTENT_TYPE).assert().contains(MediaType.APPLICATION_JSON_VALUE)
            config.header(HttpHeaders.CACHE_CONTROL).assert().contains("no-store")
            config.json["viewStore"]["enabled"].asBoolean().assert().isFalse()
            config.json["viewStore"]["basePath"].asString().assert().isEqualTo("")
            config.text.assert().doesNotContain("upstreamUrl")
            config.text.assert().doesNotContain("upstream-url")
            server.http.get("/view-store/views/v-1").status.assert().isEqualTo(NOT_FOUND)
        }
    }

    @Test
    fun `console-config should expose normalized basePath without leaking upstream-url and skip relay when disabled`() {
        startConsoleRelay(
            "wow.console.view-store.enabled" to false,
            "wow.console.view-store.base-path" to "/proxy/",
            "wow.console.view-store.upstream-url" to "http://internal-vs.local:8086/",
        ).use { server ->
            val config = server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
            config.json["viewStore"]["enabled"].asBoolean().assert().isFalse()
            config.json["viewStore"]["basePath"].asString().assert().isEqualTo("/proxy")
            config.text.assert().doesNotContain("internal-vs.local")
            server.http.get("/view-store/views/v-1").status.assert().isEqualTo(NOT_FOUND)
        }

        startConsoleRelay(
            "wow.console.view-store.enabled" to true,
            "wow.console.view-store.base-path" to "/gw/",
        ).use { server ->
            val config = server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
            config.json["viewStore"]["enabled"].asBoolean().assert().isTrue()
            config.json["viewStore"]["basePath"].asString().assert().isEqualTo("/gw")
            server.http.get("/view-store/views/v-1").status.assert().isEqualTo(NOT_FOUND)
        }
    }

    @Test
    fun `relay should forward method, path, query, body, and allowed headers while stripping hop-by-hop headers`() {
        val captured = AtomicReference<Captured>()
        withUpstream(captured) { upstreamPort ->
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:$upstreamPort/",
                "cosec.pipeline.mode" to "gateway",
            ).use { server ->
                val config = server.http.get(ConsoleViewStoreRoutes.CONFIG_PATH).assertOk()
                config.json["viewStore"]["enabled"].asBoolean().assert().isTrue()
                config.json["viewStore"]["basePath"].asString().assert().isEqualTo("")
                config.text.assert().doesNotContain(upstreamPort.toString())

                val client = HttpClient.newHttpClient()
                val postRes = client.send(postQueryRequest(server.http.base), HttpResponse.BodyHandlers.ofString())
                postRes.statusCode().assert().isEqualTo(OK)
                postRes.body().assert().isEqualTo("""{"ok":true}""")
                postRes.headers().firstValue("wow-request-id").orElse(null).assert().isEqualTo("req-99")
                postRes.headers().firstValue("x-hop-only").isPresent.assert().isFalse()
                assertCapturedPost(captured.get())

                val deleteUri = URI.create("${server.http.base}/view-store/view/v-1")
                val delRes = client.send(
                    HttpRequest.newBuilder(deleteUri).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                delRes.statusCode().assert().isEqualTo(NO_CONTENT)
                delRes.headers().firstValue("etag").orElse(null).assert().isEqualTo("\"v-1\"")
                captured.get().method.assert().isEqualTo("DELETE")

                val forbidden = server.http.get("/view-store/forbidden")
                forbidden.status.assert().isEqualTo(FORBIDDEN)
                forbidden.json["code"].asString().assert().isEqualTo("wow.auth.forbidden")

                val optionsRes = client.send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store"))
                        .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                optionsRes.statusCode().assert().isEqualTo(OK)
                captured.get().method.assert().isEqualTo("OPTIONS")
                captured.get().path.assert().isEqualTo("/view-store")

                listOf(
                    "/view-store/%2e%2e/secret",
                    "/view-store/..;x/secret",
                    "/view-store/%2e%2e;x/secret",
                ).forEach { badPath ->
                    val badRes = client.send(
                        HttpRequest.newBuilder(URI.create("${server.http.base}$badPath")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    badRes.statusCode().assert().describedAs(badPath).isEqualTo(BAD_REQUEST)
                    badRes.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElse("")
                        .assert().contains(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                }
            }
        }
    }

    /** The relay is a route of the console's public port: the internal port's headers are no client's to send. */
    @Test
    fun `relay should refuse a Wow header no client sends and reach no upstream`() {
        val captured = AtomicReference<Captured>()
        withUpstream(captured) { upstreamPort ->
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:$upstreamPort/",
            ).use { server ->
                val client = HttpClient.newHttpClient()
                mapOf(
                    "Wow-Service" to Triple(FORBIDDEN, "wow.auth.forbidden", "Forbidden"),
                    "wow-call" to Triple(FORBIDDEN, "wow.auth.forbidden", "Forbidden"),
                    "Wow-Reveal" to Triple(FORBIDDEN, "wow.auth.forbidden", "Forbidden"),
                    "Wow-Wiat" to Triple(BAD_REQUEST, "wow.request.malformed", "Malformed request"),
                ).forEach { (header, expected) ->
                    val (status, code, title) = expected
                    val request = HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-2"))
                        .GET().header(header, "x").build()
                    val refused = client.send(request, HttpResponse.BodyHandlers.ofString())
                    refused.statusCode().assert().describedAs(header).isEqualTo(status)
                    val json = WowJson.mapper.readTree(refused.body())
                    json["type"].asString().assert().describedAs(header).isEqualTo("urn:wow:error:$code")
                    json["code"].asString().assert().describedAs(header).isEqualTo(code)
                    json["title"].asString().assert().describedAs(header).isEqualTo(title)
                    json["detail"].asString().lowercase().assert().contains(header.lowercase())
                    captured.get().assert().describedAs(header).isNull()
                }
            }
        }
    }

    /** A CoSec-Identity the server does not take its callers from is the client's own. */
    @Test
    fun `relay should leave out an identity header the server does not believe`() {
        mapOf(
            mapOf("cosec.pipeline.mode" to "enforce") to false,
            mapOf("cosec.pipeline.mode" to null) to false,
            mapOf("cosec.pipeline.mode" to "gateway", "cosec.enabled" to "false") to false,
            mapOf("cosec.pipeline.caller" to "credential") to false,
            mapOf("cosec.pipeline.caller" to "forwarded-identity") to true,
            mapOf("cosec.pipeline.caller" to "FORWARDED_IDENTITY", "cosec.pipeline.mode" to "enforce") to true,
            mapOf("cosec.pipeline.mode" to " Gateway ") to true,
            mapOf("wow.cosec.mode" to "gateway") to true,
        ).forEach { (cosec, forwarded) ->
            val captured = AtomicReference<Captured>()
            withUpstream(captured) { upstreamPort ->
                startConsoleRelay(
                    "wow.console.view-store.enabled" to true,
                    "wow.console.view-store.upstream-url" to "http://127.0.0.1:$upstreamPort/",
                    *cosec.toList().toTypedArray(),
                ).use { server ->
                    HttpClient.newHttpClient()
                        .send(postQueryRequest(server.http.base), HttpResponse.BodyHandlers.ofString())
                        .statusCode().assert().isEqualTo(OK)
                    captured.get().headers.keys.assert().describedAs("$cosec")
                        .contains("authorization", "wow-user")
                    ("cosec-identity" in captured.get().headers).assert().describedAs("$cosec").isEqualTo(forwarded)
                }
            }
        }
    }

    @Test
    fun `relay path validation should reject traversal, matrix params, backslashes, control chars, and bad encoding`() {
        val relay = ViewStoreRelay("http://view-store.internal:8086/sub", WebClient.create())
        relay.resolveTargetUri("/view-store", null).assert()
            .isEqualTo(URI.create("http://view-store.internal:8086/sub/view-store"))
        relay.resolveTargetUri("/view-store/views/v-1", "limit=10").assert()
            .isEqualTo(URI.create("http://view-store.internal:8086/sub/view-store/views/v-1?limit=10"))
        relay.resolveTargetUri("/view-store/views/v-1", "bad query").assert().isNull()
        listOf(
            "/other/path",
            "/view-store/../secret",
            "/view-store/%2e%2e/secret",
            "/view-store/..;x/secret",
            "/view-store/%2e%2e;x/secret",
            "/view-store/./secret",
            "/view-store/%ZZ/secret",
            "/view-store/a\\b",
            "/view-store/a%5cb",
            "/view-store/a\u0000b",
            "/view-store/a%00b",
            "/view-store/a%2fb",
        ).forEach { badPath ->
            relay.resolveTargetUri(badPath, null).assert().describedAs(badPath).isNull()
        }
    }

    @Test
    fun `relay should return 502 problem JSON without leaking upstream-url when upstream is unreachable`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        startConsoleRelay(
            "wow.console.view-store.enabled" to true,
            "wow.console.view-store.upstream-url" to "http://127.0.0.1:$closedPort",
        ).use { server ->
            val failed = server.http.get("/view-store/views/v-1")
            failed.status.assert().isEqualTo(BAD_GATEWAY)
            failed.header(HttpHeaders.CONTENT_TYPE).assert().contains(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            failed.json["status"].asInt().assert().isEqualTo(BAD_GATEWAY)
            failed.text.assert().doesNotContain(closedPort.toString())
        }
    }

    @Test
    fun `relay should stream upstream answers larger than the default 256 KB codec buffer whole`() {
        val largeBody = "a".repeat(LARGE_RESPONSE_BYTES)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            when {
                exchange.requestMethod == "HEAD" -> exchange.sendResponseHeaders(OK, -1)
                exchange.requestURI.rawPath == "/view-store/not-modified" ->
                    exchange.sendResponseHeaders(NOT_MODIFIED, -1)

                else -> {
                    val payload = largeBody.toByteArray()
                    exchange.sendResponseHeaders(OK, payload.size.toLong())
                    exchange.responseBody.use { it.write(payload) }
                }
            }
            exchange.close()
        }
        upstream.start()
        try {
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
            ).use { server ->
                val res = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/system-views"))
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                res.statusCode().assert().isEqualTo(OK)
                res.body().assert().isEqualTo(largeBody)

                val headRes = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/system-views"))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                headRes.statusCode().assert().isEqualTo(OK)
                headRes.body().assert().isEmpty()

                val notModified = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/not-modified"))
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                notModified.statusCode().assert().isEqualTo(NOT_MODIFIED)
                notModified.body().assert().isEmpty()
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun `relay should abort a streaming upstream that stalls mid-body past the total timeout`() {
        val release = CountDownLatch(1)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            exchange.sendResponseHeaders(OK, 0)
            runCatching {
                exchange.responseBody.use { out ->
                    out.write("""{"partial":true""".toByteArray())
                    out.flush()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            exchange.close()
        }
        upstream.start()
        try {
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:${upstream.address.port}/",
                "wow.console.view-store.timeout" to "200ms",
            ).use { server ->
                val result = runCatching {
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().send(
                        HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/slow-stream"))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                }
                result.isFailure.assert().isTrue()
            }
        } finally {
            release.countDown()
            upstream.stop(0)
        }
    }

    @Test
    fun `relay should return 502 problem JSON when an upstream accepts the connection and stalls past timeout`() {
        ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0), 1) }.use { stub ->
            val accepted = CompletableFuture<Unit>()
            val release = CountDownLatch(1)
            val holding = thread(isDaemon = true, name = "console-relay-stalled-upstream") {
                stub.accept().use {
                    accepted.complete(Unit)
                    release.await()
                }
            }
            try {
                startConsoleRelay(
                    "wow.console.view-store.enabled" to true,
                    "wow.console.view-store.upstream-url" to "http://127.0.0.1:${stub.localPort}/",
                    "wow.console.view-store.timeout" to "500ms",
                ).use { server ->
                    val answering = CompletableFuture.supplyAsync { server.http.get("/view-store/views/v-1") }
                    accepted.get(5, TimeUnit.SECONDS)
                    val failed = answering.get(5, TimeUnit.SECONDS)
                    failed.status.assert().isEqualTo(BAD_GATEWAY)
                    failed.header(HttpHeaders.CONTENT_TYPE).assert().contains(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                    failed.json["status"].asInt().assert().isEqualTo(BAD_GATEWAY)
                    failed.json["detail"].asString().assert().contains("timed out")
                    failed.text.assert().doesNotContain(stub.localPort.toString())
                }
            } finally {
                release.countDown()
                holding.join(5_000)
            }
        }
    }

    @Test
    fun `relay attaches security headers on normal and refused responses`() {
        val captured = AtomicReference<Captured>()
        withUpstream(captured) { upstreamPort ->
            startConsoleRelay(
                "wow.console.view-store.enabled" to true,
                "wow.console.view-store.upstream-url" to "http://127.0.0.1:$upstreamPort/",
            ).use { server ->
                val client = HttpClient.newHttpClient()
                val ok = client.send(postQueryRequest(server.http.base), HttpResponse.BodyHandlers.ofString())
                ok.statusCode().assert().isEqualTo(OK)
                ok.headers().firstValue("x-content-type-options").orElse(null).assert().isEqualTo("nosniff")
                ok.headers().firstValue("referrer-policy").orElse(null).assert().isEqualTo("no-referrer")

                listOf("Wow-Service" to FORBIDDEN, "Wow-Wiat" to BAD_REQUEST).forEach { (header, expectedStatus) ->
                    val refused = client.send(
                        HttpRequest.newBuilder(URI.create("${server.http.base}/view-store/view/v-2"))
                            .GET().header(header, "x").build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                    refused.statusCode().assert().describedAs(header).isEqualTo(expectedStatus)
                    refused.headers().firstValue("x-content-type-options").orElse(null)
                        .assert().describedAs(header).isEqualTo("nosniff")
                    refused.headers().firstValue("referrer-policy").orElse(null)
                        .assert().describedAs(header).isEqualTo("no-referrer")
                }
            }
        }
    }

    @Test
    fun `relay propagates fatal JVM errors instead of translating to 502`() {
        val req = stubRelayRequest()
        val oomWebClient = WebClient.builder()
            .exchangeFunction { reactor.core.publisher.Mono.error(OutOfMemoryError("relay-oom")) }
            .build()
        val fatal = assertThrows<OutOfMemoryError> {
            ViewStoreRelay("http://view-store.internal:8086", oomWebClient)
                .forward(req).block(Duration.ofSeconds(5))
        }
        fatal.message.assert().isEqualTo("relay-oom")

        // Control: IOException still translates to 502.
        val ioWebClient = WebClient.builder()
            .exchangeFunction { reactor.core.publisher.Mono.error(java.io.IOException("down")) }
            .build()
        val control = ViewStoreRelay("http://view-store.internal:8086", ioWebClient)
            .forward(req).block(Duration.ofSeconds(5))!!
        control.statusCode().value().assert().isEqualTo(BAD_GATEWAY)
    }

    private fun stubRelayRequest() = org.springframework.web.reactive.function.server.ServerRequest.from(
        org.springframework.web.reactive.function.server.ServerRequest.create(
            org.springframework.web.server.adapter.DefaultServerWebExchange(
                object : org.springframework.http.server.reactive.AbstractServerHttpRequest(
                    org.springframework.http.HttpMethod.GET,
                    URI.create("http://localhost/view-store/views/v-1"),
                    null,
                    HttpHeaders.EMPTY,
                ) {
                    override fun getBody() =
                        reactor.core.publisher.Flux.empty<org.springframework.core.io.buffer.DataBuffer>()

                    override fun initCookies() =
                        org.springframework.util.LinkedMultiValueMap<String, org.springframework.http.HttpCookie>()

                    override fun initSslInfo() = null
                    override fun <T : Any> getNativeRequest(): T = throw UnsupportedOperationException()
                },
                object : org.springframework.http.server.reactive.AbstractServerHttpResponse(
                    org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance,
                ) {
                    override fun <T : Any> getNativeResponse(): T = throw UnsupportedOperationException()

                    override fun writeWithInternal(
                        body: org.reactivestreams.Publisher<out org.springframework.core.io.buffer.DataBuffer>,
                    ) = reactor.core.publisher.Mono.empty<Void>()

                    override fun writeAndFlushWithInternal(
                        body: org.reactivestreams.Publisher<
                            out org.reactivestreams.Publisher<out org.springframework.core.io.buffer.DataBuffer>,
                            >,
                    ) = reactor.core.publisher.Mono.empty<Void>()

                    override fun applyStatusCode() = Unit
                    override fun applyHeaders() = Unit
                    override fun applyCookies() = Unit
                },
                org.springframework.web.server.session.DefaultWebSessionManager(),
                org.springframework.http.codec.ServerCodecConfigurer.create(),
                org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver(),
            ),
            emptyList(),
        ),
    ).build()

    private fun withUpstream(captured: AtomicReference<Captured>, block: (Int) -> Unit) {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            val reqBody = exchange.requestBody.readAllBytes().decodeToString()
            captured.set(
                Captured(
                    method = exchange.requestMethod,
                    path = exchange.requestURI.rawPath,
                    query = exchange.requestURI.rawQuery,
                    headers = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.toList() },
                    body = reqBody,
                ),
            )
            when (exchange.requestURI.rawPath) {
                "/view-store/view/v-1" -> {
                    exchange.responseHeaders.add("ETag", "\"v-1\"")
                    exchange.sendResponseHeaders(NO_CONTENT, -1)
                }

                "/view-store/forbidden" -> {
                    val problem =
                        """{"type":"urn:wow:error:wow.auth.forbidden","title":"Forbidden","status":403,"code":"wow.auth.forbidden"}"""
                            .toByteArray()
                    exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                    exchange.sendResponseHeaders(FORBIDDEN, problem.size.toLong())
                    exchange.responseBody.use { it.write(problem) }
                }

                else -> {
                    val reply = """{"ok":true}""".toByteArray()
                    exchange.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    exchange.responseHeaders.add("Wow-Request-Id", "req-99")
                    exchange.responseHeaders.add(HttpHeaders.CONNECTION, "x-hop-only, , keep-alive")
                    exchange.responseHeaders.add("X-Hop-Only", "drop-me")
                    exchange.sendResponseHeaders(OK, reply.size.toLong())
                    exchange.responseBody.use { it.write(reply) }
                }
            }
            exchange.close()
        }
        upstream.start()
        try {
            block(upstream.address.port)
        } finally {
            upstream.stop(0)
        }
    }

    private fun postQueryRequest(base: URI): HttpRequest {
        val uri = URI.create("$base/view-store/view/snapshot/query?definitionId=ops.parked&limit=10")
        return HttpRequest.newBuilder(uri)
            .POST(HttpRequest.BodyPublishers.ofString("""{"kind":"cursor"}"""))
            .header("Authorization", "Bearer tok-1")
            .header("CoSec-Identity", "id-1")
            .header("CoSec-Device-Id", "dev-1")
            .header("CoSec-Space-Id", "space-1")
            .header("Wow-User", "alice")
            .header("Wow-Scope", "owner=\"(shared)\"")
            .header("Wow-Request-Id", "req-99")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("If-Match", "\"3\"")
            .header("If-None-Match", "\"2\"")
            .header("Last-Event-ID", "evt-7")
            .header("Traceparent", TRACEPARENT)
            .header("Tracestate", "rojo=00f067aa0ba902b7")
            .header("Proxy-Authorization", "Basic secret")
            .header("X-Not-Forwarded", "drop-me")
            .build()
    }

    private fun assertCapturedPost(seen: Captured) {
        seen.method.assert().isEqualTo("POST")
        seen.path.assert().isEqualTo("/view-store/view/snapshot/query")
        seen.query.assert().isEqualTo("definitionId=ops.parked&limit=10")
        seen.body.assert().isEqualTo("""{"kind":"cursor"}""")
        seen.headers["authorization"]?.single().assert().isEqualTo("Bearer tok-1")
        seen.headers["cosec-identity"]?.single().assert().isEqualTo("id-1")
        seen.headers["cosec-device-id"]?.single().assert().isEqualTo("dev-1")
        seen.headers["cosec-space-id"]?.single().assert().isEqualTo("space-1")
        seen.headers["wow-user"]?.single().assert().isEqualTo("alice")
        seen.headers["wow-scope"]?.single().assert().isEqualTo("owner=\"(shared)\"")
        seen.headers["wow-request-id"]?.single().assert().isEqualTo("req-99")
        seen.headers["if-match"]?.single().assert().isEqualTo("\"3\"")
        seen.headers["if-none-match"]?.single().assert().isEqualTo("\"2\"")
        seen.headers["last-event-id"]?.single().assert().isEqualTo("evt-7")
        seen.headers["traceparent"]?.single().assert().isEqualTo(TRACEPARENT)
        seen.headers["tracestate"]?.single().assert().isEqualTo("rojo=00f067aa0ba902b7")
        seen.headers.containsKey("proxy-authorization").assert().isFalse()
        seen.headers.containsKey("x-not-forwarded").assert().isFalse()
    }

    private companion object {
        const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        const val OK = 200
        const val NO_CONTENT = 204
        const val NOT_MODIFIED = 304
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val BAD_GATEWAY = 502
        const val LARGE_RESPONSE_BYTES = 512 * 1024
    }
}
