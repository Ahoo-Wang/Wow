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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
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
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.AfterEach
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

    /** The offsets handled, in order. */
    private val handled = CopyOnWriteArrayList<Long>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    private fun entriesOf(read: Read): EntrySource {
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        return when (read) {
            Read.STREAM -> TopicEntries(TOPIC, source, 1, observer)
            Read.COMMANDS -> MessageEntries.commands(TOPIC, source, 1, observer)
            Read.RECEIPTS -> MessageEntries.receipts(TOPIC, source, 1, observer)
        }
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

        handled.assert().containsExactly(3L, 4L, 5L)
        source.gaps.assert().isEmpty()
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
            handled.assert().containsExactly(0L, 1L)
            checkpoint().assert().isEqualTo(2L)
        }

    /**
     * [topics] as Kafka's source reads them under `wow.kafka.offset-gap: fail`: a read from an offset the partition no
     * longer retains fails. While [down], every read does, as with a broker that is away.
     */
    private class StoppingAtGaps(private val topics: InMemoryTopics) : PartitionedSource by topics {
        /** The offsets the reads that met a gap were to start from. */
        val gaps = CopyOnWriteArrayList<Long>()

        @Volatile
        var down = false

        override fun read(topic: String, partition: Int, from: Long): Flow<SourceMessage> = flow {
            check(!down) { "The broker is away." }
            val start = topics.offsets(topic, partition).start
            if (from < start) {
                gaps += from
                error("Partition $partition of $topic no longer retains offset $from: it starts at $start.")
            }
            emitAll(topics.read(topic, partition, from))
        }
    }

    private companion object {
        const val TOPIC = "test.wow.trimmed"
        const val NAME = "Board.onOrder"
        val GROUP = testGroup("trimmed")
    }
}
