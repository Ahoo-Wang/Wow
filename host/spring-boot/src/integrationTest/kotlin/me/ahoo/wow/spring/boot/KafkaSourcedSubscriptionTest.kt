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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicAdmin
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.observability.NodeMetrics
import me.ahoo.wow.observability.WowMetrics
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SourcedSubscription
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewPartitions
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Kafka-sourced subscriptions on a real broker (decision D134): two nodes share a topic's partitions by their leases,
 * with no consumer group, each through one consumer for the topic; every record is handled once, the checkpoints are
 * the offsets read, and a parked aggregate is retried by re-scanning its partition from the offset parked.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaSourcedSubscriptionTest {
    private val kafka = WowContainers.newKafka().also { it.start() }
    private val options = KafkaOptions(kafka.bootstrapServers)
    private val admin = Admin.create(
        mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)
    )
    private val topicAdmin = KafkaTopicAdmin.create(options)
    private val producer = KafkaTopicProducer.create(options)
    private val topics = AtomicInteger()
    private val started = CopyOnWriteArrayList<Pair<TopicSubscriptions, KafkaPartitionedSource>>()

    private val leases = InMemoryLeaseStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()

    /** What each node handled: (node, ref, version). */
    private val handled = CopyOnWriteArrayList<Triple<String, AggregateRef, Int>>()

    /** The aggregates that fail, from a version on. */
    private val failing = ConcurrentHashMap<AggregateRef, Int>()

    @AfterEach
    fun stopNodes(): Unit = runBlocking {
        started.forEach { (subscriptions, source) ->
            subscriptions.stop()
            source.close()
        }
        started.clear()
        handled.clear()
        failing.clear()
    }

    @AfterAll
    fun close() {
        producer.close()
        topicAdmin.close()
        admin.close()
        kafka.stop()
    }

    private fun newTopic(partitions: Int): String {
        val topic = "wow.it.order.${topics.incrementAndGet()}.state"
        admin.createVisible(options, NewTopic(topic, partitions, 1.toShort()))
        return topic
    }

    private suspend fun start(
        node: String,
        topic: String,
        partitionRefreshInterval: Duration = Duration.INFINITE,
        admin: KafkaTopicAdmin? = null,
        from: StartFrom = StartFrom.BEGINNING,
        observer: Observer = Observer.NONE,
    ): TopicSubscriptions {
        val board = Subscription(BOARD, SubscriptionFilter(ORDER.context), from) { entry ->
            failing[entry.ref]?.let { from ->
                check(entry.version < from) { "${entry.ref}@${entry.version} fails" }
            }
            handled += Triple(node, entry.ref, entry.version)
        }
        val source = KafkaPartitionedSource.create(
            KafkaOptions(options.bootstrapServers, options.properties, options.pollTimeout, 200.milliseconds),
            OffsetGapPolicy.FAIL,
            observer,
            admin,
        )
        return TopicSubscriptions(
            service = SERVICE,
            topic = topic,
            node = node,
            addressOf = { "$node.internal:9090" },
            source = source,
            checkpoints = checkpoints,
            leases = leases,
            ledger = ledger,
            subscriptions = listOf(board),
            options = SubscriptionOptions(
                retry = RetryPolicy(maxAttempts = 2, initialBackoff = 1.milliseconds, maxBackoff = 5.milliseconds),
                checkpointInterval = 20.milliseconds,
                readRetry = RetryPolicy(
                    maxAttempts = 1,
                    initialBackoff = 10.milliseconds,
                    maxBackoff = 100.milliseconds
                ),
            ),
            cluster = CLUSTER,
            partitionRefreshInterval = partitionRefreshInterval,
        ).also {
            started += it to source
            it.start()
            it.awaitStarted()
        }
    }

    /** Publishes [records] as the transport sink does, each in its partition of a log of [partitions], named. */
    private suspend fun publish(topic: String, vararg records: StateEventRecord, partitions: Int = PARTITIONS) {
        producer.send(topic, records.map { EnvelopeCodec.placed(it, partitions) })
    }

    private fun versionsOf(ref: AggregateRef): List<Int> = handled.filter { it.second == ref }.map { it.third }

    @Test
    fun `two nodes should share the topic's partitions by lease and handle every record once`(): Unit = runBlocking {
        val topic = newTopic(PARTITIONS)
        val one = start("node-1", topic)
        val two = start("node-2", topic)
        eventually {
            val owned = listOf(one, two).map { it.ownership!!.owned }
            owned.all { it.isNotEmpty() } && owned.flatten().sorted() == (0 until PARTITIONS).toList()
        }
        val refs = (0 until 30).map { ORDER.ref("t", "o-$it") }
        publish(topic, *refs.map { record(it, 1) }.toTypedArray())
        publish(topic, *refs.map { record(it, 2) }.toTypedArray())
        eventually { handled.size == refs.size * 2 }
        refs.forEach { versionsOf(it).assert().containsExactly(1, 2) }
        handled.map { it.first }.toSet().assert().containsExactlyInAnyOrder("node-1", "node-2")
        // The checkpoints are the offsets read, in the store, by subscription and partition.
        val group = CheckpointGroup.of(topicGroup(SERVICE, topic))
        eventually {
            (0 until PARTITIONS).all { partition ->
                checkpoints.loadCheckpoint(group, BOARD, partition)?.position == endOf(topic, partition)
            }
        }
        // node-2 leaves: node-1 takes its partitions from their checkpoints.
        two.stop()
        eventually { checkNotNull(one.ownership).owned == (0 until PARTITIONS).toSet() }
        publish(topic, *refs.map { record(it, 3) }.toTypedArray())
        eventually { handled.size == refs.size * 3 }
        refs.forEach { versionsOf(it).assert().containsExactly(1, 2, 3) }
    }

    @Test
    fun `a parked aggregate should be retried by re-scanning its partition from the offset parked`(): Unit =
        runBlocking {
            val topic = newTopic(PARTITIONS)
            val node = start("node-1", topic)
            val parked = ORDER.ref("t", "o-parked")
            val other = ORDER.ref("t", "o-other")
            failing[parked] = 2
            publish(topic, record(parked, 1), record(other, 1), record(parked, 2), record(parked, 3), record(other, 2))
            eventually { ledger.parked(BOARD_ID, parked) != null && versionsOf(other) == listOf(1, 2) }
            val entry = checkNotNull(ledger.parked(BOARD_ID, parked))
            entry.fromVersion.assert().isEqualTo(2)
            entry.fromPosition.assert().isNotNull()
            versionsOf(parked).assert().containsExactly(1)
            failing.remove(parked)
            node.retry(BOARD, parked).assert().isEqualTo(RetryOutcome.RESOLVED)
            versionsOf(parked).assert().containsExactly(1, 2, 3)
            ledger.parked(BOARD_ID, parked).assert().isNull()
            publish(topic, record(parked, 4))
            eventually { versionsOf(parked) == listOf(1, 2, 3, 4) }
        }

    @Test
    fun `a version the topic did not deliver should park its aggregate, a late record handled in order at its retry`():
        Unit = runBlocking {
        val topic = newTopic(PARTITIONS)
        val node = start("node-1", topic)
        val gap = ORDER.ref("t", "o-gap")
        publish(topic, record(gap, 1), record(gap, 3))
        eventually { ledger.parked(BOARD_ID, gap) != null }
        checkNotNull(ledger.parked(BOARD_ID, gap)).fromVersion.assert().isEqualTo(2)
        versionsOf(gap).assert().containsExactly(1)
        // The late record lands after the one that showed the gap: the retry re-scans the partition in version order.
        publish(topic, record(gap, 2), record(gap, 4))
        node.retry(BOARD, gap).assert().isEqualTo(RetryOutcome.RESOLVED)
        versionsOf(gap).assert().containsExactly(1, 2, 3, 4)
        ledger.parked(BOARD_ID, gap).assert().isNull()
    }

    @Test
    fun `an operator's retry should go on past a version the topic never delivered`(): Unit = runBlocking {
        val topic = newTopic(PARTITIONS)
        val node = start("node-1", topic)
        val gap = ORDER.ref("t", "o-gone")
        publish(topic, record(gap, 1), record(gap, 3), record(gap, 4))
        eventually { ledger.parked(BOARD_ID, gap) != null }
        node.retry(BOARD, gap).assert().isEqualTo(RetryOutcome.RESOLVED)
        versionsOf(gap).assert().containsExactly(1, 3, 4)
        ledger.parked(BOARD_ID, gap).assert().isNull()
    }

    @Test
    fun `partitions added to the topic while it is read should be read too (decision D168)`(): Unit = runBlocking {
        val topic = newTopic(2)
        val node = start("node-1", topic, partitionRefreshInterval = 200.milliseconds, admin = topicAdmin)
        val refs = (0 until 10).map { ORDER.ref("t", "o-$it") }
        publish(topic, *refs.map { record(it, 1) }.toTypedArray(), partitions = 2)
        eventually { handled.size == refs.size }
        admin.createPartitions(mapOf(topic to NewPartitions.increaseTo(PARTITIONS))).all().get()
        eventually { node.ownership?.owned == (0 until PARTITIONS).toSet() }
        // An order whose log partition, among the grown topic's, is the added one.
        val added = generateSequence(0) { it + 1 }.map { ORDER.ref("t", "o-added-$it") }
            .first { Partitioner.partitionOf(it, PARTITIONS) == PARTITIONS - 1 }
        publish(topic, record(added, 1))
        eventually { versionsOf(added) == listOf(1) }
        delay(100)
        // What was read before the partitions were added is not handled again.
        handled.size.assert().isEqualTo(refs.size + 1)
    }

    @Test
    fun `partitions added while no node ran should be read from their beginning by a subscription that starts at the end`():
        Unit = runBlocking {
        // #10999
        val topic = newTopic(2)
        val history = ORDER.ref("t", "o-history")
        publish(topic, record(history, 1), partitions = 2)
        val before = start("node-1", topic, admin = topicAdmin, from = StartFrom.END)
        val group = CheckpointGroup.of(topicGroup(SERVICE, topic), checkNotNull(topicAdmin.topicId(topic)))
        eventually { checkpoints.list(group).size == 2 }
        before.stop()

        admin.createPartitions(mapOf(topic to NewPartitions.increaseTo(PARTITIONS))).all().get()
        val added = (2 until PARTITIONS).map { partition ->
            generateSequence(0) { it + 1 }.map { ORDER.ref("t", "o-added-$it") }
                .first { Partitioner.partitionOf(it, PARTITIONS) == partition }
        }
        publish(topic, *added.map { record(it, 1) }.toTypedArray())
        // The broker may still tell the old number of partitions as the node starts: its refresh reads them again.
        start("node-1", topic, 200.milliseconds, topicAdmin, StartFrom.END)

        eventually { added.all { versionsOf(it) == listOf(1) } }
        versionsOf(history).assert().isEmpty()
    }

    /** Under the default policy, `fail`: a first read of a trimmed topic is no gap, a loss after a checkpoint is one. */
    @Test
    fun `a new subscription should read a topic from the first record retained, and stop at what is deleted later`():
        Unit = runBlocking {
        val topic = newTopic(1)
        val refs = (0 until 8).map { ORDER.ref("t", "o-$it") }
        publish(topic, *refs.take(5).map { record(it, 1) }.toTypedArray(), partitions = 1)
        deleteBefore(topic, 3)

        val trimmed = OffsetGapObserver()
        val first = start("node-1", topic, admin = topicAdmin, observer = trimmed)
        val group = CheckpointGroup.of(topicGroup(SERVICE, topic), checkNotNull(topicAdmin.topicId(topic)))
        eventually { checkpoints.loadCheckpoint(group, BOARD, 0)?.position == 5L }
        handled.map { it.second }.assert().containsExactlyInAnyOrder(refs[3], refs[4])
        trimmed.met.assert().isEmpty()
        first.stop()

        publish(topic, *refs.drop(5).map { record(it, 1) }.toTypedArray(), partitions = 1)
        deleteBefore(topic, 7)
        val lost = OffsetGapObserver()
        start("node-1", topic, admin = topicAdmin, observer = lost)
        eventually { lost.met.size >= 2 }
        handled.size.assert().isEqualTo(2)
        checkpoints.loadCheckpoint(group, BOARD, 0)?.position.assert().isEqualTo(5L)
    }

    @Test
    fun `a transactional producer committing a state event leaves a caught-up subscription with backlog 0 (#10556)`():
        Unit = runBlocking {
        val topic = newTopic(1)
        val ref = ORDER.ref("t", "o-tx")
        val groupName = "topic:$topic"
        val nodeCheckpoints = InMemoryCheckpointStore()
        val nodeLeases = InMemoryLeaseStore()
        val nodeLedger = InMemoryFailureLedger()
        val group = CheckpointGroup.of(topicGroup(SERVICE, topic), checkNotNull(topicAdmin.topicId(topic)))

        transactionalProducer("wow-it-state-tx-${System.nanoTime()}").use { tx ->
            tx.commitState(topic, ref, 1)
            eventually { endOf(topic, 0) == 2L }

            withTransactionalNode(topic, nodeCheckpoints, nodeLeases, nodeLedger) { meters, metrics ->
                eventually { versionsOf(ref) == listOf(1) }
                awaitCondition(10.seconds) {
                    nodeCheckpoints.loadCheckpoint(group, BOARD, 0)?.position == 2L
                }
                assertTopicMetrics(meters, metrics, groupName, backlog = 0.0, progress = 1.0, position = 2.0)
                nodeCheckpoints.loadCheckpoint(group, BOARD, 0)?.position.assert().isEqualTo(2L)

                // Live-committed second transaction (offset 2 + commit marker 3 -> end 4) and aborted transaction
                // (offset 4 + abort marker 5 -> end 6) both advance backlog back to 0.
                tx.commitState(topic, ref, 2)
                tx.abortState(topic, ref, 99)
                eventually { endOf(topic, 0) == 6L && versionsOf(ref) == listOf(1, 2) }
                awaitCondition(10.seconds) {
                    nodeCheckpoints.loadCheckpoint(group, BOARD, 0)?.position == 6L
                }
                assertTopicMetrics(meters, metrics, groupName, backlog = 0.0, progress = 1.0, position = 6.0)
                nodeCheckpoints.loadCheckpoint(group, BOARD, 0)?.position.assert().isEqualTo(6L)
            }

            // Restart from the checkpoint advanced past control markers: stays at backlog 0 and handles next commit.
            withTransactionalNode(topic, nodeCheckpoints, nodeLeases, nodeLedger) { meters, metrics ->
                assertTopicMetrics(meters, metrics, groupName, backlog = 0.0, progress = 1.0, position = 6.0)
                tx.commitState(topic, ref, 3)
                eventually { versionsOf(ref) == listOf(1, 2, 3) && endOf(topic, 0) == 8L }
                awaitCondition(10.seconds) {
                    metrics.sample()
                    topicGauge(meters, groupName, WowMetrics.BACKLOG.name) == 0.0 &&
                        topicGauge(meters, groupName, WowMetrics.POSITION.name) == 8.0
                }
                assertTopicMetrics(meters, metrics, groupName, backlog = 0.0, progress = 1.0, position = 8.0)
            }
        }
    }

    private suspend fun awaitCondition(timeout: Duration, condition: suspend () -> Boolean) {
        withTimeoutOrNull(timeout) {
            while (!condition()) {
                delay(20)
            }
        }
    }

    private fun transactionalProducer(transactionalId: String): KafkaProducer<String, ByteArray> =
        KafkaProducer<String, ByteArray>(
            mapOf(
                CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG to options.bootstrapServers,
                ProducerConfig.TRANSACTIONAL_ID_CONFIG to transactionalId,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to ByteArraySerializer::class.java,
            ),
        ).also { it.initTransactions() }

    private fun KafkaProducer<String, ByteArray>.commitState(topic: String, ref: AggregateRef, version: Int) {
        beginTransaction()
        send(stateProducerRecord(topic, EnvelopeCodec.placed(record(ref, version), 1))).get()
        commitTransaction()
    }

    private fun KafkaProducer<String, ByteArray>.abortState(topic: String, ref: AggregateRef, version: Int) {
        beginTransaction()
        send(stateProducerRecord(topic, EnvelopeCodec.placed(record(ref, version), 1))).get()
        abortTransaction()
    }

    private fun stateProducerRecord(topic: String, message: TopicMessage): ProducerRecord<String, ByteArray> =
        ProducerRecord(
            topic,
            0,
            message.key,
            message.value,
            message.headers.map { (k, v) -> RecordHeader(k, v.toByteArray(Charsets.UTF_8)) },
        )

    private suspend fun withTransactionalNode(
        topic: String,
        nodeCheckpoints: InMemoryCheckpointStore,
        nodeLeases: InMemoryLeaseStore,
        nodeLedger: InMemoryFailureLedger,
        block: suspend (SimpleMeterRegistry, NodeMetrics) -> Unit,
    ) {
        val source = KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL, admin = topicAdmin)
        val node = buildTransactionalNode(topic, source, nodeCheckpoints, nodeLeases, nodeLedger)
        try {
            node.start()
            node.topicSubscriptions.getValue(topic).awaitStarted()
            val meters = SimpleMeterRegistry()
            block(meters, NodeMetrics(node, meters, NodeSampler(node)))
        } finally {
            node.stop()
            source.close()
        }
    }

    private fun buildTransactionalNode(
        topic: String,
        source: KafkaPartitionedSource,
        nodeCheckpoints: InMemoryCheckpointStore,
        nodeLeases: InMemoryLeaseStore,
        nodeLedger: InMemoryFailureLedger,
    ): ServiceNode {
        val boardCommands = Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle("board", "item", it) }
        val serviceManifest = Manifest(
            service = ServiceInfo(SERVICE),
            contexts = listOf(
                ContextManifest(
                    "board",
                    aggregates = listOf(
                        AggregateManifest(
                            "item",
                            state = StateManifest(Manifest.schemaRef("board.item")),
                            commands = boardCommands,
                        ),
                    ),
                ),
            ),
        )
        val published = ManifestFragment(
            ORDER.context,
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        ORDER.context,
                        published = listOf(PublishedManifest(ORDER.name, topic)),
                    ),
                ),
            ),
        )
        return ServiceNode(
            service = SERVICE,
            node = "node-tx",
            address = "node-tx.internal:9090",
            models = listOf(aggregate<Any>("board", "item") { initial { Any() } }),
            manifest = serviceManifest,
            backends = BackendFactory {
                ContextBackends(InMemoryEventLog(1), nodeCheckpoints, nodeLeases, nodeLedger)
            },
            channel = LoopbackClusterChannel(),
            options = ServiceNodeOptions(
                cluster = CLUSTER,
                subscription = SubscriptionOptions(checkpointInterval = 20.milliseconds),
            ),
            subscriptions = object : SubscriptionFactory {
                override fun subscriptions(context: ContextNode): List<Subscription> = emptyList()

                override fun sourced(context: ContextNode): List<SourcedSubscription> = listOf(
                    SourcedSubscription(
                        Subscription(
                            BOARD,
                            SubscriptionFilter(ORDER.context, setOf(ORDER.name)),
                            context = "board",
                        ) { handled += Triple("node-tx", it.ref, it.version) },
                        setOf(ORDER),
                    ),
                )
            },
            contracts = ContractDirectory(serviceManifest, listOf(published)),
            topics = SourceTopics(source, producer = producer, admin = topicAdmin),
        )
    }

    private suspend fun assertTopicMetrics(
        meters: SimpleMeterRegistry,
        metrics: NodeMetrics,
        groupName: String,
        backlog: Double,
        progress: Double,
        position: Double,
    ) {
        metrics.sample()
        topicGauge(meters, groupName, WowMetrics.BACKLOG.name).assert().isEqualTo(backlog)
        topicGauge(meters, groupName, WowMetrics.PROGRESS.name).assert().isEqualTo(progress)
        topicGauge(meters, groupName, WowMetrics.POSITION.name).assert().isEqualTo(position)
    }

    private fun topicGauge(meters: SimpleMeterRegistry, groupName: String, metricName: String): Double = checkNotNull(
        meters.find(metricName)
            .tags(WowMetrics.GROUP, groupName, WowMetrics.SUBSCRIPTION, BOARD, WowMetrics.PARTITION, "0")
            .gauge(),
    ).value()

    /** Deletes the records of partition 0 of [topic] before [offset], as its retention does. */
    private fun deleteBefore(topic: String, offset: Long) {
        admin.deleteRecords(mapOf(TopicPartition(topic, 0) to RecordsToDelete.beforeOffset(offset))).all().get()
    }

    private suspend fun endOf(topic: String, partition: Int): Long =
        KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL).use { it.offsets(topic, partition).end }

    private suspend fun eventually(timeout: Duration = 60.seconds, condition: suspend () -> Boolean) {
        withTimeout(timeout) {
            while (!condition()) {
                delay(20)
            }
        }
    }

    private companion object {
        const val SERVICE = "board-service"
        const val BOARD = "Board.onOrder"
        const val PARTITIONS = 4
        val ORDER = AggregateType("sales", "order")
        val BOARD_ID = SubscriptionId(ORDER.context, BOARD)
        val CLUSTER = ClusterOptions(
            leaseTtl = 3.seconds,
            renewInterval = 500.milliseconds,
            memberTtl = 3.seconds,
            heartbeatInterval = 500.milliseconds,
            reconcileInterval = 200.milliseconds,
            routeRefreshInterval = 200.milliseconds,
        )

        fun record(ref: AggregateRef, version: Int) = StateEventRecord(
            ref = ref,
            version = version,
            commandId = "c-${ref.id}-$version",
            requestId = "r-${ref.id}-$version",
            commandType = "sales.order.Place",
            commitTime = version.toLong(),
            events = listOf(StateEventPayload("sales.order.Placed", 1, WowJson.mapper.readTree("""{"n":$version}"""))),
            state = PublishedState(version, "fp", WowJson.mapper.readTree("""{"total":$version}""")),
        )
    }
}
