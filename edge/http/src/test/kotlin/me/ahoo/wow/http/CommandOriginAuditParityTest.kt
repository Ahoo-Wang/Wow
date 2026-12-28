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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Principle L44 parity: every command origin — authenticated HTTP, anonymous HTTP, in-process [InProcessCommandClient],
 * Saga derivation, aggregate Timer, scheduled Job, and Command Topic intake — stamps who (`operator`), when
 * (`commitTime`), and why (`commandId`, `requestId`, and `causation` when derived) in the committed stream.
 */
class CommandOriginAuditParityTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val alice = Caller.of(tenantId = TENANT, scope = Scope("alice"), subject = "alice")
    private val aliceOperator = Operator.of("alice", TENANT)

    @AfterEach
    fun stopNodes(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    @Test
    fun `every command origin and anonymous stamps operator, commitTime, commandId and requestId`(): Unit = runBlocking {
        verifyHttpAuthenticated()
        verifyHttpAnonymous()
        verifyInProcessCommandClient()
        verifyInternalPortCalls()
        verifySagaTimerAndScheduledJob()
        verifyCommandTopicIntake()
    }

    private suspend fun verifyHttpAuthenticated() {
        val node = HttpNode()
        val before = System.currentTimeMillis()
        val answer = node.post(
            "/shop/cart/c-http/add-item",
            """{"sku":"apple","quantity":1}""",
            user = "alice",
            headers = mapOf(WowHeaders.REQUEST_ID to "req-http-1"),
        )
        val after = System.currentTimeMillis()
        answer.status.assert().isEqualTo(200)
        val stream = node.log.read(cartType.ref(TENANT, "c-http")).toList().single()
        stream.assertAudit(
            origin = "HTTP",
            expectedOperator = aliceOperator,
            before = before,
            after = after,
            expectedRequestId = "req-http-1",
            expectedCommandId = answer.body!!["commandId"].asString(),
        )
    }

    private suspend fun verifyHttpAnonymous() {
        val node = HttpNode(callers = CallerResolver.ANONYMOUS)
        val before = System.currentTimeMillis()
        val answer = node.post(
            "/shop/cart/c-anon/add-item",
            """{"sku":"apple","quantity":1}""",
            user = null,
            headers = mapOf(WowHeaders.REQUEST_ID to "req-anon-1"),
        )
        val after = System.currentTimeMillis()
        answer.status.assert().isEqualTo(200)
        val stream = node.log.read(cartType.ref(Caller.DEFAULT_TENANT, "c-anon")).toList().single()
        stream.assertAudit(
            origin = "Anonymous HTTP",
            expectedOperator = null,
            before = before,
            after = after,
            expectedRequestId = "req-anon-1",
            expectedCommandId = answer.body!!["commandId"].asString(),
        )
    }

    private suspend fun verifyInProcessCommandClient() {
        val node = HttpNode()
        val client = InProcessCommandClient(node.gateway).of(alice)
        val before = System.currentTimeMillis()
        val result = client.wait(
            CommandRequest.builder(AddItem("pear", 2))
                .to(cartType.ref(TENANT, "c-client"))
                .requestId("req-client-1")
                .wait(WaitPlan.COMMITTED)
                .build(),
        )
        val after = System.currentTimeMillis()
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val stream = node.log.read(cartType.ref(TENANT, "c-client")).toList().single()
        stream.assertAudit(
            origin = "InProcessCommandClient",
            expectedOperator = aliceOperator,
            before = before,
            after = after,
            expectedRequestId = "req-client-1",
            expectedCommandId = result.commandId,
        )
    }

    private suspend fun verifyInternalPortCalls() {
        val node = HttpNode()
        val internal = WebTestClient.bindToRouterFunction(
            callRoutes(cartManifest(), node.gateway, DeclaredServices.resolver(TENANT)),
        ).build()

        // 1. Internal synchronous call on behalf of a user (`Wow-Call` with `CallRequest`).
        val userCallHeader = CallHeaders.format(
            CallContext("call-user", TENANT, Scope("alice"), null, aliceOperator, request = CallRequest()),
        )
        val beforeUser = System.currentTimeMillis()
        val userAnswer = internal.post().uri("/$CONTEXT/cart/c-call-user/add-item")
            .header(WowHeaders.SERVICE, "billing")
            .header(WowHeaders.CALL, userCallHeader)
            .header(WowHeaders.REQUEST_ID, "req-call-user")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"sku":"peach","quantity":1}""")
            .answer()
        val afterUser = System.currentTimeMillis()
        userAnswer.status.assert().isEqualTo(200)
        node.log.read(cartType.ref(TENANT, "c-call-user")).toList().single().assertAudit(
            origin = "Internal port (user call)",
            expectedOperator = aliceOperator,
            before = beforeUser,
            after = afterUser,
            expectedRequestId = "req-call-user",
            expectedCommandId = userAnswer.body!!["commandId"].asString(),
        )

        // 2. Internal synchronous call as the calling service itself (`Wow-Call` with `isOwn == true`).
        val svcOperator = Operator.of("service:billing", TENANT)
        val svcCausation = Causation("root-billing-1", "billing.invoice/$TENANT/inv-1@1")
        val svcCallHeader = CallHeaders.format(
            CallContext("call-svc", TENANT, Scope("alice"), svcCausation, svcOperator),
        )
        val beforeSvc = System.currentTimeMillis()
        val svcAnswer = internal.post().uri("/$CONTEXT/cart/c-call-svc/add-item")
            .header(WowHeaders.SERVICE, "billing")
            .header(WowHeaders.CALL, svcCallHeader)
            .header(WowHeaders.REQUEST_ID, "req-call-svc")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"sku":"plum","quantity":1}""")
            .answer()
        val afterSvc = System.currentTimeMillis()
        svcAnswer.status.assert().isEqualTo(200)
        val svcStream = node.log.read(cartType.ref(TENANT, "c-call-svc")).toList().single()
        svcStream.assertAudit(
            origin = "Internal port (service call)",
            expectedOperator = svcOperator,
            before = beforeSvc,
            after = afterSvc,
            expectedRequestId = "req-call-svc",
            expectedCommandId = svcAnswer.body!!["commandId"].asString(),
        )
        svcStream.causation.assert().isEqualTo(svcCausation)
    }

    private suspend fun verifySagaTimerAndScheduledJob() {
        val log = InMemoryEventLog(partitions = 2)
        val job = ScheduleJob.of("sweep", ScheduleRule.Cron("* * * * * *"), JobScope.SYSTEM)
        val node = startDerivedNode(log, job)

        val before = System.currentTimeMillis()
        val root = node.gateway.execute(
            ServerCommandRequest(
                context = CONTEXT,
                aggregate = "cart",
                command = "OpenCart",
                body = CommandBody.of("""{"note":"origin"}"""),
                caller = alice,
                aggregateId = "c-root",
                requestId = "req-root-1",
                wait = WaitPlan.COMMITTED,
            ),
        )
        root.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val sagaRef = cartType.ref(TENANT, "c-saga")
        val timerRef = cartType.ref(TENANT, "c-timer")
        val jobRef = cartType.ref(TENANT, "c-job")
        eventually {
            listOf(sagaRef, timerRef, jobRef).all { log.read(it).toList().isNotEmpty() }
        }
        val after = System.currentTimeMillis()
        log.read(sagaRef).toList().first().apply {
            assertAudit("Saga derivation", aliceOperator, before, after)
            causation!!.correlationId.assert().isEqualTo(root.commandId)
        }
        log.read(timerRef).toList().first().apply {
            assertAudit("Aggregate Timer", aliceOperator, before, after)
            causation!!.correlationId.assert().isEqualTo(root.commandId)
        }
        log.read(jobRef).toList().first().apply {
            assertAudit("Scheduled Job", Operator.system(ScheduleJobs.COMPONENT), before, after)
            causation.assert().isNotNull()
        }
    }

    private suspend fun startDerivedNode(log: InMemoryEventLog, job: ScheduleJob): ServiceNode {
        val backends = BackendFactory {
            ContextBackends(
                log = log,
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                timers = InMemoryTimerStore(),
            )
        }
        val channel = LoopbackClusterChannel()
        return ServiceNode(
            "shop-service",
            "node-1",
            "node-1.internal:9090",
            listOf(timedCartModel()),
            timedCartManifest(job),
            backends,
            channel,
            options = fastNodeOptions().copyWith(
                timers = TimerOptions(pollInterval = 20.milliseconds, lookahead = 2.seconds, claimTtl = 5.seconds),
            ),
            subscriptions = SubscriptionBindings(mapOf(CONTEXT to timedCartProcessors(job))),
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
            it.start()
        }
    }

    private fun timedCartModel() = aggregate<Cart>(CONTEXT, "cart") {
        initial { Cart() }
        decide<OpenCart>(Creation.REQUIRED) { _, body ->
            schedule(
                "follow-up",
                ScheduleRule.After(0),
                AddItem("timed", 1),
                cartType.ref(command.ref.tenantId, "c-timer"),
            )
            Decision.events(CartOpened(body.note))
        }
        decide<AddItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemAdded(body.sku, body.quantity)) }
        decide<Checkout> { _, _ -> Decision.NoOp }
        alias<Checkout>("$CONTEXT.cart.CloseCart")
        evolve<CartOpened> { note = it.note }
        evolve<ItemAdded> { items += it.quantity }
    }

    private fun timedCartProcessors(job: ScheduleJob): List<ProcessorBinding<*>> = listOf(
        ProcessorBinding.saga(
            "CartSaga",
            "onOpened",
            Cart::class.java,
            aggregates = listOf("$CONTEXT.cart"),
            derives = listOf(AddItem::class.java),
        ) { stateEvent, _ ->
            if (stateEvent.events.any { it is CartOpened }) {
                listOf(CommandRequest.to(cartType.ref(stateEvent.ref.tenantId, "c-saga"), AddItem("derived", 1)))
            } else {
                emptyList()
            }
        },
        ProcessorBinding.schedule(
            "CartJobs",
            "onSweep",
            job,
            derives = listOf(AddItem::class.java),
        ) { _, _ ->
            listOf(CommandRequest.to(cartType.ref(TENANT, "c-job"), AddItem("swept", 1)))
        },
    )

    private fun timedCartManifest(job: ScheduleJob): Manifest {
        val base = cartManifest()
        val ctx = base.contexts.single()
        return base.copyWith(
            contexts = listOf(
                ctx.copyWith(
                    commands = SystemCommands.jobs(CONTEXT),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            "CartSaga.onOpened",
                            SubscriptionKind.SAGA,
                            SubscriptionSource(CONTEXT, listOf("cart")),
                            FunctionManifest(FunctionKind.SAGA, CONTEXT, "CartSaga", "onOpened"),
                        ),
                        SubscriptionManifest(
                            "CartJobs.onSweep",
                            SubscriptionKind.SAGA,
                            SubscriptionSource(CONTEXT, listOf(ScheduleJobs.AGGREGATE)),
                            FunctionManifest(FunctionKind.SAGA, CONTEXT, "CartJobs", "onSweep"),
                            job = JobManifest(job.name, job.rule.expression, job.rule.timeZone, job.scope),
                        ),
                    ),
                ),
            ),
        )
    }

    private suspend fun verifyCommandTopicIntake() {
        val prefix = "audit"
        val stockContext = "stock"
        val itemType = AggregateType(stockContext, "item")
        val topics = InMemoryTopics(2).also { it.create("$prefix.$stockContext.commands", 2) }
        val channel = LoopbackClusterChannel()
        val stockManifest = stockManifestOf(stockContext)
        val salesManifest = cartManifest()
        val itemModel = aggregate<Cart>(stockContext, "item") {
            lifecycle()
            initial { Cart() }
            decide<AddItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemAdded(body.sku, body.quantity)) }
            evolve<ItemAdded> { items += it.quantity }
        }
        val stockNode = startTopicNode(
            "stock-service",
            "stock-1",
            listOf(itemModel),
            stockManifest,
            channel,
            SourceTopics(topics, prefix, topics, intake = true),
        )
        val salesNode = startTopicNode(
            "shop-service",
            "sales-1",
            listOf(cartModel),
            salesManifest,
            channel,
            SourceTopics(topics, prefix, topics),
            ContractDirectory(salesManifest, listOf(ManifestFragment("stock", stockManifest))),
        )

        val before = System.currentTimeMillis()
        val relayed = salesNode.gateway.execute(
            ServerCommandRequest(
                context = stockContext,
                aggregate = "item",
                command = "AddItem",
                body = CommandBody.of("""{"sku":"orange","quantity":3}"""),
                caller = alice,
                aggregateId = "i-topic",
                requestId = "req-topic-1",
                wait = WaitPlan.COMMITTED.within(10.seconds),
            ),
        )
        val after = System.currentTimeMillis()
        relayed.status.assert().describedAs("Relayed command: $relayed").isEqualTo(CommandResult.Status.SUCCEEDED)

        val stream = stockNode.context(stockContext).log.read(itemType.ref(TENANT, "i-topic")).toList().single()
        stream.assertAudit(
            origin = "Command Topic intake",
            expectedOperator = aliceOperator,
            before = before,
            after = after,
            expectedRequestId = "req-topic-1",
            expectedCommandId = relayed.commandId,
        )
    }

    private suspend fun startTopicNode(
        service: String,
        name: String,
        models: List<me.ahoo.wow.kernel.AggregateModel<*>>,
        manifest: Manifest,
        channel: LoopbackClusterChannel,
        topics: SourceTopics,
        contracts: ContractDirectory = ContractDirectory(manifest),
    ): ServiceNode = ServiceNode(
        service,
        name,
        "$name.internal:9090",
        models,
        manifest,
        InMemoryBackends(2),
        channel,
        remoteSignals = { origin, signal, _ ->
            nodes.firstOrNull { it.node == origin.node }?.waits?.signal(signal)
        },
        options = fastNodeOptions(),
        contracts = contracts,
        topics = topics,
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
        it.start()
    }

    private fun stockManifestOf(stockContext: String) = Manifest(
        service = ServiceInfo("stock-service"),
        contexts = listOf(
            ContextManifest(
                name = stockContext,
                aggregates = listOf(
                    AggregateManifest(
                        name = "item",
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        commands = listOf(
                            CommandManifest(
                                name = "AddItem",
                                schema = Manifest.schemaRef("AddItem"),
                                creation = Creation.ALLOWED,
                                routes = CommandRoutes.of(stockContext, "item", "AddItem", Creation.ALLOWED, false),
                            ),
                        ),
                        events = listOf(EventManifest("ItemAdded", schema = Manifest.schemaRef("ItemAdded"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "AddItem" to mapOf(CLASS_KEYWORD to AddItem::class.java.name, "type" to "object"),
            "ItemAdded" to mapOf(CLASS_KEYWORD to ItemAdded::class.java.name, "type" to "object"),
            "Cart" to mapOf(CLASS_KEYWORD to Cart::class.java.name, "type" to "object"),
        ),
    )

    private fun EventStreamRecord.assertAudit(
        origin: String,
        expectedOperator: Operator?,
        before: Long,
        after: Long,
        expectedRequestId: String? = null,
        expectedCommandId: String? = null,
    ) {
        operator.assert().describedAs("$origin operator").isEqualTo(expectedOperator)
        commitTime.assert().describedAs("$origin commitTime").isBetween(before, after)
        commandId.isNotBlank().assert().describedAs("$origin commandId").isTrue()
        requestId.isNotBlank().assert().describedAs("$origin requestId").isTrue()
        expectedCommandId?.let { commandId.assert().describedAs("$origin commandId").isEqualTo(it) }
        expectedRequestId?.let { requestId.assert().describedAs("$origin requestId").isEqualTo(it) }
    }

    private suspend fun eventually(condition: suspend () -> Boolean) {
        withTimeout(10.seconds) {
            while (!condition()) {
                delay(20.milliseconds)
            }
        }
    }
}
