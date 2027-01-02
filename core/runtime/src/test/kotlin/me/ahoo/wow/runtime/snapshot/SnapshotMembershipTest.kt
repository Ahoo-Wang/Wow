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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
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
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A node's state revision membership means that it is alive and working (#7430): it is heartbeated on a timer of its
 * own from when the node is ready to join ([ModelMembership.enter]) until it stops, so a maintenance round longer
 * than the membership's TTL, a single store call in it included, does not let a node of another revision find none of
 * its revision left and roll the table back. A node on standby has its prepare's one heartbeat only.
 */
@OptIn(ExperimentalCoroutinesApi::class) // The lease store's clock is the test scheduler's virtual time.
class SnapshotMembershipTest {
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

    /** [memory], running [duringRewrite] once a snapshot is rewritten, before the rewrite returns. */
    private class HookedStore(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        var duringRewrite: suspend (SnapshotRecord) -> Unit = {}

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
                memory.rewrite(snapshot, before).also { duringRewrite(snapshot) }
        }
    }

    /** A lease store on the test's virtual time, so the memberships expire as the test's delays pass. */
    private fun TestScope.leases(): LeaseStore = InMemoryLeaseStore(clockOf { testScheduler.currentTime })

    /** [leases], whose heartbeats of a revision membership run [during] before they are written, counting them. */
    private class HookedLeases(private val leases: LeaseStore) : LeaseStore by leases {
        val heartbeats = AtomicInteger()
        var during: suspend (Int) -> Unit = {}

        override suspend fun heartbeat(
            service: String,
            node: String,
            address: String,
            ttl: Duration,
            groups: Set<String>,
            membership: String,
        ): Member {
            during(heartbeats.incrementAndGet())
            return leases.heartbeat(service, node, address, ttl, groups, membership)
        }
    }

    private suspend fun LeaseStore.membersOf(revision: Int): List<Member> {
        val target = ModelMembership.groupOf(type, revision, "")
        return members(GROUP.service, "${GROUP.name}#model").filter { target in it.groups }
    }

    private fun TestScope.maintenance(revision: Int, store: SnapshotStore, node: String, leases: LeaseStore) =
        snapshotMaintenanceWithMembership(
            CONTEXT,
            GROUP,
            node,
            listOf(model(revision)),
            SnapshotTargets.single(store),
            kernel,
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
            // The default TTLs and interval.
            SnapshotOptions(),
            time = testScheduler.timeSource,
        )

    /** Commits [ids] at revision 1 and stores their snapshots at revision 1. */
    private suspend fun storedAt1(store: SnapshotStore, ids: List<String>): List<AggregateRef> = ids.map { id ->
        val ref = type.ref("tenant", id)
        kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(1)))
        store.save(codec.snapshotOf(model(1), ref, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
        ref
    }

    @Test
    fun `the only node of a raised revision stays its member through a store call longer than the membership's TTL`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = HookedStore()
            val refs = storedAt1(store, listOf("a0", "a1", "a2"))
            val older = maintenance(1, store, "node-1", leases)
            val raised = maintenance(2, store, "node-2", leases)
            older.prepareWithMembership()
            raised.prepareWithMembership()
            older.enterMembership(backgroundScope)
            raised.enterMembership(backgroundScope)
            store.memory.table(type)!!.let {
                it.revision.assert().isEqualTo(2)
                it.rebuilding.assert().isTrue()
            }
            // node-2's round rewrites the snapshots at revision 2; its first rewrite does not return before the
            // membership's TTL has passed, and node-1's round runs meanwhile, as it does every interval.
            var duringTheCall: SnapshotTable? = null
            store.duringRewrite = { snapshot ->
                if (snapshot.stateRevision == 2 && duringTheCall == null) {
                    delay(SnapshotOptions.DEFAULT_TTL + SnapshotOptions.DEFAULT_MAINTENANCE_INTERVAL)
                    older.maintain()
                    duringTheCall = store.memory.table(type)
                }
            }
            raised.maintain()
            // node-1 found node-2 still a member: no rollback to revision 1 while node-2 rebuilds.
            duringTheCall!!.revision.assert().isEqualTo(2)
            // Its rebuild lease, of the same TTL, expired in that call: the run stopped after its page, the table
            // still claimed at 2; once node-1 drains, node-2's next round seals the rebuild there.
            store.memory.table(type)!!.revision.assert().isEqualTo(2)
            older.stopWithMembership()
            raised.maintain()
            store.memory.table(type)!!.let {
                it.revision.assert().isEqualTo(2)
                it.rebuilding.assert().isFalse()
            }
            refs.forEach { store.load(it)!!.stateRevision.assert().isEqualTo(2) }
            raised.stopWithMembership()
        }

    @Test
    fun `a node that stops leaves its revision at once, and no heartbeat makes it a member again`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = HookedStore()
            storedAt1(store, listOf("b0"))
            val older = maintenance(1, store, "node-1", leases)
            val raised = maintenance(2, store, "node-2", leases)
            older.prepareWithMembership()
            raised.prepareWithMembership()
            older.enterMembership(backgroundScope)
            raised.enterMembership(backgroundScope)
            raised.stopWithMembership()
            // Heartbeats would have come every third of the TTL: past one, node-2 is still no member.
            delay(SnapshotOptions.DEFAULT_TTL / 2)
            older.maintain()
            store.memory.table(type)!!.revision.assert().isEqualTo(1)
            older.stopWithMembership()
        }

    @Test
    fun `a node on standby, prepared and not entered, is rolled back once the membership's TTL has passed`() =
        runTest(timeout = 1.minutes) {
            val leases = leases()
            val store = HookedStore()
            storedAt1(store, listOf("c0"))
            val older = maintenance(1, store, "node-1", leases)
            val standby = maintenance(2, store, "node-2", leases)
            older.prepareWithMembership()
            older.enterMembership(backgroundScope)
            standby.prepareWithMembership()
            store.memory.table(type)!!.revision.assert().isEqualTo(2)
            // Within the TTL of its prepare's heartbeat, node-2 is a member still.
            delay(SnapshotOptions.DEFAULT_TTL / 2)
            older.maintain()
            store.memory.table(type)!!.revision.assert().isEqualTo(2)
            delay(SnapshotOptions.DEFAULT_TTL)
            older.maintain()
            store.memory.table(type)!!.revision.assert().isEqualTo(1)
            older.stopWithMembership()
            standby.stopWithMembership()
        }

    @Test
    fun `a heartbeat that fails is logged, and the next one keeps the membership`() = runTest(timeout = 1.minutes) {
        val leases = HookedLeases(leases())
        val store = HookedStore()
        storedAt1(store, listOf("d0"))
        val raised = maintenance(2, store, "node-2", leases)
        raised.prepareWithMembership()
        // The prepare's and the enter's heartbeats pass; the timer's first one fails, its second one is written.
        leases.during = { if (it == 3) error("The lease store is down.") }
        raised.enterMembership(backgroundScope)
        delay(SnapshotOptions.DEFAULT_TTL + SnapshotOptions.DEFAULT_MAINTENANCE_INTERVAL)
        leases.heartbeats.get().assert().isGreaterThanOrEqualTo(5)
        leases.membersOf(2).map { it.node }.assert().containsExactly("node-2")
        raised.stopWithMembership()
        leases.membersOf(2).assert().isEmpty()
    }

    @Test
    fun `a stop ends a heartbeat under way before it leaves, so none is written after the leave`() =
        runTest(timeout = 1.minutes) {
            val leases = HookedLeases(leases())
            val store = HookedStore()
            storedAt1(store, listOf("e0"))
            val raised = maintenance(2, store, "node-2", leases)
            raised.prepareWithMembership()
            // The timer's first heartbeat waits on a store that does not answer until the stop has left.
            val answered = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            leases.during = {
                if (it == 3) {
                    waiting.complete(Unit)
                    answered.await()
                }
            }
            raised.enterMembership(backgroundScope)
            waiting.await()
            raised.stopWithMembership()
            answered.complete(Unit)
            delay(SnapshotOptions.DEFAULT_TTL / 2)
            leases.heartbeats.get().assert().isEqualTo(3)
            leases.membersOf(2).assert().isEmpty()
        }

    @Test
    fun `a slow snapshot membership heartbeat past two thirds of TTL still heartbeats before expiry`() =
        runTest(timeout = 1.minutes) {
            // #8140: a 22 s heartbeat on a 30 s TTL leaves 8 s; next heartbeat must start from the previous call's
            // start (immediate at t=22 s), not 10 s after return (t=32 s, past the 30 s expiry).
            val backing = leases()
            var slowOnce = true
            val slowLeases = object : LeaseStore by backing {
                override suspend fun heartbeat(
                    service: String,
                    node: String,
                    address: String,
                    ttl: Duration,
                    groups: Set<String>,
                    membership: String,
                ): Member {
                    val member = backing.heartbeat(service, node, address, ttl, groups, membership)
                    if (slowOnce) {
                        slowOnce = false
                        delay(22.seconds)
                    }
                    return member
                }
            }
            val store = HookedStore()
            storedAt1(store, listOf("f0"))
            val raised = maintenance(2, store, "node-2", slowLeases)
            raised.enterMembership(backgroundScope)
            // Advance past the initial 30 s expiry (already at t=22 s after enter returned; +9 s reaches t=31 s).
            delay(9.seconds)
            slowLeases.membersOf(2).map { it.node }.assert().containsExactly("node-2")
            raised.stopWithMembership()
        }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
    }
}
