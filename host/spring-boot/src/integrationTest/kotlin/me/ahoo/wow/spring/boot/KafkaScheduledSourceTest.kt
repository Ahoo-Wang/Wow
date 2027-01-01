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
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicAdmin
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.runtime.cluster.CallerWire
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.FireTimerRequest
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.TriggerStatus
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.timer.TimerOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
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
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A timer's command to another service, over a real command topic: the record carries the commit that set the schedule,
 * so a target that holds its request from another one parks it at the intake, at once and alone. A record that says a
 * caller sent it names no such commit, whatever it writes.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaScheduledSourceTest {
    private val kafka = WowContainers.newKafka().also { it.start() }
    private val options = KafkaOptions(kafka.bootstrapServers)
    private val admin = Admin.create(
        mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)
    )
    private val topicAdmin = KafkaTopicAdmin.create(options)
    private val producer = KafkaTopicProducer.create(options)
    private val sources = CopyOnWriteArrayList<KafkaPartitionedSource>()
    private val channel = LoopbackClusterChannel()
    private val domain = SeatPlanDomain(PLANNING, SEATING)
    private val decided = CopyOnWriteArrayList<String>()
    private val intake = SubscriptionId(SEATING, CommandIntake.NAME)

    private val planner by lazy {
        node(
            PLANNING_SERVICE,
            domain.planModel,
            domain.planManifest(PLANNING_SERVICE),
            serves = false,
            peers = listOf(
                ManifestFragment("seating-api.jar!/${PeerContracts.RESOURCE}", domain.seatManifest(SEATING_SERVICE)),
            ),
        )
    }
    private val seating by lazy {
        node(SEATING_SERVICE, domain.seatModel(decided, reserving = false), domain.seatManifest(SEATING_SERVICE))
    }
    private val seats get() = seating.context(SEATING).backends

    private fun node(
        service: String,
        model: AggregateModel<*>,
        manifest: Manifest,
        serves: Boolean = true,
        peers: List<ManifestFragment> = emptyList(),
    ): ServiceNode {
        val opened = ContextBackends.of(
            log = InMemoryEventLog(SeatPlanDomain.PARTITIONS),
            checkpoints = InMemoryCheckpointStore(),
            leases = InMemoryLeaseStore(),
            ledger = InMemoryFailureLedger(),
            snapshots = null,
            reservations = null,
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
            options = fastNodeOptions().copyWith(timers = TimerOptions(pollInterval = 20.milliseconds)),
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
            NewTopic(COMMANDS, SeatPlanDomain.PARTITIONS, 1.toShort()),
            NewTopic(PREFIX + "wow.$PLANNING.receipts", SeatPlanDomain.PARTITIONS, 1.toShort()),
        )
        seating.start()
        planner.start()
    }

    @AfterAll
    fun stop() {
        runBlocking { listOf(planner, seating).forEach { it.stop() } }
        sources.forEach { it.close() }
        topicAdmin.close()
        producer.close()
        admin.close()
        kafka.stop()
    }

    private suspend fun eventually(condition: suspend () -> Boolean) = withTimeout(60.seconds) {
        while (!condition()) {
            delay(20.milliseconds)
        }
    }

    private fun seat(id: String) = domain.seat.ref(SeatPlanDomain.TENANT, id)

    private suspend fun ServiceNode.run(context: String, command: Command<*>) {
        val serving = context(context)
        serving.coordinator.execute(serving.models.first(), command)
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private suspend fun book(target: AggregateRef, requestId: String, source: String?) = seating.run(
        SEATING,
        Command(
            "c-$requestId",
            requestId,
            target,
            BookSeat(target.id),
            wait = WaitPlan.COMMITTED,
            sourceAppendId = source,
        ),
    )

    private suspend fun streams(target: AggregateRef): List<EventStreamRecord> = seats.log.read(target).toList()

    private suspend fun parked(target: AggregateRef): ParkedAggregate? = seats.ledger.parked(intake, target)

    @Test
    fun `a timer's record the target holds from another source parks alone at the intake, naming both`(): Unit =
        runBlocking {
            val plan = domain.plan.ref(SeatPlanDomain.TENANT, "plan-topic")
            val held = seat("held-topic")
            val free = seat("free-topic")
            val before = domain.timer(plan, SeatPlanDomain.keyOf(held.id), held, STORED)
            book(held, before.requestId, STORED)

            planner.run(
                PLANNING,
                Command(
                    "c-${plan.id}",
                    SeatPlanDomain.setRequestOf(plan),
                    plan,
                    SetPlan(listOf(held.id, free.id)),
                    wait = WaitPlan.COMMITTED,
                ),
            )
            val planning = planner.context(PLANNING).backends
            val source = planning.log.read(plan).toList().single().appendId

            eventually { parked(held) != null }
            checkNotNull(parked(held)).run {
                reason.assert().contains("'$source'", "'$STORED'")
                retries.assert().isEqualTo(0)
            }
            eventually { streams(free).isNotEmpty() }
            streams(free).single().run {
                sourceAppendId.assert().isEqualTo(source)
                requestId.assert().isEqualTo(
                    domain.timer(plan, SeatPlanDomain.keyOf(free.id), free, source).requestId,
                )
            }
            parked(free).assert().isNull()
            streams(held).single().sourceAppendId.assert().isEqualTo(STORED)
            decided.count { it == held.id }.assert().isEqualTo(1)

            // Sent is all a timer knows of another service's command: both of the plan's are done.
            listOf(held, free).forEach { target ->
                val timers = checkNotNull(planning.timers)
                eventually { timers.find(plan, SeatPlanDomain.keyOf(target.id))?.status == TimerStatus.FIRED }
                checkNotNull(timers.find(plan, SeatPlanDomain.keyOf(target.id)))
                    .outcome.assert().isEqualTo(TimerOutcomes.SENT)
            }
        }

    /** Nothing at the firing node waits for another service's answer: the operator is told it is sent, not that it ran. */
    @Test
    fun `a manual fire of a timer to another service is executed once sent, and its conflict parks at the intake`(): Unit =
        runBlocking {
            val plan = domain.plan.ref(SeatPlanDomain.TENANT, "plan-by-hand")
            val held = seat("held-by-hand")
            val later = System.currentTimeMillis() + 1.hours.inWholeMilliseconds
            // Not due for an hour, so the operator's fire alone sends it.
            val timer = domain.timer(plan, SeatPlanDomain.keyOf(held.id), held, SENT)
                .copyWith(rule = ScheduleRule.At(later), dueAt = later, slotDueAt = later)
            book(held, timer.requestId, STORED)
            val planning = planner.context(PLANNING).backends
            val timers = checkNotNull(planning.timers)
            timers.put(timer).assert().isTrue()

            val answer = planner.schedules.fireTimer(FireTimerRequest(plan, timer.key))

            answer.status.assert().describedAs("$answer").isEqualTo(TriggerStatus.EXECUTED)
            answer.timerStatus.assert().isEqualTo(TimerStatus.FIRED)
            answer.commands.single().run { commandId to status }.assert()
                .isEqualTo(timer.requestId to CommandOutcomeStatus.SENT)
            checkNotNull(timers.find(plan, timer.key)).run { status to outcome }.assert()
                .isEqualTo(TimerStatus.FIRED to TimerOutcomes.SENT)

            eventually { parked(held) != null }
            checkNotNull(parked(held)).run {
                recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
                retries.assert().isEqualTo(0)
                reason.assert().contains("'$SENT'", "'$STORED'")
            }
            // It parks where it is found, and nothing ran: the seat is as its first booking left it.
            planning.ledger.parked(SubscriptionId(PLANNING, TimerOptions.PARKED_SUBSCRIPTION), held).assert().isNull()
            streams(held).single().sourceAppendId.assert().isEqualTo(STORED)
            decided.count { it == held.id }.assert().isEqualTo(1)
        }

    @Test
    fun `a record that says a caller sent it keeps none of the source it names, and never parks for it`(): Unit =
        runBlocking {
            val alice = CallerWire(SeatPlanDomain.TENANT, subject = "alice")
            listOf("caller" to false, "relayed" to true).forEach { (kind, relayed) ->
                val held = seat("held-$kind")
                book(held, "r-held-$kind", STORED)
                fun record(target: AggregateRef, request: String) = CommandWire(
                    id = "c-$request",
                    requestId = request,
                    type = "${domain.seat}.BookSeat",
                    ref = target,
                    body = WowJson.mapper.valueToTree(BookSeat(target.id)),
                    caller = alice,
                    relayed = relayed,
                    sourceAppendId = FORGED,
                )
                // To one seat, so in one partition: the second is read once the first is answered.
                listOf("r-held-$kind", "r-next-$kind").forEach { request ->
                    producer.send(
                        COMMANDS,
                        CommandMessages.command(record(held, request), SeatPlanDomain.PARTITIONS),
                    )
                }

                eventually { streams(held).size == 2 }
                streams(held).map { it.sourceAppendId }.assert().describedAs(kind).containsExactly(STORED, null)
                parked(held).assert().describedAs(kind).isNull()
            }
        }

    private companion object {
        const val PREFIX = "sourced."
        const val PLANNING = "planning"
        const val SEATING = "seating"
        const val PLANNING_SERVICE = "planning-service"
        const val SEATING_SERVICE = "seating-service"
        const val COMMANDS = PREFIX + "wow.$SEATING.commands"
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
        const val FORGED = "019a00d8-d0e8-7c5e-9b3a-4f1d2e6a8c07"
    }
}
