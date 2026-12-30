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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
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
import me.ahoo.wow.runtime.subscription.EntryDecoder
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.ExternalSink
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.SMALL_BACKLOG
import me.ahoo.wow.runtime.subscription.SinkPreparation
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceSignal
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A first read starting at an instant ([SubscriptionStart.At]) re-checks the partition's first retained offset right
 * before it opens (#11056): retention deleting on during the search, a failed save, a catch-up permit wait, or sink
 * preparation moves this start forward without a gap, whereas another owner's checkpoint or a checkpoint loaded after a
 * restart stays where it is.
 */
class TopicInstantStartWaitTest {
    private val topics = InMemoryTopics(1).also { it.create(TOPIC, 1) }
    private val source = TopicFaultSource(topics)
    private var topicSource: PartitionedSource = source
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
        Read.STREAM -> TopicEntries(TOPIC, topicSource, 1, observer)
        Read.COMMANDS -> MessageEntries.commands(TOPIC, topicSource, 1, observer)
        Read.RECEIPTS -> MessageEntries.receipts(TOPIC, topicSource, 1, 1, observer)
    }

    /** Sends [count] records; stream records at offset n carry commitTime (n + 1) seconds. */
    private suspend fun send(read: Read, count: Int) {
        val start = topics.offsets(TOPIC, 0).end
        val batch = List(count) { i ->
            val offset = start + i
            messageOf(read, "a-$offset", (offset + 1) * 1_000)
        }
        topics.send(TOPIC, batch)
    }

    private fun messageOf(read: Read, id: String, commitTime: Long): TopicMessage {
        val item: AggregateRef = ITEM.ref("t", id)
        return when (read) {
            Read.STREAM -> EnvelopeCodec.placed(orderRecord(id, 1).copyWith(commitTime = commitTime), 1)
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

    private fun subscription(
        name: String,
        from: StartFrom = StartFrom.END,
        onEntry: suspend (Long) -> Unit = {},
    ): Subscription = Subscription.messages(name, ORDER.context, from) { entry ->
        val offset = checkNotNull(entry.position).sequence - 1
        onEntry(offset)
        handled += name to offset
        HandledEntry.NOTHING
    }

    private fun second(n: Long): SubscriptionStart.At = SubscriptionStart.At(Instant.ofEpochSecond(n))

    private fun startsOf(vararg pairs: Pair<String, SubscriptionStart>): Map<SubscriptionId, SubscriptionStart> =
        pairs.associate { (name, start) -> SubscriptionId(ORDER.context, name) to start }

    private suspend fun start(
        read: Read = Read.STREAM,
        subscriptions: List<Subscription> = listOf(subscription(NAME)),
        starts: Map<SubscriptionId, SubscriptionStart> = startsOf(NAME to second(2)),
        catchUps: Semaphore? = null,
        entries: EntrySource = entriesOf(read),
        options: SubscriptionOptions = testOptions(),
    ): SubscriptionRuntime = SubscriptionRuntime(
        group = GROUP,
        source = entries,
        checkpoints = checkpoints,
        ledger = InMemoryFailureLedger(),
        subscriptions = subscriptions,
        options = options.copyWith(starts = starts),
        observer = observer,
        catchUps = catchUps,
    ).also {
        started += it
        it.start(setOf(0))
    }

    private suspend fun checkpoint(name: String = NAME): Long? =
        checkpoints.loadCheckpoint(GROUP, name, 0)?.position

    @Test
    fun `a clipped instant start waiting for a catch-up permit moves with retention without a gap`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            topics.retain(TOPIC, 0, 3)
            val permits = Semaphore(1).also { it.acquire() }
            val headCalls = AtomicInteger()
            val delegate = entriesOf(Read.STREAM)
            val counted = object : EntrySource by delegate {
                override suspend fun headOf(partition: Int): Long {
                    headCalls.incrementAndGet()
                    return delegate.headOf(partition)
                }
            }

            LoggedEvents.of<TopicBeginnings>().use { logged ->
                start(Read.STREAM, catchUps = permits, entries = counted)
                eventually { checkpoint() == 3L && headCalls.get() >= 1 }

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
    fun `an untrimmed instant start starting at 0 that is trimmed while waiting logs and counts once`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            val permits = Semaphore(1).also { it.acquire() }
            val headCalls = AtomicInteger()
            val delegate = entriesOf(Read.STREAM)
            val counted = object : EntrySource by delegate {
                override suspend fun headOf(partition: Int): Long {
                    headCalls.incrementAndGet()
                    return delegate.headOf(partition)
                }
            }

            LoggedEvents.of<TopicBeginnings>().use { logged ->
                start(Read.STREAM, starts = startsOf(NAME to second(0)), catchUps = permits, entries = counted)
                eventually { checkpoint() == 0L && headCalls.get() >= 1 }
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
    fun `an exact instant start moves when trimmed past it and stays silent when retention stays behind it`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            val permits = Semaphore(1).also { it.acquire() }
            val headCalls = AtomicInteger()
            val delegate = entriesOf(Read.STREAM)
            val counted = object : EntrySource by delegate {
                override suspend fun headOf(partition: Int): Long {
                    headCalls.incrementAndGet()
                    return delegate.headOf(partition)
                }
            }

            // First: retention advances to 4 (exact boundary == found 4) -> stays at 4, no warning, no TrimmedStart.
            LoggedEvents.of<TopicBeginnings>().use { logged ->
                val runtime = start(
                    Read.STREAM,
                    starts = startsOf(NAME to second(5)),
                    catchUps = permits,
                    entries = counted,
                )
                eventually { checkpoint() == 4L && headCalls.get() >= 1 }

                topics.retain(TOPIC, 0, 4)
                permits.release()
                eventually { checkpoint() == total.toLong() }

                source.gaps.assert().isEmpty()
                handled.map { it.second }.min().assert().isEqualTo(4L)
                logged.messages.assert().isEmpty()
                observed.assert().isEmpty()
                runtime.stop()
            }

            // Second: fresh subscription starting at exact offset 6 (records 4..5 before 7s are retained),
            // retention moves past it to 10 during wait.
            handled.clear()
            permits.acquire()
            headCalls.set(0)
            LoggedEvents.of<TopicBeginnings>().use { logged ->
                start(
                    Read.STREAM,
                    subscriptions = listOf(subscription(ADDED)),
                    starts = startsOf(ADDED to second(7)),
                    catchUps = permits,
                    entries = counted,
                )
                eventually { checkpoint(ADDED) == 6L && headCalls.get() >= 1 }

                topics.retain(TOPIC, 0, 10)
                permits.release()
                eventually { checkpoint(ADDED) == total.toLong() }

                source.gaps.assert().isEmpty()
                handled.map { it.second }.min().assert().isEqualTo(10L)
                logged.messages.map { it.substringBefore(", ") }.assert().containsExactly(
                    "Partition 0 of $TOPIC is read from offset 10",
                )
            }
            observed.assert().containsExactly(TrimmedStart(TOPIC, 0, 10))
        }

    @Test
    fun `a small-backlog instant start moves when retention advances during the scan`(): Unit = runBlocking {
        send(Read.STREAM, 20)
        topics.retain(TOPIC, 0, 3)
        val trimmedDuringScan = AtomicBoolean(false)
        topicSource = object : PartitionedSource by source {
            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                if (until != null) {
                    source.read(topic, partition, from, until).onCompletion {
                        if (trimmedDuringScan.compareAndSet(false, true)) {
                            topics.retain(TOPIC, 0, 10)
                        }
                    }
                } else {
                    source.read(topic, partition, from)
                }
        }

        start(Read.STREAM)
        eventually { checkpoint() == 20L }

        source.gaps.assert().isEmpty()
        handled.map { it.second }.assert().containsExactlyInAnyOrder(*(10L until 20L).toList().toTypedArray())
    }

    @Test
    fun `a small-backlog instant start moves after a lost begin reply and a retried headOf`(): Unit = runBlocking {
        send(Read.STREAM, 20)
        topics.retain(TOPIC, 0, 3)
        val dropFirstBeginReply = AtomicBoolean(true)
        checkpoints = object : CheckpointStore by baseCheckpoints {
            override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
                val stored = baseCheckpoints.begin(group, checkpoints)
                if (dropFirstBeginReply.compareAndSet(true, false)) {
                    topics.retain(TOPIC, 0, 8)
                    throw StorageUnavailableException("Lost reply after begin committed 3.")
                }
                return stored
            }
        }
        val failHeadOnce = AtomicBoolean(true)
        val delegate = entriesOf(Read.STREAM)
        val flakyEntries = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                if (failHeadOnce.compareAndSet(true, false)) {
                    topics.retain(TOPIC, 0, 12)
                    throw TransportUnavailableException("Transient headOf failure.")
                }
                return delegate.headOf(partition)
            }
        }

        start(Read.STREAM, catchUps = Semaphore(2), entries = flakyEntries)
        eventually { checkpoint() == 20L }

        source.gaps.assert().isEmpty()
        handled.map { it.second }.assert().containsExactlyInAnyOrder(*(12L until 20L).toList().toTypedArray())
    }

    @Test
    fun `a broker outage at the instant-start re-ask releases the catch-up permit and recovers once reachable`():
        Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val headCalls = AtomicInteger()
        val delegate = entriesOf(Read.STREAM)
        val counted = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                headCalls.incrementAndGet()
                return delegate.headOf(partition)
            }
        }

        val runtime = start(Read.STREAM, catchUps = permits, entries = counted)
        eventually { checkpoint() == 3L && headCalls.get() >= 1 }

        topics.retain(TOPIC, 0, 10)
        source.undescribed = { throw TransportUnavailableException("Broker down.") }
        val askedBefore = source.asked.get()
        permits.release()

        eventually { source.asked.get() >= askedBefore + 2 && runtime.progressOf.failing().isNotEmpty() }
        eventually { permits.tryAcquire().also { if (it) permits.release() } }

        source.undescribed = null
        eventually { checkpoint() == total.toLong() && runtime.progressOf.failing().isEmpty() }
        source.gaps.assert().isEmpty()
        handled.map { it.second }.min().assert().isEqualTo(10L)
    }

    @Test
    fun `when retention moves past the old head during an instant-start wait, the permit stays held for the refreshed backlog`():
        Unit = runBlocking {
        val initial = SMALL_BACKLOG + 20
        send(Read.STREAM, initial)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val headCalls = AtomicInteger()
        val delegate = entriesOf(Read.STREAM)
        val counted = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                headCalls.incrementAndGet()
                return delegate.headOf(partition)
            }
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sub = subscription(NAME) { offset ->
            if (offset == initial.toLong() + 10L) {
                entered.complete(Unit)
                release.await()
            }
        }

        start(
            Read.STREAM,
            subscriptions = listOf(sub),
            catchUps = permits,
            entries = counted,
            options = testOptions(maxInFlight = 2),
        )
        eventually { checkpoint() == 3L && headCalls.get() >= 1 }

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
    fun `another owner's checkpoint saved during an instant-start wait is not overwritten at the re-ask`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            topics.retain(TOPIC, 0, 3)
            val permits = Semaphore(1).also { it.acquire() }
            val headCalls = AtomicInteger()
            val delegate = entriesOf(Read.STREAM)
            val counted = object : EntrySource by delegate {
                override suspend fun headOf(partition: Int): Long {
                    headCalls.incrementAndGet()
                    return delegate.headOf(partition)
                }
            }

            start(Read.STREAM, catchUps = permits, entries = counted)
            eventually { checkpoint() == 3L && headCalls.get() >= 1 }

            checkpoints.saveAll(GROUP, listOf(Checkpoint.of(NAME, 0, 5L, leaderEpoch = 1)))
            topics.retain(TOPIC, 0, 10)
            permits.release()
            eventually { source.gaps.size >= 3 }

            source.gaps.toSet().assert().containsExactly(5L)
            checkpoints.loadCheckpoint(GROUP, NAME, 0).assert().isEqualTo(Checkpoint.of(NAME, 0, 5L, 1))
            handled.assert().isEmpty()
        }

    @Test
    fun `a standing checkpoint returned at begin is not overwritten when retention advances`(): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val headCalls = AtomicInteger()
        val delegate = entriesOf(Read.STREAM)
        val counted = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                headCalls.incrementAndGet()
                return delegate.headOf(partition)
            }
        }
        val raced = AtomicBoolean(true)
        checkpoints = object : CheckpointStore by baseCheckpoints {
            override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
                if (raced.compareAndSet(true, false)) {
                    // Another owner already saved a standing checkpoint before this search's begin ran.
                    baseCheckpoints.saveAll(group, listOf(Checkpoint.of(NAME, 0, 5L, leaderEpoch = 1)))
                }
                return baseCheckpoints.begin(group, checkpoints)
            }
        }

        start(Read.STREAM, catchUps = permits, entries = counted)
        eventually { checkpoint() == 5L && headCalls.get() >= 1 }

        topics.retain(TOPIC, 0, 10)
        permits.release()
        eventually { source.gaps.size >= 3 }

        source.gaps.toSet().assert().containsExactly(5L)
        checkpoints.loadCheckpoint(GROUP, NAME, 0).assert().isEqualTo(Checkpoint.of(NAME, 0, 5L, 1))
        handled.assert().isEmpty()
    }

    @Test
    fun `after a restart, a saved instant-start checkpoint stops at a gap even while waiting for a permit`(): Unit =
        runBlocking {
            val total = SMALL_BACKLOG + 20
            send(Read.STREAM, total)
            topics.retain(TOPIC, 0, 3)
            val permits = Semaphore(1).also { it.acquire() }

            val first = start(Read.STREAM, catchUps = permits)
            eventually { checkpoint() == 3L }
            first.stop()

            start(Read.STREAM, catchUps = permits)
            topics.retain(TOPIC, 0, 10)
            permits.release()
            eventually { source.gaps.size >= 3 }

            source.gaps.toSet().assert().containsExactly(3L)
            handled.assert().isEmpty()
            checkpoint().assert().isEqualTo(3L)
        }

    @ParameterizedTest
    @EnumSource(value = Read::class, names = ["COMMANDS", "RECEIPTS"])
    fun `commands and receipts topics starting at an instant move with retention while waiting for a permit`(
        read: Read,
    ): Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(read, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val headCalls = AtomicInteger()
        val delegate = entriesOf(read)
        val counted = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                headCalls.incrementAndGet()
                return delegate.headOf(partition)
            }
        }

        start(read, catchUps = permits, entries = counted)
        eventually { checkpoint() == 3L && headCalls.get() >= 1 }

        topics.retain(TOPIC, 0, 10)
        permits.release()
        eventually { checkpoint() == total.toLong() }

        source.gaps.assert().isEmpty()
        handled.map { it.second }.min().assert().isEqualTo(10L)
    }

    @Test
    fun `a late unprepared PreparableSink sharing an instant moves with retention without moving its sibling`(): Unit =
        runBlocking {
            send(Read.STREAM, 20)
            topics.retain(TOPIC, 0, 3)
            val prepared = CompletableDeferred<Unit>()
            val sink = object : PreparableSink {
                override suspend fun prepare() = prepared.await()
            }
            val written = CopyOnWriteArrayList<Long>()
            val sinkSub = Subscription.sink(
                name = ADDED,
                filter = SubscriptionFilter(ORDER.context),
                startFrom = StartFrom.BEGINNING,
                decoder = EntryDecoder.RECORDS,
                takesEventless = false,
                externalSink = ExternalSink(preparation = SinkPreparation(sink)),
            ) { written += checkNotNull(it.position).sequence - 1 }

            start(
                Read.STREAM,
                subscriptions = listOf(subscription(NAME), sinkSub),
                starts = startsOf(NAME to second(2), ADDED to second(2)),
            )
            // Sibling reads from 3 through 19 while the sink is still preparing.
            eventually { checkpoint(NAME) == 20L }
            checkpoint(ADDED).assert().isNull()

            // Retention advances past 3 before the sink finishes prepare().
            topics.retain(TOPIC, 0, 10)
            prepared.complete(Unit)
            eventually { checkpoint(ADDED) == 20L }

            source.gaps.assert().isEmpty()
            handled.filter { it.first == NAME }.map { it.second }.min().assert().isEqualTo(3L)
            written.min().assert().isEqualTo(10L)
        }

    @Test
    fun `a subscription added later starting at an instant moves with retention while waiting for a permit`():
        Unit = runBlocking {
        val total = SMALL_BACKLOG + 20
        send(Read.STREAM, total)
        topics.retain(TOPIC, 0, 3)
        val permits = Semaphore(1).also { it.acquire() }
        val headCalls = AtomicInteger()
        val delegate = entriesOf(Read.STREAM)
        val counted = object : EntrySource by delegate {
            override suspend fun headOf(partition: Int): Long {
                headCalls.incrementAndGet()
                return delegate.headOf(partition)
            }
        }

        // Beside a subscription at the end, which opens the partition without taking the permit.
        val runtime = start(
            Read.STREAM,
            subscriptions = listOf(subscription(NAME, StartFrom.END)),
            starts = startsOf(ADDED to second(2)),
            catchUps = permits,
            entries = counted,
        )
        eventually { checkpoint(NAME) == total.toLong() }

        runtime.stop()
        runtime.add(subscription(ADDED, StartFrom.END))
        val before = headCalls.get()
        runtime.start(setOf(0))
        // The partition's head as it opens, then the one its search waits for the permit behind.
        eventually { checkpoint(ADDED) == 3L && headCalls.get() >= before + 2 }

        topics.retain(TOPIC, 0, 10)
        permits.release()
        eventually { checkpoint(ADDED) == total.toLong() }

        source.gaps.assert().isEmpty()
        handled.filter { it.first == ADDED }.map { it.second }.min().assert().isEqualTo(10L)
    }

    private companion object {
        const val TOPIC = "test.wow.instant.wait"
        const val NAME = "Audit.onOrder"
        const val ADDED = "Totals.onOrder"
        val GROUP: CheckpointGroup = testGroup("instant-wait")
    }
}
