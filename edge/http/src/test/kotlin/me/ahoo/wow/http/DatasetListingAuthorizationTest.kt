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
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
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
    fun `GET wow dataset returns 503 and 429 on undecided authorization and storage outages matching OpenAPI`() {
        var mode = FrameworkCodes.AUTH_UNAVAILABLE
        val authorizer = ReadAuthorizer { _, _ ->
            when (mode) {
                FrameworkCodes.STORAGE_UNAVAILABLE -> throw StorageUnavailableException("storage down for sales")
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
        ).forEach { (code, expectedStatus, component) ->
            mode = code
            val answer = node.get(WowPaths.DATASETS, "alice")
            answer.status.assert().describedAs(code).isEqualTo(expectedStatus)
            answer.body!!["code"].asString().assert().describedAs(code).isEqualTo(code)
            answer.body["detail"].asString().assert().describedAs(code).doesNotContain("sales")
            answer.headers.getFirst("Retry-After").assert().describedAs(code).isNotNull()

            listResponses[expectedStatus.toString()]["\$ref"].asString().assert()
                .isEqualTo("#/components/responses/$component")
            val documented = openApi["components"]["responses"][component]
            documented["x-wow-error-codes"].values().map { it.asString() }.assert().contains(code)
            documented["headers"].has("Retry-After").assert().isTrue()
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

    @Test
    fun `remote governed dataset POST 503s and GET descriptor attribution match OpenAPI with and without filterCodes`() {
        var remoteCode = FrameworkCodes.PEER_UNAVAILABLE
        val resolver = DatasetAccessSourceResolver { _, _, _ ->
            SourceAccessDecision(false, AccessPredicate.Denied, denyCode = remoteCode, undecided = true)
        }
        val queryPath = "/wow/dataset/{context}/{dataset}/query"

        listOf(
            emptyList(),
            listOf(FrameworkCodes.REQUEST_RATE_LIMITED, FrameworkCodes.AUTH_UNAVAILABLE),
        ).forEach { filters ->
            val node = buildNode(
                listOf(remoteGovernedDataset()),
                ReadAuthorizer.ALLOW_ALL,
                sourceResolver = resolver,
                options = WowHttpOptions(filterCodes = filters),
            )
            val openApi = node.get(WowPaths.OPENAPI, "alice").body!!
            val post503Ref = openApi["paths"][queryPath]["post"]["responses"]["503"]["\$ref"].asString()
                .substringAfterLast('/')
            val post503Codes = openApi["components"]["responses"][post503Ref]["x-wow-error-codes"]
                .values().map { it.asString() }
            val get503Ref = openApi["paths"][queryPath]["get"]["responses"]["503"]["\$ref"].asString()
                .substringAfterLast('/')
            val get503Codes = openApi["components"]["responses"][get503Ref]["x-wow-error-codes"]
                .values().map { it.asString() }

            listOf(FrameworkCodes.PEER_UNAVAILABLE, FrameworkCodes.AUTH_UNAVAILABLE).forEach { code ->
                remoteCode = code
                val queried = node.post(
                    "/wow/dataset/$CONTEXT/sales/query",
                    """{"kind":"list","filter":{"op":"match-all"}}""",
                    "alice",
                )
                queried.status.assert().describedAs("$code filters=$filters").isEqualTo(503)
                queried.body!!["code"].asString().assert().isEqualTo(code)
                queried.headers.getFirst("Retry-After").assert().isNotNull()
                post503Codes.assert().describedAs("filters=$filters").contains(code)
                post503Codes.count { it == code }.assert().describedAs("$code filters=$filters").isEqualTo(1)
            }

            node.get("/wow/dataset/$CONTEXT/sales/query", "alice").status.assert().isEqualTo(200)
            get503Codes.assert().describedAs("filters=$filters").doesNotContain(FrameworkCodes.PEER_UNAVAILABLE)
            (FrameworkCodes.AUTH_UNAVAILABLE in get503Codes).assert().describedAs("filters=$filters")
                .isEqualTo(FrameworkCodes.AUTH_UNAVAILABLE in filters)
        }
    }
}
