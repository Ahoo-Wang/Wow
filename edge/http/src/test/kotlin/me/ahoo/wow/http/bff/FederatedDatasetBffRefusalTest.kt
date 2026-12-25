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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.internal.withRefusingPort
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.databind.JsonNode
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The dataset directory when upstreams refuse the caller (#9800), and when none lists and none refuses (#10374). */
class FederatedDatasetBffRefusalTest {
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
    private fun listed(
        vararg routes: RouterFunction<ServerResponse>,
        extra: Map<String, URI> = emptyMap(),
        ifNoneMatch: String? = null,
        timeout: Duration = 2.seconds,
    ): Triple<Int, HttpHeaders, JsonNode> {
        val servers = routes.map { InternalServer(it) }
        try {
            val upstreams = servers.withIndex().associate { (i, server) ->
                "u$i" to URI.create("http://${server.address}")
            } + extra
            // Short, so an upstream that is not reached fails within the test client's wait.
            val options = FederatedDatasetBffOptions(upstreams, timeout = timeout, connectTimeout = 1.seconds)
            val result = WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(options)).build()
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
            body.propertyNames().assert().containsExactly("datasets")
            body["datasets"][0]["name"].stringValue().assert().isEqualTo("shop.orders")
        }
        // And a failure beside them: named alone, for a refusal is not said to be missing (#10374).
        listed(directory(200, datasets = "[$entry]"), directory(401), directory(500)).let { (status, _, body) ->
            status.assert().isEqualTo(200)
            body["missing"].toList().map { it.stringValue() }.assert().containsExactly("u2")
        }
    }

    @Test
    fun `a directory that no upstream listed and none refused should be 503, never an empty 200 (#10374)`() {
        val slow = coRouter {
            GET("/wow/dataset") {
                delay(5.seconds)
                ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValueAndAwait("""{"datasets":[]}""")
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
        // The proxy answers a timeout 504; the listing, which several may fail in several ways, is 503 for it as well.
        assertUnavailable("a timeout", listed(slow, timeout = 200.milliseconds))
        withRefusingPort { port ->
            assertUnavailable("unreachable", listed(extra = mapOf("lost" to URI.create("http://127.0.0.1:$port"))))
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
        answered(fetcherFailing(401, 503), 2).assert().isEqualTo(401)
        answered(fetcherFailing(503), 1).assert().isEqualTo(503)
        // Whatever the failure is, the upstream's own status is not the answer.
        answered(fetcherFailing(504, 502), 2).assert().isEqualTo(503)
        // The problem the client read is answered, its code and detail kept.
        val upstreams = mapOf("u0" to URI.create("http://127.0.0.1:1"))
        val refused = WebTestClient.bindToRouterFunction(
            federatedDatasetBffRoutes(FederatedDatasetBffOptions(upstreams), fetcherFailing(401)),
        ).build().get().uri("/wow/dataset").exchange().expectBody(String::class.java).returnResult().responseBody
        WowJson.mapper.readTree(refused.orEmpty()).let {
            it["code"].stringValue().assert().isEqualTo("up.401")
            it["detail"].stringValue().assert().contains("Refused.")
        }
        // And the challenges the client read with it, every line (#10061).
        val lines = listOf("Bearer realm=\"wow\"", "Basic realm=\"wow\"")
        val challenging = DatasetDirectoryFetcher { _, _, _, _ ->
            throw WowProblemException(
                "up.401", 401, RetryAdvice.NONE, null, "Refused.", null, null, emptyList(),
                relayed = true,
                challenges = lines,
            )
        }
        WebTestClient.bindToRouterFunction(
            federatedDatasetBffRoutes(FederatedDatasetBffOptions(upstreams), challenging),
        ).build().get().uri("/wow/dataset").exchange()
            .expectStatus().isUnauthorized
            .expectHeader().values(HttpHeaders.WWW_AUTHENTICATE) { it.assert().isEqualTo(lines) }
    }

    /** An upstream's directory answer of [status], with [contentType], [body] and [headers] as given. */
    private fun answer(
        status: Int,
        contentType: MediaType,
        body: String,
        headers: Map<String, List<String>> = emptyMap(),
    ) = coRouter {
        GET("/wow/dataset") {
            ServerResponse.status(status).contentType(contentType)
                .headers { target -> headers.forEach { (name, values) -> target.addAll(name, values) } }
                .bodyValueAndAwait(body)
        }
    }

    @Test
    fun `a refusal relays only a problem object and every challenge, and a redirect or a lost upstream is no listing (#9800)`() {
        val problem = MediaType.APPLICATION_PROBLEM_JSON
        // An empty, non-JSON, or unparseable problem body: the BFF's own problem (#11117).
        listOf("", "no", "[1]", """{"status":401,"code":"up.401","extra":1e2147483648}""").forEach { body ->
            listed(answer(401, problem, body)).let { (status, _, answered) ->
                status.assert().describedAs(body).isEqualTo(401)
                answered["code"].stringValue().assert().describedAs(body).isEqualTo(FrameworkCodes.AUTH_UNAUTHENTICATED)
            }
        }
        // Every challenge line of the upstream's.
        val lines = listOf("Bearer realm=\"wow\"", "Basic realm=\"wow\"")
        val challenges = mapOf(HttpHeaders.WWW_AUTHENTICATE to lines)
        listed(answer(401, problem, """{"status":401,"code":"up.401"}""", challenges)).let { (_, headers, _) ->
            headers[HttpHeaders.WWW_AUTHENTICATE].assert().isEqualTo(lines)
        }
        // A 403's problem, relayed.
        listed(directory(403), directory(401)).let { (status, _, body) ->
            status.assert().isEqualTo(403)
            body["code"].stringValue().assert().isEqualTo("up.403")
        }
        // A sign-in front's redirect is no directory: degraded, so the refusal stands.
        val redirect = mapOf(HttpHeaders.LOCATION to listOf("/login"))
        listed(answer(302, MediaType.TEXT_HTML, "", redirect), directory(401)).let { (status, _, body) ->
            status.assert().isEqualTo(401)
            body["code"].stringValue().assert().isEqualTo("up.401")
        }
        // An upstream that cannot be reached says nothing of the caller either.
        withRefusingPort { port ->
            listed(directory(401), extra = mapOf("lost" to URI.create("http://127.0.0.1:$port"))).first.assert()
                .isEqualTo(401)
        }
        // A client that cached the empty directory is answered the refusal, not 304.
        val emptyTag = listed(directory(200)).second.eTag
        emptyTag.assert().isNotNull()
        listed(directory(401), ifNoneMatch = emptyTag).first.assert().isEqualTo(401)
    }
}
