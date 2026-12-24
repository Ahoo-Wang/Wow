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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One call of the store's `pending` may last longer than the rebuild lease, as it passes a table of snapshots already
 * rewritten (#10695): the run renews its lease while it waits, so no other node takes the table and starts from its
 * first key, and what the call found is rewritten. A lease lost meanwhile ends the call and the run, which writes
 * nothing without it; a renewal that fails, fails the run.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The lease store's clock is the test scheduler's virtual time.
class SnapshotPendingLeaseTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private fun model(revision: Int): AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "counter") {
        stateRevision(revision)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val log = InMemoryEventLog(2)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val type = AggregateType(CONTEXT, "counter")

    /** [memory], running [duringScan] inside each scan once it has read, before it answers. */
    private class SlowStore(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        var duringScan: suspend () -> Unit = {}

        /** Where each scan of the pending snapshots started, and the ids rewritten, in order. */
        val scans = mutableListOf<String?>()
        val rewrites = mutableListOf<String>()

        /** Whether a scan was cancelled while it waited in [duringScan]. */
        var cancelled = false

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun rewrite(snapshot: SnapshotRecord): Boolean =
                memory.rewrite(snapshot).also { rewrites += snapshot.ref.id }

            override suspend fun pending(
                type: AggregateType,
                revision: Int,
                after: AggregateRef?,
                limit: Int,
            ): List<AggregateRef> {
                scans += after?.id
                val found = memory.pending(type, revision, after, limit)
                try {
                    duringScan()
                } catch (cancellation: CancellationException) {
                    cancelled = true
                    throw cancellation
                }
                return found
            }
        }
    }

    /** [leases], counting its renewals, each of which fails while [down]. */
    private class CountedLeases(private val leases: LeaseStore) : LeaseStore by leases {
        var renewals = 0
        var down = false

        override suspend fun renew(
            group: LeaseGroup,
            partitions: Collection<Int>,
            owner: String,
            ttl: Duration,
        ): List<Lease> {
            renewals++
            if (down) throw StorageUnavailableException("The lease store is down.")
            return leases.renew(group, partitions, owner, ttl)
        }
    }

    /** A lease store on the test's virtual time, so a lease runs out as the test's delays pass. */
    private fun TestScope.leases() = CountedLeases(InMemoryLeaseStore(clockOf { testScheduler.currentTime }))

    /** Another node's tries for the rebuild lease, one a second for [time]: the seconds at which it got it. */
    private suspend fun LeaseStore.triedFor(time: Duration): List<Int> =
        (1..time.inWholeSeconds.toInt()).filter {
            delay(1.seconds)
            acquire(LEASE, 0, "other", OPTIONS.leaseTtl) != null
        }

    /** The rebuild lease run out and taken by another node, which holds it for hours. */
    private suspend fun LeaseStore.takenByAnother() {
        release(LEASE, 0, "node")
        acquire(LEASE, 0, "other", 10.hours).assert().isNotNull()
    }

    /** A maintenance of revision 2 of a table claimed at it, whose snapshots [ids] are of revision 1. */
    private suspend fun TestScope.rebuilding(
        store: SlowStore,
        leases: LeaseStore,
        ids: List<String> = listOf("a", "b"),
        options: SnapshotOptions = OPTIONS,
    ): SnapshotMaintenance {
        ids.forEach { id ->
            val ref = type.ref("tenant", id)
            kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(1)))
            store.save(codec.snapshotOf(model(1), ref, Counter(), 1, Scope.NONE, 0, 0))
        }
        return SnapshotMaintenance(
            CONTEXT,
            GROUP,
            "node",
            listOf(model(2)),
            SnapshotTargets.single(store),
            kernel,
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
            options,
            time = testScheduler.timeSource,
        ).also { it.prepare() }
    }

    private fun Throwable?.assertUnavailable(message: String) {
        assert().isInstanceOf(StorageUnavailableException::class.java)
        assert().hasMessage(message)
    }

    private suspend fun SlowStore.isRebuilding(): Boolean = checkNotNull(memory.table(type)).rebuilding

    @Test
    fun `a run should hold its lease through a scan longer than it lasts, and rewrite what the scan found`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val maintenance = rebuilding(store, leases)
            var taken = listOf<Int>()
            store.duringScan = { if (store.scans.size == 1) taken = leases.triedFor(LONG) }

            maintenance.maintain()

            taken.assert().isEmpty()
            store.rewrites.assert().containsExactly("a", "b")
            store.isRebuilding().assert().isFalse()
        }

    @Test
    fun `the check after the final mark should hold its lease through a scan longer than it lasts`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val maintenance = rebuilding(store, leases)
            var checks = 0
            var taken = listOf<Int>()
            store.duringScan = {
                if (!store.isRebuilding()) {
                    checks++
                    taken = leases.triedFor(LONG)
                }
            }

            maintenance.maintain()

            checks.assert().isEqualTo(1)
            taken.assert().isEmpty()
            store.isRebuilding().assert().isFalse()
            // The run ended with the table rebuilt, its lease given back.
            leases.owners(LEASE).assert().isEmpty()
        }

    @Test
    fun `a lease lost while a scan runs should end the scan and the run, which rewrites nothing without it`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val aPageARun = SnapshotOptions(rebuildPageSize = 1, rebuildMaxPages = 1)
            val maintenance = rebuilding(store, leases, listOf("a", "b", "c"), aPageARun)
            maintenance.maintain()
            store.rewrites.assert().containsExactly("a")

            store.duringScan = {
                leases.takenByAnother()
                delay(1.hours)
            }
            maintenance.maintain()

            store.cancelled.assert().isTrue()
            testScheduler.currentTime.assert().isLessThan(OPTIONS.leaseTtl.inWholeMilliseconds)
            store.rewrites.assert().containsExactly("a")
            store.isRebuilding().assert().isTrue()
            // The other node's lease stays; once it is given back, this node starts from the first key again.
            leases.owners(LEASE).map { it.owner }.assert().containsExactly("other")
            leases.release(LEASE, 0, "other")
            store.duringScan = {}
            maintenance.maintain()
            store.scans.assert().containsExactly(null, "a", null)
            store.rewrites.assert().containsExactly("a", "b")
        }

    @Test
    fun `a lease lost while the check after the final mark scans should leave the table rebuilding`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val maintenance = rebuilding(store, leases)
            store.duringScan = {
                if (!store.isRebuilding()) {
                    leases.takenByAnother()
                    delay(1.hours)
                }
            }

            maintenance.maintain()

            store.cancelled.assert().isTrue()
            store.isRebuilding().assert().isTrue()
            maintenance.rebuilding(type).assert().isTrue()
            leases.owners(LEASE).map { it.owner }.assert().containsExactly("other")
        }

    @Test
    fun `a renewal that fails while a scan runs should fail that run alone, the next one rebuilding the table`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val maintenance = rebuilding(store, leases)
            store.duringScan = {
                leases.down = true
                delay(1.hours)
            }

            val failure = runCatching { maintenance.maintain() }.exceptionOrNull()

            failure.assertUnavailable("The lease store is down.")
            store.cancelled.assert().isTrue()
            store.rewrites.assert().isEmpty()

            // The maintenance's loop logs such a run and goes on: no failure of a renewal ends it.
            maintenance.start(backgroundScope)
            advanceTimeBy(OPTIONS.maintenanceInterval * 4)
            store.rewrites.assert().isEmpty()
            leases.down = false
            store.duringScan = {}
            advanceTimeBy(OPTIONS.maintenanceInterval * 4)
            store.rewrites.assert().containsExactly("a", "b")
            store.isRebuilding().assert().isFalse()
        }

    @Test
    fun `a renewal that fails while the check after the final mark scans should leave the table rebuilding`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val maintenance = rebuilding(store, leases)
            store.duringScan = {
                if (!store.isRebuilding()) {
                    leases.down = true
                    delay(1.hours)
                }
            }

            val failure = runCatching { maintenance.maintain() }.exceptionOrNull()

            failure.assertUnavailable("The lease store is down.")
            store.cancelled.assert().isTrue()
            store.isRebuilding().assert().isTrue()
        }

    @Test
    fun `a scan that fails after the lease was renewed should fail the run with its own failure`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = SlowStore()
            val maintenance = rebuilding(store, leases)
            store.duringScan = {
                delay(LONG)
                throw StorageUnavailableException("The store is down.")
            }

            val failure = runCatching { maintenance.maintain() }.exceptionOrNull()

            failure.assertUnavailable("The store is down.")
            leases.renewals.assert().isGreaterThan(1)
            store.rewrites.assert().isEmpty()
            store.isRebuilding().assert().isTrue()
        }

    @Test
    fun `a stop should end the scan a run waits for, and the renewals with it`() = runTest(timeout = 1.minutes) {
        val leases = leases()
        val store = SlowStore()
        val maintenance = rebuilding(store, leases)
        store.duringScan = { delay(1.hours) }
        val run = launch { maintenance.maintain() }
        advanceTimeBy(LONG)
        leases.owners(LEASE).map { it.owner }.assert().containsExactly("node")

        run.cancelAndJoin()

        store.cancelled.assert().isTrue()
        store.rewrites.assert().isEmpty()
        val renewals = leases.renewals
        advanceTimeBy(LONG)
        leases.renewals.assert().isEqualTo(renewals)
    }

    @Test
    fun `scans that answer at once should renew the lease after each page alone`() = runTest(timeout = 1.minutes) {
        val leases = leases()
        val store = SlowStore()

        rebuilding(store, leases).maintain()

        // One page of two snapshots, then the scans that find none left.
        store.scans.assert().containsExactly(null, "b", null, null)
        leases.renewals.assert().isEqualTo(1)
    }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        val LEASE = LeaseGroup.of(
            GROUP.service,
            "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter",
        )

        /** The defaults: a lease of 30 seconds. */
        val OPTIONS = SnapshotOptions()

        /** How long a slow scan takes: three times what the lease lasts. */
        val LONG = OPTIONS.leaseTtl * 3
    }
}
