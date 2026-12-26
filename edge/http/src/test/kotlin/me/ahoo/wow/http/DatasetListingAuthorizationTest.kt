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
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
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
        val policies = listOf(
            ScopeQueryPolicy(
                ownerships = QueryOwnership.of(manifest),
                restrictions = access.ownerRestrictions(datasets::get),
                access = access,
            ),
        ) + if (access.governed.isEmpty()) emptyList() else listOf(AccessQueryPolicy(access))
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = policies,
            authorizer = authorizer,
        )
        return HttpNode(manifest = manifest) {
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
}
