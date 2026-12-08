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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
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
import me.ahoo.wow.runtime.access.AccessSnapshots
import me.ahoo.wow.runtime.node.MaintainedSnapshots
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/**
 * A snapshot table claimed at another state revision while a node rewrites its snapshots at its own (#7366): a rebuild
 * request, a page of the access walk and a page of the in-place rebuild leave nothing at the older revision standing.
 */
class SnapshotClaimMovedTest {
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
    private val type = AggregateType(CONTEXT, "counter")

    /** [memory], recording the reads of its tables' records and the rewrites once they returned, in order. */
    private class HookedStore(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        val calls = CopyOnWriteArrayList<String>()

        /** What happens to the table once a snapshot is rewritten. */
        var afterRewrite: suspend (SnapshotRecord) -> Unit = {}

        /** What happens to the table before a mark of it at a revision. */
        var beforeMark: suspend (Int) -> Unit = {}

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun table(type: AggregateType): SnapshotTable? =
                memory.table(type).also { calls += "table" }

            override suspend fun rewrite(snapshot: SnapshotRecord): Boolean =
                memory.rewrite(snapshot).also {
                    afterRewrite(snapshot)
                    calls += "rewrite ${snapshot.ref.id}"
                }

            override suspend fun mark(
                type: AggregateType,
                revision: Int,
                rebuilding: Boolean?,
                backfilled: Boolean?,
            ): SnapshotTable? {
                beforeMark(revision)
                return memory.mark(type, revision, rebuilding, backfilled)
            }
        }
    }

    private fun maintenance(
        revision: Int,
        store: SnapshotStore,
        node: String = "node",
        options: SnapshotOptions = OPTIONS,
        rebuildLog: EventLog = log,
    ) = SnapshotMaintenance(
        CONTEXT,
        GROUP,
        node,
        listOf(model(revision)),
        SnapshotTargets.single(store),
        kernel,
        codec,
        rebuildLog,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
        options,
    )

    private suspend fun commit(id: String, amount: Int = 1): AggregateRef {
        val ref = type.ref("tenant", id)
        kernel.execute(model(1), Command("c-$id-$amount", "r-$id-$amount", ref, Add(amount)))
        return ref
    }

    /** A node of revision 3 claims the table and rebuilds it to the end: what a rewrite of this node's lands after. */
    private suspend fun claimedAndRebuiltAt3(store: HookedStore) {
        store.memory.claim(type, 3, SnapshotFill.SUBSCRIPTION)
        store.memory.mark(type, 3, rebuilding = false).assert().isNotNull()
    }

    /** The table claimed at 3 and rebuilding, with the snapshots of [ids] pending for that revision's rebuild. */
    private suspend fun handedTo3(store: HookedStore, vararg ids: String) {
        val table = store.memory.table(type)!!
        table.revision.assert().isEqualTo(3)
        table.rebuilding.assert().isTrue()
        store.memory.pending(type, 3, limit = 10).map { it.id }.assert().containsExactly(*ids)
    }

    /**
     * A node of [revision] rebuilds the table in place: the snapshots of [ids] are rewritten at it before the table is
     * marked rebuilt, however many runs that takes.
     */
    private suspend fun rebuiltBy(store: HookedStore, revision: Int, vararg ids: String) {
        val node = maintenance(revision, store, node = "node-$revision")
        node.prepare()
        repeat(RUNS) {
            node.maintain()
            if (!store.memory.table(type)!!.rebuilding) {
                ids.forEach { store.load(type.ref("tenant", it))!!.stateRevision.assert().isEqualTo(revision) }
                return
            }
        }
        error("The node of revision $revision did not rebuild the table in $RUNS runs.")
    }

    @Test
    fun `a rebuild request after the table was claimed at a higher revision should leave its snapshot to that revision`(): Unit =
        runBlocking {
            val store = HookedStore()
            val maintenance = maintenance(2, store)
            maintenance.prepare()
            val ref = commit("a", 3)
            // Since this node's last round, a node of revision 3 claimed the table and wrote a's snapshot at 3.
            store.memory.claim(type, 3, SnapshotFill.SUBSCRIPTION)
            store.save(codec.snapshotOf(model(3), ref, Counter(), 1, Scope.NONE, 0, 0)).assert().isTrue()
            maintenance.rebuild(ref)
            store.load(ref)!!.stateRevision.assert().isEqualTo(3)
            handedTo3(store, "a")
        }

    @Test
    fun `a rebuild request whose table is claimed and rebuilt at a higher revision during its replay should hand it back`(): Unit =
        runBlocking {
            val store = HookedStore()
            val ref = commit("a", 3)
            var raise = false
            // Between the request's read of the claim and its write, a node of revision 3 claims the table and ends its rebuild.
            val raising = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    log.read(ref, fromVersion, toVersion).onStart {
                        if (raise) {
                            raise = false
                            claimedAndRebuiltAt3(store)
                        }
                    }
            }
            val maintenance = maintenance(2, store, rebuildLog = raising)
            maintenance.prepare()
            val before = store.calls.size
            raise = true
            maintenance.rebuild(ref)
            // Its rewrite at 2 landed, and stays only as a snapshot pending for revision 3, whose rebuild runs again.
            store.load(ref)!!.stateRevision.assert().isEqualTo(2)
            handedTo3(store, "a")
            // The claim read before the write, and again once the write returned: a claim after that read scans after it.
            store.calls.drop(before).assert().containsExactly("table", "rewrite a", "table")
            // The newer revision's rebuild had ended: the repair's mark runs it again, and it rewrites a.
            rebuiltBy(store, 3, "a")
        }

    @Test
    fun `a page of the access walk should read the claim twice and hand its rewrites to a revision claimed during it`(): Unit =
        runBlocking {
            val store = HookedStore()
            val maintenance = maintenance(2, store)
            maintenance.prepare()
            val refs = listOf("a", "b", "c").map { commit(it) }
            val before = store.calls.size
            // After the page's first rewrite, a node of revision 3 claims the table and ends its rebuild.
            store.afterRewrite = { if (it.ref == refs.first()) claimedAndRebuiltAt3(store) }
            maintenance.page(type) { rebuild ->
                refs.forEach { ref ->
                    val streams = log.read(ref).toList()
                    rebuild(ref, streams, checkNotNull(kernel.replayed(model(2), ref, streams)))
                }
            }
            // One read for the page, before its first write, and one once its last returned: not one an aggregate.
            store.calls.drop(before).assert().containsExactly("table", "rewrite a", "rewrite b", "rewrite c", "table")
            refs.forEach { store.load(it)!!.stateRevision.assert().isEqualTo(2) }
            handedTo3(store, "a", "b", "c")
            rebuiltBy(store, 3, "a", "b", "c")
        }

    @Test
    fun `a node's access walk snapshots should rewrite a walk's page as one page, and one aggregate as a page of one`(): Unit =
        runBlocking {
            val store = HookedStore()
            val maintenance = maintenance(2, store)
            maintenance.prepare()
            val (a, b) = listOf("a", "b").map { commit(it) }
            suspend fun rewrite(into: AccessSnapshots, ref: AggregateRef) {
                val streams = log.read(ref).toList()
                into.rewrite(ref, streams, checkNotNull(kernel.replayed(model(2), ref, streams)))
            }
            val snapshots = MaintainedSnapshots(maintenance)
            val before = store.calls.size
            snapshots.page(type) { page -> listOf(a, b).forEach { rewrite(page, it) } }
            rewrite(snapshots, a)
            store.calls.drop(before).assert().containsExactly(
                "table",
                "rewrite a",
                "rewrite b",
                "table",
                "table",
                "rewrite a",
                "table",
            )
        }

    @Test
    fun `a page of the access walk over a type without snapshots should rewrite none`(): Unit = runBlocking {
        val store = HookedStore()
        val maintenance = maintenance(2, store)
        val other = AggregateType(CONTEXT, "other")
        val ref = commit("a")
        val streams = log.read(ref).toList()
        var walked = false
        maintenance.page(other) { rebuild ->
            rebuild(other.ref("tenant", "a"), streams, checkNotNull(kernel.replayed(model(2), ref, streams)))
            walked = true
        }
        walked.assert().isTrue()
        store.load(ref).assert().isNull()
        store.calls.assert().isEmpty()
    }

    @Test
    fun `a rebuild whose table is claimed and rebuilt at a higher revision during its page should hand the page back`(): Unit =
        runBlocking {
            val store = HookedStore()
            listOf("a", "b").forEach { id ->
                commit(id).also { store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0)) }
            }
            val options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                rebuildPageSize = 1,
                rebuildMaxPages = 10,
                leaseTtl = 2.hours,
                memberTtl = 2.hours,
            )
            val maintenance = maintenance(2, store, options = options)
            maintenance.prepare()
            // During its first page, a node of revision 3 claims the table and ends its rebuild.
            store.afterRewrite = { if (it.ref.id == "a") claimedAndRebuiltAt3(store) }
            maintenance.maintain()
            store.load(type.ref("tenant", "a"))!!.stateRevision.assert().isEqualTo(2)
            handedTo3(store, "a", "b")
            rebuiltBy(store, 3, "a", "b")
        }

    @Test
    fun `a rewrite behind the claimant's cursor should be rewritten by its scan before it marks the table rebuilt`(): Unit =
        runBlocking {
            val store = HookedStore()
            listOf("a", "b").forEach { id ->
                commit(id).also { store.save(codec.snapshotOf(model(1), it, Counter(), 1, Scope.NONE, 0, 0)) }
            }
            // The claimant rebuilds a page a snapshot, a page a run.
            val options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                rebuildPageSize = 1,
                rebuildMaxPages = 1,
                leaseTtl = 2.hours,
                memberTtl = 2.hours,
            )
            val three = maintenance(3, store, node = "node-3", options = options)
            var during: suspend () -> Unit = {}
            val claiming = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    log.read(ref, fromVersion, toVersion).onStart {
                        during().also { during = {} }
                    }
            }
            val two = maintenance(2, store, rebuildLog = claiming)
            two.prepare()
            val a = type.ref("tenant", "a")
            // Between this node's read of the claim and its write of a, the claimant claims and rewrites a.
            during = {
                three.prepare()
                three.maintain()
                store.load(a)!!.stateRevision.assert().isEqualTo(3)
            }
            two.rebuild(a)
            // a is back at 2, behind the claimant's cursor: its scan from the first finds it before it marks the table rebuilt.
            store.load(a)!!.stateRevision.assert().isEqualTo(2)
            repeat(RUNS) {
                if (!store.memory.table(type)!!.rebuilding) {
                    listOf("a", "b").forEach { id ->
                        store.load(type.ref("tenant", id))!!.stateRevision.assert().isEqualTo(3)
                    }
                    return@runBlocking
                }
                three.maintain()
            }
            error("The node of revision 3 did not rebuild the table in $RUNS runs.")
        }

    @Test
    fun `a repair whose mark finds the table claimed at yet another revision should leave it to that one's rebuild`(): Unit =
        runBlocking {
            val store = HookedStore()
            val ref = commit("a", 3)
            var raise = false
            val raising = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    log.read(ref, fromVersion, toVersion).onStart {
                        if (raise) {
                            raise = false
                            claimedAndRebuiltAt3(store)
                        }
                    }
            }
            val maintenance = maintenance(2, store, rebuildLog = raising)
            maintenance.prepare()
            // Between the second read, which finds the table at 3, and the repair's mark, a node of revision 4 claims it.
            store.beforeMark = { revision ->
                if (revision == 3) {
                    store.memory.claim(type, 4, SnapshotFill.SUBSCRIPTION)
                }
            }
            raise = true
            maintenance.rebuild(ref)
            // The mark at 3 matched nothing; the claim at 4 marked the table rebuilding itself, and a is pending for it.
            store.memory.table(type)!!.let {
                it.revision.assert().isEqualTo(4)
                it.rebuilding.assert().isTrue()
            }
            store.memory.pending(type, 4, limit = 10).assert().containsExactly(ref)
            store.beforeMark = {}
            rebuiltBy(store, 4, "a")
        }

    @Test
    fun `a repair whose mark finds the table claimed back at this node's revision should leave its snapshot as it is`(): Unit =
        runBlocking {
            val store = HookedStore()
            val ref = commit("a", 3)
            var raise = false
            val raising = object : EventLog by log {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    log.read(ref, fromVersion, toVersion).onStart {
                        if (raise) {
                            raise = false
                            claimedAndRebuiltAt3(store)
                        }
                    }
            }
            val maintenance = maintenance(2, store, rebuildLog = raising)
            maintenance.prepare()
            // Before the repair's mark, the last node of revision 3 is gone and the table is rolled back to 2.
            store.beforeMark = { revision ->
                if (revision == 3) {
                    store.memory.claim(type, 2, SnapshotFill.SUBSCRIPTION, lower = true)
                }
            }
            raise = true
            maintenance.rebuild(ref)
            // a is revision 2's replay, which the rollback's rebuild has no need to rewrite.
            store.load(ref)!!.stateRevision.assert().isEqualTo(2)
            store.memory.table(type)!!.revision.assert().isEqualTo(2)
            store.memory.pending(type, 2, limit = 10).assert().isEmpty()
        }

    @Test
    fun `a claim raised after a request's second read should find its snapshot pending, its rebuild rewriting it`(): Unit =
        runBlocking {
            val store = HookedStore()
            val two = maintenance(2, store)
            two.prepare()
            val ref = commit("a", 3)
            two.rebuild(ref)
            store.load(ref)!!.stateRevision.assert().isEqualTo(2)
            // A node of revision 3 claims the table after the request: its rebuild scans after its claim.
            val three = maintenance(3, store, node = "three")
            three.prepare()
            three.maintain()
            store.load(ref)!!.stateRevision.assert().isEqualTo(3)
            store.memory.table(type)!!.rebuilding.assert().isFalse()
        }

    @Test
    fun `a round's mark of another revision's table that matches nothing, claimed again since, records nothing`():
        Unit = runBlocking {
        val store = HookedStore()
        commit("a")
        val older = maintenance(1, store, "node-1")
        older.prepare()
        // A node of revision 2 claims the table and rebuilds it: a round of node-1 then marks it rebuilding again.
        maintenance(2, store, "node-2").prepare()
        store.memory.mark(type, 2, rebuilding = false).assert().isNotNull()
        // A node of revision 3 claims it between node-1's read of the table and its mark at 2.
        store.beforeMark = { revision -> if (revision == 2) store.memory.claim(type, 3, SnapshotFill.SUBSCRIPTION) }
        older.maintain()
        store.memory.table(type)!!.let {
            it.revision.assert().isEqualTo(3)
            it.rebuilding.assert().isTrue()
        }
        // The mark matched nothing: the round keeps the record its claim read.
        older.tables().getValue(SnapshotTargets.DEFAULT_STORE to type).let {
            it.revision.assert().isEqualTo(2)
            it.rebuilding.assert().isFalse()
        }
    }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")

        /** The runs a node is given to rebuild a table in these tests. */
        const val RUNS = 10
        val OPTIONS = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours)
    }
}
