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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The search for where a subscription that starts at an instant starts ([StartSearch], #10654), beside the other work
 * of its partition: what it shares, saves and holds back, and what becomes of it when it fails, waits or is stopped.
 */
class InstantStartSearchTest {
    private val log = InMemoryEventLog(PARTITIONS)
    private val store = InMemoryCheckpointStore()
    private val group = testGroup("group")
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** Completes as the searches may read; each waits for it once begun. */
    private val searchable = CompletableDeferred<Unit>()

    /** What the next searches fail with. */
    private val searchFailures = ConcurrentLinkedQueue<Exception>()

    /** What the next head reads fail with, and an optional gate held after failures clear. */
    private val headFailures = ConcurrentLinkedQueue<Exception>()

    @Volatile
    private var headGate: CompletableDeferred<Unit>? = null

    /** Whether a first save fails, and how many have. */
    @Volatile
    private var savesFail = false
    private val failedSaves = AtomicInteger()

    /** Whether the source tells where a start that needs no search is. */
    @Volatile
    private var told = true

    /** The searches made, by partition and instant (in seconds), those running now and the most at once. */
    private val searches = CopyOnWriteArrayList<Pair<Int, Long>>()
    private val searching = AtomicInteger()
    private val most = AtomicInteger()

    /** The checkpoints partition 0 was read from, in order. */
    private val tails = CopyOnWriteArrayList<Long?>()

    private val source = object : EntrySource by LogSource(log) {
        private val whole = LogSource(log)

        override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long {
            if (start !is SubscriptionStart.At) {
                if (!told) throw TransportUnavailableException("The partition has no leader.")
                return whole.checkpointOf(start, partition)
            }
            searches += partition to start.instant.epochSecond
            most.accumulateAndGet(searching.incrementAndGet(), ::maxOf)
            try {
                searchable.await()
                searchFailures.poll()?.let { throw it }
                return whole.checkpointOf(start, partition)
            } finally {
                searching.decrementAndGet()
            }
        }

        override suspend fun headOf(partition: Int): Long {
            headFailures.poll()?.let { throw it }
            headGate?.await()
            return whole.headOf(partition)
        }

        override fun tail(partition: Int, from: me.ahoo.wow.spi.transport.ReadPosition): Flow<SourcedEntry> {
            if (partition == 0) tails += from.offset.takeIf { it > 0L }
            return whole.tail(partition, from)
        }
    }

    /** The first checkpoints stored together, in order. */
    private val begun = CopyOnWriteArrayList<Set<String>>()
    private val checkpoints = object : CheckpointStore by store {
        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            if (savesFail) {
                failedSaves.incrementAndGet()
                throw StorageUnavailableException("The checkpoints are down.")
            }
            return store.begin(group, checkpoints).also { begun += checkpoints.map { it.subscription }.toSet() }
        }
    }

    /** The sequences handled of partition 0, by subscription. */
    private val handled = CopyOnWriteArrayList<Pair<String, Long>>()

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    /** Appends entries to partition 0, the one at sequence n written at n seconds. */
    private suspend fun append(count: Int) = repeat(count) {
        val n = (log.head(0) ?: 0L) + 1
        val id = generateSequence(0) { it + 1 }.map { "a$n-$it" }.first { source.partitionOf(cart(it)) == 0 }
        val events = listOf(EventRecord(ADDED, 1, "{}"))
        log.append(
            EventStreamRecord(
                cart(id),
                1,
                "c-$n",
                "r-$n",
                "$CART.Act",
                n * 1_000,
                events,
                Scope.NONE,
                appendId = "append-$n",
            ),
        )
    }

    private fun subscription(name: String, from: StartFrom = StartFrom.END) =
        Subscription(name, SubscriptionFilter("shop"), from) { handled += name to checkNotNull(it.position).sequence }

    private fun runtime(
        vararg subscriptions: Subscription,
        instants: Map<String, Long> = mapOf(AUDIT to 7L),
        maxCatchUps: Int = 2,
        catchUps: Semaphore? = null,
        startSearches: Semaphore? = null,
        runtimeGroup: CheckpointGroup = group,
    ) = SubscriptionRuntime(
        runtimeGroup,
        source,
        checkpoints,
        InMemoryFailureLedger(),
        subscriptions.toList(),
        testOptions().copyWith(
            starts = instants.entries.associate { (name, second) ->
                SubscriptionId("shop", name) to SubscriptionStart.At(Instant.ofEpochSecond(second))
            },
            maxCatchUps = maxCatchUps,
        ),
        catchUps = catchUps,
        startSearches = startSearches,
    ).also { started += it }

    private fun sequencesOf(name: String): List<Long> = handled.filter { it.first == name }.map { it.second }.sorted()

    private suspend fun saved(name: String): Long? = store.loadCheckpoint(group, name, 0)?.position

    private fun SubscriptionRuntime.positionOf(name: String) =
        positions().single { it.subscription == name && it.partition == 0 }

    @Test
    fun `subscriptions that start at one instant share one search and one save, the others wait for none`(): Unit =
        runBlocking {
            append(10)
            val names = listOf(LIVE, AUDIT, "second", "later")
            val runtime = runtime(
                *names.map { subscription(it) }.toTypedArray(),
                instants = mapOf(AUDIT to 7L, "second" to 7L, "later" to 9L),
            )

            withTimeout(5.seconds) { runtime.start(setOf(0)) }
            append(1)
            eventually { sequencesOf(LIVE) == listOf(11L) }
            eventually { searches.size == 2 }
            begun.assert().containsExactly(setOf(LIVE))
            runtime.positions().filter { it.locating }.map { it.subscription }
                .assert().containsExactlyInAnyOrder(AUDIT, "second", "later")

            searchable.complete(Unit)
            eventually { handled.size == 1 + 5 + 5 + 3 }
            sequencesOf(AUDIT).assert().isEqualTo((7L..11L).toList())
            sequencesOf("second").assert().isEqualTo((7L..11L).toList())
            sequencesOf("later").assert().isEqualTo((9L..11L).toList())
            searches.assert().containsExactlyInAnyOrder(0 to 7L, 0 to 9L)
            begun.drop(1).assert().containsExactlyInAnyOrder(setOf(AUDIT, "second"), setOf("later"))
            runtime.positions().none { it.locating }.assert().isTrue()
        }

    @Test
    fun `a search that fails is shown for its subscription until it finds the start, and a failed save searches no more`():
        Unit = runBlocking {
        append(10)
        val runtime = runtime(subscription(LIVE, StartFrom.BEGINNING), subscription(AUDIT))
        runtime.start(setOf(0))
        eventually { sequencesOf(LIVE).size == 10 }
        runtime.progressOf.failing().assert().isEmpty()
        searchFailures += StorageUnavailableException("The log is down.")
        savesFail = true

        searchable.complete(Unit)
        eventually { failedSaves.get() >= 2 }
        runtime.progressOf.failing().map { it.subscription }.assert().containsExactly(AUDIT)
        sequencesOf(AUDIT).assert().isEmpty()

        savesFail = false
        eventually { sequencesOf(AUDIT).size == 4 }
        sequencesOf(AUDIT).assert().isEqualTo((7L..10L).toList())
        // The one that failed and the one that found it: the saves that failed after it asked for no other.
        searches.assert().hasSize(2)
        eventually { runtime.progressOf.failing().isEmpty() }
    }

    @Test
    fun `a partition whose every subscription searches is read from the start found, never from its first entry`():
        Unit = runBlocking {
        append(10)
        val runtime = runtime(subscription(AUDIT))
        runtime.start(setOf(0))
        eventually { searches.isNotEmpty() }
        tails.assert().isEmpty()

        searchable.complete(Unit)
        eventually { sequencesOf(AUDIT).size == 4 }
        append(2)
        eventually { sequencesOf(AUDIT).size == 6 }
        // One read of the partition, for the subscription took part in it from the start.
        tails.assert().containsExactly(6L)
        sequencesOf(AUDIT).assert().isEqualTo((7L..12L).toList())
    }

    @Test
    fun `a subscription added before a restart is read for where every other still searches`(): Unit = runBlocking {
        append(3)
        val runtime = runtime(subscription(AUDIT), instants = mapOf(AUDIT to 2L))
        runtime.start(setOf(0))
        eventually { searches.isNotEmpty() }

        runtime.stop()
        runtime.add(subscription(LIVE, StartFrom.BEGINNING))
        runtime.start(setOf(0))
        eventually { sequencesOf(LIVE).size == 3 && searches.size == 2 }
        sequencesOf(AUDIT).assert().isEmpty()

        searchable.complete(Unit)
        eventually { sequencesOf(AUDIT).size == 2 }
        append(1)
        eventually { sequencesOf(AUDIT).size == 3 && sequencesOf(LIVE).size == 4 }
        sequencesOf(AUDIT).assert().isEqualTo((2L..4L).toList())
        sequencesOf(LIVE).assert().isEqualTo((1L..4L).toList())
    }

    @Test
    fun `a checkpoint another owner stored meanwhile stands over the start found`(): Unit = runBlocking {
        append(10)
        val runtime = runtime(subscription(AUDIT))
        runtime.start(setOf(0))
        eventually { searches.isNotEmpty() }
        store.saveAll(group, listOf(Checkpoint.of(AUDIT, 0, 8)))

        searchable.complete(Unit)
        eventually { sequencesOf(AUDIT).size == 2 }
        sequencesOf(AUDIT).assert().isEqualTo(listOf(9L, 10L))
    }

    @Test
    fun `a partition stopped while it searches stops at once, saves nothing, and searches again as it starts`(): Unit =
        runBlocking {
            append(10)
            val runtime = runtime(subscription(LIVE), subscription(AUDIT))
            runtime.start(setOf(0))
            eventually { searches.size == 1 }

            withTimeout(5.seconds) { runtime.stopPartition(0) }
            searching.get().assert().isZero()
            saved(AUDIT).assert().isNull()

            searchable.complete(Unit)
            runtime.startPartition(0)
            eventually { sequencesOf(AUDIT).size == 4 }
            sequencesOf(AUDIT).assert().isEqualTo((7L..10L).toList())
            searches.assert().hasSize(2)
        }

    @Test
    fun `no first checkpoint is saved by a search while the start of another cannot be told`(): Unit = runBlocking {
        append(10)
        told = false
        searchable.complete(Unit)
        val runtime = runtime(subscription(LIVE, StartFrom.JOIN), subscription(AUDIT))
        runtime.start(setOf(0))
        delay(UNPERMITTED)
        // A checkpoint of one alone would say after a restart that the group read the partition before (#10764).
        begun.assert().isEmpty()
        searches.assert().isEmpty()

        told = true
        eventually { sequencesOf(LIVE).size == 10 && sequencesOf(AUDIT).size == 4 }
        begun.assert().containsExactly(setOf(LIVE), setOf(AUDIT))
    }

    @Test
    fun `a start found far behind waits for a permit, which neither its search nor the partition's others do`(): Unit =
        runBlocking {
            append(SMALL_BACKLOG + 2)
            val permits = Semaphore(1).also { it.acquire() }
            searchable.complete(Unit)
            val runtime = runtime(
                subscription(LIVE),
                subscription(AUDIT),
                instants = mapOf(AUDIT to 2L),
                catchUps = permits,
            )
            runtime.start(setOf(0))
            append(1)
            eventually { sequencesOf(LIVE).size == 1 }
            eventually { saved(AUDIT) == 1L }
            delay(UNPERMITTED)
            sequencesOf(AUDIT).assert().isEmpty()
            // It stands where it starts, and waits its turn: it is not one its log lacks an entry for.
            runtime.positionOf(AUDIT).assert().isEqualTo(SubscriptionPosition(AUDIT, 0, 1L, 0, locating = false))
            runtime.progressOf.reading().map { it.subscription }.assert().containsExactly(LIVE)
            runtime.catchUpWaitingPartitions(AUDIT).assert().containsExactly(0)
            runtime.catchUpWaitingPartitions(LIVE).assert().isEmpty()

            permits.release()
            eventually { sequencesOf(AUDIT).size == SMALL_BACKLOG + 2 }
            runtime.catchUpWaitingPartitions().assert().isEmpty()
            sequencesOf(AUDIT).assert().isEqualTo((2L..SMALL_BACKLOG + 3).toList())
            eventually { permits.availablePermits == 1 }
            runtime.progressOf.reading().map { it.subscription }.assert().containsExactlyInAnyOrder(LIVE, AUDIT)
        }

    @ParameterizedTest(name = "with {0} catch-ups at once, {1} searches read at once")
    @CsvSource("1, 1", "0, 3")
    fun `as many searches read at once as the node catches partitions up`(maxCatchUps: Int, atOnce: Int): Unit =
        runBlocking {
            append(3)
            val names = listOf("first", "second", "third")
            val runtime = runtime(
                *names.map { subscription(it) }.toTypedArray(),
                instants = names.withIndex().associate { (n, name) -> name to n + 1L },
                maxCatchUps = maxCatchUps,
            )
            runtime.start(setOf(0))
            eventually { searches.size == atOnce }
            delay(UNPERMITTED)
            searches.assert().hasSize(atOnce)

            searchable.complete(Unit)
            eventually { handled.size == 3 + 2 + 1 }
            most.get().assert().isEqualTo(atOnce)
        }

    @Test
    fun `an unprepared sink saves the start found once it is prepared, and has nothing caught up before`(): Unit =
        runBlocking {
            append(10)
            val prepared = CompletableDeferred<Unit>()
            val sink = object : PreparableSink {
                override suspend fun prepare() = prepared.await()
            }
            val written = CopyOnWriteArrayList<Long>()
            val subscription = Subscription.sink(
                name = AUDIT,
                filter = SubscriptionFilter("shop"),
                startFrom = StartFrom.BEGINNING,
                decoder = EntryDecoder.RECORDS,
                takesEventless = false,
                externalSink = ExternalSink(preparation = SinkPreparation(sink)),
            ) { written += checkNotNull(it.position).sequence }
            searchable.complete(Unit)
            val runtime = runtime(subscription(LIVE, StartFrom.BEGINNING), subscription)
            runtime.start(setOf(0))
            eventually { sequencesOf(LIVE).size == 10 && searches.size == 1 }
            delay(UNPERMITTED)
            saved(AUDIT).assert().isNull()
            runtime.positionOf(AUDIT).locating.assert().isTrue()

            prepared.complete(Unit)
            eventually { written.size == 4 }
            written.sorted().assert().isEqualTo((7L..10L).toList())
            begun.assert().containsExactly(setOf(LIVE), setOf(AUDIT))
            searches.assert().hasSize(1)
        }

    @Test
    fun `a subscription added before a restart searches in each partition without holding the start up`(): Unit =
        runBlocking {
            append(10)
            val runtime = runtime(subscription(LIVE))
            runtime.start(setOf(0, 1))
            runtime.stop()

            runtime.add(subscription(AUDIT))
            withTimeout(5.seconds) { runtime.start(setOf(0, 1)) }
            eventually { searches.toSet() == setOf(0 to 7L, 1 to 7L) }
            runtime.positions().filter { it.subscription == AUDIT }.all { it.locating }.assert().isTrue()
            append(1)
            eventually { sequencesOf(LIVE) == listOf(11L) }
            saved(AUDIT).assert().isNull()

            searchable.complete(Unit)
            eventually { sequencesOf(AUDIT).size == 5 }
            sequencesOf(AUDIT).assert().isEqualTo((7L..11L).toList())
            eventually { runtime.positions().none { it.locating } }
        }

    @Test
    fun `a transient head failure clears failing while waiting for a catch-up permit`(): Unit = runBlocking {
        append(SMALL_BACKLOG + 2)
        val permits = Semaphore(1).also { it.acquire() }
        val runtime = runtime(
            subscription(LIVE),
            subscription(AUDIT),
            instants = mapOf(AUDIT to 2L),
            catchUps = permits,
        )
        runtime.start(setOf(0))
        // Wait until open() finishes and the instant search begins so the failure hits catchUp(search)'s headOf.
        eventually { searches.size == 1 }
        val allowHead = CompletableDeferred<Unit>()
        headGate = allowHead
        headFailures += StorageUnavailableException("Transient head read failure.")
        searchable.complete(Unit)
        eventually { saved(AUDIT) == 1L && headFailures.isEmpty() }
        eventually { runtime.progressOf.failing().map { it.subscription } == listOf(AUDIT) }

        // Let the retry of headOf succeed while the catch-up permit stays held: failing() must clear at once.
        allowHead.complete(Unit)
        eventually { runtime.progressOf.failing().isEmpty() }
        sequencesOf(AUDIT).assert().isEmpty()

        permits.release()
        eventually { sequencesOf(AUDIT).size == SMALL_BACKLOG + 1 }
    }

    @Test
    fun `runtimes sharing node-wide search permits bound concurrent searches across runtimes`(): Unit = runBlocking {
        append(3)
        val shared = Semaphore(1)
        val first = runtime(
            subscription(AUDIT),
            instants = mapOf(AUDIT to 2L),
            maxCatchUps = 1,
            startSearches = shared,
            runtimeGroup = testGroup("first"),
        )
        val second = runtime(
            subscription("other"),
            instants = mapOf("other" to 3L),
            maxCatchUps = 1,
            startSearches = shared,
            runtimeGroup = testGroup("second"),
        )
        first.start(setOf(0))
        second.start(setOf(0))
        eventually { searches.size == 1 }
        delay(UNPERMITTED)
        searches.assert().hasSize(1)

        searchable.complete(Unit)
        eventually { sequencesOf(AUDIT).size == 2 && sequencesOf("other").size == 1 }
        most.get().assert().isEqualTo(1)
    }

    @Test
    fun `an unprepared sink and a normal subscription sharing one instant scan once and save independently`(): Unit =
        runBlocking {
            append(10)
            val prepared = CompletableDeferred<Unit>()
            val sink = object : PreparableSink {
                override suspend fun prepare() = prepared.await()
            }
            val written = CopyOnWriteArrayList<Long>()
            val sinkSub = Subscription.sink(
                name = AUDIT,
                filter = SubscriptionFilter("shop"),
                startFrom = StartFrom.BEGINNING,
                decoder = EntryDecoder.RECORDS,
                takesEventless = false,
                externalSink = ExternalSink(preparation = SinkPreparation(sink)),
            ) { written += checkNotNull(it.position).sequence }
            searchable.complete(Unit)
            val runtime = runtime(
                subscription(LIVE),
                sinkSub,
                instants = mapOf(LIVE to 7L, AUDIT to 7L),
            )
            runtime.start(setOf(0))
            eventually { sequencesOf(LIVE).size == 4 && saved(LIVE) == 6L }
            delay(UNPERMITTED)
            saved(AUDIT).assert().isNull()
            runtime.positionOf(AUDIT).locating.assert().isTrue()
            runtime.positionOf(LIVE).locating.assert().isFalse()

            prepared.complete(Unit)
            eventually { written.size == 4 }
            written.sorted().assert().isEqualTo((7L..10L).toList())
            searches.assert().hasSize(1)
        }

    @Test
    fun `an external sink far behind does not block opening a partition while a store-bound subscription searches`():
        Unit = runBlocking {
        append(SMALL_BACKLOG + 2)
        val permits = Semaphore(1).also { it.acquire() }
        val written = CopyOnWriteArrayList<Long>()
        val sinkSub = Subscription.sink(
            name = LIVE,
            filter = SubscriptionFilter("shop"),
            startFrom = StartFrom.BEGINNING,
            decoder = EntryDecoder.RECORDS,
            takesEventless = false,
            externalSink = ExternalSink(),
        ) { written += checkNotNull(it.position).sequence }
        val runtime = runtime(
            sinkSub,
            subscription(AUDIT),
            instants = mapOf(AUDIT to 2L),
            catchUps = permits,
        )
        runtime.start(setOf(0))
        // Without filtering after storeBoundOrAll, the external sink's backlog would block open() on permits.
        eventually { searches.size == 1 && written.size == SMALL_BACKLOG + 2 }
        permits.availablePermits.assert().isZero()
        searchable.complete(Unit)
        eventually { saved(AUDIT) == 1L }
    }

    private companion object {
        const val PARTITIONS = 2
        const val LIVE = "live"
        const val AUDIT = "audit"

        /** Long enough for what is not to happen to happen, were it let. */
        val UNPERMITTED = 300.milliseconds
    }
}
