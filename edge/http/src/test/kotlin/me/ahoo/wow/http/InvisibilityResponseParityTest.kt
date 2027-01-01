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
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.http.ops.OpsAggregateAccess
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * Principle L79 full HTTP parity: for an unauthorized caller, every public route answers an existing aggregate it
 * cannot see identically to a nonexistent aggregate — matching status code, error code, JSON body, and response
 * headers byte-for-byte — while pinning each row's expected status/code and verifying a positive control for the owner.
 */
class InvisibilityResponseParityTest {
    private data class RouteCheck(
        val name: String,
        val expectedStatus: Int,
        val expectedCode: String? = null,
        val call: (ParityNode) -> Answer,
    )

    private val targetId = "c-target"
    private val targetRef = cartType.ref(TENANT, targetId)
    private val salesName = DatasetName.of(CONTEXT, "sales")
    private val salesDataset = QueryDataset.of(salesName) {
        tenant("tenant_id")
        owner("owner_id")
        access("$CONTEXT.cart", "id")
        identity("id")
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id", "owner_id").forEach { name ->
            field(name) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
    }

    @Test
    fun `unauthorized existing aggregate and nonexistent aggregate produce identical HTTP responses on every route`() {
        val existing = buildNode(seeded = true)
        val absent = buildNode(seeded = false)

        assertOwnerPositiveControl(existing)
        assertRouteParity(existing, absent, caller = "alice", headers = emptyMap())
    }

    @Test
    fun `policy-hidden existing aggregate and nonexistent aggregate produce identical HTTP responses on every route`() {
        val hidePolicy = QueryPolicy { caller, context ->
            when {
                caller.subject == "bob" -> MatchAllFilter
                context.schema.model == QueryModel.SNAPSHOT -> NotEqualFilter(QueryField("state.items"), 2)
                else -> MatchAllFilter
            }
        }
        val denyWriteAndRead: AccessPolicy<Cart> = accessPolicy {
            read { caller -> allowIf(caller.subject == "bob") }
            write { caller -> allowIf(caller.subject == "bob") }
        }
        val existing = buildNode(seeded = true, queryPolicies = listOf(hidePolicy), accessPolicy = denyWriteAndRead)
        val absent = buildNode(seeded = false, queryPolicies = listOf(hidePolicy), accessPolicy = denyWriteAndRead)

        assertOwnerPositiveControl(existing, headers = mapOf("X-Tenant-Level" to "true"))
        assertRouteParity(existing, absent, caller = "alice", headers = mapOf("X-Tenant-Level" to "true"))
    }

    private fun assertOwnerPositiveControl(node: ParityNode, headers: Map<String, String> = emptyMap()) {
        val idFilter = """{"op":"eq","field":"aggregateId","value":"$targetId"}"""
        val dsFilter = """{"op":"eq","field":"id","value":"$targetId"}"""
        node.http.get("/$CONTEXT/cart/$targetId/state", "bob", headers).status.assert().isEqualTo(200)
        node.http.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"single","filter":$idFilter}""",
            "bob",
            headers,
        ).status.assert().isEqualTo(200)
        node.http.post(
            "/$CONTEXT/cart/${QueryRoutes.EVENTS}/query",
            """{"kind":"single","filter":$idFilter}""",
            "bob",
            headers,
        ).status.assert().isEqualTo(200)
        node.http.post(
            "/wow/dataset/$CONTEXT/sales/query",
            """{"kind":"single","filter":$dsFilter}""",
            "bob",
            headers,
        ).status.assert().isEqualTo(200)
        node.http.get("/$CONTEXT/via-query", "bob", headers).let { ans ->
            ans.status.assert().isEqualTo(200)
            ans.body!!.size().assert().isEqualTo(1)
        }
        val parkedRef =
            """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"$targetId"}"""
        node.opsPost("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", parkedRef, "bob", headers).status.assert().isEqualTo(200)
    }

    private fun assertRouteParity(
        existing: ParityNode,
        absent: ParityNode,
        caller: String,
        headers: Map<String, String>,
    ) {
        val checks = commandAndStateChecks(caller, headers) +
            queryChecks(caller, headers) +
            datasetAndCustomChecks(caller, headers) +
            opsChecks(caller, headers)

        for (check in checks) {
            val fromExisting = check.call(existing)
            val fromAbsent = check.call(absent)
            fromExisting.status.assert().describedAs("${check.name} expected status").isEqualTo(check.expectedStatus)
            fromExisting.status.assert().describedAs("${check.name} status parity").isEqualTo(fromAbsent.status)
            check.expectedCode?.let { expectedCode ->
                fromExisting.body!!["code"].asString().assert()
                    .describedAs("${check.name} expected code")
                    .isEqualTo(expectedCode)
            }
            fromExisting.contentType.assert().describedAs(
                "${check.name} content-type"
            ).isEqualTo(fromAbsent.contentType)
            normalizePerCallFields(fromExisting.body).assert()
                .describedAs("${check.name} JSON body")
                .isEqualTo(normalizePerCallFields(fromAbsent.body))
            fromExisting.headers.toMap().assert().describedAs(
                "${check.name} headers"
            ).isEqualTo(fromAbsent.headers.toMap())
        }

        assertSseParity(existing, absent, caller, headers)
    }

    private fun assertSseParity(
        existing: ParityNode,
        absent: ParityNode,
        caller: String,
        headers: Map<String, String>,
    ) {
        val idFilter = """{"op":"eq","field":"aggregateId","value":"$targetId"}"""
        val dsFilter = """{"op":"eq","field":"id","value":"$targetId"}"""
        val streams = listOf(
            "snapshot SSE" to ("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query" to """{"kind":"list","filter":$idFilter,"limit":10}"""),
            "events SSE" to ("/$CONTEXT/cart/${QueryRoutes.EVENTS}/query" to """{"kind":"list","filter":$idFilter,"limit":10}"""),
            "dataset SSE" to ("/wow/dataset/$CONTEXT/sales/query" to """{"kind":"list","filter":$dsFilter,"limit":10}"""),
        )
        for ((label, req) in streams) {
            val (path, body) = req
            val a = existing.sse(path, body, caller, headers)
            val b = absent.sse(path, body, caller, headers)
            a.first.assert().describedAs("$label expected 200").isEqualTo(200)
            a.first.assert().describedAs("$label status parity").isEqualTo(b.first)
            a.second.assert().describedAs("$label headers parity").isEqualTo(b.second)
            a.third.assert().describedAs("$label body parity").isEqualTo(b.third)
            a.third.assert().describedAs("$label contains no row").doesNotContain("event:row")
        }
    }

    private fun commandAndStateChecks(caller: String, headers: Map<String, String>): List<RouteCheck> {
        val notFound = FrameworkCodes.AGGREGATE_NOT_FOUND
        return listOf(
            RouteCheck("POST command (checkout)", 404, notFound) { n ->
                n.http.post("/$CONTEXT/cart/$targetId/checkout", """{"note":"ok"}""", caller, headers)
            },
            RouteCheck("DELETE lifecycle (delete)", 404, notFound) { n ->
                n.delete("/$CONTEXT/cart/$targetId", caller, headers)
            },
            RouteCheck("POST lifecycle (transfer-owner)", 404, notFound) { n ->
                n.http.post(
                    "/$CONTEXT/cart/$targetId/wow.lifecycle.transfer-owner",
                    """{"ownerId":"alice"}""",
                    caller,
                    headers
                )
            },
            RouteCheck("POST lifecycle (transfer-space)", 404, notFound) { n ->
                n.http.post(
                    "/$CONTEXT/cart/$targetId/wow.lifecycle.transfer-space",
                    """{"spaceId":"s-1"}""",
                    caller,
                    headers
                )
            },
            RouteCheck("POST lifecycle (restore-aggregate)", 404, notFound) { n ->
                n.http.post(
                    "/$CONTEXT/cart/$targetId/wow.lifecycle.restore-aggregate",
                    body = null,
                    user = caller,
                    headers = headers
                )
            },
            RouteCheck("GET state latest", 404, notFound) { n ->
                n.http.get("/$CONTEXT/cart/$targetId/state", caller, headers)
            },
            RouteCheck("GET state minVersion", 404, notFound) { n ->
                n.http.get("/$CONTEXT/cart/$targetId/state?minVersion=1", caller, headers)
            },
            RouteCheck("GET state version", 404, notFound) { n ->
                n.http.get("/$CONTEXT/cart/$targetId/state?version=1", caller, headers)
            },
            RouteCheck("GET state at", 404, notFound) { n ->
                n.http.get("/$CONTEXT/cart/$targetId/state?at=2100-01-01T00:00:00Z", caller, headers)
            },
            RouteCheck("GET state trace", 404, notFound) { n ->
                n.http.get("/$CONTEXT/cart/$targetId/state/trace", caller, headers)
            },
        )
    }

    private fun queryChecks(caller: String, headers: Map<String, String>): List<RouteCheck> {
        val idFilter = """{"op":"eq","field":"aggregateId","value":"$targetId"}"""
        return listOf(QueryRoutes.SNAPSHOT, QueryRoutes.EVENTS).flatMap { model ->
            val path = "/$CONTEXT/cart/$model/query"
            listOf(
                RouteCheck("POST $model list", 200) { n ->
                    n.http.post(path, """{"kind":"list","filter":$idFilter,"limit":10}""", caller, headers)
                },
                RouteCheck("POST $model single", 404, FrameworkCodes.QUERY_NOT_FOUND) { n ->
                    n.http.post(path, """{"kind":"single","filter":$idFilter}""", caller, headers)
                },
                RouteCheck("POST $model paged", 200) { n ->
                    n.http.post(
                        path,
                        """{"kind":"paged","filter":$idFilter,"pagination":{"index":1,"size":10}}""",
                        caller,
                        headers
                    )
                },
                RouteCheck("POST $model cursor", 200) { n ->
                    n.http.post(path, """{"kind":"cursor","filter":$idFilter,"size":10}""", caller, headers)
                },
                RouteCheck("POST $model count", 200) { n ->
                    n.http.post(path, """{"kind":"count","filter":$idFilter}""", caller, headers)
                },
                RouteCheck("POST $model aggregate", 200) { n ->
                    n.http.post(
                        path,
                        """{"kind":"aggregate","filter":$idFilter,"metrics":[{"type":"count","alias":"n"}]}""",
                        caller,
                        headers,
                    )
                },
            )
        }
    }

    private fun datasetAndCustomChecks(caller: String, headers: Map<String, String>): List<RouteCheck> {
        val dsFilter = """{"op":"eq","field":"id","value":"$targetId"}"""
        val dsPath = "/wow/dataset/$CONTEXT/sales/query"
        return listOf(
            RouteCheck("POST dataset list", 200) { n ->
                n.http.post(dsPath, """{"kind":"list","filter":$dsFilter,"limit":10}""", caller, headers)
            },
            RouteCheck("POST dataset single", 404, FrameworkCodes.QUERY_NOT_FOUND) { n ->
                n.http.post(dsPath, """{"kind":"single","filter":$dsFilter}""", caller, headers)
            },
            RouteCheck("POST dataset paged", 200) { n ->
                n.http.post(
                    dsPath,
                    """{"kind":"paged","filter":$dsFilter,"pagination":{"index":1,"size":10}}""",
                    caller,
                    headers
                )
            },
            RouteCheck("POST dataset cursor", 200) { n ->
                n.http.post(dsPath, """{"kind":"cursor","filter":$dsFilter,"size":10}""", caller, headers)
            },
            RouteCheck("POST dataset count", 200) { n ->
                n.http.post(dsPath, """{"kind":"count","filter":$dsFilter}""", caller, headers)
            },
            RouteCheck("POST dataset aggregate", 200) { n ->
                n.http.post(
                    dsPath,
                    """{"kind":"aggregate","filter":$dsFilter,"metrics":[{"type":"count","alias":"n"}]}""",
                    caller,
                    headers,
                )
            },
            RouteCheck("GET custom route viaQuery", 200) { n ->
                n.http.get("/$CONTEXT/via-query", caller, headers)
            },
        )
    }

    private fun opsChecks(caller: String, headers: Map<String, String>): List<RouteCheck> {
        val parkedRef =
            """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"$targetId"}"""
        return listOf(
            RouteCheck("POST ops parked/entry", 404) { n ->
                n.opsPost("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", parkedRef, caller, headers)
            },
            RouteCheck("POST ops parked/list", 200) { n ->
                n.opsPost("${OpsPaths.PARKED}/${OpsPaths.LIST}", "{}", caller, headers)
            },
            RouteCheck("POST ops parked/retry", 404) { n ->
                n.opsPost("${OpsPaths.PARKED}/${OpsPaths.RETRY}", parkedRef, caller, headers)
            },
            RouteCheck("POST ops parked/skip", 404) { n ->
                n.opsPost(
                    "${OpsPaths.PARKED}/${OpsPaths.SKIP}",
                    """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"$targetId","parkingId":"park-1"}""",
                    caller,
                    headers,
                )
            },
            RouteCheck("POST ops parked/mark-recoverable", 404) { n ->
                n.opsPost(
                    "${OpsPaths.PARKED}/${OpsPaths.MARK_RECOVERABLE}",
                    """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"$targetId","recoverable":"unrecoverable"}""",
                    caller,
                    headers,
                )
            },
            RouteCheck("POST ops parked/apply-retry-spec", 404) { n ->
                n.opsPost(
                    "${OpsPaths.PARKED}/${OpsPaths.APPLY_RETRY_SPEC}",
                    """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"$targetId","maxRetries":2}""",
                    caller,
                    headers,
                )
            },
            RouteCheck("POST ops schedules/fire-timer", 404) { n ->
                n.opsPost(
                    "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
                    """{"context":"$CONTEXT","aggregate":"cart","id":"$targetId","key":"remind"}""",
                    caller,
                    headers,
                )
            },
        )
    }

    private inner class ParityNode(val http: HttpNode, val opsClient: WebTestClient) {
        fun delete(path: String, caller: String, headers: Map<String, String>): Answer =
            http.client.delete().uri(path)
                .header("X-User", caller)
                .headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }
                .answer()

        fun opsPost(path: String, body: String, caller: String, headers: Map<String, String>): Answer =
            opsClient.post().uri(path)
                .header("X-User", caller)
                .headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .answer()

        fun sse(
            path: String,
            body: String,
            caller: String,
            headers: Map<String, String>,
        ): Triple<Int, Map<String, List<String>>, String> {
            val result = http.client.post().uri(path)
                .header("X-User", caller)
                .headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(body)
                .exchange()
                .expectBody(String::class.java)
                .returnResult()
            return Triple(
                result.status.value(),
                result.responseHeaders.toMap(),
                result.responseBody.orEmpty(),
            )
        }
    }

    private fun manifest(): Manifest {
        val base = queryManifest()
        val ctx = base.contexts.single()
        val viaQuery = ServiceRouteManifest("viaQuery", RouteManifest("GET", "/$CONTEXT/via-query"))
        return base.copyWith(contexts = listOf(ctx.copyWith(routes = listOf(viaQuery))))
    }

    private fun buildNode(
        seeded: Boolean,
        queryPolicies: List<QueryPolicy> = emptyList(),
        accessPolicy: AccessPolicy<Cart>? = null,
    ): ParityNode {
        val manifest = manifest()
        val snapshotStorage = InMemoryQueryStorage()
        val datasetStorage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(salesDataset))
        val log = InMemoryEventLog(partitions = 2)
        val ledger = InMemoryFailureLedger()
        val timers = InMemoryTimerStore()
        val writePolicies = accessPolicy?.let { p -> WritePolicies { type -> p.takeIf { type == cartType } } }
            ?: WritePolicies.NONE
        val engine = QueryEngine.Builder(manifest)
            .snapshots(snapshotStorage)
            .events(InMemoryEventQueryStorage.of(log))
            .datasets(datasets, datasetStorage)
            .policies(queryPolicies)
            .apply {
                if (accessPolicy != null) {
                    accessPolicies(listOf(accessPolicy), { listOf(cartType) })
                }
            }
            .build()
        val inProcessQueries = InProcessQueryApi(engine, ReadModels.NONE)
        val queryHandler = object : ServiceRouteHandler {
            override val context: String = CONTEXT
            override val name: String = "viaQuery"
            override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
                call.queries.snapshots(cartType).list(ListQuery(MatchAllFilter, limit = 10)).toList()
        }
        val http = HttpNode(
            manifest = manifest,
            writePolicies = writePolicies,
            log = log,
            serviceRoutes = ServiceRoutes(handlers = listOf(queryHandler), queries = inProcessQueries),
        ) { _ -> HttpQueries.of(engine, displayShared = true) }
        seedTarget(seeded, http, snapshotStorage, datasetStorage, ledger, timers)
        val opsClient = buildOpsClient(manifest, log, ledger, timers, http, writePolicies, inProcessQueries)
        return ParityNode(http, opsClient)
    }

    @Suppress("LongParameterList") // Populates all test stores for the seeded parity node.
    private fun seedTarget(
        seeded: Boolean,
        http: HttpNode,
        snapshotStorage: InMemoryQueryStorage,
        datasetStorage: InMemoryDatasetStorage,
        ledger: InMemoryFailureLedger,
        timers: InMemoryTimerStore,
    ) {
        if (!seeded) {
            datasetStorage.put("sales", emptyList())
            return
        }
        http.post("/$CONTEXT/cart/$targetId/add-item", """{"sku":"secret","quantity":2}""", user = "bob")
            .status.assert().isEqualTo(200)
        snapshotStorage.save(
            SnapshotRecord(
                ref = targetRef,
                version = 1,
                schemaFingerprint = "fp",
                state = """{"items":2,"note":"bob-secret"}""",
                scope = Scope("bob"),
                firstEventTime = 1_000L,
                lastEventTime = 1_000L,
            ),
        )
        datasetStorage.put(
            "sales",
            listOf(
                WowJson.mapper.createObjectNode()
                    .put("id", targetId)
                    .put("tenant_id", TENANT)
                    .put("owner_id", "bob"),
            ),
        )
        runBlocking {
            ledger.replace(null, ParkedAggregate.of(SubscriptionId(CONTEXT, "sub"), targetRef, 0, 1, "boom", 1L))
            timers.put(
                Timer(
                    id = "$targetRef#remind@1",
                    owner = targetRef,
                    key = "remind",
                    version = 1,
                    partition = 0,
                    rule = ScheduleRule.At(1L),
                    dueAt = 1L,
                    target = targetRef,
                    commandType = "$CONTEXT.cart.AddItem",
                    body = """{"sku":"s","quantity":1}""",
                    sourceRequestId = "req-1",
                    sourceAppendId = "append-1",
                ),
            )
        }
    }

    @Suppress("LongParameterList") // Wires the test stores and access checker into the ops router function.
    private fun buildOpsClient(
        manifest: Manifest,
        log: InMemoryEventLog,
        ledger: InMemoryFailureLedger,
        timers: InMemoryTimerStore,
        http: HttpNode,
        writePolicies: WritePolicies,
        inProcessQueries: InProcessQueryApi,
    ): WebTestClient {
        val opsAccess = OpsAggregateAccess.of(
            ModelRegistry(listOf(cartModel)),
            http.reads,
            writePolicies,
            inProcessQueries,
        )
        val parkedRuntime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(Subscription("sub", SubscriptionFilter(CONTEXT)) { error("unused") }),
        )
        val opsNode = ServiceNode(
            "shop-service",
            "ops-1",
            "ops-1.internal:9090",
            listOf(cartModel),
            manifest,
            BackendFactory {
                ContextBackends(
                    log = log,
                    checkpoints = InMemoryCheckpointStore(),
                    leases = InMemoryLeaseStore(),
                    ledger = ledger,
                    snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                    timers = timers,
                )
            },
            ClusterChannel { _, _ -> error("single node") },
        )
        val allowOps = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
        return WebTestClient.bindToRouterFunction(
            parkedRoutes(
                ParkedOps.of(listOf(parkedRuntime)),
                manifest,
                allowOps,
                headerCallers,
                access = opsAccess,
            ) { _, _ -> null }
                .and(scheduleOpsRoutes(opsNode.schedules, manifest, allowOps, headerCallers, access = opsAccess)),
        ).build()
    }

    /**
     * Normalizes only per-request generated metadata inside a command problem's `result` object (`commandId`,
     * `requestId`, `correlationId`, `signalTime`) after verifying each is populated, so every semantic field (status,
     * error code, title, detail, ref, hop, function, violations, extensions, pending, etc.) is compared strictly.
     */
    private fun normalizePerCallFields(body: JsonNode?): JsonNode? {
        if (body !is ObjectNode) return body
        val copy = body.deepCopy()
        val result = copy.get("result") as? ObjectNode ?: return copy
        listOf("commandId", "requestId", "correlationId").forEach { key ->
            if (result.has(key)) {
                result[key].asString().isNotBlank().assert().describedAs("result.$key").isTrue()
                result.put(key, "<id>")
            }
        }
        if (result.has("signalTime")) {
            result["signalTime"].asLong().assert().describedAs("result.signalTime").isGreaterThan(0L)
            result.put("signalTime", 0L)
        }
        return copy
    }

    private fun org.springframework.http.HttpHeaders.toMap(): Map<String, List<String>> =
        headerSet().associate { (k, v) -> k.lowercase() to v }
}
