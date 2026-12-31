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
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RequestPredicates
import org.springframework.web.reactive.function.server.RouterFunctions
import org.springframework.web.reactive.function.server.ServerResponse
import reactor.core.publisher.Mono
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests `GET /wow/dataset` in [datasetBffRoutes]: concurrent multi-upstream aggregation, first-win deduplication,
 * path prefix rewriting, digest `ETag` and `304` (including `If-None-Match: *` with `Cache-Control`), `?tag=`
 * validation, `Accept` 406 negotiation, >256 KB large directories (16 MiB bound), no automatic retries, and options
 * validation.
 */
class DatasetBffListingTest {
    private fun directoryRoutes(
        name: String,
        seenHeaders: CopyOnWriteArrayList<String>,
        entries: List<Map<String, Any>>,
    ) = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) { request ->
        val auth = request.headers().firstHeader(HttpHeaders.AUTHORIZATION)
        val tagParam = request.queryParam("tag").orElse("")
        val enc = request.headers().firstHeader(HttpHeaders.ACCEPT_ENCODING).orEmpty()
        val exp = request.headers().firstHeader(HttpHeaders.EXPECT).orEmpty()
        seenHeaders += "$name:$auth:$tagParam:$enc:$exp"
        val tag = request.queryParam("tag").orElse(null)
        val filtered = entries.filter { tag == null || (it["tags"] as List<*>).contains(tag) }
        ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(WowJson.mapper.writeValueAsBytes(mapOf("datasets" to filtered)))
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
    fun `BFF aggregates upstreams concurrently, deduplicates first-win, rewrites paths, and supports ETag and wildcard 304`() {
        val seenHeaders = CopyOnWriteArrayList<String>()
        TestUpstreamServer(directoryRoutes("ordering", seenHeaders, orderingEntries())).use { ordering ->
            TestUpstreamServer(directoryRoutes("catalog", seenHeaders, catalogEntries())).use { catalog ->
                val options = DatasetBffOptions(
                    upstreams = linkedMapOf("ordering" to ordering.baseUri, "catalog" to catalog.baseUri),
                    timeout = Duration.ofSeconds(2),
                    connectTimeout = Duration.ofSeconds(1),
                )
                val bff = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()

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
                datasets[0]["path"].asString().assert()
                    .isEqualTo("/api/datasets/ordering/wow/dataset/shop/orders/query")
                datasets[0]["version"].asString().assert().isEqualTo("ord-v1")
                datasets[1]["path"].asString().assert()
                    .isEqualTo("/api/datasets/catalog/wow/dataset/analytics/gmv/query")
                seenHeaders.assert().contains("ordering:Bearer user-jwt:::", "catalog:Bearer user-jwt:::")

                // Exact ETag, weak ETag, and wildcard `*` all return 304 with ETag and Cache-Control.
                verifyConditionalAndTagChecks(bff, etag)
            }
        }
    }

    private fun verifyConditionalAndTagChecks(bff: WebTestClient, etag: String) {
        listOf(etag, "W/$etag", "*").forEach { condition ->
            bff.get().uri("/wow/dataset")
                .header(HttpHeaders.AUTHORIZATION, "Bearer user-jwt")
                .header(HttpHeaders.IF_NONE_MATCH, condition)
                .accept(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isNotModified
                .expectHeader().valueEquals(HttpHeaders.ETAG, etag)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
        }

        val tagged = bff.get().uri("/wow/dataset?tag=finance")
            .header(HttpHeaders.AUTHORIZATION, "Bearer user-jwt")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(tagged.responseBody!!)["datasets"].toList()
            .map { it["name"].asString() }.assert().containsExactly("analytics.gmv")

        listOf("/wow/dataset?bogus=1", "/wow/dataset?tag=%20", "/wow/dataset?tag=", "/wow/dataset?tag=a&tag=b")
            .forEach { bad ->
                val rejected = bff.get().uri(URI.create(bad))
                    .exchange()
                    .expectStatus().isBadRequest
                    .expectBody()
                    .returnResult()
                WowJson.mapper.readTree(rejected.responseBody!!)["code"].asString()
                    .assert().describedAs(bad).isEqualTo(FrameworkCodes.QUERY_INVALID)
            }

        bff.get().uri("/wow/dataset")
            .accept(MediaType.TEXT_EVENT_STREAM)
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.NOT_ACCEPTABLE)

        bff.get().uri("/wow/dataset")
            .header(HttpHeaders.ACCEPT, "not/a/type")
            .exchange()
            .expectStatus().isBadRequest

        bff.get().uri("/wow/dataset")
            .header(HttpHeaders.ACCEPT, "application/*;q=0.5, */*;q=0.1, application/json;charset=utf-8;q=0.8")
            .exchange()
            .expectStatus().isOk

        // Malformed and multi-tag If-None-Match headers.
        listOf("\"unclosed", "not-quoted", "\"a\" \"b\"", "W/\"other\", \"also-other\"").forEach { bad ->
            bff.get().uri("/wow/dataset")
                .header(HttpHeaders.IF_NONE_MATCH, bad)
                .exchange()
                .expectStatus().isOk
        }
        bff.get().uri("/wow/dataset")
            .header(HttpHeaders.IF_NONE_MATCH, "W/\"other\", \t $etag")
            .exchange()
            .expectStatus().isNotModified
    }

    @Test
    fun `directory listing handles payloads larger than WebFlux 256 KB default up to 16 MiB and performs no retries`() {
        val padding = "x".repeat(400)
        val largeEntries = (1..900).map { i ->
            mapOf(
                "name" to "shop.ds_$i",
                "context" to "shop",
                "dataset" to "ds_$i",
                "title" to "Dataset $i",
                "description" to padding,
                "path" to "/wow/dataset/shop/ds_$i/query",
            )
        }
        val payload = WowJson.mapper.writeValueAsBytes(mapOf("datasets" to largeEntries))
        (payload.size > 300_000).assert().isTrue()

        val failingCalls = AtomicInteger(0)
        val largeRoutes = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
            ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(payload)
        }
        val failingRoutes = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
            failingCalls.incrementAndGet()
            ServerResponse.status(HttpStatus.SERVICE_UNAVAILABLE).build()
        }
        TestUpstreamServer(largeRoutes).use { large ->
            TestUpstreamServer(failingRoutes).use { failing ->
                val options = DatasetBffOptions(
                    upstreams = linkedMapOf("large" to large.baseUri, "failing" to failing.baseUri),
                    timeout = Duration.ofSeconds(5),
                )
                val bff = WebTestClient.bindToRouterFunction(datasetBffRoutes(options))
                    .configureClient()
                    .codecs { it.defaultCodecs().maxInMemorySize(WebClientDatasetDirectoryFetcher.MAX_DIRECTORY_BYTES) }
                    .build()

                val res = bff.get().uri("/wow/dataset")
                    .exchange()
                    .expectStatus().isOk
                    .expectBody()
                    .returnResult()
                val json = WowJson.mapper.readTree(res.responseBody!!)
                json["datasets"].size().assert().isEqualTo(900)
                json["missing"].toList().map { it.asString() }.assert().containsExactly("failing")
                // No automatic retries on directory fetch.
                failingCalls.get().assert().isEqualTo(1)
            }
        }
    }

    @Test
    fun `BFF tolerates optional unreadable members, stale ETag, and empty upstreams`() {
        val mixedPayload = WowJson.mapper.writeValueAsBytes(
            mapOf(
                "datasets" to listOf(
                    mapOf(
                        "name" to "shop.ok",
                        "context" to "shop",
                        "dataset" to "ok",
                        "title" to 123,
                        "description" to 456,
                        "version" to 789,
                        "tags" to listOf("good", 99),
                        "path" to "/wow/dataset/shop/ok/query",
                    ),
                ),
            ),
        )
        val mixedRoutes = RouterFunctions.route(RequestPredicates.GET("/wow/dataset")) {
            ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(mixedPayload)
        }
        TestUpstreamServer(mixedRoutes).use { mixed ->
            val options = DatasetBffOptions(upstreams = mapOf("mixed" to mixed.baseUri))
            val bff = WebTestClient.bindToRouterFunction(datasetBffRoutes(options)).build()
            val res = bff.get().uri("/wow/dataset")
                .header(HttpHeaders.IF_NONE_MATCH, "\"stale\"")
                .accept(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isOk
                .expectHeader().exists(HttpHeaders.ETAG)
                .expectBody()
                .returnResult()
            val list = WowJson.mapper.readTree(res.responseBody!!)["datasets"].toList()
            list.map { it["name"].asString() }.assert().containsExactly("shop.ok")
            list[0]["path"].asString().assert().isEqualTo("/api/datasets/mixed/wow/dataset/shop/ok/query")
            list[0]["tags"].toList().map { it.asString() }.assert().containsExactly("good")
        }

        // Empty upstreams serves empty list with digest ETag and 304 support.
        val emptyBff = WebTestClient.bindToRouterFunction(datasetBffRoutes(DatasetBffOptions())).build()
        val emptyRes = emptyBff.get().uri("/wow/dataset")
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
            .expectBody()
            .returnResult()
        val emptyEtag = emptyRes.responseHeaders.eTag!!
        emptyEtag.assert().isEqualTo(etagOf("""{"datasets":[]}""".toByteArray()))
        emptyBff.get().uri("/wow/dataset")
            .header(HttpHeaders.IF_NONE_MATCH, "*")
            .exchange()
            .expectStatus().isNotModified
            .expectHeader().valueEquals(HttpHeaders.ETAG, emptyEtag)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
    }

    @Test
    fun `DatasetBffOptions validates upstreams, prefix, timeouts, and equality`() {
        val uri = URI.create("http://127.0.0.1:8080")
        val a = DatasetBffOptions(mapOf("svc" to URI.create("http://127.0.0.1:8080/")))
        val b = DatasetBffOptions(mapOf("svc" to uri))
        a.assert().isEqualTo(b)
        a.hashCode().assert().isEqualTo(b.hashCode())
        a.toString().assert().contains("svc").contains("/api/datasets")
        (a == DatasetBffOptions(mapOf("svc" to uri), prefix = "/other")).assert().isFalse()
        a.equals("other").assert().isFalse()

        listOf("", " ", "a b", ".", "..", "bad/name").forEach { badName ->
            assertThrows<IllegalArgumentException> { DatasetBffOptions(mapOf(badName to uri)) }
        }
        assertThrows<IllegalArgumentException> {
            DatasetBffOptions(mapOf("svc" to URI.create("ftp://127.0.0.1:8080")))
        }
        assertThrows<IllegalArgumentException> {
            DatasetBffOptions(mapOf("svc" to URI.create("http:///no-host")))
        }
        val secret = "s3cret-bff-pw"
        listOf(
            "http://admin:$secret@127.0.0.1:8080",
            "http://@127.0.0.1:8080",
            "http://127.0.0.1:8080?token=$secret",
            "http://127.0.0.1:8080#$secret",
        ).forEach { badUri ->
            val ex = assertThrows<IllegalArgumentException> {
                DatasetBffOptions(mapOf("svc" to URI.create(badUri)))
            }
            ex.message.orEmpty().assert().describedAs(badUri).doesNotContain(secret)
        }
        listOf(
            "/",
            "api/datasets",
            "/api/",
            "/api/../datasets",
            "/api/./x",
            "/api//datasets",
            "/api;x=1/datasets",
            "/api/%2f/datasets",
            "/api/*/datasets",
            "/api/{up}/datasets",
            "/api/a}b",
            "/api/data?sets",
            "/api/data#x",
            "/api/da ta",
        ).forEach { badPrefix ->
            assertThrows<IllegalArgumentException> { DatasetBffOptions(mapOf("svc" to uri), prefix = badPrefix) }
        }
        listOf(Duration.ZERO, Duration.ofSeconds(-1)).forEach { bad ->
            assertThrows<IllegalArgumentException> { DatasetBffOptions(mapOf("svc" to uri), timeout = bad) }
            assertThrows<IllegalArgumentException> { DatasetBffOptions(mapOf("svc" to uri), connectTimeout = bad) }
        }
    }

    /** A BFF whose upstreams, in this order, list one entry `shop.<upstream><index>` for each of their paths. */
    private fun bffListing(vararg pathsByUpstream: Pair<String, List<String>>): WebTestClient {
        val paths = pathsByUpstream.toMap()
        val options = DatasetBffOptions(paths.mapValues { URI.create("http://127.0.0.1:8081") })
        val fetcher = DatasetDirectoryFetcher { upstream, _, _, _ ->
            val entries = paths.getValue(upstream).mapIndexed { index, path ->
                val dataset = "$upstream$index"
                DatasetEntry(name = "shop.$dataset", context = "shop", dataset = dataset, title = null, path = path)
            }
            Mono.just(UpstreamListing.Listed(entries))
        }
        return WebTestClient.bindToRouterFunction(datasetBffRoutes(options, fetcher)).build()
    }

    @Test
    fun `a sole upstream listing an unsafe entry path answers 503 peer unavailable`() {
        val answer = bffListing("sole" to listOf("/wow/dataset/shop/ok/query", "//elsewhere.example/q"))
            .get().uri("/wow/dataset")
            .exchange()
            .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            .expectHeader().doesNotExist(HttpHeaders.ETAG)
            .expectBody()
            .returnResult()
        val body = String(answer.responseBody!!)
        WowJson.mapper.readTree(body)["code"].asString().assert().isEqualTo(FrameworkCodes.PEER_UNAVAILABLE)
        body.assert().doesNotContain("elsewhere.example")
    }

    @Test
    fun `one unsafe entry path degrades its whole upstream beside one that lists`() {
        val answer = bffListing(
            "mixed" to listOf("/wow/dataset/shop/ok/query", "/api/../admin"),
            "healthy" to listOf("/wow/dataset/shop/healthy/query"),
        )
            .get().uri("/wow/dataset")
            .exchange()
            .expectStatus().isOk
            .expectHeader().doesNotExist(HttpHeaders.ETAG)
            .expectBody()
            .returnResult()
        val json = WowJson.mapper.readTree(answer.responseBody!!)
        json["datasets"].toList().map { it["path"].asString() }.assert()
            .containsExactly("/api/datasets/healthy/wow/dataset/shop/healthy/query")
        json["missing"].toList().map { it.asString() }.assert().containsExactly("mixed")
    }

    @Test
    fun `BFF dataset entry path acceptance should match the shared same-origin paths fixture`() {
        val fixture = Path.of("..", "..", "..", "..", "edge", "client", "src", "test", "resources", "same-origin-paths.json")
        val cases = WowJson.mapper.readTree(Files.readString(fixture))["cases"].values()
        cases.assert().isNotEmpty()
        val options = DatasetBffOptions(
            upstreams = linkedMapOf(
                "candidate" to URI.create("http://127.0.0.1:8081"),
                "healthy" to URI.create("http://127.0.0.1:8082"),
            ),
        )
        val healthyEntry = DatasetEntry("shop.healthy", "shop", "healthy", "Healthy", "/wow/dataset/shop/healthy/query")
        cases.forEach { row ->
            verifyEntryPathCase(
                options = options,
                healthyEntry = healthyEntry,
                what = row["what"].asString(),
                value = row["value"].asString(),
                allowed = row["allowed"].asBoolean(),
            )
        }
    }

    private fun verifyEntryPathCase(
        options: DatasetBffOptions,
        healthyEntry: DatasetEntry,
        what: String,
        value: String,
        allowed: Boolean,
    ) {
        val candidateEntry = DatasetEntry("shop.candidate", "shop", "candidate", "Candidate", value)
        val bff = WebTestClient.bindToRouterFunction(
            datasetBffRoutes(
                options = options,
                fetcher = DatasetDirectoryFetcher { upstream, _, _, _ ->
                    val entries = if (upstream == "candidate") listOf(candidateEntry) else listOf(healthyEntry)
                    Mono.just(UpstreamListing.Listed(entries))
                },
            ),
        ).build()
        val res = bff.get().uri("/wow/dataset")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        val json = WowJson.mapper.readTree(res.responseBody!!)
        val byName = json["datasets"].toList().associateBy { it["name"].asString() }
        if (allowed) {
            json["missing"].assert().describedAs(what).isNull()
            byName["shop.candidate"]?.get("path")?.asString()
                .assert().describedAs(what)
                .isEqualTo("/api/datasets/candidate$value")
        } else {
            byName["shop.candidate"].assert().describedAs(what).isNull()
            json["missing"]?.toList()?.map { it.asString() }
                .assert().describedAs(what)
                .containsExactly("candidate")
            res.responseHeaders.eTag.assert().describedAs(what).isNull()
        }
    }
}
