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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.DatasetAccessSourceResolver
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.policy.SourceAccessDecision
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Regression tests for `GET /wow/dataset` authorization and visibility:
 * - listed datasets are filtered through [ReadAuthorizer] with [QueryType.DESCRIBE], matching single-dataset describe;
 * - invisible datasets are skipped before asking [ReadAuthorizer];
 * - unavailable datasets are filtered by [ReadAuthorizer] as well;
 * - access-governed datasets without `owner`/`space` columns remain visible to owner/space-scoped callers.
 */
class DatasetListingAuthorizationTest {
    private val sales = DatasetName.of(CONTEXT, "sales")
    private val ledger = DatasetName.of(CONTEXT, "ledger")
    private val hidden = DatasetName.of(CONTEXT, "tenant_only")
    private val stale = DatasetName.of(CONTEXT, "stale_report")
    private val governed = DatasetName.of(CONTEXT, "cart_rows")

    private fun ownerDataset(name: DatasetName, unavailable: String? = null): QueryDataset {
        val base = QueryDataset.of(name) {
            tenant("tenant_id")
            owner("owner_id")
            identity("id")
            title(name.name)
            storage(InMemoryDatasetStorage.binding(name.name))
            listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
        }
        return if (unavailable == null) base else base.withUnavailable(unavailable)
    }

    private fun tenantOnlyDataset(name: DatasetName): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("id")
        storage(InMemoryDatasetStorage.binding(name.name))
        listOf("id", "tenant_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun accessGovernedDataset(name: DatasetName): QueryDataset = QueryDataset.of(name) {
        tenant("tenant_id")
        identity("id")
        access(cartType.toString(), "cart_id")
        storage(InMemoryDatasetStorage.binding(name.name))
        listOf("id", "tenant_id", "cart_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun buildNode(
        list: List<QueryDataset>,
        authorizer: ReadAuthorizer,
        storage: InMemoryDatasetStorage = InMemoryDatasetStorage(),
        accessPolicies: List<AccessPolicy<*>> = emptyList(),
        sourceResolver: DatasetAccessSourceResolver = DatasetAccessSourceResolver.FAIL_CLOSED,
        options: WowHttpOptions = WowHttpOptions(),
    ): HttpNode {
        val manifest = queryManifest()
        val access = AccessPolicies.of(
            manifest,
            setOf(CONTEXT),
            accessPolicies,
            { state -> if (state == Cart::class.java) listOf(cartType) else emptyList() },
        )
        val datasets = QueryDatasets(list)
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val hasAccessSources = list.any { it.scope.accessSources.isNotEmpty() }
        val policies = listOf(
            ScopeQueryPolicy(
                ownerships = QueryOwnership.of(manifest),
                restrictions = access.ownerRestrictions(datasets::get),
                access = access,
            ),
        ) + if (access.governed.isEmpty() && !hasAccessSources) {
            emptyList()
        } else {
            listOf(AccessQueryPolicy(access, sourceResolver = sourceResolver))
        }
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = policies,
            authorizer = authorizer,
        )
        return HttpNode(manifest = manifest, options = options) {
            HttpQueries(datasets = gateways, access = access, displayShared = true)
        }
    }

    @Test
    fun `GET wow dataset filters listed datasets through ReadAuthorizer DESCRIBE consistently with single describe`() {
        val asked = CopyOnWriteArrayList<Pair<Caller, ReadAction>>()
        val authorizer = ReadAuthorizer { caller, read ->
            asked += caller to read
            when {
                caller.subject == "alice" && read.ref.dataset == sales -> Authorization.Allowed
                caller.subject == "alice" && read.ref.dataset == stale -> Authorization.Allowed
                else -> Authorization.Denied.of("${caller.subject} cannot describe ${read.ref}")
            }
        }
        val node = buildNode(
            listOf(
                ownerDataset(sales),
                ownerDataset(ledger),
                tenantOnlyDataset(hidden),
                ownerDataset(stale, unavailable = "needs revision"),
            ),
            authorizer,
        )

        val aliceList = node.get("/wow/dataset", "alice")
        aliceList.status.assert().isEqualTo(200)
        aliceList.body!!["datasets"].values().map { it["name"].asString() }.assert()
            .containsExactly(sales.toString(), stale.toString())

        // Invisible dataset (`hidden` lacks `owner_id`) was not even asked of ReadAuthorizer.
        asked.map { it.second }.assert().containsExactly(
            ReadAction.of(QueryModelRef.Dataset(ledger), QueryType.DESCRIBE, QueryEntry.HTTP),
            ReadAction.of(QueryModelRef.Dataset(sales), QueryType.DESCRIBE, QueryEntry.HTTP),
            ReadAction.of(QueryModelRef.Dataset(stale), QueryType.DESCRIBE, QueryEntry.HTTP),
        )

        // Compare caller & ReadAction with single-dataset DESCRIBE under Wow-Scope.
        asked.clear()
        val scopedHeaders = mapOf(WowHeaders.SCOPE to """tenant="acme", owner="bob"""", "X-Admin" to "yes")
        val scopedList = node.get("/wow/dataset", "alice", scopedHeaders)
        scopedList.status.assert().isEqualTo(200)
        val listSalesCall = asked.first { it.second.ref.dataset == sales }

        asked.clear()
        node.get("/wow/dataset/$CONTEXT/sales/query", "alice", scopedHeaders).status.assert().isEqualTo(200)
        val describeSalesCall = asked.single()

        listSalesCall.first.tenantId.assert().isEqualTo(describeSalesCall.first.tenantId)
        listSalesCall.first.scope.assert().isEqualTo(describeSalesCall.first.scope)
        listSalesCall.second.assert().isEqualTo(describeSalesCall.second)

        // Caller denied all datasets receives an empty 200 list rather than 403 or leaked names.
        val bobList = node.get("/wow/dataset", "bob")
        bobList.status.assert().isEqualTo(200)
        bobList.body!!["datasets"].values().assert().isEmpty()
    }

    @Test
    fun `access-governed dataset without owner or space columns is listed, described and queried by scoped callers`() {
        val storage = InMemoryDatasetStorage()
        storage.put(
            "cart_rows",
            listOf(
                WowJson.mapper.createObjectNode()
                    .put("id", "r-1")
                    .put("tenant_id", TENANT)
                    .put("cart_id", "c-1"),
            ),
        )
        storage.putAccess(cartType, TENANT, "c-1", 1, mapOf("owner" to "alice"))
        val policy: AccessPolicy<Cart> = accessPolicy { readWrite { caller -> ownerAndSpace(caller) } }
        val node = buildNode(
            listOf(accessGovernedDataset(governed)),
            ReadAuthorizer.ALLOW_ALL,
            storage = storage,
            accessPolicies = listOf(policy),
        )

        val listed = node.get("/wow/dataset", "alice")
        listed.status.assert().isEqualTo(200)
        listed.body!!["datasets"].values().map { it["name"].asString() }.assert().containsExactly(governed.toString())

        val described = node.get("/wow/dataset/$CONTEXT/cart_rows/query", "alice")
        described.status.assert().isEqualTo(200)

        val queried = node.post(
            "/wow/dataset/$CONTEXT/cart_rows/query",
            """{"kind":"list","filter":{"op":"match-all"}}""",
            "alice",
        )
        queried.status.assert().isEqualTo(200)
        queried.body!!["list"].values().map { it["id"].asString() }.assert().containsExactly("r-1")
    }

    @Test
    fun `bound dataset without an aggregate policy and without owner column is hidden from scoped callers`() {
        val node = buildNode(
            listOf(accessGovernedDataset(governed)),
            ReadAuthorizer.ALLOW_ALL,
            accessPolicies = emptyList(),
        )
        val listed = node.get("/wow/dataset", "alice")
        listed.status.assert().isEqualTo(200)
        listed.body!!["datasets"].values().assert().isEmpty()
        node.get("/wow/dataset/$CONTEXT/cart_rows/query", "alice").status.assert().isEqualTo(404)
    }

    @Test
    fun `GET wow dataset returns 503, 429, and 500 on undecided authorization and failures matching OpenAPI`() {
        var mode = FrameworkCodes.AUTH_UNAVAILABLE
        val authorizer = ReadAuthorizer { _, _ ->
            when (mode) {
                FrameworkCodes.STORAGE_UNAVAILABLE -> throw StorageUnavailableException("storage down for sales")
                FrameworkCodes.QUERY_FAILED -> throw IllegalStateException("unexpected failure for sales")
                else -> Authorization.Denied.of("pdp down for sales", mode)
            }
        }
        val node = buildNode(listOf(ownerDataset(sales)), authorizer)
        val openApi = node.get(WowPaths.OPENAPI, "alice").body!!
        val listResponses = openApi["paths"][WowPaths.DATASETS]["get"]["responses"]

        listOf(
            Triple(FrameworkCodes.AUTH_UNAVAILABLE, 503, "wow.datasets.503"),
            Triple(FrameworkCodes.PEER_UNAVAILABLE, 503, "wow.datasets.503"),
            Triple(FrameworkCodes.STORAGE_UNAVAILABLE, 503, "wow.datasets.503"),
            Triple(FrameworkCodes.REQUEST_RATE_LIMITED, 429, "wow.datasets.429"),
            Triple(FrameworkCodes.QUERY_FAILED, 500, "wow.datasets.500"),
        ).forEach { (code, expectedStatus, component) ->
            mode = code
            val answer = node.get(WowPaths.DATASETS, "alice")
            answer.status.assert().describedAs(code).isEqualTo(expectedStatus)
            answer.body!!["code"].asString().assert().describedAs(code).isEqualTo(code)
            answer.body["detail"].asString().assert().describedAs(code).doesNotContain("sales")
            if (expectedStatus != 500) {
                answer.headers.getFirst("Retry-After").assert().describedAs(code).isNotNull()
            }

            listResponses[expectedStatus.toString()]["\$ref"].asString().assert()
                .isEqualTo("#/components/responses/$component")
            val documented = openApi["components"]["responses"][component]
            documented["x-wow-error-codes"].values().map { it.asString() }.assert().contains(code)
            documented.path("headers").has("Retry-After").assert().isEqualTo(expectedStatus != 500)
        }
    }

    private fun remoteGovernedDataset(): QueryDataset {
        val remoteSource = QueryDatasetAccessSource.of(
            alias = "r",
            aggregate = AggregateType("crm", "customer"),
            role = DatasetAccessSourceRole.PRIMARY,
            mode = DatasetJoinAccessMode.RESTRICT,
            accessColumnPrefix = "__access_r_",
            rawAccessColumn = "__access_r__raw",
            accessRule = null,
            ownership = Ownership.OWNER,
            service = "crm-service",
        )
        return QueryDataset.of(sales) {
            tenant("tenant_id")
            owner("owner_id")
            identity("id")
            accessSource(remoteSource)
            storage(InMemoryDatasetStorage.binding("sales"))
            listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
        }
    }

    private fun documentedCodes(
        openApi: tools.jackson.databind.JsonNode,
        path: String,
        method: String,
        status: String,
    ): List<String> {
        val ref = openApi["paths"][path][method]["responses"][status]["\$ref"]
            .asString().substringAfterLast('/')
        return openApi["components"]["responses"][ref]["x-wow-error-codes"].values().map { it.asString() }
    }

    private fun assertDocumentedFailure(
        openApi: tools.jackson.databind.JsonNode,
        path: String,
        method: String,
        answer: Answer,
        code: String,
        status: Int,
        label: String,
        retryAfter: Boolean = true,
    ) {
        answer.status.assert().describedAs(label).isEqualTo(status)
        answer.body!!["code"].asString().assert().describedAs(label).isEqualTo(code)
        (answer.headers.getFirst("Retry-After") != null).assert().describedAs(label).isEqualTo(retryAfter)
        val listed = documentedCodes(openApi, path, method, status.toString())
        listed.assert().describedAs(label).contains(code)
        listed.count { it == code }.assert().describedAs(label).isEqualTo(1)
    }

    @Test
    fun `remote governed dataset POST and GET descriptor 503 and 429 match OpenAPI with and without filterCodes`() {
        val datasetPath = "/wow/dataset/{context}/{dataset}/query"
        var remoteCode = FrameworkCodes.PEER_UNAVAILABLE
        var describeDeny: String? = null
        val resolver = DatasetAccessSourceResolver { _, _, _ ->
            SourceAccessDecision(false, AccessPredicate.Denied, denyCode = remoteCode, undecided = true)
        }
        val authorizer = ReadAuthorizer { _, read ->
            describeDeny?.takeIf { read.operation == QueryType.DESCRIBE }
                ?.let { Authorization.Denied.of("authorizer failed", it) } ?: Authorization.Allowed
        }
        val failures = listOf(
            FrameworkCodes.PEER_UNAVAILABLE to 503,
            FrameworkCodes.AUTH_UNAVAILABLE to 503,
            FrameworkCodes.REQUEST_RATE_LIMITED to 429,
        )
        listOf(
            emptyList(),
            listOf(FrameworkCodes.REQUEST_RATE_LIMITED, FrameworkCodes.AUTH_UNAVAILABLE),
        ).forEach { filters ->
            val node = buildNode(
                listOf(remoteGovernedDataset()),
                authorizer,
                sourceResolver = resolver,
                options = WowHttpOptions(filterCodes = filters),
            )
            val openApi = node.get(WowPaths.OPENAPI, "alice").body!!
            val queryBody = """{"kind":"list","filter":{"op":"match-all"}}"""
            val uri = "/wow/dataset/$CONTEXT/sales/query"
            describeDeny = null
            failures.forEach { (code, status) ->
                remoteCode = code
                val queried = node.post(uri, queryBody, "alice")
                assertDocumentedFailure(openApi, datasetPath, "post", queried, code, status, "POST $code $filters")
            }
            node.get(uri, "alice").status.assert().isEqualTo(200)
            failures.forEach { (code, status) ->
                describeDeny = code
                val described = node.get(uri, "alice")
                assertDocumentedFailure(openApi, datasetPath, "get", described, code, status, "GET $code $filters")
            }
        }
    }

    @Test
    fun `dataset catalog and descriptor 504 timeout and 429 busy match OpenAPI without filterCodes`() {
        val datasetPath = "/wow/dataset/{context}/{dataset}/query"
        var failure: () -> Throwable = { QueryTimeoutException(Duration.ofSeconds(1)) }
        val node = buildNode(listOf(ownerDataset(sales)), ReadAuthorizer { _, _ -> throw failure() })
        val openApi = node.get(WowPaths.OPENAPI, "alice").body!!

        listOf(
            Triple({ QueryTimeoutException(Duration.ofSeconds(1)) }, FrameworkCodes.QUERY_TIMEOUT, 504 to false),
            Triple({ QueryBusyException("authorizer", 1) }, FrameworkCodes.QUERY_BUSY, 429 to true),
        ).forEach { (supplier, code, statusAndRetry) ->
            failure = supplier
            val (status, retryAfter) = statusAndRetry
            assertDocumentedFailure(
                openApi,
                WowPaths.DATASETS,
                "get",
                node.get(WowPaths.DATASETS, "alice"),
                code,
                status,
                "catalog $code",
                retryAfter,
            )
            assertDocumentedFailure(
                openApi,
                datasetPath,
                "get",
                node.get("/wow/dataset/$CONTEXT/sales/query", "alice"),
                code,
                status,
                "descriptor $code",
                retryAfter,
            )
        }
    }

    @Test
    fun `aggregate model query and descriptor undecided ReadAuthorizer failures match OpenAPI without filterCodes`() {
        val modelPath = "/$CONTEXT/cart/snapshot/query"
        var denyCode = FrameworkCodes.AUTH_UNAVAILABLE
        val authorizer = ReadAuthorizer { _, _ -> Authorization.Denied.of("authorizer failed", denyCode) }
        val snapshots = InMemoryQueryStorage()
        val manifest = queryManifest()
        val node = HttpNode(manifest = manifest, options = WowHttpOptions(filterCodes = emptyList())) {
            HttpQueries(
                snapshots = listOf(cartSnapshots(snapshots, manifest = manifest, authorizer = authorizer)),
                displayShared = true,
            )
        }
        val openApi = node.get(WowPaths.OPENAPI, "alice").body!!

        listOf(
            FrameworkCodes.AUTH_UNAVAILABLE to 503,
            FrameworkCodes.PEER_UNAVAILABLE to 503,
            FrameworkCodes.REQUEST_RATE_LIMITED to 429,
        ).forEach { (code, status) ->
            denyCode = code
            val queried = node.post(modelPath, """{"kind":"list","filter":{"op":"match-all"}}""", "alice")
            assertDocumentedFailure(openApi, modelPath, "post", queried, code, status, "model POST $code")
            val described = node.get(modelPath, "alice")
            assertDocumentedFailure(openApi, modelPath, "get", described, code, status, "model GET $code")
        }
    }

    @Test
    fun `state and trace ReadAuthorizer timeout and execution failures match OpenAPI`() {
        var failure: () -> Throwable = { QueryTimeoutException(Duration.ofSeconds(1)) }
        val manifest = queryManifest()
        val engine = QueryEngine.Builder(manifest)
            .snapshots(InMemoryQueryStorage())
            .readAuthorizers(listOf(ReadAuthorizer { _, _ -> throw failure() }))
            .build()
        val node = HttpNode(manifest = manifest, options = WowHttpOptions(filterCodes = emptyList())) {
            HttpQueries.of(engine, displayShared = true)
        }
        val openApi = node.get(WowPaths.OPENAPI, "alice").body!!

        listOf(
            Triple({ QueryTimeoutException(Duration.ofSeconds(1)) }, FrameworkCodes.QUERY_TIMEOUT, 504),
            Triple({ QueryExecutionException("authorizer query failed") }, FrameworkCodes.QUERY_FAILED, 500),
        ).forEach { (supplier, code, status) ->
            failure = supplier
            listOf("/$CONTEXT/cart/{id}/state", "/$CONTEXT/cart/{id}/state/trace").forEach { template ->
                val answer = node.get(template.replace("{id}", "c-1"), "alice")
                assertDocumentedFailure(openApi, template, "get", answer, code, status, "$template $code", false)
            }
        }
    }

    @Test
    fun `descriptors answer malformed caller denial as 400 matching OpenAPI while catalog omits datasets`() {
        val datasetPath = "/wow/dataset/{context}/{dataset}/query"
        var mode = "deny"
        val authorizer = ReadAuthorizer { _, _ ->
            if (mode == "throw") {
                error("unexpected catalog failure")
            } else {
                Authorization.Denied.of("missing application", FrameworkCodes.QUERY_MALFORMED)
            }
        }
        val manifest = queryManifest()
        val engine = QueryEngine.Builder(manifest)
            .snapshots(InMemoryQueryStorage())
            .readAuthorizers(listOf(authorizer))
            .build()
        val modelNode = HttpNode(manifest = manifest, options = WowHttpOptions(filterCodes = emptyList())) { log ->
            HttpQueries(
                snapshots = listOf(cartSnapshots(InMemoryQueryStorage(), manifest = manifest, authorizer = authorizer)),
                events = listOf(cartEvents(log, manifest = manifest, authorizer = authorizer)),
                reads = engine.reads,
                displayShared = true,
            )
        }
        val modelApi = modelNode.get(WowPaths.OPENAPI, "alice").body!!
        listOf("/$CONTEXT/cart/snapshot/query", "/$CONTEXT/cart/events/query").forEach { path ->
            val answer = modelNode.get(path, "alice")
            assertDocumentedFailure(modelApi, path, "get", answer, FrameworkCodes.QUERY_MALFORMED, 400, path, false)
        }

        val datasetNode = buildNode(listOf(ownerDataset(sales)), authorizer)
        val datasetApi = datasetNode.get(WowPaths.OPENAPI, "alice").body!!
        val described = datasetNode.get("/wow/dataset/$CONTEXT/sales/query", "alice")
        assertDocumentedFailure(
            datasetApi,
            datasetPath,
            "get",
            described,
            FrameworkCodes.QUERY_MALFORMED,
            400,
            "ds",
            false,
        )

        // Catalog omits datasets on decided QUERY_MALFORMED and never lists QUERY_MALFORMED at 400; throws yield 500.
        val listed = datasetNode.get(WowPaths.DATASETS, "alice")
        listed.status.assert().isEqualTo(200)
        listed.body!!["datasets"].values().assert().isEmpty()
        documentedCodes(datasetApi, WowPaths.DATASETS, "get", "400").assert()
            .doesNotContain(FrameworkCodes.QUERY_MALFORMED)
        mode = "throw"
        val failed = datasetNode.get(WowPaths.DATASETS, "alice")
        assertDocumentedFailure(
            datasetApi,
            WowPaths.DATASETS,
            "get",
            failed,
            FrameworkCodes.QUERY_FAILED,
            500,
            "cat",
            false,
        )
    }
}
