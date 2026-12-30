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
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.subscription.Checkpoint
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * A node's catch-up permits ([SubscriptionOptions.maxCatchUps]): a partition behind the head of its log by
 * [SMALL_BACKLOG] or less, as a hand-over leaves it, reads at once and never waits for another's catch-up (#6407). One
 * further behind waits for a permit before its first entry, then takes every entry. The backlog is measured at the head
 * the partition opened behind: entries committed after it do not count. A partition gives its permit back once its
 * subscriptions have taken the entries up to that head, or have paused on a systemic failure. Only the subscriptions
 * that far behind wait, together and shown as waiting: the partition's others read on meanwhile (#11569).
 */
class CatchUpPermitsTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val handled = Handled()

    /** One permit for the node: a single partition catches up at a time. */
    private val permits = Semaphore(1)

    private fun idsIn(partition: Int, count: Int, partitions: Int = 2): List<String> =
        generateSequence(0) { it + 1 }.map { "a$it" }
            .filter { Partitioner.partitionOf(cart(it), partitions) == partition }
            .take(count).toList()

    /** The sequences handled of [ids], in order: 1 to their number when none was lost and none handled twice. */
    private fun sequencesOf(ids: Collection<String>): List<Long> =
        handled.entries.filter { it.first in ids }.mapNotNull { it.third }.sorted()

    private fun runtime(
        subscription: Subscription,
        options: SubscriptionOptions = testOptions(),
        log: EventLog = this.log,
    ) =
        SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(subscription),
            options,
            catchUps = permits,
        )

    private fun projector() = Subscription("projector", SubscriptionFilter("shop")) { handled.record(it) }

    /** Starts partition 0 behind by [backlog] entries while another partition's catch-up holds the only permit. */
    private suspend fun behindBy(backlog: Int, block: suspend (SubscriptionRuntime, List<String>) -> Unit) {
        val zero = idsIn(0, backlog)
        zero.forEach { appender.append(it) }
        permits.acquire()
        val runtime = runtime(projector())
        runtime.start()
        try {
            runtime.startPartition(0)
            block(runtime, zero)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a partition behind its head by less than a page should read it while another holds every permit`(): Unit =
        runBlocking {
            behindBy(ENTRIES) { _, zero ->
                eventually { handled.size == ENTRIES }
                handled.entries.map { it.first }.toSet().assert().isEqualTo(zero.toSet())
                permits.availablePermits.assert().isZero()
                permits.release()
            }
        }

    @Test
    fun `a partition behind its head by exactly a page should read it without a permit`(): Unit = runBlocking {
        behindBy(SMALL_BACKLOG) { _, zero ->
            eventually { handled.size == SMALL_BACKLOG }
            sequencesOf(zero).assert().isEqualTo((1L..SMALL_BACKLOG).toList())
            permits.availablePermits.assert().isZero()
            permits.release()
        }
    }

    @Test
    fun `a partition behind its head by a page and one should read nothing until it holds a permit`(): Unit =
        runBlocking {
            behindBy(SMALL_BACKLOG + 1) { runtime, zero ->
                delay(UNPERMITTED)
                handled.size.assert().isZero()
                runtime.positions().single { it.partition == 0 }.watermark.assert().isZero()

                permits.release()
                eventually { handled.size == SMALL_BACKLOG + 1 }
                sequencesOf(zero).assert().isEqualTo((1L..SMALL_BACKLOG + 1).toList())
                eventually { permits.availablePermits == 1 }
            }
        }

    @Test
    fun `a partition's backlog should be measured at its log's head, not at a frontier below it`(): Unit =
        runBlocking {
            val zero = idsIn(0, SMALL_BACKLOG + 1)
            zero.forEach { appender.append(it) }
            // A sequence still in flight at the start of partition 0 (MongoDB, #8429): its frontier lags the head.
            val lagging = object : EventLog by log {
                override suspend fun frontier(partition: Int): Long = 0L
            }
            permits.acquire()
            val runtime = runtime(projector(), log = lagging)
            runtime.start()
            try {
                runtime.startPartition(0)
                delay(UNPERMITTED)
                handled.size.assert().isZero()
                permits.release()
                eventually { handled.size == SMALL_BACKLOG + 1 }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a partition past a page should wait for a permit another holds, then take everything`(): Unit =
        runBlocking {
            val (zero, one) = idsIn(0, SMALL_BACKLOG + ENTRIES) to idsIn(1, SMALL_BACKLOG + ENTRIES)
            val first = zero.first()
            val slow = CompletableDeferred<Unit>()
            val runtime = runtime(
                Subscription("projector", SubscriptionFilter("shop")) {
                    if (it.ref.id == first) slow.await()
                    handled.record(it)
                },
                // Caught up means taken: with room for two entries in flight, partition 0's worker takes no further
                // than its first entries while that handler waits, so it stays short of its head and keeps the permit.
                testOptions(maxInFlight = 2),
            )
            (zero + one).forEach { appender.append(it) }
            runtime.start()
            try {
                runtime.startPartition(0)
                eventually { permits.availablePermits == 0 }
                runtime.startPartition(1)
                delay(UNPERMITTED)
                handled.entries.count { it.first in one }.assert().isZero()

                slow.complete(Unit)
                eventually { handled.size == 2 * (SMALL_BACKLOG + ENTRIES) }
                sequencesOf(zero).assert().isEqualTo((1L..SMALL_BACKLOG + ENTRIES).toList())
                sequencesOf(one).assert().isEqualTo((1L..SMALL_BACKLOG + ENTRIES).toList())
                eventually { permits.availablePermits == 1 }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a partition behind by less than a page should read its backlog and every new entry without a permit`(): Unit =
        runBlocking {
            val ids = idsIn(0, ENTRIES + SMALL_BACKLOG + ENTRIES)
            val (backlog, live) = ids.take(ENTRIES) to ids.drop(ENTRIES)
            val held = HeldLog()
            backlog.forEach { held.appender.append(it) }
            permits.acquire()
            val runtime = runtime(projector(), log = held.log)
            runtime.start()
            try {
                runtime.startPartition(0)
                // Held at its first entry, past its head's read: more than a page of new entries commits meanwhile.
                held.reached.await()
                live.forEach { held.appender.append(it) }
                held.release.complete(Unit)
                // The new entries are past the head the partition opened behind: live, they do not count.
                eventually { handled.size == ids.size }
                sequencesOf(ids).assert().isEqualTo((1L..ids.size).toList())
                permits.availablePermits.assert().isZero()
            } finally {
                permits.release()
                runtime.stop()
            }
        }

    @Test
    fun `a partition whose log's tail ends should read what it gave and nothing after`(): Unit = runBlocking {
        val ids = idsIn(0, ENTRIES + ENTRIES)
        val memory = InMemoryEventLog(partitions = 2)
        // The tail gives the backlog, then ends, as a log that closes would.
        val ending = object : EventLog by memory {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
                memory.tail(partition, after).take(ENTRIES)
        }
        val appender = Appender(ending)
        ids.take(ENTRIES).forEach { appender.append(it) }
        val runtime = runtime(projector(), log = ending)
        runtime.start()
        try {
            runtime.startPartition(0)
            eventually { handled.size == ENTRIES }
            ids.drop(ENTRIES).forEach { appender.append(it) }
            delay(UNPERMITTED)
            // The partition's one reader was its shared tail: its reads ended with the tail.
            sequencesOf(ids).assert().isEqualTo((1L..ENTRIES).toList())
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `no more partitions than the permits should catch up at once`(): Unit = runBlocking {
        val partitions = 4
        val gate = CompletableDeferred<Unit>()
        val reading = ConcurrentHashMap.newKeySet<Int>()
        // Each partition's read waits for the gate at its first entry: a partition holding a permit keeps it meanwhile,
        // its subscriptions short of its head.
        val memory = InMemoryEventLog(partitions)
        val wide = object : EventLog by memory {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = memory.tail(partition, after).onEach {
                reading += partition
                gate.await()
            }
        }
        val ids = (0 until partitions).map { idsIn(it, SMALL_BACKLOG + ENTRIES, partitions) }
        val two = Semaphore(2)
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            wide,
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(projector()),
            testOptions(),
            catchUps = two,
        )
        Appender(wide).let { appender -> ids.flatten().forEach { appender.append(it) } }
        runtime.start()
        try {
            (0 until partitions).forEach { runtime.startPartition(it) }
            // Exactly two: a partition past a page reads its first entry only once it holds a permit, and each
            // holder's read then waits at the gate, so it keeps its permit and the other two read nothing.
            eventually { reading.size == 2 }
            delay(UNPERMITTED)
            reading.size.assert().isEqualTo(2)
            two.availablePermits.assert().isZero()

            gate.complete(Unit)
            eventually { handled.size == partitions * (SMALL_BACKLOG + ENTRIES) }
            ids.forEach { sequencesOf(it).assert().isEqualTo((1L..SMALL_BACKLOG + ENTRIES).toList()) }
            eventually { two.availablePermits == 2 }
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a partition whose subscription pauses on a systemic failure should give its permit back`(): Unit =
        runBlocking {
            val (zero, one) = idsIn(0, SMALL_BACKLOG + ENTRIES) to idsIn(1, SMALL_BACKLOG + ENTRIES)
            val failing = zero.drop(SMALL_BACKLOG).toSet()
            val runtime = runtime(
                Subscription("projector", SubscriptionFilter("shop")) {
                    if (it.ref.id in failing) throw StorageUnavailableException("The view store is unavailable.")
                    handled.record(it)
                },
                testOptions(maxInFlight = 3).copyWith(
                    systemic = SystemicFailureOptions(
                        failingAggregates = 2,
                        initialBackoff = 50.milliseconds,
                        maxBackoff = 100.milliseconds,
                    ),
                ),
            )
            (zero + one).forEach { appender.append(it) }
            runtime.start()
            try {
                runtime.startPartition(0)
                eventually { runtime.paused().isNotEmpty() }
                runtime.startPartition(1)
                // Paused short of its head, partition 0 gives its permit back: partition 1 catches up meanwhile.
                eventually { handled.entries.count { it.first in one } == SMALL_BACKLOG + ENTRIES }
                runtime.paused().single().partition.assert().isZero()
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a slow external sink should not starve other partitions' store-bound catch-ups`(): Unit =
        runBlocking {
            val (zero, one) = idsIn(0, SMALL_BACKLOG + ENTRIES) to idsIn(1, SMALL_BACKLOG + ENTRIES)
            val sinkGate = CompletableDeferred<Unit>()
            val sinkHandled = Handled()
            val slowSink = Subscription.sink(
                name = "wow.transport-sink.cart",
                filter = SubscriptionFilter("shop"),
                startFrom = StartFrom.BEGINNING,
                decoder = EntryDecoder.RECORDS,
                takesEventless = true,
            ) { entry ->
                // Slowly advancing external sink: stays behind partition 0's head until released.
                if (entry.ref.id in zero && sinkHandled.size >= 2) {
                    sinkGate.await()
                }
                sinkHandled.record(entry)
            }
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(projector(), slowSink),
                testOptions(maxInFlight = 4),
                catchUps = permits,
            )
            (zero + one).forEach { appender.append(it) }
            runtime.start()
            try {
                runtime.startPartition(0)
                // Partition 0's store-bound projector catches up while its external sink is still held back.
                eventually { handled.entries.count { it.first in zero } == SMALL_BACKLOG + ENTRIES }
                // Partition 0 releases its catch-up permit once its store-bound worker catches up, so partition 1
                // catches up immediately without waiting for partition 0's slow external sink.
                runtime.startPartition(1)
                eventually { handled.entries.count { it.first in one } == SMALL_BACKLOG + ENTRIES }
                sinkGate.complete(Unit)
                eventually { sinkHandled.size == 2 * (SMALL_BACKLOG + ENTRIES) }
            } finally {
                sinkGate.complete(Unit)
                runtime.stop()
            }
        }

    @Test
    fun `an already-caught-up subscription should process live events immediately while catch-up permits are saturated`():
        Unit = runBlocking {
        val (zero, one) = idsIn(0, SMALL_BACKLOG + ENTRIES) to idsIn(1, SMALL_BACKLOG + ENTRIES + 1)
        val backlogOne = one.dropLast(1)
        val liveOneId = one.last()
        (zero + backlogOne).forEach { appender.append(it) }

        val holdZero = CompletableDeferred<Unit>()
        val checkpoints = InMemoryCheckpointStore()
        // Partition 1 already has a caught-up live subscription, alongside a lagging backfill subscription at cursor 0.
        checkpoints.saveAll(testGroup("group"), listOf(Checkpoint.of("live", 1, backlogOne.size.toLong())))

        val liveHandled = Handled()
        val backfillHandled = Handled()
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            InMemoryFailureLedger(),
            listOf(
                Subscription("live", SubscriptionFilter("shop")) { entry ->
                    if (entry.ref.id == zero.first()) holdZero.await()
                    liveHandled.record(entry)
                },
                Subscription("backfill", SubscriptionFilter("shop")) { entry ->
                    backfillHandled.record(entry)
                },
            ),
            testOptions(maxInFlight = 2),
            catchUps = permits,
        )
        runtime.start()
        try {
            // Partition 0 holds the sole catch-up permit.
            runtime.startPartition(0)
            eventually { permits.availablePermits == 0 }

            // Start partition 1: its live subscription is already caught up, while backfill trails by > SMALL_BACKLOG.
            runtime.startPartition(1)
            appender.append(liveOneId)

            // Live subscription on partition 1 must process the new live event immediately without waiting for permits.
            eventually { liveHandled.entries.any { it.first == liveOneId } }
            permits.availablePermits.assert().isZero()
            // Backfill on partition 1 must still wait for a catch-up permit.
            delay(UNPERMITTED)
            backfillHandled.entries.count { it.first in one }.assert().isZero()

            holdZero.complete(Unit)
            eventually { backfillHandled.entries.count { it.first in one } == one.size }
            eventually { permits.availablePermits == 1 }
        } finally {
            holdZero.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `default maxCatchUps should be 4`() {
        SubscriptionOptions().maxCatchUps.assert().isEqualTo(4)
    }

    /** A runtime of [subscriptions] over partition 0 of [source], each of [caughtUp] standing at its sequence. */
    private suspend fun starting(
        subscriptions: List<Subscription>,
        caughtUp: Map<String, Long> = emptyMap(),
        source: EntrySource = LogSource(log),
        block: suspend (SubscriptionRuntime) -> Unit,
    ) {
        val checkpoints = InMemoryCheckpointStore()
        checkpoints.saveAll(testGroup("group"), caughtUp.map { (name, at) -> Checkpoint.of(name, 0, at) })
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            source,
            checkpoints,
            InMemoryFailureLedger(),
            subscriptions,
            testOptions(maxInFlight = 2 * SMALL_BACKLOG),
            catchUps = permits,
        )
        runtime.start(setOf(0))
        try {
            block(runtime)
        } finally {
            runtime.stop()
        }
    }

    private fun recording(name: String, into: Handled, from: StartFrom = StartFrom.BEGINNING) =
        Subscription(name, SubscriptionFilter("shop"), from) { into.record(it) }

    @Test
    fun `subscriptions that wait for a permit together should be shown waiting, then share one read`(): Unit =
        runBlocking {
            val zero = idsIn(0, SMALL_BACKLOG + ENTRIES)
            zero.forEach { appender.append(it) }
            val counting = CountingLog(log)
            val other = Handled()
            permits.acquire()
            val subscriptions = listOf(projector(), recording("other", other))
            starting(subscriptions, source = LogSource(counting)) { runtime ->
                eventually { runtime.catchUpWaitingPartitions() == setOf(0) }
                runtime.catchUpWaitingPartitions("projector").assert().containsExactly(0)
                runtime.catchUpWaitingPartitions("other").assert().containsExactly(0)
                runtime.progressOf.reading().assert().isEmpty()
                counting.tails.get().assert().isZero()

                permits.release()
                eventually { handled.size == zero.size && other.size == zero.size }
                runtime.catchUpWaitingPartitions().assert().isEmpty()
                counting.tails.get().assert().isEqualTo(1)
                eventually { permits.availablePermits == 1 }
            }
        }

    @Test
    fun `subscriptions added before a restart should read at once when caught up, and wait with others when behind`():
        Unit = runBlocking {
        val zero = idsIn(0, SMALL_BACKLOG + ENTRIES + 1)
        zero.dropLast(1).forEach { appender.append(it) }
        val (live, late) = Handled() to Handled()
        permits.acquire()
        starting(listOf(projector())) { runtime ->
            eventually { runtime.catchUpWaitingPartitions() == setOf(0) }
            runtime.stop()
            runtime.add(recording("live", live, StartFrom.END))
            runtime.add(recording("late", late))
            runtime.start(setOf(0))
            eventually { runtime.catchUpWaitingPartitions("late") == listOf(0) }
            appender.append(zero.last())
            eventually { live.entries.map { it.first } == listOf(zero.last()) }
            delay(UNPERMITTED)
            handled.size.assert().isZero()
            late.size.assert().isZero()
            runtime.catchUpWaitingPartitions("live").assert().isEmpty()

            // One permit is enough for both: what waits joins the tail the live one started.
            permits.release()
            eventually { handled.size == zero.size && late.size == zero.size }
            sequencesOf(zero).assert().isEqualTo((1L..zero.size).toList())
            late.sequences().sorted().assert().isEqualTo((1L..zero.size).toList())
            live.size.assert().isEqualTo(1)
            eventually { permits.availablePermits == 1 }
            runtime.catchUpWaitingPartitions().assert().isEmpty()
        }
    }

    @Test
    fun `what fails for the subscriptions that wait should not show the live ones failing`(): Unit = runBlocking {
        val zero = idsIn(0, SMALL_BACKLOG + ENTRIES + 1)
        zero.dropLast(1).forEach { appender.append(it) }
        val headless = AtomicBoolean(false)
        val source = object : EntrySource by LogSource(log) {
            override suspend fun headOf(partition: Int): Long {
                if (headless.get()) throw StorageUnavailableException("The log is down.")
                return LogSource(log).headOf(partition)
            }
        }
        val live = Handled()
        permits.acquire()
        val caughtUp = mapOf("live" to zero.size - 1L)
        starting(listOf(recording("live", live), projector()), caughtUp, source) { runtime ->
            eventually { runtime.catchUpWaitingPartitions("projector") == listOf(0) }
            headless.set(true)
            permits.release()
            eventually { runtime.progressOf.failing().isNotEmpty() }
            appender.append(zero.last())
            eventually { live.size == 1 }
            runtime.progressOf.failing().map { it.subscription }.assert().containsExactly("projector")
            runtime.catchUpWaitingPartitions("projector").assert().containsExactly(0)

            headless.set(false)
            eventually { handled.size == zero.size }
            runtime.progressOf.failing().assert().isEmpty()
        }
    }

    @Test
    fun `an external sink far behind should wait with a lagging store-bound cohort and share one tail once permitted`():
        Unit = runBlocking {
        val zero = idsIn(0, SMALL_BACKLOG + ENTRIES)
        zero.forEach { appender.append(it) }
        val counting = CountingLog(log)
        val written = Handled()
        val sink = Subscription.sink(
            name = "wow.transport-sink.cart",
            filter = SubscriptionFilter("shop"),
            startFrom = StartFrom.BEGINNING,
            decoder = EntryDecoder.RECORDS,
            takesEventless = true,
            externalSink = ExternalSink(),
        ) { written.record(it) }
        permits.acquire()
        starting(listOf(projector(), sink), source = LogSource(counting)) { runtime ->
            eventually { runtime.catchUpWaitingPartitions() == setOf(0) }
            delay(UNPERMITTED)
            // Neither the store-bound worker nor the lagging external sink starts reading before the permit is held.
            counting.tails.get().assert().isZero()
            handled.size.assert().isZero()
            written.size.assert().isZero()
            runtime.catchUpWaitingPartitions("projector").assert().containsExactly(0)
            runtime.catchUpWaitingPartitions("wow.transport-sink.cart").assert().containsExactly(0)

            permits.release()
            eventually { handled.size == zero.size && written.size == zero.size }
            // Once permitted, both share a single tail rather than reading the backlog twice.
            counting.tails.get().assert().isEqualTo(1)
            runtime.catchUpWaitingPartitions().assert().isEmpty()
        }
    }

    @Test
    fun `an unprepared external sink beside a gated store-bound worker should trigger zero tail reads until permitted`():
        Unit = runBlocking {
        val zero = idsIn(0, SMALL_BACKLOG + ENTRIES)
        zero.forEach { appender.append(it) }
        val counting = CountingLog(log)
        val prepared = CompletableDeferred<Unit>()
        val written = Handled()
        val preparable = Subscription.sink(
            name = "wow.clickhouse-sink.cart",
            filter = SubscriptionFilter("shop"),
            startFrom = StartFrom.BEGINNING,
            decoder = EntryDecoder.RECORDS,
            takesEventless = true,
            externalSink = ExternalSink(
                preparation = SinkPreparation(
                    object : PreparableSink {
                        override suspend fun prepare() {
                            prepared.await()
                        }
                    },
                ),
            ),
        ) { written.record(it) }
        permits.acquire()
        try {
            starting(listOf(projector(), preparable), source = LogSource(counting)) { runtime ->
                eventually { runtime.catchUpWaitingPartitions() == setOf(0) }
                delay(UNPERMITTED)
                // Zero tail reads while the catch-up permit is held and the sink is unprepared.
                counting.tails.get().assert().isZero()
                handled.size.assert().isZero()
                written.size.assert().isZero()

                permits.release()
                eventually { handled.size == zero.size }
                // The permit releases once the store-bound worker catches up even while the sink is still preparing.
                eventually { permits.availablePermits == 1 }
                written.size.assert().isZero()

                prepared.complete(Unit)
                eventually { written.size == zero.size }
            }
        } finally {
            prepared.complete(Unit)
        }
    }

    /**
     * A log of two partitions whose first read of partition 0 waits at its first entry for [release]: the partition
     * has read its head by then, so what is appended meanwhile is live to it.
     */
    private class HeldLog {
        private val memory = InMemoryEventLog(partitions = 2)
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val log: EventLog = object : EventLog by memory {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = memory.tail(partition, after).onEach {
                if (partition == 0 && it.position.sequence == 1L) {
                    reached.complete(Unit)
                    release.await()
                }
            }
        }
        val appender = Appender(log)
    }

    private companion object {
        const val ENTRIES = 6

        /** Long enough for a partition that read without a permit to have taken its entries. */
        val UNPERMITTED = 200.milliseconds
    }
}
