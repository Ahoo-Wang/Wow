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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.subscription.Handled
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

/**
 * #10999: partitions added to a topic while no node was reading it, or first seen by a node that starts, are read from
 * their beginning as those a running node sees are, whatever each subscription's start: what they hold was written
 * since the subscriptions first read the topic, so none of it is history a start chose to skip.
 */
class TopicOfflineGrowthTest : TopicSubscriptionsFixtures() {
    private val trimmed = CopyOnWriteArrayList<TrimmedStart>()
    private val trims = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is TrimmedStart) {
                trimmed += event
            }
        }
    }

    /** A subscription, where the host says it starts, if it does, and what it handled. */
    private class Reader(val start: SubscriptionStart? = null, subscriptionOf: (Handled) -> Subscription) {
        private val handled = Handled()
        val subscription = subscriptionOf(handled)

        fun versionsOf(id: String): List<Int> = handled.versionsOf(id)
    }

    /** A subscription of orders that starts [from], unless the host says [start]. */
    private fun reader(name: String, from: StartFrom = StartFrom.END, start: SubscriptionStart? = null) =
        Reader(start) { handled -> Subscription(name, FILTER, from) { handled.record(it) } }

    /** A saga whose members share one subscription, each having run alone before. */
    private fun shared(members: List<Reader>, start: SubscriptionStart? = null) = Reader(start) { handled ->
        Subscription.saga(SHARED, FILTER, StartFrom.END, memberNames = members.map { it.subscription.name }) {
            handled.record(it)
            HandledEntry.NOTHING
        }
    }

    /** A subscription of the receipts of commands, which starts [from]. */
    private fun receiver(name: String, from: StartFrom) = Reader { handled ->
        Subscription.messages(name, ORDER.context, from) {
            handled.record(it)
            HandledEntry.NOTHING
        }
    }

    /** [topics] as a node that asked for the topic's partitions a while ago sees them: the first [shown]. */
    private class Stale(private val topics: InMemoryTopics, @Volatile var shown: Int) : PartitionedSource by topics {
        override suspend fun partitions(topic: String): List<Int> = topics.partitions(topic).take(shown)
    }

    /** [kept], which takes no first checkpoint while [down]. */
    private class Refusing(private val kept: CheckpointStore) : CheckpointStore by kept {
        @Volatile
        var down = false

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            if (down) {
                throw StorageUnavailableException("The store takes no first checkpoint.")
            }
            return kept.begin(group, checkpoints)
        }
    }

    /** Starts [node] for [readers] on the topic, looking for new partitions every 50 ms, without waiting for it. */
    private suspend fun starting(
        readers: List<Reader>,
        node: String = "node-1",
        source: PartitionedSource = topics,
        store: CheckpointStore = checkpoints,
    ): TopicSubscriptions = TopicSubscriptions(
        service = SERVICE,
        topic = TOPIC,
        node = node,
        addressOf = { "$node.internal:9090" },
        source = source,
        checkpoints = store,
        leases = leases,
        ledger = ledger,
        subscriptions = readers.map { it.subscription },
        options = testOptions().copyWith(starts = startsOf(readers)),
        cluster = fastOptions(),
        partitionRefreshInterval = 50.milliseconds,
        observer = trims,
    ).also {
        started += it
        it.start()
    }

    private fun startsOf(readers: List<Reader>) =
        readers.mapNotNull { reader -> reader.start?.let { reader.subscription.id to it } }.toMap()

    /** [starting], and waits until the node reads its share of the topic. */
    private suspend fun reading(
        readers: List<Reader>,
        node: String = "node-1",
        source: PartitionedSource = topics,
        store: CheckpointStore = checkpoints,
    ): TopicSubscriptions = starting(readers, node, source, store).also { it.awaitStarted() }

    /** Reads the receipts topic for [readers], as a context reads the receipts of the commands its sagas sent. */
    private suspend fun receiving(readers: List<Reader>): TopicSubscriptions = TopicSubscriptions(
        service = SERVICE,
        topic = RECEIPTS,
        node = "node-1",
        addressOf = { "node-1.internal:9090" },
        source = topics,
        checkpoints = checkpoints,
        leases = leases,
        ledger = ledger,
        subscriptions = readers.map { it.subscription },
        options = testOptions(),
        cluster = fastOptions(),
        clock = Clock.systemUTC(),
        context = Dispatchers.Default,
        signals = SignalSender.NONE,
        entries = { source, partitions, incarnation ->
            MessageEntries.receipts(RECEIPTS, source, partitions, Observer.NONE, incarnation)
        },
        requireValidPartitions = false,
    ).also {
        started += it
        it.start()
        it.awaitStarted()
    }

    private suspend fun checkpointOf(reader: Reader, partition: Int, topic: String = TOPIC): Long? =
        checkpoints.loadCheckpoint(CheckpointGroup.of(topicGroup(SERVICE, topic)), reader.subscription.name, partition)
            ?.position

    /** Waits until each of [readers] has a checkpoint in each of [partitions]: where it starts there is settled. */
    private suspend fun settled(readers: List<Reader>, partitions: IntRange, topic: String = TOPIC) = eventually {
        readers.all { reader -> partitions.all { checkpointOf(reader, it, topic) != null } }
    }

    /** Creates the topic with two partitions, and has [readers] start in both on a node that is then stopped. */
    private suspend fun readBefore(readers: List<Reader>) {
        topics.create(TOPIC, 2)
        reading(readers).also { settled(readers, 0..1) }.stop()
    }

    /**
     * Publishes a record of an order of its own to [partition] of the topic, as a publisher whose log has [of]
     * partitions does, and returns the order's id, which begins with [name].
     */
    private suspend fun publishIn(partition: Int, name: String, of: Int = PARTITIONS): String {
        val id = generateSequence(0) { it + 1 }.map { "$name-$it" }
            .first { Partitioner.partitionOf(order(it), of) == partition }
        topics.send(TOPIC, EnvelopeCodec.placed(orderRecord(id, 1), of))
        return id
    }

    @Test
    fun `partitions added while no node ran are read from their beginning, whatever each start`(): Unit = runBlocking {
        val everything = listOf(reader("Board.onOrder", StartFrom.BEGINNING), reader("Saga.onOrder", StartFrom.JOIN))
        val onlyNew = listOf(reader(ENDING), reader("Audit.onOrder", start = LATER))
        val readers = everything + onlyNew
        topics.create(TOPIC, 2)
        val history = (0..1).map { publishIn(it, "history", of = 2) }
        val before = reading(readers)
        settled(readers, 0..1)
        eventually { everything.all { reader -> history.all { reader.versionsOf(it) == listOf(1) } } }
        before.stop()

        topics.grow(TOPIC, PARTITIONS)
        val added = (2..3).map { publishIn(it, "added") }
        reading(readers)

        eventually { readers.all { reader -> added.all { reader.versionsOf(it) == listOf(1) } } }
        // The first partitions go on from where they were: a later record of each comes after what they held.
        val later = (0..1).map { publishIn(it, "later", of = 2) }
        eventually { readers.all { reader -> later.all { reader.versionsOf(it) == listOf(1) } } }
        everything.forEach { reader -> history.forEach { reader.versionsOf(it).assert().containsExactly(1) } }
        onlyNew.forEach { reader -> history.forEach { reader.versionsOf(it).assert().isEmpty() } }
    }

    @Test
    fun `a receipt in a partition added while no node ran is read, whatever the start`(): Unit = runBlocking {
        // A receipts topic is placed by its key, over any number of partitions.
        val readers = listOf(receiver("Receipts", StartFrom.BEGINNING), receiver("LateReceipts", StartFrom.END))
        topics.create(RECEIPTS, 2)
        receiving(readers).also { settled(readers, 0..1, RECEIPTS) }.stop()

        topics.grow(RECEIPTS, 3)
        val id = generateSequence(0) { it + 1 }.map { "r-$it" }
            .first { topics.partitionOf(RECEIPTS, order(it).toString()) == 2 }
        topics.send(
            RECEIPTS,
            CommandMessages.receipt(
                CommandReceipt.Rejected<Any>(
                    id,
                    "stock.item.Reserve",
                    ITEM.ref("t", id),
                    ErrorInfo("e", "m"),
                    Causation("a", "b"),
                    ExecutionId(ORDER.context, "OrderSaga.onOrderPlaced", order(id), 1),
                ),
            ),
        )
        receiving(readers)

        eventually { readers.all { it.versionsOf(id) == listOf(1) } }
    }

    @Test
    fun `a node that starts on the grown topic before the running one sees it reads the added ones from 0`(): Unit =
        runBlocking {
            topics.create(TOPIC, 2)
            val readers = listOf(reader(ENDING), reader("Audit.onOrder", start = LATER))
            val stale = Stale(topics, shown = 2)
            val running = reading(readers, "node-old", stale)
            settled(readers, 0..1)
            topics.grow(TOPIC, PARTITIONS)
            val added = publishIn(PARTITIONS - 1, "added")
            // The node that starts owns the added partition among both.
            val newcomer = generateSequence(1) { it + 1 }.map { "node-$it" }
                .first { Hrw.owner(PARTITIONS - 1, listOf(it, "node-old"), PARTITIONS) == it }

            reading(readers, newcomer)

            eventually { readers.all { it.versionsOf(added) == listOf(1) } }
            // The running node sees the growth now, and joins again.
            val left = running.ownership
            stale.shown = PARTITIONS
            eventually {
                running.ownership.let { it != null && it !== left } &&
                    running.joinState == TopicSubscriptions.JoinState.READING
            }
            val later = publishIn(PARTITIONS - 1, "later")
            eventually { readers.all { it.versionsOf(later) == listOf(1) } }
            readers.forEach { it.versionsOf(added).assert().containsExactly(1) }
        }

    @Test
    fun `nodes that start together on a topic never read before start where each start says`(): Unit = runBlocking {
        topics.create(TOPIC, PARTITIONS)
        val partitions = 0 until PARTITIONS
        val history = partitions.map { publishIn(it, "history") }
        val readers = listOf(reader(ENDING), reader("Audit.onOrder", start = LATER))

        listOf("node-1", "node-2").map { async { reading(readers, it) } }.awaitAll()

        settled(readers, partitions)
        val later = partitions.map { publishIn(it, "later") }
        eventually { readers.all { reader -> later.all { reader.versionsOf(it).isNotEmpty() } } }
        readers.forEach { reader -> history.forEach { reader.versionsOf(it).assert().isEmpty() } }
    }

    @Test
    fun `a subscription deployed with the growth starts in every partition as its start says`(): Unit = runBlocking {
        val standing = reader(ENDING)
        readBefore(listOf(standing))
        topics.grow(TOPIC, PARTITIONS)
        val added = publishIn(PARTITIONS - 1, "added")
        val deployed = reader("Totals.onOrder")

        reading(listOf(standing, deployed))

        eventually { standing.versionsOf(added) == listOf(1) }
        settled(listOf(deployed), 0 until PARTITIONS)
        val later = publishIn(PARTITIONS - 1, "later")
        eventually { listOf(standing, deployed).all { it.versionsOf(later) == listOf(1) } }
        // What the partition held was history to the one that never read the topic.
        deployed.versionsOf(added).assert().isEmpty()
        standing.versionsOf(added).assert().containsExactly(1)
    }

    @Test
    fun `a shared saga reads what its former members missed of the partitions added while no node ran`(): Unit =
        runBlocking {
            val members = listOf(reader("OrderSaga.onPlaced"), reader("OrderSaga.onPaid"))
            readBefore(members)
            topics.grow(TOPIC, PARTITIONS)
            val added = publishIn(PARTITIONS - 1, "added")
            val saga = shared(members)

            reading(listOf(saga))

            eventually { saga.versionsOf(added) == listOf(1) }
        }

    @Test
    fun `a shared saga the host starts at the end leaves what its former members missed`(): Unit = runBlocking {
        val members = listOf(reader("OrderSaga.onPlaced"), reader("OrderSaga.onPaid"))
        readBefore(members)
        topics.grow(TOPIC, PARTITIONS)
        val added = publishIn(PARTITIONS - 1, "added")
        val saga = shared(members, start = SubscriptionStart.End)

        reading(listOf(saga))

        settled(listOf(saga), 0 until PARTITIONS)
        val later = publishIn(PARTITIONS - 1, "later")
        eventually { saga.versionsOf(later) == listOf(1) }
        saga.versionsOf(added).assert().isEmpty()
    }

    @Test
    fun `partitions of a count the node refused are read from their beginning after a restart at a valid one`(): Unit =
        runBlocking {
            val ending = reader(ENDING)
            topics.create(TOPIC, 2)
            val refusing = reading(listOf(ending))
            settled(listOf(ending), 0..1)
            topics.grow(TOPIC, 3)
            eventually { refusing.lastJoinFailure is InvalidTopicPartitionsException }
            val third = publishIn(2, "third")
            refusing.stop()
            topics.grow(TOPIC, PARTITIONS)
            val fourth = publishIn(3, "fourth")

            reading(listOf(ending))

            eventually { listOf(third, fourth).all { ending.versionsOf(it) == listOf(1) } }
        }

    @Test
    fun `what retention deleted from a partition added while no node ran stops its read, as any loss does`(): Unit =
        runBlocking {
            val ending = reader(ENDING)
            readBefore(listOf(ending))
            topics.grow(TOPIC, PARTITIONS)
            val lost = publishIn(PARTITIONS - 1, "lost")
            val kept = publishIn(PARTITIONS - 1, "kept")
            topics.retain(TOPIC, PARTITIONS - 1, 1)
            val stopping = TopicFaultSource(topics)

            reading(listOf(ending), source = stopping)

            eventually { stopping.gaps.size >= 3 }
            stopping.gaps.toSet().assert().containsExactly(0L)
            listOf(lost, kept).forEach { ending.versionsOf(it).assert().isEmpty() }
            checkpointOf(ending, PARTITIONS - 1).assert().isEqualTo(0L)
            // A loss of its own records, not a first read that begins where the topic does.
            trimmed.assert().isEmpty()
        }

    @Test
    fun `a node reads nothing until the store takes the added partitions' first checkpoints`(): Unit = runBlocking {
        val ending = reader(ENDING)
        readBefore(listOf(ending))
        topics.grow(TOPIC, PARTITIONS)
        val added = publishIn(PARTITIONS - 1, "added")
        val store = Refusing(checkpoints).also { it.down = true }

        val waiting = starting(listOf(ending), store = store)

        eventually { waiting.joinFailures >= 2 }
        waiting.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
        waiting.lastJoinFailure.assert().isInstanceOf(StorageUnavailableException::class.java)
        waiting.runtime.assert().isNull()

        store.down = false
        waiting.awaitStarted()

        waiting.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.READING)
        eventually { ending.versionsOf(added) == listOf(1) }
    }

    @Test
    fun `a running node goes on with the partitions it holds until the store takes the growth`(): Unit = runBlocking {
        val ending = reader(ENDING)
        topics.create(TOPIC, 2)
        val store = Refusing(checkpoints)
        val running = reading(listOf(ending), store = store)
        settled(listOf(ending), 0..1)
        store.down = true
        topics.grow(TOPIC, PARTITIONS)
        val added = publishIn(PARTITIONS - 1, "added")
        eventually { running.joinFailures >= 2 }

        val meanwhile = (0..1).map { publishIn(it, "meanwhile", of = 2) }

        eventually { meanwhile.all { ending.versionsOf(it) == listOf(1) } }
        running.joinState.assert().isEqualTo(TopicSubscriptions.JoinState.JOINING)
        ending.versionsOf(added).assert().isEmpty()

        store.down = false

        eventually { ending.versionsOf(added) == listOf(1) }
        meanwhile.forEach { ending.versionsOf(it).assert().containsExactly(1) }
    }

    private companion object {
        const val TOPIC = "wow.sales.offline.state"
        const val RECEIPTS = "wow.sales.offline.receipts"
        const val ENDING = "Reactor.onOrder"
        const val SHARED = "OrderSaga"
        val FILTER = SubscriptionFilter(ORDER.context, setOf(ORDER.name))

        /** After every record here was committed, at 1 s: past all a partition holds as a subscription starts there. */
        val LATER = SubscriptionStart.At(Instant.ofEpochSecond(100))
    }
}
