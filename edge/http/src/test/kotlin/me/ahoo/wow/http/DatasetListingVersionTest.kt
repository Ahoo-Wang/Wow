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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * A dataset listing (`GET /wow/dataset`, on the public and the peer-read port) gives each dataset the version of the
 * descriptor its caller's own describe answers, its `ETag` (#10252): under a policy that rewrites the descriptor, the
 * policy's version, never the unrestricted one.
 */
class DatasetListingVersionTest {
    private val storage = InMemoryDatasetStorage()
    private val dataset = QueryDataset.of(AggregateType(CONTEXT, "orders")) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("orders", emptyList()))
        listOf("id", "tenant_id", "owner_id", "region", "amount").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun node(decision: DatasetPolicyDecision?): HttpNode {
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val policy = decision?.let { DatasetPolicyResolver { _, _, _ -> it } } ?: DatasetPolicyResolver.ALLOW_ALL
        val gateways = DatasetQueryGateways.of(datasets, catalog, storage, policyResolver = policy)
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = gateways, displayShared = true)
        }
    }

    /** The describe's `ETag`, without its quotes. */
    private fun HttpNode.described(): String {
        val answer = get("/wow/dataset/$CONTEXT/orders/query")
        answer.status.assert().isEqualTo(200)
        return answer.headers.eTag!!.removeSurrounding("\"")
    }

    private fun HttpNode.listed(): String {
        val answer = get("/wow/dataset")
        answer.status.assert().isEqualTo(200)
        return answer.body!!["datasets"].single()["version"].asString()
    }

    private fun HttpNode.peerListed(): String {
        val routes = peerReadRoutes(
            manifest,
            gateway,
            DeclaredServices.resolver(TENANT),
            httpQueries,
            reads,
            permits = CallPermits(services = emptyMap(), reads = mapOf("bff" to listOf("$CONTEXT.orders"))),
        )
        val call = CallHeaders.format(
            CallContext.of(
                commandId = "req-1",
                tenantId = TENANT,
                scope = Scope.NONE,
                causation = Causation("req-1", "req-1"),
                operator = Operator("alice", TENANT),
            ),
        )
        val body = WebTestClient.bindToRouterFunction(routes).build().get().uri("/wow/dataset")
            .header(WowHeaders.SERVICE, "bff")
            .header(WowHeaders.CALL, call)
            .accept(MediaType.APPLICATION_JSON)
            .exchange()
            .expectStatus().isOk
            .expectBody()
            .returnResult()
            .responseBody!!
        return WowJson.mapper.readTree(body)["datasets"].single()["version"].asString()
    }

    @Test
    fun `each listing gives the version the caller's describe answers`() {
        val decisions = listOf(
            null,
            DatasetPolicyDecision.of(columnActions = mapOf("amount" to ColumnAction.MASK)),
            DatasetPolicyDecision.of(columnActions = mapOf("region" to ColumnAction.DENY)),
            DatasetPolicyDecision.of(minGroupCount = 5),
        )
        val described = decisions.map { decision ->
            val node = node(decision)
            val version = node.described()
            node.listed().assert().describedAs("public listing under $decision").isEqualTo(version)
            node.peerListed().assert().describedAs("peer listing under $decision").isEqualTo(version)
            version
        }
        // Each policy's descriptor has a version of its own, so the rows above compare different versions.
        described.toSet().assert().hasSize(decisions.size)
    }

    @Test
    fun `a listed version answers 304 to the caller's describe`() {
        val node = node(DatasetPolicyDecision.of(columnActions = mapOf("amount" to ColumnAction.MASK)))
        val listed = node.listed()
        node.get("/wow/dataset/$CONTEXT/orders/query", headers = mapOf(HttpHeaders.IF_NONE_MATCH to "\"$listed\""))
            .status.assert().isEqualTo(304)
    }
}
