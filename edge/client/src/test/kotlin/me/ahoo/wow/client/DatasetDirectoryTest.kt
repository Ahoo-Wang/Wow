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

package me.ahoo.wow.client

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.seconds

/**
 * Tests [WowClient.datasetsOf] and [DatasetDirectory]: listing datasets (with optional `?tag=`), decoding full
 * [DatasetEntry] metadata, naming what a listing misses, describing by [DatasetName] or authoritative
 * [DatasetEntry.path], querying through [DatasetDirectory.queries], and propagating RFC 9457 problems.
 */
class DatasetDirectoryTest {
    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    data class SaleRow(val id: String, val amount: Long)

    private fun directoryPayload(): Map<String, Any> = mapOf(
        "datasets" to listOf(
            mapOf(
                "name" to "shop.sales",
                "context" to "shop",
                "dataset" to "sales",
                "title" to "Sales",
                "description" to "Daily sales",
                "version" to "v1-etag",
                "tags" to listOf("retail", "daily"),
                "path" to "/api/datasets/ordering/wow/dataset/shop/sales/query",
            ),
            mapOf(
                "name" to "shop.minimal",
                "context" to "shop",
                "dataset" to "minimal",
                "title" to null,
                "path" to "/wow/dataset/shop/minimal/query",
            ),
        ),
    )

    @Test
    fun `datasetsOf should list entries with full metadata and support optional tag filter`(): Unit = runBlocking {
        peer.reply(Reply.json(directoryPayload()))
        peer.reply(Reply.json(mapOf("datasets" to emptyList<Any>())))

        val endpoints = EndpointResolver.of(mapOf("bff" to peer.base))
        val credential = UserCredential { mapOf("Authorization" to "Bearer token-123") }
        WowClient.user(credential, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
            val directory = client.datasetsOf(
                "bff",
                Caller.of(tenantId = "acme"),
                TargetScope.of(tenantId = "acme", scope = Scope(spaceId = "sp-1")),
            )
            val listed = directory.list()
            listed.missing.assert().isEmpty()
            val entries = listed.datasets
            entries.size.assert().isEqualTo(2)
            entries[0].assert().isEqualTo(
                DatasetEntry.of(
                    name = "shop.sales",
                    context = "shop",
                    dataset = "sales",
                    title = "Sales",
                    path = "/api/datasets/ordering/wow/dataset/shop/sales/query",
                    description = "Daily sales",
                    version = "v1-etag",
                    tags = listOf("retail", "daily"),
                ),
            )
            entries[0].datasetName.assert().isEqualTo(DatasetName.of("shop", "sales"))
            entries[1].tags.assert().isEmpty()

            directory.list(tag = "retail & ops").assert().isEqualTo(DatasetList.of(emptyList()))
        }

        peer.taken[0].method.assert().isEqualTo("GET")
        peer.taken[0].path.assert().isEqualTo("/wow/dataset")
        peer.taken[0].headers["Authorization"].assert().isEqualTo("Bearer token-123")
        peer.taken[0].headers[WowHeaders.SCOPE].assert().isNotNull()

        peer.taken[1].method.assert().isEqualTo("GET")
        peer.taken[1].path.assert().isEqualTo("/wow/dataset?tag=retail%20%26%20ops")
    }

    @Test
    fun `list should name the upstreams a federated listing misses, and refuse a member it cannot read (#10374)`(): Unit =
        runBlocking {
            val payload = directoryPayload()
            peer.reply(Reply.json(payload + ("missing" to listOf("catalog", "billing"))))
            peer.reply(Reply.json(payload + ("missing" to null)))
            peer.reply(Reply.json(payload + ("missing" to "catalog")))
            peer.reply(Reply.json(payload + ("missing" to listOf(1))))

            val endpoints = EndpointResolver.of(mapOf("bff" to peer.base))
            WowClient.user(UserCredential.NONE, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
                val directory = client.datasetsOf("bff", Caller.of(tenantId = "acme"))
                val incomplete = directory.list()
                incomplete.missing.assert().containsExactly("catalog", "billing")
                incomplete.datasets.map { it.name }.assert().containsExactly("shop.sales", "shop.minimal")

                val whole = directory.list()
                whole.missing.assert().isEmpty()
                whole.datasets.assert().isEqualTo(incomplete.datasets)
                // The same datasets, but one listing says that others may exist.
                whole.assert().isNotEqualTo(incomplete)
                incomplete.assert().isEqualTo(DatasetList.of(incomplete.datasets, listOf("catalog", "billing")))
                    .hasSameHashCodeAs(DatasetList.of(incomplete.datasets, listOf("catalog", "billing")))
                    .isNotEqualTo("other")
                incomplete.toString().assert().contains("shop.sales").contains("missing=[catalog, billing]")

                repeat(2) {
                    assertThrows<WowProblemException> { directory.list() }
                        .code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
                }
            }
        }

    @Test
    fun `datasetsOf should describe and query via DatasetName and authoritative DatasetEntry path`(): Unit =
        runBlocking {
            peer.reply(Reply.json(mapOf("model" to "dataset", "version" to "v2", "fields" to emptyList<Any>())))
            peer.reply(Reply.json(mapOf("model" to "dataset", "version" to "v3", "fields" to emptyList<Any>())))
            peer.reply(Reply.json(mapOf("list" to listOf(mapOf("id" to "s-1", "amount" to 42)), "limited" to false)))
            peer.reply(Reply.json(mapOf("list" to listOf(mapOf("id" to "s-2")), "limited" to false)))
            peer.reply(Reply.json(mapOf("count" to 7, "exact" to true)))

            val endpoints = EndpointResolver.of(emptyMap(), mapOf("ordering" to peer.base))
            WowClient.service("bff-service", endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
                val directory = client.datasetsOf("ordering", Caller.of(tenantId = "acme", subject = "alice"))
                val name = DatasetName.of("shop", "sales")
                val entry = DatasetEntry.of(
                    name = "shop.sales",
                    context = "shop",
                    dataset = "sales",
                    title = "Sales",
                    path = "/api/datasets/ordering/wow/dataset/shop/sales/query",
                )

                directory.describe(name)["version"].asString().assert().isEqualTo("v2")
                directory.describe(entry)["version"].asString().assert().isEqualTo("v3")
                val entryQueries = directory.queries<SaleRow>(entry)
                entryQueries.name.assert().isEqualTo(name)
                entryQueries.list(ListQuery(MatchAllFilter)).toList()
                    .assert().containsExactly(SaleRow("s-1", 42L))
                val dynamicRows = entryQueries.dynamic<ObjectNode>().list(ListQuery(MatchAllFilter)).toList()
                dynamicRows.single()["id"].asString().assert().isEqualTo("s-2")
                val nameQueries = directory.queries<SaleRow>(name)
                nameQueries.name.assert().isEqualTo(name)
                nameQueries.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(7L)
            }

            peer.taken[0].method.assert().isEqualTo("GET")
            peer.taken[0].path.assert().isEqualTo("/wow/dataset/shop/sales/query")
            peer.taken[0].headers[WowHeaders.SERVICE].assert().isEqualTo("bff-service")
            peer.taken[0].headers[WowHeaders.CALL].assert().isNotNull()

            peer.taken[1].method.assert().isEqualTo("GET")
            peer.taken[1].path.assert().isEqualTo("/api/datasets/ordering/wow/dataset/shop/sales/query")

            peer.taken[2].method.assert().isEqualTo("POST")
            peer.taken[2].path.assert().isEqualTo("/api/datasets/ordering/wow/dataset/shop/sales/query")

            peer.taken[3].method.assert().isEqualTo("POST")
            peer.taken[3].path.assert().isEqualTo("/api/datasets/ordering/wow/dataset/shop/sales/query")

            peer.taken[4].method.assert().isEqualTo("POST")
            peer.taken[4].path.assert().isEqualTo("/wow/dataset/shop/sales/query")
        }

    @Test
    fun `datasetsOf should surface RFC 9457 problems and reject blank peer or invalid payloads`(): Unit = runBlocking {
        peer.reply(
            Reply.json(
                mapOf(
                    "code" to FrameworkCodes.QUERY_DATASET_UNAVAILABLE,
                    "status" to 409,
                    "title" to "Dataset unavailable",
                    "detail" to "needs revision",
                ),
                status = 409,
            ),
        )
        peer.reply(Reply.json(mapOf("notDatasets" to 1)))

        val endpoints = EndpointResolver.of(mapOf("ordering" to peer.base))
        WowClient.user(UserCredential.NONE, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
            assertThrows<IllegalArgumentException> { client.datasetsOf("   ", Caller.of(tenantId = "acme")) }

            val directory = client.datasetsOf("ordering", Caller.of(tenantId = "acme"))
            assertThrows<WowProblemException> {
                directory.describe(DatasetName.of("shop", "sales"))
            }.let { problem ->
                problem.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
                problem.status.assert().isEqualTo(409)
            }

            assertThrows<WowProblemException> {
                directory.list()
            }.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
        }

        val entry = DatasetEntry.of("shop.sales", "shop", "sales", "Sales", "/wow/dataset/shop/sales/query")
        val full = DatasetEntry.of(
            "shop.sales",
            "shop",
            "sales",
            "Sales",
            "/wow/dataset/shop/sales/query",
            description = "desc",
            version = "v1",
            tags = listOf("a"),
        )
        full.description.assert().isEqualTo("desc")
        full.version.assert().isEqualTo("v1")
        entry.hashCode().assert().isEqualTo(
            DatasetEntry.of("shop.sales", "shop", "sales", "Sales", "/wow/dataset/shop/sales/query").hashCode(),
        )
        (entry == full).assert().isFalse()
        entry.equals("other").assert().isFalse()
        entry.toString().assert().contains("shop.sales").contains("/wow/dataset/shop/sales/query")
        assertThrows<IllegalArgumentException> { DatasetEntry.of("", "shop", "sales", null, "/p") }
        assertThrows<IllegalArgumentException> { DatasetEntry.of("shop.sales", "", "sales", null, "/p") }
        assertThrows<IllegalArgumentException> { DatasetEntry.of("shop.sales", "shop", "", null, "/p") }
        assertThrows<IllegalArgumentException> { DatasetEntry.of("shop.sales", "shop", "sales", null, "") }
        assertThrows<IllegalArgumentException> { DatasetEntry.of("shop.sales", "shop", "sales", null, "no-slash") }
    }

    @Test
    fun `datasetsOf should reject malformed JSON, non-object roots, and invalid dataset entry fields`(): Unit =
        runBlocking {
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), "not-json".toByteArray()))
            peer.reply(Reply(200, mapOf("Content-Type" to "application/json"), "[1,2]".toByteArray()))
            peer.reply(Reply.json(mapOf("datasets" to listOf("not-an-object"))))
            peer.reply(
                Reply.json(
                    mapOf(
                        "datasets" to listOf(mapOf("name" to "a.b", "context" to "a", "dataset" to "b", "path" to "/p", "tags" to "bad"))
                    )
                )
            )
            peer.reply(
                Reply.json(
                    mapOf(
                        "datasets" to listOf(mapOf("name" to "a.b", "context" to "a", "dataset" to "b", "path" to "/p", "tags" to listOf(123)))
                    )
                )
            )
            peer.reply(
                Reply.json(mapOf("datasets" to listOf(mapOf("name" to "a.b", "context" to "a", "dataset" to "b"))))
            )
            peer.reply(
                Reply.json(
                    mapOf(
                        "datasets" to listOf(mapOf("name" to "a.b", "context" to "a", "dataset" to "b", "path" to "/p", "title" to 42))
                    )
                )
            )
            peer.reply(Reply.json(mapOf("datasets" to emptyList<Any>())))

            val endpoints = EndpointResolver.of(mapOf("ordering" to peer.base))
            WowClient.user(UserCredential.NONE, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
                val directory = client.datasetsOf("ordering", Caller.of(tenantId = "acme"))
                repeat(7) {
                    assertThrows<WowProblemException> { directory.list() }
                        .code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
                }
                directory.list(tag = "   ").datasets.assert().isEmpty()
            }
            peer.taken.last().path.assert().isEqualTo("/wow/dataset")
        }

    @Test
    fun `dataset entry path should enforce the shared same-origin paths fixture on construction and HTTP listing`(): Unit =
        runBlocking {
            val cases = ClientJson.mapper.readTree(
                javaClass.getResource("/same-origin-paths.json")!!.readText(),
            )["cases"].values().toList()
            cases.assert().isNotEmpty()

            val endpoints = EndpointResolver.of(mapOf("ordering" to peer.base))
            WowClient.user(UserCredential.NONE, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
                val directory = client.datasetsOf("ordering", Caller.of(tenantId = "acme"))
                cases.forEach { row ->
                    val what = row["what"].asString()
                    val value = row["value"].asString()
                    val allowed = row["allowed"].asBoolean()

                    peer.reply(
                        Reply.json(
                            mapOf(
                                "datasets" to listOf(
                                    mapOf(
                                        "name" to "shop.sales",
                                        "context" to "shop",
                                        "dataset" to "sales",
                                        "title" to "Sales",
                                        "path" to value,
                                    ),
                                ),
                            ),
                        ),
                    )
                    if (allowed) {
                        val constructed = DatasetEntry.of("shop.sales", "shop", "sales", "Sales", value)
                        constructed.path.assert().describedAs(what).isEqualTo(value)
                        val listed = directory.list()
                        listed.datasets.single().path.assert().describedAs(what).isEqualTo(value)
                    } else {
                        val direct = assertThrows<IllegalArgumentException>(what) {
                            DatasetEntry.of("shop.sales", "shop", "sales", "Sales", value)
                        }
                        direct.message.orEmpty().assert().describedAs(what).contains("path")

                        val remote = assertThrows<WowProblemException>(what) {
                            directory.list()
                        }
                        remote.status.assert().describedAs(what).isEqualTo(502)
                        remote.code.assert().describedAs(what).isEqualTo(FrameworkCodes.QUERY_FAILED)
                        remote.retry.assert().describedAs(what).isEqualTo(RetryAdvice.NONE)
                        remote.message.orEmpty().assert().describedAs(what).contains("path")
                    }
                }
            }
        }

    @Test
    fun `blank dataset entry path should be refused on construction and HTTP listing`(): Unit = runBlocking {
        val endpoints = EndpointResolver.of(mapOf("ordering" to peer.base))
        WowClient.user(UserCredential.NONE, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
            val directory = client.datasetsOf("ordering", Caller.of(tenantId = "acme"))
            listOf("", "   ").forEach { blank ->
                val what = "path '$blank'"
                val direct = assertThrows<IllegalArgumentException>(what) {
                    DatasetEntry.of("shop.sales", "shop", "sales", "Sales", blank)
                }
                direct.message.orEmpty().assert().describedAs(what).contains("DatasetEntry.path")

                val entry = mapOf("name" to "shop.sales", "context" to "shop", "dataset" to "sales", "path" to blank)
                peer.reply(Reply.json(mapOf("datasets" to listOf(entry))))
                val remote = assertThrows<WowProblemException>(what) { directory.list() }
                remote.status.assert().describedAs(what).isEqualTo(502)
                remote.code.assert().describedAs(what).isEqualTo(FrameworkCodes.QUERY_FAILED)
                remote.retry.assert().describedAs(what).isEqualTo(RetryAdvice.NONE)
                remote.message.orEmpty().assert().describedAs(what).contains("'path'")
            }
        }
    }

    @Test
    fun `invalid dataset entry path refusal should never echo untrusted values or secrets`(): Unit = runBlocking {
        val secret = "s3cret-dataset-path-token"
        val badPaths = listOf(
            "https://admin:$secret@evil.example/wow/dataset/shop/sales/query",
            "//admin:$secret@evil.example/wow/dataset/shop/sales/query",
            "/$secret/../admin",
            "/api/%2e%2e/$secret",
            "/wow/dataset/shop/sales/query?token=$secret",
            "/wow/dataset/shop/sales/query#$secret",
            "/api\\$secret",
            "/api $secret",
            "/$secret\n",
        )
        val endpoints = EndpointResolver.of(mapOf("ordering" to peer.base))
        WowClient.user(UserCredential.NONE, endpoints, WowClientOptions(timeout = 5.seconds)).use { client ->
            val directory = client.datasetsOf("ordering", Caller.of(tenantId = "acme"))
            badPaths.forEach { badPath ->
                val direct = assertThrows<IllegalArgumentException>(badPath) {
                    DatasetEntry.of("shop.sales", "shop", "sales", "Sales", badPath)
                }
                direct.message.orEmpty().assert()
                    .contains("DatasetEntry.path")
                    .doesNotContain(badPath, secret, "evil.example")

                peer.reply(
                    Reply.json(
                        mapOf(
                            "datasets" to listOf(
                                mapOf(
                                    "name" to "shop.sales",
                                    "context" to "shop",
                                    "dataset" to "sales",
                                    "path" to badPath,
                                ),
                            ),
                        ),
                    ),
                )
                val remote = assertThrows<WowProblemException>(badPath) {
                    directory.list()
                }
                remote.status.assert().isEqualTo(502)
                remote.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
                remote.retry.assert().isEqualTo(RetryAdvice.NONE)
                remote.message.orEmpty().assert()
                    .contains("path")
                    .doesNotContain(badPath, secret, "evil.example")
                remote.stackTraceToString().assert().doesNotContain(secret)
            }
        }
    }
}
