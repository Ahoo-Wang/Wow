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

package me.ahoo.wow.runtime.command

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.CheckpointPastHeadException
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Issue #8764: a log restored behind its checkpoints must not be read from in silence. Starting or activating a node
 * over a log whose head is below any registered subscription's saved checkpoint refuses before opening the gateway or
 * joining any context, logs an error naming the subscriptions and positions, and saves no checkpoint.
 */
class CheckpointPastTheLogTest {
    private val topics = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
    private val channel = LoopbackClusterChannel()
    private val checkpoints = RecordingCheckpoints(InMemoryCheckpointStore())
    private val snapshots = InMemorySnapshotStore()
    private val ledger = InMemoryFailureLedger()
    private val orders = CopyOnWriteArrayList<String>()

    @Test
    fun `over the log as it was a node starts cleanly and handles every commit after its start`(): Unit = runBlocking {
        val log = seedFiveOrders()
        val logs = LoggedEvents(LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger)
        val second = node("sales-2", log)
        try {
            second.start()
            val results = (0 until 6).map { place(second, "r-$it") }
            eventually { orders.size == 6 }
            orders.sorted().assert().containsExactly("r-0", "r-1", "r-2", "r-3", "r-4", "r-5")
            results.forEach { result ->
                result.error.assert().isNull()
                result.version.assert().isEqualTo(1)
                result.hop.stage.assert().isEqualTo(Stage.HANDLED)
            }
            val warnings = logs.events.filter { it.level.toInt() >= Level.WARN_INT }
            warnings.assert().isEmpty()
        } finally {
            logs.close()
            second.stop()
        }
    }

    @Test
    fun `a restored empty log behind its checkpoints refuses the start and logs an error`(): Unit = runBlocking {
        seedFiveOrders()
        val logs = LoggedEvents(LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger)
        val second = node("sales-2", InMemoryEventLog(PARTITIONS))
        try {
            assertThrownBy<CheckpointPastHeadException> { runBlocking { second.start() } }
                .hasMessageContaining("$SALES_SERVICE/$SALES")
                .hasMessageContaining("$ORDER_BOARD partition 0 at 5 (head 0)")
                .hasMessageContaining("wow.snapshot partition 0 at 5 (head 0)")
                .hasMessageContaining("operate/backup")
            second.state.assert().isEqualTo(ServiceNode.State.STOPPED)
            checkpoints.saved.assert().isEmpty()
            val errors = logs.events.filter { it.level == Level.ERROR }.map { it.formattedMessage }
            errors.any { ORDER_BOARD in it && "at 5 (head 0)" in it }.assert().isTrue()
        } finally {
            logs.close()
            second.stop()
        }
    }

    @Test
    fun `a partially restored log behind its checkpoints refuses the start naming the restored head`(): Unit =
        runBlocking {
            val original = seedFiveOrders()
            // Restore only the first 3 commits into a fresh log (head = 3, checkpoints = 5).
            val restored = InMemoryEventLog(PARTITIONS)
            original.tail(0, null).take(3).collect { entry ->
                restored.append(entry.stream, entry.transport)
            }
            restored.head(0).assert().isEqualTo(3L)

            val logs = LoggedEvents(LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger)
            val second = node("sales-2", restored)
            try {
                assertThrownBy<CheckpointPastHeadException> { runBlocking { second.start() } }
                    .hasMessageContaining("$ORDER_BOARD partition 0 at 5 (head 3)")
                    .hasMessageContaining("wow.snapshot partition 0 at 5 (head 3)")
                second.state.assert().isEqualTo(ServiceNode.State.STOPPED)
                checkpoints.saved.assert().isEmpty()
                val errors = logs.events.filter { it.level == Level.ERROR }.map { it.formattedMessage }
                errors.any { ORDER_BOARD in it && "at 5 (head 3)" in it }.assert().isTrue()
            } finally {
                logs.close()
                second.stop()
            }
        }

    @Test
    fun `in a multi-context node a stale checkpoint in context B refuses start before context A starts or gateway opens`():
        Unit = runBlocking {
        val salesLeases = CountingLeases(InMemoryLeaseStore())
        val salesCheckpoints = RecordingCheckpoints(InMemoryCheckpointStore())
        val stockCheckpoints = InMemoryCheckpointStore().also {
            it.save(CheckpointGroup.of(LeaseGroup.of(SALES_SERVICE, STOCK)), "wow.snapshot", 0, 5L)
        }
        val observedDuringCheck = AtomicReference<String?>()
        lateinit var multi: ServiceNode
        val stockLog = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                observedDuringCheck.compareAndSet(null, probeGateway(multi))
                return partitions.associateWith { null }
            }
        }
        val combined = salesManifest().copyWith(
            contexts = salesManifest().contexts + stockManifest().contexts,
        )
        val backends = object : BackendFactory {
            override fun backends(context: String): ContextBackends = when (context) {
                SALES -> ContextBackends(
                    log = InMemoryEventLog(PARTITIONS),
                    checkpoints = salesCheckpoints,
                    leases = salesLeases,
                    ledger = InMemoryFailureLedger(),
                    snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                    reservations = InMemoryReservationStore(),
                )

                else -> ContextBackends(
                    log = stockLog,
                    checkpoints = stockCheckpoints,
                    leases = InMemoryLeaseStore(),
                    ledger = InMemoryFailureLedger(),
                    snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                    reservations = InMemoryReservationStore(),
                )
            }
        }
        multi = ServiceNode(
            SALES_SERVICE,
            "multi-1",
            "multi-1.internal:9090",
            listOf(orderModel(), StockItems().model),
            combined,
            backends,
            channel,
            options = fastNodeOptions(),
            contracts = ContractDirectory(combined, emptyList()),
        )
        try {
            assertThrownBy<CheckpointPastHeadException> { runBlocking { multi.start() } }
                .hasMessageContaining("$SALES_SERVICE/$STOCK")
                .hasMessageContaining("wow.snapshot partition 0 at 5 (head 0)")
            // Gateway stayed closed throughout the pre-start check; Context A never acquired a lease or wrote checkpoints.
            observedDuringCheck.get().assert().isEqualTo(FrameworkCodes.NODE_STARTING)
            salesLeases.acquireCalls.get().assert().isZero()
            salesCheckpoints.saved.assert().isEmpty()
            multi.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        } finally {
            multi.stop()
        }
    }

    @Test
    fun `activating from standby refuses before opening the gateway when checkpoints are past the log head`(): Unit =
        runBlocking {
            seedFiveOrders()
            val observedDuringActivate = AtomicReference<String?>()
            lateinit var standby: ServiceNode
            val restored = object : EventLog by InMemoryEventLog(PARTITIONS) {
                override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                    observedDuringActivate.compareAndSet(null, probeGateway(standby))
                    return partitions.associateWith { null }
                }
            }
            standby = node("sales-standby", restored)
            try {
                standby.start(standby = true)
                standby.standby.assert().isTrue()
                probeGateway(standby).assert().isEqualTo(FrameworkCodes.NODE_STANDBY)

                assertThrownBy<CheckpointPastHeadException> {
                    runBlocking { standby.activate("operator", "cutover") }
                }.hasMessageContaining("$ORDER_BOARD partition 0 at 5 (head 0)")
                // Gateway never left standby during the activation check.
                observedDuringActivate.get().assert().isEqualTo(FrameworkCodes.NODE_STANDBY)
                standby.state.assert().isEqualTo(ServiceNode.State.STOPPED)
                checkpoints.saved.assert().isEmpty()
            } finally {
                standby.stop()
            }
        }

    /** Sends one command through [node]'s gateway and returns its error code (null if accepted). */
    private suspend fun probeGateway(node: ServiceNode): String? = node.gateway.execute(
        ServerCommandRequest(
            context = SALES,
            aggregate = "order",
            command = "PlaceOrder",
            body = CommandBody.of("""{"quantity":1}"""),
            caller = Caller(TENANT),
            aggregateId = "probe-1",
            wait = WaitPlan.COMMITTED,
        ),
    ).error?.code

    /** Runs a first node to commit and handle 5 orders, saves checkpoints at 5, then stops and resets recorders. */
    private suspend fun seedFiveOrders(): InMemoryEventLog {
        val log = InMemoryEventLog(PARTITIONS)
        val first = node("sales-1", log).also { it.start() }
        repeat(5) { place(first, "o-$it") }
        eventually { orders.size == 5 }
        first.stop()
        orders.clear()
        checkpoints.saved.clear()
        return log
    }

    private fun node(name: String, log: EventLog): ServiceNode = ServiceNode(
        SALES_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel()),
        manifest(),
        backendsOf(log),
        channel,
        options = fastNodeOptions(),
        subscriptions = SubscriptionBindings(mapOf(SALES to listOf(board()))),
        contracts = ContractDirectory(manifest(), emptyList()),
        topics = SourceTopics(topics, PREFIX, topics),
    ).also { channel.bind(it.address, it.forwardHandler) }

    private fun backendsOf(log: EventLog): BackendFactory = object : BackendFactory {
        override fun backends(context: String): ContextBackends = ContextBackends(
            log = log,
            checkpoints = checkpoints,
            leases = InMemoryLeaseStore(),
            ledger = ledger,
            snapshots = SnapshotTargets.single(snapshots),
            reservations = InMemoryReservationStore(),
        )
    }

    private fun board(): ProcessorBinding<OrderState> =
        ProcessorBinding.project(
            ORDER_BOARD.substringBefore('.'),
            ORDER_BOARD.substringAfter('.'),
            OrderState::class.java,
            aggregates = listOf("$SALES.order"),
            context = SALES,
        ) { event, _ ->
            orders += event.ref.id
        }

    private suspend fun place(node: ServiceNode, id: String): CommandResult {
        val context = node.context(SALES)
        return context.coordinator.execute(
            context.models.first { it.type == ORDER },
            Command(
                "place-$id",
                "place-$id",
                ORDER.ref(TENANT, id),
                PlaceOrder(1),
                wait = WaitPlan.DEFAULT.within(WAIT),
            ),
        )
    }

    private class RecordingCheckpoints(private val store: InMemoryCheckpointStore) : CheckpointStore by store {
        val saved = CopyOnWriteArrayList<String>()

        override suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long) {
            saved += "$subscription/$partition=$position"
            store.save(group, subscription, partition, position)
        }

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
            saved += checkpoints.map { "${it.subscription}/${it.partition}=${it.position}" }
            store.saveAll(group, checkpoints)
        }

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            saved += checkpoints.map { "${it.subscription}/${it.partition}=${it.position}" }
            return store.begin(group, checkpoints)
        }
    }

    private class CountingLeases(private val delegate: LeaseStore) : LeaseStore by delegate {
        val acquireCalls = AtomicInteger()

        override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
            acquireCalls.incrementAndGet()
            return delegate.acquire(group, partition, owner, ttl)
        }
    }

    private companion object {
        const val PARTITIONS = 1
        const val COMMANDS = PREFIX + "wow.sales.commands"
        const val ORDER_BOARD = "OrderBoard.onOrderPlaced"
        val WAIT = 500.milliseconds

        fun manifest() = salesManifest().let { base ->
            base.copyWith(
                contexts = base.contexts.map {
                    it.copyWith(
                        subscriptions = listOf(
                            SubscriptionManifest(
                                ORDER_BOARD,
                                SubscriptionKind.PROJECTION,
                                SubscriptionSource(aggregates = listOf("order")),
                                FunctionManifest(FunctionKind.PROJECT, SALES, "OrderBoard", "onOrderPlaced"),
                            ),
                        ),
                    )
                },
            )
        }
    }
}
