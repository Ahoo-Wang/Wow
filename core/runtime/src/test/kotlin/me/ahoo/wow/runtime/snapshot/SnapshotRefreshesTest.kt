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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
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
import me.ahoo.wow.kernel.SnapshotMisfit
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.misfitOf
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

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

    /** A newer release's [Added] and [Counter], of the same state revision: each gained a field. */
    data class AddedWithBonus(val amount: Int, val bonus: Int = 0)

    /** A still later one's. */
    data class AddedWithTip(val amount: Int, val bonus: Int = 0, val tip: Int = 0)
    class CounterWithBonus {
        var total = 0
        var bonus = 0
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val written = CopyOnWriteArrayList<String>()
    private val refreshes = SnapshotRefreshes(CONTEXT, failureBackoff = Duration.ZERO)

    private val log = InMemoryEventLog(2)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val memory = InMemorySnapshotStore()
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
            true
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
        small.start(scope) { written.add(it.id) }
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
            written.add(it.id)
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
                else -> true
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
        refreshes.start(scope) { written.add(it.id) }
        eventually { written.size == 3 }
        written.assert().containsExactly("a", "b", "a")
        refreshes.stop()
    }

    @Test
    fun `one handed to the loop as it stops is taken when it is offered again`(): Unit = runBlocking {
        // On this one thread the loop waits after the yield, and the offer resumes it only once the stop has cancelled it.
        refreshes.start(this) { written.add(it.id) }
        yield()
        offer("a")
        refreshes.stop()
        written.assert().isEmpty()

        refreshes.start(this) { written.add(it.id) }
        offer("a", "last")
        eventually { "last" in written }
        written.assert().containsExactly("a", "last")
        refreshes.stop()
    }

    /** A store that is down fails up to a thousand of them, one after another. */
    @Test
    fun `the failures of one outage are warned of once, until a snapshot is written again`(): Unit = runBlocking {
        // The refreshes' own lines, and those of their loop's report.
        val logger = LoggerFactory.getLogger("me.ahoo.wow.runtime") as Logger
        val level = logger.level
        logger.level = Level.DEBUG
        val events = try {
            LoggedEvents(logger).use { logged ->
                refreshes.start(scope) {
                    written += it.id
                    when (it.id.substringBefore('-')) {
                        "down" -> throw StorageUnavailableException("The store is down.")
                        "cancelled" -> throw CancellationException("A call gave up.")
                        "unreplayable" -> throw UnreplayableHistoryException(it, IllegalStateException("No event."))
                        "good" -> true
                        // Left as it is: nothing was written, so the outage may go on.
                        else -> false
                    }
                }
                offer("unreplayable", "down-1", "down-2", "cancelled", "left", "down-3", "good-1", "down-4", "good-2")
                eventually { logged.events.count { it.level == Level.INFO && "works again" in it.formattedMessage } == 2 }
                logged.events.filter { it.level.isGreaterOrEqual(Level.DEBUG) }
            }
        } finally {
            logger.level = level
        }
        events.map { it.level to Regex("t/([\\w-]+)").find(it.formattedMessage)?.groupValues?.get(1) }.assert()
            .containsExactly(
                // One aggregate's own data is no outage: the next failure is still the first of one.
                Level.DEBUG to "unreplayable",
                Level.WARN to "down-1",
                Level.DEBUG to "down-2",
                Level.DEBUG to "cancelled",
                Level.DEBUG to "down-3",
                Level.INFO to null,
                Level.WARN to "down-4",
                Level.INFO to null,
            )
    }

    @Test
    fun `the next one waits after a failure alone`() = runTest {
        val waiting = SnapshotRefreshes(CONTEXT, failureBackoff = 5.seconds)
        val taken = ArrayList<Pair<String, Long>>()
        waiting.start(backgroundScope) {
            taken += it.id to currentTime
            when (it.id) {
                "down" -> throw StorageUnavailableException("The store is down.")
                "unreplayable" -> throw UnreplayableHistoryException(it, IllegalStateException("No such event."))
                else -> it.id != "left"
            }
        }
        listOf("good", "left", "unreplayable", "down", "next", "last").forEach { waiting.offer(TYPE.ref("t", it)) }
        advanceTimeBy(1.hours)
        taken.assert().containsExactly(
            "good" to 0L,
            "left" to 0L,
            "unreplayable" to 0L,
            "down" to 0L,
            "next" to 5_000L,
            "last" to 5_000L,
        )
        SnapshotRefreshes.DEFAULT_FAILURE_BACKOFF.assert().isEqualTo(1.seconds)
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
        targets: SnapshotTargets = SnapshotTargets.single(store),
        model: AggregateModel<*> = model(revision),
    ) =
        snapshotMaintenanceWithMembership(
            CONTEXT,
            GROUP,
            node,
            listOf(model),
            targets,
            kernel,
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
            SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
            gate = gate,
            refreshes = refreshes,
        )

    /**
     * [commits] of 1, three by default, and [stored], the snapshot of the one at version [at], the second by default:
     * the third's is still to be written, say.
     */
    private suspend fun stored(
        commits: Int = 3,
        at: Int = 2,
        stored: (SnapshotRecord) -> SnapshotRecord,
    ): AggregateRef {
        val ref = TYPE.ref("t", "o-1")
        repeat(commits) { index ->
            val committed = kernel.execute(model(1), Command("c-$index", "r-$index", ref, Add(1)))
                as CommandOutcome.Committed
            if (committed.stream.version == at) {
                val snapshot = codec.snapshotOf(
                    model(1),
                    ref,
                    committed.state as Counter,
                    at,
                    committed.stream.scope,
                    committed.first!!.eventTime,
                    committed.stream.commitTime,
                    appendId = committed.stream.appendId,
                )
                memory.save(stored(snapshot)).written.assert().isTrue()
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
        val maintenance = maintenance().apply { prepareWithMembership() }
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
        val maintenance = maintenance().apply { prepareWithMembership() }
        maintenance.start(scope)
        refreshes.offer(AggregateType(CONTEXT, "other").ref("t", "o-1"))
        refreshes.offer(ref)
        eventually { memory.load(ref)!!.version == 3 }
        maintenance.stopWithMembership()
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
        val maintenance = maintenance(gate = held).apply { prepareWithMembership() }
        maintenance.start(scope)
        refreshes.offer(ref)
        started.await()
        maintenance.stopWithMembership()
        cancelled.isCompleted.assert().isTrue()
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
    }

    @Test
    fun `a snapshot no rewrite helps is left as it is`(): Unit = runBlocking {
        val maintenance = maintenance().apply { prepareWithMembership() }
        maintenance.refresh(TYPE.ref("t", "without-one"))
        val ref = stored { it }
        val fitting = memory.load(ref)!!
        listOf(
            fitting,
            fitting.copyWith(stateRevision = 2),
            fitting.copyWith(schemaFingerprint = "${fitting.schemaFingerprint} without *"),
        ).forEach { stored ->
            val current = checkNotNull(memory.load(ref))
            memory.rewrite(stored.copyWith(epoch = current.epoch), current.tag).assert().isTrue()
            maintenance.refresh(ref)
            val expected = if (stored.incomplete) {
                stored.copyWith(epoch = current.epoch, staleVersion = stored.version)
            } else {
                stored.copyWith(epoch = current.epoch)
            }
            memory.load(ref).assert().isEqualTo(expected)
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

            override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
                if (before != null && after.marks > before.marks) marks.incrementAndGet()
                return memory.replace(type, before, after)
            }
        }
        maintenance(revision = 2, node = "newer").prepareWithMembership()
        val older = maintenance(revision = 1, store = marked, node = "older").apply { prepareWithMembership() }
        older.tables().values.single().revision.assert().isEqualTo(2)
        older.refresh(ref)
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
        marks.get().assert().isZero()
        replays.assert().isEmpty()
    }

    @Test
    fun `a removed table or an unknown one takes no rewrite`(): Unit =
        runBlocking {
            val ref = ofAnotherSchema()
            val removed = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun table(type: AggregateType): SnapshotTable? =
                    memory.table(type)?.copyWith(removed = true)
            }
            // Not prepared: this node has not entered membership or claimed the table yet.
            maintenance().refresh(ref)
            maintenance(store = removed).apply { prepareWithMembership() }.refresh(ref)
            memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
            replays.assert().isEmpty()
        }

    @Test
    fun `a gate that refuses leaves the snapshot for the next load`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepareWithMembership() }
        val full = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T =
                throw StorageUnavailableException("The query bulkhead is full.")
        }
        assertThrows<StorageUnavailableException> { maintenance.refresh(model(1), ref, codec, full) }
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
        maintenance.refresh(ref)
        memory.load(ref)!!.version.assert().isEqualTo(3)
    }

    /** Tried again by nobody: the next load offers it again, as long as it replays the log. */
    @Test
    fun `while the log store's writes are pressed no snapshot is read or replayed`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepareWithMembership() }
        var pressed = true
        val gate = object : ReplayGate by this@SnapshotRefreshesTest.gate {
            override fun pressed(type: AggregateType): Boolean = pressed.also { type.assert().isEqualTo(TYPE) }
        }
        maintenance.refresh(model(1), ref, codec, gate).assert().isFalse()
        replays.assert().isEmpty()
        memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER)
        pressed = false
        maintenance.refresh(model(1), ref, codec, gate).assert().isTrue()
        memory.load(ref)!!.version.assert().isEqualTo(3)
    }

    /** What the replay's gate lends is the log store's: a snapshot store slow to write does not keep it. */
    @Test
    fun `the snapshot is written once the replay has left its gate`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        var replaying = false
        val gate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
                replaying = true
                return read().also { replaying = false }
            }
        }
        val writes = ArrayList<Boolean>()
        val store = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
            override val rebuilds: SnapshotRebuildStore get() = this

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                writes += replaying
                return memory.rewrite(snapshot, before)
            }
        }
        maintenance(
            store = store
        ).apply { prepareWithMembership() }.refresh(model(1), ref, codec, gate).assert().isTrue()
        writes.assert().containsExactly(false)
    }

    /** The type's own store, [memory] by default, with [copy] as the one its queries read. */
    private fun copiedTo(copy: SnapshotStore, own: SnapshotStore = memory) = SnapshotTargets(
        "own",
        mapOf("own" to own, "copy" to copy),
        mapOf(TYPE to SnapshotPlacement("own", "copy")),
    )

    /** A load looks at the type's own store alone: rewritten first, it would hide a copy that was not. */
    @Test
    fun `a copy that is not written leaves the type's own snapshot for the next load to offer again`(): Unit =
        runBlocking {
            val ref = ofAnotherSchema()
            val copied = InMemorySnapshotStore().apply { save(memory.load(ref)!!) }
            var down = true
            val copy = object : SnapshotStore by copied, SnapshotRebuildStore by copied {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                    if (down) throw StorageUnavailableException("The copy's store is down.")
                    return copied.rewrite(snapshot, before)
                }
            }
            val maintenance = maintenance(targets = copiedTo(copy)).apply { prepareWithMembership() }
            assertThrows<StorageUnavailableException> { maintenance.refresh(ref) }
            listOf(memory, copied).forEach { it.load(ref)!!.schemaFingerprint.assert().isEqualTo(OTHER) }

            down = false
            maintenance.refresh(ref).assert().isTrue()
            val rewritten = memory.load(ref)!!
            rewritten.schemaFingerprint.assert().isEqualTo(codec.stateSchemaFingerprint(model(1)))
            rewritten.version.assert().isEqualTo(3)
            copied.load(ref).assert().isEqualTo(rewritten)
            // One replay each time, whatever the number of stores.
            replays.assert().containsExactly(ref, ref)
        }

    @Test
    fun `a snapshot of a later commit, written while the log was replayed, stays`(): Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepareWithMembership() }
        val later = memory.load(ref)!!.copyWith(version = 4, state = """{"total":4}""")
        val gate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T =
                read().also { memory.save(later).written.assert().isTrue() }
        }
        maintenance.refresh(model(1), ref, codec, gate)
        memory.load(ref).assert().isEqualTo(later)
    }

    private val newer: AggregateModel<CounterWithBonus> = aggregate<CounterWithBonus>(CONTEXT, TYPE.name) {
        stateRevision(1)
        initial { CounterWithBonus() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(AddedWithBonus(body.amount, bonus = 5)) }
        evolve<AddedWithBonus>("shop.counter.Added") {
            total += it.amount
            bonus += it.bonus
        }
    }

    /** One commit of 1 more by the [newer] release, and its snapshot: complete, and of another schema than [model]'s. */
    private suspend fun ofNewer(ref: AggregateRef = TYPE.ref("t", "o-1")): SnapshotRecord {
        val request = "r-${requests++}"
        kernel.execute(newer, Command("c-$request", request, ref, Add(1))) as CommandOutcome.Committed
        val complete = RebuiltSnapshots(kernel, codec, log).recordOf(newer, ref)!!
        complete.incomplete.assert().isFalse()
        codec.misfitOf(model(1), complete).assert().isEqualTo(SnapshotMisfit.SCHEMA)
        return complete
    }

    private var requests = 0

    /** What this node's replay of the same log is marked with, by the names its own classes have. */
    private val ownMark = "${codec.stateSchemaFingerprint(model(1))} without Added:${Added::class.java.name}.bonus"

    private suspend fun InMemorySnapshotStore.leftPending(ref: AggregateRef): Boolean {
        val table = table(TYPE)!!
        return table.rebuilding && ref in pending(TYPE, epoch = table.epoch, limit = 10).map { it.ref }
    }

    /** Its queries would lose what the newer node wrote, after each load here, until that node corrects it again. */
    @Test
    fun `an older node that leaves a field of the events out writes over no complete snapshot of the version`(): Unit =
        runBlocking {
            val complete = ofNewer()
            memory.save(complete).written.assert().isTrue()
            val maintenance = maintenance().apply { prepareWithMembership() }
            memory.table(TYPE)!!.let { if (it.rebuilding) memory.replace(TYPE, it, it.finished()) }

            maintenance.refresh(complete.ref).assert().isFalse()

            // Replayed, for only that tells the replay is incomplete, and then dropped.
            replays.assert().containsExactly(complete.ref)
            memory.load(complete.ref).assert().isEqualTo(complete)
            memory.table(TYPE)!!.rebuilding.assert().isFalse()
        }

    @Test
    fun `a complete snapshot a newer node writes while an older one replays the log stays`(): Unit = runBlocking {
        val complete = ofNewer()
        memory.save(complete.copyWith(schemaFingerprint = LACKING)).written.assert().isTrue()
        val maintenance = maintenance().apply { prepareWithMembership() }
        val gate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T = read().also {
                val cur = checkNotNull(memory.load(complete.ref))
                memory.rewrite(complete.copyWith(epoch = cur.epoch), cur.tag).assert().isTrue()
            }
        }
        maintenance.refresh(model(1), complete.ref, codec, gate).assert().isFalse()
        memory.load(complete.ref).assert().isEqualTo(complete)
    }

    @Test
    fun `an older node that leaves a field out writes over a complete snapshot behind the log, and leaves it pending`() {
        runBlocking {
            val behind = ofNewer()
            memory.save(behind).written.assert().isTrue()
            ofNewer()
            maintenance().apply { prepareWithMembership() }.refresh(behind.ref).assert().isTrue()
            val rewritten = memory.load(behind.ref)!!
            rewritten.version.assert().isEqualTo(2)
            rewritten.schemaFingerprint.assert().isEqualTo(ownMark)
            memory.leftPending(behind.ref).assert().isTrue()
        }
    }

    /** The own snapshot is of a third release, which left the field out too; the newer node corrected the copy since. */
    @Test
    fun `an incomplete snapshot is written again with this node's own mark, and its complete copy stays`(): Unit =
        runBlocking {
            val complete = ofNewer()
            val ref = complete.ref
            memory.save(complete.copyWith(schemaFingerprint = LACKING)).written.assert().isTrue()
            val copied = InMemorySnapshotStore().apply { save(complete).written.assert().isTrue() }
            val maintenance = maintenance(targets = copiedTo(copied)).apply { prepareWithMembership() }

            maintenance.refresh(ref).assert().isTrue()

            memory.load(ref)!!.schemaFingerprint.assert().isEqualTo(ownMark)
            codec.misfitOf(model(1), memory.load(ref)!!).assert().isNull()
            memory.leftPending(ref).assert().isTrue()
            copied.load(ref).assert().isEqualTo(complete)
            // It fits now, so a later load on this node goes on from it.
            maintenance.refresh(ref).assert().isFalse()
            replays.assert().containsExactly(ref)
        }

    /** One commit of the latest release: [model]'s replay lacks its bonus and its tip, [newer]'s its tip alone. */
    private suspend fun ofLatest(): SnapshotRecord {
        val latest = aggregate<CounterWithBonus>(CONTEXT, TYPE.name) {
            stateRevision(1)
            initial { CounterWithBonus() }
            decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(AddedWithTip(body.amount, bonus = 5, tip = 2)) }
            evolve<AddedWithTip>("shop.counter.Added") {
                total += it.amount
                bonus += it.bonus + it.tip
            }
        }
        val ref = TYPE.ref("t", "o-1")
        kernel.execute(latest, Command("c-1", "r-1", ref, Add(1))) as CommandOutcome.Committed
        return RebuiltSnapshots(kernel, codec, log).recordOf(latest, ref)!!
    }

    /** This snapshot as a node of another state schema writes it, whose [event] class lacks [fields]. */
    private fun SnapshotRecord.lacking(event: Class<*>, vararg fields: String): SnapshotRecord =
        copyWith(schemaFingerprint = fields.joinToString(prefix = "$OTHER without ") { "Added:${event.name}.$it" })

    @Test
    fun `a snapshot that lacks fewer fields than an older node's replay stays, in the copy too`(): Unit = runBlocking {
        // Written by the newer release: the class it reads the event into is the one this node has, with more fields.
        val better = ofLatest().lacking(Added::class.java, "tip")
        memory.save(better).written.assert().isTrue()
        maintenance().apply { prepareWithMembership() }.refresh(better.ref).assert().isFalse()
        memory.load(better.ref).assert().isEqualTo(better.copyWith(staleVersion = better.version))

        val copied = InMemorySnapshotStore().apply { save(better).written.assert().isTrue() }
        val cur = checkNotNull(memory.load(better.ref))
        memory.rewrite(
            better.copyWith(schemaFingerprint = "$LACKING, Added:com.old.pkg.Added.tip"),
            cur.tag,
        ).assert().isTrue()
        maintenance(targets = copiedTo(copied)).apply { prepareWithMembership() }.refresh(better.ref).assert().isTrue()
        memory.load(better.ref)!!.schemaFingerprint.assert()
            .isEqualTo("$ownMark, Added:${Added::class.java.name}.tip")
        copied.load(better.ref).assert().isEqualTo(better.copyWith(staleVersion = better.version))
    }

    @Test
    fun `a snapshot that lacks more fields than a node's replay is written again, and stays pending`(): Unit =
        runBlocking {
            val worse = ofLatest().lacking(AddedWithBonus::class.java, "bonus", "tip")
            memory.save(worse).written.assert().isTrue()
            val maintenance = maintenance(model = newer).apply { prepareWithMembership() }
            maintenance.refresh(newer, worse.ref, codec, gate).assert().isTrue()
            val schema = codec.stateSchemaFingerprint(newer)
            memory.load(worse.ref)!!.schemaFingerprint.assert()
                .isEqualTo("$schema without Added:${AddedWithBonus::class.java.name}.tip")
            memory.leftPending(worse.ref).assert().isTrue()
        }

    /** What this node cannot read of the copy, a load answers as none: a newer node wrote it, or a backfill is to. */
    @Test
    fun `a copy an older node reads none of is not written without the field`(): Unit = runBlocking {
        val complete = ofNewer()
        memory.save(complete.copyWith(schemaFingerprint = LACKING)).written.assert().isTrue()
        val copied = InMemorySnapshotStore().apply { save(complete).written.assert().isTrue() }
        val copy = object : SnapshotStore by copied {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? = null
        }
        maintenance(targets = copiedTo(copy)).apply { prepareWithMembership() }.refresh(complete.ref).assert().isTrue()
        memory.load(complete.ref)!!.schemaFingerprint.assert().isEqualTo(ownMark)
        copied.load(complete.ref).assert().isEqualTo(complete)
    }

    /** A log restored to an earlier point: an ahead snapshot is marked stale once without replaying, for rebuild. */
    @Test
    fun `a snapshot past the end of its log is marked stale once without replaying`(): Unit = runBlocking {
        val ref = stored { it.copyWith(schemaFingerprint = OTHER, version = 9) }
        val beyond = memory.load(ref)!!
        val markStaleCalls = AtomicInteger()
        val markTableCalls = AtomicInteger()
        val tracked = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
            override val rebuilds: SnapshotRebuildStore get() = this

            override suspend fun markStale(ref: AggregateRef): Boolean {
                markStaleCalls.incrementAndGet()
                return memory.markStale(ref)
            }

            override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
                if (before != null && after.marks > before.marks) markTableCalls.incrementAndGet()
                return memory.replace(type, before, after)
            }
        }
        val maintenance = maintenance(store = tracked).apply { prepareWithMembership() }
        // First refresh marks row stale and table rebuilding without replaying.
        maintenance.refresh(ref).assert().isTrue()
        replays.assert().isEmpty()
        markStaleCalls.get().assert().isEqualTo(1)
        markTableCalls.get().assert().isEqualTo(1)
        memory.load(ref).assert().isEqualTo(beyond.copyWith(staleVersion = 9))
        memory.table(TYPE)!!.rebuilding.assert().isTrue()

        // Second refresh sees row is already stale: no-op, no extra markStale or markTable calls.
        maintenance.refresh(ref).assert().isFalse()
        replays.assert().isEmpty()
        markStaleCalls.get().assert().isEqualTo(1)
        markTableCalls.get().assert().isEqualTo(1)

        // Ahead snapshot over an empty log: also marked stale once without deleting or lowering it.
        val none = TYPE.ref("t", "o-2")
        val ofNoLog = beyond.copyWith(ref = none).also { memory.save(it) }
        maintenance.refresh(none).assert().isTrue()
        replays.assert().isEmpty()
        memory.load(none).assert().isEqualTo(ofNoLog.copyWith(staleVersion = 9))
        maintenance.refresh(none).assert().isFalse()
    }

    @Test
    fun `a refresh whose table moved to a higher revision during replay does not overwrite the higher-epoch row`():
        Unit = runBlocking {
        val ref = ofAnotherSchema()
        val maintenance = maintenance().apply { prepareWithMembership() }
        val gate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T = read().also {
                val cur = checkNotNull(memory.table(TYPE))
                val higher = cur.claimed(2, "")
                memory.replace(TYPE, cur, higher).assert().isTrue()
                val row = checkNotNull(memory.load(ref))
                memory.rewrite(row.copyWith(stateRevision = 2, epoch = higher.epoch), row.tag).assert().isTrue()
            }
        }
        maintenance.refresh(model(1), ref, codec, gate).assert().isFalse()
        memory.load(ref)!!.stateRevision.assert().isEqualTo(2)
    }

    private companion object {
        const val CONTEXT = "shop"
        const val OTHER = "0123456789abcdef"

        /** The mark of a node of another state schema that leaves the field out as well. */
        const val LACKING = "$OTHER without Added:com.old.pkg.Added.bonus"
        val TYPE = AggregateType(CONTEXT, "counter")
        val GROUP = LeaseGroup.of("shop-service", CONTEXT)
    }
}
