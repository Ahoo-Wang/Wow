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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.NOT_JSON
import me.ahoo.wow.http.SecurityHeaders
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.node.AdmissionPlugins
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Suppress("LargeClass")
class ScheduleOpsRoutesTest {
    private val actions = CopyOnWriteArrayList<CommandAction>()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val orderType = AggregateType("shop", "order")

    data class CreateOrder(val amount: Int)
    class PayOrder
    data class CancelOrder(val reason: String)
    data class OrderCreated(val amount: Int)
    class OrderPaid
    data class OrderCancelled(val reason: String, val at: Long)
    class Order {
        var paid = false
        var cancelledAt: Long? = null
    }

    private val model = aggregate<Order>("shop", "order") {
        initial { Order() }
        lifecycle()
        decide<CreateOrder>(Creation.REQUIRED) { _, body ->
            schedule("payment-grace-period", ScheduleRule.after(30.minutes), CancelOrder("timeout"))
            Decision.events(OrderCreated(body.amount))
        }
        decide<PayOrder> { _, _ ->
            cancelSchedule("payment-grace-period")
            Decision.events(OrderPaid())
        }
        decide<CancelOrder> { state, body ->
            if (state.paid) reject("order.paid", "Already paid.")
            Decision.events(OrderCancelled(body.reason, now))
        }
        evolve<OrderCreated> {}
        evolve<OrderPaid> { paid = true }
        evolve<OrderCancelled> { cancelledAt = it.at }
    }

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        commands = listOf(
                            CommandManifest(
                                "CreateOrder",
                                schema = Manifest.schemaRef("CreateOrder"),
                                creation = Creation.REQUIRED
                            ),
                            CommandManifest("PayOrder", schema = Manifest.schemaRef("PayOrder")),
                            CommandManifest("CancelOrder", schema = Manifest.schemaRef("CancelOrder")),
                        ),
                        events = listOf(
                            EventManifest("OrderCreated", schema = Manifest.schemaRef("OrderCreated")),
                            EventManifest("OrderPaid", schema = Manifest.schemaRef("OrderPaid")),
                            EventManifest("OrderCancelled", schema = Manifest.schemaRef("OrderCancelled")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Order" to mapOf("type" to "object", "x-wow-class" to Order::class.java.name),
            "CreateOrder" to mapOf("type" to "object", "x-wow-class" to CreateOrder::class.java.name),
            "PayOrder" to mapOf("type" to "object", "x-wow-class" to PayOrder::class.java.name),
            "CancelOrder" to mapOf("type" to "object", "x-wow-class" to CancelOrder::class.java.name),
            "OrderCreated" to mapOf("type" to "object", "x-wow-class" to OrderCreated::class.java.name),
            "OrderPaid" to mapOf("type" to "object", "x-wow-class" to OrderPaid::class.java.name),
            "OrderCancelled" to mapOf("type" to "object", "x-wow-class" to OrderCancelled::class.java.name),
        ),
    )

    private val sweepJob = ScheduleJob("sweep", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
    private val multiTenantSweepJob =
        ScheduleJob("multi-tenant-sweep", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)
    private val shardedSweepJob = ScheduleJob("sharded-sweep", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SHARDED)
    private val tenantJob = ScheduleJob("tenant-job", ScheduleRule.Cron("0 0 6 * * *"), JobScope.TENANT)
    private val tenantDerivedJob = ScheduleJob("tenant-derived", ScheduleRule.Cron("0 0 6 * * *"), JobScope.TENANT)
    private val systemDerivedJob = ScheduleJob("system-derived", ScheduleRule.Cron("0 0 6 * * *"), JobScope.SYSTEM)

    private val authorizer = CommandAuthorizer.operational { caller, action ->
        actions += action
        if (caller.subject == "mallory") Authorization.Denied("Mallory may not.") else Authorization.Allowed
    }

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    private suspend fun startNode(
        validators: List<CommandValidator> = emptyList(),
    ): Pair<ServiceNode, InMemoryTimerStore> {
        val timers = InMemoryTimerStore()
        val backends = ContextBackends(
            log = InMemoryEventLog(partitions = 2),
            checkpoints = InMemoryCheckpointStore(),
            leases = InMemoryLeaseStore(),
            ledger = InMemoryFailureLedger(),
            snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
            timers = timers,
        )
        val node = ServiceNode(
            "shop-service",
            "n1",
            "n1:9090",
            listOf(model),
            manifest,
            BackendFactory { backends },
            ClusterChannel { _, _ -> error("A single node forwards nothing.") },
            clock = Clock.fixed(Instant.parse("2026-10-01T00:00:00Z"), ZoneOffset.UTC),
            options = ServiceNodeOptions(
                timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
            ),
            subscriptions = SubscriptionBindings(mapOf("shop" to scheduleHandlers())),
            admission = AdmissionPlugins(validators = validators),
        )
        nodes += node
        node.start()
        return node to timers
    }

    private fun scheduleHandlers(): List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.schedule(
            "OrderSaga",
            "sweep",
            sweepJob,
            derives = listOf(CancelOrder::class.java),
        ) { tick, _ ->
            listOf(CancelOrder("sweep").toCommandRequest(orderType.ref(tick.tenantId, "o-1")))
        },
        ProcessorBinding.schedule(
            "OrderSaga",
            "multiTenantSweep",
            multiTenantSweepJob,
            derives = listOf(CancelOrder::class.java),
        ) { _, _ ->
            listOf(
                CancelOrder("sweep").toCommandRequest(orderType.ref("t1", "o-1")),
                CancelOrder("sweep").toCommandRequest(orderType.ref("t2", "o-victim")),
                CancelOrder("sweep").toCommandRequest(orderType.ref(Caller.DEFAULT_TENANT, "o-default")),
            )
        },
        ProcessorBinding.schedule(
            "OrderSaga",
            "shardedSweep",
            shardedSweepJob,
            derives = listOf(CancelOrder::class.java),
        ) { _, _ ->
            listOf(
                CancelOrder("sharded").toCommandRequest(orderType.ref("t1", "o-1")),
                CancelOrder("sharded").toCommandRequest(orderType.ref("t2", "o-victim")),
            )
        },
        ProcessorBinding.schedule(
            "OrderSaga",
            "tenantJob",
            tenantJob,
            derives = listOf(CancelOrder::class.java),
        ) { tick, _ ->
            listOf(CancelOrder("tenant").toCommandRequest(orderType.ref(tick.tenantId, "o-1")))
        },
    ) + derivedScheduleHandlers()

    private fun derivedScheduleHandlers(): List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.schedule(
            "OrderSaga",
            "tenantDerived",
            tenantDerivedJob,
            derives = listOf(CreateOrder::class.java),
        ) { tick, context ->
            if (tick.aggregateIds != null) {
                context.aggregateIdsHandled()
            }
            val ids = tick.aggregateIds ?: setOf("all")
            ids.flatMap { sourceId ->
                listOf(
                    CreateOrder(10).toCommandRequest(orderType.unassigned(tick.tenantId)) {
                        requestId("auto-$sourceId")
                    },
                    CreateOrder(20).toCommandRequest(orderType.ref(tick.tenantId, "derived-$sourceId")),
                    CreateOrder(30).toCommandRequest(orderType.ref("t-other", "derived-$sourceId")),
                )
            }
        },
        ProcessorBinding.schedule(
            "OrderSaga",
            "systemDerived",
            systemDerivedJob,
            derives = listOf(CreateOrder::class.java),
        ) { tick, context ->
            if (tick.aggregateIds != null) {
                context.aggregateIdsHandled()
            }
            val ids = tick.aggregateIds ?: setOf("all")
            ids.flatMap { sourceId ->
                listOf(
                    CreateOrder(10).toCommandRequest(orderType.unassigned("t1")) { requestId("sys-$sourceId") },
                    CreateOrder(20).toCommandRequest(orderType.ref("t2", "sys-victim-$sourceId")),
                )
            }
        },
    )

    private suspend fun awaitUntil(condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                error("Condition not satisfied within timeout.")
            }
            delay(20.milliseconds)
        }
    }

    private fun client(
        node: ServiceNode,
        authorizer: CommandAuthorizer? = this.authorizer,
        options: WowHttpOptions = WowHttpOptions(),
    ): WebTestClient = WebTestClient
        .bindToRouterFunction(scheduleOpsRoutes(node.schedules, manifest, authorizer, headerCallers, options))
        .build()

    private fun WebTestClient.postOps(
        path: String,
        body: String? = "{}",
        user: String? = "alice",
        tenant: String? = null,
        crossScope: Boolean = false,
        contentType: String? = "application/json",
        space: String? = null,
    ): Answer = post().uri(path).headers { headers ->
        user?.let { headers.set("X-User", it) }
        tenant?.let { headers.set("X-Tenant", it) }
        space?.let {
            headers.set("X-Spaces", it)
            headers.set(WowHeaders.SPACE, it)
        }
        if (crossScope) headers.set("X-Admin", "true")
        contentType?.let { headers.set("Content-Type", it) }
    }.let { spec -> if (body == null) spec else spec.bodyValue(body.toByteArray()) }.answer()

    @Test
    fun `fire-timer route should authorize operationally and return structured JSON results`(): Unit = runBlocking {
        SystemCommandGroups.OPERATIONAL.actions.assert().contains(ScheduleJobs.RUN_JOB, Schedules.FIRE_TIMER)
        val (node, timers) = startNode()
        val orderRef = orderType.ref(Caller.DEFAULT_TENANT, "o-1")
        node.context("shop").coordinator.execute(
            model,
            Command(
                "c1",
                "r1",
                orderRef,
                CreateOrder(50),
                operator = Operator("admin", Caller.DEFAULT_TENANT),
                wait = WaitPlan.COMMITTED,
            ),
        )
        awaitUntil { timers.find(orderRef, "payment-grace-period")?.status == TimerStatus.PENDING }

        val web = client(node)
        val customNow = "2026-10-20T06:00:00Z"
        val fired = web.postOps(
            "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
            """{"context":"shop","aggregate":"order","tenantId":"${Caller.DEFAULT_TENANT}","id":"o-1","key":"payment-grace-period","now":"$customNow"}""",
            tenant = Caller.DEFAULT_TENANT,
        )
        fired.status.assert().isEqualTo(200)
        fired.body!!["status"].asString().assert().isEqualTo("executed")
        fired.body!!["timerStatus"].asString().assert().isEqualTo("fired")
        fired.body!!["now"].asString().assert().isEqualTo(customNow)
        fired.body!!["commands"][0]["status"].asString().assert().isEqualTo("committed")
        fired.body!!["commands"][0]["version"].asInt().assert().isEqualTo(2)

        val fireAction = actions.last()
        fireAction.type.name.assert().isEqualTo(Schedules.FIRE_TIMER)
        fireAction.isOperational.assert().isTrue()
        fireAction.ref.assert().isEqualTo(orderRef)

        val again = web.postOps(
            "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
            """{"context":"shop","aggregate":"order","id":"o-1","key":"payment-grace-period"}""",
            tenant = Caller.DEFAULT_TENANT,
        )
        again.status.assert().isEqualTo(200)
        again.body!!["status"].asString().assert().isEqualTo("not-found")
        again.body!!["timerStatus"].asString().assert().isEqualTo("fired")
    }

    @Test
    fun `fire-timer route should report parked with timerStatus parking for a PARKING timer`(): Unit = runBlocking {
        val (node, timers) = startNode()
        val orderRef = orderType.ref(Caller.DEFAULT_TENANT, "o-parking")
        node.context("shop").coordinator.execute(
            model,
            Command(
                "c-parking",
                "r-parking",
                orderRef,
                CreateOrder(50),
                operator = Operator("admin", Caller.DEFAULT_TENANT),
                wait = WaitPlan.COMMITTED,
            ),
        )
        awaitUntil { timers.find(orderRef, "payment-grace-period")?.status == TimerStatus.PENDING }
        val loaded = checkNotNull(timers.find(orderRef, "payment-grace-period"))
        timers.settle(
            listOf(
                me.ahoo.wow.spi.timer.TimerChange.of(
                    loaded,
                    loaded.copyWith(status = TimerStatus.PARKING, attempts = 3, outcome = "down"),
                ),
            ),
        ).single().assert().isTrue()

        val response = client(node).postOps(
            "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}",
            """{"context":"shop","aggregate":"order","id":"o-parking","key":"payment-grace-period"}""",
            tenant = Caller.DEFAULT_TENANT,
        )
        response.status.assert().isEqualTo(200)
        response.body!!["status"].asString().assert().isEqualTo("parked")
        response.body!!["timerStatus"].asString().assert().isEqualTo("parking")
    }

    @Test
    fun `run-job route should authorize operationally and return structured JSON results`(): Unit = runBlocking {
        val (node, _) = startNode()
        val orderRef = orderType.ref(Caller.DEFAULT_TENANT, "o-1")
        node.context("shop").coordinator.execute(
            model,
            Command(
                "c1",
                "r1",
                orderRef,
                CreateOrder(50),
                operator = Operator("admin", Caller.DEFAULT_TENANT),
                wait = WaitPlan.COMMITTED,
            ),
        )
        val web = client(node)
        val customNow = "2026-10-20T06:00:00Z"
        val run = web.postOps(
            "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}",
            """{"context":"shop","job":"sweep","tenantId":"${Caller.DEFAULT_TENANT}","aggregateIds":["o-1"],"now":"$customNow"}""",
            tenant = Caller.DEFAULT_TENANT,
            crossScope = true,
        )
        run.status.assert().isEqualTo(200)
        run.body!!["status"].asString().assert().describedAs(run.body.toString()).isEqualTo("executed")
        run.body!!["now"].asString().assert().isEqualTo(customNow)
        run.body!!["filteredOut"].asInt().assert().isEqualTo(0)
        run.body!!["commands"][0]["status"].asString().assert().isEqualTo("committed")

        val runAction = actions.last()
        runAction.type.name.assert().isEqualTo(ScheduleJobs.RUN_JOB)
        runAction.isOperational.assert().isTrue()
        runAction.ref.assert().isEqualTo(ScheduleJobs.typeOf("shop").ref(Caller.DEFAULT_TENANT, "sweep"))

        val disabled = web.postOps(
            "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}",
            """{"context":"shop","job":"tenant-job"}""",
            tenant = "t-other",
        )
        disabled.status.assert().isEqualTo(200)
        disabled.body!!["status"].asString().assert().isEqualTo("disabled")
        SecurityHeaders.DEFAULTS.forEach { (name, value) ->
            run.headers.getFirst(name).assert().describedAs(name).isEqualTo(value)
        }
    }

    @Test
    fun `run-job route on a due slot should return dispatched with the committed TickJob command (#9026, #8995)`(): Unit =
        runBlocking {
            val (node, timers) = startNode()
            val instanceRef = ScheduleJobModel.refOf("shop", "sweep")
            awaitUntil { timers.find(instanceRef, ScheduleJobs.TICK_KEY) != null }
            val existing = timers.find(instanceRef, ScheduleJobs.TICK_KEY)!!
            val dueAt = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
            timers.settle(
                listOf(
                    TimerChange(
                        existing,
                        existing.copyWith(
                            status = TimerStatus.PENDING,
                            slot = 1L,
                            slotDueAt = dueAt,
                            dueAt = dueAt + 60_000,
                        ),
                    ),
                ),
            ).single().assert().isTrue()

            val web = client(node)
            val answer = web.postOps(
                "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}",
                """{"context":"shop","job":"sweep"}""",
                tenant = Caller.DEFAULT_TENANT,
                crossScope = true,
            )
            answer.status.assert().isEqualTo(200)
            answer.body!!["status"].asString().assert().isEqualTo("dispatched")
            answer.body!!["commands"].size().assert().isEqualTo(1)
            answer.body!!["commands"][0]["commandType"].asString().assert().isEqualTo(ScheduleJobs.TICK_JOB)
            answer.body!!["commands"][0]["status"].asString().assert().isEqualTo("committed")
            SecurityHeaders.DEFAULTS.forEach { (name, value) ->
                answer.headers.getFirst(name).assert().describedAs(name).isEqualTo(value)
            }
            timers.find(instanceRef, ScheduleJobs.TICK_KEY)!!.slot.assert().isEqualTo(2L)
        }

    @Test
    fun `routes should enforce authentication, operational authorization, and tenant isolation`(): Unit = runBlocking {
        val (node, _) = startNode()
        val web = client(node)
        val runPath = "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}"
        val firePath = "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}"

        web.postOps(runPath, """{"context":"shop","job":"sweep"}""", user = null).status.assert().isEqualTo(401)
        web.postOps(
            firePath,
            """{"context":"shop","aggregate":"order","id":"o-1","key":"k"}""",
            user = null,
        ).status.assert().isEqualTo(401)

        client(node, authorizer = null)
            .postOps(runPath, """{"context":"shop","job":"sweep"}""", crossScope = true)
            .status.assert().isEqualTo(403)
        client(node, authorizer = CommandAuthorizer { _, _ -> Authorization.Allowed })
            .postOps(firePath, """{"context":"shop","aggregate":"order","id":"o-1","key":"k"}""")
            .status.assert().isEqualTo(403)

        web.postOps(runPath, """{"context":"shop","job":"sweep"}""", user = "mallory", crossScope = true).let {
            it.status.assert().isEqualTo(403)
            it.body!!["detail"].asString().assert().isEqualTo("Mallory may not.")
        }
        web.postOps(
            firePath,
            """{"context":"shop","aggregate":"order","id":"o-1","key":"k"}""",
            user = "mallory",
        ).status.assert().isEqualTo(403)

        web.postOps(
            runPath,
            """{"context":"shop","job":"sweep","tenantId":"other"}""",
            tenant = "t1",
        ).status.assert().isEqualTo(403)
        web.postOps(
            firePath,
            """{"context":"shop","aggregate":"order","tenantId":"other","id":"o-1","key":"k"}""",
            tenant = "t1",
        ).status.assert().isEqualTo(404)

        web.postOps(
            runPath,
            """{"context":"shop","job":"sweep","tenantId":"other"}""",
            tenant = "t1",
            crossScope = true,
        ).status.assert().isEqualTo(200)
    }

    @Test
    fun `routes should enforce strict input validation and reject unknown targets`(): Unit = runBlocking {
        val (node, _) = startNode()
        val web = client(node)
        val runPath = "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}"
        val firePath = "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}"

        web.postOps(
            "$runPath?now=2026-10-20T00:00:00Z",
            """{"context":"shop","job":"sweep"}""",
        ).status.assert().isEqualTo(400)
        web.postOps(runPath, """{"context":"shop","job":"sweep"}""", contentType = null).status.assert().isEqualTo(415)

        listOf(
            null,
            "",
            "{}",
            "[]",
            "{",
            """{"context":"shop","job":""}""",
            """{"context":"shop","job":1}""",
            """{"context":"shop","job":"sweep","now":"not-an-instant"}""",
            """{"context":"shop","job":"sweep","now":12345}""",
            """{"context":"shop","job":"sweep","aggregateIds":[]}""",
            """{"context":"shop","job":"sweep","aggregateIds":[""]}""",
            """{"context":"shop","job":"sweep","aggregateIds":[123]}""",
            """{"context":"shop","job":"sweep","aggregateIds":"o-1"}""",
            """{"context":"shop","job":"sweep","partition":-1}""",
            """{"context":"shop","job":"sweep","partition":9999999999999}""",
            """{"context":"shop","job":"sweep","partition":"0"}""",
            """{"context":"shop","job":"sweep","partition":0}""",
        ).forEach { invalid ->
            val answer = web.postOps(runPath, invalid, crossScope = true)
            answer.status.assert().describedAs("run-job body: $invalid").isEqualTo(400)
            answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }

        NOT_JSON.forEach { (body, detail) ->
            web.postOps(runPath, body, crossScope = true).body!!["detail"].asString().assert().describedAs(body)
                .isEqualTo("The body $detail")
        }

        web.postOps(
            runPath,
            """{"context":"unknown","job":"sweep"}""",
            crossScope = true,
        ).status.assert().isEqualTo(404)
        web.postOps(
            runPath,
            """{"context":"shop","job":"missing"}""",
            crossScope = true,
        ).status.assert().isEqualTo(404)
        web.postOps(
            runPath,
            """{"context":"shop","job":"missing","tenantId":"t1"}""",
            tenant = "t1",
            crossScope = true,
        ).status.assert().isEqualTo(404)
        web.postOps(
            firePath,
            """{"context":"shop","aggregate":"missing","id":"1","key":"k"}""",
        ).status.assert().isEqualTo(404)
    }

    @Test
    fun `routes should accept explicit null optionals, default route wiring, and serialize error violations`(): Unit =
        runBlocking {
            val validator = CommandValidator { command ->
                if (command.body is CancelOrder) {
                    listOf(Violation("reason", "not.allowed", "Cancellation blocked by policy"))
                } else {
                    emptyList()
                }
            }
            val (node, _) = startNode(validators = listOf(validator))
            val runPath = "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}"

            // Default scheduleOpsRoutes(ops, manifest) uses CallerResolver.ANONYMOUS and denies with 403 without an authorizer.
            val defaultWeb = WebTestClient.bindToRouterFunction(scheduleOpsRoutes(node.schedules, manifest)).build()
            defaultWeb.postOps(
                runPath,
                """{"context":"shop","job":"sweep","tenantId":"${Caller.DEFAULT_TENANT}"}""",
                user = null,
            ).status.assert().isEqualTo(403)

            // Explicit JSON nulls for optional fields are treated as absent, and validation violations serialize.
            val web = client(node)
            val answer = web.postOps(
                runPath,
                """{"context":"shop","job":"sweep","tenantId":null,"aggregateIds":null,"partition":null,"now":null}""",
                tenant = Caller.DEFAULT_TENANT,
                crossScope = true,
            )
            answer.status.assert().isEqualTo(200)
            answer.body!!["status"].asString().assert().isEqualTo("executed")
            val command = answer.body!!["commands"][0]
            command["status"].asString().assert().isEqualTo("rejected")
            command["error"]["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            command["error"]["violations"].size().assert().isEqualTo(1)
            command["error"]["violations"][0]["path"].asString().assert().isEqualTo("reason")
        }

    @Test
    fun `run-job should refuse confined callers a non-tenant or unknown job, naming their tenant or not`(): Unit =
        runBlocking {
            val (node, _) = startNode()
            createOrder(node, "t1", "o-1")
            createOrder(node, "t2", "o-victim")
            createOrder(node, Caller.DEFAULT_TENANT, "o-default")
            val web = client(node)
            val runPath = "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}"

            // Tenant-confined callers on SYSTEM, SHARDED, or unknown jobs are refused 403 with or without own tenantId.
            listOf(
                """{"context":"shop","job":"multi-tenant-sweep"}""" to "t1",
                """{"context":"shop","job":"multi-tenant-sweep","tenantId":null}""" to "t1",
                """{"context":"shop","job":"multi-tenant-sweep","tenantId":"t1"}""" to "t1",
                """{"context":"shop","job":"multi-tenant-sweep"}""" to Caller.DEFAULT_TENANT,
                """{"context":"shop","job":"multi-tenant-sweep","tenantId":null}""" to Caller.DEFAULT_TENANT,
                """{"context":"shop","job":"multi-tenant-sweep","tenantId":"${Caller.DEFAULT_TENANT}"}""" to Caller.DEFAULT_TENANT,
                """{"context":"shop","job":"sharded-sweep"}""" to "t1",
                """{"context":"shop","job":"sharded-sweep","partition":0}""" to "t1",
                """{"context":"shop","job":"sharded-sweep","partition":0,"tenantId":"t1"}""" to "t1",
                """{"context":"shop","job":"sharded-sweep","partition":0}""" to Caller.DEFAULT_TENANT,
                """{"context":"shop","job":"missing"}""" to "t1",
                """{"context":"shop","job":"missing","tenantId":"t1"}""" to "t1",
                """{"context":"unknown","job":"multi-tenant-sweep"}""" to "t1",
                """{"context":"unknown","job":"multi-tenant-sweep","tenantId":"t1"}""" to "t1",
            ).forEach { (body, tenant) ->
                val answer = web.postOps(runPath, body, tenant = tenant)
                answer.status.assert().describedAs("body=$body tenant=$tenant").isEqualTo(403)
                val problem = answer.body!!
                problem["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                problem["detail"].asString().assert().contains("confined to tenant '$tenant'")
            }
            actions.assert().isEmpty()
            // No handler ran, whose commands would have cancelled the orders.
            listOf("t1" to "o-1", "t2" to "o-victim", Caller.DEFAULT_TENANT to "o-default").forEach { (tenant, id) ->
                versionOf(node, tenant, id).assert().isEqualTo(1)
            }

            // Confined caller explicitly naming another tenant on a TENANT job is also refused 403.
            web.postOps(runPath, """{"context":"shop","job":"tenant-job","tenantId":"t2"}""", tenant = "t1").let {
                it.status.assert().isEqualTo(403)
                it.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }
            actions.assert().isEmpty()
        }

    @Test
    fun `run-job should allow confined callers their tenant's jobs and unconfined ones any job`(): Unit =
        runBlocking {
            val (node, _) = startNode()
            createOrder(node, "t1", "o-1")
            createOrder(node, "t2", "o-victim")
            createOrder(node, Caller.DEFAULT_TENANT, "o-default")
            val web = client(node)

            // Unconfined caller naming a tenant on SYSTEM/SHARDED executes only that tenant's commands.
            val scopedSystemBody = web.postRunJobOk(
                """{"context":"shop","job":"multi-tenant-sweep","tenantId":"t1"}""",
                tenant = "t1",
                crossScope = true,
            )
            scopedSystemBody["filteredOut"].asInt().assert().isEqualTo(2)
            scopedSystemBody["commands"].toList().map { it["aggregate"]["tenantId"].asString() }
                .assert().containsExactly("t1")

            val scopedShardedBody = web.postRunJobOk(
                """{"context":"shop","job":"sharded-sweep","partition":0,"tenantId":"t1"}""",
                tenant = "t1",
                crossScope = true,
            )
            scopedShardedBody["filteredOut"].asInt().assert().isEqualTo(1)
            scopedShardedBody["commands"].toList().map { it["aggregate"]["tenantId"].asString() }
                .assert().containsExactly("t1")

            // Confined caller on a TENANT job may omit tenantId or explicitly name its own tenant.
            web.postRunJobOk("""{"context":"shop","job":"tenant-job","tenantId":"t1"}""", tenant = "t1")

            // Unconfined system operator omitting tenantId runs across all tenants and authorizes against DEFAULT_TENANT.
            val systemRunBody = web.postRunJobOk(
                """{"context":"shop","job":"multi-tenant-sweep"}""",
                tenant = "t1",
                crossScope = true,
            )
            systemRunBody["filteredOut"].asInt().assert().isEqualTo(0)
            val systemCommands = systemRunBody["commands"].toList()
            systemCommands.map { it["aggregate"]["tenantId"].asString() }
                .assert().containsExactlyInAnyOrder("t1", "t2", Caller.DEFAULT_TENANT)
            // Victim aggregates in t2 and DEFAULT_TENANT were untouched (version 1 -> 2) by t1's earlier scoped runs.
            systemCommands.single { it["aggregate"]["tenantId"].asString() == "t2" }["version"].asInt()
                .assert().isEqualTo(2)
            systemCommands.single { it["aggregate"]["tenantId"].asString() == Caller.DEFAULT_TENANT }["version"].asInt()
                .assert().isEqualTo(2)
            actions.last().ref.assert().isEqualTo(
                ScheduleJobs.typeOf("shop").ref(Caller.DEFAULT_TENANT, "multi-tenant-sweep"),
            )

            val shardedRunBody = web.postRunJobOk(
                """{"context":"shop","job":"sharded-sweep","partition":0}""",
                tenant = "t1",
                crossScope = true,
            )
            shardedRunBody["filteredOut"].asInt().assert().isEqualTo(0)
            shardedRunBody["commands"].toList().map { it["aggregate"]["tenantId"].asString() }
                .assert().containsExactlyInAnyOrder("t1", "t2")
        }

    /** The timer of a job's instance runs the job: a caller confined to one tenant fires that of its own jobs alone. */
    @Test
    fun `fire-timer should refuse a confined caller the timer of a job that runs for every tenant, and no other`(): Unit =
        runBlocking {
            val (node, timers) = startNode()
            createOrder(node, Caller.DEFAULT_TENANT, "o-1")
            awaitUntil { timers.find(ScheduleJobModel.refOf("shop", "sweep"), ScheduleJobs.TICK_KEY) != null }
            val web = client(node)
            val path = "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}"
            fun bodyOf(aggregate: String, id: String, key: String = ScheduleJobs.TICK_KEY, context: String = "shop") =
                """{"context":"$context","aggregate":"$aggregate","tenantId":"(0)","id":"$id","key":"$key"}"""

            val shard = ScheduleJobModel.shardRef("shop", "sharded-sweep", 0, 2).id
            listOf(
                bodyOf("schedule", "sweep") to "sweep",
                bodyOf("schedule", shard) to shard,
                bodyOf("schedule", "missing") to "missing",
                bodyOf("schedule", "sweep", context = "unknown") to "sweep",
            ).forEach { (body, id) ->
                val refused = web.postOps(path, body, tenant = Caller.DEFAULT_TENANT)
                refused.status.assert().describedAs(body).isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.body["detail"].asString().assert().isEqualTo(
                    "Caller confined to tenant '(0)' may not fire the timer 'tick' of job '$id', which concerns every " +
                        "tenant: it takes a caller that may act across scopes.",
                )
            }
            actions.assert().isEmpty()

            // As before: a business aggregate's timer, and a tenant's own job, by a caller of that tenant.
            web.postOps(path, bodyOf("order", "o-1", "payment-grace-period"), tenant = Caller.DEFAULT_TENANT).let {
                it.status.assert().isEqualTo(200)
                it.body!!["status"].asString().assert().isEqualTo("executed")
            }
            web.postOps(path, bodyOf("schedule", "tenant-job"), tenant = Caller.DEFAULT_TENANT).let {
                it.status.assert().isEqualTo(200)
                it.body!!["status"].asString().assert().isEqualTo("not-found")
            }
            // A caller that may act across scopes fires the job's timer.
            web.postOps(path, bodyOf("schedule", "sweep"), crossScope = true).let {
                it.status.assert().isEqualTo(200)
                it.body!!["status"].asString().assert().isEqualTo("executed")
            }
        }

    @Test
    fun `a timer and a tenant's job are kept to callers that reach them, before anyone authorizes them`(): Unit =
        runBlocking {
            val (node, timers) = startNode()
            createOrder(node, "t1", "o-1", Scope("bob"))
            awaitUntil { timers.find(orderType.ref("t1", "o-1"), "payment-grace-period") != null }
            val jobs = ScheduleJobs.typeOf("shop")
            // The instance of t1's job is in the space s1; t2 has never enabled the job, so it has none.
            val inSpace = object : StateReads by StateReads.NONE {
                override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode>? = when (ref) {
                    jobs.ref("t1", "tenant-job") -> stateOf(ref, Scope(spaceId = "s1"))
                    orderType.ref("t1", "o-1") -> stateOf(ref, Scope("bob"))
                    else -> null
                }
            }
            val access = OpsAggregateAccess.of(node.registry, inSpace, WritePolicies.NONE)
            val web = WebTestClient.bindToRouterFunction(
                scheduleOpsRoutes(node.schedules, manifest, authorizer, headerCallers, access = access),
            ).build()
            val firePath = "${OpsPaths.SCHEDULES}/${OpsPaths.FIRE_TIMER}"
            val runPath = "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}"
            fun timer(id: String) = """{"context":"shop","aggregate":"order","id":"$id","key":"payment-grace-period"}"""
            val job = """{"context":"shop","job":"tenant-job"}"""

            // Another owner's order, and one that is not there, answer alike.
            listOf("o-1", "o-none").forEach { id ->
                val hidden = web.postOps(firePath, timer(id), user = "alice", tenant = "t1")
                hidden.status.assert().describedAs(id).isEqualTo(404)
                hidden.body!!["detail"].asString().assert()
                    .isEqualTo("No schedule 'payment-grace-period' exists for shop.order/t1/$id.")
            }
            // A caller in another space runs neither the job's instance there nor one no one enabled.
            listOf("t1", "t2").forEach { tenant ->
                val hidden = web.postOps(runPath, job, tenant = tenant, space = "s2")
                hidden.status.assert().describedAs(tenant).isEqualTo(404)
                hidden.body!!["detail"].asString().assert()
                    .isEqualTo("Context 'shop' has no @OnSchedule job 'tenant-job'.")
            }
            actions.assert().isEmpty()
            versionOf(node, "t1", "o-1").assert().isEqualTo(1)

            // The job belongs to its tenant: an owner of no space runs it, and one of its space does.
            listOf("t1" to null, "t1" to "s1", "t2" to null).forEach { (tenant, space) ->
                val run = web.postOps(runPath, job, tenant = tenant, space = space)
                run.status.assert().describedAs("$tenant $space").isEqualTo(200)
                run.body!!["status"].asString().assert().isEqualTo("disabled")
            }
            val fired = web.postOps(firePath, timer("o-1"), user = "bob", tenant = "t1")
            fired.status.assert().isEqualTo(200)
            fired.body!!["status"].asString().assert().isEqualTo("executed")
        }

    @Test
    fun `run-job should refuse a caller that may read a tenant's job but not change it`(): Unit = runBlocking {
        val (node, timers) = startNode()
        createOrder(node, "t1", "o-1")
        enableTenantJob(node, "t1")
        awaitUntil { timers.find(ScheduleJobModel.refOf("shop", "tenant-job", "t1"), ScheduleJobs.TICK_KEY) != null }
        val access = OpsAggregateAccess { _, _, write -> !write }
        val web = WebTestClient.bindToRouterFunction(
            scheduleOpsRoutes(node.schedules, manifest, authorizer, headerCallers, access = access),
        ).build()
        val body = """{"context":"shop","job":"tenant-job"}"""

        val refused = web.postOps("${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}", body, tenant = "t1")
        refused.status.assert().isEqualTo(403)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.body["detail"].asString().assert().isEqualTo("Caller may not run job 'tenant-job' in tenant 't1'.")
        // No authorizer was asked, and no handler ran, whose command would have cancelled the order.
        actions.assert().isEmpty()
        versionOf(node, "t1", "o-1").assert().isEqualTo(1)

        // The same request of a caller that may change the job does both.
        client(node).postRunJobOk(body, tenant = "t1")["status"].asString().assert().isEqualTo("executed")
        actions.single().type.name.assert().isEqualTo(ScheduleJobs.RUN_JOB)
        versionOf(node, "t1", "o-1").assert().isEqualTo(2)
    }

    @Test
    fun `run-job with aggregateIds should allow opted-in derived creations within tenant while keeping #11507 boundaries intact`(): Unit =
        runBlocking {
            val (node, _) = startNode()
            enableJob(node, "tenant-derived", "t1")
            val web = client(node)
            val runPath = "${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}"

            // Confined caller on SYSTEM derived job is STILL refused 403 even with aggregateIds and own tenantId.
            val refusedSystem = web.postOps(
                runPath,
                """{"context":"shop","job":"system-derived","tenantId":"t1","aggregateIds":["a-1"]}""",
                tenant = "t1",
            )
            refusedSystem.status.assert().isEqualTo(403)
            refusedSystem.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            actions.assert().isEmpty()

            // Confined caller on TENANT derived job in own tenant succeeds: unassigned + child creations pass,
            // cross-tenant command is still dropped by tenantFilter.
            val tenantAnswer = web.postRunJobOk(
                """{"context":"shop","job":"tenant-derived","tenantId":"t1","aggregateIds":["a-1"]}""",
                tenant = "t1",
            )
            tenantAnswer["status"].asString().assert().isEqualTo("executed")
            tenantAnswer["filteredOut"].asInt().assert().isEqualTo(1)
            val tenantCommands = tenantAnswer["commands"].toList()
            tenantCommands.size.assert().isEqualTo(2)
            tenantCommands.map { it["aggregate"]["tenantId"].asString() }.assert().containsExactly("t1", "t1")
            tenantCommands.map { it["status"].asString() }.assert().containsExactly("committed", "committed")
            tenantCommands[1]["aggregate"]["id"].asString().assert().isEqualTo("derived-a-1")

            // Unconfined caller on SYSTEM derived job scoped to t1: unassigned creation in t1 passes, t2 dropped.
            val sysAnswer = web.postRunJobOk(
                """{"context":"shop","job":"system-derived","tenantId":"t1","aggregateIds":["a-1"]}""",
                tenant = "t1",
                crossScope = true,
            )
            sysAnswer["status"].asString().assert().isEqualTo("executed")
            sysAnswer["filteredOut"].asInt().assert().isEqualTo(1)
            val sysCommands = sysAnswer["commands"].toList()
            sysCommands.size.assert().isEqualTo(1)
            sysCommands.single()["aggregate"]["tenantId"].asString().assert().isEqualTo("t1")
            sysCommands.single()["status"].asString().assert().isEqualTo("committed")

            // OpsAggregateAccess still blocks a caller in another space from running tenant-derived with aggregateIds.
            val jobs = ScheduleJobs.typeOf("shop")
            val inSpace = object : StateReads by StateReads.NONE {
                override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode>? =
                    if (ref == jobs.ref("t1", "tenant-derived")) stateOf(ref, Scope(spaceId = "s1")) else null
            }
            val scopedWeb = WebTestClient.bindToRouterFunction(
                scheduleOpsRoutes(
                    node.schedules,
                    manifest,
                    authorizer,
                    headerCallers,
                    access = OpsAggregateAccess.of(node.registry, inSpace, WritePolicies.NONE),
                ),
            ).build()
            scopedWeb.postOps(
                runPath,
                """{"context":"shop","job":"tenant-derived","tenantId":"t1","aggregateIds":["a-1"]}""",
                tenant = "t1",
                space = "s2",
            ).status.assert().isEqualTo(404)
        }

    /** Enables `tenant-job` in [tenant], where it is off until then. */
    private suspend fun enableTenantJob(node: ServiceNode, tenant: String) = enableJob(node, "tenant-job", tenant)

    /** Enables [job] in [tenant], where it is off until then. */
    private suspend fun enableJob(node: ServiceNode, job: String, tenant: String) {
        val context = node.context("shop")
        val instance = ScheduleJobModel.refOf("shop", job, tenant)
        val enabled = context.coordinator.execute(
            context.models.first { it.type == instance.type },
            Command(
                "c-enable-$job-$tenant",
                "r-enable-$job-$tenant",
                instance,
                EnableJob.of(job),
                operator = Operator("seed", tenant),
                wait = WaitPlan.COMMITTED,
            ),
        )
        enabled.error.assert().isNull()
    }

    private fun stateOf(ref: AggregateRef, scope: Scope): Snapshot<JsonNode> =
        Snapshot.of(ref, 1, scope, emptyMap(), false, null, 0, 0, HttpJson.mapper.createObjectNode())

    /** The version of the order [id] of [tenant] in [node]'s log. */
    private suspend fun versionOf(node: ServiceNode, tenant: String, id: String): Int =
        node.context("shop").backends.log.read(orderType.ref(tenant, id)).toList().last().version

    private fun WebTestClient.postRunJobOk(body: String, tenant: String, crossScope: Boolean = false) =
        postOps("${OpsPaths.SCHEDULES}/${OpsPaths.RUN_JOB}", body, tenant = tenant, crossScope = crossScope).let {
            it.status.assert().isEqualTo(200)
            it.body!!
        }

    private suspend fun createOrder(node: ServiceNode, tenant: String, id: String, scope: Scope = Scope.NONE) {
        node.context("shop").coordinator.execute(
            model,
            Command(
                "c-$tenant-$id",
                "r-$tenant-$id",
                orderType.ref(tenant, id),
                CreateOrder(100),
                scope = scope,
                operator = Operator("seed", tenant),
                wait = WaitPlan.COMMITTED,
            ),
        )
    }
}
