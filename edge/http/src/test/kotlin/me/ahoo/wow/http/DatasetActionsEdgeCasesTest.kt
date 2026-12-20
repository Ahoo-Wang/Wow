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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.DatasetActionCall
import me.ahoo.wow.http.query.DatasetActionTarget
import me.ahoo.wow.http.query.DatasetActionsProvider
import me.ahoo.wow.http.query.DatasetCommandInput
import me.ahoo.wow.http.query.DatasetReferenceActions
import me.ahoo.wow.http.query.DatasetReferenceCommand
import me.ahoo.wow.http.query.DatasetReferenceField
import me.ahoo.wow.http.query.DatasetStatePreview
import me.ahoo.wow.http.query.DatasetStatePreviewCall
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders

/** Edge-case, validation, authorization, and resilience tests for generic dataset row actions and state preview. */
class DatasetActionsEdgeCasesTest {
    private val ordersName = AggregateType(CONTEXT, "orders")
    private val plainName = AggregateType(CONTEXT, "plain")

    private fun ordersDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(ordersName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("orders", emptyList()))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
        field("order_id") {
            types(QueryValueType.STRING)
            reference(CONTEXT, "order")
        }
    }

    private fun plainDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(plainName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("plain", emptyList()))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun buildNode(
        list: List<QueryDataset>,
        storage: InMemoryDatasetStorage,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
        provider: DatasetActionsProvider,
    ): HttpNode {
        val datasets = QueryDatasets(list)
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(datasets, catalog, storage, authorizer = authorizer)
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = gateways, displayShared = true, datasetActions = provider)
        }
    }

    @Test
    fun `actions endpoints reject unknown datasets, non-reference datasets, invalid segments, and unauthorized callers`() {
        val storage = InMemoryDatasetStorage()
        val provider = DatasetActionsProvider.ofManifests(
            manifests = { _, _ -> null },
            sendCommand = { _, _ -> error("not called") },
        )
        val authorizer = ReadAuthorizer { caller, _ ->
            if (caller.subject == "allowed") Authorization.Allowed else Authorization.Denied.of("nope")
        }
        val node = buildNode(listOf(ordersDataset(storage), plainDataset(storage)), storage, authorizer, provider)

        node.get("/wow/dataset/$CONTEXT/missing/actions", user = "allowed").status.assert().isEqualTo(404)
        node.get("/wow/dataset/$CONTEXT/plain/actions", user = "allowed").status.assert().isEqualTo(404)
        node.get("/wow/dataset/%20/orders/actions", user = "allowed").status.assert().isEqualTo(404)
        node.get("/wow/dataset/%20/orders/actions/order_id/state?id=1", user = "allowed").status.assert().isEqualTo(404)
        node.post("/wow/dataset/%20/orders/actions/order_id/Cancel", """{"target":{"id":"1"}}""", user = "allowed")
            .status.assert().isEqualTo(404)

        node.get("/wow/dataset/$CONTEXT/orders/actions", user = "denied").status.assert().isEqualTo(403)
        node.post("/wow/dataset/$CONTEXT/orders/actions/order_id/Cancel", """{"target":{"id":"1"}}""", user = "denied")
            .status.assert().isEqualTo(403)
        node.get("/wow/dataset/$CONTEXT/orders/actions/order_id/state?id=1", user = "denied")
            .status.assert().isEqualTo(403)
    }

    @Test
    fun `POST action validates malformed JSON, non-object bodies, unknown keys, target fields, and body shape`() {
        val storage = InMemoryDatasetStorage()
        val provider = DatasetActionsProvider.ofManifests(
            manifests = { _, _ -> null },
            sendCommand = { _, _ -> error("not called") },
        )
        val node = buildNode(listOf(ordersDataset(storage)), storage, provider = provider)
        val url = "/wow/dataset/$CONTEXT/orders/actions/order_id/Cancel"

        listOf(
            "",
            "{bad-json",
            "[]",
            """{"target":{"id":"1"},"extra":true}""",
            """{"body":{}}""",
            """{"target":{"id":"1","extra":1}}""",
            """{"target":{"id":"1","tenantId":""}}""",
            """{"target":{"id":"1","tenantId":123}}""",
            """{"target":{"id":"1"},"body":"not-an-object"}""",
        ).forEach { payload ->
            val answer = node.post(url, payload)
            answer.status.assert().isEqualTo(400)
            answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
        // All but the last two: this body may hold a long number, and a property given twice.
        NOT_JSON.entries.take(NOT_JSON.size - 2).forEach { (payload, detail) ->
            node.post(url, payload).body!!["detail"].asString().assert().describedAs(payload)
                .isEqualTo("Dataset row action body $detail")
        }
        // Blank optional headers are normalized to null and missing manifest answers 400 wow.command.unhandled.
        val missingManifest = node.post(
            url,
            """{"target":{"id":"1","tenantId":null}}""",
            headers = mapOf(
                WowHeaders.REQUEST_ID to "  ",
                WowHeaders.WAIT to " ",
                WowHeaders.WAIT_TIMEOUT to " ",
                HttpHeaders.IF_MATCH to " ",
            ),
        )
        missingManifest.status.assert().isEqualTo(400)
        missingManifest.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `GET state preview validates query params and supports notModified, quoted ETag, and unversioned responses`() {
        val storage = InMemoryDatasetStorage()
        val provider = DatasetActionsProvider.ofManifests(
            manifests = { _, _ -> null },
            sendCommand = { _, _ -> error("not called") },
            statePreviewEnabled = { true },
            readAggregateState = { _, call ->
                when (call.target.id) {
                    "not-mod" -> DatasetStatePreview.notModified("\"v2\"")
                    "untagged" -> DatasetStatePreview.ok("""{"aggregateId":"untagged"}""".toByteArray())
                    else -> DatasetStatePreview.ok("""{"aggregateId":"weak"}""".toByteArray(), "W/\"v1\"")
                }
            },
        )
        val node = buildNode(listOf(ordersDataset(storage)), storage, provider = provider)
        val base = "/wow/dataset/$CONTEXT/orders/actions/order_id/state"

        node.get("$base?id=").status.assert().isEqualTo(400)
        node.get("$base?id=1&id=2").status.assert().isEqualTo(400)
        node.get("$base?id=1&tenantId=").status.assert().isEqualTo(400)
        node.get("$base?id=1&tenantId=a&tenantId=b").status.assert().isEqualTo(400)

        val notMod = node.get("$base?id=not-mod", headers = mapOf(HttpHeaders.IF_NONE_MATCH to " "))
        notMod.status.assert().isEqualTo(304)
        notMod.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo("\"v2\"")

        val untagged = node.get("$base?id=untagged")
        untagged.status.assert().isEqualTo(200)
        untagged.headers.getFirst(HttpHeaders.ETAG).assert().isNull()

        val weak = node.get("$base?id=weak")
        weak.status.assert().isEqualTo(200)
        weak.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo("W/\"v1\"")
        node.get("$base?id=weak", headers = mapOf(HttpHeaders.IF_NONE_MATCH to "W/\"v1\""))
            .status.assert().isEqualTo(304)
    }

    private fun mixedManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(schema = "#/$DEFS/OrderState"),
                        commands = listOf(
                            CommandManifest(name = "NonRef", schema = "inline"),
                            CommandManifest(name = "MissingDef", schema = "#/$DEFS/Missing"),
                            CommandManifest(name = "NonObject", schema = "#/$DEFS/StringSchema"),
                            CommandManifest(name = "Nested", schema = "#/$DEFS/NestedCmd"),
                            CommandManifest(name = "BadProp", schema = "#/$DEFS/BadPropCmd"),
                            CommandManifest(name = "MultiType", schema = "#/$DEFS/MultiTypeCmd"),
                            CommandManifest(
                                name = "EmptyProps",
                                schema = "#/$DEFS/EmptyPropsCmd",
                                creation = Creation.NONE,
                            ),
                            CommandManifest(name = "FlagCmd", schema = "#/$DEFS/FlagCmd", creation = Creation.NONE),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "StringSchema" to mapOf("type" to "string"),
            "NestedCmd" to mapOf("type" to "object", "properties" to mapOf("nested" to mapOf("type" to "object"))),
            "BadPropCmd" to mapOf("type" to "object", "properties" to mapOf("bad" to "not-a-map")),
            "MultiTypeCmd" to mapOf(
                "type" to "object",
                "properties" to mapOf("x" to mapOf("type" to listOf("string", "integer"))),
            ),
            "EmptyPropsCmd" to mapOf("type" to "object"),
            "FlagCmd" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "enabled" to mapOf("type" to "boolean"),
                    "ratio" to mapOf("type" to "number", "enum" to listOf(1, 2)),
                ),
            ),
        ),
    )

    @Test
    fun `manifest provider tolerates manifest failures and filters non-flat or malformed command schemas`() {
        val storage = InMemoryDatasetStorage()
        val filteredNode = buildNode(
            listOf(ordersDataset(storage)),
            storage,
            provider = DatasetActionsProvider.ofManifests(
                manifests = { _, _ -> mixedManifest() },
                sendCommand = { _, _ -> error("not called") },
            ),
        )
        val listed = filteredNode.get("/wow/dataset/$CONTEXT/orders/actions")
        listed.status.assert().isEqualTo(200)
        listed.body!!["fields"][0]["commands"].toList().map { it["name"].asString() }
            .assert().isEqualTo(listOf("EmptyProps", "FlagCmd"))

        val failingNode = buildNode(
            listOf(ordersDataset(storage)),
            storage,
            provider = DatasetActionsProvider.ofManifests(
                manifests = { _, _ -> throw IllegalStateException("peer down") },
                sendCommand = { _, _ -> error("not called") },
            ),
        )
        val degraded = failingNode.get("/wow/dataset/$CONTEXT/orders/actions")
        degraded.status.assert().isEqualTo(200)
        degraded.body!!["fields"][0]["commands"].size().assert().isEqualTo(0)
    }

    @Test
    fun `row action DTOs enforce invariants, equals, hashCode, toString, and default readState`() = runTest {
        assertThrows<IllegalArgumentException> { DatasetCommandInput.of(" ", "string", true) }
        assertThrows<IllegalArgumentException> { DatasetCommandInput.of("a", " ", true) }
        assertThrows<IllegalArgumentException> { DatasetReferenceCommand.of(" ", emptyList()) }
        assertThrows<IllegalArgumentException> { DatasetReferenceField.of(" ", CONTEXT, "order", emptyList()) }
        assertThrows<IllegalArgumentException> { DatasetReferenceField.of("f", " ", "order", emptyList()) }
        assertThrows<IllegalArgumentException> { DatasetReferenceField.of("f", CONTEXT, " ", emptyList()) }
        assertThrows<IllegalArgumentException> { DatasetReferenceActions.of(" ", emptyList()) }
        assertThrows<IllegalArgumentException> { DatasetActionTarget.of(" ") }
        assertThrows<IllegalArgumentException> { DatasetActionTarget.of("id", " ") }

        val input = DatasetCommandInput.of("a", "string", true)
        input.hashCode().assert().isEqualTo(DatasetCommandInput.of("a", "string", true).hashCode())
        input.toString().assert().contains("DatasetCommandInput")
        input.equals("other").assert().isFalse()
        input.equals(DatasetCommandInput.of("b", "string", true)).assert().isFalse()

        val cmd = DatasetReferenceCommand.of("Run", listOf(input))
        cmd.hashCode().assert().isEqualTo(DatasetReferenceCommand.of("Run", listOf(input)).hashCode())
        cmd.toString().assert().contains("DatasetReferenceCommand")
        cmd.equals("other").assert().isFalse()

        val field = DatasetReferenceField.of("f", CONTEXT, "order", listOf(cmd))
        field.hashCode().assert().isEqualTo(DatasetReferenceField.of("f", CONTEXT, "order", listOf(cmd)).hashCode())
        field.toString().assert().contains("DatasetReferenceField")
        field.equals("other").assert().isFalse()

        val actions = DatasetReferenceActions.of("$CONTEXT.orders", listOf(field))
        actions.hashCode().assert().isEqualTo(DatasetReferenceActions.of("$CONTEXT.orders", listOf(field)).hashCode())
        actions.toString().assert().contains("DatasetReferenceActions")
        actions.equals("other").assert().isFalse()

        val target = DatasetActionTarget.of("1", "t1")
        target.hashCode().assert().isEqualTo(DatasetActionTarget.of("1", "t1").hashCode())
        target.toString().assert().contains("DatasetActionTarget")
        target.equals("other").assert().isFalse()
        target.equals(DatasetActionTarget.of("2", "t1")).assert().isFalse()

        val minimal = object : DatasetActionsProvider {
            override fun hasActions(dataset: QueryDataset): Boolean = false
            override suspend fun actionsOf(dataset: QueryDataset, caller: Caller?): DatasetReferenceActions? = null
            override suspend fun send(call: DatasetActionCall): CommandResult = error("unused")
        }
        val storage = InMemoryDatasetStorage()
        minimal.readState(DatasetStatePreviewCall(null, ordersDataset(storage), "order_id", target)).assert().isNull()
    }

    private companion object {
        const val DEFS = "\$defs"
    }
}
