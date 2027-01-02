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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Atomic finish sealing of an in-place rebuild via whole-record [SnapshotRebuildStore.replace] on `(epoch, marks)`:
 * a concurrent write/mark that bumps `marks` before the finish CAS rejects sealing and forces a clean rescan.
 */
class SnapshotFinalMarkTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private fun model(revision: Int, poisoned: Boolean = false): AggregateModel<Counter> =
        aggregate<Counter>(CONTEXT, "counter") {
            stateRevision(revision)
            initial { Counter() }
            decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
            evolve<Added> {
                check(!poisoned || it.amount != POISON) { "No amount is $POISON any more." }
                total += it.amount
            }
        }

    private val log = InMemoryEventLog(2)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = LosingLeases(InMemoryLeaseStore())
    private val ledger = InMemoryFailureLedger()
    private val type = AggregateType(CONTEXT, "counter")

    private class LosingLeases(private val leases: LeaseStore) : LeaseStore by leases {
        @Volatile
        var lost = false

        override suspend fun renew(
            group: LeaseGroup,
            partitions: Collection<Int>,
            owner: String,
            ttl: Duration,
        ): List<Lease> = if (lost) emptyList() else leases.renew(group, partitions, owner, ttl)
    }

    private class HookedStore(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        var beforeFinish: suspend () -> Unit = {}
        var beforePage: suspend (AggregateRef?) -> Unit = {}

        @Volatile
        var gone = false

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun table(type: AggregateType): SnapshotTable? =
                memory.table(type)?.let { if (gone) it.copyWith(removed = true) else it }

            override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
                if (before != null && before.rebuilding && !after.rebuilding) {
                    val hook = beforeFinish
                    beforeFinish = {}
                    hook()
                }
                if (gone) return false
                return memory.replace(type, before, after)
            }

            override suspend fun pending(
                type: AggregateType,
                epoch: Int,
                after: AggregateRef?,
                limit: Int,
            ): List<PendingSnapshot> {
                beforePage(after)
                return memory.pending(type, epoch, after, limit)
            }
        }
    }

    private fun maintenance(
        model: AggregateModel<Counter>,
        store: SnapshotStore,
        skips: Boolean = true,
        pages: Int = 20,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node",
        listOf(model),
        SnapshotTargets.single(store),
        kernel,
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
        SnapshotOptions(
            maintenanceInterval = 1.hours,
            rebuildPageSize = 1,
            rebuildMaxPages = pages,
            leaseTtl = 2.hours,
            memberTtl = 2.hours,
        ),
        skips = MaintenanceSkips(
            CONTEXT,
            Work.SNAPSHOT_REWRITE,
            { SkipLedger(ledger, 2) },
            FailureClassification.DEFAULT,
        ).takeIf { skips }?.let { mapOf(SnapshotTargets.DEFAULT_STORE to it) }.orEmpty(),
    )

    private suspend fun stored(store: SnapshotStore, id: String, amount: Int, revision: Int, epoch: Int = 0): AggregateRef {
        val ref = type.ref("tenant", id)
        kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(amount)))
        store.save(
            codec.snapshotOf(
                model(revision),
                ref,
                Counter(),
                1,
                Scope.NONE,
                0,
                0,
                appendId = "append-1",
            ).copyWith(epoch = epoch),
        )
        return ref
    }

    @Test
    fun `a write and mark bump landing between the empty scan and finish CAS are rewritten before sealing`(): Unit =
        runBlocking {
            val store = HookedStore()
            val a = stored(store, "a", 1, revision = 1)
            val b = stored(store, "b", 2, revision = 1)
            val raised = maintenance(model(2), store, skips = false)
            raised.prepareWithMembership()
            // Just before finish CAS, a stale mark and marks bump land on `a`.
            store.beforeFinish = {
                store.memory.markStale(a).assert().isTrue()
                SnapshotTableMarks.markTable(store.memory, type)
            }
            raised.maintain()
            // Finish CAS failed because marks advanced; next round rescans and rewrites `a`, then seals cleanly.
            raised.maintain()
            store.load(a)!!.stateRevision.assert().isEqualTo(2)
            store.load(b)!!.stateRevision.assert().isEqualTo(2)
            val table = checkNotNull(store.memory.table(type))
            store.memory.pending(type, table.epoch, limit = 10).assert().isEmpty()
            table.rebuilding.assert().isFalse()
        }

    @Test
    fun `a stale mark behind a scan that parked every snapshot is rewritten before the table is sealed`(): Unit =
        runBlocking {
            val store = HookedStore()
            val a = stored(store, "a", 1, revision = 2, epoch = 1)
            val parked = listOf("p1", "p2", "p3").map { stored(store, it, POISON, revision = 1) }
            val raised = maintenance(model(2, poisoned = true), store)
            raised.prepareWithMembership()
            store.beforePage = { after ->
                if (after == parked[1]) {
                    store.beforePage = {}
                    store.memory.markStale(a).assert().isTrue()
                    SnapshotTableMarks.markTable(store.memory, type)
                }
            }
            raised.maintain()
            // Because marks bumped mid-scan, the first finish CAS failed; second maintain rewrites `a` and seals.
            raised.maintain()
            val table = checkNotNull(store.memory.table(type))
            store.memory.pending(
                type,
                table.epoch,
                limit = 10
            ).map { it.ref }.assert().containsExactlyElementsOf(parked)
            table.rebuilding.assert().isFalse()
        }

    @Test
    fun `a table claimed at another revision right before finish CAS is left to that claim`(): Unit = runBlocking {
        val store = HookedStore()
        val a = stored(store, "a", 1, revision = 1)
        val raised = maintenance(model(2), store)
        raised.prepareWithMembership()
        store.beforeFinish = {
            val current = checkNotNull(store.memory.table(type))
            store.memory.replace(type, current, current.claimed(3, "")).assert().isTrue()
        }
        raised.maintain()
        store.memory.table(type)!!.let {
            it.revision.assert().isEqualTo(3)
            it.rebuilding.assert().isTrue()
        }
        leases.owners(
            LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter")
        ).assert().isEmpty()
        store.load(a)!!.stateRevision.assert().isEqualTo(2)
    }

    @Test
    fun `a table found removed at finish CAS is answered removed, not rebuilt`(): Unit = runBlocking {
        val store = HookedStore()
        stored(store, "a", 1, revision = 1)
        val raised = maintenance(model(2), store)
        raised.prepareWithMembership()
        store.beforeFinish = { store.gone = true }
        raised.maintain()
        raised.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        leases.owners(
            LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter")
        ).assert().isEmpty()
    }

    private suspend fun parkedElsewhere(ref: AggregateRef) {
        val subscription = SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)
        ParkedAggregates(ledger).park(ParkedAggregate.of(subscription, ref, 0, 1, "skipped", 1))
    }

    @Test
    fun `a snapshot another node parked while this run went on is treated as parked when sealing`(): Unit =
        runBlocking {
            val store = HookedStore()
            stored(store, "a", 1, revision = 1)
            val p1 = stored(store, "p1", POISON, revision = 1)
            val raised = maintenance(model(2, poisoned = true), store)
            raised.prepareWithMembership()
            store.beforePage = { after ->
                if (after == type.ref("tenant", "a")) {
                    store.beforePage = {}
                    parkedElsewhere(p1)
                }
            }
            raised.maintain()
            val table = checkNotNull(store.memory.table(type))
            store.memory.pending(type, table.epoch, limit = 10).map { it.ref }.assert().containsExactly(p1)
            table.rebuilding.assert().isFalse()
        }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val POISON = 13
    }
}
