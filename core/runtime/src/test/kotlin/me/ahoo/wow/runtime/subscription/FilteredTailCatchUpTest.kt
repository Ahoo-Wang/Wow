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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.health.StoreActivity
import me.ahoo.wow.runtime.health.trackedLog
import me.ahoo.wow.runtime.source.TopicEntries
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.tailFiltered
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.transport.ReadPosition
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Red-before-fix unit tests for filtered tail catch-up, checkpoint advancement, shared-tail convergence, and
 * [trackedLog] forwarding (#11619).
 */
class FilteredTailCatchUpTest {
    private val orderType = AggregateType("shop", "order")
    private val cartType = AggregateType("shop", "cart")

    @Test
    fun `single-aggregate catch-up uses FilteredTailLog, advances checkpoint past non-subscribed runs, and joins shared tail`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            // Append 100 entries: 95 cart (non-subscribed) + 5 order streams of one aggregate (strict version order).
            var orderVersion = 0
            for (seq in 1..100) {
                if (seq in setOf(10, 30, 50, 70, 90)) {
                    memory.append(record(orderType, "order-1", ++orderVersion))
                } else {
                    memory.append(record(cartType, "cart-$seq", 1))
                }
            }

            val filteredCalls = CopyOnWriteArrayList<Pair<Long?, Set<String>>>()
            val unfilteredCalls = AtomicInteger()
            val log = RecordingFilteredLog(memory, filteredCalls, unfilteredCalls, batchSize = 25)
            val checkpoints = RecordingCheckpoints()
            // Live unfiltered subscription starts at 80 (so shared tail head = 80).
            checkpoints.save(Checkpoint.of("all-live", 0, 80L))
            // Lagging single-aggregate subscription starts at 0 (catches up past non-subscribed runs and crosses head=80).
            checkpoints.save(Checkpoint.of("order-sink", 0, 0L))

            val orderHandled = CopyOnWriteArrayList<Long>()
            val allHandled = CopyOnWriteArrayList<Long>()
            val runtime = SubscriptionRuntime(
                group = testGroup("shop"),
                log = log,
                checkpoints = checkpoints,
                ledger = InMemoryFailureLedger(),
                subscriptions = listOf(
                    Subscription("all-live", SubscriptionFilter("shop")) { entry ->
                        allHandled += entry.position!!.sequence
                    },
                    Subscription("order-sink", SubscriptionFilter("shop", setOf("order"))) { entry ->
                        orderHandled += entry.position!!.sequence
                    },
                ),
                options = testOptions(),
            )
            try {
                runtime.start(setOf(0))
                withTimeout(5.seconds) {
                    while (checkpoints.saved("order-sink", 0) < 100L || checkpoints.saved("all-live", 0) < 100L) {
                        delay(10.milliseconds)
                    }
                }
                // Appending a new live order event after catch-up must be delivered via shared tail.
                memory.append(record(orderType, "order-1", ++orderVersion))
                withTimeout(5.seconds) {
                    while (101L !in orderHandled || checkpoints.saved("order-sink", 0) < 101L) {
                        delay(10.milliseconds)
                    }
                }
            } finally {
                runtime.stop()
            }

            // Catch-up for order-sink invoked FilteredTailLog with aggregates = setOf("order").
            filteredCalls.any { it.second == setOf("order") }.assert().isTrue()
            orderHandled.assert().containsExactly(10L, 30L, 50L, 70L, 90L, 101L)
            checkpoints.saved("order-sink", 0).assert().isEqualTo(101L)
        }

    /**
     * The shared tail stands still at 50 while one advance takes the lagging subscription from 0 to 80: it never stands
     * at 50, so only the step past it joins it, and its own tail must end there rather than go on beside the shared one.
     */
    @Test
    fun `a catch-up that steps past the shared head ends its own tail and goes on by the shared one`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            for (seq in 1..100) {
                memory.append(record(cartType, "cart-$seq", 1))
            }
            val sharedGate = CompletableDeferred<Unit>()
            val filteredCancelled = CompletableDeferred<Unit>()
            val filteredCalls = AtomicInteger()
            val unfilteredCalls = AtomicInteger()
            val pastTheStep = CopyOnWriteArrayList<TailSignal>()
            val log = object : EventLog by memory, FilteredTailLog {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
                    unfilteredCalls.incrementAndGet()
                    sharedGate.await()
                    emitAll(memory.tail(partition, after))
                }

                override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> = flow {
                    filteredCalls.incrementAndGet()
                    try {
                        emit(TailSignal.Advanced.of(LogPosition(partition, 80L)))
                        // Reached only by a tail left running: it would bring everything the shared one does.
                        emitAll(memory.tailFiltered(partition, 80L, aggregates).onEach { pastTheStep += it })
                    } finally {
                        filteredCancelled.complete(Unit)
                    }
                }
            }
            val checkpoints = RecordingCheckpoints()
            checkpoints.save(Checkpoint.of("all-live", 0, 50L))
            checkpoints.save(Checkpoint.of("order-sink", 0, 0L))
            val orderHandled = CopyOnWriteArrayList<Long>()
            val runtime = runtimeOf(log, checkpoints, orderHandled)
            try {
                runtime.start(setOf(0))
                withTimeout(10.seconds) { filteredCancelled.await() }
                eventually { checkpoints.saved("order-sink", 0) == 80L }
                // Nothing moved the shared head meanwhile: the step past it is what ended the tail.
                checkpoints.saved("all-live", 0).assert().isEqualTo(50L)

                sharedGate.complete(Unit)
                memory.append(record(orderType, "order-101", 1))
                eventually { checkpoints.saved("order-sink", 0) == 101L }
            } finally {
                sharedGate.complete(Unit)
                runtime.stop()
            }
            orderHandled.assert().containsExactly(101L)
            pastTheStep.assert().isEmpty()
            filteredCalls.get().assert().isEqualTo(1)
            unfilteredCalls.get().assert().isEqualTo(1)
        }

    /**
     * A filtered tail brings a checkpoint to the partition's head, past a run of other aggregates, and no further: the
     * next start refuses one past the head. That a backend with unused sequences behind the head keeps to it is
     * `EventLogEntryCases`' and `MongoFilteredTailIntegrationTest`'s to hold.
     */
    @Test
    fun `a checkpoint a filtered tail brought to the head is one the next start takes`(): Unit = runBlocking {
        val memory = InMemoryEventLog(partitions = 1)
        memory.append(record(orderType, "order-1", 1))
        memory.append(record(cartType, "cart-2", 1))
        memory.append(record(cartType, "cart-3", 1))
        val checkpoints = RecordingCheckpoints()
        checkpoints.save(Checkpoint.of("all-live", 0, 3L))
        checkpoints.save(Checkpoint.of("order-sink", 0, 0L))
        val filteredCalls = CopyOnWriteArrayList<Pair<Long?, Set<String>>>()
        val orderHandled = CopyOnWriteArrayList<Long>()

        suspend fun whileStarted(act: suspend () -> Unit) {
            val log = RecordingFilteredLog(memory, filteredCalls, AtomicInteger(), batchSize = 25)
            val runtime = runtimeOf(log, checkpoints, orderHandled)
            try {
                // As a node starts: a checkpoint past the head is refused by either (CheckpointPastHeadException).
                runtime.checkCheckpoints()
                runtime.start(setOf(0))
                act()
            } finally {
                runtime.stop()
            }
        }

        whileStarted { eventually { checkpoints.saved("order-sink", 0) == 3L } }
        filteredCalls.map { it.second }.assert().containsExactly(setOf("order"))
        checkpoints.saved("order-sink", 0).assert().isEqualTo(memory.head(0))

        whileStarted {
            memory.append(record(orderType, "order-4", 1))
            eventually { checkpoints.saved("order-sink", 0) == 4L }
        }
        orderHandled.assert().containsExactly(1L, 4L)
    }

    @Test
    fun `trackedLog forwards FilteredTailLog and records activity success and outage`(): Unit = runBlocking {
        val memory = InMemoryEventLog(partitions = 1)
        memory.append(record(cartType, "c-1", 1))
        memory.append(record(orderType, "o-1", 1))
        val filteredCalls = CopyOnWriteArrayList<Pair<Long?, Set<String>>>()
        val inner = RecordingFilteredLog(memory, filteredCalls, AtomicInteger())
        val activity = StoreActivity(StoreActivity.LOG, "shop")
        val tracked = trackedLog(inner, activity)

        (tracked is FilteredTailLog).assert().isTrue()
        val signals = (tracked as FilteredTailLog).tail(0, null, setOf("order")).take(2).toList()
        signals[0].assert().isEqualTo(TailSignal.Advanced.of(LogPosition(0, 1L)))
        (signals[1] as LogEntry).stream.ref.id.assert().isEqualTo("o-1")
        filteredCalls.assert().hasSize(1)
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)

        val failingActivity = StoreActivity(StoreActivity.LOG, "shop")
        val failingInner = object : EventLog by memory, FilteredTailLog {
            override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> = flow {
                throw StorageUnavailableException("mongo down")
            }
        }
        val trackedFailing = trackedLog(failingInner, failingActivity) as FilteredTailLog
        assertThrows<StorageUnavailableException> {
            trackedFailing.tail(0, null, setOf("order")).first()
        }
        failingActivity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
    }

    @Test
    fun `EventLog wrapper using Kotlin by delegation without FilteredTailLog keeps its tail override invoked`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            memory.append(record(orderType, "o-1", 1))
            val wrapperTailCalled = AtomicInteger()
            val wrapper = object : EventLog by memory {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> {
                    wrapperTailCalled.incrementAndGet()
                    return memory.tail(partition, after)
                }
            }
            val entry = LogSource(wrapper).tail(0, ReadPosition.First.of(), setOf("order")).first()
            entry.stream.ref.id.assert().isEqualTo("o-1")
            wrapperTailCalled.get().assert().isEqualTo(1)
        }

    @Test
    fun `a log reader steps past the shared head in one step, and a first read never does`() {
        val log = LogSource(InMemoryEventLog(partitions = 1))
        val head = ReadPosition.Resume.of(80L)
        val past = ReadPosition.Resume.of(100L)
        log.topic.assert().isNull()
        log.steppedPast(past, head, before = 70L).assert().isTrue()
        log.steppedPast(past, head, before = 80L).assert().isTrue()
        // It took no entry yet, stood past the head already, or is not past it now.
        log.steppedPast(past, head, before = null).assert().isFalse()
        log.steppedPast(past, head, before = 90L).assert().isFalse()
        log.steppedPast(head, head, before = 70L).assert().isFalse()
        // A leader epoch is no log's, and a first read is tied to no resuming one.
        log.steppedPast(ReadPosition.Resume.of(100L, 3), head, before = 70L).assert().isFalse()
        log.steppedPast(past, ReadPosition.Resume.of(80L, 3), before = 70L).assert().isFalse()
        log.steppedPast(past, ReadPosition.First.of(80L), before = 70L).assert().isFalse()
    }

    /**
     * A first read that a retention gap took from 3 to 10, past a shared tail stopped at that gap at 5, on a topic that
     * tells no leader epochs: joined to it, the first read would stop there too (`TopicBeginningsWaitTest`).
     */
    @Test
    fun `a topic's reader never steps past the shared head, though its topic tells no leader epochs`() {
        val topic = TopicEntries("wow.shop.order.state", InMemoryTopics(), 1)
        val stopped = ReadPosition.Resume.of(5L)
        val movedOn = ReadPosition.Resume.of(10L)
        topic.steppedPast(movedOn, stopped, before = 3L).assert().isFalse()
        // The same step on the log joins.
        LogSource(InMemoryEventLog(partitions = 1)).steppedPast(movedOn, stopped, before = 3L).assert().isTrue()
    }

    @Test
    fun `a filtered LogSource passes over an advance and hands on each entry asked for`(): Unit = runBlocking {
        val memory = InMemoryEventLog(partitions = 1)
        memory.append(record(cartType, "c-1", 1))
        memory.append(record(orderType, "o-1", 1))
        val source = LogSource(RecordingFilteredLog(memory, CopyOnWriteArrayList(), AtomicInteger()))
        val (passed, order) = source.tail(0, ReadPosition.First.of(), setOf("order")).take(2).toList()
        passed.position.assert().isEqualTo(LogPosition(0, 1L))
        PassedOverMessage.isPassedOver(passed.stream).assert().isTrue()
        order.stream.ref.id.assert().isEqualTo("o-1")
    }

    /** `all-live`, which takes everything, and `order-sink`, which takes orders and records their sequences. */
    private fun runtimeOf(log: EventLog, checkpoints: RecordingCheckpoints, orderHandled: MutableList<Long>) =
        SubscriptionRuntime(
            group = testGroup("shop"),
            log = log,
            checkpoints = checkpoints,
            ledger = InMemoryFailureLedger(),
            subscriptions = listOf(
                Subscription("all-live", SubscriptionFilter("shop")) {},
                Subscription("order-sink", SubscriptionFilter("shop", setOf("order"))) { entry ->
                    orderHandled += entry.position!!.sequence
                },
            ),
            options = testOptions(),
        )

    private suspend fun RecordingCheckpoints.save(checkpoint: Checkpoint) =
        saveAll(testGroup("shop"), listOf(checkpoint))

    /** The position stored for [subscription] in [partition], 0 for none. */
    private suspend fun RecordingCheckpoints.saved(subscription: String, partition: Int): Long =
        loadCheckpoint(testGroup("shop"), subscription, partition)?.position ?: 0L

    private fun record(type: AggregateType, id: String, version: Int): EventStreamRecord = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = version,
        commandId = "c-$id-$version",
        requestId = "r-$id-$version",
        commandType = "$type.Act",
        commitTime = 1_700_000_000_000L,
        events = listOf(EventRecord("$type.Acted", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id-$version",
    )

    private class RecordingFilteredLog(
        private val delegate: InMemoryEventLog,
        private val filteredCalls: MutableList<Pair<Long?, Set<String>>>,
        private val unfilteredCalls: AtomicInteger,
        private val batchSize: Int = 1,
    ) : EventLog by delegate,
        FilteredTailLog {
        override fun tail(partition: Int, after: Long?): Flow<LogEntry> {
            unfilteredCalls.incrementAndGet()
            return delegate.tail(partition, after)
        }

        override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> {
            filteredCalls += after to aggregates
            if (aggregates.isEmpty()) return tail(partition, after)
            return flow {
                var skippedThrough: Long? = null
                var skippedCount = 0
                delegate.tail(partition, after).collect { entry ->
                    if (entry.stream.ref.type.name in aggregates) {
                        skippedThrough?.let { emit(TailSignal.Advanced.of(LogPosition(partition, it))) }
                        skippedThrough = null
                        skippedCount = 0
                        emit(entry)
                    } else {
                        skippedThrough = entry.position.sequence
                        skippedCount++
                        if (skippedCount >= batchSize || entry.position.sequence == (delegate.head(partition) ?: 0L)) {
                            emit(TailSignal.Advanced.of(LogPosition(partition, entry.position.sequence)))
                            skippedThrough = null
                            skippedCount = 0
                        }
                    }
                }
            }
        }
    }
}
