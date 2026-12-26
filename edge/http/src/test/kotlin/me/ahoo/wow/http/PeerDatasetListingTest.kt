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

package me.ahoo.wow.http

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.URI

/**
 * Tests `GET /wow/dataset` on [peerReadRoutes]: service auth, `CallPermits`, `DatasetVisibility`,
 * `ReadAuthorizer(QueryType.DESCRIBE)`, `?tag=` filtering, fail-closed unknown query params, `ETag`/`If-None-Match`
 * 304, `Cache-Control: private, no-cache`, and end-to-end [WowClient.datasetsOf] consumption.
 */
class PeerDatasetListingTest {
    private val services = DeclaredServices.resolver(TENANT)

    private fun dataset(context: String, name: String, title: String, tenantless: Boolean = false): QueryDataset =
        QueryDataset.of(AggregateType(context, name)) {
            if (tenantless) tenantless() else tenant("tenantId")
            identity("id")
            title(title)
            storage(InMemoryDatasetStorage.binding("$context.$name"))
            field("id") { types(QueryValueType.STRING) }
            if (!tenantless) field("tenantId") { types(QueryValueType.STRING) }
        }

    private fun buildNode(
        list: List<QueryDataset>,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    ): HttpNode {
        val manifest = queryManifest()
        val storage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(list)
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val policies = listOf(
            ScopeQueryPolicy(
                ownerships = QueryOwnership.of(manifest),
                restrictions = AccessPolicies.NONE.ownerRestrictions(datasets::get),
            ),
        )
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = policies,
            authorizer = authorizer,
        )
        return HttpNode(manifest = manifest) {
            HttpQueries(datasets = gateways, access = AccessPolicies.NONE, displayShared = true)
        }
    }

    /** The root of a request of [subject], a tenant-level caller: no dataset here says whose its rows are. */
    private fun callHeader(tenantId: String = "acme", subject: String = "alice"): String = CallHeaders.format(
        CallContext(
            commandId = "req-1",
            tenantId = tenantId,
            scope = Scope.NONE,
            causation = null,
            operator = Operator(subject, tenantId),
            request = CallRequest(tenantLevel = true),
        ),
    )

    private fun listingClient(): WebTestClient {
        val sales = dataset("shop", "sales", "Sales")
        val finance = dataset("shop", "finance", "Finance")
        val secret = dataset("shop", "secret", "Secret")
        val global = dataset("shop", "global", "Global", tenantless = true)
        val authorizer = ReadAuthorizer { _, action ->
            if (action.operation == QueryType.DESCRIBE && action.type == secret.name) {
                Authorization.Denied.of("forbidden")
            } else {
                Authorization.Allowed
            }
        }
        val node = buildNode(listOf(sales, finance, secret, global), authorizer)
        val permits = CallPermits(
            services = emptyMap(),
            reads = mapOf("bff" to listOf("shop.sales", "shop.secret", "shop.global")),
        )
        val tagsByName = mapOf(
            sales.name to listOf("retail", "daily"),
            finance.name to listOf("finance"),
            global.name to listOf("catalog"),
        )
        val routes = peerReadRoutes(
            node.manifest,
            node.gateway,
            services,
            node.httpQueries,
            node.reads,
            permits = permits,
            datasetTags = { tagsByName[it.name].orEmpty() },
        )
        return WebTestClient.bindToRouterFunction(routes).build()
    }

    @Test
    fun `peerReadRoutes GET wow dataset should enforce auth, permits, visibility, authorizer, and ETag`() {
        val client = listingClient()

        // Without service identity + Wow-Call -> 403.
        client.get().uri("/wow/dataset")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isForbidden

        // Authorized service: finance blocked by CallPermits, secret blocked by ReadAuthorizer, global hidden for non-default tenant.
        val first = client.get().uri("/wow/dataset")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
            .expectHeader().exists(HttpHeaders.ETAG)
            .expectBody()
            .returnResult()

        val etag = first.responseHeaders.eTag!!
        val body = WowJson.mapper.readTree(first.responseBody!!)
        val salesEntry = body["datasets"].toList().single()
        salesEntry["name"].asString().assert().isEqualTo("shop.sales")
        salesEntry["version"].asString().assert().isNotBlank()
        salesEntry["tags"].toList().map { it.asString() }.assert().containsExactly("retail", "daily")

        // Matching If-None-Match -> 304 Not Modified with ETag and Cache-Control.
        client.get().uri("/wow/dataset")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .header(HttpHeaders.IF_NONE_MATCH, etag)
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isNotModified
            .expectHeader().valueEquals(HttpHeaders.ETAG, etag)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-cache")
    }

    @Test
    fun `peerReadRoutes GET wow dataset should filter by tag and reject unknown query parameters`() {
        val client = listingClient()

        val matchingTag = client.get().uri("/wow/dataset?tag=retail")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(matchingTag.responseBody!!)["datasets"].toList()
            .map { it["name"].asString() }.assert().containsExactly("shop.sales")

        val otherTag = client.get().uri("/wow/dataset?tag=finance")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(otherTag.responseBody!!)["datasets"].toList().assert().isEmpty()

        val badParam = client.get().uri("/wow/dataset?unknown=1")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isBadRequest
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(badParam.responseBody!!)["code"].asString()
            .assert().isEqualTo(FrameworkCodes.QUERY_INVALID)

        // Non-matching or malformed If-None-Match (such as W/*) returns 200.
        listOf("\"stale-etag\"", "W/*").forEach { header ->
            client.get().uri("/wow/dataset")
                .header(WowHeaders.SERVICE, "bff")
                .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
                .header(HttpHeaders.IF_NONE_MATCH, header)
                .accept(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isOk
        }

        // Unacceptable media type -> 406.
        client.get().uri("/wow/dataset")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .accept(MediaType.TEXT_PLAIN)
            .exchange()
            .expectStatus().isEqualTo(406)

        // Malformed Wow-Scope header -> 400 problem.
        client.get().uri("/wow/dataset")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .header(WowHeaders.SCOPE, "not-valid-scope")
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isBadRequest
    }

    @Test
    fun `peerReadRoutes GET wow dataset should trim tag and refuse blank or duplicate tag fail-closed`() {
        val client = listingClient()

        val trimmedTag = client.get().uri(URI.create("/wow/dataset?tag=%20retail%20"))
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
        WowJson.mapper.readTree(trimmedTag.responseBody!!)["datasets"].toList()
            .map { it["name"].asString() }.assert().containsExactly("shop.sales")

        listOf("/wow/dataset?tag=%20", "/wow/dataset?tag=", "/wow/dataset?tag=retail&tag=daily").forEach { badUri ->
            val rejected = client.get().uri(URI.create(badUri))
                .header(WowHeaders.SERVICE, "bff")
                .header(WowHeaders.CALL, callHeader(tenantId = "acme"))
                .accept(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isBadRequest
                .expectBody()
                .returnResult()
            WowJson.mapper.readTree(rejected.responseBody!!)["code"].asString()
                .assert().describedAs(badUri).isEqualTo(FrameworkCodes.QUERY_INVALID)
        }
    }

    @Test
    fun `WowClient service mode datasetsOf should list and describe datasets over PeerReadRoutes`(): Unit =
        runBlocking {
            val sales = dataset("shop", "sales", "Sales")
            val node = buildNode(listOf(sales))
            val routes = peerReadRoutes(
                node.manifest,
                node.gateway,
                services,
                node.httpQueries,
                node.reads,
            )
            InternalServer(routes).use { server ->
                val endpoints = EndpointResolver.of(emptyMap(), mapOf("shop" to URI.create("http://${server.address}")))
                WowClient.service("bff", endpoints).use { client ->
                    val directory = client.datasetsOf(
                        "shop",
                        Caller.of(tenantId = "acme", subject = "alice", tenantLevel = true),
                    )
                    val listing = directory.list()
                    listing.missing.assert().isEmpty()
                    val listed = listing.datasets
                    listed.map { it.name }.assert().containsExactly("shop.sales")
                    listed.single().title.assert().isEqualTo("Sales")

                    val descriptor = directory.describe(listed.single())
                    descriptor["model"].asString().assert().isEqualTo("dataset")
                    val byName = directory.describe(DatasetName.of("shop", "sales"))
                    byName["model"].asString().assert().isEqualTo("dataset")
                }
            }
        }

    private companion object {
        const val TENANT = "(0)"
    }
}
