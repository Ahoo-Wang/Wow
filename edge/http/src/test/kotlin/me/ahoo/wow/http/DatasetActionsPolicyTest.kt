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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.http.query.DatasetActionCall
import me.ahoo.wow.http.query.DatasetActionsProvider
import me.ahoo.wow.http.query.DatasetReferenceActions
import me.ahoo.wow.http.query.DatasetReferenceField
import me.ahoo.wow.http.query.DatasetStatePreview
import me.ahoo.wow.http.query.DatasetStatePreviewCall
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
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders

/** The row actions of a dataset name no column its policy denies the caller, whatever the provider lists or serves. */
class DatasetActionsPolicyTest {
    private val name = AggregateType(CONTEXT, "orders")
    private val storage = InMemoryDatasetStorage()
    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("orders", emptyList()))
        listOf("id", "tenant_id", "owner_id", "order_tenant").forEach { field(it) { types(QueryValueType.STRING) } }
        field("order_id") {
            types(QueryValueType.STRING)
            reference(CONTEXT, "order", tenantField = "order_tenant")
        }
        field("payment") {
            listOf("id", "tenant").forEach { property(it) { types(QueryValueType.STRING) } }
        }
    }

    /** A provider of the host's own: it serves every field it is asked about. */
    private val ownProvider = object : DatasetActionsProvider {
        override fun hasActions(dataset: QueryDataset): Boolean = true

        override suspend fun actionsOf(dataset: QueryDataset, caller: Caller?) = DatasetReferenceActions.of(
            dataset.name.toString(),
            listOf(
                DatasetReferenceField.of("order_id", CONTEXT, "order", emptyList(), "Order", "order_tenant", true),
                DatasetReferenceField.of("payment.id", CONTEXT, "payment", emptyList(), "Payment", "tenant"),
            ),
        )

        override suspend fun send(call: DatasetActionCall): CommandResult = error("sent on ${call.field}")

        override suspend fun readState(call: DatasetStatePreviewCall): DatasetStatePreview =
            DatasetStatePreview.ok("""{"field":"${call.field}"}""".toByteArray(), "v1")
    }

    private fun node(
        vararg actions: Pair<String, ColumnAction>,
        provider: DatasetActionsProvider = ownProvider,
    ): HttpNode {
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val policy = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(columnActions = actions.toMap()) }
        val gateways = DatasetQueryGateways.of(datasets, catalog, storage, policyResolver = policy)
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = gateways, displayShared = true, datasetActions = provider)
        }
    }

    private fun HttpNode.listed(): Map<String, String?> {
        val answer = get(ACTIONS)
        answer.status.assert().isEqualTo(200)
        return answer.body!!["fields"].toList().associate { it["field"].asString() to it["tenantField"]?.asString() }
    }

    @Test
    fun `the list names no column the caller is denied`() {
        val whole = mapOf("order_id" to "order_tenant", "payment.id" to "tenant")
        node().listed().assert().isEqualTo(whole)
        // What is shown masked or empty is named by the descriptor too.
        node("order_id" to ColumnAction.MASK, "payment" to ColumnAction.REDACT).listed().assert().isEqualTo(whole)
        node("order_id" to ColumnAction.DENY).listed().assert().isEqualTo(mapOf("payment.id" to "tenant"))
        node("payment" to ColumnAction.DENY).listed().assert().isEqualTo(mapOf("order_id" to "order_tenant"))
        node("order_tenant" to ColumnAction.DENY, "payment.tenant" to ColumnAction.DENY).listed().assert()
            .isEqualTo(mapOf("order_id" to null, "payment.id" to null))
        node("order_id" to ColumnAction.DENY, "payment.id" to ColumnAction.DENY).listed().assert().isEmpty()
    }

    @Test
    fun `lists that differ have versions that differ`() {
        val whole = node().get(ACTIONS).headers.getFirst(HttpHeaders.ETAG)!!
        val denied = node("order_id" to ColumnAction.DENY)
        denied.get(ACTIONS, headers = mapOf(HttpHeaders.IF_NONE_MATCH to whole)).status.assert().isEqualTo(200)
        node().get(ACTIONS, headers = mapOf(HttpHeaders.IF_NONE_MATCH to whole)).status.assert().isEqualTo(304)
    }

    /** Of the provider Wow builds, so that the answers compared are those a column that is no reference gets. */
    @Test
    fun `a denied column answers as one that is no reference, to a command and to a state read`() {
        val manifests = DatasetActionsProvider.ofManifests(
            manifests = { _, _ -> null },
            sendCommand = { _, _ -> error("not called") },
            statePreviewEnabled = { true },
            readAggregateState = { _, _ -> DatasetStatePreview.ok("{}".toByteArray()) },
        )
        fun HttpNode.answers(field: String) = listOf(
            post("$ACTIONS/$field/Cancel", """{"target":{"id":"1"}}"""),
            get("$ACTIONS/$field/state?id=1"),
        ).map { "${it.status} ${it.body}".replace(field, "{field}") }
        val denied = node("order_id" to ColumnAction.DENY, provider = manifests)
        denied.answers("order_id").assert().isEqualTo(denied.answers("tenant_id"))
        denied.answers("order_id").map { it.substringBefore(' ') }.assert().containsExactly("404", "404")

        node("order_id" to ColumnAction.DENY).answers("order_id").assert().isEqualTo(denied.answers("order_id"))
        node("order_id" to ColumnAction.MASK).get("$ACTIONS/order_id/state?id=1").status.assert().isEqualTo(200)
    }

    private companion object {
        const val ACTIONS = "/wow/dataset/$CONTEXT/orders/actions"
    }
}
