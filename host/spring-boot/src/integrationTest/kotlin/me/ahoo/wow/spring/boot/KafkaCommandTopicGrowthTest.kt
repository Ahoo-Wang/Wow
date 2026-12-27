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
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicAdmin
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.ComponentHealth
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.CommandTopicMismatch
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewPartitions
import org.apache.kafka.clients.admin.NewTopic
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A command topic grown on a real broker while its node runs: the node says so and serves on, no node reads what a
 * sender that sees the new count places past the log's partitions, and the steps of Operate › Kafka, "Recover a grown
 * command topic", bring every one of those commands back, each run once. The test takes the steps by their numbers
 * there, so a page that changes them changes it too.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaCommandTopicGrowthTest {
    private val kafka = WowContainers.newKafka().also { it.start() }
    private val options = KafkaOptions(kafka.bootstrapServers, metadataMaxAge = 200.milliseconds)
    private val admin = Admin.create(
        mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)
    )
    private val topicAdmin = KafkaTopicAdmin.create(options)

    /** What the operator reads the topic with, whichever nodes and senders run. */
    private val reader = KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL, Observer.NONE, topicAdmin)
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    /** What the nodes and the senders read and write the broker with: closed after them. */
    private val clients = CopyOnWriteArrayList<AutoCloseable>()

    /** Each reservation decided: the item and its quantity, in the order they ran. */
    private val reservations = CopyOnWriteArrayList<Pair<String, Int>>()
    private val mismatches = CopyOnWriteArrayList<CommandTopicMismatch>()

    /** Item whose quantity-1 command fails so it parks on the intake, holding later commands behind it. */
    @Volatile
    private var failItem: String? = null

    @AfterEach
    fun stopNodes(): Unit = runBlocking {
        failItem = null
        nodes.forEach { it.stop() }
        nodes.clear()
        closeClients()
        reservations.clear()
        mismatches.clear()
    }

    @AfterAll
    fun close() {
        reader.close()
        topicAdmin.close()
        admin.close()
        kafka.stop()
    }

    @Test
    fun `a grown command topic degrades its node, which serves on, and is recovered with each command run once`(): Unit =
        runBlocking {
            admin.createVisible(options, NewTopic(COMMANDS, PARTITIONS, 1.toShort()))
            val backends = InMemoryStock()
            val node = stockNode(backends).also { it.start() }
            val health = healthOf(node)
            eventually { health.readiness().status == HealthStatus.UP }
            health.commands.status.assert().isEqualTo(HealthStatus.UP)
            sender().reserve(listOf("before"))
            eventually { reservations.size == RESERVATIONS }

            admin.createPartitions(mapOf(COMMANDS to NewPartitions.increaseTo(GROWN))).all().get()

            eventually { health.commands.status == HealthStatus.DEGRADED }
            val grown = health.commands
            grown.details["partitions"].assert().isEqualTo(GROWN)
            grown.details["expectedPartitions"].assert().isEqualTo(PARTITIONS)
            eventually { mismatches.size >= 2 }
            mismatches.toSet().assert().containsExactly(CommandTopicMismatch(COMMANDS, GROWN, PARTITIONS))

            // A sender that starts now spreads the commands over every partition of the topic, and the node runs those
            // of the partitions its log has.
            val served = (0 until PARTITIONS).flatMap { itemsIn(it) }
            val unread = (PARTITIONS until GROWN).flatMap { itemsIn(it) }
            sender().reserve(served + unread)
            eventually { ranOf(served).size == served.size * RESERVATIONS }
            health.component(NodeHealth.TOPICS).status.assert().isEqualTo(HealthStatus.DEGRADED)
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)

            // 1. Every sender stops. 2. The intake has run all it reads, and none of the rest.
            eventually { backlogOf(backends) == 0L }
            ranOf(unread).assert().isEmpty()

            // 3. The records past the log's partitions, with the partition of each.
            val exported = (PARTITIONS until GROWN).flatMap { partition ->
                recordsOf(partition).map { partition to it }
            }
            exported.assert().hasSize(unread.size * RESERVATIONS)

            // 4. The service stops. Started again first, it would refuse the topic: created again, it does not.
            node.stop()
            assertThrows<IllegalStateException> { stockNode(backends).start() }.message.assert()
                .contains("has $GROWN partitions", "a command topic cannot grow", "#recover-a-grown-command-topic")
            closeClients()
            recreate()

            // 5. Each record into partition q mod N, in its order.
            client(KafkaTopicProducer.create(options)).send(
                COMMANDS,
                exported.map { (partition, record) ->
                    TopicMessage.of(record.key!!, record.value, partition % PARTITIONS, record.headers)
                },
            )

            // 6. The service starts, then its senders.
            val recovered = stockNode(backends).also { it.start() }
            val healthy = healthOf(recovered)
            eventually { healthy.readiness().status == HealthStatus.UP }
            sender().reserve(listOf("after"))
            val all = served + unread + "before" + "after"
            eventually { ranOf(all).size == all.size * RESERVATIONS }
            healthy.component(NodeHealth.TOPICS).status.assert().isEqualTo(HealthStatus.UP)
            healthy.commands.details["partitions"].assert().isEqualTo(PARTITIONS)

            // Whatever ran twice would have by the time the intake has read all there is.
            eventually { backlogOf(backends) == 0L }
            all.forEach { item ->
                ranOf(listOf(item)).map { it.second }.assert().isEqualTo((1..RESERVATIONS).toList())
                backends.log.read(ITEM.ref(TENANT, item)).toList().assert().hasSize(RESERVATIONS)
            }
        }

    @Test
    fun `a grown command topic stopped with unread commands below N is recovered from intake checkpoints`(): Unit =
        runBlocking {
            val prefix = "stopped-growth."
            val commands = prefix + "wow.$STOCK.commands"
            admin.createVisible(options, NewTopic(commands, PARTITIONS, 1.toShort()))
            val backends = InMemoryStock()
            val node = stockNode(backends, prefix).also { it.start() }
            val health = healthOf(node)
            eventually { health.readiness().status == HealthStatus.UP }
            val sender = sender(prefix)
            sender.reserve(listOf("before"))
            eventually { reservations.size == RESERVATIONS && backlogOf(backends, commands) == 0L }

            // Park one aggregate at quantity=1 and hold quantity=2 behind it so the checkpoint moves past both.
            val parked = generateSequence(0) { it + 1 }.map { "parked-$it" }
                .first { Partitioner.partitionOf(ITEM.ref(TENANT, it), GROWN) < PARTITIONS }
            failItem = parked
            sender.reserve(listOf(parked))
            val intakeSub = SubscriptionId(STOCK, CommandIntake.NAME)
            eventually {
                backends.ledger.list(intakeSub).any { it.ref.id == parked } &&
                    backlogOf(backends, commands) == 0L
            }
            failItem = null

            // Stop the node first, then grow the topic and let senders write unread commands to BOTH 0..N-1 and N..
            node.stop()
            closeClients()
            admin.createPartitions(mapOf(commands to NewPartitions.increaseTo(GROWN))).all().get()

            val below = (0 until PARTITIONS).flatMap { itemsIn(it) }
            val extra = (PARTITIONS until GROWN).flatMap { itemsIn(it) }
            val stoppedSender = sender(prefix)
            stoppedSender.reserve(below + extra)
            stoppedSender.reserveOne(parked, 3)
            closeClients()

            // Every start is refused until recovered.
            assertThrows<IllegalStateException> { stockNode(backends, prefix).start() }.message.assert()
                .contains("has $GROWN partitions", "export every unread command", "#recover-a-grown-command-topic")
            closeClients()

            val replay = exportStoppedTopic(backends, commands, intakeSub, below.size, extra.size)
            recreate(commands)
            client(KafkaTopicProducer.create(options)).send(commands, replay)

            val recovered = stockNode(backends, prefix).also { it.start() }
            val healthy = healthOf(recovered)
            eventually { healthy.readiness().status == HealthStatus.UP }
            sender(prefix).reserve(listOf("after"))
            val all = below + extra + "before" + "after"
            eventually {
                ranOf(all).size == all.size * RESERVATIONS &&
                    ranOf(listOf(parked)).size == 3 &&
                    backlogOf(backends, commands) == 0L
            }
            ranOf(listOf(parked)).map { it.second }.assert().isEqualTo(listOf(1, 2, 3))
            backends.log.read(ITEM.ref(TENANT, parked)).toList().assert().hasSize(3)
            all.forEach { item ->
                ranOf(listOf(item)).map { it.second }.assert().isEqualTo((1..RESERVATIONS).toList())
                backends.log.read(ITEM.ref(TENANT, item)).toList().assert().hasSize(RESERVATIONS)
            }
        }

    /**
     * Exports a stopped service's grown command topic in replay order: parked-and-held records `[fromPosition, checkpoint)`
     * by key first, then unread `0..N-1` records `[checkpoint, end)`, then extra `N..` records `[0, end)` mapped to
     * `q mod N`.
     */
    private suspend fun exportStoppedTopic(
        backends: InMemoryStock,
        commands: String,
        intakeSub: SubscriptionId,
        belowCount: Int,
        extraCount: Int,
    ): List<TopicMessage> {
        val topicId = checkNotNull(topicAdmin.topicId(commands))
        val intake = CheckpointGroup.of(intakeGroup(STOCK_SERVICE, STOCK), topicId)
        val checkpoints = backends.checkpoints.list(intake, CommandIntake.NAME)
            .associate { it.partition to it.position }
        val parkedAndHeld = backends.ledger.list(intakeSub)
            .filter { it.fromIncarnation == topicId && it.fromPosition != null }
            .flatMap { entry ->
                val end = checkpoints[entry.partition] ?: 0L
                recordsOf(entry.partition, commands, from = entry.fromPosition!!, until = end)
                    .filter { it.key == entry.ref.toString() }
                    .map { entry.partition to it }
            }
        val unreadBelow = (0 until PARTITIONS).flatMap { partition ->
            recordsOf(partition, commands, from = checkpoints[partition] ?: 0L).map { partition to it }
        }
        val unreadExtra = (PARTITIONS until GROWN).flatMap { partition ->
            recordsOf(partition, commands, from = 0L).map { partition to it }
        }
        parkedAndHeld.assert().hasSize(RESERVATIONS)
        unreadBelow.assert().hasSize(belowCount * RESERVATIONS + 1)
        unreadExtra.assert().hasSize(extraCount * RESERVATIONS)
        return parkedAndHeld.map { (partition, record) ->
            TopicMessage.of(record.key!!, record.value, partition, record.headers)
        } + unreadBelow.map { (partition, record) ->
            TopicMessage.of(record.key!!, record.value, partition, record.headers)
        } + unreadExtra.map { (partition, record) ->
            TopicMessage.of(record.key!!, record.value, partition % PARTITIONS, record.headers)
        }
    }

    private fun <T : AutoCloseable> client(client: T): T = client.also { clients += it }

    private fun closeClients() {
        clients.forEach { it.close() }
        clients.clear()
    }

    /** A source as a host makes one: it asks the admin for a topic's partitions and its incarnation. */
    private fun source(): KafkaPartitionedSource =
        client(KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL, Observer.NONE, topicAdmin))

    private fun stockNode(backends: BackendFactory, prefix: String = PREFIX): ServiceNode {
        val channel = LoopbackClusterChannel()
        return ServiceNode(
            STOCK_SERVICE,
            "stock-1",
            "stock-1.internal:9090",
            listOf(stockModel()),
            stockManifest(),
            backends,
            channel,
            options = NODE_OPTIONS,
            topics = SourceTopics(
                source(),
                prefix,
                client(KafkaTopicProducer.create(options)),
                intake = true,
                admin = topicAdmin,
                partitionRefreshInterval = 100.milliseconds,
            ),
            observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is CommandTopicMismatch) {
                        mismatches += event
                    }
                }
            },
        ).also {
            nodes += it
            channel.bind(it.address, it.forwardHandler)
        }
    }

    private fun healthOf(node: ServiceNode): NodeHealth = NodeHealth(node, client(NodeSampler(node)))

    private fun NodeHealth.component(name: String): ComponentHealth = health().component(name)!!
    private val NodeHealth.commands: ComponentHealth get() = component(NodeHealth.TOPICS).component(COMMANDS)!!

    /** A sender just started: it reads how many partitions the topic has, and keeps the count. */
    private fun sender(prefix: String = PREFIX): CommandSender = CommandSender(
        ContractDirectory(stockManifest()),
        SourceTopics(source(), prefix, client(KafkaTopicProducer.create(options))),
    )

    /** Sends each of [items] its [RESERVATIONS], of quantities 1, 2, … in this order. */
    private suspend fun CommandSender.reserve(items: List<String>) {
        for (item in items) {
            for (quantity in 1..RESERVATIONS) {
                reserveOne(item, quantity)
            }
        }
    }

    /** Sends one [Reserve] command of [quantity] for [item]. */
    private suspend fun CommandSender.reserveOne(item: String, quantity: Int) {
        val id = "$item-$quantity"
        val command = Command("c-$id", "r-$id", ITEM.ref(TENANT, item), Reserve(quantity))
        send(ClusterCodec.wire("$STOCK.item.Reserve", command))
    }

    /** The reservations of [items] that ran, in their order. */
    private fun ranOf(items: List<String>): List<Pair<String, Int>> = reservations.filter { it.first in items }

    /** Two items whose commands go to [partition] of the grown topic. */
    private fun itemsIn(partition: Int): List<String> = generateSequence(0) { it + 1 }.map { "i-$it" }
        .filter { Partitioner.partitionOf(ITEM.ref(TENANT, it), GROWN) == partition }.take(2).toList()

    /** How many records of its log's partitions the intake has not settled: the topic's ends less its checkpoints. */
    private suspend fun backlogOf(backends: InMemoryStock, topic: String = COMMANDS): Long {
        val intake = CheckpointGroup.of(intakeGroup(STOCK_SERVICE, STOCK), checkNotNull(topicAdmin.topicId(topic)))
        val settled = backends.checkpoints.list(intake).associate { it.partition to it.position }
        return (0 until PARTITIONS).sumOf { reader.offsets(topic, it).end - (settled[it] ?: 0L) }
    }

    /** Every record of [partition] from [from] to [until] (partition end by default), in its order. */
    private suspend fun recordsOf(
        partition: Int,
        topic: String = COMMANDS,
        from: Long = 0L,
        until: Long? = null,
    ): List<SourceMessage> {
        val end = until ?: reader.offsets(topic, partition).end
        return reader.read(topic, partition, ReadPosition.First.of(from), until = end)
            .filterIsInstance<SourceMessage>().toList()
    }

    /** Deletes [topic], waits until the broker no longer has it, and creates it with its log's partitions. */
    private suspend fun recreate(topic: String = COMMANDS) {
        admin.deleteTopics(listOf(topic)).all().get()
        eventually { topic !in admin.listTopics().names().get() }
        eventually {
            try {
                admin.createVisible(options, NewTopic(topic, PARTITIONS, 1.toShort()))
                true
            } catch (failure: ExecutionException) {
                // Its deletion is not done on every broker yet.
                false
            }
        }
    }

    private suspend fun eventually(timeout: Duration = 60.seconds, condition: suspend () -> Boolean) {
        withTimeout(timeout) {
            while (!condition()) {
                delay(20)
            }
        }
    }

    data class Reserve(val quantity: Int)
    data class Reserved(val quantity: Int)

    class ItemState {
        var reserved = 0
    }

    private fun stockModel(): AggregateModel<ItemState> = aggregate<ItemState>(STOCK, "item") {
        initial { ItemState() }
        decide<Reserve>(Creation.ALLOWED) { _, body ->
            check(!(command.ref.id == failItem && body.quantity == 1)) { "Transient failure for ${command.ref.id}" }
            reservations += command.ref.id to body.quantity
            Decision.events(Reserved(body.quantity))
        }
        evolve<Reserved> { reserved += it.quantity }
    }

    /** The stock's stores in memory, which outlive its nodes. */
    private class InMemoryStock : BackendFactory {
        val log = InMemoryEventLog(PARTITIONS)
        val checkpoints = InMemoryCheckpointStore()
        val ledger = InMemoryFailureLedger()
        private val opened = ContextBackends(log, checkpoints, InMemoryLeaseStore(), ledger)

        override fun backends(context: String): ContextBackends = opened
    }

    private companion object {
        const val PREFIX = "growth."
        const val STOCK = "stock"
        const val STOCK_SERVICE = "stock-service"
        const val COMMANDS = PREFIX + "wow.$STOCK.commands"
        const val TENANT = "t"

        /** The log's partitions, and those its command topic is grown to. */
        const val PARTITIONS = 2
        const val GROWN = 4

        /** How many commands each item is sent, so their order shows. */
        const val RESERVATIONS = 2
        val ITEM = AggregateType(STOCK, "item")

        val NODE_OPTIONS = ServiceNodeOptions(
            cluster = ClusterOptions(
                leaseTtl = 3.seconds,
                renewInterval = 500.milliseconds,
                memberTtl = 3.seconds,
                heartbeatInterval = 500.milliseconds,
                reconcileInterval = 200.milliseconds,
                routeRefreshInterval = 200.milliseconds,
            ),
            subscription = SubscriptionOptions(
                retry = RetryPolicy(maxAttempts = 3, initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds),
                checkpointInterval = 20.milliseconds,
                readRetry = RetryPolicy(
                    maxAttempts = 1,
                    initialBackoff = 10.milliseconds,
                    maxBackoff = 100.milliseconds
                ),
            ),
        )

        fun stockManifest(): Manifest = Manifest(
            service = ServiceInfo(STOCK_SERVICE),
            contexts = listOf(
                ContextManifest(
                    STOCK,
                    aggregates = listOf(
                        AggregateManifest(
                            "item",
                            state = StateManifest(Manifest.schemaRef("$STOCK.item")),
                            commands = listOf(
                                CommandManifest(
                                    "Reserve",
                                    schema = Manifest.schemaRef("$STOCK.item.Reserve"),
                                    creation = Creation.ALLOWED,
                                ),
                            ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(STOCK, "item", it) },
                            events = listOf(
                                EventManifest("Reserved", schema = Manifest.schemaRef("$STOCK.item.Reserved")),
                            ),
                        ),
                    ),
                ),
            ),
            defs = listOf(Reserve::class.java, Reserved::class.java).associate {
                "$STOCK.item.${it.simpleName}" to mapOf("type" to "object", CLASS_KEYWORD to it.name)
            },
        )
    }
}
