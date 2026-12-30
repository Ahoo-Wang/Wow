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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import java.net.URI
import java.time.Duration

/** The dataset directory when upstreams refuse the caller (#9800), and when none lists and none refuses (#10374). */
class DatasetBffRefusalTest {
    private fun directory(
        status: Int,
        problem: Boolean = true,
        authenticate: String? = null,
        datasets: String = "[]",
    ) = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
        if (status == 200) {
            ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"datasets":$datasets}""")
        } else {
            val body = if (problem) """{"status":$status,"title":"Refused","code":"up.$status"}""" else "no"
            ServerResponse.status(status)
                .contentType(if (problem) MediaType.APPLICATION_PROBLEM_JSON else MediaType.TEXT_PLAIN)
                .headers { headers -> authenticate?.let { headers.set(HttpHeaders.WWW_AUTHENTICATE, it) } }
                .bodyValue(body)
        }
    }

    private fun answer(
        status: Int,
        contentType: MediaType,
        body: String,
        headers: Map<String, List<String>> = emptyMap(),
    ) = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
        ServerResponse.status(status).contentType(contentType)
            .headers { target -> headers.forEach { (name, values) -> target.addAll(name, values) } }
            .bodyValue(body)
    }

    private fun listed(
        vararg routes: RouterFunction<ServerResponse>,
        extra: Map<String, URI> = emptyMap(),
        ifNoneMatch: String? = null,
        timeout: Duration = Duration.ofSeconds(2),
    ): Triple<Int, HttpHeaders, JsonNode> {
        val servers = routes.map { TestUpstreamServer(it) }
        try {
            val upstreams = servers.withIndex().associate { (i, server) -> "u$i" to server.baseUri } + extra
            val options = DatasetBffOptions(upstreams, timeout = timeout, connectTimeout = Duration.ofSeconds(1))
            val result = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()
                .get().uri("/wow/dataset").header("Authorization", "Bearer expired")
                .headers { headers -> ifNoneMatch?.let { headers.setIfNoneMatch(it) } }
                .exchange()
                .expectBody(String::class.java).returnResult()
            val body = WowJson.mapper.readTree(result.responseBody.orEmpty())
            return Triple(result.status.value(), result.responseHeaders, body)
        } finally {
            servers.forEach { it.close() }
        }
    }

    @Test
    fun `a directory every upstream refused answers the refusal, never an empty 200 (#9800)`() {
        listed(directory(401, authenticate = "Bearer realm=\"wow\""), directory(401, problem = false))
            .let { (status, headers, body) ->
                status.assert().isEqualTo(401)
                headers.contentType.toString().assert().startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                headers.getFirst(HttpHeaders.WWW_AUTHENTICATE).assert().isEqualTo("Bearer realm=\"wow\"")
                headers.eTag.assert().isNull()
                body["code"].stringValue().assert().isEqualTo("up.401")
            }

        listed(directory(401, problem = false)).let { (status, _, body) ->
            status.assert().isEqualTo(401)
            body["code"].stringValue().assert().isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
        }

        listed(directory(401, authenticate = "Bearer"), directory(403, problem = false))
            .let { (status, headers, body) ->
                status.assert().isEqualTo(403)
                headers.getFirst(HttpHeaders.WWW_AUTHENTICATE).assert().isNull()
                headers.eTag.assert().isNull()
                body["code"].stringValue().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }

        listed(directory(500), directory(401)).let { (status, _, body) ->
            status.assert().isEqualTo(401)
            body["code"].stringValue().assert().isEqualTo("up.401")
        }

        val entry = """{"name":"shop.orders","context":"shop","dataset":"orders","path":"/wow/dataset/shop/orders"}"""
        listed(directory(401), directory(200, datasets = "[$entry]"), directory(403)).let { (status, headers, body) ->
            status.assert().isEqualTo(200)
            headers.eTag.assert().isNotNull()
            body.propertyNames().assert().containsExactly("datasets")
            body["datasets"][0]["name"].stringValue().assert().isEqualTo("shop.orders")
        }

        listed(directory(200, datasets = "[$entry]"), directory(401), directory(500)).let { (status, _, body) ->
            status.assert().isEqualTo(200)
            body["missing"].toList().map { it.stringValue() }.assert().containsExactly("u2")
        }
    }

    @Test
    fun `a directory that no upstream listed and none refused answers 503 with Retry-After (#10374)`() {
        val slow = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
            Mono.delay(Duration.ofSeconds(5)).flatMap {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue("""{"datasets":[]}""")
            }
        }
        fun assertUnavailable(case: String, answer: Triple<Int, HttpHeaders, JsonNode>) {
            val (status, headers, body) = answer
            status.assert().describedAs(case).isEqualTo(503)
            headers.contentType.toString().assert().startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            headers.eTag.assert().describedAs(case).isNull()
            headers.getFirst(HttpHeaders.RETRY_AFTER).assert().describedAs(case).isNotNull()
            body["code"].stringValue().assert().describedAs(case).isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }
        assertUnavailable("the only one", listed(directory(500), ifNoneMatch = "*"))
        assertUnavailable("all of several", listed(directory(500), directory(503), directory(404, problem = false)))
        assertUnavailable("a timeout", listed(slow, timeout = Duration.ofMillis(200)))
        withRefusingPort { port ->
            assertUnavailable("unreachable", listed(extra = mapOf("lost" to URI.create("http://127.0.0.1:$port"))))
        }
    }

    @Test
    fun `refusal relays only a valid problem object and every challenge line, and redirects count as degraded (#9800)`() {
        val problem = MediaType.APPLICATION_PROBLEM_JSON
        listOf("", "no", "[1]", """{"status":401,"code":"up.401","extra":1e2147483648}""").forEach { body ->
            listed(answer(401, problem, body)).let { (status, _, answered) ->
                status.assert().describedAs(body).isEqualTo(401)
                answered["code"].stringValue().assert().describedAs(body)
                    .isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
            }
        }

        val lines = listOf("Bearer realm=\"wow\"", "Basic realm=\"wow\"")
        val challenges = mapOf(HttpHeaders.WWW_AUTHENTICATE to lines)
        listed(answer(401, problem, """{"status":401,"code":"up.401"}""", challenges)).let { (_, headers, _) ->
            headers[HttpHeaders.WWW_AUTHENTICATE].assert().isEqualTo(lines)
        }

        listed(directory(403), directory(401)).let { (status, _, body) ->
            status.assert().isEqualTo(403)
            body["code"].stringValue().assert().isEqualTo("up.403")
        }

        val redirect = mapOf(HttpHeaders.LOCATION to listOf("/login"))
        listed(answer(302, MediaType.TEXT_HTML, "", redirect), directory(401)).let { (status, _, body) ->
            status.assert().isEqualTo(401)
            body["code"].stringValue().assert().isEqualTo("up.401")
        }

        withRefusingPort { port ->
            listed(directory(401), extra = mapOf("lost" to URI.create("http://127.0.0.1:$port"))).first.assert()
                .isEqualTo(401)
        }

        val emptyTag = listed(directory(200)).second.eTag
        emptyTag.assert().isNotNull()
        listed(directory(401), ifNoneMatch = emptyTag).first.assert().isEqualTo(401)
    }

    @Test
    fun `degraded plus 403 answers 503 unavailable while degraded plus 401 plus 403 preserves 401`() {
        val slow = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
            Mono.delay(Duration.ofSeconds(5)).flatMap {
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue("""{"datasets":[]}""")
            }
        }
        val redirect = mapOf(HttpHeaders.LOCATION to listOf("/login"))

        fun assertDegradedUnavailable(case: String, answer: Triple<Int, HttpHeaders, JsonNode>) {
            val (status, headers, body) = answer
            status.assert().describedAs(case).isEqualTo(503)
            headers.contentType.toString().assert()
                .describedAs(case)
                .startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE)
            headers.getFirst(HttpHeaders.RETRY_AFTER).assert().describedAs(case).isNotNull()
            headers.getFirst(HttpHeaders.WWW_AUTHENTICATE).assert().describedAs(case).isNull()
            headers.eTag.assert().describedAs(case).isNull()
            body["code"].stringValue().assert().describedAs(case).isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        }

        assertDegradedUnavailable("403 + 500", listed(directory(403), directory(500)))
        assertDegradedUnavailable("500 + 403 (no problem)", listed(directory(500), directory(403, problem = false)))
        assertDegradedUnavailable("403 + 302", listed(directory(403), answer(302, MediaType.TEXT_HTML, "", redirect)))
        assertDegradedUnavailable("403 + timeout", listed(directory(403), slow, timeout = Duration.ofMillis(200)))
        withRefusingPort { port ->
            assertDegradedUnavailable(
                "403 + unreachable",
                listed(directory(403), extra = mapOf("lost" to URI.create("http://127.0.0.1:$port"))),
            )
        }

        // 401 + 403 + Degraded preserves 401 with WWW-Authenticate in either refusal order.
        listOf(
            "401 + 403 + 500" to listed(
                directory(401, authenticate = "Bearer realm=\"wow\""),
                directory(403),
                directory(500),
            ),
            "403 + 401 + 500" to listed(
                directory(403),
                directory(401, authenticate = "Bearer realm=\"wow\""),
                directory(500),
            ),
        ).forEach { (case, result) ->
            val (status, headers, body) = result
            status.assert().describedAs(case).isEqualTo(401)
            headers.getFirst(HttpHeaders.WWW_AUTHENTICATE).assert().describedAs(case).isEqualTo("Bearer realm=\"wow\"")
            body["code"].stringValue().assert().describedAs(case).isEqualTo("up.401")
        }

        // Green controls: 403 + 403 stays 403 (no degraded upstream).
        listed(directory(403), directory(403)).let { (status, _, body) ->
            status.assert().isEqualTo(403)
            body["code"].stringValue().assert().isEqualTo("up.403")
        }
    }
}
