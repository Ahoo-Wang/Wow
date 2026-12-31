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
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Nodes whose clocks differ commit to one aggregate, so a later commit's time is before the first one's (#11568): its
 * snapshot is written with both times as the log holds them, live, from the log and by a rebuild; the aggregate is
 * never parked, and its snapshot never taken for one of another history.
 */
class SnapshotClockSkewTest : SnapshotSubscriptionFixtures() {
    private val clock = AtomicLong()
    private val skewed = Kernel(log, codec, snapshots = store, clock = clock::get)
    private val ledger = InMemoryFailureLedger()

    private fun subscription() = SnapshotSubscription("shop", listOf(counter), store, skewed, log, codec)

    /** Starts a runtime that reads the log from its beginning for [subscription]. */
    private suspend fun start(subscription: SnapshotSubscription): SubscriptionRuntime = SubscriptionRuntime(
        testGroup("shop"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription.subscription),
        testOptions(),
        signals = signals,
    ).also {
        runtimes += it
        it.start(setOf(0))
    }

    /** Commits an addition to counter [id] at [time], as another node would: no view of it is recorded here. */
    private suspend fun commit(id: String, time: Long): EventStreamRecord {
        clock.set(time)
        val outcome = skewed.execute(counter, add(id, WaitPlan.COMMITTED))
        return (outcome as CommandOutcome.Committed).stream
    }

    /** The stored snapshot of [last]'s aggregate is the one after [last], of a history that began at [firstTime]. */
    private suspend fun assertStored(last: EventStreamRecord, firstTime: Long) {
        ledger.parked(SubscriptionId("shop", SystemSubscriptions.SNAPSHOT), last.ref).assert().isNull()
        val snapshot = store.load(last.ref)!!
        snapshot.version.assert().isEqualTo(last.version)
        snapshot.state.assert().isEqualTo("""{"total":${last.version}}""")
        snapshot.firstEventTime.assert().isEqualTo(firstTime)
        snapshot.lastEventTime.assert().isEqualTo(last.commitTime)
        skewed.snapshotMatches(snapshot, last).assert().isTrue()
    }

    @Test
    fun `skewed commits are snapshotted from their shared views, and complete their waits`(): Unit = runBlocking {
        // The store and the log of the subscription alone, apart from the loads and reads of the commands.
        val ownStore = RecordingStore(store)
        val ownLog = RecordingLog(log)
        val live = SnapshotSubscription("shop", listOf(counter), ownStore, skewed, ownLog, codec)
        val started = start(live)
        val executor = Executor(skewed, views = live.views)
        val coordinator = WaitCoordinator(executor, registry, started, signals, origin, WaitOptions())
        listOf(1_000L, 995L, 998L, 990L).forEachIndexed { index, time ->
            clock.set(time)
            coordinator.execute(counter, add("live")).hop.assert().isEqualTo(Hop.snapshot("shop"))
            val last = skewed.streamAt(ref("live"), index + 1)!!
            last.commitTime.assert().isEqualTo(time)
            assertStored(last, firstTime = 1_000L)
        }
        // Each is written from its view: the subscription loaded no snapshot and read no log.
        ownStore.loads.get().assert().isZero()
        ownLog.reads.assert().isEmpty()
    }

    @Test
    fun `skewed histories are snapshotted from the log, and a replay leaves their snapshots`(): Unit = runBlocking {
        commit("two", 1_000L)
        val two = commit("two", 995L)
        commit("three", 1_000L)
        commit("three", 995L)
        val three = commit("three", 998L)

        // The first run writes the snapshots, the second finds them written and matching the log.
        repeat(2) {
            val replaying = subscription()
            val started = start(replaying)
            eventually { listOf(two, three).all { started.hasHandled(SystemSubscriptions.SNAPSHOT, it) } }
            started.stop()
            assertStored(two, firstTime = 1_000L)
            assertStored(three, firstTime = 1_000L)
        }

        val rebuilt = RebuiltSnapshots(skewed, codec, log)
        listOf(two, three).forEach { last ->
            rebuilt.recordOf(counter, last.ref).assert().isEqualTo(store.load(last.ref))
        }
    }

    @Test
    fun `a stored snapshot goes on with commits before its first and last ones`(): Unit = runBlocking {
        commit("inc", 1_000L)
        val second = commit("inc", 1_005L)
        val before = start(subscription())
        eventually { before.hasHandled(SystemSubscriptions.SNAPSHOT, second) }
        before.stop()
        assertStored(second, firstTime = 1_000L)

        // A subscription that remembers nothing takes the first commit's time from the stored snapshot.
        val third = commit("inc", 995L)
        val next = subscription()
        val started = start(next)
        eventually { started.hasHandled(SystemSubscriptions.SNAPSHOT, third) }
        assertStored(third, firstTime = 1_000L)

        // Then from a skewed one.
        val fourth = commit("inc", 990L)
        eventually { started.hasHandled(SystemSubscriptions.SNAPSHOT, fourth) }
        assertStored(fourth, firstTime = 1_000L)
    }
}
