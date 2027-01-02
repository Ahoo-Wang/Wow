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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

/**
 * A table whose record says it was removed under it ([SnapshotTable.removed], #7251): the maintenance neither backfills
 * nor rebuilds it, so no revision's rebuild reports it rebuilt, and answers it removed, so its queries are refused.
 */
class SnapshotRemovedTableTest {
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

    /**
     * An in-memory store whose records say removed once [gone] is set, as a store that found its table missing: its
     * pending snapshots are none and its rewrites write nothing from then on.
     */
    private class RemovedTables(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        @Volatile
        var gone = false

        /** The records asked for, the marks of a table rebuilding and rebuilt, and the rewrites written. */
        val reads = AtomicInteger()
        val rebuildingMarks = AtomicInteger()
        val rebuiltMarks = AtomicInteger()
        val rewrites = AtomicInteger()

        /** What happens once a snapshot is rewritten, before a scan of the pending ones after a ref, before a mark. */
        var afterRewrite: () -> Unit = {}
        var beforePending: (AggregateRef?) -> Unit = {}
        var beforeMark: (Boolean?) -> Unit = {}

        override val rebuilds: SnapshotRebuildStore get() = this

        private fun SnapshotTable.read() = if (gone) copyWith(removed = true) else this

        override suspend fun table(type: AggregateType): SnapshotTable? {
            reads.incrementAndGet()
            return memory.table(type)?.read()
        }

        override suspend fun replace(
            type: AggregateType,
            before: SnapshotTable?,
            after: SnapshotTable,
        ): Boolean {
            val finished = before != null && before.rebuilding && !after.rebuilding
            val marked = before != null && after.rebuilding && after.marks > before.marks
            if (marked) rebuildingMarks.incrementAndGet()
            if (finished) rebuiltMarks.incrementAndGet()
            beforeMark(if (finished) false else if (marked) true else null)
            if (gone) return false
            return memory.replace(type, before, after)
        }

        override suspend fun pending(
            type: AggregateType,
            epoch: Int,
            after: AggregateRef?,
            limit: Int,
        ): List<PendingSnapshot> {
            beforePending(after)
            return if (gone) emptyList() else memory.pending(type, epoch, after, limit)
        }

        override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
            if (gone) return false
            return memory.rewrite(snapshot, before).also {
                rewrites.incrementAndGet()
                afterRewrite()
            }
        }
    }

    private fun maintenance(
        revision: Int,
        store: SnapshotStore,
        leases: InMemoryLeaseStore = InMemoryLeaseStore(),
        checkpoints: InMemoryCheckpointStore = InMemoryCheckpointStore(),
        pages: Int = SnapshotOptions.DEFAULT_REBUILD_MAX_PAGES,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node",
        listOf(model(revision)),
        SnapshotTargets.single(store),
        kernel,
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, checkpoints, InMemoryFailureLedger())),
        SnapshotOptions(
            maintenanceInterval = 1.hours,
            rebuildPageSize = 1,
            rebuildMaxPages = pages,
            leaseTtl = 2.hours,
            memberTtl = 2.hours,
        ),
    )

    private suspend fun commit(id: String): AggregateRef {
        val ref = type.ref("tenant", id)
        kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(1)))
        return ref
    }

    @Test
    fun `a removed table should be neither backfilled nor rebuilt, and answered removed`(): Unit = runBlocking {
        val store = RemovedTables()
        val ref = commit("a")
        maintenance(1, store).prepareWithMembership()
        store.gone = true
        // A raised revision would rebuild the table; removed, it is left as its record says, never marked rebuilt.
        val raised = maintenance(2, store)
        raised.prepareWithMembership().assert().isEmpty()
        raised.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        raised.maintain()
        raised.maintain()
        val table = checkNotNull(store.table(type))
        table.rebuilding.assert().isTrue()
        table.backfilled.assert().isFalse()
        store.load(ref).assert().isNull()
        raised.removedFrom(AggregateType(CONTEXT, "other")).assert().isNull()
    }

    @Test
    fun `a rebuild request and a stop should write and mark nothing on a removed table, its record read from the store`():
        Unit = runBlocking {
        val store = RemovedTables()
        val leases = InMemoryLeaseStore()
        val ref = commit("a")
        // A node of revision 2 holds the table; one of revision 1, met afterwards, reads it at another revision.
        maintenance(2, store, leases).prepareWithMembership()
        store.gone = true
        val older = maintenance(1, store, leases)
        older.membership.heartbeat()
        older.prepareWithMembership()
        val reads = store.reads.get()
        older.rebuildForTest(ref)
        older.stopWithMembership()
        store.rebuildingMarks.get().assert().isZero()
        store.load(ref).assert().isNull()
        // The request reads the record from the store before it writes; having written nothing, it reads no second time.
        store.reads.get().assert().isEqualTo(reads + 1)
    }

    @Test
    fun `a table found removed after a page of its rebuild is neither marked rebuilt nor backfilled by the round`():
        Unit = runBlocking {
        val store = RemovedTables()
        val checkpoints = InMemoryCheckpointStore()
        // A log that holds entries before any node starts: the table's record names the store's subscription.
        val refs = (0 until 5).map { commit("r$it") }
        refs.forEach {
            store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
        }
        // Two pages a run: the run that meets the removal ends before a scan from the first, so only the read
        // after its page finds it.
        val raised = maintenance(2, store, checkpoints = checkpoints, pages = 2)
        raised.prepareWithMembership()
        store.memory.table(type)!!.let {
            it.fill.assert().isEqualTo(SnapshotFill.SUBSCRIPTION)
            it.backfilled.assert().isFalse()
        }
        // The store's subscription has caught up: the round after the next checks the backfill and marks it.
        val primary = SnapshotTargets.single(store).subscriptionOf(SnapshotTargets.DEFAULT_STORE)
        (0 until log.partitions).forEach { partition ->
            log.head(partition)?.let {
                checkpoints.saveAll(
                    CheckpointGroup.of(GROUP),
                    listOf(Checkpoint.of(primary, partition, it)),
                )
            }
        }
        // Round 1 rewrites two of the five; an operator drops the table after round 2's first rewrite.
        raised.maintain()
        store.rewrites.get().assert().isEqualTo(2)
        store.afterRewrite = { if (store.rewrites.get() == 3) store.gone = true }
        raised.maintain()
        store.rebuiltMarks.get().assert().isZero()
        raised.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        store.memory.table(type)!!.let {
            it.rebuilding.assert().isTrue()
            it.backfilled.assert().isFalse()
        }
        store.load(refs.last())!!.stateRevision.assert().isEqualTo(1)
    }

    @Test
    fun `a table found removed before the final mark of its rebuild is not marked rebuilt`(): Unit = runBlocking {
        val store = RemovedTables()
        commit("a")
        val raised = maintenance(2, store)
        raised.prepareWithMembership()
        // Nothing pending: the scan from the first is empty, and the table is dropped as it runs.
        store.beforePending = { after -> if (after == null) store.gone = true }
        raised.maintain()
        store.rebuiltMarks.get().assert().isZero()
        store.memory.table(type)!!.rebuilding.assert().isTrue()
        raised.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
    }

    @Test
    fun `a table found removed by the final mark of its rebuild is answered removed, not rebuilt`(): Unit = runBlocking {
        val store = RemovedTables()
        commit("a")
        val raised = maintenance(2, store)
        raised.prepareWithMembership()
        // Dropped between the read before the mark and the mark: the mark lands, on a record that says removed.
        store.beforeMark = { rebuilding -> if (rebuilding == false) store.gone = true }
        val logger = LoggerFactory.getLogger(SnapshotMaintenance::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            raised.maintain()
        } finally {
            logger.detachAppender(appender)
        }
        store.rebuiltMarks.get().assert().isEqualTo(1)
        raised.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        appender.list.map { it.formattedMessage }.filter { "are rebuilt" in it }.assert().isEmpty()
    }

    @Test
    fun `a table not removed should not be answered removed`(): Unit = runBlocking {
        val store = RemovedTables()
        commit("a")
        val maintenance = maintenance(1, store)
        maintenance.removedFrom(type).assert().isNull()
        maintenance.prepareWithMembership()
        maintenance.removedFrom(type).assert().isNull()
        // A status that knows of none answers none.
        SnapshotStatus { false }.removedFrom(type).assert().isNull()
    }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
    }
}
