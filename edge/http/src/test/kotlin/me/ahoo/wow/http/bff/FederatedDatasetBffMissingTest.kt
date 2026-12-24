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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.internal.withRefusingPort
import me.ahoo.wow.http.query.PeerDatasetListing
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import tools.jackson.databind.JsonNode
import java.net.URI
import kotlin.time.Duration.Companion.seconds

/**
 * The dataset directory when upstreams fail beside one that lists (#10374): the answer names them. When none lists, see
 * [FederatedDatasetBffRefusalTest].
 */
class FederatedDatasetBffMissingTest {
    /** A dataset `shop.<dataset>` as an upstream lists it. */
    private fun entry(dataset: String) =
        """{"name":"shop.$dataset","context":"shop","dataset":"$dataset","path":"/wow/dataset/shop/$dataset/query"}"""

    private fun listing(vararg entries: String) = """{"datasets":[${entries.joinToString()}]}"""

    /** [use] of upstreams on one server, each by its name in [bodies], whose directory answers 200 with that body. */
    private fun answering(bodies: Map<String, String>, use: (Map<String, URI>) -> Unit) {
        val routes = coRouter {
            GET("/{upstream}/wow/dataset") { request ->
                val body = bodies.getValue(request.pathVariable("upstream"))
                val answer = ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                if (body.isEmpty()) answer.buildAndAwait() else answer.bodyValueAndAwait(body)
            }
        }
        InternalServer(routes).use { server ->
            use(bodies.mapValues { (name, _) -> URI.create("http://${server.address}/$name") })
        }
    }

    private fun optionsOf(upstreams: Map<String, URI>) =
        FederatedDatasetBffOptions(upstreams, timeout = 2.seconds, connectTimeout = 1.seconds)

    /** What the BFF over [upstreams] answers its directory, a 200. */
    private fun listed(upstreams: Map<String, URI>, ifNoneMatch: String? = null): EntityExchangeResult<ByteArray> =
        WebTestClient.bindToRouterFunction(federatedDatasetBffRoutes(optionsOf(upstreams))).build()
            .get().uri("/wow/dataset")
            .headers { headers -> ifNoneMatch?.let { headers.set(HttpHeaders.IF_NONE_MATCH, it) } }
            .exchange()
            .expectStatus().isOk
            .expectBody().returnResult()

    private val EntityExchangeResult<ByteArray>.json: JsonNode get() = WowJson.mapper.readTree(responseBody!!)
    private val EntityExchangeResult<ByteArray>.missing: List<String>?
        get() = json["missing"]?.toList()?.map { it.asString() }
    private val EntityExchangeResult<ByteArray>.paths: List<String>
        get() = json["datasets"].toList().map { it["path"].asString() }

    @Test
    fun `an incomplete listing should name each upstream that failed, without an ETag and never as a 304`() {
        val bodies = mapOf("ordering" to listing(entry("orders")), "catalog" to listing(entry("orders"), entry("gmv")))
        answering(bodies) { live ->
            withRefusingPort { deadPort ->
                val dead = URI.create("http://127.0.0.1:$deadPort")
                val whole = listed(live)
                whole.missing.assert().isNull()
                val wholeTag = checkNotNull(whole.responseHeaders.eTag)

                val upstreams = mapOf("down" to dead) + live
                val incomplete = listed(upstreams)
                incomplete.missing.assert().containsExactly("down")
                incomplete.json["datasets"].assert().isEqualTo(whole.json["datasets"])
                incomplete.responseHeaders.eTag.assert().isNull()
                incomplete.responseHeaders.cacheControl.assert().isEqualTo("private, no-cache")
                // The tag of the same datasets listed whole, the digest of this very body, and any tag.
                listOf(wholeTag, PeerDatasetListing.etagOf(incomplete.responseBody!!), "*").forEach { tag ->
                    listed(upstreams, ifNoneMatch = tag).json.assert().describedAs(tag).isEqualTo(incomplete.json)
                }

                // The upstream listed first is down: another's dataset stands under its name, and the answer says so.
                val replaced = listed(live + ("ordering" to dead))
                replaced.paths.first().assert().isEqualTo("/api/datasets/catalog/wow/dataset/shop/orders/query")
                replaced.missing.assert().containsExactly("ordering")
            }
        }
    }

    @Test
    fun `a 200 without a listing, or with an entry that cannot be read, should count as failed`() {
        val unreadable = mapOf(
            "empty" to "",
            "text" to "not JSON",
            "array" to "[]",
            "other" to """{"other":1}""",
            "object" to """{"datasets":{}}""",
            "entry" to listing(entry("x"), "\"not-an-object\""),
            "name" to listing(entry("x"), """{"context":"shop","dataset":"y","path":"/p"}"""),
            "context" to listing(entry("x"), """{"name":"shop.y","dataset":"y","path":"/p"}"""),
            "dataset" to listing(entry("x"), """{"name":"shop.y","context":"shop","path":"/p"}"""),
            "path" to listing(entry("x"), """{"name":"shop.y","context":"shop","dataset":"y"}"""),
        )
        answering(unreadable + ("ok" to listing(entry("ok")))) { upstreams ->
            val listed = listed(upstreams)
            listed.missing.assert().containsExactlyElementsOf(unreadable.keys)
            // An upstream with one entry that cannot be read lists none.
            listed.paths.assert().containsExactly("/api/datasets/ok/wow/dataset/shop/ok/query")
        }
    }

    @Test
    fun `a WowClient should read the names the BFF writes`() =
        answering(mapOf("ordering" to listing(entry("orders")), "catalog" to "")) { upstreams ->
            InternalServer(federatedDatasetBffRoutes(optionsOf(upstreams))).use { bff ->
                val endpoints = EndpointResolver.of(mapOf("bff" to URI.create("http://${bff.address}")))
                WowClient.user(UserCredential.NONE, endpoints).use { client ->
                    val listed = runBlocking { client.datasetsOf("bff", Caller.ANONYMOUS).list() }
                    listed.datasets.map { it.name }.assert().containsExactly("shop.orders")
                    listed.missing.assert().containsExactly("catalog")
                }
            }
        }

    @Test
    fun `an upstream whose listing carries missing should count as failed, never as whole`() {
        val whole = mapOf(
            "emptyMissing" to """{"datasets":[${entry("a")}],"missing":[]}""",
            "nullMissing" to """{"datasets":[${entry("b")}],"missing":null}""",
        )
        answering(whole) { upstreams ->
            val ok = listed(upstreams)
            ok.missing.assert().isNull()
            ok.responseHeaders.eTag.assert().isNotNull()
            ok.paths.assert().containsExactly(
                "/api/datasets/emptyMissing/wow/dataset/shop/a/query",
                "/api/datasets/nullMissing/wow/dataset/shop/b/query",
            )
        }

        val bad = mapOf(
            "partial" to """{"datasets":[${entry("partial")}],"missing":["catalog"]}""",
            "malformedMissing" to """{"datasets":[${entry("bad")}],"missing":"catalog"}""",
        )
        answering(bad + ("live" to listing(entry("live")))) { upstreams ->
            val incomplete = listed(upstreams)
            incomplete.missing.assert().containsExactly("partial", "malformedMissing")
            incomplete.paths.assert().containsExactly("/api/datasets/live/wow/dataset/shop/live/query")
            incomplete.responseHeaders.eTag.assert().isNull()
            listed(upstreams, ifNoneMatch = "*").json.assert().isEqualTo(incomplete.json)
        }

        // Two BFFs in a row over one live and one dead upstream (#10616): the outer names the inner, never lists whole.
        answering(mapOf("ordering" to listing(entry("orders")), "direct" to listing(entry("direct")))) { services ->
            withRefusingPort { deadPort ->
                val innerUpstreams = mapOf(
                    "ordering" to services.getValue("ordering"),
                    "catalog" to URI.create("http://127.0.0.1:$deadPort"),
                )
                InternalServer(federatedDatasetBffRoutes(optionsOf(innerUpstreams))).use { inner ->
                    val innerUri = URI.create("http://${inner.address}")
                    val outer = listed(mapOf("inner" to innerUri, "direct" to services.getValue("direct")))
                    outer.missing.assert().containsExactly("inner")
                    outer.paths.assert().containsExactly("/api/datasets/direct/wow/dataset/shop/direct/query")
                    outer.responseHeaders.eTag.assert().isNull()

                    // When the incomplete inner BFF is the sole upstream, the outer answers 503.
                    WebTestClient.bindToRouterFunction(
                        federatedDatasetBffRoutes(optionsOf(mapOf("inner" to innerUri))),
                    ).build()
                        .get().uri("/wow/dataset")
                        .exchange()
                        .expectStatus().isEqualTo(503)
                }
            }
        }
    }
}
