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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModel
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
import java.util.concurrent.CopyOnWriteArrayList

/** The dataset query routes (decision D145): `/wow/dataset` and `/wow/dataset/{context}/{dataset}/query`. */
class DatasetRoutesTest {
    private val storage = InMemoryDatasetStorage()
    private val sales = AggregateType(CONTEXT, "sales")
    private val regions = AggregateType("platform", "regions")
    private val datasets = QueryDatasets(listOf(salesDataset(), regionsDataset()))
    private val node = datasetNode(datasets)

    init {
        storage.put(
            "sales",
            listOf(
                row("s-1", TENANT, "alice", "east", 10),
                row("s-2", TENANT, "alice", "west", 5),
                row("s-3", TENANT, "bob", "east", 7),
                row("s-4", "other", "alice", "east", 100),
                row("s-5", TENANT, "alice", "east", 3),
            ),
        )
        storage.put("regions", listOf(WowJson.mapper.createObjectNode().put("code", "east")))
    }

    private fun salesDataset(title: String = "Sales") = QueryDataset.of(sales) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        title(title)
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id", "owner_id", "region").forEach { name ->
            field(name) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("amount") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
    }

    private fun regionsDataset() = QueryDataset.of(regions) {
        tenantless()
        identity("code")
        storage(InMemoryDatasetStorage.binding("regions"))
        field("code") {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    @Test
    fun `a peer should read a dataset through the internal read routes as its root context`(): Unit = runBlocking {
        val services = DeclaredServices.resolver(TENANT)
        val routes = peerReadRoutes(node.manifest, node.gateway, services, node.httpQueries)
        InternalServer(routes).use { server ->
            val queries = WowClient.service(
                SERVICE,
                EndpointResolver.of(emptyMap(), mapOf(CONTEXT to URI.create("http://${server.address}"))),
            ).queries
            val alice = Caller.of(tenantId = TENANT, scope = Scope("alice"), subject = "alice")
            queries.of(
                alice
            ).datasets(DatasetName.of(CONTEXT, "sales"), Map::class.java).list(ListQuery(MatchAllFilter)).toList()
                .map { it["id"] }.assert().containsExactlyInAnyOrder("s-1", "s-2", "s-5")
            val described = WebTestClient.bindToRouterFunction(routes).build().get().uri(SALES)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(
                    WowHeaders.CALL,
                    CallHeaders.format(CallContext.of("c", TENANT, Scope("alice"), Causation("c", "c"))),
                )
                .answer()
            described.status.assert().isEqualTo(200)
            // In the target its root names, decided as on the public port (#7665): bob's rows with the reach, a refusal
            // without it.
            fun listed(crossScope: Boolean) = WebTestClient.bindToRouterFunction(routes).build().post().uri(SALES)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(
                    WowHeaders.CALL,
                    CallHeaders.format(
                        CallContext(
                            "c",
                            TENANT,
                            Scope("alice"),
                            null,
                            Operator("alice", TENANT),
                            request = CallRequest(crossScope, TargetScope.of(scope = Scope("bob"))),
                        ),
                    ),
                )
                .header("Content-Type", "application/json")
                .bodyValue("""{"kind":"list","filter":{"op":"match-all"}}""")
                .answer()
            listed(crossScope = true).body!!["list"].values().map { it["id"].asString() }.assert()
                .containsExactly("s-3")
            listed(crossScope = false).body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }

    private fun row(id: String, tenant: String, owner: String, region: String, amount: Long) =
        WowJson.mapper.createObjectNode()
            .put("id", id)
            .put("tenant_id", tenant)
            .put("owner_id", owner)
            .put("region", region)
            .put("amount", amount)

    private fun datasetNode(
        datasets: QueryDatasets,
        visibility: DatasetVisibility = DatasetVisibility.DEFAULT,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    ): HttpNode {
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP)
            ),
            authorizer = authorizer,
        )
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = gateways, datasetVisibility = visibility, displayShared = true)
        }
    }

    private fun HttpNode.query(
        body: String,
        user: String? = "alice",
        path: String = SALES,
        headers: Map<String, String> = emptyMap(),
    ): Answer = post(path, body, user, headers)

    private fun ids(answer: Answer): List<String> {
        answer.status.assert().isEqualTo(200)
        return answer.body!!["list"].values().map { it["id"].asString() }
    }

    @Test
    fun `a list should answer the caller's tenant and owner only`() {
        val all = """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"id","direction":"asc"}]}"""
        val listed = node.query(all)
        listed.contentType.assert().isEqualTo("application/json")
        ids(listed).assert().containsExactly("s-1", "s-2", "s-5")
        listed.body!!["limited"].asBoolean().assert().isFalse()
        listed.body!!["list"][0]["amount"].asLong().assert().isEqualTo(10)
        ids(node.query(all, user = "bob")).assert().containsExactly("s-3")
        // A tenant with no owner and no space, across scopes: every owner of that tenant, never another tenant's.
        val tenant = mapOf(WowHeaders.SCOPE to "tenant=\"acme\", owner=?0, space=?0", "X-Admin" to "yes")
        ids(node.query(all, headers = tenant)).assert().containsExactly("s-1", "s-2", "s-3", "s-5")
        // A tenant alone keeps the caller's own owner and space (#7498).
        ids(node.query(all, headers = mapOf(WowHeaders.SCOPE to "tenant=\"acme\"", "X-Admin" to "yes")))
            .assert().containsExactly("s-1", "s-2", "s-5")
        ids(
            node.query(
                """{"kind":"list","filter":{"op":"eq","field":"tenant_id","value":"other"}}""",
                headers = tenant,
            ),
        ).assert().isEmpty()
    }

    @Test
    fun `an aggregation should group the caller's records`() {
        val answer = node.query(
            """{"kind":"aggregate","filter":{"op":"match-all"},"groupBy":[{"type":"terms","field":"region","alias":"region"}],"metrics":[{"type":"numeric","function":"sum","expression":{"type":"field","field":"amount"},"alias":"total"},{"type":"count","alias":"sales"}]}""",
        )
        answer.status.assert().isEqualTo(200)
        val groups = answer.body!!["rows"].values().associate {
            it["region"].asString() to (it["total"].asLong() to it["sales"].asLong())
        }
        groups.assert().isEqualTo(mapOf("east" to (13L to 2L), "west" to (5L to 1L)))
    }

    @Test
    fun `paged, cursor, count and single should answer their shapes`() {
        val paged = node.query(
            """{"kind":"paged","filter":{"op":"match-all"},"sort":[{"field":"amount","direction":"desc"}],"pagination":{"index":1,"size":2}}""",
        )
        ids(paged).assert().containsExactly("s-1", "s-2")
        paged.body!!["total"].asLong().assert().isEqualTo(3)
        val cursor = node.query(
            """{"kind":"cursor","filter":{"op":"match-all"},"sort":[{"field":"id","direction":"asc"}],"size":2}""",
        )
        ids(cursor).assert().containsExactly("s-1", "s-2")
        cursor.body!!["nextCursor"].isString.assert().isTrue()
        val count = node.query("""{"kind":"count","filter":{"op":"match-all"}}""")
        count.body!!["count"].asLong().assert().isEqualTo(3)
        count.body!!["exact"].asBoolean().assert().isTrue()
        node.query("""{"kind":"single","filter":{"op":"id","value":"s-2"}}""").body!!["region"].asString()
            .assert().isEqualTo("west")
        // Another owner's record is not found.
        node.query("""{"kind":"single","filter":{"op":"id","value":"s-3"}}""")
            .assertQueryProblem(404, FrameworkCodes.QUERY_NOT_FOUND)
    }

    @Test
    fun `the descriptor should be answered with its version as ETag, and 304 when it is named`() {
        val described = node.get(SALES, "alice")
        described.status.assert().isEqualTo(200)
        described.body!!["model"].asString().assert().isEqualTo("dataset")
        described.body!!["fields"].values().map { it["path"].asString() }.assert()
            .contains("id", "tenant_id", "owner_id", "region", "amount")
        val tag = described.headers.eTag
        tag.assert().isEqualTo("\"${described.body!!["version"].asString()}\"")
        // Whether the caller sees the dataset is the caller's: a shared cache must not answer another caller.
        described.headers.cacheControl.assert().isEqualTo("private, no-cache")
        val unchanged = node.get(SALES, "alice", mapOf(HttpHeaders.IF_NONE_MATCH to "W/$tag"))
        unchanged.status.assert().isEqualTo(304)
        unchanged.headers.cacheControl.assert().isEqualTo("private, no-cache")
        node.get(SALES, "alice", mapOf(HttpHeaders.IF_NONE_MATCH to "*")).status.assert().isEqualTo(304)
        // Malformed If-None-Match (W/*) must not produce a false 304 (RFC 9110 §13.1.2).
        node.get(SALES, "alice", mapOf(HttpHeaders.IF_NONE_MATCH to "W/*")).status.assert().isEqualTo(200)
        node.get("/wow/dataset", "alice", mapOf(HttpHeaders.IF_NONE_MATCH to "W/*")).status.assert().isEqualTo(200)
        node.get(SALES, "alice", mapOf(HttpHeaders.ACCEPT to MediaType.TEXT_EVENT_STREAM_VALUE)).status.assert()
            .isEqualTo(406)
    }

    @Test
    fun `the descriptor should ask the read authorizers first, a refused caller seeing neither fields nor limits`() {
        val asked = CopyOnWriteArrayList<Pair<String?, ReadAction>>()
        val authorizer = ReadAuthorizer { caller, read ->
            asked += caller.subject to read
            if (caller.subject == "alice") {
                Authorization.Allowed
            } else {
                Authorization.Denied.of("${caller.subject} reads no sales.")
            }
        }
        val guarded = datasetNode(datasets, authorizer = authorizer)
        guarded.get(SALES, "alice").body!!.has("fields").assert().isTrue()
        val refused = guarded.get(SALES, "bob")
        refused.status.assert().isEqualTo(403)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.body.has("fields").assert().isFalse()
        refused.body.has("limits").assert().isFalse()
        asked.assert().containsExactly(
            "alice" to ReadAction.of(sales, QueryModel.DATASET, QueryType.DESCRIBE, QueryEntry.HTTP),
            "bob" to ReadAction.of(sales, QueryModel.DATASET, QueryType.DESCRIBE, QueryEntry.HTTP),
        )
    }

    @Test
    fun `the list should name the datasets the caller sees`() {
        val listed = node.get("/wow/dataset", "alice")
        listed.status.assert().isEqualTo(200)
        // The tenantless dataset is the default tenant's only.
        listed.body!!["datasets"].values().map { it["name"].asString() }.assert().containsExactly("shop.sales")
        val entry = listed.body!!["datasets"][0]
        entry["context"].asString().assert().isEqualTo("shop")
        entry["dataset"].asString().assert().isEqualTo("sales")
        entry["title"].asString().assert().isEqualTo("Sales")
        entry["path"].asString().assert().isEqualTo(SALES)
        val platform = node.get(
            "/wow/dataset",
            "alice",
            mapOf(WowHeaders.SCOPE to "tenant=\"(0)\", owner=?0, space=?0", "X-Admin" to "yes"),
        )
        platform.body!!["datasets"].values().map { it["name"].asString() }.assert().containsExactly(
            "platform.regions",
            "shop.sales"
        )
        node.get("/wow/dataset", "alice", mapOf(WowHeaders.SCOPE to "tenant=\"(0)\""))
            .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        node.get("/wow/dataset", null).status.assert().isEqualTo(401)
    }

    @Test
    fun `a Wow-Scope that does not parse should be a malformed request on the list, a descriptor and a query`() {
        val malformed = mapOf(WowHeaders.SCOPE to "tenant=()", "X-Admin" to "yes")
        node.get("/wow/dataset", "alice", malformed).assertQueryProblem(400, FrameworkCodes.REQUEST_MALFORMED)
        node.get(SALES, "alice", malformed).assertQueryProblem(400, FrameworkCodes.REQUEST_MALFORMED)
        node.query("""{"kind":"count","filter":{"op":"match-all"}}""", headers = malformed)
            .assertQueryProblem(400, FrameworkCodes.REQUEST_MALFORMED)
    }

    @Test
    fun `a dataset the node does not serve, or the caller does not see, should be a 404`() {
        val notFound = FrameworkCodes.QUERY_DATASET_NOT_FOUND
        node.query("""{"kind":"count","filter":{"op":"match-all"}}""", path = "/wow/dataset/shop/none/query")
            .assertQueryProblem(404, notFound)
        node.get("/wow/dataset/shop/none/query", "alice").assertQueryProblem(404, notFound)
        node.query("""{"kind":"count","filter":{"op":"match-all"}}""", path = REGIONS).assertQueryProblem(404, notFound)
        node.get(REGIONS, "alice").assertQueryProblem(404, notFound)
        // A path whose context or name DatasetName refuses is stopped at the route (`noDataset`), not lookup.
        listOf("/wow/dataset/shop/-/query", "/wow/dataset/shop.v2/sales/query", "/wow/dataset/shop/1sales/query")
            .forEach { invalidPath ->
                node.get(invalidPath, "alice").let { refused ->
                    refused.assertQueryProblem(404, notFound)
                    refused.body!!["detail"].asString().assert().isEqualTo("No dataset at $invalidPath.")
                }
                node.query("""{"kind":"count","filter":{"op":"match-all"}}""", path = invalidPath).let { refused ->
                    refused.assertQueryProblem(404, notFound)
                    refused.body!!["detail"].asString().assert().isEqualTo("No dataset at $invalidPath.")
                }
            }
        val platform = mapOf(WowHeaders.SCOPE to "tenant=\"(0)\", owner=?0, space=?0", "X-Admin" to "yes")
        node.query("""{"kind":"count","filter":{"op":"match-all"}}""", path = REGIONS, headers = platform)
            .body!!["count"].asLong().assert().isEqualTo(1)
    }

    @Test
    fun `a dataset that joins, changes or leaves should be served as it is then`() {
        val count = """{"kind":"count","filter":{"op":"match-all"}}"""
        val more = AggregateType(CONTEXT, "more")
        val path = "/wow/dataset/shop/more/query"
        val tenant = mapOf(WowHeaders.SCOPE to "tenant=\"acme\", owner=?0, space=?0", "X-Admin" to "yes")
        node.query(count, path = path, headers = tenant).status.assert().isEqualTo(404)
        datasets.add(
            QueryDataset.of(more) {
                tenant("tenant_id")
                storage(InMemoryDatasetStorage.binding("sales"))
                field("tenant_id") {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            },
        )
        node.query(count, path = path, headers = tenant).body!!["count"].asLong().assert().isEqualTo(4)
        node.get("/wow/dataset", "alice", tenant).body!!["datasets"].values().map { it["name"].asString() }.assert()
            .containsExactly("shop.more", "shop.sales")
        // A caller whose principal sets an owner does not see a dataset without an owner column.
        node.get("/wow/dataset", "alice").body!!["datasets"].values().map { it["name"].asString() }.assert()
            .containsExactly("shop.sales")
        node.query(count, path = path).status.assert().isEqualTo(404)
        datasets.replace(salesDataset(title = "Revenue"))
        node.get("/wow/dataset", "alice").body!!["datasets"][0]["title"].asString().assert().isEqualTo("Revenue")
        datasets.remove(more).assert().isTrue()
        node.query(count, path = path, headers = tenant).status.assert().isEqualTo(404)
    }

    @Test
    fun `a streamed list, a malformed body and an unauthenticated request should answer as on a snapshot model`() {
        val result = node.client.post().uri(SALES)
            .header("X-User", "alice")
            .header("Content-Type", "application/json")
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue("""{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"id","direction":"asc"}]}""")
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        result.responseHeaders.contentType.toString().assert().startsWith("text/event-stream")
        result.responseBody.orEmpty().split("\n\n").count { it.contains("event:row") }.assert().isEqualTo(3)
        node.query("""{"filter":{"op":"match-all"}}""").assertQueryProblem(400, FrameworkCodes.QUERY_MALFORMED)
        node.query("""{"kind":"list","filter":{"op":"eq","field":"missing","value":1}}""")
            .assertQueryProblem(400, FrameworkCodes.QUERY_INVALID)
        node.query("""{"kind":"count","filter":{"op":"match-all"}}""", user = null).status.assert().isEqualTo(401)
        node.get(SALES, null).status.assert().isEqualTo(401)
    }

    @Test
    fun `the scope should decide which datasets a caller sees`() {
        val tenant = QueryCaller(Caller(tenantId = TENANT), entry = QueryEntry.HTTP)
        DatasetVisibility.DEFAULT.visible(salesDataset(), tenant).assert().isTrue()
        DatasetVisibility.DEFAULT.visible(regionsDataset(), tenant).assert().isFalse()
        // A cross-tenant caller sees the tenantless dataset when it reads the default tenant (decision D254 ⑦).
        val operator = Caller(tenantId = TENANT, crossScope = true)
        DatasetVisibility.DEFAULT.visible(
            regionsDataset(),
            QueryCaller(operator, QueryEntry.HTTP, crossTenant = CrossTenant.ALL),
        ).assert().isTrue()
        DatasetVisibility.DEFAULT.visible(
            regionsDataset(),
            QueryCaller(operator, QueryEntry.HTTP, crossTenant = CrossTenant(setOf(TENANT))),
        ).assert().isFalse()
    }

    @Test
    fun `no dataset gateways should serve no dataset route`() {
        val plain = HttpNode(manifest = queryManifest()) { HttpQueries(displayShared = true) }
        plain.get("/wow/dataset", "alice").status.assert().isEqualTo(404)
        plain.get(SALES, "alice").status.assert().isEqualTo(404)
    }

    /**
     * On the internal peer-read dataset routes, a blank dataset segment checks the caller first (403 when missing) and
     * answers 404 `wow.query.dataset-not-found` once authenticated (never an unhandled 500), matrix parameters answer
     * 400 `wow.request.malformed`, and query parameters answer 400 `wow.query.invalid` (#7789).
     */
    @Test
    fun `peer read dataset routes should refuse blank segments after auth, matrix params and query params`() {
        val services = DeclaredServices.resolver(TENANT)
        val client = WebTestClient.bindToRouterFunction(
            peerReadRoutes(node.manifest, node.gateway, services, node.httpQueries),
        ).build()
        val call = CallHeaders.format(CallContext.of("c", TENANT, Scope("alice"), Causation("c", "c")))
        val body = """{"kind":"list","filter":{"op":"match-all"}}"""

        // Blank dataset segment without caller headers -> 403 (caller checked first, never 500).
        client.post().uri("/wow/dataset/%20/x/query")
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .answer().let { refused ->
                refused.status.assert().isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }
        // Blank dataset segment with caller headers -> 404 wow.query.dataset-not-found (same as public port).
        client.post().uri("/wow/dataset/%20/x/query")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .answer().let { notFound ->
                notFound.status.assert().isEqualTo(404)
                notFound.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
            }
        client.get().uri("/wow/dataset/%20/x/query")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .answer().let { notFound ->
                notFound.status.assert().isEqualTo(404)
                notFound.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
            }
        // Matrix parameter on dataset peer-read route -> 400 wow.request.malformed.
        client.post().uri("/wow/dataset/shop/sales;x=y/query")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .answer().let { matrix ->
                matrix.status.assert().isEqualTo(400)
                matrix.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
            }
        // Query parameter on dataset peer-read route -> 400 wow.query.invalid.
        client.post().uri("$SALES?limit=10")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .answer().let { refused ->
                refused.status.assert().isEqualTo(400)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
            }
        client.get().uri("$SALES?limit=10")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .answer().let { refused ->
                refused.status.assert().isEqualTo(400)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
            }
    }

    @Test
    fun `peer read dataset routes should answer 404 for names DatasetName refuses even under read permits`() {
        val services = DeclaredServices.resolver(TENANT)
        val permits = CallPermits(emptyMap(), mapOf(SERVICE to listOf("shop.sales")))
        val client = WebTestClient.bindToRouterFunction(
            peerReadRoutes(node.manifest, node.gateway, services, node.httpQueries, permits = permits),
        ).build()
        val call = CallHeaders.format(CallContext.of("c", TENANT, Scope("alice"), Causation("c", "c")))
        val body = """{"kind":"list","filter":{"op":"match-all"}}"""
        // Control: a valid but unpermitted dataset name is refused 403 by CallPermits.
        client.get().uri("/wow/dataset/shop/other/query")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, call)
            .answer().let { refused ->
                refused.status.assert().isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }
        // Invalid DatasetName segments skip permit lookup (model == null) and answer 404 at the route.
        listOf("/wow/dataset/shop.v2/sales/query", "/wow/dataset/shop/1sales/query").forEach { invalidPath ->
            client.post().uri(invalidPath)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, call)
                .header("Content-Type", "application/json")
                .bodyValue(body)
                .answer().let { notFound ->
                    notFound.status.assert().isEqualTo(404)
                    notFound.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
                    notFound.body["detail"].asString().assert().isEqualTo("No dataset at $invalidPath.")
                }
            client.get().uri(invalidPath)
                .header(WowHeaders.SERVICE, SERVICE)
                .header(WowHeaders.CALL, call)
                .answer().let { notFound ->
                    notFound.status.assert().isEqualTo(404)
                    notFound.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
                    notFound.body["detail"].asString().assert().isEqualTo("No dataset at $invalidPath.")
                }
        }
    }

    private companion object {
        const val SALES = "/wow/dataset/shop/sales/query"
        const val SERVICE = "basket-service"
        const val REGIONS = "/wow/dataset/platform/regions/query"
    }
}
