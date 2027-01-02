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
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/**
 * A snapshot table claimed at another state revision/epoch while a node rewrites its snapshots at its own (#7366):
 * tag-CAS rewrites and whole-record table CAS ensure a moved claim leaves nothing of an older claim standing.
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

    private class HookedStore(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        val calls = CopyOnWriteArrayList<String>()
        var afterRewrite: suspend (SnapshotRecord) -> Unit = {}

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun table(type: AggregateType): SnapshotTable? =
                memory.table(type).also { calls += "table" }

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
                memory.rewrite(snapshot, before).also {
                    afterRewrite(snapshot)
                    calls += "rewrite ${snapshot.ref.id}"
                }
        }
    }

    private fun maintenance(
        revision: Int,
        store: SnapshotStore,
        node: String = "node",
        options: SnapshotOptions = OPTIONS,
        rebuildLog: EventLog = log,
    ) = snapshotMaintenanceWithMembership(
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

    private suspend fun claimAt(store: HookedStore, revision: Int, finished: Boolean = false): SnapshotTable {
        val current = store.memory.table(type)
        val claimed = if (current == null) {
            store.memory.prepare(type)
            SnapshotTable.of(revision, rebuilding = false, backfilled = false, fill = SnapshotFill.SUBSCRIPTION).also {
                store.memory.replace(type, null, it).assert().isTrue()
            }
        } else if (current.revision == revision) {
            current
        } else {
            current.claimed(revision, "").also {
                store.memory.replace(type, current, it).assert().isTrue()
            }
        }
        if (finished && claimed.rebuilding) {
            val done = claimed.finished()
            store.memory.replace(type, claimed, done).assert().isTrue()
            return done
        }
        return claimed
    }

    private suspend fun rebuiltBy(store: HookedStore, revision: Int, vararg ids: String) {
        val node = maintenance(revision, store, node = "node-$revision")
        node.membership.heartbeat()
        node.prepareWithMembership()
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
    fun `a rebuild request after the table was claimed at a higher revision should leave its snapshot to that revision`():
        Unit = runBlocking {
        val store = HookedStore()
        val maintenance = maintenance(2, store)
        maintenance.membership.heartbeat()
        maintenance.prepareWithMembership()
        val ref = commit("a", 3)
        val table3 = claimAt(store, 3)
        store.save(
            codec.snapshotOf(
                model(3),
                ref,
                Counter(),
                1,
                Scope.NONE,
                0,
                0,
                appendId = "append-1",
            ).copyWith(epoch = table3.epoch),
        )
            .written.assert().isTrue()
        maintenance.rebuildForTest(ref)
        store.load(ref)!!.stateRevision.assert().isEqualTo(3)
        store.memory.table(type)!!.rebuilding.assert().isTrue()
        store.memory.pending(type, table3.epoch, limit = 10).map { it.ref }.assert().containsExactly(ref)
    }

    @Test
    fun `a rebuild request whose table is claimed at a higher revision during its replay leaves it pending for the higher claim`():
        Unit = runBlocking {
        val store = HookedStore()
        val ref = commit("a", 3)
        var raise = false
        val raising = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                log.read(ref, fromVersion, toVersion).onStart {
                    if (raise) {
                        raise = false
                        claimAt(store, 3, finished = true)
                    }
                }
        }
        val maintenance = maintenance(2, store, rebuildLog = raising)
        maintenance.membership.heartbeat()
        maintenance.prepareWithMembership()
        raise = true
        maintenance.rebuildForTest(ref)
        // The older node saved a missing row at its epoch (1) after revision 3 finished, so epoch 1 < 2 is pending
        // and revision 3's table is marked rebuilding via SnapshotTableMarks / markTable.
        val table3 = store.memory.table(type)!!
        table3.revision.assert().isEqualTo(3)
        store.memory.pending(type, table3.epoch, limit = 10).map { it.ref }.assert().containsExactly(ref)
        // Revision 2 drains and revision 3 re-marks and rebuilds a cleanly once maintenance runs.
        maintenance.stopWithMembership()
        SnapshotTableMarks.markTable(store.memory, type, table3)
        rebuiltBy(store, 3, "a")
    }

    @Test
    fun `a rebuild whose table is claimed at a higher revision during its page stops and leaves remaining rows to the higher claim`():
        Unit = runBlocking {
        val store = HookedStore()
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
            memberTtl = 2.hours,
        )
        val maintenance = maintenance(2, store, options = options)
        maintenance.membership.heartbeat()
        maintenance.prepareWithMembership()
        // During its first page, a node of revision 3 claims the table.
        store.afterRewrite = { if (it.ref.id == "a") claimAt(store, 3) }
        maintenance.maintain()
        val table3 = store.memory.table(type)!!
        table3.revision.assert().isEqualTo(3)
        table3.rebuilding.assert().isTrue()
        store.memory.pending(type, table3.epoch, limit = 10).map { it.ref.id }.assert().containsExactly("a", "b")
        maintenance.stopWithMembership()
        rebuiltBy(store, 3, "a", "b")
    }

    @Test
    fun `a tag-CAS rewrite rejects a stale tag when a higher-epoch claim rewrote the row during replay`():
        Unit = runBlocking {
        val store = HookedStore()
        val a = commit("a")
        store.save(
            codec.snapshotOf(model(1), a, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"),
        ).written.assert().isTrue()
        val three = maintenance(3, store, node = "node-3")
        three.membership.heartbeat()
        var during: suspend () -> Unit = {}
        val claiming = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                log.read(ref, fromVersion, toVersion).onStart {
                    during().also { during = {} }
                }
        }
        val two = maintenance(2, store, rebuildLog = claiming)
        two.membership.heartbeat()
        two.prepareWithMembership()
        // Between node-2 reading stored (rev 1, epoch 0) and rewriting, node-3 claims and rewrites a to rev 3!
        during = {
            three.prepareWithMembership()
            three.maintain()
            store.load(a)!!.stateRevision.assert().isEqualTo(3)
        }
        two.rebuildForTest(a)
        // Tag-CAS rejected node-2's stale rewrite: rev 3 stayed untouched, and once node-2 drains rev 3 seals cleanly.
        store.load(a)!!.stateRevision.assert().isEqualTo(3)
        two.stopWithMembership()
        three.maintain()
        store.memory.table(type)!!.rebuilding.assert().isFalse()
    }

    @Test
    fun `a claim raised after a rebuild request should find its snapshot pending and rewrite it`(): Unit = runBlocking {
        val store = HookedStore()
        val two = maintenance(2, store)
        two.membership.heartbeat()
        two.prepareWithMembership()
        val ref = commit("a", 3)
        two.rebuildForTest(ref)
        store.load(ref)!!.stateRevision.assert().isEqualTo(2)
        val three = maintenance(3, store, node = "three")
        two.stopWithMembership()
        three.membership.heartbeat()
        three.prepareWithMembership()
        three.maintain()
        store.load(ref)!!.stateRevision.assert().isEqualTo(3)
        store.memory.table(type)!!.rebuilding.assert().isFalse()
    }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val RUNS = 10
        val OPTIONS = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours)
    }
}
