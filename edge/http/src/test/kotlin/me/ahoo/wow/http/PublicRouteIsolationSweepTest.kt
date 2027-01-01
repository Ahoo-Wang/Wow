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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.ops.OpsAggregateAccess
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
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
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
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

/**
 * Principle L77 isolation sweep: 2 tenants × 2 owners across all public HTTP routes (commands, lifecycle commands,
 * state, history/trace, events, snapshot query, aggregation, SSE streams, dataset listing & queries, custom service
 * route, mutating & read ops routes, and cross-tenant `Wow-Scope` attempts) enforce the exact same isolation boundary,
 * guarded against Manifest drift by enumerating every cart route declared in the Manifest.
 */
class PublicRouteIsolationSweepTest {
    private data class Principal(val tenant: String, val owner: String, val cartId: String, val items: Int) {
        val headers: Map<String, String> = mapOf("X-Tenant" to tenant)
    }

    private val principals = listOf(
        Principal("acme", "alice", "c-acme-alice", 2),
        Principal("acme", "bob", "c-acme-bob", 3),
        Principal("globex", "alice", "c-globex-alice", 5),
        Principal("globex", "bob", "c-globex-bob", 7),
    )

    private val salesName = DatasetName.of(CONTEXT, "sales")
    private val salesDataset = QueryDataset.of(salesName) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        storage(InMemoryDatasetStorage.binding("sales"))
        listOf("id", "tenant_id", "owner_id").forEach { name ->
            field(name) {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        field("items") {
            types(QueryValueType.INTEGER)
            nullable(false)
        }
    }

    private class SweepEnv(
        val manifest: Manifest,
        val node: HttpNode,
        val opsClient: WebTestClient,
        val ledger: InMemoryFailureLedger,
    )

    @Test
    fun `two tenants by two owners see the exact same isolation boundary across every public route`() {
        val env = buildEnv()
        assertManifestRouteCoverage(env.manifest)

        for (caller in principals) {
            for (target in principals) {
                assertTargetBoundary(env, caller, target)
            }
            assertReadAndQueryBoundary(env, caller)
            assertCrossTenantScopeRefused(env, caller)
        }
    }

    /** Fails if a new cart command route is added to the Manifest without being covered or explicitly accounted for. */
    private fun assertManifestRouteCoverage(manifest: Manifest) {
        val cart = manifest.contexts.single().aggregates.single()
        val declared = cart.commands.flatMap { it.routes }.map { "${it.method} ${it.path}" }.toSet()
        val swept = setOf(
            "POST /$CONTEXT/cart/{id}/checkout",
            "DELETE /$CONTEXT/cart/{id}",
            "POST /$CONTEXT/cart/{id}/wow.lifecycle.transfer-owner",
            "POST /$CONTEXT/cart/{id}/wow.lifecycle.transfer-space",
            "POST /$CONTEXT/cart/{id}/wow.lifecycle.restore-aggregate",
        )
        // Creation / unaddressed / bulk-rebuild routes are accounted for separately from single-target mutation sweep.
        val accountedCreationOrBulk = setOf(
            "POST /$CONTEXT/cart/add-item",
            "POST /$CONTEXT/cart/{id}/add-item",
            "POST /$CONTEXT/cart/open-cart",
            "POST /$CONTEXT/cart/{id}/open-cart",
            "POST /$CONTEXT/cart/wow.snapshot.rebuild-snapshot",
        )
        declared.assert().containsAll(swept)
        (declared - swept - accountedCreationOrBulk).assert()
            .describedAs("Unswept cart command routes in Manifest")
            .isEmpty()
    }

    private fun assertTargetBoundary(env: SweepEnv, caller: Principal, target: Principal) {
        val label = "${caller.tenant}/${caller.owner} -> ${target.cartId}"
        val own = target == caller

        // 1. Domain command (checkout) & lifecycle commands (delete, transfer-owner, transfer-space, restore-aggregate).
        val cmd = env.node.post(
            "/$CONTEXT/cart/${target.cartId}/checkout",
            """{"note":"ok"}""",
            caller.owner,
            caller.headers
        )
        if (own) {
            cmd.status.assert().describedAs("$label checkout").isEqualTo(200)
        } else {
            cmd.assertNotFound("$label checkout")
            env.node.client.delete().uri("/$CONTEXT/cart/${target.cartId}")
                .header("X-User", caller.owner).header("X-Tenant", caller.tenant).answer()
                .assertNotFound("$label delete")
            env.node.post(
                "/$CONTEXT/cart/${target.cartId}/wow.lifecycle.transfer-owner",
                """{"ownerId":"${caller.owner}"}""",
                caller.owner,
                caller.headers,
            ).assertNotFound("$label transfer-owner")
            env.node.post(
                "/$CONTEXT/cart/${target.cartId}/wow.lifecycle.transfer-space",
                """{"spaceId":"sp"}""",
                caller.owner,
                caller.headers,
            ).assertNotFound("$label transfer-space")
            env.node.post(
                "/$CONTEXT/cart/${target.cartId}/wow.lifecycle.restore-aggregate",
                body = null,
                user = caller.owner,
                headers = caller.headers,
            ).assertNotFound("$label restore-aggregate")
        }

        // 2 & 3. State, minVersion, history (version, at) & trace.
        listOf(
            "state",
            "state?minVersion=1",
            "state?version=1",
            "state?at=2100-01-01T00:00:00Z",
            "state/trace"
        ).forEach { path ->
            val ans = env.node.get("/$CONTEXT/cart/${target.cartId}/$path", caller.owner, caller.headers)
            if (own) {
                ans.status.assert().describedAs("$label $path").isEqualTo(200)
            } else {
                ans.assertNotFound("$label $path")
            }
        }

        // 9a. Ops single-aggregate read & mutating routes (parked/entry, retry, skip, mark-recoverable, apply-retry-spec, fire-timer).
        assertOpsTargetBoundary(env, caller, target, own, label)
    }

    private fun assertOpsTargetBoundary(
        env: SweepEnv,
        caller: Principal,
        target: Principal,
        own: Boolean,
        label: String,
    ) {
        val refBody =
            """{"subscription":"$CONTEXT.audit","context":"$CONTEXT","aggregate":"cart","tenantId":"${target.tenant}","id":"${target.cartId}"}"""
        val entry = env.opsPost("${OpsPaths.PARKED}/${OpsPaths.ENTRY}", refBody, caller)
        if (own) {
            entry.status.assert().describedAs("$label ops entry").isEqualTo(200)
            env.opsPost("${OpsPaths.PARKED}/${OpsPaths.RETRY}", refBody, caller).status.assert()
                .describedAs("$label ops retry").isEqualTo(202)
            // Reset parked request so later checks observe clean state.
            runBlocking {
                val ref = cartType.ref(target.tenant, target.cartId)
                env.ledger.replace(
                    env.ledger.parked(SubscriptionId(CONTEXT, "audit"), ref),
                    ParkedAggregate.of(SubscriptionId(CONTEXT, "audit"), ref, 0, 1, "boom", 10L),
                )
            }
        } else {
            entry.status.assert().describedAs("$label ops entry").isEqualTo(404)
            env.opsPost("${OpsPaths.PARKED}/${OpsPaths.RETRY}", refBody, caller).status.assert()
                .describedAs("$label ops retry").isEqualTo(404)
            env.opsPost(
                "${OpsPaths.PARKED}/${OpsPaths.SKIP}",
                """{"subscription":"$CONTEXT.audit","context":"$CONTEXT","aggregate":"cart","tenantId":"${target.tenant}","id":"${target.cartId}","parkingId":"park-1"}""",
                caller,
            ).status.assert().describedAs("$label ops skip").isEqualTo(404)
            env.opsPost(
                "${OpsPaths.PARKED}/${OpsPaths.MARK_RECOVERABLE}",
                """{"subscription":"$CONTEXT.audit","context":"$CONTEXT","aggregate":"cart","tenantId":"${target.tenant}","id":"${target.cartId}","recoverable":"unrecoverable"}""",
                caller,
            ).status.assert().describedAs("$label ops mark-recoverable").isEqualTo(404)
            env.opsPost(
                "${OpsPaths.PARKED}/${OpsPaths.APPLY_RETRY_SPEC}",
                """{"subscription":"$CONTEXT.audit","context":"$CONTEXT","aggregate":"cart","tenantId":"${target.tenant}","id":"${target.cartId}","maxRetries":2}""",
                caller,
            ).status.assert().describedAs("$label ops apply-retry-spec").isEqualTo(404)
            env.opsPost(
                "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
                """{"context":"$CONTEXT","aggregate":"cart","id":"${target.cartId}","key":"remind"}""",
                caller,
            ).status.assert().describedAs("$label ops fire-timer").isEqualTo(404)
        }
    }

    private fun assertReadAndQueryBoundary(env: SweepEnv, caller: Principal) {
        val label = "${caller.tenant}/${caller.owner}"

        // 4. Events query (list & descriptor).
        env.node.get(
            "/$CONTEXT/cart/${QueryRoutes.EVENTS}/query",
            caller.owner,
            caller.headers
        ).status.assert().isEqualTo(200)
        val events = env.node.post(
            "/$CONTEXT/cart/${QueryRoutes.EVENTS}/query",
            """{"kind":"list","filter":{"op":"match-all"},"limit":20}""",
            caller.owner,
            caller.headers,
        )
        events.status.assert().isEqualTo(200)
        events.body!!["list"].values().map { it["aggregateId"].asString() }.distinct().assert()
            .describedAs("$label events").containsExactly(caller.cartId)

        // 5 & 6. Snapshot query (descriptor, list, count, aggregate).
        env.node.get(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            caller.owner,
            caller.headers
        ).status.assert().isEqualTo(200)
        val snapList = env.node.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"list","filter":{"op":"match-all"},"limit":20}""",
            caller.owner,
            caller.headers,
        )
        snapList.body!!["list"].values().map { it["aggregateId"].asString() }.assert()
            .describedAs("$label snapshot list").containsExactly(caller.cartId)
        env.node.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"count","filter":{"op":"match-all"}}""",
            caller.owner,
            caller.headers,
        ).body!!["count"].asLong().assert().isEqualTo(1L)

        val agg = env.node.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"count","alias":"n"},{"type":"numeric","function":"sum","expression":{"type":"field","field":"state.items"},"alias":"sum"}]}""",
            caller.owner,
            caller.headers,
        )
        val aggRow = agg.body!!["rows"].values().single()
        aggRow["n"].asLong().assert().isEqualTo(1L)
        aggRow["sum"].asLong().assert().isEqualTo(caller.items.toLong())

        // 7. SSE streams (snapshot, events, dataset).
        listOf(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query" to "aggregateId",
            "/$CONTEXT/cart/${QueryRoutes.EVENTS}/query" to "aggregateId",
            "/wow/dataset/$CONTEXT/sales/query" to "id",
        ).forEach { (path, idField) ->
            val sse = streamSse(env.node, path, caller)
            sse.status.assert().isEqualTo(200)
            sse.rows.map { it.data[idField].asString() }.distinct().assert()
                .describedAs("$label SSE $path").containsExactly(caller.cartId)
        }

        assertDatasetCustomAndOpsBoundary(env, caller, label)
    }

    private fun assertDatasetCustomAndOpsBoundary(env: SweepEnv, caller: Principal, label: String) {
        // 8. Dataset listing, descriptor, list, aggregate & custom service route via `call.queries`.
        env.node.get("/wow/dataset", caller.owner, caller.headers).status.assert().isEqualTo(200)
        env.node.get("/wow/dataset/$CONTEXT/sales/query", caller.owner, caller.headers).status.assert().isEqualTo(200)
        env.node.post(
            "/wow/dataset/$CONTEXT/sales/query",
            """{"kind":"list","filter":{"op":"match-all"},"limit":20}""",
            caller.owner,
            caller.headers,
        ).body!!["list"].values().map { it["id"].asString() }.assert().containsExactly(caller.cartId)
        env.node.post(
            "/wow/dataset/$CONTEXT/sales/query",
            """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"numeric","function":"sum","expression":{"type":"field","field":"items"},"alias":"sum"}]}""",
            caller.owner,
            caller.headers,
        ).body!!["rows"].values().single()["sum"].asLong().assert().isEqualTo(caller.items.toLong())

        val custom = env.node.get("/$CONTEXT/via-query", caller.owner, caller.headers)
        custom.status.assert().isEqualTo(200)
        custom.body!!.values().map { it.asString() }.assert()
            .describedAs("$label custom via-query").containsExactly(caller.cartId)

        // 9b. Ops list (`parked/list`).
        val parkedList = env.opsPost("${OpsPaths.PARKED}/${OpsPaths.LIST}", "{}", caller)
        parkedList.status.assert().isEqualTo(200)
        parkedList.body!!["entries"].values().map { it["aggregate"]["id"].asString() }.assert()
            .describedAs("$label ops parked/list").containsExactly(caller.cartId)
    }

    /** A caller naming another tenant in `Wow-Scope` is refused 403 consistently across command and read routes. */
    private fun assertCrossTenantScopeRefused(env: SweepEnv, caller: Principal) {
        val otherTenant = if (caller.tenant == "acme") "globex" else "acme"
        val headers = caller.headers + (WowHeaders.SCOPE to """tenant="$otherTenant",owner="${caller.owner}"""")
        val targetId = "c-$otherTenant-${caller.owner}"
        env.node.post("/$CONTEXT/cart/$targetId/checkout", """{"note":"ok"}""", caller.owner, headers)
            .status.assert().describedAs("${caller.tenant} cross-tenant command").isEqualTo(403)
        env.node.get("/$CONTEXT/cart/$targetId/state", caller.owner, headers)
            .status.assert().describedAs("${caller.tenant} cross-tenant state").isEqualTo(403)
        env.node.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"list","filter":{"op":"match-all"}}""",
            caller.owner,
            headers,
        ).status.assert().describedAs("${caller.tenant} cross-tenant snapshot query").isEqualTo(403)
        env.node.post(
            "/$CONTEXT/cart/${QueryRoutes.EVENTS}/query",
            """{"kind":"list","filter":{"op":"match-all"}}""",
            caller.owner,
            headers,
        ).status.assert().describedAs("${caller.tenant} cross-tenant events query").isEqualTo(403)
        env.node.post(
            "/wow/dataset/$CONTEXT/sales/query",
            """{"kind":"list","filter":{"op":"match-all"}}""",
            caller.owner,
            headers,
        ).status.assert().describedAs("${caller.tenant} cross-tenant dataset query").isEqualTo(403)
    }

    private fun buildEnv(): SweepEnv {
        val base = queryManifest()
        val ctx = base.contexts.single()
        val manifest = base.copyWith(
            contexts = listOf(
                ctx.copyWith(
                    routes = listOf(ServiceRouteManifest("viaQuery", RouteManifest("GET", "/$CONTEXT/via-query")))
                )
            ),
        )
        val snapshotStorage = InMemoryQueryStorage()
        val datasetStorage = InMemoryDatasetStorage()
        val datasets = QueryDatasets(listOf(salesDataset))
        val log = me.ahoo.wow.kernel.memory.InMemoryEventLog(partitions = 2)
        val engine = QueryEngine.Builder(manifest)
            .snapshots(snapshotStorage)
            .events(InMemoryEventQueryStorage.of(log))
            .datasets(datasets, datasetStorage)
            .build()
        val inProcessQueries = InProcessQueryApi(engine, ReadModels.NONE)
        val queryHandler = object : ServiceRouteHandler {
            override val context: String = CONTEXT
            override val name: String = "viaQuery"
            override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
                call.queries.snapshots(cartType).list(ListQuery(MatchAllFilter, limit = 10)).toList()
                    .map { it.ref.id }
        }
        val node = HttpNode(
            manifest = manifest,
            rebuilds = true,
            log = log,
            serviceRoutes = ServiceRoutes(handlers = listOf(queryHandler), queries = inProcessQueries),
        ) { _ -> HttpQueries.of(engine, displayShared = true) }

        val ledger = InMemoryFailureLedger()
        val timers = InMemoryTimerStore()
        seedPrincipals(node, snapshotStorage, datasetStorage, ledger, timers)
        val opsClient = buildOpsClient(manifest, node, ledger, timers, inProcessQueries)
        return SweepEnv(manifest, node, opsClient, ledger)
    }

    private fun seedPrincipals(
        node: HttpNode,
        snapshotStorage: InMemoryQueryStorage,
        datasetStorage: InMemoryDatasetStorage,
        ledger: InMemoryFailureLedger,
        timers: InMemoryTimerStore,
    ) {
        val subId = SubscriptionId(CONTEXT, "audit")
        val datasetRows = principals.map { p ->
            node.post("/$CONTEXT/cart/${p.cartId}/open-cart", """{"note":"${p.cartId}"}""", p.owner, p.headers)
                .status.assert().isEqualTo(200)
            node.post(
                "/$CONTEXT/cart/${p.cartId}/add-item",
                """{"sku":"sku","quantity":${p.items}}""",
                p.owner,
                p.headers
            )
                .status.assert().isEqualTo(200)
            val ref = cartType.ref(p.tenant, p.cartId)
            snapshotStorage.save(
                SnapshotRecord(
                    ref = ref,
                    version = 2,
                    schemaFingerprint = "fp",
                    state = """{"items":${p.items},"note":"${p.cartId}"}""",
                    scope = Scope(p.owner),
                    firstEventTime = 1_000L,
                    lastEventTime = 2_000L,
                ),
            )
            runBlocking {
                ledger.replace(null, ParkedAggregate.of(subId, ref, 0, 1, "boom", 10L))
                timers.put(
                    Timer(
                        id = "$ref#remind@1",
                        owner = ref,
                        key = "remind",
                        version = 1,
                        partition = 0,
                        rule = ScheduleRule.At(1L),
                        dueAt = 1L,
                        target = ref,
                        commandType = "$CONTEXT.cart.AddItem",
                        body = """{"sku":"s","quantity":1}""",
                        sourceRequestId = "req-1",
                        sourceAppendId = "append-1",
                    ),
                )
            }
            WowJson.mapper.createObjectNode()
                .put("id", p.cartId)
                .put("tenant_id", p.tenant)
                .put("owner_id", p.owner)
                .put("items", p.items)
        }
        datasetStorage.put("sales", datasetRows)
    }

    private fun buildOpsClient(
        manifest: Manifest,
        node: HttpNode,
        ledger: InMemoryFailureLedger,
        timers: InMemoryTimerStore,
        inProcessQueries: InProcessQueryApi,
    ): WebTestClient {
        val opsAccess = OpsAggregateAccess.of(
            ModelRegistry(listOf(cartModel)),
            node.reads,
            WritePolicies.NONE,
            inProcessQueries,
        )
        val parkedRuntime = SubscriptionRuntime(
            testGroup("group"),
            node.log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(Subscription("audit", SubscriptionFilter(CONTEXT)) { error("unused") }),
        )
        val opsNode = ServiceNode(
            "shop-service",
            "ops-1",
            "ops-1.internal:9090",
            listOf(cartModel),
            manifest,
            BackendFactory {
                ContextBackends(
                    log = node.log,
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

    private fun SweepEnv.opsPost(path: String, body: String, caller: Principal): Answer =
        opsClient.post().uri(path)
            .header("X-User", caller.owner)
            .header("X-Tenant", caller.tenant)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .answer()

    private fun Answer.assertNotFound(label: String) {
        status.assert().describedAs(label).isEqualTo(404)
        body!!["code"].asString().assert().describedAs("$label code").isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    private fun streamSse(node: HttpNode, path: String, caller: Principal): Streamed {
        val result = node.client.post().uri(path)
            .header("X-User", caller.owner)
            .header("X-Tenant", caller.tenant)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue("""{"kind":"list","filter":{"op":"match-all"},"limit":20}""")
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        val body = result.responseBody.orEmpty()
        val contentType = result.responseHeaders.contentType?.toString()
        val events = body.split("\n\n").filter { it.isNotBlank() }.map { block ->
            val lines = block.lines()
            val event = lines.firstOrNull { it.startsWith("event:") }?.removePrefix("event:")?.trim()
            val id = lines.firstOrNull { it.startsWith("id:") }?.removePrefix("id:")?.trim()
            val data = lines.filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:") }
            StreamedEvent(event, id, json.readTree(data))
        }
        return Streamed(result.status.value(), contentType, events, body)
    }
}
