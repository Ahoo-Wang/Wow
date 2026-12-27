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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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
import me.ahoo.wow.runtime.subscription.topicOffsetsWithin
import me.ahoo.wow.spi.transport.BoundedOffsets
import me.ahoo.wow.spi.transport.BoundedOffsetsSource
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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

        /** By topic and partition, what asking how far that partition reaches comes to, alone or among others. */
        val leaderless = ConcurrentHashMap<Pair<String, Int>, suspend () -> Nothing>()

        /** By topic, how long an answer for some of its partitions takes, by how many are asked for together. */
        val slowed = ConcurrentHashMap<String, (Int) -> Duration>()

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
            partitions.forEach { leaderless[topic to it]?.invoke() }
            slowed[topic]?.let { takes -> delay(takes(partitions.size)) }
            return topics.offsets(topic, partitions).mapValues {
                PartitionOffsets.of(it.value.start, it.value.end + past)
            }
        }
    }

    /** The [topics] of a source that tells their incarnation and bounds each partition itself, as Kafka's does. */
    private class BoundedTopics(private val topics: InMemoryTopics) :
        PartitionedSource by topics,
        BoundedOffsetsSource {
        /** The topics asked for their partitions, each bounded, and those asked for several without a bound. */
        val bounded = CopyOnWriteArrayList<String>()
        val unbounded = CopyOnWriteArrayList<String>()

        override suspend fun incarnation(topic: String): String = "incarnation-a"

        override suspend fun offsetsWithin(
            topic: String,
            partitions: Collection<Int>,
            timeout: Duration,
        ): BoundedOffsets {
            bounded += topic
            return BoundedOffsets(topics.offsets(topic, partitions))
        }

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
            if (partitions.size > 1) unbounded += topic
            return topics.offsets(topic, partitions)
        }
    }

    private val topics = InMemoryTopics(PARTITIONS).also { topics ->
        Reader.entries.forEach { topics.create(it.topic, PARTITIONS) }
    }
    private val source = RefusingSource(topics)
    private val manifest = accountsManifest(BANK)
    private val sender = CommandSender(ContractDirectory(manifest), SourceTopics(topics, producer = topics))

    /** A node whose board reads the orders' stream and whose intake runs the bank's commands, both waiting for `slow`. */
    private fun readingNode(source: PartitionedSource): ServiceNode = ServiceNode(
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

    private suspend fun startedNode(source: PartitionedSource = this.source): ServiceNode =
        readingNode(source).also { node ->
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
    fun `a partition whose end cannot be read is named alone, and hides no other partition's lag`(
        reader: Reader,
    ): Unit =
        runBlocking {
            val health = startedHealth()
            eventually { (0 until PARTITIONS).all { (reader.topic to it) in source.begun } }
            (1..MESSAGES).forEach { send(reader, "a-$it") }
            // One that holds messages, so the lag without it is below the bound that degrades the reader by itself.
            val missing = (0 until PARTITIONS).first { topics.offsets(reader.topic, it).end > 0L }
            val behind = MESSAGES - topics.offsets(reader.topic, missing).end

            // Refused, ended with a cancellation of its own, or never answered, as by a partition without a leader.
            val ways = listOf<suspend () -> Nothing>(
                { throw TransportUnavailableException("The broker refuses alice ${reader.topic}.") },
                { throw CancellationException("The client was closed.") },
                { awaitCancellation() },
            )
            for (way in ways) {
                source.leaderless[reader.topic to missing] = way
                val partial = health.sampled(reader)
                partial.details["unreadPartitions"].assert().isEqualTo(listOf(missing))
                partial.details.containsKey("unread").assert().isFalse()
                partial.details["lag"].assert().isEqualTo(behind)
                partial.status.assert().isEqualTo(HealthStatus.DEGRADED)
                val other = health.sampled(reader.other)
                other.details.containsKey("unreadPartitions").assert().isFalse()
                other.status.assert().isEqualTo(HealthStatus.UP)
            }

            source.leaderless.clear()
            val whole = health.sampled(reader)
            whole.details.containsKey("unreadPartitions").assert().isFalse()
            whole.details["lag"].assert().isEqualTo(MESSAGES)
            slow.complete(Unit)
            eventually { health.sampled(reader).let { it.details["lag"] == 0L && it.status == HealthStatus.UP } }
        }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the sample.
    @ParameterizedTest
    @EnumSource(Reader::class)
    fun `a partition that does not answer is the only one unread, and holds the sample up by one read timeout at most`(
        reader: Reader,
    ) {
        val node = runBlocking { startedNode() }
        runBlocking { eventually { Reader.entries.all { node.runtimeOf(it).positions().size == PARTITIONS } } }
        val missing = 1
        source.leaderless[reader.topic to missing] = { awaitCancellation() }
        runTest {
            val sampler = NodeSampler(node, 10.seconds, readTimeout = 5.seconds)
            val group = node.runtimeOf(reader).shown()

            val sample = sampler.sample()

            currentTime.assert().isLessThanOrEqualTo(5.seconds.inWholeMilliseconds)
            sample.unreadHeads.assert().isEmpty()
            sample.unreadPartitions.assert().containsExactly(group to missing)
            sample.unreadPartitionsOf(group).assert().containsExactly(missing)
            sample.unreadPartitionsOf(node.runtimeOf(reader.other).shown()).assert().isEmpty()
            sample.heads.keys.filter { it.first == group }.map { it.second }.assert()
                .containsExactlyInAnyOrderElementsOf((0 until PARTITIONS) - missing)
            (0 until PARTITIONS).filter { sample.isUnread(group, it) }.assert().containsExactly(missing)
            sample.answered(group).assert().isFalse()
            sample.answered(node.runtimeOf(reader.other).shown()).assert().isTrue()

            // The whole topic away, then back but for that partition, then all of it.
            source.undescribed[reader.topic] = { throw TransportUnavailableException("The broker is away.") }
            val away = sampler.sample()
            away.unreadHeads.assert().containsExactly(group)
            away.unreadPartitions.assert().isEmpty()
            (0 until PARTITIONS).all { away.isUnread(group, it) }.assert().isTrue()
            source.undescribed.clear()
            sampler.sample().unreadPartitions.assert().containsExactly(group to missing)
            source.leaderless.clear()
            sampler.sample().answered(group).assert().isTrue()
        }
    }

    /** How a source that bounds each partition itself answers: what it is asked, and within what. */
    private class BoundedSource(
        topics: InMemoryTopics,
        private val answer: suspend (Collection<Int>, Duration) -> BoundedOffsets,
    ) : PartitionedSource by topics, BoundedOffsetsSource {
        override suspend fun offsetsWithin(
            topic: String,
            partitions: Collection<Int>,
            timeout: Duration,
        ): BoundedOffsets = answer(partitions, timeout)

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> =
            error("Asked for its partitions without a bound.")
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the reads.
    @Test
    fun `a source that bounds its partitions itself is asked once, for less than the time its caller has`() = runTest {
        val asked = ArrayList<Pair<Collection<Int>, Duration>>()
        val refused = TransportUnavailableException("Partition 1 has no leader.")
        val held = mapOf(0 to PartitionOffsets.of(0, 3))
        val bounded = BoundedSource(topics) { partitions, timeout ->
            asked += partitions to timeout
            BoundedOffsets(held, mapOf(1 to refused))
        }
        val answer = topicOffsetsWithin(ORDER_TOPIC, bounded, listOf(0, 1), 5.seconds)
        answer.offsets.assert().isEqualTo(held)
        answer.failures.assert().isEqualTo(mapOf(1 to refused))
        answer.failure.assert().isSameAs(refused)
        asked.assert().containsExactly(listOf(0, 1) to 4800.milliseconds)

        // One that fails as a whole, or keeps to no bound, never holds its caller up past its time.
        val failing = BoundedSource(topics) { _, _ -> error("closed") }
        val closed = topicOffsetsWithin(ORDER_TOPIC, failing, listOf(0), 5.seconds)
        closed.offsets.assert().isEmpty()
        closed.failure.assert().isInstanceOf(IllegalStateException::class.java)
        currentTime.assert().isEqualTo(0L)
        val stuck = BoundedSource(topics) { _, _ -> awaitCancellation() }
        topicOffsetsWithin(ORDER_TOPIC, stuck, listOf(0, 1), 5.seconds).offsets.assert().isEmpty()
        currentTime.assert().isEqualTo(5.seconds.inWholeMilliseconds)
    }

    @Test
    fun `a source is asked for each partition on its own only when it does not answer for all of them together`() =
        runTest {
            val asked = CopyOnWriteArrayList<List<Int>>()
            var lacking = emptySet<Int>()
            val counted = object : PartitionedSource by topics {
                override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
                    asked += partitions.toList()
                    return topics.offsets(topic, partitions - lacking)
                }
            }
            topicOffsetsWithin(ORDER_TOPIC, counted, emptyList(), 5.seconds).offsets.assert().isEmpty()
            asked.assert().isEmpty()
            topicOffsetsWithin(ORDER_TOPIC, counted, listOf(0, 1), 5.seconds).offsets.keys.assert()
                .containsExactlyInAnyOrder(0, 1)
            asked.assert().containsExactly(listOf(0, 1))

            // An answer without one of them is no answer for it, and no failure either.
            asked.clear()
            lacking = setOf(1)
            val partial = topicOffsetsWithin(ORDER_TOPIC, counted, listOf(0, 1), 5.seconds)
            partial.offsets.keys.assert().containsExactly(0)
            partial.failure.assert().isNull()
            // Only for the one it lacks: the other is told.
            asked.assert().containsExactly(listOf(0, 1), listOf(1))
        }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the sample.
    @Test
    fun `topics read whole in more than half of the read timeout have nothing unread, and their readers are UP`() {
        val node = runBlocking { startedNode() }
        val placed = Reader.entries.flatMap { reader -> (0 until PARTITIONS).map { reader.topic to it } }
        runBlocking { eventually { source.begun.containsAll(placed) } }
        // Slow for all the partitions together, and slower still for each on its own.
        Reader.entries.forEach { reader ->
            source.slowed[reader.topic] = { count -> if (count > 1) 3.seconds else 1.minutes }
        }
        val health =
            SubscriptionsHealth(HealthOptions(), Clock.systemUTC(), System::nanoTime, { emptyList() }, { emptyList() })
        runTest {
            val sample = NodeSampler(node, 10.seconds, readTimeout = 5.seconds).sample()

            currentTime.assert().isEqualTo(3.seconds.inWholeMilliseconds)
            sample.unreadHeads.assert().isEmpty()
            sample.unreadPartitions.assert().isEmpty()
            Reader.entries.forEach { reader ->
                val runtime = node.runtimeOf(reader)
                sample.heads.keys.filter { it.first == runtime.shown() }.map { it.second }.assert()
                    .containsExactlyInAnyOrderElementsOf(0 until PARTITIONS)
                val shown = health.of(listOf(runtime), sample).components.single().component(reader.subscription)!!
                shown.status.assert().isEqualTo(HealthStatus.UP)
            }
        }
    }

    @Test
    fun `a node asks a source that bounds its partitions itself once for each topic, through the incarnation guards`() {
        val bounded = BoundedTopics(topics)
        val node = runBlocking { startedNode(bounded) }
        runBlocking { eventually { Reader.entries.all { node.runtimeOf(it).positions().size == PARTITIONS } } }
        runTest {
            val sample = NodeSampler(node, 10.seconds, readTimeout = 5.seconds).sample()

            bounded.bounded.assert().containsExactlyInAnyOrderElementsOf(Reader.entries.map { it.topic })
            bounded.unbounded.assert().isEmpty()
            Reader.entries.all { sample.answered(node.runtimeOf(it).shown()) }.assert().isTrue()
        }
    }

    /** A source whose every call first does what it is given: [together] for several partitions, or [alone] for one. */
    private class TimedSource(
        private val topics: InMemoryTopics,
        private val together: suspend () -> Unit,
        private val alone: suspend (Int) -> Unit,
    ) : PartitionedSource by topics {
        /** The calls made, by their partitions, and how many of them still run. */
        val asked = CopyOnWriteArrayList<List<Int>>()
        val running = AtomicInteger()

        override suspend fun offsets(topic: String, partitions: Collection<Int>): Map<Int, PartitionOffsets> {
            asked += partitions.toList()
            running.incrementAndGet()
            try {
                if (partitions.size > 1) together() else alone(partitions.single())
                return topics.offsets(topic, partitions)
            } finally {
                running.decrementAndGet()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the read.
    @Test
    fun `a partition asked for on its own has all the time left once the call for all of them has failed`() = runTest {
        val refused = TransportUnavailableException("The broker refuses them together.")
        val timed = TimedSource(topics, { throw refused }, { if (it == 1) delay(3.seconds) })

        val answer = topicOffsetsWithin(ORDER_TOPIC, timed, listOf(0, 1), 5.seconds)

        currentTime.assert().isEqualTo(3.seconds.inWholeMilliseconds)
        answer.offsets.keys.assert().containsExactlyInAnyOrder(0, 1)
        answer.failures.assert().isEmpty()
        timed.asked.assert().containsExactlyInAnyOrder(listOf(0, 1), listOf(0), listOf(1))
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the read.
    @Test
    fun `partitions that all answer on their own end the call for all of them that still hangs`() = runTest {
        val timed = TimedSource(topics, { awaitCancellation() }, { delay(1.seconds) })

        val answer = topicOffsetsWithin(ORDER_TOPIC, timed, listOf(0, 1), 5.seconds)

        // Asked on their own once half of the time is gone.
        currentTime.assert().isEqualTo(3500L)
        answer.offsets.keys.assert().containsExactlyInAnyOrder(0, 1)
        answer.failure.assert().isNull()
        timed.running.get().assert().isEqualTo(0)
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the read.
    @Test
    fun `a call for all partitions that fails late leaves those asked on their own the rest of the time`() = runTest {
        val refused = TransportUnavailableException("Partition 1 has no leader.")
        val timed = TimedSource(
            topics,
            {
                delay(3.seconds)
                throw refused
            },
            { if (it == 1) awaitCancellation() else delay(2.seconds) },
        )

        val answer = topicOffsetsWithin(ORDER_TOPIC, timed, listOf(0, 1), 5.seconds)

        currentTime.assert().isEqualTo(5.seconds.inWholeMilliseconds)
        answer.offsets.keys.assert().containsExactly(0)
        answer.failures.assert().isEmpty()
        answer.failure.assert().isSameAs(refused)
        timed.running.get().assert().isEqualTo(0)
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the read.
    @Test
    fun `a partition that failed on its own is no failure once the call for all of them tells it`() = runTest {
        val timed = TimedSource(
            topics,
            { delay(3.seconds) },
            { if (it == 1) throw TransportUnavailableException("One call at a time.") else awaitCancellation() },
        )

        val answer = topicOffsetsWithin(ORDER_TOPIC, timed, listOf(0, 1), 5.seconds)

        currentTime.assert().isEqualTo(3.seconds.inWholeMilliseconds)
        answer.offsets.keys.assert().containsExactlyInAnyOrder(0, 1)
        answer.failures.assert().isEmpty()
        answer.failure.assert().isNull()
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the read.
    @Test
    fun `failing single-partition calls do not cancel a healthy joint call that still finishes in time`() = runTest {
        val timed = TimedSource(
            topics,
            { delay(3.seconds) },
            { throw TransportUnavailableException("One call at a time.") },
        )

        val answer = topicOffsetsWithin(ORDER_TOPIC, timed, listOf(0, 1), 5.seconds)

        currentTime.assert().isEqualTo(3.seconds.inWholeMilliseconds)
        answer.offsets.keys.assert().containsExactlyInAnyOrder(0, 1)
        answer.failures.assert().isEmpty()
        answer.failure.assert().isNull()
    }

    @Test
    fun `a caller that is cancelled ends the call for all partitions and each call for one, and gets no answer`() =
        runTest {
            val stuck = TimedSource(topics, { awaitCancellation() }, { awaitCancellation() })
            val answers = CopyOnWriteArrayList<BoundedOffsets>()
            val reading = launch { answers += topicOffsetsWithin(ORDER_TOPIC, stuck, listOf(0, 1), 5.seconds) }
            delay(3.seconds)
            stuck.running.get().assert().isEqualTo(3)

            reading.cancelAndJoin()

            stuck.running.get().assert().isEqualTo(0)
            answers.assert().isEmpty()
        }

    @Test
    fun `a read of a topic's offsets ends with its caller, its cancellation no failure of the read`(): Unit = runBlocking {
        source.leaderless[ORDER_TOPIC to 1] = { awaitCancellation() }
        val answers = CopyOnWriteArrayList<BoundedOffsets>()
        val reading = launch { answers += topicOffsetsWithin(ORDER_TOPIC, source, listOf(0, 1), 1.minutes) }
        yield()

        reading.cancelAndJoin()

        reading.isCancelled.assert().isTrue()
        answers.assert().isEmpty()
    }

    @Test
    fun `sampler logs each missing partition with its own cause across partial, whole, and recovered rounds`() {
        val node = runBlocking { startedNode() }
        runBlocking { eventually { Reader.entries.all { node.runtimeOf(it).positions().size == PARTITIONS } } }
        val topic = Reader.STREAM.topic
        val group = node.runtimeOf(Reader.STREAM).shown().display
        val lines = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(NodeSampler::class.java) as Logger
        logger.addAppender(lines)
        try {
            runTest {
                val sampler = NodeSampler(node, 10.seconds, readTimeout = 5.seconds)
                // Partition 0 refuses, partition 1 answers, partition 2 hangs -> each missing partition logs its own cause.
                source.leaderless[topic to 0] = { throw TransportUnavailableException("Partition 0 refused.") }
                source.leaderless[topic to 2] = { awaitCancellation() }
                sampler.sample()

                // Whole topic away -> one WARN for the whole topic, keeping partition failure state until recovery.
                source.undescribed[topic] = { throw TransportUnavailableException("Broker down.") }
                sampler.sample()

                // Back to partial (partition 0 still failing, partition 2 recovered), then all healthy.
                source.undescribed.clear()
                source.leaderless.remove(topic to 2)
                sampler.sample()
                source.leaderless.clear()
                sampler.sample()
            }
        } finally {
            logger.detachAppender(lines)
        }
        val warns = lines.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        val infos = lines.list.filter { it.level == Level.INFO }.map { it.formattedMessage }
        warns.any { "fails to read the head of partition 0 of $group" in it }.assert().isTrue()
        warns.any { "takes longer than 5s to read the head of partition 2 of $group" in it }.assert().isTrue()
        warns.none { "fails to read the head of partition 2 of $group" in it }.assert().isTrue()
        warns.any { "fails to read the heads of $group" in it }.assert().isTrue()
        infos.any { "can read the heads of $group again" in it }.assert().isTrue()
        infos.any { "can read the head of partition 2 of $group again" in it }.assert().isTrue()
        infos.any { "can read the head of partition 0 of $group again" in it }.assert().isTrue()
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
