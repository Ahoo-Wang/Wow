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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ClusterStream
import me.ahoo.wow.runtime.cluster.ForwardCommand
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.PartitionedRouter
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.schedule.ShardedJobs
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ExecutionDeadline
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Targeted branch coverage for #11185 / #11059 refusal proofs, sharded/job gateway refusals, `CommandGateway`
 * defensive `UnprovenRefusalException` handling, expired `ExecutionDeadline` routing, `CommandIntake` edge guards,
 * and `InheritedWaits.call` with known answers and wait contexts.
 */
class HopProvenRefusalsCoverageTest {
    data class Reserve(val quantity: Int)
    data class BodyNamed(val id: String)
    data class Reserved(val quantity: Int)
    class ItemState {
        var reserved: Int = 0
    }

    private val item = AggregateType("stock", "item")
    private val service = Caller(subject = "service:sales", service = true)
    private val root = Causation("root-1", "sales.order/acme/o-1@1")
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)

    private fun itemModel() = aggregate<ItemState>("stock", "item") {
        initial { ItemState() }
        decide<Reserve>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
        decide<BodyNamed>(Creation.ALLOWED) { _, _ -> Decision.events(Reserved(1)) }
        aggregateId<BodyNamed> { it.id }
        evolve<Reserved> { reserved += it.quantity }
    }

    private fun ownerModel() = aggregate<ItemState>("stock", "profile") {
        ownership(Ownership.OWNER)
        id(AggregateIdSource.OWNER)
        initial { ItemState() }
        decide<Reserve>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
        evolve<Reserved> { reserved += it.quantity }
    }

    private fun ownCall(
        id: String?,
        requestId: String,
        tenant: String = Caller.DEFAULT_TENANT,
        context: String = "shop",
        aggregate: String = ScheduleJobs.AGGREGATE,
        command: String = ScheduleJobs.ENABLE_JOB,
        body: Any = EnableJob(sweep.name),
        expectedVersion: Int? = null,
    ) = ServerCommandRequest(
        context = context,
        aggregate = aggregate,
        command = command,
        body = CommandBody.Value(body),
        caller = service,
        aggregateId = id,
        requestId = requestId,
        expectedVersion = expectedVersion,
        call = CallContext(
            "call-$requestId",
            tenant,
            Scope("alice"),
            root,
            Operator("alice", tenant),
            actingTenant = tenant,
        ),
    )

    @Test
    fun `N3 - unsharded bad job name proves at COMMITTED while sharded job refusals stay at ACCEPTED even after shards commit`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 2)
        val jobModel = ScheduleJobModel.model("shop", listOf(sweep))
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("shop-service", "node-1"),
        )
        val refuse = java.util.concurrent.atomic.AtomicBoolean(false)
        val gateway = CommandGateway(
            ModelRegistry(listOf(jobModel)),
            mapOf("shop" to coordinator),
            validators = listOf(
                CommandValidator {
                    if (refuse.get()) listOf(Violation.of("name", "Rule", "refused")) else emptyList()
                },
            ),
            committed = CommittedRequests.of(log),
            policies = WritePolicies.NONE,
            fanOut = ShardedJobs.of(mapOf("shop" to listOf(sweep)), mapOf("shop" to 2)),
        )
        try {
            // Unsharded invalid job name: own call proves at COMMITTED; external caller stays ACCEPTED.
            val ownBadName = gateway.execute(ownCall(id = "sweep#0", requestId = "r-job-1"))
            ownBadName.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            ownBadName.hop.stage.assert().isEqualTo(Stage.COMMITTED)
            ownBadName.error!!.code.assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)

            val extBadName = gateway.execute(ownCall(id = "sweep#0", requestId = "r-job-2").copyWith(call = null))
            extBadName.hop.stage.assert().isEqualTo(Stage.ACCEPTED)

            // Sharded job commits shards; retry refused by validator or ShardedJobs.problemOf stays ACCEPTED.
            gateway.execute(ownCall(id = sweep.name, requestId = "r-sh-committed"))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            refuse.set(true)
            val valRefused = gateway.execute(ownCall(id = sweep.name, requestId = "r-sh-committed"))
            valRefused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            valRefused.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            refuse.set(false)

            val ownShard = gateway.execute(ownCall(id = sweep.name, requestId = "r-sh-1", expectedVersion = 1))
            ownShard.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            ownShard.hop.stage.assert().isEqualTo(Stage.ACCEPTED)

            // N8: form refusals (unreadable body, unknown command, malformed TickJob) on sharded job stay ACCEPTED.
            listOf(
                ownCall(id = sweep.name, requestId = "r-sh-committed")
                    .copyWith(body = CommandBody.Bytes("""{"unknown":1}""".toByteArray())),
                ownCall(id = sweep.name, requestId = "r-sh-committed", command = "UnknownJobCommand"),
                ownCall(id = sweep.name, requestId = "r-sh-tick", command = ScheduleJobs.TICK_JOB)
                    .copyWith(body = CommandBody.Bytes("""{"unknown":1}""".toByteArray())),
            ).forEach { req ->
                val refused = gateway.execute(req)
                refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                refused.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            }
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `CommandGateway catches UnprovenRefusalException defensively as FAILED COMMAND_UNKNOWN`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val model = itemModel()
            val coordinator = WaitCoordinator(
                Executor(Kernel(log)),
                WaitRegistry(),
                SubscriptionDirectory.NONE,
                { _, _, _ -> },
                Origin("stock-service", "node-1"),
            )
            val throwingValidator = CommandValidator { throw UnprovenRefusalException(FrameworkCodes.COMMAND_INVALID) }
            val gateway = CommandGateway(
                ModelRegistry(listOf(model)),
                mapOf("stock" to coordinator),
                validators = listOf(throwingValidator),
                committed = CommittedRequests.of(log),
                policies = WritePolicies.NONE,
            )
            try {
                val res = gateway.execute(
                    ownCall("i-1", "r-unp", "acme", "stock", "item", "Reserve", Reserve(1)),
                )
                res.status.assert().isEqualTo(CommandResult.Status.FAILED)
                res.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            } finally {
                coordinator.join()
                coordinator.close()
            }
        }

    @Test
    fun `RefusalProofs handles owner keyRefOf, NUL ids, oversized committed or voided, and admitIfLocatable`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val model = itemModel()
        val owned = ownerModel()
        val proofs = RefusalProofs(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)))
        val err = ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "bad")

        owned.keyRefOf(owned.type.unassigned("acme"), Scope.NONE).isAssigned.assert().isFalse()
        owned.keyRefOf(owned.type.unassigned("acme"), Scope("alice")).id.assert().isEqualTo("alice")

        val nulCmd = Command("c-nul", "r-\u0000", item.ref("acme", "i-1"), Reserve(1), causation = root)
        proofs.prove(model, "stock.item.Reserve", nulCmd, err).assert().isInstanceOf(RefusalProof.Known::class.java)

        // Oversized requestId already committed -> Routed to committed ref; already voided -> Known.
        val overId = "r-" + "a".repeat(300)
        Kernel(log).execute(model, Command("c-prev", overId, item.ref("acme", "i-over"), Reserve(1)))
        val overCmd = Command("c-over", overId, item.unassigned("acme"), Reserve(1), causation = root)
        val routed = proofs.prove(model, "stock.item.Reserve", overCmd, err, creation = Creation.ALLOWED)
        routed.assert().isInstanceOf(RefusalProof.Routed::class.java)
        (routed as RefusalProof.Routed).command.ref.id.assert().isEqualTo("i-over")

        val overVoidId = "r-" + "v".repeat(300)
        log.voidRequest(item.ref("acme", "i-v"), overVoidId, null)
        proofs.prove(model, "stock.item.Reserve", overCmd.copyWith(requestId = overVoidId), err, Creation.ALLOWED)
            .assert().isInstanceOf(RefusalProof.Known::class.java)

        // admitIfLocatable: idFromBody and OWNER without owner stay refused; id-less creation routes.
        val req = ownCall(null, "r-loc", "acme", "stock", "item", "BodyNamed", BodyNamed("b-1"))
        val facts = Facts(req, "c-loc", TenantPolicy.fixed(emptyMap()), Clock.systemUTC())
        val refused = facts.refuse(FrameworkCodes.COMMAND_INVALID, "invalid")
        val bodyDraft = Command("c-b", "r-b", item.unassigned("acme"), BodyNamed("b-1"), causation = root)
        proofs.admitIfLocatable(model, model.commandType(BodyNamed::class.java), bodyDraft, refused, facts, null)
            .assert().isInstanceOf(Admission.Refused::class.java)
        val ownerDraft = Command("c-o", "r-o", owned.type.unassigned("acme"), Reserve(1), causation = root)
        proofs.admitIfLocatable(owned, owned.commandType(Reserve::class.java), ownerDraft, refused, facts, null)
            .assert().isInstanceOf(Admission.Refused::class.java)
        val idlessDraft = Command("c-i", "r-i", item.unassigned("acme"), Reserve(1), causation = root)
        proofs.admitIfLocatable(model, model.commandType(Reserve::class.java), idlessDraft, refused, facts, null)
            .assert().isInstanceOf(Admission.Admitted::class.java)
    }

    @Test
    fun `PartitionedRouter withdraws expired ExecutionDeadline before connect and on connect failure`():
        Unit = runBlocking {
        val model = itemModel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val leases = InMemoryLeaseStore()
        val group = LeaseGroup("stock-service", "stock")
        val options = fastOptions(forwardTimeout = 10.seconds)
        val now = 1_000_000L
        val clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC)
        val failConnect = object : ClusterChannel {
            override val answerGrace: Duration get() = 100.milliseconds
            override fun isConnected(address: String): Boolean = false
            override suspend fun connect(address: String) = throw IOException("down")
            override fun tryReserve(address: String): ClusterStream? = null
            override suspend fun reserve(address: String): ClusterStream = error("unused")
            override suspend fun forward(address: String, request: ForwardCommand): ForwardReply = error("unused")
        }
        val owner1 = PartitionOwnership(group, "node-1", "http://node-1:8080", 4, leases, options)
        val owner2 = PartitionOwnership(group, "node-2", "http://node-2:8080", 4, leases, options)
        val router = PartitionedRouter(listOf(owner2), failConnect, options, clock = clock)
        try {
            owner1.start()
            owner2.start()
            val expected = Hrw.assignment(listOf("node-1", "node-2"), 4)
            eventually(15.seconds) {
                owner2.routes.owners.mapValues { it.value.node } == expected
            }
            val id = generateSequence(0) { it + 1 }.map { "item-$it" }
                .first { Partitioner.partitionOf(item.ref("acme", it), 4) in owner1.owned }
            val cmd = Command("c-exp", "r-exp", item.ref("acme", id), Reserve(1))
            val expired = withContext(ExecutionDeadline(now - 1)) {
                router.route(model, cmd, null) { error("must not run locally") }
            }
            expired.committed.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        } finally {
            owner1.stop()
            owner2.stop()
            scope.cancel()
        }
    }

    @Test
    fun `CommandIntake refuse, ServiceCommandAdmission voided retry, and InheritedWaits known call branches`():
        Unit = runBlocking {
        val log = InMemoryEventLog()
        val model = itemModel()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("stock-service", "node-1"),
        )
        try {
            val topics = InMemoryTopics(1)
            val sourceTopics = SourceTopics(topics, "", topics, intake = true)
            val admission = admissionOf(
                creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
                validators = listOf(CommandValidator { listOf(Violation.of("quantity", "Rule", "bad")) }),
            )
            // Non-server-owned validator refusal on voided request hits RefusedRetry.Voided.
            log.voidRequest(item.ref("acme", "i-v"), "r-nonown-void", null)
            val nonOwn = Command("c-no", "r-nonown-void", item.ref("acme", "i-v"), Reserve(1))
            val adm = admission.admit(model, nonOwn, "acme", coordinator, isServerOwn = false)
            adm.assert().isInstanceOf(AdmittedCommand.Refused::class.java)
            (adm as AdmittedCommand.Refused).error.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)

            // proveUnread with blank id / blank requestId stays Refused.
            val baseWire = ClusterCodec.wire("stock.item.Reserve", nonOwn)
            val blankWire = baseWire.copyWith(id = " ", requestId = " ")
            val err = ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "blank")
            admission.proveUnread(model, null, blankWire, err, isServerOwn = true)
                .assert().isInstanceOf(AdmittedCommand.Refused::class.java)

            // CommandIntake refuse: server-owned without replyTo throws UnprovenRefusalException for unknown aggregate.
            val intake = CommandIntake("stock", listOf(model), coordinator, sourceTopics, admission)
            val unknownAgg = ClusterCodec.wire(
                "stock.gone.Reserve",
                Command("c-g", "r-g", AggregateType("stock", "gone").ref("acme", "g-1"), Reserve(1), causation = root),
            )
            assertThrows<UnprovenRefusalException> { runBlocking { intake.execute(unknownAgg, null) } }

            // Blank id on record with replyTo settles without throwing UnprovenRefusalException.
            val blankId = unknownAgg.copyWith(id = " ", replyTo = ReplyTo("sales", "S", item.ref("acme", "o-1"), 1, 0))
            intake.execute(blankId, null)

            // InheritedWaits.call with known answer and non-null wait context.
            val fn = FunctionInfo(FunctionKind.COMMAND, "stock", "item", "Reserve")
            val known = KnownAnswer(CommandOutcome.Unchanged(1), fn)
            val wait = WaitContext(
                "w-k",
                Origin("sales", "n-1"),
                listOf(Hop.committed("stock")),
                System.currentTimeMillis() + 60_000L,
            )
            val answered = coordinator.call(model, nonOwn, wait, known)
            answered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        } finally {
            coordinator.join()
            coordinator.close()
        }
    }

    @Test
    fun `RefusalProofs passes reachesWholeTenant when proving a redelivered derived ownerless creation`(): Unit =
        runBlocking {
            val log = InMemoryEventLog()
            val model = itemModel()
            val created = Command(
                "c-tr-1",
                "r-tr-1",
                item.ref("acme", "i-tr"),
                Reserve(1),
                scope = Scope("alice"),
                causation = root,
            )
            Kernel(log).execute(model, created).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            val proofs = RefusalProofs(CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)))
            val derivedRetry = Command(
                "c-tr-2",
                "r-tr-1",
                item.unassigned("acme"),
                Reserve(1),
                scope = Scope.NONE,
                causation = root,
            )
            val routed = proofs.prove(
                model,
                "stock.item.Reserve",
                derivedRetry,
                ErrorInfo(FrameworkCodes.COMMAND_INVALID, "bad"),
                creation = Creation.ALLOWED,
            )
            routed.assert().isInstanceOf(RefusalProof.Routed::class.java)
            (routed as RefusalProof.Routed).command.ref.id.assert().isEqualTo("i-tr")
        }
}
