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

package me.ahoo.wow.runtime.health

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SourcedSubscription
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.node.runtimes
import me.ahoo.wow.runtime.source.ORDER
import me.ahoo.wow.runtime.source.ORDER_TOPIC
import me.ahoo.wow.runtime.source.orderRecord
import me.ahoo.wow.runtime.source.publish
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Whether what reads a topic is behind, or cannot read, shows in the node's health as it does for what reads the log
 * (#10404). Each case has a row for every reader of a topic: a subscription to another context's stream, and the
 * context's command intake. One node runs both, so each row also sees that the other reader's health is its own.
 */
class TopicReadHealthTest : NodeHealthFixtures() {
    /** What reads a topic: the [topic], and its [subscription]. */
    enum class Reader(val topic: String, val subscription: String) {
        STREAM(ORDER_TOPIC, BOARD),
        INTAKE("wow.$BANK.commands", CommandIntake.NAME),
        ;

        /** The reader that is not this one. */
        val other: Reader get() = entries.single { it != this }
    }

    /** The [topics] whose broker refuses the reads of some, as an ACL does, or does not say how far some reach. */
    private class RefusingSource(private val topics: InMemoryTopics) : PartitionedSource by topics {
        val unreadable = CopyOnWriteArraySet<String>()

        /** How far each partition's end stands past its last record, as a transaction's control record leaves it. */
        @Volatile
        var past = 0L

        /** The topics' partitions whose read has begun: from then on only their next message can be refused. */
        val begun: MutableSet<Pair<String, Int>> = ConcurrentHashMap.newKeySet()

        /** By topic, what asking how far its partitions reach comes to. */
        val undescribed = ConcurrentHashMap<String, suspend () -> Nothing>()

        private fun refuse(topic: String) {
            if (topic in unreadable) {
                throw TransportUnavailableException("The broker refuses alice $topic.")
            }
        }

        override fun read(
            topic: String,
            partition: Int,
            from: me.ahoo.wow.spi.transport.ReadPosition,
            until: Long?,
        ): Flow<me.ahoo.wow.spi.transport.SourceSignal> = flow {
            refuse(topic)
            begun += topic to partition
            topics.read(topic, partition, from, until).collect {
                refuse(topic)
                emit(it)
            }
        }

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
            undescribed[topic]?.invoke()
            return topics.offsets(topic, partitions).mapValues {
                PartitionOffsets.of(it.value.start, it.value.end + past)
            }
        }
    }

    private val topics = InMemoryTopics(PARTITIONS).also { topics ->
        Reader.entries.forEach { topics.create(it.topic, PARTITIONS) }
    }
    private val source = RefusingSource(topics)
    private val manifest = accountsManifest(BANK)
    private val sender = CommandSender(ContractDirectory(manifest), SourceTopics(topics, producer = topics))

    /** A node whose board reads the orders' stream and whose intake runs the bank's commands, both waiting for `slow`. */
    private fun readingNode(): ServiceNode = ServiceNode(
        NODE_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(account(gate = slow)),
        manifest,
        backends,
        channel,
        options = fastNodeOptions(),
        subscriptions = object : SubscriptionFactory {
            override fun subscriptions(context: ContextNode): List<Subscription> = emptyList()

            override fun sourced(context: ContextNode): List<SourcedSubscription> = listOf(
                SourcedSubscription(
                    Subscription(BOARD, SubscriptionFilter(ORDER.context, setOf(ORDER.name)), context = BANK) {
                        slow.await()
                    },
                    setOf(ORDER),
                ),
            )
        },
        contracts = ContractDirectory(manifest, listOf(SALES)),
        topics = SourceTopics(source, producer = topics, intake = true),
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun startedNode(): ServiceNode = readingNode().also { node ->
        node.start()
        node.topicSubscriptions.getValue(Reader.STREAM.topic).awaitStarted()
        eventually { node.context(BANK).ownership.owned.size == PARTITIONS }
    }

    private suspend fun startedHealth(): NodeHealth =
        health(startedNode(), HealthOptions(storeDownAfter = Duration.ZERO, lagDegradedAt = MESSAGES))

    /** The runtime of [reader] on this node. */
    private fun ServiceNode.runtimeOf(reader: Reader): SubscriptionRuntime =
        runtimes.single { runtime -> runtime.subscriptionIds.any { it.name == reader.subscription } }

    /** Sends [reader] a message about the aggregate [id]. */
    private suspend fun send(reader: Reader, id: String) = when (reader) {
        Reader.STREAM -> topics.publish(orderRecord(id, 1), topic = reader.topic)
        Reader.INTAKE ->
            sender.send(ClusterCodec.wire("$ACCOUNT.Deposit", Command(id, "r-$id", ACCOUNT.ref("t", id), Deposit(1))))
    }

    /** What the health shows of [reader], sampled now. */
    private suspend fun NodeHealth.sampled(reader: Reader): ComponentHealth {
        sample()
        return health().component(NodeHealth.SUBSCRIPTIONS)!!.components.flatMap { it.components }
            .single { it.name == reader.subscription }
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader behind its topic shows its lag, degraded from its bound, until it catches up`(reader: Reader): Unit =
        runBlocking {
            val health = startedHealth()
            (1..MESSAGES).forEach { send(reader, "a-$it") }

            val behind = health.sampled(reader)
            behind.details["lag"].assert().isEqualTo(MESSAGES)
            behind.status.assert().isEqualTo(HealthStatus.DEGRADED)
            val other = health.sampled(reader.other)
            other.details["lag"].assert().isEqualTo(0L)
            other.status.assert().isEqualTo(HealthStatus.UP)

            slow.complete(Unit)
            eventually { health.sampled(reader).let { it.details["lag"] == 0L && it.status == HealthStatus.UP } }
        }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader whose read keeps failing is degraded, with since when and the failure's class, until it reads again`(
        reader: Reader,
    ): Unit = runBlocking {
        val health = startedHealth()
        slow.complete(Unit)
        // Owned is not yet reading: a partition that began to read only now would be refused, and named, as well.
        eventually { (0 until PARTITIONS).all { (reader.topic to it) in source.begun } }
        // Joined and reading: the broker refuses the reads from the next message on.
        source.unreadable += reader.topic
        send(reader, "a-1")

        eventually { health.sampled(reader).status == HealthStatus.DEGRADED }
        val failing = health.sampled(reader)

        @Suppress("UNCHECKED_CAST")
        val partition = (failing.details["failing"] as List<Map<String, Any?>>).single()
        partition["failure"].assert().isEqualTo(TransportUnavailableException::class.java.name)
        (partition["failingMillis"] as Long).assert().isGreaterThanOrEqualTo(0L)
        topics.offsets(reader.topic, partition["partition"] as Int).end.assert().isEqualTo(1L)
        // The failure's class alone, never its message, which here names a user.
        failing.details.toString().assert().doesNotContain("alice")
        health.sampled(reader.other).status.assert().isEqualTo(HealthStatus.UP)
        // What cannot be read never takes the node out of service.
        health.readiness().status.assert().isEqualTo(HealthStatus.UP)

        source.unreadable -= reader.topic
        // Both awaited: the message may be handled a moment before its read counts as good again.
        eventually { health.sampled(reader).let { it.details["lag"] == 0L && it.status == HealthStatus.UP } }
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a topic whose ends cannot be read is named unread, degraded, and hides no other's lag`(reader: Reader): Unit =
        runBlocking {
            val health = startedHealth()
            // Wait until every partition has completed initial placement so undescribed exercises unread alone.
            eventually { (0 until PARTITIONS).all { (reader.topic to it) in source.begun } }
            send(reader.other, "a-1")

            // Refused, or ended with a cancellation of its own, which is not the sample's.
            val ways = listOf<suspend () -> Nothing>(
                { throw TransportUnavailableException("The broker refuses alice ${reader.topic}.") },
                { throw CancellationException("The client was closed.") },
            )
            for (way in ways) {
                source.undescribed[reader.topic] = way
                val unread = health.sampled(reader)
                unread.details["unread"].assert().isEqualTo(true)
                unread.details.containsKey("lag").assert().isFalse()
                unread.status.assert().isEqualTo(HealthStatus.DEGRADED)
                val other = health.sampled(reader.other)
                other.details["lag"].assert().isEqualTo(1L)
                other.details.containsKey("unread").assert().isFalse()
            }

            source.undescribed -= reader.topic
            eventually { health.sampled(reader).let { it.details["lag"] == 0L && it.status == HealthStatus.UP } }
        }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader whose topic's ends cannot be read as its node first starts reads all of it once they can`(
        reader: Reader,
    ): Unit = runBlocking {
        // A partition without a leader, say.
        source.undescribed[reader.topic] = { throw TransportUnavailableException("The broker is away.") }
        send(reader, "a-1")

        val health = health(startedNode(), HealthOptions(handoverGrace = Duration.ZERO, topicsRequired = false))
        eventually { health.sampled(reader).details["failing"].let { it is List<*> && it.size == PARTITIONS } }
        val unplaced = health.sampled(reader)
        unplaced.status.assert().isEqualTo(HealthStatus.DEGRADED)
        unplaced.details["unread"].assert().isEqualTo(true)
        unplaced.details["failing"].toString().assert().contains(TransportUnavailableException::class.java.name)
        // The node holds its share of the topic, though it reads none of it yet: it stays in service.
        health.health().component(NodeHealth.OWNERSHIP)!!.status.assert().isEqualTo(HealthStatus.UP)
        health.readiness().status.assert().isEqualTo(HealthStatus.UP)

        source.undescribed -= reader.topic
        eventually { !health.sampled(reader).details.containsKey("failing") }
        health.sampled(reader).details["lag"].assert().isEqualTo(1L)
        slow.complete(Unit)
        eventually { health.sampled(reader).let { it.details["lag"] == 0L && it.status == HealthStatus.UP } }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the sample.
    @Test
    fun `topics whose broker does not answer hold the sample up by one read timeout together, and hide no log's heads`() {
        val node = runBlocking { startedNode() }
        Reader.entries.forEach { source.undescribed[it.topic] = { awaitCancellation() } }
        runTest {
            val sample = NodeSampler(node, 10.seconds, readTimeout = 5.seconds).sample()

            currentTime.assert().isEqualTo(5.seconds.inWholeMilliseconds)
            val readers = Reader.entries.map { node.runtimeOf(it).shown() }
            sample.unreadHeads.assert().containsExactlyInAnyOrderElementsOf(readers)
            val log = node.context(BANK).logGroups.single().subscriptions.group
            sample.heads.keys.map { it.first }.toSet().assert().containsExactly(log)
        }
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader is behind in the partitions it runs that were sampled, not in one it took or gave up since`(
        reader: Reader,
    ): Unit = runBlocking {
        val runtime = startedNode().runtimeOf(reader)
        eventually { runtime.positions().size == PARTITIONS }
        // Sampled while this node ran partition 0 and another it has given up since; it took the rest since.
        val heads = mapOf(0 to 3L, PARTITIONS to 50L).entries.associate { (partition, end) ->
            (runtime.shown() to partition) to PartitionOffsets.of(0, end)
        }
        val sample = NodeSample(1L, heads, emptyMap(), null, emptySet(), emptySet())

        val health = SubscriptionsHealth(HealthOptions(), Clock.systemUTC(), { 2L }, { emptyList() }, { emptyList() })
            .of(listOf(runtime), sample)

        val shown = health.components.single().component(reader.subscription)!!
        shown.details["lag"].assert().isEqualTo(3L)
        shown.status.assert().isEqualTo(HealthStatus.UP)
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader of a topic that retention emptied before it read is not behind`(reader: Reader): Unit = runBlocking {
        send(reader, "a-1")
        (0 until PARTITIONS).forEach { topics.retain(reader.topic, it, topics.offsets(reader.topic, it).end) }

        val health = startedHealth()

        health.sampled(reader).details["lag"].assert().isEqualTo(0L)
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader is behind by what it has in hand, also once retention has passed it`(reader: Reader): Unit =
        runBlocking {
            val node = startedNode()
            val health = health(node, HealthOptions(storeDownAfter = Duration.ZERO))
            (1..MESSAGES).forEach { send(reader, "a-$it") }
            eventually { node.runtimeOf(reader).positions().sumOf { it.inFlight }.toLong() == MESSAGES }

            (0 until PARTITIONS).forEach { topics.retain(reader.topic, it, topics.offsets(reader.topic, it).end) }

            health.sampled(reader).details["lag"].assert().isEqualTo(MESSAGES)
            slow.complete(Unit)
            eventually { health.sampled(reader).details["lag"] == 0L }
        }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a reader whose topic ends in a record it passes over has caught up`(reader: Reader): Unit = runBlocking {
        val health = startedHealth()
        // An envelope of a format this version does not read, its key naming no aggregate: nothing to park.
        topics.send(reader.topic, TopicMessage.of("no-ref", LATER_FORMAT.toByteArray(), partition = 0))

        eventually { health.sampled(reader).details["lag"] == 0L }
    }

    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a topic whose head stays one ahead of the last record stays UP and is never waiting (#10643)`(
        reader: Reader,
    ): Unit = runBlocking {
        val now = AtomicLong(1_000_000L)
        val node = startedNode()
        eventually { (0 until PARTITIONS).all { (reader.topic to it) in source.begun } }
        val options = HealthOptions(storeDownAfter = Duration.ZERO)
        val health = healthOf(node, options) { sampler -> NodeHealth(node, sampler, options, nanos = now::get) }
        source.past = 1L

        health.sampled(reader).status.assert().isEqualTo(HealthStatus.UP)
        now.addAndGet(2.minutes.inWholeNanoseconds)
        val after = health.sampled(reader)
        after.status.assert().isEqualTo(HealthStatus.UP)
        after.details.containsKey("waiting").assert().isFalse()
    }

    private companion object {
        const val BOARD = "Board.onOrder"
        const val MESSAGES = 5L
        const val LATER_FORMAT = """{"format":2,"kind":"state-event","id":"sales.order/t/o-1@2","payload":{}}"""
        val ACCOUNT = AggregateType(BANK, "account")
        val SALES = ManifestFragment(
            "sales",
            Manifest(
                contexts = listOf(
                    ContextManifest("sales", published = listOf(PublishedManifest("order", ORDER_TOPIC))),
                ),
            ),
        )
    }
}
