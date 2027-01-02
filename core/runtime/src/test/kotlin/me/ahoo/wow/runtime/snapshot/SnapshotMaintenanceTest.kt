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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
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
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** The snapshot maintenance of one context (decision D172) on its own: the edges the node scenarios do not reach. */
class SnapshotMaintenanceTest {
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
    private val leases = InMemoryLeaseStore()
    private val checkpoints = InMemoryCheckpointStore()
    private val type = AggregateType(CONTEXT, "counter")

    private fun maintenance(
        revision: Int,
        store: SnapshotStore,
        node: String = "node",
        options: SnapshotOptions =
            SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        progressLog: EventLog = log,
        targets: SnapshotTargets = SnapshotTargets.single(store),
        rebuildLog: EventLog = log,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        node,
        listOf(model(revision)),
        targets,
        kernel,
        codec,
        rebuildLog,
        leases,
        listOf(LogProgress(GROUP, progressLog, checkpoints, InMemoryFailureLedger())),
        options,
    )

    private suspend fun commit(id: String, amount: Int = 1): AggregateRef {
        val ref = type.ref("tenant", id)
        kernel.execute(model(1), Command("c-$id-$amount", "r-$id-$amount", ref, Add(amount)))
        return ref
    }

    @Test
    fun `a rebuild request rewrites in place before any claim, and ignores another type`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val maintenance = maintenance(1, store)
        maintenance.membership.heartbeat()
        maintenance.rebuilding(type).assert().isTrue()
        val ref = commit("a", 3)
        maintenance.rebuildForTest(ref)
        store.load(ref)!!.state.assert().contains("\"total\":3")
        maintenance.rebuildForTest(AggregateType(CONTEXT, "other").ref("tenant", "a"))
        maintenance.rebuildForTest(type.ref("tenant", "nothing"))
        store.load(type.ref("tenant", "nothing")).assert().isNull()
    }

    @Test
    fun `a rebuild request should read and replay the history once, for its own store and its copy alike`(): Unit =
        runBlocking {
            val stores = listOf("a", "b").associateWith { InMemorySnapshotStore() }
            val reads = AtomicInteger()
            val counted = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    log.read(ref, fromVersion, toVersion).onStart { reads.incrementAndGet() }
            }
            val maintenance = maintenance(
                1,
                stores.getValue("a"),
                targets = SnapshotTargets("a", stores, fallback = SnapshotPlacement("a", copy = "b")),
                rebuildLog = counted,
            )
            maintenance.membership.heartbeat()
            val ref = commit("a", 3)

            maintenance.rebuildForTest(ref)

            reads.get().assert().isEqualTo(1)
            stores.values.forEach { it.load(ref)!!.state.assert().contains("\"total\":3") }
        }

    @Test
    fun `a rebuild replays past a stored TagsApplied of the tags Wow no longer has`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val ref = commit("t", 3)
        val first = log.read(ref).toList().single()
        val tagsApplied = EventRecord("wow.lifecycle.TagsApplied", 1, """{"tags":{"region":["eu"]}}""")
        log.append(first.copyWith(version = 2, commandId = "old-2", requestId = "old-2", events = listOf(tagsApplied)))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val m = maintenance(1, store)
        m.membership.heartbeat()
        m.rebuildForTest(ref)
        val snapshot = store.load(ref)!!
        snapshot.version.assert().isEqualTo(2)
        snapshot.state.assert().contains("\"total\":3")
    }

    @Test
    fun `a rebuild request on a node of another revision writes a missing snapshot at its own`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        store.prepare(type)
        leases.heartbeat(
            GROUP.service,
            "two",
            "two:8080",
            1.hours,
            groups = setOf(ModelMembership.groupOf(type, 2, "")),
            membership = "${GROUP.name}#model",
        )
        store.replace(
            type,
            null,
            SnapshotTable.of(2, rebuilding = false, backfilled = true, fill = SnapshotFill.SUBSCRIPTION),
        )
            .assert().isTrue()
        val maintenance = maintenance(1, store)
        maintenance.prepareWithMembership()
        maintenance.rebuilding(type).assert().isFalse()
        val ref = commit("a")
        maintenance.rebuildForTest(ref)
        store.load(ref)!!.stateRevision.assert().isEqualTo(1)
        store.table(type)!!.let {
            it.revision.assert().isEqualTo(2)
            it.rebuilding.assert().isTrue()
            it.backfilled.assert().isTrue()
        }
        maintenance.rebuilding(type).assert().isTrue()
        maintenance.tables().keys.assert().containsExactly(SnapshotTargets.DEFAULT_STORE to type)
        // An aggregate the log holds nothing of has no snapshot to write.
        val nothing = type.ref("tenant", "nothing")
        maintenance.rebuildForTest(nothing)
        store.load(nothing).assert().isNull()
    }

    @Test
    fun `a run reads the partition heads only while a target has not caught up`(): Unit = runBlocking {
        // B.D diagnostics: the heads serve the backfill check alone, all of a log's partitions in one read (#6702).
        val heads = AtomicInteger()
        val counting = object : EventLog by log {
            override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                partitions.assert().containsExactly(0, 1)
                return log.heads(partitions).also { heads.incrementAndGet() }
            }
        }
        val store = InMemorySnapshotStore()
        val maintenance = maintenance(1, store, progressLog = counting)
        commit("a")
        // The table is not known yet, then claimed and not backfilled: each run reads both partitions' heads at once.
        maintenance.maintain()
        heads.get().assert().isEqualTo(1)
        maintenance.maintain()
        heads.get().assert().isEqualTo(2)
        val current = checkNotNull(store.table(type))
        store.replace(type, current, current.filled()).assert().isTrue()
        maintenance.maintain()
        heads.get().assert().isEqualTo(3)
        // Every target caught up: no more reads.
        maintenance.maintain()
        maintenance.maintain()
        heads.get().assert().isEqualTo(3)
        store.table(type)!!.backfilled.assert().isTrue()
    }

    @Test
    fun `only the holder of the rebuild lease rewrites a table`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val ref = commit("a")
        store.save(codec.snapshotOf(model(1), ref, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
        val maintenance = maintenance(2, store)
        maintenance.prepareWithMembership()
        val epoch = checkNotNull(store.table(type)).epoch
        leases.acquire(
            LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter"),
            0,
            "other",
            1.hours
        )
        maintenance.maintain()
        store.pending(type, epoch, limit = 10).map { it.ref }.assert().containsExactly(ref)
        leases.release(
            LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter"),
            0,
            "other"
        )
        maintenance.maintain()
        store.pending(type, epoch, limit = 10).assert().isEmpty()
        maintenance.maintain()
        store.table(type)!!.rebuilding.assert().isFalse()
    }

    /** [memory] whose rebuild control plane records where each scan of the pending snapshots started. */
    private class RecordingStore(
        val memory: InMemorySnapshotStore = InMemorySnapshotStore()
    ) : SnapshotStore by memory {
        val scans = mutableListOf<String?>()
        var beforeScan: suspend (after: AggregateRef?) -> Unit = {}
        val rewrites = mutableListOf<String>()
        var afterRewrite: suspend () -> Unit = {}
        var recordGone = false

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun table(type: AggregateType): SnapshotTable? =
                if (recordGone) null else memory.table(type)

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
                memory.rewrite(snapshot, before).also {
                    rewrites += snapshot.ref.id
                    afterRewrite()
                }

            override suspend fun pending(
                type: AggregateType,
                epoch: Int,
                after: AggregateRef?,
                limit: Int,
            ): List<PendingSnapshot> {
                beforeScan(after)
                return memory.pending(type, epoch, after, limit).also { scans += after?.id }
            }
        }
    }

    @Test
    fun `a rebuild should go on from where the last run stopped, and start over when the lease is taken again`(): Unit =
        runBlocking {
            val store = RecordingStore()
            val refs = listOf("a", "b", "c").map { id ->
                commit(id).also {
                    store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
                }
            }
            val one = SnapshotOptions(
                maintenanceInterval = 1.hours,
                rebuildPageSize = 1,
                rebuildMaxPages = 1,
                leaseTtl = 2.hours,
                memberTtl = 2.hours,
            )
            val maintenance = maintenance(2, store, options = one)
            maintenance.prepareWithMembership()
            maintenance.maintain()
            maintenance.maintain()
            // Each run reads on from the snapshot the last one stopped at, not from the first again.
            store.scans.assert().containsExactly(null, "a")
            // The lease lost and taken again: what was rewritten under the other may have changed, it starts over.
            leases.release(
                LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter"),
                0,
                "node"
            )
            store.scans.clear()
            maintenance.maintain()
            store.scans.assert().containsExactly(null)
            // From the first, the scan finds what is still pending: the last one, rewritten now.
            val epoch = checkNotNull(store.memory.table(type)).epoch
            store.memory.pending(type, epoch, limit = 10).assert().isEmpty()
            store.memory.load(refs[2])!!.stateRevision.assert().isEqualTo(2)
        }

    @Test
    fun `a snapshot marked stale behind the cursor during a pass should be rewritten before the table is rebuilt`():
        Unit = runBlocking {
        val store = RecordingStore()
        val (a, b, c) = listOf("a", "b", "c").map { id ->
            commit(id).also {
                store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
            }
        }
        // One run passes the whole table, a page a snapshot.
        val options = SnapshotOptions(
            maintenanceInterval = 1.hours,
            rebuildPageSize = 1,
            rebuildMaxPages = 10,
            leaseTtl = 2.hours,
            memberTtl = 2.hours
        )
        val maintenance = maintenance(2, store, options = options)
        maintenance.prepareWithMembership()
        // Once a and b are rewritten, a refused save of a node of the old revision marks a stale again.
        store.beforeScan = { after -> if (after == b) store.memory.markStale(a) }
        maintenance.maintain()
        // The pass reaches the end, starts over, finds a, rewrites it, and only an empty scan from the first ends it.
        store.scans.assert().containsExactly(null, "a", "b", "c", null, "a", null)
        val epoch = checkNotNull(store.memory.table(type)).epoch
        store.memory.pending(type, epoch, limit = 10).assert().isEmpty()
        store.memory.table(type)!!.rebuilding.assert().isFalse()
        listOf(a, b, c).forEach { store.memory.load(it)!!.stateRevision.assert().isEqualTo(2) }
    }

    @Test
    fun `a rebuild should mark its table rebuilt only once a scan from the first finds nothing`(): Unit =
        runBlocking {
            val store = RecordingStore()
            val (a, b) = listOf("a", "b").map { id ->
                commit(id).also {
                    store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
                }
            }
            val options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                rebuildPageSize = 1,
                rebuildMaxPages = 2,
                leaseTtl = 2.hours,
                memberTtl = 2.hours
            )
            val maintenance = maintenance(2, store, options = options)
            maintenance.prepareWithMembership()
            maintenance.maintain()
            val epoch = checkNotNull(store.memory.table(type)).epoch
            store.memory.pending(type, epoch, limit = 10).assert().isEmpty()
            // A save refused meanwhile marks a snapshot behind the cursor stale: the scan starts over and rewrites it.
            store.memory.markStale(a)
            maintenance.maintain()
            store.scans.assert().containsExactly(null, "a", "b", null)
            store.memory.table(type)!!.rebuilding.assert().isTrue()
            store.memory.pending(type, epoch, limit = 10).assert().isEmpty()
            maintenance.maintain()
            store.memory.table(type)!!.rebuilding.assert().isFalse()
            store.memory.load(b)!!.stateRevision.assert().isEqualTo(2)
        }

    @Test
    fun `a table claimed at a higher revision during the last page should not be taken for rebuilt`(): Unit =
        runBlocking {
            val store = RecordingStore()
            listOf("a", "b").forEach { id ->
                commit(id).also {
                    store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
                }
            }
            val options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                rebuildPageSize = 1,
                rebuildMaxPages = 10,
                leaseTtl = 2.hours,
                memberTtl = 2.hours
            )
            val maintenance = maintenance(2, store, options = options)
            maintenance.prepareWithMembership()
            store.memory.table(type)!!.let { store.memory.replace(type, it, it.filled()).assert().isTrue() }
            // A node of revision 3 arrives and claims the table just before the scan from the first that would end it.
            store.beforeScan = { after ->
                if (after == null && store.scans.isNotEmpty()) {
                    leases.heartbeat(
                        GROUP.service,
                        "three",
                        "three:8080",
                        1.hours,
                        groups = setOf(ModelMembership.groupOf(type, 3, "")),
                        membership = "${GROUP.name}#model",
                    )
                    val current = checkNotNull(store.memory.table(type))
                    store.memory.replace(type, current, current.claimed(3, ""))
                }
            }
            maintenance.maintain()
            store.scans.assert().containsExactly(null, "a", "b", null)
            val key = SnapshotTargets.DEFAULT_STORE to type
            maintenance.tables().getValue(key).rebuilding.assert().isTrue()
            maintenance.rebuilding(type).assert().isTrue()
            store.memory.table(type)!!.revision.assert().isEqualTo(3)
            // The lease is released: the node of the claimed revision may rebuild the table.
            val lease = LeaseGroup.of(
                GROUP.service,
                "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter"
            )
            leases.acquire(lease, 0, "other", 1.hours).assert().isNotNull()
            leases.release(lease, 0, "other")
            // The next run acts on the new claim: a node of revision 2 no longer rebuilds the table.
            store.scans.clear()
            maintenance.maintain()
            store.scans.assert().isEmpty()
            maintenance.tables().getValue(key).revision.assert().isEqualTo(3)
            maintenance.rebuilding(type).assert().isTrue()
            store.memory.table(type)!!.let {
                it.revision.assert().isEqualTo(3)
                it.rebuilding.assert().isTrue()
                store.memory.replace(type, it, it.finished()).assert().isTrue()
            }
            // Once revision 3 finishes rebuilding, revision 2 sees the updated claim on its next run.
            maintenance.maintain()
            maintenance.rebuilding(type).assert().isFalse()
        }

    /** A store of snapshots a, b and c at revision 1, and a maintenance of revision 2 rebuilding it a page a snapshot. */
    private suspend fun rebuildingAPageASnapshot(store: RecordingStore): SnapshotMaintenance {
        listOf("a", "b", "c").forEach { id ->
            commit(id).also {
                store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
            }
        }
        val options = SnapshotOptions(
            maintenanceInterval = 1.hours,
            rebuildPageSize = 1,
            rebuildMaxPages = 10,
            leaseTtl = 2.hours,
            memberTtl = 2.hours,
        )
        return maintenance(2, store, options = options).also { it.prepareWithMembership() }
    }

    @Test
    fun `a rebuild should stop after the page in which it lost its lease, rewriting nothing after it`(): Unit =
        runBlocking {
            val store = RecordingStore()
            val maintenance = rebuildingAPageASnapshot(store)
            val lease = LeaseGroup.of(
                GROUP.service,
                "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter"
            )
            // During its first page the node's lease expires, and another node takes it.
            store.afterRewrite = {
                if (store.rewrites.size == 1) {
                    leases.release(lease, 0, "node")
                    leases.acquire(lease, 0, "other", 1.hours).assert().isNotNull()
                }
            }
            maintenance.maintain()
            store.rewrites.assert().containsExactly("a")
            val epoch = checkNotNull(store.memory.table(type)).epoch
            store.memory.pending(type, epoch, limit = 10).map { it.ref.id }.assert().containsExactly("b", "c")
            // The other node's lease stays.
            leases.acquire(lease, 0, "node", 1.hours).assert().isNull()
        }

    @Test
    fun `a rebuild should stop after the page in which its table was claimed at another revision`(): Unit =
        runBlocking {
            val store = RecordingStore()
            val maintenance = rebuildingAPageASnapshot(store)
            val d = commit("d")
            // During its first page a node of revision 3 claims the table and writes d's snapshot at it.
            store.afterRewrite = {
                if (store.rewrites.size == 1) {
                    val current = checkNotNull(store.memory.table(type))
                    val next = current.claimed(3, "")
                    store.memory.replace(type, current, next)
                    store.save(
                        codec.snapshotOf(
                            model(3),
                            d,
                            Counter(),
                            1,
                            Scope.NONE,
                            0,
                            0,
                            appendId = "append-1",
                        ).copyWith(epoch = next.epoch),
                    )
                }
            }
            maintenance.maintain()
            // Neither b and c nor d, which a model of revision 2 would rewrite back to it.
            store.rewrites.assert().containsExactly("a")
            store.memory.load(d)!!.stateRevision.assert().isEqualTo(3)
            // The lease is released: the node of the claimed revision may rebuild the table at once.
            val lease = LeaseGroup.of(
                GROUP.service,
                "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/counter"
            )
            leases.acquire(lease, 0, "three", 1.hours).assert().isNotNull()
        }

    @Test
    fun `a rebuild should stop after the page in which its table's record went away`(): Unit = runBlocking {
        val store = RecordingStore()
        val maintenance = rebuildingAPageASnapshot(store)
        // No record claims the table at the run's revision any more.
        store.afterRewrite = { store.recordGone = true }
        maintenance.maintain()
        store.rewrites.assert().containsExactly("a")
    }

    @Test
    fun `a pending snapshot the log holds nothing of is left as it is`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val ghost = SnapshotRecord(type.ref("tenant", "ghost"), 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(ghost)
        val maintenance = maintenance(2, store)
        maintenance.prepareWithMembership()
        maintenance.maintain()
        store.load(ghost.ref).assert().isEqualTo(ghost)
        store.rebuilds.table(type)!!.rebuilding.assert().isTrue()
    }

    @Test
    fun `the runs go on after one fails, until the maintenance stops`(): Unit = runBlocking {
        val tables = AtomicInteger()
        val memory = InMemorySnapshotStore()
        val failing = object : SnapshotStore by memory {
            override val rebuilds = object : SnapshotRebuildStore by memory {
                override suspend fun table(type: AggregateType): SnapshotTable? {
                    tables.incrementAndGet()
                    error("The store is down.")
                }
            }
        }
        val maintenance = maintenance(
            1,
            failing,
            options = SnapshotOptions(maintenanceInterval = 10.milliseconds, leaseTtl = 1.hours, memberTtl = 1.hours),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            maintenance.start(scope)
            eventually { tables.get() >= 2 }
            maintenance.stopWithMembership()
            val stopped = tables.get()
            // stop() joins the maintenance loop before returning, so no further round can run after stop().
            scope.coroutineContext.job.children.forEach { it.join() }
            tables.get().assert().isEqualTo(stopped)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `stop joins an in-flight round and releases held rebuild leases immediately (#8326)`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        // Commit 3 aggregates with revision-1 snapshots, then raise to revision 2 with rebuildMaxPages = 1, pageSize = 1
        // so one maintain() round leaves the rebuild lease held across rounds.
        val refs = listOf("a", "b", "c").map { commit(it, 1) }
        val v1 = maintenance(1, store, node = "n-1")
        v1.membership.heartbeat()
        v1.prepareWithMembership()
        refs.forEach { v1.rebuildForTest(it) }
        v1.stop()

        val v2 = maintenance(
            2,
            store,
            node = "n-2",
            options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                leaseTtl = 2.hours,
                memberTtl = 2.hours,
                rebuildPageSize = 1,
                rebuildMaxPages = 1,
            ),
        )
        v2.prepareWithMembership()
        v2.maintain()
        val rebuildLease = LeaseGroup.of(
            GROUP.service,
            "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/${type.name}"
        )
        // Lease is held by n-2 while rebuild is in progress.
        leases.acquire(rebuildLease, 0, "n-3", 2.hours).assert().isNull()

        v2.stop()

        // stop() released the held rebuild lease immediately so n-3 can acquire without waiting for leaseTtl.
        leases.acquire(rebuildLease, 0, "n-3", 2.hours).assert().isNotNull()
    }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
    }
}
