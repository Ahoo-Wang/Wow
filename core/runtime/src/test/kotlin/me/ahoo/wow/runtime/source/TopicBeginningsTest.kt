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
    private val source = StoppingAtGaps(topics)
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

    private fun entriesOf(read: Read): EntrySource = when (read) {
        Read.STREAM -> TopicEntries(TOPIC, source, 1, observer)
        Read.COMMANDS -> MessageEntries.commands(TOPIC, source, 1, observer)
        Read.RECEIPTS -> MessageEntries.receipts(TOPIC, source, 1, observer)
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
                CommandMessages.command(ClusterCodec.wire("stock.item.Reserve", Command(id, id, item, Reserve(1))), 0)
            Read.RECEIPTS -> CommandMessages.receipt(
                CommandReceipt.Rejected<Any>(
                    id,
                    "stock.item.Reserve",
                    item,
                    ErrorInfo("e", "m"),
                    Causation("a", "b"),
                    ExecutionId(ORDER.context, "OrderSaga.onOrderPlaced", order(id), 1),
                ),
            )
        }
    }

    /** A node's runtime of the topic, started on its partition: its one subscription reads from the beginning. */
    private suspend fun start(read: Read): SubscriptionRuntime = SubscriptionRuntime(
        GROUP,
        entriesOf(read),
        checkpoints,
        InMemoryFailureLedger(),
        listOf(
            Subscription.messages(NAME, ORDER.context) { entry ->
                handled += checkNotNull(entry.position).sequence - 1
                HandledEntry.NOTHING
            },
        ),
        testOptions(),
    ).also {
        started += it
        it.start(setOf(0))
    }

    private suspend fun checkpoint(): Long? = checkpoints.load(GROUP, NAME, 0)

    @Test
    fun `where a partition's first read began past records deleted is told once, by a line and a count`(): Unit =
        runBlocking {
            topics.create(OTHER, 3)
            (0..2).forEach { partition ->
                topics.send(OTHER, List(4) { TopicMessage.of("k", byteArrayOf(1), partition = partition) })
            }
            topics.retain(OTHER, 1, 2)
            // Emptied by its retention: read from its end.
            topics.retain(OTHER, 2, 4)
            val beginnings = TopicBeginnings(OTHER, topics, observer)

            LoggedEvents.of<TopicBeginnings>().use { logged ->
                // Each of two subscriptions asks for every partition.
                val starts = List(2) { (0..2).map { beginnings.checkpointIn(it) } }

                starts.toSet().assert().containsExactly(listOf(0L, 2L, 4L))
                logged.messages.map { it.substringBefore(", ") }.assert().containsExactly(
                    "Partition 1 of $OTHER is read from offset 2",
                    "Partition 2 of $OTHER is read from offset 4",
                )
            }
            observed.assert().containsExactly(TrimmedStart(OTHER, 1, 2), TrimmedStart(OTHER, 2, 4))
        }

    /**
     * A partition without a leader, a broker that refuses, a client that was closed: its start does not wait for them,
     * and takes nothing deleted for granted.
     */
    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a partition whose first offset cannot be read is read from 0, and stops there once its first records are gone`(
        read: Read,
    ): Unit = runBlocking {
        val ways = listOf<suspend () -> Nothing>(
            { throw TransportUnavailableException("The broker refuses.") },
            { throw CancellationException("The client was closed.") },
        )
        for (way in ways) {
            source.undescribed = way
            entriesOf(read).checkpointOf(SubscriptionStart.Beginning, 0).assert().isEqualTo(0L)
        }
        send(read, 5)
        topics.retain(TOPIC, 0, 3)

        start(read)
        eventually { source.gaps.size >= 3 }

        source.gaps.toSet().assert().containsExactly(0L)
        handled.assert().isEmpty()
        observed.assert().isEmpty()
    }

    @OptIn(ExperimentalCoroutinesApi::class) // The virtual time of the start.
    @Test
    fun `a broker that does not answer holds a partition's start up for a bounded time`() = runTest {
        source.undescribed = { awaitCancellation() }

        entriesOf(Read.STREAM).checkpointOf(SubscriptionStart.Beginning, 0).assert().isEqualTo(0L)

        currentTime.assert().isEqualTo(TopicBeginnings.READ_WITHIN.inWholeMilliseconds)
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

    /** A service starts at [first], the first offset retained, and goes down before it read; retention goes on. */
    private suspend fun deletedBeforeHandled(read: Read, first: Long) {
        send(read, 5)
        topics.retain(TOPIC, 0, first)
        source.down = true
        start(read).stop()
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
        val GROUP = testGroup("trimmed")
    }
}
