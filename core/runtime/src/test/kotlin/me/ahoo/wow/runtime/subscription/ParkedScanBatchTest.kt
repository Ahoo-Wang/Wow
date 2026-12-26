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

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies #9543 batch optimizations across [ParkedRetries.scan], [SubscriptionRuntime.start],
 * [SubscriptionRuntime.startPartition], and [FormerMemberEntries.adopt] via [FailureLedger.parkedSubscriptions].
 */
class ParkedScanBatchTest {
    private class CountingBatchLedger(
        private val delegate: InMemoryFailureLedger = InMemoryFailureLedger(),
    ) : FailureLedger by delegate {
        val probeCalls = AtomicInteger()
        val dueCalls = AtomicInteger()

        override suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId> {
            probeCalls.incrementAndGet()
            return subscriptions.filterTo(LinkedHashSet()) { id -> delegate.count(id, 1) > 0 }
        }

        override suspend fun due(
            subscription: SubscriptionId,
            partitions: Collection<Int>,
            now: Long,
            after: DueCursor?,
            limit: Int,
        ): List<ParkedAggregate> {
            dueCalls.incrementAndGet()
            return delegate.due(subscription, partitions, now, after, limit)
        }
    }

    @Test
    fun `ParkedRetries scan skips empty subscriptions in one batch probe and only queries due for non-empty ones`(): Unit =
        runBlocking {
            val backing = InMemoryFailureLedger()
            val ledger = CountingBatchLedger(backing)
            val clock = TestClock()
            val retries = ParkedRetries(
                group = { testGroup("group") },
                ledger = ledger,
                options = ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 10.seconds)),
                clock = clock,
                notifier = ParkedNotifier.NONE,
            )
            val subscriptions = (1..20).map { SubscriptionId("shop", "sub-$it") }
            val partitions = (0 until 64).toSet()
            val scope = CoroutineScope(SupervisorJob())
            try {
                // Empty subscriptions / empty partitions make zero ledger calls.
                retries.scan(scope, emptyList(), partitions) { emptyList() }
                retries.scan(scope, subscriptions, emptySet()) { emptyList() }
                ledger.probeCalls.get().assert().isZero()
                ledger.dueCalls.get().assert().isZero()

                // 20 empty subscriptions: 1 batch probe, 0 due queries (down from 20).
                retries.scan(scope, subscriptions, partitions) { emptyList() }
                ledger.probeCalls.get().assert().isEqualTo(1)
                ledger.dueCalls.get().assert().isZero()

                // 1 of 20 subscriptions has a parked entry: 1 batch probe + 1 due query, and it gets scheduled.
                val target = subscriptions[7]
                ParkedAggregates(backing).park(ParkedAggregate.of(target, cart("x"), 5, 1, "boom", clock.millis()))
                val worker = mockk<SubscriptionWorker> { every { parkedExternally(any(), any()) } just Runs }
                retries.scan(scope, subscriptions, partitions) { entries -> entries.map { worker } }
                ledger.probeCalls.get().assert().isEqualTo(2)
                ledger.dueCalls.get().assert().isEqualTo(1)
                backing.parked(target, cart("x"))!!.nextAttemptAt.assert().isEqualTo(clock.millis() + 10_000L)
            } finally {
                scope.cancel()
            }
        }

    /**
     * Scans [entry], parked in [ledger], once at [clock] while its worker's partition is paused, and checks that no
     * retry of it is dispatched: whether the worker is told that it is parked.
     */
    private suspend fun toldWhilePaused(entry: ParkedAggregate, ledger: FailureLedger, clock: TestClock): Boolean {
        ParkedAggregates(ledger).park(entry).changed.assert().isTrue()
        val retries = ParkedRetries(
            group = { testGroup("group") },
            ledger = ledger,
            options = ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 10.seconds)),
            clock = clock,
            notifier = ParkedNotifier.NONE,
        )
        val told = CopyOnWriteArrayList<ParkedAggregate>()
        val name = entry.subscription.name
        val worker = mockk<SubscriptionWorker> {
            every { paused } returns PausedPartition(testGroup("group"), name, 0, clock.millis(), "down", "Down")
            every { parkedExternally(capture(told), any()) } just Runs
        }
        val scope = CoroutineScope(SupervisorJob())
        try {
            retries.scan(scope, listOf(entry.subscription), setOf(0)) { entries -> entries.map { worker } }
            verify(exactly = 0) { worker.retryPermits }
        } finally {
            scope.cancel()
        }
        told.forEach { it.assert().isEqualTo(entry) }
        return told.isNotEmpty()
    }

    @Test
    fun `#10767 a paused partition's worker is told of an entry not due yet, which is scheduled`(): Unit = runBlocking {
        val ledger = InMemoryFailureLedger()
        val clock = TestClock()
        val id = SubscriptionId("shop", "paused")
        val later = ParkedAggregate.of(id, cart("later"), 0, 1, "boom", clock.millis())
        toldWhilePaused(later, ledger, clock).assert().isTrue()
        ledger.parked(id, later.ref)!!.nextAttemptAt.assert().isEqualTo(clock.millis() + 10_000L)
    }

    @Test
    fun `#10767 a paused partition's worker is told of an entry due but not scheduled, which is left as read`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val clock = TestClock()
            val id = SubscriptionId("shop", "paused")
            // Parked elsewhere, the notice of it lost: its aggregate's later entries must not go before it.
            val due = ParkedAggregate.of(id, cart("due"), 0, 1, "boom", clock.millis() - 10_000)
            toldWhilePaused(due, ledger, clock).assert().isTrue()
            // Neither scheduled nor leased: the first scan after the pause runs it.
            ledger.parked(id, due.ref).assert().isEqualTo(due)
            due.nextAttemptAt.assert().isNull()
        }

    @Test
    fun `#10767 a paused partition's worker is not told again of an entry due as scheduled, which is left as read`():
        Unit = runBlocking {
        val ledger = InMemoryFailureLedger()
        val clock = TestClock()
        val id = SubscriptionId("shop", "paused")
        val scheduled = ParkedAggregate.of(
            id,
            cart("scheduled"),
            0,
            1,
            "boom",
            clock.millis() - 11_000,
            nextAttemptAt = clock.millis() - 1_000,
        )
        toldWhilePaused(scheduled, ledger, clock).assert().isFalse()
        ledger.parked(id, scheduled.ref).assert().isEqualTo(scheduled)

        // A due entry whose partition has no worker (handed off or stopped) is also left as read.
        val retries = ParkedRetries(
            group = { testGroup("group") },
            ledger = ledger,
            options = ParkedRetryOptions(ParkedRetrySpec(maxRetries = 3, initialBackoff = 10.seconds)),
            clock = clock,
            notifier = ParkedNotifier.NONE,
        )
        val scope = CoroutineScope(SupervisorJob())
        try {
            retries.scan(scope, listOf(id), setOf(0)) { entries -> entries.map { null } }
        } finally {
            scope.cancel()
        }
        ledger.parked(id, scheduled.ref).assert().isEqualTo(scheduled)
    }

    @Test
    fun `SubscriptionRuntime start batches 20 subscriptions across 64 partitions into a single ledger probe when empty`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 64)
            val checkpoints = InMemoryCheckpointStore()
            val ledger = CountingBatchLedger()
            val subscriptions = (1..20).map { Subscription("sub-$it", SubscriptionFilter("shop")) {} }
            val runtime = SubscriptionRuntime(
                testGroup("batch-start"),
                log,
                checkpoints,
                ledger,
                subscriptions,
                testOptions().copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
            )
            try {
                runtime.start((0 until 64).toSet())
                // Before #9543: 20 × 64 = 1,280 due queries. Now: 1 probe, 0 due queries!
                ledger.probeCalls.get().assert().isEqualTo(1)
                ledger.dueCalls.get().assert().isZero()
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `SubscriptionRuntime start with no subscriptions and concurrent startPartition wave coalesce ledger reads`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 16)
            val emptyRuntime = SubscriptionRuntime(
                testGroup("no-subs"),
                log,
                InMemoryCheckpointStore(),
                CountingBatchLedger(),
                emptyList(),
                testOptions().copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
            )
            try {
                emptyRuntime.start(setOf(0, 1))
                emptyRuntime.partitions.assert().containsExactlyInAnyOrder(0, 1)
            } finally {
                emptyRuntime.stop()
            }

            // Simulate a 16-partition rebalance wave calling startPartition concurrently with 10 subscriptions.
            val backing = InMemoryFailureLedger()
            val firstProbe = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            val probeCalls = AtomicInteger()
            val dueCalls = AtomicInteger()
            val waveLedger = object : FailureLedger by backing {
                override suspend fun parkedSubscriptions(
                    subscriptions: Collection<SubscriptionId>,
                ): Set<SubscriptionId> {
                    if (probeCalls.incrementAndGet() == 1) {
                        firstProbe.complete(Unit)
                        releaseProbe.await()
                    }
                    return emptySet()
                }

                override suspend fun due(
                    subscription: SubscriptionId,
                    partitions: Collection<Int>,
                    now: Long,
                    after: DueCursor?,
                    limit: Int,
                ): List<ParkedAggregate> {
                    dueCalls.incrementAndGet()
                    return emptyList()
                }
            }
            val subscriptions = (1..10).map { Subscription("sub-$it", SubscriptionFilter("shop")) {} }
            val runtime = SubscriptionRuntime(
                testGroup("wave"),
                log,
                InMemoryCheckpointStore(),
                waveLedger,
                subscriptions,
                testOptions().copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
            )
            try {
                runtime.start(emptySet())
                val starters = (0 until 16).map { p -> async { runtime.startPartition(p) } }
                firstProbe.await()
                releaseProbe.complete(Unit)
                starters.awaitAll()
                // Before #9543: 10 × 16 = 160 due queries. With coalescing + batch probe: <= 16 probes and 0 due calls!
                dueCalls.get().assert().isZero()
                probeCalls.get().assert().isLessThanOrEqualTo(16)
                runtime.partitions.size.assert().isEqualTo(16)
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `FormerMemberEntries adopt uses batch probe to skip empty former members and adopts populated ones`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 4)
            val backing = InMemoryFailureLedger()
            val ledger = CountingBatchLedger(backing)
            val formerMembers = FormerMemberEntries({ testGroup("shared") }, LogSource(log), ledger, TestClock())
            val shared = Subscription.saga(
                name = "shared-saga",
                filter = SubscriptionFilter("shop"),
                startFrom = StartFrom.BEGINNING,
                memberNames = listOf("old-1", "old-2", "old-3"),
            ) { HandledEntry.NOTHING }

            // All 3 former members empty: 1 batch probe, 0 due calls.
            formerMembers.adopt(shared, setOf(0, 1, 2, 3)).assert().isEmpty()
            ledger.probeCalls.get().assert().isEqualTo(1)
            ledger.dueCalls.get().assert().isZero()

            // 1 of 3 former members has a parked entry: 1 batch probe + 1 due call, adopts cleanly.
            val old2 = SubscriptionId("shop", "old-2")
            ParkedAggregates(backing).park(ParkedAggregate.of(old2, cart("m-1"), 2, 3, "boom", 42))
            formerMembers.adopt(shared, setOf(0, 1, 2, 3)).assert().isEqualTo(mapOf("old-2" to 1))
            ledger.probeCalls.get().assert().isEqualTo(2)
            ledger.dueCalls.get().assert().isEqualTo(1)
            backing.parked(old2, cart("m-1")).assert().isNull()
            backing.parked(shared.id, cart("m-1"))!!.fromVersion.assert().isEqualTo(3)
        }
}
