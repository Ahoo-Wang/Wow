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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.snapshot.SnapshotAudit.Step
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.STORE
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.TYPE
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What each step of a [SnapshotAudit] finds, marks and tells, and how it goes on after a failure; the start that plans it
 * and the rebuild that ends it are [SnapshotAuditTest]'s.
 */
class SnapshotAuditStepsTest {
    private val fixture = SnapshotRepairFixture()
    private val store get() = fixture.store
    private val key = STORE to TYPE
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val recorded = CopyOnWriteArrayList<SnapshotTable>()

    @AfterEach
    fun stop() = scope.cancel()

    private fun audit(
        store: SnapshotStore = this.store,
        log: EventLog = fixture.log,
        pageSize: Int = 2,
        skips: Map<String, MaintenanceSkips> = mapOf(STORE to fixture.skips()),
        recorded: (SnapshotTable) -> Unit = { this.recorded += it },
    ) = SnapshotAudit(
        SnapshotRepairFixture.CONTEXT,
        fixture.targets(store),
        Kernel(log, fixture.codec),
        SnapshotOptions(maintenanceInterval = 10.milliseconds, leaseTtl = 30.seconds, rebuildPageSize = pageSize),
        skips,
        fixture.observer,
    ) { _, _, table -> recorded(table) }

    private suspend fun SnapshotAudit.run(step: Step) {
        plan(mapOf(key to step))
        isPending(STORE, TYPE).assert().isTrue()
        start(scope)
        eventually { !isPending(STORE, TYPE) }
    }

    /** The table claimed and sealed, as the node that ran before the restore left it. */
    private suspend fun sealed() = SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION).also {
        store.replace(TYPE, null, it).assert().isTrue()
    }

    private suspend fun saved(snapshot: SnapshotRecord): AggregateRef {
        store.save(snapshot).written.assert().isTrue()
        return snapshot.ref
    }

    private suspend fun isStale(ref: AggregateRef) = store.load(ref)!!.staleVersion != null

    private fun reasons() = fixture.observed.filterIsInstance<SnapshotRejected>().map { it.reason }

    @Test
    fun `an audit with nothing planned runs nothing`(): Unit = runBlocking {
        audit().start(scope)
        checkNotNull(scope.coroutineContext[Job]).children.toList().assert().isEmpty()
    }

    @Test
    fun `a scan marks what is ahead or diverged, tells why, and leaves what goes with the log`(): Unit = runBlocking {
        val table = sealed()
        val good = saved(fixture.commit("a-good", time = 5_000L))
        val ahead = saved(fixture.commit("b-ahead", into = fixture.lost, time = 5_000L))
        fixture.commit("c-diverged", time = 5_000L)
        val diverged = saved(fixture.commit("c-diverged", into = fixture.lost, time = 6_000L))
        val before = saved(fixture.commit("d-before", into = fixture.lost, time = 1_000L))

        audit().run(Step.ScanAfter(4_999L))

        isStale(ahead).assert().isTrue()
        isStale(diverged).assert().isTrue()
        isStale(good).assert().isFalse()
        isStale(before).assert().isFalse()
        reasons().assert().containsExactly(SnapshotRejected.Reason.AHEAD, SnapshotRejected.Reason.DIVERGED)
        store.table(TYPE).assert().isEqualTo(table.marked().marked())
        recorded.last().assert().isEqualTo(store.table(TYPE))
    }

    @Test
    fun `a snapshot at a version its log lost while it goes on past it is not marked`(): Unit = runBlocking {
        val table = sealed()
        fixture.commit("gap")
        val second = saved(fixture.commit("gap"))
        fixture.commit("gap")
        val gapped = object : EventLog by fixture.log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                fixture.log.read(ref, fromVersion, toVersion).filter { it.version != 2 }
        }

        audit(log = gapped).run(Step.ScanAfter(Long.MIN_VALUE))

        isStale(second).assert().isFalse()
        reasons().assert().isEmpty()
        store.table(TYPE).assert().isEqualTo(table)
    }

    /** The queries go from `unknown` to `rebuilding`: told in the other order, they answered `current` in between. */
    @Test
    fun `the table's mark is recorded before the audit of it ends`(): Unit = runBlocking {
        sealed()
        saved(fixture.commit("ahead", into = fixture.lost))
        val pendingThen = CopyOnWriteArrayList<Boolean>()
        lateinit var audit: SnapshotAudit
        audit = audit(recorded = {
            it.rebuilding.assert().isTrue()
            pendingThen += audit.isPending(STORE, TYPE)
        })

        audit.run(Step.ScanAfter(Long.MIN_VALUE))

        pendingThen.assert().containsExactly(true)
    }

    /** A commit made since the start is the newest and goes with the log: that says nothing of what the log lost before. */
    @Test
    fun `a newest snapshot of a commit since the start does not end the search for lost ones`(): Unit = runBlocking {
        sealed()
        val lost = saved(fixture.commit("lost", into = fixture.lost, time = 2_000L))
        val since = saved(fixture.commit("since", time = 9_000L))

        audit().run(Step.RetryNewest(999L))

        isStale(lost).assert().isTrue()
        isStale(since).assert().isFalse()
    }

    @Test
    fun `a newest snapshot from before the start that goes with the log ends the audit without a scan`(): Unit =
        runBlocking {
            sealed()
            saved(fixture.commit("a", time = 1_000L))
            audit(Paging { _, _ -> error("No scan is needed.") }).run(Step.RetryNewest(1_000L))
            reasons().assert().isEmpty()
        }

    /** The log went on past the restore while the store did not answer: the lost ones are not after its newest commit. */
    @Test
    fun `a lost newest snapshot from before the start has the whole table checked`(): Unit = runBlocking {
        sealed()
        val older = saved(fixture.commit("a-older", into = fixture.lost, time = 2_000L))
        val newest = saved(fixture.commit("b-newest", into = fixture.lost, time = 3_000L))

        audit().run(Step.RetryNewest(9_000L))

        listOf(older, newest).forEach { isStale(it).assert().isTrue() }
    }

    @Test
    fun `a round that failed goes on after the last snapshot checked, and tells each once`(): Unit = runBlocking {
        sealed()
        val refs = (1..5).map { saved(fixture.commit("lost-$it", into = fixture.lost)) }
        val asked = CopyOnWriteArrayList<AggregateRef?>()
        var failures = 2
        val flaky = Paging { after, limit ->
            asked += after
            if (after == refs[1] && failures-- > 0) throw StorageUnavailableException("The store is down.")
            store.committedAfter(TYPE, Long.MIN_VALUE, after, limit)
        }

        audit(flaky).run(Step.ScanAfter(Long.MIN_VALUE))

        asked.assert().containsExactly(null, refs[1], refs[1], refs[1], refs[3])
        reasons().assert().hasSize(refs.size)
        refs.forEach { isStale(it).assert().isTrue() }
    }

    /** Each start finds it again: given to the rebuild each time, its table was scanned for an entry that stands. */
    @Test
    fun `a stale snapshot parked for an operator is told, and its table left sealed`(): Unit = runBlocking {
        val table = sealed()
        val ghost = saved(fixture.commit("ghost", into = fixture.lost))
        store.markStale(ghost).assert().isTrue()
        fixture.skips().absent(ghost).assert().isTrue()

        audit().run(Step.ScanAfter(Long.MIN_VALUE))

        store.table(TYPE).assert().isEqualTo(table)
        reasons().assert().containsExactly(SnapshotRejected.Reason.AHEAD)
    }

    @Test
    fun `a record read before a later mark does not take the mark back`() {
        val tables = ConcurrentHashMap<Pair<String, AggregateType>, SnapshotTable>()
        val sealed = SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)
        val marked = sealed.marked()
        tables.see(key, marked)
        tables.see(key, sealed)
        tables[key].assert().isEqualTo(marked)

        // What is as late or later, of another claim, or removed since, is taken.
        listOf(
            marked.finished(),
            marked.claimed(2, ""),
            sealed.copyWith(generation = 2),
            sealed.copyWith(removed = true),
        ).forEach {
            tables[key] = marked
            tables.see(key, it)
            tables[key].assert().isEqualTo(it)
        }
    }

    @Test
    fun `a store that cannot name its newest snapshot once it answers is scanned`(): Unit = runBlocking {
        sealed()
        val lost = saved(fixture.commit("lost", into = fixture.lost, time = 2_000L))
        val unnamed = object : SnapshotStore by store, SnapshotRebuildStore by store {
            override val rebuilds: SnapshotRebuildStore get() = this
            override suspend fun newest(type: AggregateType): SnapshotNewest = SnapshotNewest.Unsupported
        }

        audit(unnamed).run(Step.RetryNewest(1_000L))

        isStale(lost).assert().isTrue()
    }

    @Test
    fun `an empty table ends the audit, and one never claimed still has its lost rows marked`(): Unit = runBlocking {
        audit().run(Step.RetryNewest(1_000L))
        reasons().assert().isEmpty()

        val lost = saved(fixture.commit("lost", into = fixture.lost, time = 2_000L))
        audit().run(Step.ScanAfter(1_000L))

        isStale(lost).assert().isTrue()
        store.table(TYPE).assert().isNull()
        recorded.assert().isEmpty()
    }

    @Test
    fun `a snapshot gone since its page was read is passed, before its load or its mark`(): Unit = runBlocking {
        val table = sealed()
        val listed = saved(fixture.commit("a-listed", into = fixture.lost))
        val loaded = saved(fixture.commit("b-loaded", into = fixture.lost))
        val vanishing = object : SnapshotStore by store, SnapshotRebuildStore by store {
            override val rebuilds: SnapshotRebuildStore get() = this
            override suspend fun load(ref: AggregateRef): SnapshotRecord? = store.load(ref).takeIf { ref == loaded }
            override suspend fun markStale(ref: AggregateRef): Boolean = false
        }

        audit(vanishing).run(Step.ScanAfter(Long.MIN_VALUE))

        listOf(listed, loaded).forEach { isStale(it).assert().isFalse() }
        reasons().assert().isEmpty()
        store.table(TYPE).assert().isEqualTo(table)
    }

    /** A node that stopped between the two marks left the row stale in a sealed table, which no rebuild visits. */
    @Test
    fun `a stale snapshot that is not parked has its table marked, with a skip ledger or none`(): Unit = runBlocking {
        val table = sealed()
        store.markStale(saved(fixture.commit("ghost", into = fixture.lost))).assert().isTrue()

        audit().run(Step.ScanAfter(Long.MIN_VALUE))
        audit(skips = emptyMap()).run(Step.ScanAfter(Long.MIN_VALUE))

        store.table(TYPE).assert().isEqualTo(table.marked().marked())
    }

    @Test
    fun `an audit that is stopped goes no further, and leaves its table unknown`(): Unit = runBlocking {
        val down = Paging { _, _ -> throw StorageUnavailableException("The store is down.") }
        val audit = audit(down)
        audit.stop()
        audit.plan(mapOf(key to Step.ScanAfter(Long.MIN_VALUE)))
        audit.start(scope)
        audit.stop()
        audit.isPending(STORE, TYPE).assert().isTrue()
        checkNotNull(scope.coroutineContext[Job]).children.toList().assert().isEmpty()
    }

    @Test
    fun `a table is marked backfilled only while it is at the generation that was filled`(): Unit = runBlocking {
        SnapshotTableMarks.markBackfilled(store, TYPE, 1).assert().isNull()
        val table = SnapshotTable.of(1, fill = SnapshotFill.BACKFILL, backfilled = false, generation = 2)
        store.replace(TYPE, null, table).assert().isTrue()
        SnapshotTableMarks.markBackfilled(store, TYPE, 1).assert().isNull()

        // Another node's change comes first once, and every time.
        var changes = 1
        val contended = object : SnapshotRebuildStore by store {
            override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean =
                changes-- <= 0 && store.replace(type, before, after)
        }
        SnapshotTableMarks.markBackfilled(contended, TYPE, 2).assert().isEqualTo(table.filled())
        store.table(TYPE).assert().isEqualTo(table.filled())
        SnapshotTableMarks.markBackfilled(store, TYPE, 2).assert().isEqualTo(table.filled())
        store.replace(TYPE, table.filled(), table).assert().isTrue()
        changes = Int.MAX_VALUE
        SnapshotTableMarks.markBackfilled(contended, TYPE, 2).assert().isNull()

        store.replace(TYPE, table, table.copyWith(removed = true)).assert().isTrue()
        SnapshotTableMarks.markBackfilled(store, TYPE, 2).assert().isNull()
    }

    /** [store], whose pages of the snapshots committed after a time are what [page] gives. */
    private inner class Paging(
        private val page: suspend (after: AggregateRef?, limit: Int) -> List<AggregateRef>,
    ) : SnapshotStore by store, SnapshotRebuildStore by store {
        override val rebuilds: SnapshotRebuildStore get() = this
        override suspend fun committedAfter(
            type: AggregateType,
            commitTime: Long,
            after: AggregateRef?,
            limit: Int,
        ): List<AggregateRef> = page(after, limit)
    }
}
