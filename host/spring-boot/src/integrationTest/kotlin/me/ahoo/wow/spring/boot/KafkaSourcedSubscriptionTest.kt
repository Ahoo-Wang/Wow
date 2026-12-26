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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicAdmin
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.tck.containers.WowContainers
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewPartitions
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.RecordsToDelete
import org.apache.kafka.common.TopicPartition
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
            admin = admin,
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

        val first = start("node-1", topic, admin = topicAdmin)
        val group = CheckpointGroup.of(topicGroup(SERVICE, topic), checkNotNull(topicAdmin.topicId(topic)))
        eventually { checkpoints.loadCheckpoint(group, BOARD, 0)?.position == 5L }
        handled.map { it.second }.assert().containsExactlyInAnyOrder(refs[3], refs[4])
        started.last().second.offsetGaps.assert().isZero()
        first.stop()

        publish(topic, *refs.drop(5).map { record(it, 1) }.toTypedArray(), partitions = 1)
        deleteBefore(topic, 7)
        start("node-1", topic, admin = topicAdmin)
        val again = started.last().second
        eventually { again.offsetGaps >= 2 }
        handled.size.assert().isEqualTo(2)
        checkpoints.loadCheckpoint(group, BOARD, 0)?.position.assert().isEqualTo(5L)
    }

    /** Deletes the records of partition 0 of [topic] before [offset], as its retention does. */
    private fun deleteBefore(topic: String, offset: Long) {
        admin.deleteRecords(mapOf(TopicPartition(topic, 0) to RecordsToDelete.beforeOffset(offset))).all().get()
    }

    private suspend fun endOf(topic: String, partition: Int): Long =
        KafkaPartitionedSource.create(options).use { it.offsets(topic, partition).end }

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
