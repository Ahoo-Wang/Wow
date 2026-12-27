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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Where a subscription that reads a topic from its beginning starts once retention has deleted the topic's first
 * records (#10336): at the first record retained, which is no loss. From then on it has a checkpoint, also before it
 * handled anything, and what is deleted after that is a loss, which stops the read. The same for every topic a node
 * reads: another context's stream, its own commands and its receipts.
 */
class TopicBeginningsTest {
    /** What a node reads a topic as. */
    enum class Read { STREAM, COMMANDS, RECEIPTS }

    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }
    private val source = TopicFaultSource(topics)
    private val checkpoints = InMemoryCheckpointStore()
    private val observed = CopyOnWriteArrayList<ObservedEvent>()

    /** The offsets handled: of different aggregates, so in any order. */
    private val handled = CopyOnWriteArrayList<Long>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    private fun entriesOf(read: Read, topic: String = TOPIC, partitions: Int = 1): EntrySource = when (read) {
        Read.STREAM -> TopicEntries(topic, source, partitions, observer)
        Read.COMMANDS -> MessageEntries.commands(topic, source, partitions, observer)
        Read.RECEIPTS -> MessageEntries.receipts(topic, source, partitions, partitions, observer)
    }

    /** Sends the topic [count] more records, each of an aggregate of its own. */
    private suspend fun send(read: Read, count: Int) = repeat(count) {
        val id = "a-${topics.offsets(TOPIC, 0).end}"
        topics.send(TOPIC, messageOf(read, id))
    }

    private fun messageOf(read: Read, id: String): TopicMessage {
        val item: AggregateRef = ITEM.ref("t", id)
        return when (read) {
            Read.STREAM -> EnvelopeCodec.placed(orderRecord(id, 1), 1)
            Read.COMMANDS ->
                CommandMessages.command(ClusterCodec.wire("stock.item.Reserve", Command(id, id, item, Reserve(1))), 1)
            Read.RECEIPTS -> CommandMessages.receipt(
                CommandReceipt.Rejected<Any>(
                    id,
                    "stock.item.Reserve",
                    item,
                    ErrorInfo("e", "m"),
                    Causation("a", "b"),
                    ExecutionId(ORDER.context, "OrderSaga.onOrderPlaced", order(id), 1),
                ),
                0,
            )
        }
    }

    /** A node's runtime of the topic, started on its partition: each of [names] reads it [from] where it says. */
    private suspend fun start(
        read: Read,
        names: List<String> = listOf(NAME),
        from: (String) -> StartFrom = { StartFrom.BEGINNING },
    ) = SubscriptionRuntime(
        GROUP,
        entriesOf(read),
        checkpoints,
        InMemoryFailureLedger(),
        names.map { name ->
            Subscription.messages(name, ORDER.context, from(name)) { entry ->
                handled += checkNotNull(entry.position).sequence - 1
                HandledEntry.NOTHING
            }
        },
        testOptions(),
    ).also {
        started += it
        it.start(setOf(0))
    }

    private suspend fun checkpoint(): Long? = checkpoints.loadCheckpoint(GROUP, NAME, 0)?.position

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `where a partition's first read began past records deleted is told once, with what becomes of them`(
        read: Read,
    ): Unit = runBlocking {
        topics.create(OTHER, 3)
        (0..2).forEach { partition ->
            topics.send(OTHER, List(4) { TopicMessage.of("k", byteArrayOf(1), partition = partition) })
        }
        topics.retain(OTHER, 1, 2)
        // Emptied by its retention: read from its end.
        topics.retain(OTHER, 2, 4)
        val entries = entriesOf(read, OTHER, 3)
        val lost = when (read) {
            Read.STREAM -> "What they build from the topic lacks them."
            Read.COMMANDS -> "The commands among them never run, though their senders were told accepted."
            Read.RECEIPTS -> "The receipts among them never reach the handlers that wait for them."
        }

        LoggedEvents.of<TopicBeginnings>().use { logged ->
            // Each of two subscriptions asks for every partition.
            val starts = List(2) { (0..2).map { entries.checkpointOf(SubscriptionStart.Beginning, it) } }

            starts.toSet().assert().containsExactly(listOf(0L, 2L, 4L))
            logged.messages.map { it.substringBefore(", ") }.assert().containsExactly(
                "Partition 1 of $OTHER is read from offset 2",
                "Partition 2 of $OTHER is read from offset 4",
            )
            logged.messages.forEach { it.assert().endsWith(lost) }
        }
        observed.assert().containsExactly(TrimmedStart(OTHER, 1, 2), TrimmedStart(OTHER, 2, 4))
    }

    @Test
    fun `a first read whose offset moved on before it was saved is told again, and counted once`(): Unit = runBlocking {
        send(Read.STREAM, 5)
        val entries = entriesOf(Read.STREAM)

        LoggedEvents.of<TopicBeginnings>().use { logged ->
            for (first in listOf(2, 4, 4)) {
                topics.retain(TOPIC, 0, first.toLong())
                entries.checkpointOf(SubscriptionStart.Beginning, 0).assert().isEqualTo(first.toLong())
            }

            logged.messages.map { it.substringBefore(", ") }.assert().containsExactly(
                "Partition 0 of $TOPIC is read from offset 2",
                "Partition 0 of $TOPIC is read from offset 4",
            )
        }
        observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 2))
    }

    /** A partition without a leader, a broker that refuses, a client that was closed: none tells where it begins. */
    private val untold = listOf<suspend () -> Nothing>(
        { throw TransportUnavailableException("The broker refuses.") },
        { throw CancellationException("The client was closed.") },
    )

    /** Never at 0, which would be a gap for good once the first records are deleted. */
    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a partition whose first offset cannot be read is not read until it can, then from it, without a restart`(
        read: Read,
    ): Unit = runBlocking {
        send(read, 5)
        topics.retain(TOPIC, 0, 3)
        source.undescribed = untold.first()
        val runtime = LoggedEvents.of<SubscriptionRuntime>().use { logged ->
            start(read).also {
                // At the first attempt already, with the failure's structured reason rather than raw broker text.
                logged.messages.single { it.startsWith("Nothing of partition 0 of group ") }
                    .assert()
                    .contains(TransportUnavailableException::class.java.name)
                    .doesNotContain("The broker refuses.")
            }
        }
        for (way in untold) {
            source.undescribed = way
            val asked = source.asked.get()
            eventually { source.asked.get() >= asked + 3 }
            runtime.progressOf.failing().map { it.subscription to it.failure }.assert()
                .containsExactly(NAME to TransportUnavailableException::class.java.name)
        }
        checkpoint().assert().isNull()
        observed.assert().isEmpty()

        source.undescribed = null
        eventually { checkpoint() == 5L }

        handled.assert().containsExactlyInAnyOrder(3L, 4L)
        source.gaps.assert().isEmpty()
        observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 3))
        runtime.progressOf.failing().assert().isEmpty()
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a subscription placed late takes no loss from the one that read the partition before`(
        read: Read,
    ): Unit = runBlocking {
        send(read, 5)
        source.down = true
        start(read).stop()
        checkpoint().assert().isEqualTo(0L)
        topics.retain(TOPIC, 0, 3)
        source.down = false

        source.undescribed = untold.first()
        val asked = source.asked.get()
        start(read, listOf(NAME, ADDED))
        eventually { source.asked.get() >= asked + 2 }
        source.gaps.assert().isEmpty()
        source.undescribed = null
        eventually { checkpoints.loadCheckpoint(GROUP, ADDED, 0)?.position == 5L && source.gaps.size >= 3 }

        // What was deleted after the first one's checkpoint is its loss: it stays before it.
        source.gaps.toSet().assert().containsExactly(0L)
        checkpoint().assert().isEqualTo(0L)
        handled.assert().containsExactlyInAnyOrder(3L, 4L)
    }

    @Test
    fun `a start at the end that cannot be told is asked again too`(): Unit = runBlocking {
        send(Read.STREAM, 5)
        source.undescribed = untold.first()
        val runtime = start(Read.STREAM, from = { StartFrom.END })
        eventually { runtime.progressOf.failing().isNotEmpty() }

        source.undescribed = null
        eventually { checkpoint() == 5L && runtime.progressOf.failing().isEmpty() }
        send(Read.STREAM, 1)
        eventually { checkpoint() == 6L }

        handled.assert().containsExactly(5L)
        observed.assert().isEmpty()
    }

    /** The first of a group to have a checkpoint in a partition makes the others ones that join it later (`JOIN`). */
    @ParameterizedTest
    @EnumSource(Read::class)
    fun `two new subscriptions of which one start is told have no checkpoint, and one that joins reads the history`(
        read: Read,
    ): Unit = runBlocking {
        send(read, 5)
        source.undescribed = untold.first()
        source.oneDescribed = true
        val from = { name: String -> if (name == ADDED) StartFrom.END else StartFrom.JOIN }
        val before = start(read, listOf(NAME, ADDED), from)
        val asked = source.asked.get()
        eventually { source.asked.get() >= asked + 3 }
        before.progressOf.failing().map { it.subscription }.assert().containsExactlyInAnyOrder(NAME, ADDED)
        checkpoints.list(GROUP).assert().isEmpty()
        before.stop()
        checkpoints.list(GROUP).assert().isEmpty()

        source.undescribed = null
        start(read, listOf(NAME, ADDED), from)
        eventually { checkpoint() == 5L && checkpoints.loadCheckpoint(GROUP, ADDED, 0)?.position == 5L }

        handled.assert().containsExactlyInAnyOrder(0L, 1L, 2L, 3L, 4L)
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the start.
    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a broker that does not answer holds a partition's start up for a bounded time`(read: Read) = runTest {
        source.undescribed = { awaitCancellation() }

        val started = runCatching { entriesOf(read).checkpointOf(SubscriptionStart.Beginning, 0) }

        currentTime.assert().isEqualTo(TopicBeginnings.READ_WITHIN.inWholeMilliseconds)
        started.exceptionOrNull().assert().isInstanceOf(TransportUnavailableException::class.java)
    }

    @Test
    fun `subscriptions that start alike ask once how far their partition reaches`(): Unit = runBlocking {
        send(Read.STREAM, 5)
        topics.retain(TOPIC, 0, 3)

        val names = listOf("a", "b", "c")
        start(Read.STREAM, names)

        source.asked.get().assert().isEqualTo(1)
        names.map { checkNotNull(checkpoints.loadCheckpoint(GROUP, it, 0)?.position) >= 3L }.assert().containsOnly(true)
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a new subscription of a topic whose first records are deleted reads on from the first one retained`(
        read: Read,
    ): Unit = runBlocking {
        send(read, 5)
        topics.retain(TOPIC, 0, 3)

        start(read)
        eventually { checkpoint() == 5L }
        send(read, 1)
        eventually { checkpoint() == 6L }

        handled.assert().containsExactlyInAnyOrder(3L, 4L, 5L)
        source.gaps.assert().isEmpty()
        observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 3))
    }

    /** A checkpoint of 0 is one as any other: it is never taken for a start from the beginning. */
    @ParameterizedTest
    @EnumSource(Read::class)
    fun `what is deleted after a start at offset 0, before anything was handled, stops the read at the next start`(
        read: Read,
    ): Unit = runBlocking {
        deletedBeforeHandled(read, 0)
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `what is deleted after a start at the first record retained, before anything was handled, stops the read alike`(
        read: Read,
    ): Unit = runBlocking {
        deletedBeforeHandled(read, 3)
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `what is deleted after a start at offset 0 told late, before anything was handled, stops the read alike`(
        read: Read,
    ): Unit = runBlocking {
        deletedBeforeHandled(read, 0, late = true)
    }

    /**
     * A service starts at [first], the first offset retained, told [late] or at once, and goes down before it read;
     * retention goes on.
     */
    private suspend fun deletedBeforeHandled(read: Read, first: Long, late: Boolean = false) {
        send(read, 5)
        topics.retain(TOPIC, 0, first)
        source.down = true
        source.undescribed = untold.first().takeIf { late }
        val before = start(read)
        if (late) {
            source.undescribed = null
            eventually { checkpoint() == first }
        }
        before.stop()
        checkpoint().assert().isEqualTo(first)

        topics.retain(TOPIC, 0, first + 1)
        source.down = false
        start(read)
        eventually { source.gaps.size >= 3 }

        source.gaps.toSet().assert().containsExactly(first)
        handled.assert().isEmpty()
        checkpoint().assert().isEqualTo(first)
        // Told as where the first start began, when it was past records deleted; the second start is none.
        val told = if (first == 0L) emptyList<ObservedEvent>() else listOf(TrimmedStart(TOPIC, 0, first))
        observed.toList().assert().isEqualTo(told)
    }

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a partition whose retention passed what a subscription has yet to read stops its read`(read: Read): Unit =
        runBlocking {
            send(read, 2)
            start(read).also { eventually { checkpoint() == 2L } }.stop()
            send(read, 3)
            topics.retain(TOPIC, 0, 4)

            start(read)
            eventually { source.gaps.size >= 3 }

            source.gaps.toSet().assert().containsExactly(2L)
            handled.assert().containsExactlyInAnyOrder(0L, 1L)
            checkpoint().assert().isEqualTo(2L)
        }

    private companion object {
        const val TOPIC = "test.wow.trimmed"
        const val OTHER = "test.wow.other"
        const val NAME = "Board.onOrder"
        const val ADDED = "Totals.onOrder"
        val GROUP = testGroup("trimmed")
    }
}
