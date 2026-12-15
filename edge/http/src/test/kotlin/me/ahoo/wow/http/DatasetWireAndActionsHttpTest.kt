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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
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
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import java.util.concurrent.atomic.AtomicReference

/**
 * HTTP contract tests for S2-D1b:
 * - Contract 1: `GET /wow/dataset?tag=` filtering, `ETag`/`If-None-Match` 304, `Cache-Control: private, no-cache`,
 *   and `DatasetEntry` (`description`, `version`, `tags`, `actionsPath`).
 * - Contract 2: `GET /wow/dataset/{context}/{dataset}/query` `ETag`/304, top-level `metrics`/`access`, 403-before-409.
 * - Contract 3: generic multi-aggregate row actions (`GET {actionsPath}`, `POST {actionsPath}/{field}/{command}`,
 *   `GET {actionsPath}/{field}/state`).
 */
class DatasetWireAndActionsHttpTest {
    private val ordersName = AggregateType(CONTEXT, "orders")
    private val plainName = AggregateType(CONTEXT, "plain")
    private val staleName = AggregateType(CONTEXT, "stale")
    private val orderType = AggregateType(CONTEXT, "order")

    private fun ordersDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(ordersName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        title("Orders")
        description("Wide order rows")
        tags("finance", "orders")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("orders", emptyList()))
        field("id") { types(QueryValueType.STRING) }
        field("tenant_id") { types(QueryValueType.STRING) }
        field("owner_id") { types(QueryValueType.STRING) }
        field("order_tenant_id") { types(QueryValueType.STRING) }
        field("order_id") {
            title("Order")
            types(QueryValueType.STRING)
            reference(CONTEXT, "order", tenantField = "order_tenant_id")
        }
        field("phone") { types(QueryValueType.STRING) }
        sensitive("phone", SensitivityLevel.DISPLAY)
        fieldGroup("order_id", "order")
        metric(SemanticMetricDescriptor.of("total_orders", AggregationMetric.Count("total_orders")))
    }

    private fun plainDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(plainName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        title("Plain")
        tags("ops")
        lineage(QueryDatasetLineage.NONE)
        storage(storage.put("plain", emptyList()))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    private fun staleDataset(storage: InMemoryDatasetStorage): QueryDataset = QueryDataset.of(staleName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        tags("finance")
        storage(storage.put("stale", emptyList()))
        listOf("id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
    }.withUnavailable("needs revision")

    private fun actionManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(schema = "#/$DEFS/OrderState"),
                        commands = listOf(
                            CommandManifest(
                                name = "CancelOrder",
                                schema = "#/$DEFS/CancelOrder",
                                description = "Cancel an order",
                                creation = Creation.NONE,
                            ),
                            CommandManifest(
                                name = "CreateOrder",
                                schema = "#/$DEFS/CancelOrder",
                                creation = Creation.REQUIRED,
                            ),
                            CommandManifest(
                                name = "ForceCloseOrder",
                                schema = "#/$DEFS/CancelOrder",
                                internal = true,
                            ),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "CancelOrder" to mapOf(
                "type" to "object",
                "required" to listOf("reason", "refundCents"),
                "properties" to mapOf(
                    "reason" to mapOf(
                        "type" to "string",
                        "description" to "Cancellation reason",
                        "enum" to listOf("DUP", "REQ"),
                    ),
                    "refundCents" to mapOf("type" to "integer", "format" to "int64"),
                    "note" to mapOf("type" to listOf("string", "null")),
                    "computed" to mapOf("type" to "string", "readOnly" to true),
                ),
            ),
        ),
    )

    private fun buildNode(
        list: List<QueryDataset>,
        storage: InMemoryDatasetStorage,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
        actionsProvider: DatasetActionsProvider? = null,
    ): HttpNode {
        val datasets = QueryDatasets(list)
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(datasets, catalog, storage, authorizer = authorizer)
        return HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = gateways, displayShared = true, datasetActions = actionsProvider)
        }
    }

    private fun actionsFixture(
        capturedCall: AtomicReference<DatasetActionCall> = AtomicReference(),
        capturedState: AtomicReference<DatasetStatePreviewCall> = AtomicReference(),
        statePreview: Boolean = true,
    ): Pair<HttpNode, DatasetActionsProvider> {
        val storage = InMemoryDatasetStorage()
        val provider = DatasetActionsProvider.ofManifests(
            manifests = { ctx, _ -> if (ctx == CONTEXT) actionManifest() else null },
            sendCommand = { type, call ->
                capturedCall.set(call)
                if (call.target.id == "o-conflict") {
                    throw WowProblemException(
                        "order.already-cancelled",
                        409,
                        RetryAdvice.NONE,
                        null,
                        "Already cancelled."
                    )
                }
                CommandResult(
                    commandId = "cmd-1",
                    requestId = call.requestId ?: "req-1",
                    correlationId = "corr-1",
                    ref = AggregateRef(type, call.target.tenantId ?: call.caller?.tenantId ?: "t1", call.target.id),
                    hop = Hop(Stage.COMMITTED),
                    function = FunctionInfo.of(FunctionKind.COMMAND, type.context, type.name, call.command),
                    status = CommandResult.Status.SUCCEEDED,
                    signalTime = 1L,
                )
            },
            statePreviewEnabled = { statePreview && it == orderType },
            readAggregateState = { _, call ->
                capturedState.set(call)
                if (call.target.id == "o-missing") {
                    null
                } else {
                    DatasetStatePreview.ok(
                        """{"aggregateId":"${call.target.id}","version":3,"state":{"status":"PAID"}}""".toByteArray(),
                        "3-abcdef",
                    )
                }
            },
        )
        return buildNode(listOf(ordersDataset(storage)), storage, actionsProvider = provider) to provider
    }

    @Test
    fun `GET wow dataset returns metadata, ETag 304, Cache-Control, and filters by tag`() {
        val storage = InMemoryDatasetStorage()
        val provider = DatasetActionsProvider.ofManifests(
            manifests = { _, _ -> actionManifest() },
            sendCommand = { _, _ -> error("not called") },
        )
        val datasets = listOf(ordersDataset(storage), plainDataset(storage), staleDataset(storage))
        val node = buildNode(datasets, storage, actionsProvider = provider)

        val all = node.get("/wow/dataset")
        all.status.assert().isEqualTo(200)
        val etag = all.headers.getFirst(HttpHeaders.ETAG)!!
        all.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")

        val entries = all.body!!["datasets"].associateBy { it["name"].asString() }
        val ordersEntry = entries["$CONTEXT.orders"]!!
        ordersEntry["description"].asString().assert().isEqualTo("Wide order rows")
        ordersEntry["tags"].toList().map { it.asString() }.assert().isEqualTo(listOf("finance", "orders"))
        ordersEntry["actionsPath"].asString().assert().isEqualTo("/wow/dataset/$CONTEXT/orders/actions")
        ordersEntry["version"].asString().assert().startsWith("sha256:")
        entries["$CONTEXT.plain"]!!.has("actionsPath").assert().isFalse()
        entries["$CONTEXT.stale"]!!.has("version").assert().isFalse()

        val notModified = node.get("/wow/dataset", headers = mapOf(HttpHeaders.IF_NONE_MATCH to etag))
        notModified.status.assert().isEqualTo(304)
        notModified.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo(etag)
        notModified.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")

        val filtered = node.get("/wow/dataset?tag=ops")
        filtered.status.assert().isEqualTo(200)
        filtered.body!!["datasets"].toList().map { it["name"].asString() }.assert().isEqualTo(listOf("$CONTEXT.plain"))
        node.get("/wow/dataset?unknown=1").status.assert().isEqualTo(400)
        node.get("/wow/dataset?tag=").status.assert().isEqualTo(400)
    }

    @Test
    fun `GET dataset descriptor matches entry version ETag, emits top-level metrics and access, and enforces 403 before 409`() {
        val storage = InMemoryDatasetStorage()
        val authorizer = ReadAuthorizer { caller, _ ->
            if (caller.subject == "allowed") Authorization.Allowed else Authorization.Denied.of("forbidden")
        }
        val node = buildNode(listOf(ordersDataset(storage), staleDataset(storage)), storage, authorizer = authorizer)

        val listEntry = node.get("/wow/dataset", user = "allowed").body!!["datasets"]
            .first { it["name"].asString() == "$CONTEXT.orders" }
        val expectedTag = "\"${listEntry["version"].asString()}\""

        val described = node.get("/wow/dataset/$CONTEXT/orders/query", user = "allowed")
        described.status.assert().isEqualTo(200)
        described.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo(expectedTag)
        described.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
        val describedBody = described.body!!
        describedBody["metrics"][0]["name"].asString().assert().isEqualTo("total_orders")
        describedBody["access"]["maskedColumns"][0].asString().assert().isEqualTo("phone")
        node.get(
            "/wow/dataset/$CONTEXT/orders/query",
            user = "allowed",
            headers = mapOf(HttpHeaders.IF_NONE_MATCH to expectedTag),
        ).status.assert().isEqualTo(304)

        val denied = node.get("/wow/dataset/$CONTEXT/stale/query", user = "blocked")
        denied.status.assert().isEqualTo(403)
        denied.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        val unavailable = node.get("/wow/dataset/$CONTEXT/stale/query", user = "allowed")
        unavailable.status.assert().isEqualTo(409)
        unavailable.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
    }

    @Test
    fun `GET actions discovers reference commands with format, omits statePath and internal commands, and supports ETag 304`() {
        val (node, _) = actionsFixture()
        val listed = node.get("/wow/dataset/$CONTEXT/orders/actions")
        listed.status.assert().isEqualTo(200)
        val actionsTag = listed.headers.getFirst(HttpHeaders.ETAG)!!
        listed.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")

        val field = listed.body!!["fields"][0]
        field["field"].asString().assert().isEqualTo("order_id")
        field["label"].asString().assert().isEqualTo("Order")
        field["tenantField"].asString().assert().isEqualTo("order_tenant_id")
        field["statePreview"].booleanValue().assert().isTrue()
        field.has("statePath").assert().isFalse()
        field["commands"].toList().map { it["name"].asString() }.assert().isEqualTo(listOf("CancelOrder"))

        val inputs = field["commands"][0]["inputs"].associateBy { it["name"].asString() }
        inputs["refundCents"]!!["format"].asString().assert().isEqualTo("int64")
        inputs["reason"]!!["options"].toList().map { it.asString() }.assert().isEqualTo(listOf("DUP", "REQ"))
        inputs["note"]!!["nullable"].booleanValue().assert().isTrue()
        inputs.containsKey("computed").assert().isFalse()

        val notModified = node.get(
            "/wow/dataset/$CONTEXT/orders/actions",
            headers = mapOf(HttpHeaders.IF_NONE_MATCH to actionsTag),
        )
        notModified.status.assert().isEqualTo(304)
        notModified.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo(actionsTag)
    }

    @Test
    fun `POST action forwards headers, relays CommandResult and Problem verbatim, and refuses internal commands`() {
        val capturedCall = AtomicReference<DatasetActionCall>()
        val (node, _) = actionsFixture(capturedCall = capturedCall)

        val sent = node.post(
            "/wow/dataset/$CONTEXT/orders/actions/order_id/CancelOrder",
            """{"target":{"id":"o-1","tenantId":"t-9"},"body":{"reason":"REQ","refundCents":500}}""",
            headers = mapOf(
                WowHeaders.REQUEST_ID to "req-99",
                WowHeaders.WAIT to "committed",
                WowHeaders.WAIT_TIMEOUT to "5000",
                HttpHeaders.IF_MATCH to "\"3\"",
            ),
        )
        sent.status.assert().isEqualTo(200)
        sent.body!!["requestId"].asString().assert().isEqualTo("req-99")
        capturedCall.get().target.assert().isEqualTo(DatasetActionTarget.of("o-1", "t-9"))
        capturedCall.get().wait.assert().isEqualTo("committed")
        capturedCall.get().waitTimeout.assert().isEqualTo("5000")
        capturedCall.get().ifMatch.assert().isEqualTo("\"3\"")

        val problem = node.post(
            "/wow/dataset/$CONTEXT/orders/actions/order_id/CancelOrder",
            """{"target":{"id":"o-conflict"},"body":{"reason":"REQ","refundCents":500}}""",
        )
        problem.status.assert().isEqualTo(409)
        problem.body!!["code"].asString().assert().isEqualTo("order.already-cancelled")

        val internal = node.post(
            "/wow/dataset/$CONTEXT/orders/actions/order_id/ForceCloseOrder",
            """{"target":{"id":"o-1"},"body":{}}""",
        )
        internal.status.assert().isEqualTo(400)
        internal.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        node.post("/wow/dataset/$CONTEXT/orders/actions/order_id/UnknownCmd", """{"target":{"id":"o-1"}}""")
            .status.assert().isEqualTo(400)
        node.post("/wow/dataset/$CONTEXT/orders/actions/phone/CancelOrder", """{"target":{"id":"o-1"}}""")
            .status.assert().isEqualTo(404)
        node.post("/wow/dataset/$CONTEXT/orders/actions/order_id/CancelOrder", """{"target":{"id":""}}""")
            .status.assert().isEqualTo(400)
    }

    @Test
    fun `GET relative state preview returns Snapshot with ETag and 304, and refuses disabled or invalid requests`() {
        val capturedState = AtomicReference<DatasetStatePreviewCall>()
        val (node, _) = actionsFixture(capturedState = capturedState)

        val state = node.get("/wow/dataset/$CONTEXT/orders/actions/order_id/state?id=o-1&tenantId=t-9")
        state.status.assert().isEqualTo(200)
        state.body!!["aggregateId"].asString().assert().isEqualTo("o-1")
        state.headers.getFirst(HttpHeaders.ETAG).assert().isEqualTo("\"3-abcdef\"")
        state.headers.getFirst(HttpHeaders.CACHE_CONTROL).assert().isEqualTo("private, no-cache")
        capturedState.get().target.assert().isEqualTo(DatasetActionTarget.of("o-1", "t-9"))

        node.get(
            "/wow/dataset/$CONTEXT/orders/actions/order_id/state?id=o-1&tenantId=t-9",
            headers = mapOf(HttpHeaders.IF_NONE_MATCH to "\"3-abcdef\""),
        ).status.assert().isEqualTo(304)
        node.get("/wow/dataset/$CONTEXT/orders/actions/order_id/state?id=o-missing").status.assert().isEqualTo(404)
        node.get("/wow/dataset/$CONTEXT/orders/actions/order_id/state").status.assert().isEqualTo(400)
        node.get("/wow/dataset/$CONTEXT/orders/actions/order_id/state?id=o-1&extra=1").status.assert().isEqualTo(400)

        val (disabledNode, _) = actionsFixture(statePreview = false)
        disabledNode.get("/wow/dataset/$CONTEXT/orders/actions/order_id/state?id=o-1").status.assert().isEqualTo(404)
    }

    @Test
    fun `GET wow dataset omits version when one dataset schema is unavailable without failing healthy datasets`() {
        val storage = InMemoryDatasetStorage()
        val healthy = ordersDataset(storage)
        val broken = plainDataset(storage)
        val datasets = QueryDatasets(listOf(healthy))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val healthyGateway = DatasetQueryGateways.of(datasets, catalog, storage)[healthy.name]!!
        val brokenGateway = DefaultDatasetQueryGateway(
            dataset = broken,
            backend = storage.binding(broken)!!.backend,
            schemaProvider = object : QueryModelSchemaProvider {
                override suspend fun schema(): QueryModelSchema =
                    throw QuerySchemaUnavailableException("backing table missing")
            },
        )
        val node = HttpNode(manifest = queryManifest()) {
            HttpQueries(datasets = DatasetQueryGateways(listOf(healthyGateway, brokenGateway)), displayShared = true)
        }

        val listed = node.get("/wow/dataset")
        listed.status.assert().isEqualTo(200)
        val entries = listed.body!!["datasets"].associateBy { it["name"].asString() }
        entries["$CONTEXT.orders"]!!["version"].asString().assert().startsWith("sha256:")
        entries["$CONTEXT.plain"]!!.has("version").assert().isFalse()
    }

    @Test
    fun `row action DTOs hold value semantics`() {
        val input = DatasetCommandInput.of("amount", "integer", required = true, format = "int64")
        input.assert().isEqualTo(DatasetCommandInput.of("amount", "integer", required = true, format = "int64"))
        val cmd = DatasetReferenceCommand.of("Pay", listOf(input), summary = "Pay", dangerous = true)
        cmd.assert().isEqualTo(DatasetReferenceCommand.of("Pay", listOf(input), summary = "Pay", dangerous = true))
        val field = DatasetReferenceField.of(
            "order_id",
            CONTEXT,
            "order",
            listOf(cmd),
            label = "Order",
            statePreview = true
        )
        field.assert().isEqualTo(
            DatasetReferenceField.of("order_id", CONTEXT, "order", listOf(cmd), label = "Order", statePreview = true),
        )
        val actions = DatasetReferenceActions.of("$CONTEXT.orders", listOf(field))
        actions.assert().isEqualTo(DatasetReferenceActions.of("$CONTEXT.orders", listOf(field)))
        DatasetStatePreview.notModified("v1").notModified.assert().isTrue()
    }

    private companion object {
        const val DEFS = "\$defs"
    }
}
