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

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.InetSocketAddress
import java.net.URI
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared refusal table running against BOTH platform relays mounted side by side in [AnalyticsInsightsServer]:
 * the view-store relay (`/view-store/...`) and the dataset BFF (`/api/datasets/{upstream}/wow/dataset/...` and
 * `GET /wow/dataset`). Verifies equal status, error code, problem content type, security headers, and zero upstream
 * calls on every refusal case.
 */
class SharedRelayRefusalTableTest {
    private data class RefusalCase(
        val name: String,
        val pathSuffix: String = "",
        val headers: List<Pair<String, String>> = emptyList(),
        val expectedStatus: Int,
        val expectedCode: String,
        val appliesToListing: Boolean = false,
    )

    private fun startServer(vararg properties: String): ConfigurableApplicationContext =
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
    fun `view-store relay and dataset BFF enforce identical refusals and security headers before calling upstream`() {
        val upstreamHits = AtomicInteger(0)
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = executor
            createContext("/") { exchange ->
                upstreamHits.incrementAndGet()
                exchange.use {
                    it.requestBody.readAllBytes()
                    val body = """{"datasets":[]}""".toByteArray()
                    it.responseHeaders.add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
            start()
        }
        try {
            val baseUrl = "http://127.0.0.1:${upstream.address.port}"
            startServer(
                "wow.bff.datasets.prefix=/api/datasets",
                "wow.bff.datasets.upstreams.catalog=$baseUrl",
                "wow.console.view-store.enabled=true",
                "wow.console.view-store.upstream-url=$baseUrl",
            ).use { context ->
                val client = WebTestClient.bindToApplicationContext(context)
                    .configureClient()
                    .responseTimeout(Duration.ofSeconds(15))
                    .build()

                for (case in REFUSAL_CASES) {
                    assertRefused(client, "view-store: ${case.name}", "/view-store/view${case.pathSuffix}", case)
                    assertRefused(
                        client,
                        "bff-proxy: ${case.name}",
                        "/api/datasets/catalog/wow/dataset${case.pathSuffix}/shop/orders/query",
                        case,
                    )
                    if (case.appliesToListing) {
                        assertRefused(client, "bff-list: ${case.name}", "/wow/dataset${case.pathSuffix}", case)
                    }
                }
                upstreamHits.get().assert().isZero()
            }
        } finally {
            upstream.stop(0)
            executor.shutdownNow()
        }
    }

    private fun assertRefused(client: WebTestClient, label: String, rawUri: String, case: RefusalCase) {
        val result = client.get().uri(URI.create(rawUri))
            .headers { h -> case.headers.forEach { (k, v) -> h.add(k, v) } }
            .exchange()
            .expectStatus().isEqualTo(case.expectedStatus)
            .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectHeader().valueEquals("X-Frame-Options", "DENY")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().exists("Content-Security-Policy")
            .expectBody()
            .returnResult()
        val json = WowJson.mapper.readTree(result.responseBody!!)
        json["code"].asString().assert().describedAs(label).isEqualTo(case.expectedCode)
        json["status"].asInt().assert().describedAs(label).isEqualTo(case.expectedStatus)
    }

    private object OwnEventLoops : BeanPostProcessor {
        override fun postProcessBeforeInitialization(bean: Any, beanName: String): Any {
            if (bean is ReactorResourceFactory) bean.isUseGlobalResources = false
            return bean
        }
    }

    private companion object {
        private fun headerCase(
            name: String,
            status: Int,
            code: String,
            vararg headers: Pair<String, String>,
        ) = RefusalCase(
            name = name,
            headers = headers.toList(),
            expectedStatus = status,
            expectedCode = code,
            appliesToListing = true,
        )

        private fun pathCase(name: String, suffix: String, listing: Boolean = false) = RefusalCase(
            name = name,
            pathSuffix = suffix,
            expectedStatus = 400,
            expectedCode = FrameworkCodes.REQUEST_MALFORMED,
            appliesToListing = listing,
        )

        val REFUSAL_CASES: List<RefusalCase> = listOf(
            headerCase("internal Wow-Call", 403, FrameworkCodes.AUTH_FORBIDDEN, "Wow-Call" to "x"),
            headerCase("lowercase wow-service", 403, FrameworkCodes.AUTH_FORBIDDEN, "wow-service" to "svc"),
            headerCase("lowercase wow-reveal", 403, FrameworkCodes.AUTH_FORBIDDEN, "wow-reveal" to "display"),
            headerCase("unknown lowercase wow-wiat", 400, FrameworkCodes.REQUEST_MALFORMED, "wow-wiat" to "x"),
            headerCase(
                "unknown then internal",
                403,
                FrameworkCodes.AUTH_FORBIDDEN,
                "Wow-Unknown" to "x",
                "wow-call" to "y",
            ),
            headerCase(
                "internal then unknown",
                403,
                FrameworkCodes.AUTH_FORBIDDEN,
                "wow-reveal" to "display",
                "Wow-Unknown" to "x",
            ),
            headerCase(
                "internal Wow-Service in Connection",
                403,
                FrameworkCodes.AUTH_FORBIDDEN,
                HttpHeaders.CONNECTION to "wow-service",
                "Wow-Service" to "svc",
            ),
            headerCase(
                "unknown Wow-Wiat in Connection",
                400,
                FrameworkCodes.REQUEST_MALFORMED,
                HttpHeaders.CONNECTION to "wow-wiat",
                "Wow-Wiat" to "x",
            ),
            headerCase(
                "duplicate Wow-Request-Id",
                400,
                FrameworkCodes.REQUEST_MALFORMED,
                "Wow-Request-Id" to "req-1",
                "Wow-Request-Id" to "req-2",
            ),
            pathCase("matrix param ;x=1", ";x=1", listing = true),
            pathCase("encoded semicolon %3b", "/a%3bx=1"),
            pathCase("encoded slash %2f", "/a%2fb"),
            pathCase("encoded backslash %5c", "/a%5cb"),
            pathCase("dot segment %2e%2e", "/%2e%2e/secret"),
            pathCase("single dot segment %2e", "/%2e/secret"),
            pathCase("control char %00", "/a%00b"),
        )
    }
}
