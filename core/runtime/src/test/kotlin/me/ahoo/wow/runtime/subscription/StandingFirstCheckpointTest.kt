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

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.PartitionOffsets
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.TransportUnavailableException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * A subscription starts at the first checkpoint that stands once it was stored ([CheckpointStore.begin]), not at the
 * one its start asked for (#10764): another owner, or an earlier try whose answer was lost, may have stored it first,
 * and handled or parked entries since. Of both ways a first checkpoint is stored: as a partition starts, and before it
 * is read when the source could not tell the start earlier.
 */
class StandingFirstCheckpointTest {
    private val group = testGroup("topic:wow.shop.cart.state")
    private val ledger = InMemoryFailureLedger()
    private val store = InMemoryCheckpointStore()
    private val feed = CopyOnWriteArrayList<SourcedEntry>()
    private val handled = CopyOnWriteArrayList<Long>()
    private val regressed = AtomicReference<LeaderEpochRegressionException?>()
    private val started = CopyOnWriteArrayList<SubscriptionRuntime>()

    /** Whether the source tells where a start is. */
    @Volatile
    private var told = true

    /** What happens as the first [CheckpointStore.begin] is called, before it stores, and once it stored. */
    private var before: suspend () -> Unit = {}
    private var after: suspend () -> Unit = {}
    private val begun = CopyOnWriteArrayList<List<Checkpoint>>()

    private val checkpoints = object : CheckpointStore by store {
        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            begun += checkpoints
            val first = begun.size == 1
            if (first) before()
            return store.begin(group, checkpoints).also { if (first) after() }
        }
    }

    @AfterEach
    fun stop(): Unit = runBlocking { started.forEach { it.stop() } }

    private fun entry(sequence: Long, id: String, version: Int, epoch: Int = 5) = SourcedEntry(
        LogPosition(0, sequence),
        EventStreamRecord(
            ref = cart(id),
            version = version,
            commandId = "c-$sequence",
            requestId = "r-$sequence",
            commandType = "$CART.Act",
            commitTime = sequence,
            events = listOf(EventRecord(ADDED, 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-$sequence",
        ),
        transport = null,
        leaderEpoch = epoch,
    )

    /** A topic of two partitions, all of [feed] in the first. */
    private val source = object : EntrySource {
        override val name: String = "topic wow.shop.cart.state"
        override val topic: String = "wow.shop.cart.state"

        override fun requirePartition(partition: Int) = require(partition in PARTITIONS)

        override fun tail(partition: Int, from: ReadPosition): Flow<SourcedEntry> = flow {
            var read = from.offset
            while (partition == 0) {
                val next = feed.firstOrNull { it.position.sequence > read } ?: break
                try {
                    emit(next)
                } catch (regression: LeaderEpochRegressionException) {
                    regressed.compareAndSet(null, regression)
                    throw regression
                }
                read = next.position.sequence
            }
            awaitCancellation()
        }

        override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long {
            if (!told) throw TransportUnavailableException("The partition has no leader.")
            return if (start == SubscriptionStart.Beginning) 0L else headOf(partition)
        }

        override suspend fun headOf(partition: Int): Long =
            if (partition == 0) feed.lastOrNull()?.position?.sequence ?: 0L else 0L

        override suspend fun offsetsOf(partitions: Collection<Int>): Map<Int, PartitionOffsets> =
            partitions.associateWith { PartitionOffsets.of(0, headOf(it)) }

        override suspend fun partitionOf(ref: AggregateRef): Int = 0

        override fun sourcePosition(entry: SourcedEntry): Long = entry.position.sequence - 1

        override suspend fun retryEntries(parked: ParkedAggregate): Flow<SourcedEntry> = emptyFlow()

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null
    }

    private fun board(from: StartFrom = StartFrom.BEGINNING) =
        Subscription(BOARD, SubscriptionFilter("shop"), from) { handled += checkNotNull(it.position).sequence }

    private fun runtime(vararg subscriptions: Subscription) = SubscriptionRuntime(
        group = group,
        source = source,
        checkpoints = checkpoints,
        ledger = ledger,
        subscriptions = subscriptions.toList(),
        options = testOptions(checkpointInterval = 5.milliseconds),
    ).also { started += it }

    /** Starts the board, whose first checkpoint is stored as the partition starts, or, [placed], before it is read. */
    private suspend fun start(placed: Boolean, from: StartFrom = StartFrom.BEGINNING): SubscriptionRuntime {
        told = !placed
        return runtime(board(from)).also {
            it.start(setOf(0))
            told = true
        }
    }

    /** Another owner started the partition, handled a, parked p at its first version, and passed b. */
    private suspend fun anotherOwnerRead() {
        store.saveAll(group, listOf(Checkpoint.of(BOARD, 0, 3L, leaderEpoch = 5)))
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(BOARD_ID, cart("p"), 0, 1, "failed", System.currentTimeMillis(), fromPosition = 1L)
                .copyWith(recoverable = Recoverable.UNRECOVERABLE),
        ).changed.assert().isTrue()
    }

    private val read = listOf(entry(1, "a", 1), entry(2, "p", 1), entry(3, "b", 1))

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a start goes on from the checkpoint another owner stored first, holding back what it parked below it`(
        placed: Boolean,
    ): Unit = runBlocking {
        feed += read + entry(4, "p", 2) + entry(5, "c", 1)
        before = ::anotherOwnerRead
        start(placed)

        eventually { store.loadCheckpoint(group, BOARD, 0)?.position == 5L }
        // Not a, p1 and b again, and not p2 past p1, which waits.
        handled.assert().containsExactly(5L)
        ledger.parked(BOARD_ID, cart("p")).assert().isNotNull()
        begun.single().assert().containsExactly(Checkpoint.of(BOARD, 0, 0L))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a start at the checkpoint another owner stored first refuses an entry of a lower leader epoch than its`(
        placed: Boolean,
    ): Unit = runBlocking {
        feed += read + entry(4, "diverged", 1, epoch = 4)
        before = ::anotherOwnerRead
        start(placed)

        eventually { regressed.get() != null }
        checkNotNull(regressed.get()).expected.assert().isEqualTo(5)
        handled.assert().isEmpty()
        store.loadCheckpoint(group, BOARD, 0).assert().isEqualTo(Checkpoint.of(BOARD, 0, 3L, 5))
    }

    @Test
    fun `a start at the end whose stored answer was lost keeps the end it stored, and what came since is handled`():
        Unit = runBlocking {
        feed += read
        after = {
            feed += entry(4, "c", 1)
            throw StorageUnavailableException("The answer was lost.")
        }
        start(placed = true, from = StartFrom.END)

        eventually { store.loadCheckpoint(group, BOARD, 0)?.position == 4L }
        // The try after it asked for the end anew, 4 by then, and was answered the 3 that stands.
        begun.map { it.single().position }.assert().containsExactly(3L, 4L)
        handled.assert().containsExactly(4L)
    }

    @Test
    fun `placing holds back an aggregate parked below a standing checkpoint even when the standing position equals what was asked`():
        Unit = runBlocking {
        // F3: another owner stored END=3 (null epoch) and parked p@1 below it between startsIn and placing;
        // asked is also (3, null), so checkpoint == asked yet takeParked must still load the parked aggregate.
        feed += read
        before = {
            store.saveAll(group, listOf(Checkpoint.of(BOARD, 0, 3L)))
            ParkedAggregates(ledger).park(
                ParkedAggregate.of(BOARD_ID, cart("p"), 0, 1, "failed", System.currentTimeMillis(), fromPosition = 1L)
                    .copyWith(recoverable = Recoverable.UNRECOVERABLE),
            ).changed.assert().isTrue()
        }
        after = {
            feed += listOf(entry(4, "p", 2), entry(5, "c", 1))
        }
        start(placed = true, from = StartFrom.END)

        eventually { store.loadCheckpoint(group, BOARD, 0)?.position == 5L }
        handled.assert().containsExactly(5L)
        ledger.parked(BOARD_ID, cart("p")).assert().isNotNull()
        begun.single().assert().containsExactly(Checkpoint.of(BOARD, 0, 3L))
    }

    @Test
    fun `a subscription added before a restart goes on from the checkpoint that stands in each partition`(): Unit =
        runBlocking {
            feed += read + entry(4, "p", 2) + entry(5, "c", 1)
            store.saveAll(group, PARTITIONS.map { Checkpoint.of("other", it, 0L) })
            val runtime = runtime(Subscription("other", SubscriptionFilter("shop")) {})
            runtime.start(PARTITIONS.toSet())
            runtime.stop()
            before = ::anotherOwnerRead
            runtime.add(board())
            runtime.start(PARTITIONS.toSet())

            eventually { store.loadCheckpoint(group, BOARD, 0)?.position == 5L }
            handled.assert().containsExactly(5L)
            begun.flatten().assert()
                .containsExactlyInAnyOrder(Checkpoint.of(BOARD, 0, 0L), Checkpoint.of(BOARD, 1, 0L))
        }

    @Test
    fun `a start whose first checkpoints cannot be stored reads nothing, and can be made again`(): Unit = runBlocking {
        feed += read
        store.saveAll(group, PARTITIONS.map { Checkpoint.of("other", it, 0L) })
        val runtime = runtime(Subscription("other", SubscriptionFilter("shop")) {})
        runtime.add(board())
        before = { throw StorageUnavailableException("The checkpoint store is down.") }

        assertThrownBy<StorageUnavailableException> { runBlocking { runtime.start(PARTITIONS.toSet()) } }
        store.list(group, BOARD).assert().isEmpty()
        runtime.isRunning.assert().isFalse()
        handled.assert().isEmpty()

        runtime.start(PARTITIONS.toSet())
        eventually { store.loadCheckpoint(group, BOARD, 0)?.position == 3L }
        handled.assert().containsExactlyInAnyOrder(1L, 2L, 3L)
    }

    private companion object {
        const val BOARD = "Board.onCart"
        val BOARD_ID = SubscriptionId("shop", BOARD)
        val PARTITIONS = 0..1
    }
}
