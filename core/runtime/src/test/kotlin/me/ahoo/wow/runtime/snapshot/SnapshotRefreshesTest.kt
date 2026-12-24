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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

/**
 * The snapshots written again since a load replayed the log past them (#10332): the queue the kernel offers them to,
 * and which of them a node rewrites.
 */
class SnapshotRefreshesTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)
    class Counter {
        var total = 0
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val written = CopyOnWriteArrayList<String>()
    private val refreshes = SnapshotRefreshes(CONTEXT)

    private val log = InMemoryEventLog(2)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val memory = InMemorySnapshotStore()
    private val fallbacks = AtomicInteger()
    private val replays = CopyOnWriteArrayList<AggregateRef>()
    private val gate = object : ReplayGate {
        override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
            replays += ref
            return read()
        }
    }

    @AfterEach
    fun stop() = scope.cancel()

    private fun offer(vararg ids: String) = ids.forEach { refreshes.offer(TYPE.ref("t", it)) }

    @Test
    fun `an aggregate waiting or being written is taken once, and again once it ended`(): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        refreshes.start(scope) {
            written += it.id
            release.await()
        }
        offer("a")
        eventually { written.size == 1 }
        // One is being written, the other waits.
        offer("a", "b", "b", "a")
        release.complete(Unit)
        eventually { written.size == 2 }
        // Taken in order, so whatever was taken twice would stand before the last one.
        offer("last")
        eventually { "last" in written }
        written.assert().containsExactly("a", "b", "last")
        eventually {
            offer("a")
            written.last() == "a"
        }
    }

    @Test
    fun `one that finds no room is dropped at once, and taken when it is offered again`(): Unit = runBlocking {
        val small = SnapshotRefreshes(CONTEXT, capacity = 1)
        listOf("a", "dropped").forEach { small.offer(TYPE.ref("t", it)) }
        small.start(scope) { written += it.id }
        eventually { written.size == 1 }
        small.offer(TYPE.ref("t", "last"))
        eventually { written.size == 2 }
        written.assert().containsExactly("a", "last")
        small.offer(TYPE.ref("t", "dropped"))
        eventually { written.last() == "dropped" }
        small.stop()
    }

    @Test
    fun `they are written one at a time`(): Unit = runBlocking {
        val running = AtomicInteger()
        val most = AtomicInteger()
        refreshes.start(scope) {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            repeat(10) { yield() }
            running.decrementAndGet()
            written += it.id
        }
        repeat(50) { offer("a-$it") }
        eventually { written.size == 50 }
        most.get().assert().isEqualTo(1)
    }

    /** What escapes a round ends its loop, and with it the node's liveness: a failure of one aggregate does not. */
    @Test
    fun `a refresh that fails or is cancelled from within leaves the others written`(): Unit = runBlocking {
        refreshes.start(scope) {
            written += it.id
            when (it.id) {
                "down" -> throw StorageUnavailableException("The store is down.")
                "cancelled" -> throw CancellationException("A call gave up.")
                "unreplayable" -> throw UnreplayableHistoryException(it, IllegalStateException("No such event."))
            }
        }
        offer("down", "cancelled", "unreplayable", "good")
        eventually { "good" in written }
        written.assert().containsExactly("down", "cancelled", "unreplayable", "good")
        written.clear()
        offer("down", "last")
        eventually { "last" in written }
        written.assert().containsExactly("down", "last")
    }

    @Test
    fun `a stop cancels the one running, and a node started again goes on with what waits`(): Unit = runBlocking {
        refreshes.stop()
        val cancelled = AtomicInteger()
        refreshes.start(scope) {
            try {
                written += it.id
                awaitCancellation()
            } finally {
                cancelled.incrementAndGet()
            }
        }
        offer("a")
        eventually { written.size == 1 }
        offer("b")
        refreshes.stop()
        cancelled.get().assert().isEqualTo(1)
        written.assert().containsExactly("a")
        // Offered while nothing runs: a node back on standby still reads states.
        offer("a")
        refreshes.start(scope) { written += it.id }
        eventually { written.size == 3 }
        written.assert().containsExactly("a", "b", "a")
        refreshes.stop()
    }

    @Test
    fun `one handed to the loop as it stops is taken when it is offered again`(): Unit = runBlocking {
        // On this one thread the loop waits after the yield, and the offer resumes it only once the stop has cancelled it.
        refreshes.start(this) { written += it.id }
        yield()
        offer("a")
        refreshes.stop()
        written.assert().isEmpty()

        refreshes.start(this) { written += it.id }
        offer("a", "last")
        eventually { "last" in written }
        written.assert().containsExactly("a", "last")
        refreshes.stop()
    }

    private fun model(revision: Int): AggregateModel<Counter> = aggregate<Counter>(CONTEXT, TYPE.name) {
        stateRevision(revision)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private fun maintenance(
        revision: Int = 1,
        store: SnapshotStore = memory,
        node: String = "node",
        gate: ReplayGate = this.gate,
    ) =
        SnapshotMaintenance(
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
            SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
            observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.StoreFellBack) fallbacks.incrementAndGet()
                }
            },
            gate = gate,
            refreshes = refreshes,
        )

    /** Three commits of 1, and [stored], the snapshot of the second: the third's is still to be written, say. */
    private suspend fun stored(stored: (SnapshotRecord) -> SnapshotRecord): AggregateRef {
        val ref = TYPE.ref("t", "o-1")
        repeat(3) { index ->
            val committed = kernel.execute(model(1), Command("c-$index", "r-$index", ref, Add(1)))
                as CommandOutcome.Committed
            if (committed.stream.version == 2) {
                val snapshot = codec.snapshotOf(
                    model(1),
                    ref,
                    committed.state as Counter,
                    2,
                    committed.stream.scope,
                    committed.first!!.eventTime,
                    committed.stream.commitTime,
                )
                memory.save(stored(snapshot)).assert().isTrue()
            }
        }
        return ref
    }

    private suspend fun ofAnotherSchema() = stored { it.copyWith(schemaFingerprint = OTHER) }

    private suspend fun SnapshotMaintenance.refresh(ref: AggregateRef, revision: Int = 1) =
        refresh(model(revision), ref, codec, gate)

    @Test
    fun `a snapshot of another schema is written again at the log's head, under the gate`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepare() }
        maintenance.refresh(ref)
        val rewritten = memory.load(ref)!!
        rewritten.schemaFingerprint.assert().isEqualTo(codec.stateSchemaFingerprint(model(1)))
        rewritten.version.assert().isEqualTo(3)
        rewritten.state.assert().contains("\"total\":3")
        // It fits now, so whoever offers it again has nothing replayed.
        maintenance.refresh(ref)
        replays.assert().containsExactly(ref)
    }

    @Test
    fun `a maintenance writes what the kernel offers from its start to its stop`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepare() }
        maintenance.start(scope)
        refreshes.offer(AggregateType(CONTEXT, "other").ref("t", "o-1"))
        refreshes.offer(ref)
        eventually { memory.load(ref)!!.version == 3 }
        maintenance.stop()
        replays.assert().containsExactly(ref)
    }

    @Test
    fun `a maintenance that stops cancels the refresh running`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val held = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T = try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val maintenance = maintenance(gate = held).apply { prepare() }
        maintenance.start(scope)
        refreshes.offer(ref)
        started.await()
        maintenance.stop()
        cancelled.isCompleted.assert().isTrue()
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
    }

    @Test
    fun `a snapshot no rewrite helps is left as it is`(): Unit = runBlocking {
        val maintenance = maintenance().apply { prepare() }
        maintenance.refresh(TYPE.ref("t", "without-one"))
        val ref = stored { it }
        val fitting = memory.load(ref)!!
        listOf(
            fitting,
            fitting.copyWith(stateRevision = 2),
            fitting.copyWith(schemaFingerprint = "${fitting.schemaFingerprint} without *"),
        ).forEach { stored ->
            memory.rewrite(stored).assert().isTrue()
            maintenance.refresh(ref)
            memory.load(ref).assert().isEqualTo(stored)
        }
        replays.assert().isEmpty()
    }

    /** Its rebuild writes that revision's snapshots; a rewrite here would mark the table rebuilding on every load. */
    @Test
    fun `a table claimed at another revision is left to it, with no mark of any kind`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val marks = AtomicInteger()
        val marked = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
            override val rebuilds: SnapshotRebuildStore get() = this

            override suspend fun markStale(ref: AggregateRef): Boolean {
                marks.incrementAndGet()
                return memory.markStale(ref)
            }

            override suspend fun mark(
                type: AggregateType,
                revision: Int,
                rebuilding: Boolean?,
                backfilled: Boolean?,
            ): SnapshotTable? {
                marks.incrementAndGet()
                return memory.mark(type, revision, rebuilding, backfilled)
            }
        }
        maintenance(revision = 2, node = "newer").prepare()
        val older = maintenance(revision = 1, store = marked, node = "older").apply { prepare() }
        older.tables().values.single().revision.assert().isEqualTo(2)
        older.refresh(ref)
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
        marks.get().assert().isZero()
        replays.assert().isEmpty()
    }

    @Test
    fun `a removed table, an unknown one and a store without a rebuild control plane take no rewrite`(): Unit =
        runBlocking {
            val ref = ofAnotherSchema()
            val removed = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun claim(
                    type: AggregateType,
                    revision: Int,
                    fill: SnapshotFill,
                    lower: Boolean,
                ): SnapshotTable = memory.claim(type, revision, fill, lower)
                    .let { SnapshotTable.of(it.revision, it.rebuilding, it.backfilled, it.fill, removed = true) }
            }
            val plain = object : SnapshotStore by memory {
                override val rebuilds: SnapshotRebuildStore? = null
            }
            // Not prepared: this node has not read the table's record yet.
            maintenance().refresh(ref)
            maintenance(store = removed).apply { prepare() }.refresh(ref)
            val withoutControlPlane = maintenance(store = plain).apply { prepare() }
            val counted = fallbacks.get()
            withoutControlPlane.refresh(ref)
            // Told once when the node prepares, not for each load.
            fallbacks.get().assert().isEqualTo(counted)
            memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
            replays.assert().isEmpty()
        }

    @Test
    fun `a gate that refuses leaves the snapshot for the next load`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepare() }
        val full = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T =
                throw StorageUnavailableException("The query bulkhead is full.")
        }
        assertThrows<StorageUnavailableException> { maintenance.refresh(model(1), ref, codec, full) }
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
        maintenance.refresh(ref)
        memory.load(ref)!!.version.assert().isEqualTo(3)
    }

    private companion object {
        const val CONTEXT = "shop"
        const val OTHER = "0123456789abcdef"
        val TYPE = AggregateType(CONTEXT, "counter")
        val GROUP = LeaseGroup.of("shop-service", CONTEXT)
    }
}
