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

package me.ahoo.wow.spring.boot

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicAdmin
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ExecutionReceiptContext
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A saga's command to another service, and the receipt that answers it, over real topics: each carries the commit the
 * saga handled. A target that holds the request from another one parks it at its intake and answers no receipt; a receipt
 * whose handler's own command is held from another one parks the saga's aggregate under the receipts subscription.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaSagaSourceTest {
    private val bootstrapServers = WowContainers.kafka.bootstrapServers
    private val options = KafkaOptions(bootstrapServers)
    private val admin = Admin.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to bootstrapServers))
    private val topicAdmin = KafkaTopicAdmin.create(options)
    private val producer = KafkaTopicProducer.create(options)
    private val sources = CopyOnWriteArrayList<KafkaPartitionedSource>()
    private val channel = LoopbackClusterChannel()
    private val domain = SeatPlanDomain(PLANNING, SEATING)
    private val decided = CopyOnWriteArrayList<String>()
    private val commits = CopyOnWriteArrayList<CommandReceipt.Committed<*>>()
    private val rejections = CopyOnWriteArrayList<CommandReceipt.Rejected<*>>()

    private val onBooked = CommittedBinding.of(
        SeatPlanDomain.SAGA_PROCESSOR,
        "onBooked",
        BookSeat::class.java,
    ) { booked, _ ->
        commits += booked
        emptyList()
    }

    /** Sets an empty plan in place of a booking refused: a command of the saga's own service. */
    private val onRefused = RejectionBinding.of(
        SeatPlanDomain.SAGA_PROCESSOR,
        ON_REFUSED,
        BookSeat::class.java,
        derives = listOf(SetPlan::class.java),
    ) { refused, _ ->
        rejections += refused
        listOf(CommandRequest.to(insteadOf(refused.ref), SetPlan(emptyList())))
    }

    private val planner by lazy {
        node(
            PLANNING_SERVICE,
            domain.planModel,
            domain.planManifest(PLANNING_SERVICE),
            peers = listOf(
                ManifestFragment("seating-api.jar!/${PeerContracts.RESOURCE}", domain.seatManifest(SEATING_SERVICE)),
            ),
            sagas = mapOf(PLANNING to listOf(domain.saga(listOf(onRefused), listOf(onBooked)))),
        )
    }
    private val seating by lazy {
        node(
            SEATING_SERVICE,
            domain.seatModel(decided, reserving = true),
            domain.seatManifest(SEATING_SERVICE),
            serves = true,
        )
    }
    private val plans get() = planner.context(PLANNING).backends
    private val seats get() = seating.context(SEATING).backends

    private fun node(
        service: String,
        model: AggregateModel<*>,
        manifest: Manifest,
        serves: Boolean = false,
        peers: List<ManifestFragment> = emptyList(),
        sagas: Map<String, List<ProcessorBinding<*>>> = emptyMap(),
    ): ServiceNode {
        val opened = ContextBackends.of(
            log = InMemoryEventLog(SeatPlanDomain.PARTITIONS),
            checkpoints = InMemoryCheckpointStore(),
            leases = InMemoryLeaseStore(),
            ledger = InMemoryFailureLedger(),
            snapshots = null,
            reservations = InMemoryReservationStore(),
            timers = InMemoryTimerStore(),
        )
        return ServiceNode(
            service,
            "$service-1",
            "$service-1.internal:9090",
            listOf(model),
            manifest,
            BackendFactory { opened },
            channel,
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(sagas),
            contracts = ContractDirectory(manifest, peers),
            topics = SourceTopics(
                KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL).also { sources += it },
                PREFIX,
                producer,
                serves,
                topicAdmin,
                Ddl.NONE,
            ),
        ).also { channel.bind(it.address, it.forwardHandler) }
    }

    @BeforeAll
    fun start(): Unit = runBlocking {
        admin.createVisible(
            options,
            NewTopic(PREFIX + "wow.$SEATING.commands", SeatPlanDomain.PARTITIONS, 1.toShort()),
            NewTopic(RECEIPTS, SeatPlanDomain.PARTITIONS, 1.toShort()),
        )
        seating.start()
        planner.start()
        planner.topicSubscriptions.getValue(RECEIPTS).awaitStarted()
    }

    @AfterAll
    fun stop() {
        runBlocking { listOf(planner, seating).forEach { it.stop() } }
        sources.forEach { it.close() }
        topicAdmin.close()
        producer.close()
        admin.close()
    }

    private suspend fun eventually(condition: suspend () -> Boolean) = withTimeout(60.seconds) {
        while (!condition()) {
            delay(20.milliseconds)
        }
    }

    private fun plan(id: String) = domain.plan.ref(SeatPlanDomain.TENANT, id)

    private fun seat(id: String) = domain.seat.ref(SeatPlanDomain.TENANT, id)

    /** The plan [onRefused] sets when the booking of [seat] is refused. */
    private fun insteadOf(seat: AggregateRef) = plan("instead-of-${seat.id}")

    /** The request id of that, for the booking the saga sent from the first commit of [plan]. */
    private fun insteadRequestOf(plan: AggregateRef, seat: AggregateRef): String =
        ExecutionReceiptContext.compensationId(
            ExecutionId(PLANNING, "${SeatPlanDomain.SAGA_PROCESSOR}.$ON_REFUSED", plan, 1),
            domain.sagaRequestOf(plan, seat),
            insteadOf(seat),
            SetPlan::class.java,
        )

    private suspend fun ServiceNode.run(context: String, command: Command<*>) {
        val serving = context(context)
        serving.coordinator.execute(serving.models.first(), command)
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private suspend fun book(target: AggregateRef, requestId: String, source: String?, name: String = target.id) =
        seating.run(
            SEATING,
            Command(
                "c-$requestId",
                requestId,
                target,
                BookSeat(name),
                wait = WaitPlan.COMMITTED,
                sourceAppendId = source,
            ),
        )

    /** Sets [plan], whose saga books [seats], and returns the id of the commit that did, which the saga handles. */
    private suspend fun set(plan: AggregateRef, vararg seats: AggregateRef): String {
        val body = SetPlan(seats.map { it.id }, bySaga = true)
        planner.run(
            PLANNING,
            Command("c-${plan.id}", SeatPlanDomain.setRequestOf(plan), plan, body, wait = WaitPlan.COMMITTED),
        )
        return plans.log.read(plan).toList().single().appendId
    }

    private fun ParkedAggregate?.assertParkedAtOnce(source: String) = checkNotNull(this).run {
        reason.assert().contains("'$source'", "'$STORED'")
        recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        retries.assert().isEqualTo(0)
    }

    @Test
    fun `a saga's record the target holds from another source parks alone at the intake, and answers no receipt`(): Unit =
        runBlocking {
            val plan = plan("plan-held")
            val held = seat("held")
            val free = seat("free")
            book(held, domain.sagaRequestOf(plan, held), STORED)

            val source = set(plan, held, free)

            val intake = SubscriptionId(SEATING, CommandIntake.NAME)
            eventually { seats.ledger.parked(intake, held) != null }
            seats.ledger.parked(intake, held).assertParkedAtOnce(source)
            seats.ledger.parked(intake, free).assert().isNull()
            seats.log.read(held).toList().single().sourceAppendId.assert().isEqualTo(STORED)
            decided.count { it == held.id }.assert().isEqualTo(1)

            // The receipt of the other comes back with the commit it was sent from.
            eventually { commits.any { it.ref == free } }
            commits.single { it.ref == free }.run { executionId.ref to sourceAppendId }
                .assert().isEqualTo(plan to source)
            seats.log.read(free).toList().single().sourceAppendId.assert().isEqualTo(source)
            (commits.map { it.ref } + rejections.map { it.ref }).assert().doesNotContain(held)
            // Sent is all the saga knows of another service's command: its plan does not park for it.
            plans.ledger.parked(SubscriptionId(PLANNING, SeatPlanDomain.SAGA), plan).assert().isNull()
        }

    @Test
    fun `a rejection's receipt whose compensation another source holds parks the plan under the receipts at once`(): Unit =
        runBlocking {
            val receipts = SubscriptionId(PLANNING, "wow.receipts.$PLANNING")
            val conflicting = plan("plan-conflicting")
            val compensated = plan("plan-compensated")
            val (one, other) = listOf("taken-one", "taken-other").map { seat(it) }
            // Another seat took each one's name, so its booking is refused.
            listOf(one, other).forEach { book(seat("taker-of-${it.id}"), "r-taker-of-${it.id}", null, name = it.id) }
            plans.log.voidRequest(insteadOf(one), insteadRequestOf(conflicting, one), STORED)

            val source = set(conflicting, one)

            eventually { plans.ledger.parked(receipts, conflicting) != null }
            plans.ledger.parked(receipts, conflicting).assertParkedAtOnce(source)
            rejections.filter { it.ref == one }.map { it.sourceAppendId }.assert().containsExactly(source)
            plans.log.read(insteadOf(one)).toList().assert().isEmpty()

            // One held from no other commit is sent from the commit the receipt names.
            val next = set(compensated, other)
            eventually { plans.log.read(insteadOf(other)).toList().isNotEmpty() }
            plans.log.read(insteadOf(other)).toList().single().run { requestId to sourceAppendId }
                .assert().isEqualTo(insteadRequestOf(compensated, other) to next)
            plans.ledger.parked(receipts, compensated).assert().isNull()
        }

    private companion object {
        const val PREFIX = "saga-sourced."
        const val PLANNING = "planning"
        const val SEATING = "seating"
        const val PLANNING_SERVICE = "planning-service"
        const val SEATING_SERVICE = "seating-service"
        const val RECEIPTS = PREFIX + "wow.$PLANNING.receipts"
        const val ON_REFUSED = "onRefused"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
