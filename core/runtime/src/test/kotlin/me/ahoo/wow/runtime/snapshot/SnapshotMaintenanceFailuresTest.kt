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
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.health.failingLoopNames
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * A run of the snapshot maintenance of which a part fails: the other tables are claimed, rebuilt and marked backfilled
 * all the same, the run fails naming the part, and the loop that runs it names itself in the node's `loops` health.
 */
class SnapshotMaintenanceFailuresTest {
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

    private val log = InMemoryEventLog(PARTITIONS)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val checkpoints = InMemoryCheckpointStore()
    private val type = AggregateType(CONTEXT, "counter")
    private val fatals = NodeFatals("node-1")
    private val scope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + fatals.contextOf(Component.NODE, "background")
    )

    @AfterEach
    fun stop() = scope.cancel()

    /** [memory], whose tables' records cannot be read while [down], its snapshots as ever. */
    private class FlakyTables(private val memory: InMemorySnapshotStore = InMemorySnapshotStore()) :
        SnapshotStore by memory {
        @Volatile
        var down = false

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun table(type: AggregateType): SnapshotTable? {
                if (down) throw StorageUnavailableException("The table's record cannot be read.")
                return memory.table(type)
            }
        }
    }

    private val failing = FlakyTables()
    private val healthy = InMemorySnapshotStore()

    /** The type's own table in the store that fails, met first, and its copy in the healthy one. */
    private val both =
        SnapshotTargets("a", linkedMapOf("a" to failing, "b" to healthy), fallback = SnapshotPlacement("a", copy = "b"))

    private fun maintenance(
        targets: SnapshotTargets,
        progressLog: EventLog = log,
        interval: Duration = 1.hours,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node",
        listOf(model(2)),
        targets,
        kernel,
        codec,
        log,
        InMemoryLeaseStore(),
        listOf(LogProgress(GROUP, progressLog, checkpoints, InMemoryFailureLedger())),
        SnapshotOptions(maintenanceInterval = interval, leaseTtl = 2.hours, memberTtl = 2.hours),
    )

    /** Commits one event of each of [ids], whose snapshots at the revision before this node's are in [stores]. */
    private suspend fun committed(vararg ids: String, stores: List<SnapshotStore> = emptyList()): List<AggregateRef> =
        ids.map { id ->
            val ref = type.ref("tenant", id)
            kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(1)))
            stores.forEach {
                it.save(codec.snapshotOf(model(1), ref, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
            }
            ref
        }

    /** The subscription that fills [store]'s tables, past every entry of the log. */
    private suspend fun caughtUp(targets: SnapshotTargets, store: String) =
        (0 until PARTITIONS).forEach { partition ->
            val at = Checkpoint.of(targets.subscriptionOf(store), partition, log.head(partition) ?: 0L)
            checkpoints.saveAll(CheckpointGroup.of(GROUP), listOf(at))
        }

    @Test
    fun `a table that fails should leave the one after it claimed, rebuilt and marked backfilled`(): Unit = runBlocking {
        val refs = committed("one", "two", "three", stores = listOf(failing, healthy))
        val maintenance = maintenance(both)
        maintenance.prepareWithMembership()
        healthy.table(type)!!.let {
            it.revision.assert().isEqualTo(2)
            it.rebuilding.assert().isTrue()
            it.backfilled.assert().isFalse()
        }
        failing.down = true

        val first = assertThrows<RoundFailure> { maintenance.maintain() }

        first.message.assert().contains("counter in a").doesNotContain("in b").endsWith("failed")
        first.cause.assert().isInstanceOf(StorageUnavailableException::class.java)
        refs.forEach { healthy.load(it)!!.stateRevision.assert().isEqualTo(2) }
        refs.forEach { failing.load(it)!!.stateRevision.assert().isEqualTo(1) }

        // Checked against the heads of the run before, which that run read though a table of it failed.
        caughtUp(both, "b")
        assertThrows<RoundFailure> { maintenance.maintain() }
        healthy.table(type)!!.let {
            it.rebuilding.assert().isFalse()
            it.backfilled.assert().isTrue()
        }

        failing.down = false
        repeat(2) { maintenance.maintain() }
        refs.forEach { failing.load(it)!!.stateRevision.assert().isEqualTo(2) }
        failing.rebuilds.table(type)!!.rebuilding.assert().isFalse()
    }

    @Test
    fun `heads that cannot be read should leave a table checked against the last ones read`(): Unit = runBlocking {
        val down = AtomicBoolean()
        val heads = object : EventLog by log {
            override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> {
                if (down.get()) throw StorageUnavailableException("The heads cannot be read.")
                return log.heads(partitions)
            }
        }
        val single = SnapshotTargets.single(healthy)
        committed("one", stores = listOf(healthy))
        val maintenance = maintenance(single, progressLog = heads)
        maintenance.prepareWithMembership()
        maintenance.maintain()

        down.set(true)
        val failure = assertThrows<RoundFailure> { maintenance.maintain() }
        failure.message.assert().isEqualTo("the log's heads failed")
        healthy.table(type)!!.backfilled.assert().isFalse()

        // Two runs after the heads were read last, neither of which could read them again.
        caughtUp(single, SnapshotTargets.DEFAULT_STORE)
        assertThrows<RoundFailure> { maintenance.maintain() }
        healthy.table(type)!!.backfilled.assert().isTrue()

        // Every table caught up: no head is read any more, so none fails.
        maintenance.maintain()
    }

    @Test
    fun `runs of which a table keeps failing should be named, until none does`(): Unit = runBlocking {
        val maintenance = maintenance(both, interval = 10.milliseconds)
        maintenance.prepareWithMembership()
        failing.down = true
        maintenance.start(scope)

        eventually { fatals.failingLoopNames() == listOf("node/background/snapshot maintenance of $CONTEXT") }
        fatals.failingLoops.single().failing!!.error.assert()
            .isEqualTo(StorageUnavailableException::class.java.name)

        failing.down = false
        eventually { fatals.failingLoops.isEmpty() }
        maintenance.stopWithMembership()
    }

    @Test
    fun `refreshes that keep failing should be named, until one writes its snapshot or they stop`(): Unit = runBlocking {
        val refreshes = SnapshotRefreshes(CONTEXT, failureBackoff = 1.milliseconds)
        val down = AtomicBoolean(true)
        val ref = type.ref("tenant", "one")
        val left = type.ref("tenant", "left")
        val named = listOf("node/background/snapshot refreshes of $CONTEXT")
        refreshes.start(scope) {
            if (down.get() && it == ref) throw StorageUnavailableException("The snapshots cannot be written.")
            it == ref
        }
        eventually {
            refreshes.offer(ref)
            fatals.failingLoopNames() == named
        }
        fatals.failingLoops.single().onDemand.assert().isTrue()
        // One left as it is wrote nothing, so it does not show that the store takes a snapshot again.
        repeat(3) { refreshes.offer(left) }
        fatals.failingLoopNames().assert().isEqualTo(named)

        down.set(false)
        eventually {
            refreshes.offer(ref)
            fatals.failingLoops.isEmpty()
        }

        down.set(true)
        eventually {
            refreshes.offer(ref)
            fatals.failingLoopNames() == named
        }
        refreshes.stop()
        eventually { fatals.failingLoops.isEmpty() }
    }

    private companion object {
        const val CONTEXT = "shop"
        const val PARTITIONS = 2
        val GROUP = LeaseGroup.of("service", "shop")
    }
}
