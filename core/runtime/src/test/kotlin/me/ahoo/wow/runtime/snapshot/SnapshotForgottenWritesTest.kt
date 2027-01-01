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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * #10968: what a snapshot subscription remembers of its store ends with any partition it stops, a write or a load
 * under way then included, since the store may have lost it; and a parked aggregate's retry, which no checkpoint
 * follows, is written whatever is remembered or stored, durably.
 */
class SnapshotForgottenWritesTest : SnapshotSubscriptionFixtures() {
    /** Records each call of the store, and holds the one [held] says until [gate] opens. */
    private class Calls(private val delegate: SnapshotStore = InMemorySnapshotStore()) : SnapshotStore by delegate {
        val calls = CopyOnWriteArrayList<String>()
        val entered = CompletableDeferred<Unit>()

        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        /** How many batches fail, each of their snapshots alone. */
        val refusing = AtomicInteger()

        private suspend fun called(call: String) {
            calls += call
            gate?.let {
                entered.complete(Unit)
                it.await()
            }
        }

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            called("save ${snapshot.version}")
            return delegate.save(snapshot)
        }

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
            called("saveAll ${snapshots.map { it.version }}")
            if (refusing.getAndUpdate { maxOf(it - 1, 0) } > 0) {
                return snapshots.map { SnapshotSaveOutcome.Failed(IllegalArgumentException("A value too long.")) }
            }
            return delegate.saveAll(snapshots)
        }

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = delegate.load(ref).also { called("load") }

        override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
            delegate.loadAll(refs).also { called("load") }
    }

    private val calls = Calls()
    private val written = SnapshotSubscription("shop", listOf(counter), calls, kernel, log, codec)

    /** Commits [versions] versions of counter `a`, the subscription [written] not reading them, and no view of them. */
    private suspend fun entries(versions: Int): List<SubscribedEntry> {
        repeat(versions) { (executor.execute(counter, command("a", Add())) as CommandOutcome.Committed) }
        return log.read(ref("a"), 1, versions).toList().map { written.subscription.decoder.decode(it, null, null) }
    }

    /** Runs [handling] while the store holds its call, and lets partition 7, of which it is not, stop meanwhile. */
    private suspend fun acrossAStop(stops: Boolean, handling: suspend () -> Unit) = coroutineScope {
        val gate = CompletableDeferred<Unit>().also { calls.gate = it }
        val running = async(Dispatchers.Default) { handling() }
        // A handling that calls the store for nothing ends the wait too: the calls asserted then tell it.
        running.invokeOnCompletion { calls.entered.complete(Unit) }
        // Certain, not a race: the store has the call, whose reply waits for the gate.
        calls.entered.await()
        if (stops) {
            written.subscription.stops!!.stopping(setOf(OTHER))
            written.subscription.stops!!.stopped(setOf(OTHER))
        }
        calls.gate = null
        gate.complete(Unit)
        running.await()
    }

    @Test
    fun `a write under way as another partition stops is not remembered`(): Unit = runBlocking {
        val first = entries(1).single()
        acrossAStop(stops = true) { written.subscription.handle(first) }
        calls.calls.assert().containsExactly("load", "saveAll [1]")
        // Not remembered: offered to the store again (refused, then loaded once to verify no same-version mismatch).
        written.subscription.handle(first)
        calls.calls.assert().containsExactly("load", "saveAll [1]", "saveAll [1]", "load")
    }

    @Test
    fun `control - a write no partition stopped across is remembered`(): Unit = runBlocking {
        val first = entries(1).single()
        acrossAStop(stops = false) { written.subscription.handle(first) }
        written.subscription.handle(first)
        calls.calls.assert().containsExactly("load", "saveAll [1]")
    }

    @Test
    fun `a load under way as another partition stops is not remembered`(): Unit = runBlocking {
        val (first, second) = entries(2)
        written.subscription.handle(second)
        // Forget version 2, so the entry before it asks the store what it holds.
        written.subscription.stops!!.stopped(setOf(OTHER))
        calls.calls.clear()
        acrossAStop(stops = true) { written.subscription.handle(first) }
        calls.calls.assert().containsExactly("load")
        written.subscription.handle(first)
        calls.calls.assert().containsExactly("load", "load")
        // Remembered now that nothing stopped.
        written.subscription.handle(first)
        calls.calls.assert().containsExactly("load", "load")
    }

    @Test
    fun `a parked entry's retry is written alone, whatever is remembered or stored`(): Unit = runBlocking {
        val (first, second) = entries(2)
        written.subscription.handle(first)
        calls.calls.clear()
        // The very version it wrote last: refused save loads once to verify the stored snapshot matches the log.
        written.subscription.handle(first.copy(retried = true))
        calls.calls.assert().containsExactly("save 1", "load")
        written.subscription.handle(second)
        calls.calls.clear()
        // One the store holds a later version than: read there, offered all the same, and read again once refused.
        written.subscription.handle(first.copy(retried = true))
        calls.calls.assert().containsExactly("load", "save 1", "load")
        calls.load(ref("a"))!!.version.assert().isEqualTo(2)
    }

    @Test
    fun `an operator's retry of a parked snapshot is a durable write, and a live entry's is not`(): Unit = runBlocking {
        val ledger = InMemoryFailureLedger()
        val runtime = SubscriptionRuntime(
            testGroup("shop"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(written.subscription),
            testOptions(maxAttempts = 1),
        ).also { runtimes += it }
        calls.refusing.set(1)
        runtime.start(setOf(0))
        entries(1)
        val subscription = written.subscription.name
        eventually { ledger.parked(SubscriptionId("shop", subscription), ref("a")) != null }
        calls.calls.filter { it.startsWith("save") }.assert().containsExactly("saveAll [1]")
        runtime.retry(subscription, ref("a")).assert().isEqualTo(RetryOutcome.RESOLVED)
        calls.calls.filter { it.startsWith("save") }.assert().containsExactly("saveAll [1]", "save 1")
        calls.load(ref("a"))!!.version.assert().isEqualTo(1)
        // The aggregate goes on as it did: its next entry in a batch.
        entries(1)
        eventually { calls.load(ref("a"))!!.version == 2 }
        calls.calls.filter { it.startsWith("save") }.assert().containsExactly("saveAll [1]", "save 1", "saveAll [2]")
    }

    private companion object {
        /** A partition none of the entries is of. */
        const val OTHER = 7
    }
}
