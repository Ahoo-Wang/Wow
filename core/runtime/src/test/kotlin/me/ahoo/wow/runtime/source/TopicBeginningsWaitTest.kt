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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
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
import me.ahoo.wow.runtime.source.TopicBeginningsTest.Read
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.SMALL_BACKLOG
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A first read of a trimmed topic that waits for a catch-up permit or for `reads` asks once more for its first
 * retained offset before it opens (#10855): retention deleting on during the wait is no gap, whereas a worker that
 * already had a checkpoint before this start, or after a restart, stays as it is.
 */
class TopicBeginningsWaitTest {
    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }
    private val source = StoppingAtGaps(topics)
    private val baseCheckpoints = InMemoryCheckpointStore()
    private var checkpoints: CheckpointStore = baseCheckpoints
    private val observed = CopyOnWriteArrayList<ObservedEvent>()
    private val handled = CopyOnWriteArrayList<Pair<String, Long>>()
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

    private suspend fun send(read: Read, count: Int) {
        val start = topics.offsets(TOPIC, 0).end
        val batch = List(count) { i -> messageOf(read, "a-${start + i}") }
        topics.send(TOPIC, batch)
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

    private fun subscription(
        name: String,
        from: StartFrom = StartFrom.BEGINNING,
        onEntry: suspend (Long) -> Unit = {},
    ): Subscription = Subscription.messages(name, ORDER.context, from) { entry ->
        val offset = checkNotNull(entry.position).sequence - 1
        onEntry(offset)
        handled += name to offset
        HandledEntry.NOTHING
    }

    private suspend fun start(
        read: Read,
        subscriptions: List<Subscription> = listOf(subscription(NAME)),
        catchUps: Semaphore? = null,
        partitions: Set<Int> = setOf(0),
        entries: EntrySource = entriesOf(read),
    ): SubscriptionRuntime = SubscriptionRuntime(
        group = GROUP,
        source = entries,
        checkpoints = checkpoints,
        ledger = InMemoryFailureLedger(),
        subscriptions = subscriptions,
        options = testOptions(),
        observer = observer,
        catchUps = catchUps,
    ).also {
        started += it
        it.start(partitions)
    }

    private suspend fun checkpoint(name: String = NAME): Long? =
        checkpoints.loadCheckpoint(GROUP, name, 0)?.position

    @ParameterizedTest
    @EnumSource(Read::class)
    fun `a first read waiting for a catch-up permit moves with retention and reads without a gap`(
        read: Read,
    ): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(read, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val before = source.asked.get()

        LoggedEvents.of<TopicBeginnings>().use { logged ->
            start(read, catchUps = permits)
            checkpoint().assert().isEqualTo(3L)
            // Wait until open() read headOf() and is queued on the catch-up permit.
            eventually { source.asked.get() >= before + 2 }

            topics.retain(TOPIC, 0, 10)
            permits.release()
            eventually { checkpoint() == total.toLong() }

            source.gaps.assert().isEmpty()
            val expected = (10L until total.toLong()).toList().toTypedArray()
            handled.map { it.second }.assert().containsExactlyInAnyOrder(*expected)
            logged.messages.map { it.substringBefore(", ") }.assert().containsExactly(
                "Partition 0 of $TOPIC is read from offset 3",
                "Partition 0 of $TOPIC is read from offset 10",
            )
        }
        observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 3))
    }

    @Test
    fun `a first read placed late that waits for a catch-up permit moves with retention too`(): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        source.undescribed = { throw TransportUnavailableException("No leader.") }

        start(Read.STREAM, catchUps = permits)
        eventually { source.asked.get() >= 2 }
        source.undescribed = null
        eventually { checkpoint() == 3L }

        topics.retain(TOPIC, 0, 10)
        permits.release()
        eventually { checkpoint() == total.toLong() }

        source.gaps.assert().isEmpty()
        handled.map { it.second }.min().assert().isEqualTo(10L)
        observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 3))
    }

    @Test
    fun `a first read starting at 0 that is trimmed while waiting logs and counts the trimmed start once`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            val permits = Semaphore(1).also { it.acquire() }

            LoggedEvents.of<TopicBeginnings>().use { logged ->
                start(Read.STREAM, catchUps = permits)
                checkpoint().assert().isEqualTo(0L)
                observed.assert().isEmpty()

                topics.retain(TOPIC, 0, 10)
                permits.release()
                eventually { checkpoint() == total.toLong() }

                source.gaps.assert().isEmpty()
                handled.map { it.second }.min().assert().isEqualTo(10L)
                logged.messages.map { it.substringBefore(", ") }.assert().containsExactly(
                    "Partition 0 of $TOPIC is read from offset 10",
                )
            }
            observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 10))
        }

    @Test
    fun `a worker with an existing checkpoint stays at its gap while a new beginning worker moves on`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            checkpoints.saveAll(GROUP, listOf(Checkpoint.of(EXISTING, 0, 5L)))
            topics.retain(TOPIC, 0, 3)
            val permits = Semaphore(1).also { it.acquire() }

            val runtime = start(
                Read.STREAM,
                subscriptions = listOf(subscription(EXISTING), subscription(NAME)),
                catchUps = permits,
            )
            checkpoint(NAME).assert().isEqualTo(3L)

            topics.retain(TOPIC, 0, 10)
            permits.release()
            eventually { checkpoint(NAME) == total.toLong() && source.gaps.size >= 3 }

            source.gaps.toSet().assert().containsExactly(5L)
            checkpoint(EXISTING).assert().isEqualTo(5L)
            handled.filter { it.first == EXISTING }.assert().isEmpty()
            handled.filter { it.first == NAME }.map { it.second }.min().assert().isEqualTo(10L)
            runtime.progressOf.failing().map { it.subscription }.assert().containsExactly(EXISTING)
        }

    @Test
    fun `after a restart, a saved beginning checkpoint stops at a gap even while waiting for a permit`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            topics.retain(TOPIC, 0, 3)
            val permits = Semaphore(1).also { it.acquire() }

            start(Read.STREAM, catchUps = permits).stop()
            checkpoint().assert().isEqualTo(3L)

            start(Read.STREAM, catchUps = permits)
            topics.retain(TOPIC, 0, 10)
            permits.release()
            eventually { source.gaps.size >= 3 }

            source.gaps.toSet().assert().containsExactly(3L)
            handled.assert().isEmpty()
            checkpoint().assert().isEqualTo(3L)
        }

    @Test
    fun `a first read held back by reads with a small backlog moves with retention before opening`(): Unit =
        runBlocking {
            send(Read.STREAM, 20)
            topics.retain(TOPIC, 0, 3)
            val hold = CompletableDeferred<Unit>()

            val runtime = start(Read.STREAM, partitions = emptySet())
            runtime.startPartition(0, reads = hold)
            checkpoint().assert().isEqualTo(3L)

            topics.retain(TOPIC, 0, 10)
            hold.complete(Unit)
            eventually { checkpoint() == 20L }

            source.gaps.assert().isEmpty()
            handled.map { it.second }.assert().containsExactlyInAnyOrder(*(10L until 20L).toList().toTypedArray())
        }

    @Test
    fun `a subscription added while the partition waits for a catch-up permit moves with retention too`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            topics.retain(TOPIC, 0, 3)
            val permits = Semaphore(1).also { it.acquire() }

            val runtime = start(Read.STREAM, catchUps = permits)
            runtime.add(subscription(ADDED, StartFrom.BEGINNING))
            checkpoint(ADDED).assert().isEqualTo(3L)

            topics.retain(TOPIC, 0, 10)
            permits.release()
            eventually { checkpoint(NAME) == total.toLong() && checkpoint(ADDED) == total.toLong() }

            source.gaps.assert().isEmpty()
            handled.filter { it.first == NAME }.map { it.second }.min().assert().isEqualTo(10L)
            handled.filter { it.first == ADDED }.map { it.second }.min().assert().isEqualTo(10L)
        }

    @Test
    fun `a broker outage at the re-ask releases the catch-up permit and recovers once reachable`(): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val before = source.asked.get()

        val runtime = start(Read.STREAM, catchUps = permits)
        checkpoint().assert().isEqualTo(3L)
        eventually { source.asked.get() >= before + 2 }

        topics.retain(TOPIC, 0, 10)
        source.undescribed = { throw TransportUnavailableException("Broker down.") }
        val askedBefore = source.asked.get()
        permits.release()

        eventually { source.asked.get() >= askedBefore + 2 && runtime.progressOf.failing().isNotEmpty() }
        // Permit is not held across backoff while the broker is down.
        eventually { permits.tryAcquire().also { if (it) permits.release() } }

        source.undescribed = null
        eventually { checkpoint() == total.toLong() && runtime.progressOf.failing().isEmpty() }
        source.gaps.assert().isEmpty()
        handled.map { it.second }.min().assert().isEqualTo(10L)
    }

    @Test
    fun `a re-ask that fails after saving moves again when retention advances before the retry`(): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val headCalls = AtomicInteger()
        val failOnceAfterMove = AtomicBoolean(false)
        val delegate = entriesOf(Read.STREAM)
        val flakyEntries = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                headCalls.incrementAndGet()
                if (failOnceAfterMove.compareAndSet(true, false)) {
                    topics.retain(TOPIC, 0, 15)
                    throw TransportUnavailableException("Head unavailable after refresh.")
                }
                return delegate.headOf(partition)
            }
        }

        start(Read.STREAM, catchUps = permits, entries = flakyEntries)
        checkpoint().assert().isEqualTo(3L)
        eventually { headCalls.get() >= 1 }

        topics.retain(TOPIC, 0, 10)
        failOnceAfterMove.set(true)
        permits.release()
        eventually { checkpoint() == total.toLong() }

        source.gaps.assert().isEmpty()
        handled.map { it.second }.min().assert().isEqualTo(15L)
    }

    @Test
    fun `when retention moves past the old head, the permit stays held for the refreshed backlog`(): Unit = runBlocking {
        val initial = SMALL_BACKLOG + 20
        send(Read.STREAM, initial)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val before = source.asked.get()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sub = subscription(NAME) { offset ->
            if (offset == initial.toLong() + 10L) {
                entered.complete(Unit)
                release.await()
            }
        }

        start(Read.STREAM, subscriptions = listOf(sub), catchUps = permits)
        checkpoint().assert().isEqualTo(3L)
        eventually { source.asked.get() >= before + 2 }

        // Append past initial head and trim past it so the old target is already behind the new beginning.
        send(Read.STREAM, SMALL_BACKLOG + 80)
        val newStart = initial.toLong() + 10L
        topics.retain(TOPIC, 0, newStart)
        permits.release()

        eventually { entered.isCompleted }
        permits.availablePermits.assert().isEqualTo(0)

        release.complete(Unit)
        eventually { permits.availablePermits == 1 }
        source.gaps.assert().isEmpty()
        handled.map { it.second }.min().assert().isEqualTo(newStart)
    }

    @Test
    fun `another owner's checkpoint saved during the wait is not overwritten at the re-ask`(): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }

        start(Read.STREAM, catchUps = permits)
        checkpoint().assert().isEqualTo(3L)

        // Another owner handled up to 5 with leader epoch 1 before retention moved to 10.
        checkpoints.saveAll(GROUP, listOf(Checkpoint.of(NAME, 0, 5L, leaderEpoch = 1)))
        topics.retain(TOPIC, 0, 10)
        permits.release()
        eventually { source.gaps.size >= 3 }

        source.gaps.toSet().assert().containsExactly(5L)
        checkpoints.loadCheckpoint(GROUP, NAME, 0).assert().isEqualTo(Checkpoint.of(NAME, 0, 5L, 1))
        handled.assert().isEmpty()
    }

    private companion object {
        const val TOPIC = "test.wow.trimmed.wait"
        const val NAME = "Board.onOrder"
        const val EXISTING = "Existing.onOrder"
        const val ADDED = "Totals.onOrder"
        val GROUP: CheckpointGroup = testGroup("trimmed-wait")
    }
}
