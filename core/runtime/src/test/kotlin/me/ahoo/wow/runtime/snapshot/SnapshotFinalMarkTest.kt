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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * The final mark of an in-place rebuild cannot hide what returned before it (#7431): once it marks the table rebuilt,
 * the claimant scans from the first again, and a snapshot pending then that no ledger parks marks the table rebuilding
 * again. A writer writes, then marks the table rebuilding: its mark lands after the claimant's, or its write before
 * the claimant's scan after the mark.
 */
class SnapshotFinalMarkTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    /** The counter at [revision]; [poisoned], an amount of [POISON] no longer replays. */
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

    /** [leases], whose renewals answer that the lease is lost once [lost] is set. */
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

    /**
     * [memory], running [beforeRebuiltMark] once before the next mark of a table rebuilt, [beforePage] before a page;
     * its marks answer the table removed once [gone] is set, as a store that found it missing.
     */
    private class HookedStore(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        var beforeRebuiltMark: suspend () -> Unit = {}
        var beforePage: suspend (AggregateRef?) -> Unit = {}

        @Volatile
        var gone = false

        /** Whether a mark of the table rebuilding fails, as a store that is down. */
        @Volatile
        var downForRebuildingMarks = false

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun mark(
                type: AggregateType,
                revision: Int,
                rebuilding: Boolean?,
                backfilled: Boolean?,
            ): SnapshotTable? {
                if (rebuilding == false) {
                    val hook = beforeRebuiltMark
                    beforeRebuiltMark = {}
                    hook()
                }
                if (rebuilding == true && downForRebuildingMarks) {
                    throw StorageUnavailableException("The store is down for the mark.")
                }
                return memory.mark(type, revision, rebuilding, backfilled)
                    ?.let { if (gone) it.copyWith(removed = true) else it }
            }

            override suspend fun pending(
                type: AggregateType,
                revision: Int,
                after: AggregateRef?,
                limit: Int,
            ): List<AggregateRef> {
                beforePage(after)
                return memory.pending(type, revision, after, limit)
            }
        }
    }

    /**
     * The maintenance of [model] over [store], parking what it cannot rewrite unless [skips] is false, a run at most
     * [pages] pages of a snapshot.
     */
    private fun maintenance(
        model: AggregateModel<Counter>,
        store: SnapshotStore,
        skips: Boolean = true,
        pages: Int = 20,
    ) =
        SnapshotMaintenance(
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
            // A page a snapshot; pages enough for a run to rebuild the tables of these tests to the end.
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
            ).takeIf { skips },
        )

    /** [id] committed with [amount], its snapshot stored at [revision]. */
    private suspend fun stored(store: SnapshotStore, id: String, amount: Int, revision: Int): AggregateRef {
        val ref = type.ref("tenant", id)
        kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(amount)))
        store.save(codec.snapshotOf(model(revision), ref, Counter(), 1, Scope.NONE, 0, 0))
        return ref
    }

    @Test
    fun `a write and its mark landing between the empty scan and the final mark are rewritten before it is rebuilt`():
        Unit = runBlocking {
        val store = HookedStore()
        val a = stored(store, "a", 1, revision = 1)
        val b = stored(store, "b", 2, revision = 1)
        // A node that parks nothing: no snapshot pending after the mark is taken for parked.
        val raised = maintenance(model(2), store, skips = false)
        raised.prepare()
        // Just before the claimant marks the table rebuilt, a node of revision 1 rewrites `a` back at its revision (a
        // rebuild request whose second read saw the claim), then marks the table rebuilding, as its repair does.
        store.beforeRebuiltMark = {
            store.memory.rewrite(codec.snapshotOf(model(1), a, Counter(), 1, Scope.NONE, 0, 0))
            store.memory.mark(type, 2, rebuilding = true)
        }
        raised.maintain()
        store.load(a)!!.stateRevision.assert().isEqualTo(2)
        store.load(b)!!.stateRevision.assert().isEqualTo(2)
        store.memory.pending(type, 2, limit = 10).assert().isEmpty()
        store.memory.table(type)!!.rebuilding.assert().isFalse()
    }

    @Test
    fun `a stale mark behind a scan that parked every snapshot is rewritten before the table is rebuilt`(): Unit =
        runBlocking {
            val store = HookedStore()
            // `a` already at the raised revision, sorted before three whose histories no longer replay.
            val a = stored(store, "a", 1, revision = 2)
            val parked = listOf("p1", "p2", "p3").map { stored(store, it, POISON, revision = 1) }
            val raised = maintenance(model(2, poisoned = true), store)
            raised.prepare()
            // Once the scan parked p1 and p2, an older node's refused save marks `a` stale, behind the scan's cursor,
            // then marks the table rebuilding.
            store.beforePage = { after ->
                if (after == parked[1]) {
                    store.beforePage = {}
                    store.memory.markStale(a).assert().isTrue()
                    store.memory.mark(type, 2, rebuilding = true)
                }
            }
            raised.maintain()
            store.memory.pending(type, 2, limit = 10).assert().containsExactlyElementsOf(parked)
            store.memory.table(type)!!.rebuilding.assert().isFalse()
        }

    /** Just before the claimant marks the table rebuilt, `a` is rewritten back at revision 1, and [then] runs. */
    private fun HookedStore.rewrittenBackBeforeTheMark(a: AggregateRef, then: suspend () -> Unit) {
        beforeRebuiltMark = {
            memory.rewrite(codec.snapshotOf(model(1), a, Counter(), 1, Scope.NONE, 0, 0))
            memory.mark(type, 2, rebuilding = true)
            // The scan from the first after the mark: what happens to the table as it begins.
            beforePage = { after ->
                if (after == null) {
                    beforePage = {}
                    then()
                }
            }
        }
    }

    @Test
    fun `a table claimed at another revision as the scan after the mark runs is left to that claim`(): Unit =
        runBlocking {
            val store = HookedStore()
            val a = stored(store, "a", 1, revision = 1)
            val raised = maintenance(model(2), store)
            raised.prepare()
            store.rewrittenBackBeforeTheMark(a) { store.memory.claim(type, 3, SnapshotFill.SUBSCRIPTION) }
            raised.maintain()
            store.memory.table(type)!!.let {
                it.revision.assert().isEqualTo(3)
                it.rebuilding.assert().isTrue()
            }
            // The run ended with the mark that matched nothing, writing nothing more: its lease is free for the node of
            // revision 3, which rewrites `a`.
            store.load(a)!!.stateRevision.assert().isEqualTo(1)
            leases.owners(
                LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter")
            ).assert().isEmpty()
        }

    @Test
    fun `a table found removed by the mark after the scan is answered removed, not rebuilt`(): Unit = runBlocking {
        val store = HookedStore()
        val a = stored(store, "a", 1, revision = 1)
        val raised = maintenance(model(2), store)
        raised.prepare()
        store.rewrittenBackBeforeTheMark(a) { store.gone = true }
        raised.maintain()
        raised.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        // The run ended there, writing nothing more.
        store.load(a)!!.stateRevision.assert().isEqualTo(1)
        leases.owners(
            LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter")
        ).assert().isEmpty()
    }

    @Test
    fun `a check after the mark that loses its lease marks the table rebuilding again for the next run`(): Unit =
        runBlocking {
            val store = HookedStore()
            stored(store, "p1", POISON, revision = 1)
            stored(store, "p2", POISON, revision = 1)
            val raised = maintenance(model(2, poisoned = true), store)
            raised.prepare()
            // Every snapshot is parked; as the claimant marks the table rebuilt, its lease is lost.
            store.beforeRebuiltMark = { leases.lost = true }
            raised.maintain()
            // Its check read a page and could not renew: what it had not read yet is the next run's to check.
            store.memory.table(type)!!.rebuilding.assert().isTrue()
            raised.rebuilding(type).assert().isTrue()
        }

    /** [ref] parked under `wow.snapshot.rewrite` in the ledger, as a node that could not rewrite it parks it. */
    private suspend fun parkedElsewhere(ref: AggregateRef) {
        val subscription = SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)
        ParkedAggregates(ledger).park(ParkedAggregate(subscription, ref, 0, 1, "skipped", 1))
    }

    @Test
    fun `a run that ends right after the mark again leaves the table rebuilding for the next run`(): Unit =
        runBlocking {
            val store = HookedStore()
            val a = stored(store, "a", 1, revision = 1)
            stored(store, "b", 2, revision = 1)
            // Four pages: a, b, the end of the table, and the scan from the first whose check finds `a` again.
            val raised = maintenance(model(2), store, skips = false, pages = 4)
            raised.prepare()
            store.rewrittenBackBeforeTheMark(a) {}
            raised.maintain()
            store.memory.table(type)!!.rebuilding.assert().isTrue()
            store.memory.pending(type, 2, limit = 10).assert().containsExactly(a)
        }

    @Test
    fun `a check that fails leaves the table rebuilding, as it was before the mark`(): Unit = runBlocking {
        val store = HookedStore()
        stored(store, "a", 1, revision = 1)
        val raised = maintenance(model(2), store)
        raised.prepare()
        // The store fails the scan after the mark.
        store.beforeRebuiltMark = {
            store.beforePage = { after -> if (after == null) throw StorageUnavailableException("The store is down.") }
        }
        assertThrows<StorageUnavailableException> { runBlocking { raised.maintain() } }
        store.memory.table(type)!!.rebuilding.assert().isTrue()
    }

    @Test
    fun `a mark again that fails too is told, and the check's own failure goes on`(): Unit = runBlocking {
        val store = HookedStore()
        stored(store, "a", 1, revision = 1)
        val raised = maintenance(model(2), store)
        raised.prepare()
        // The store fails the scan after the mark, and the mark again too.
        store.beforeRebuiltMark = {
            store.downForRebuildingMarks = true
            store.beforePage = { after -> if (after == null) throw StorageUnavailableException("The store is down.") }
        }
        val failure = assertThrows<StorageUnavailableException> { runBlocking { raised.maintain() } }
        failure.message.assert().isEqualTo("The store is down.")
        failure.suppressed.single().message.assert().isEqualTo("The store is down for the mark.")
    }

    @Test
    fun `a check cancelled leaves the table rebuilding, as it was before the mark`(): Unit = runBlocking {
        val store = HookedStore()
        stored(store, "a", 1, revision = 1)
        val raised = maintenance(model(2), store)
        raised.prepare()
        val checking = CompletableDeferred<Unit>()
        store.beforeRebuiltMark = {
            store.beforePage = { after ->
                if (after == null) {
                    checking.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        val run = launch(Dispatchers.Default) { raised.maintain() }
        checking.await()
        run.cancelAndJoin()
        store.memory.table(type)!!.rebuilding.assert().isTrue()
    }

    @Test
    fun `a snapshot this run rewrote, parked before and marked stale since, is no parked one for the check`(): Unit =
        runBlocking {
            val store = HookedStore()
            val a = stored(store, "a", 1, revision = 1)
            // `a` was parked by an earlier deployment; this one replays it, so its rewrite resolves the entry.
            parkedElsewhere(a)
            val raised = maintenance(model(2), store)
            raised.prepare()
            // After its rewrite, an older node's refused save marks it stale just before the mark.
            store.beforeRebuiltMark = {
                store.memory.markStale(a).assert().isTrue()
                store.memory.mark(type, 2, rebuilding = true)
            }
            raised.maintain()
            store.memory.pending(type, 2, limit = 10).assert().isEmpty()
            store.memory.table(type)!!.rebuilding.assert().isFalse()
        }

    @Test
    fun `a snapshot another node parked while this run went on is a parked one for the check`(): Unit =
        runBlocking {
            val store = HookedStore()
            stored(store, "a", 1, revision = 1)
            val p1 = stored(store, "p1", POISON, revision = 1)
            val raised = maintenance(model(2, poisoned = true), store)
            raised.prepare()
            // Once this run read the ledger (at its rewrite of `a`), another node parks p1 before this one meets it.
            store.beforePage = { after ->
                if (after == type.ref("tenant", "a")) {
                    store.beforePage = {}
                    parkedElsewhere(p1)
                }
            }
            raised.maintain()
            store.memory.pending(type, 2, limit = 10).assert().containsExactly(p1)
            store.memory.table(type)!!.rebuilding.assert().isFalse()
        }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val POISON = 13
    }
}
