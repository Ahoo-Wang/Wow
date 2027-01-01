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
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.http.ops.OpsPaths
import me.ahoo.wow.http.ops.QueryIndexDrop
import me.ahoo.wow.http.ops.QueryIndexDrops
import me.ahoo.wow.http.ops.parkedRoutes
import me.ahoo.wow.http.ops.queryIndexRoutes
import me.ahoo.wow.http.ops.scheduleOpsRoutes
import me.ahoo.wow.http.ops.subscriptionRoutes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Command, read, service-route, and parked-ops authorizers share one [Authorization] type and one denial-code rule
 * (#8562): giving the same [Authorization.Denied] with an application code to each — including through an in-process
 * `call.queries` read inside a service route — produces the exact same problem response.
 */
class AuthorizationParityTest {
    private val summaryRoute = ServiceRouteManifest(
        name = "summary",
        route = RouteManifest("GET", "/$CONTEXT/summary"),
    )
    private val queryRoute = ServiceRouteManifest(
        name = "viaQuery",
        route = RouteManifest("GET", "/$CONTEXT/via-query"),
    )

    private val summaryHandler = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "summary"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any = mapOf("ok" to true)
    }

    private val queryHandler = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = "viaQuery"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
            call.queries.snapshots(cartType).list(ListQuery(MatchAllFilter, limit = 10)).toList()
    }

    private fun manifest(): Manifest {
        val base = queryManifest()
        val context = base.contexts.single()
        return base.copyWith(contexts = listOf(context.copyWith(routes = listOf(summaryRoute, queryRoute))))
    }

    private fun parkedRetry(manifest: Manifest, denial: Authorization.Denied): Answer = WebTestClient
        .bindToRouterFunction(
            parkedRoutes(
                ParkedOps.of(emptyList()),
                manifest,
                CommandAuthorizer.operational { _, _ -> denial },
                headerCallers,
            ) { _, _ -> null },
        )
        .build()
        .post().uri("${OpsPaths.PARKED}/${OpsPaths.RETRY}")
        .header("X-User", OPERATOR)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"c-1"}""",
        )
        .answer()

    private fun assertSameProblem(denial: Authorization.Denied, expectedStatus: Int, expectedTitle: String? = null) {
        val manifest = manifest()
        val engine = QueryEngine.Builder(manifest)
            .snapshots(InMemoryQueryStorage())
            .readAuthorizers(listOf(ReadAuthorizer { _, _ -> denial }))
            .build()
        val inProcessQueries = InProcessQueryApi(engine, ReadModels.NONE)
        val node = HttpNode(
            manifest = manifest,
            authorizer = CommandAuthorizer { _, _ -> denial },
            serviceRoutes = ServiceRoutes(
                handlers = listOf(summaryHandler, queryHandler),
                authorizers = listOf(
                    ServiceRouteAuthorizer { _, action ->
                        if (action.name == "summary") denial else Authorization.Allowed
                    },
                ),
                queries = inProcessQueries,
            ),
            queries = { HttpQueries.of(engine, displayShared = true) },
        )

        val parked = parkedRetry(manifest, denial)

        val command = node.post("/$CONTEXT/cart/c-1/add-item", """{"sku":"s-1","quantity":1}""")
        val snapshotQuery = node.post(
            "/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query",
            """{"kind":"list","filter":{"op":"match-all"}}""",
        )
        val describe = node.get("/$CONTEXT/cart/${QueryRoutes.SNAPSHOT}/query")
        val stateRead = node.get("/$CONTEXT/cart/c-1/state")
        val serviceRoute = node.get("/$CONTEXT/summary")
        val serviceRouteViaQuery = node.get("/$CONTEXT/via-query")

        val answers = listOf(command, snapshotQuery, describe, stateRead, serviceRoute, serviceRouteViaQuery, parked)
        answers.forEach { answer ->
            answer.status.assert().withFailMessage { answer.body.toString() }.isEqualTo(expectedStatus)
            val body = checkNotNull(answer.body)
            body["code"].asString().assert().isEqualTo(denial.code)
            body["detail"].asString().assert().isEqualTo(denial.message)
            if (expectedTitle != null) {
                body["title"].asString().assert().isEqualTo(expectedTitle)
            }
        }
        val titles = answers.map { it.body!!["title"].asString() }
        titles.distinct().assert().hasSize(1)
    }

    @Test
    fun `an undeclared application denial code answers identically across commands, reads, routes and ops`() {
        assertSameProblem(
            denial = Authorization.Denied.of("Only clerks may access.", "shop.clerks-only"),
            expectedStatus = 422,
        )
    }

    @Test
    fun `a context-declared application denial code answers identically across commands, reads, routes and ops`() {
        assertSameProblem(
            denial = Authorization.Denied.of("Only clerks may access.", CART_EMPTY),
            expectedStatus = 409,
            expectedTitle = "The cart has no item.",
        )
    }

    @Test
    @Suppress("LongMethod") // Pins all six custom and operator route authorization call sites (#10383).
    fun `an authorizer that throws allows nothing on custom and operator routes`() {
        val manifest = manifest()
        val routeAuthCalls = AtomicInteger()
        val cmdAuthCalls = AtomicInteger()
        val throwingRouteAuthorizer = ServiceRouteAuthorizer { _, _ ->
            routeAuthCalls.incrementAndGet()
            error("route authorizer failed")
        }
        val throwingCommandAuthorizer = CommandAuthorizer.operational { _, _ ->
            cmdAuthCalls.incrementAndGet()
            error("command authorizer failed")
        }

        val summaryCalled = AtomicBoolean(false)
        val dropsCalled = AtomicBoolean(false)
        val jobCalled = AtomicBoolean(false)

        // 1. ServiceRoutes (custom route).
        val serviceNodeHttp = HttpNode(
            manifest = manifest,
            serviceRoutes = ServiceRoutes(
                handlers = listOf(
                    object : ServiceRouteHandler {
                        override val context: String = CONTEXT
                        override val name: String = "summary"
                        override suspend fun handle(call: RouteCall, request: RouteRequest): Any {
                            summaryCalled.set(true)
                            return mapOf("ok" to true)
                        }
                    },
                    queryHandler,
                ),
                authorizers = listOf(throwingRouteAuthorizer),
            ),
        )
        val serviceAnswer = serviceNodeHttp.get("/$CONTEXT/summary")
        serviceAnswer.status.assert().isEqualTo(500)
        summaryCalled.get().assert().isFalse()
        routeAuthCalls.get().assert().isEqualTo(1)

        // 2 & 3. ParkedRoutes (list -> readable, retry -> authorize).
        val cartRef = AggregateType(CONTEXT, "cart").ref(TENANT, "c-1")
        val ledger = InMemoryFailureLedger()
        val subscriptionId = SubscriptionId(CONTEXT, "sub")
        runBlocking {
            ledger.replace(
                null,
                ParkedAggregate.of(subscriptionId, cartRef, 0, 1, "boom", 1L),
            )
        }
        val parkedRuntime = SubscriptionRuntime(
            testGroup("group"),
            InMemoryEventLog(partitions = 2),
            InMemoryCheckpointStore(),
            ledger,
            listOf(Subscription("sub", SubscriptionFilter(CONTEXT)) { error("unused") }),
        )
        val parkedClient = WebTestClient.bindToRouterFunction(
            parkedRoutes(
                ParkedOps.of(listOf(parkedRuntime)),
                manifest,
                throwingCommandAuthorizer,
                headerCallers,
            ) { _, _ -> null },
        ).build()

        val parkedList = parkedClient.post().uri("${OpsPaths.PARKED}/${OpsPaths.LIST}")
            .header("X-User", OPERATOR)
            .header("X-Admin", "true")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{}")
            .answer()
        parkedList.status.assert().isEqualTo(500)
        parkedList.body?.toString().orEmpty().assert().doesNotContain("c-1")
        cmdAuthCalls.get().assert().isEqualTo(1)

        val parkedRetry = parkedClient.post().uri("${OpsPaths.PARKED}/${OpsPaths.RETRY}")
            .header("X-User", OPERATOR)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                """{"subscription":"$CONTEXT.sub","context":"$CONTEXT","aggregate":"cart","tenantId":"$TENANT","id":"c-1"}""",
            )
            .answer()
        parkedRetry.status.assert().isEqualTo(500)
        runBlocking { ledger.parked(subscriptionId, cartRef) }!!.request.assert().isNull()
        cmdAuthCalls.get().assert().isEqualTo(2)

        // 4, 5 & 6. SubscriptionRoutes, QueryIndexRoutes, ScheduleOpsRoutes.
        val timers = InMemoryTimerStore()
        runBlocking {
            timers.put(
                Timer(
                    id = "$cartRef#remind@1",
                    owner = cartRef,
                    key = "remind",
                    version = 1,
                    partition = 0,
                    rule = ScheduleRule.At(1L),
                    dueAt = 1L,
                    target = cartRef,
                    commandType = "$CONTEXT.cart.AddItem",
                    body = """{"sku":"s-1","quantity":1}""",
                    sourceRequestId = "req-1",
                    sourceAppendId = "append-1",
                ),
            ).assert().isTrue()
        }
        val opsNode = ServiceNode(
            "shop-service",
            "node-1",
            "node-1.internal:9090",
            listOf(cartModel),
            manifest,
            BackendFactory {
                ContextBackends(
                    log = InMemoryEventLog(partitions = 2),
                    checkpoints = InMemoryCheckpointStore(),
                    leases = InMemoryLeaseStore(),
                    ledger = InMemoryFailureLedger(),
                    snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                    timers = timers,
                )
            },
            ClusterChannel { _, _ -> error("A single node forwards nothing.") },
            subscriptions = SubscriptionBindings(
                mapOf(
                    CONTEXT to listOf(
                        ProcessorBinding.schedule(
                            "Sweeper",
                            "sweep",
                            ScheduleJob("sweep", ScheduleRule.Cron("0 0 6 1 1 *"), JobScope.SYSTEM),
                        ) { _, _ ->
                            jobCalled.set(true)
                            emptyList()
                        },
                    ),
                ),
            ),
        )
        val opsClient = WebTestClient.bindToRouterFunction(
            subscriptionRoutes(NodeSampler(opsNode), manifest, throwingRouteAuthorizer, headerCallers)
                .and(
                    queryIndexRoutes(
                        QueryIndexDrops {
                            dropsCalled.set(true)
                            QueryIndexDrop.Dropped(emptyList())
                        },
                        manifest,
                        throwingCommandAuthorizer,
                        headerCallers,
                    ),
                )
                .and(scheduleOpsRoutes(opsNode.schedules, manifest, throwingCommandAuthorizer, headerCallers)),
        ).build()

        val subscriptions = opsClient.get().uri(OpsPaths.SUBSCRIPTIONS)
            .header("X-User", OPERATOR)
            .header("X-Admin", "true")
            .answer()
        subscriptions.status.assert().isEqualTo(500)
        subscriptions.body?.toString().orEmpty().assert().doesNotContain("subscriptions")
        routeAuthCalls.get().assert().isEqualTo(2)

        val dropIndexes = opsClient.post().uri("${OpsPaths.QUERY_INDEXES}/${OpsPaths.DROP_UNPLANNED}")
            .header("X-User", OPERATOR)
            .header("X-Admin", "true")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"aggregate":"$CONTEXT.cart"}""")
            .answer()
        dropIndexes.status.assert().isEqualTo(500)
        dropsCalled.get().assert().isFalse()
        cmdAuthCalls.get().assert().isEqualTo(3)

        val runJob = opsClient.post().uri("${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}")
            .header("X-User", OPERATOR)
            .header("X-Admin", "true")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"context":"$CONTEXT","job":"sweep"}""")
            .answer()
        runJob.status.assert().isEqualTo(500)
        jobCalled.get().assert().isFalse()
        cmdAuthCalls.get().assert().isEqualTo(4)

        val fireTimer = opsClient.post().uri("${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}")
            .header("X-User", OPERATOR)
            .header("X-Admin", "true")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"context":"$CONTEXT","aggregate":"cart","id":"c-1","key":"remind"}""")
            .answer()
        fireTimer.status.assert().isEqualTo(500)
        runBlocking { timers.find(cartRef, "remind") }!!.status.assert().isEqualTo(TimerStatus.PENDING)
        cmdAuthCalls.get().assert().isEqualTo(5)
    }
}
