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

package me.ahoo.wow.observability

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SourcedSubscription
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The gauges [NodeMetrics] samples of what reads a topic stand for the same as those of what reads the log (#10404):
 * one row for each reader, a subscription to another context's stream and the context's command intake.
 */
class TopicReaderMetricsTest {
    /** What reads a topic: the [topic], its [subscription], and the [group] its metrics are tagged by. */
    enum class Reader(val topic: String, val subscription: String, val group: String) {
        STREAM(STREAM_TOPIC, BOARD, "topic:$STREAM_TOPIC"),
        INTAKE("wow.$SALES.commands", CommandIntake.NAME, "intake:$SALES"),
    }

    private val telemetry = Telemetry()
    private val topics = InMemoryTopics(PARTITIONS)

    /** The reads of the topics wait for it: until then, what they hold is the readers' backlog. */
    private val reads = CompletableDeferred<Unit>()

    /** Whether the broker refuses to say how far the topics reach. */
    @Volatile
    private var undescribed = false

    /** The partition of the topics whose reach the broker does not say, as one without a leader; none by default. */
    @Volatile
    private var leaderless: Int? = null

    /** Whether the broker refuses reads of the topics' partitions. */
    @Volatile
    private var refusing = false
    private val source = object : PartitionedSource by topics {
        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
            if (undescribed) throw TransportUnavailableException("The broker refuses $topic.")
            if (leaderless in partitions) throw TransportUnavailableException("Partition $leaderless has no leader.")
            return topics.offsets(topic, partitions)
        }

        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> = flow {
            reads.await()
            if (refusing) throw TransportUnavailableException("The broker refuses to read $topic partition $partition.")
            emitAll(topics.read(topic, partition, from, until))
        }
    }
    private val manifest = salesManifest()
    private val sender = CommandSender(ContractDirectory(manifest), SourceTopics(topics, producer = topics))

    /** The stock service's contract: it publishes the stream of its items. */
    private val publishing = ManifestFragment(
        STOCK,
        Manifest(
            contexts = listOf(ContextManifest(STOCK, published = listOf(PublishedManifest(ITEM.name, STREAM_TOPIC)))),
        ),
    )
    private val node = ServiceNode(
        SALES_SERVICE,
        "sales-1",
        "sales-1.internal:9090",
        listOf(orderModel()),
        manifest,
        InMemoryBackends(PARTITIONS),
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
        subscriptions = object : SubscriptionFactory {
            override fun subscriptions(context: ContextNode): List<Subscription> = emptyList()

            override fun sourced(context: ContextNode): List<SourcedSubscription> = listOf(
                SourcedSubscription(
                    Subscription(BOARD, SubscriptionFilter(STOCK, setOf(ITEM.name)), context = SALES) {},
                    setOf(ITEM),
                ),
            )
        },
        contracts = ContractDirectory(manifest, listOf(publishing)),
        topics = SourceTopics(source, producer = topics, intake = true),
    )

    @AfterEach
    fun stop(): Unit = runBlocking {
        reads.complete(Unit)
        node.stop()
    }

    /** Sends [reader] a message about the aggregate [id]. */
    private suspend fun send(reader: Reader, id: String) = when (reader) {
        Reader.STREAM -> topics.send(reader.topic, listOf(EnvelopeCodec.placed(reserved(id), PARTITIONS)))
        Reader.INTAKE -> sender.send(Command(id, "r-$id", ORDER.ref("t", id), PlaceOrder(1)))
    }

    /** The record of the item [id]'s first commit, as the stock service publishes it. */
    private fun reserved(id: String) = StateEventRecord(
        ref = ITEM.ref("t", id),
        version = 1,
        commandId = "c-$id",
        requestId = "r-$id",
        commandType = "$ITEM.Reserve",
        commitTime = 1_000L,
        events = listOf(StateEventPayload("$ITEM.Reserved", 1, WowJson.mapper.readTree("""{"quantity":1}"""))),
        state = null,
    )

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader of a topic is gauged behind it, then caught up, what retention dropped aside`(reader: Reader): Unit =
        runBlocking {
            // Dropped before it was read: no reader can be behind on it.
            val dropped = 3L
            (1..dropped).forEach { send(reader, "old-$it") }
            (0 until PARTITIONS).forEach { topics.retain(reader.topic, it, topics.offsets(reader.topic, it).end) }
            node.start()
            node.topicSubscriptions.getValue(STREAM_TOPIC).awaitStarted()
            val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
            fun gauge(metric: MetricSpec): List<Double> = telemetry.meters.find(metric.name)
                .tags(WowMetrics.GROUP, reader.group, WowMetrics.SUBSCRIPTION, reader.subscription)
                .gauges().map { it.value() }

            metrics.sample()
            gauge(WowMetrics.BACKLOG).assert().containsExactly(0.0, 0.0)
            gauge(WowMetrics.PROGRESS).assert().containsExactly(1.0, 1.0)

            // While its topic is unread a gauge says what it said before, here that nothing waits.
            undescribed = true
            (1..4).forEach { send(reader, "new-$it") }
            metrics.sample()
            gauge(WowMetrics.BACKLOG).assert().containsExactly(0.0, 0.0)
            undescribed = false
            metrics.sample()
            gauge(WowMetrics.BACKLOG).sum().assert().isEqualTo(4.0)
            gauge(WowMetrics.PROGRESS).min().assert().isLessThan(1.0)

            reads.complete(Unit)
            eventually {
                metrics.sample()
                gauge(WowMetrics.BACKLOG).sum() == 0.0
            }
            gauge(WowMetrics.PROGRESS).assert().containsExactly(1.0, 1.0)
            gauge(WowMetrics.POSITION).sum().assert().isEqualTo(dropped + 4.0)
            // It runs all its partitions, and says so: one series a subscription, one a partition for the stalls.
            gauge(WowMetrics.PAUSED_PARTITIONS).assert().containsExactly(0.0)
            gauge(WowMetrics.FAILING_PARTITIONS).assert().containsExactly(0.0)
            gauge(WowMetrics.THROTTLED_PARTITIONS).assert().containsExactly(0.0)
            gauge(WowMetrics.STALLED).assert().containsExactly(0.0, 0.0)
        }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a partition whose head cannot be read keeps its last gauges, while the others' follow the topic`(
        reader: Reader,
    ): Unit = runBlocking {
        node.start()
        node.topicSubscriptions.getValue(STREAM_TOPIC).awaitStarted()
        val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
        fun gauge(metric: MetricSpec, partition: Int): Double = telemetry.meters.get(metric.name)
            .tags(WowMetrics.GROUP, reader.group, WowMetrics.SUBSCRIPTION, reader.subscription)
            .tag(WowMetrics.PARTITION, partition.toString())
            .gauge().value()
        val (readable, missing) = 0 to 1
        metrics.sample()
        listOf(readable, missing).forEach {
            gauge(WowMetrics.BACKLOG, it).assert().isEqualTo(0.0)
            gauge(WowMetrics.PROGRESS, it).assert().isEqualTo(1.0)
        }

        // The reads wait: what each partition holds from now on is its backlog.
        leaderless = missing
        var sent = 0
        while ((0 until PARTITIONS).any { topics.offsets(reader.topic, it).end == 0L }) {
            send(reader, "new-${sent++}")
        }
        metrics.sample()
        gauge(WowMetrics.BACKLOG, readable).assert().isEqualTo(topics.offsets(reader.topic, readable).end.toDouble())
        gauge(WowMetrics.PROGRESS, readable).assert().isEqualTo(0.0)
        gauge(WowMetrics.BACKLOG, missing).assert().isEqualTo(0.0)
        gauge(WowMetrics.PROGRESS, missing).assert().isEqualTo(1.0)

        leaderless = null
        metrics.sample()
        listOf(readable, missing).forEach {
            gauge(WowMetrics.BACKLOG, it).assert().isEqualTo(topics.offsets(reader.topic, it).end.toDouble())
            gauge(WowMetrics.PROGRESS, it).assert().isEqualTo(0.0)
        }
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader whose partition reads fail is gauged in failing partitions until reads succeed again`(
        reader: Reader,
    ): Unit = runBlocking {
        refusing = true
        reads.complete(Unit)
        node.start()
        node.topicSubscriptions.getValue(STREAM_TOPIC).awaitStarted()
        val metrics = NodeMetrics(node, telemetry.meters, NodeSampler(node))
        fun gauge(metric: MetricSpec): List<Double> = telemetry.meters.find(metric.name)
            .tags(WowMetrics.GROUP, reader.group, WowMetrics.SUBSCRIPTION, reader.subscription)
            .gauges().map { it.value() }

        eventually {
            metrics.sample()
            gauge(WowMetrics.FAILING_PARTITIONS) == listOf(PARTITIONS.toDouble())
        }

        refusing = false
        // Send records across both partitions so every tail receives an entry and clears its failure immediately.
        (1..8).forEach { send(reader, "recover-$it") }
        eventually {
            metrics.sample()
            gauge(WowMetrics.FAILING_PARTITIONS) == listOf(0.0)
        }
    }

    private companion object {
        const val PARTITIONS = 2
        const val BOARD = "ItemBoard.onItem"
        const val STREAM_TOPIC = "wow.stock.item.state"
    }
}
