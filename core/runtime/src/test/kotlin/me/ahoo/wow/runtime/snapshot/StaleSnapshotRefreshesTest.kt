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
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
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
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Immediate refresh and rebuild behavior for diverged, undecodable, ahead, and log-gapped snapshots in
 * [SnapshotRefreshes] and [SnapshotRebuildLoop].
 */
class StaleSnapshotRefreshesTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)
    class Counter {
        var total = 0
    }

    /** A state whose serialized value fails validation on decode: replaying produces an equally undecodable text. */
    class UnreadableAfterReplay {
        var value: Int = 0
            set(v) {
                require(v <= 0) { "rejected on decode" }
                field = v
            }
    }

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

    private val counterModel: AggregateModel<Counter> = aggregate<Counter>(CONTEXT, TYPE.name) {
        stateRevision(1)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val badModel: AggregateModel<UnreadableAfterReplay> =
        aggregate<UnreadableAfterReplay>(CONTEXT, "unreadable") {
            initial { UnreadableAfterReplay() }
            decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
            evolve<Added> {
                val field = UnreadableAfterReplay::class.java.getDeclaredField("value")
                field.isAccessible = true
                field.setInt(this, field.getInt(this) + it.amount)
            }
        }
    private val badRef = badModel.type.ref("t", "bad-1")

    private fun maintenance(
        store: SnapshotStore = memory,
        targets: SnapshotTargets = SnapshotTargets.single(store),
        model: AggregateModel<*> = counterModel,
        log: EventLog = this.log,
        skips: Map<String, MaintenanceSkips> = emptyMap(),
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node",
        listOf(model),
        targets,
        if (log === this.log) kernel else Kernel(log, codec),
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        gate = gate,
        skips = skips,
        refreshes = refreshes,
    )

    private fun copiedTo(copy: SnapshotStore, own: SnapshotStore = memory) = SnapshotTargets(
        "own",
        mapOf("own" to own, "copy" to copy),
        mapOf(TYPE to SnapshotPlacement("own", "copy")),
    )

    private suspend fun stored(
        commits: Int = 3,
        at: Int = 2,
        change: (SnapshotRecord) -> SnapshotRecord,
    ): AggregateRef {
        val ref = TYPE.ref("t", "o-1")
        repeat(commits) { index ->
            val committed = kernel.execute(counterModel, Command("c-$index", "r-$index", ref, Add(1)))
                as CommandOutcome.Committed
            if (committed.stream.version == at) {
                val snapshot = codec.snapshotOf(
                    counterModel,
                    ref,
                    committed.state as Counter,
                    at,
                    committed.stream.scope,
                    committed.first!!.eventTime,
                    committed.stream.commitTime,
                    appendId = committed.stream.appendId,
                )
                memory.save(change(snapshot)).written.assert().isTrue()
            }
        }
        return ref
    }

    private suspend fun SnapshotMaintenance.refresh(ref: AggregateRef) = refresh(counterModel, ref, codec, gate)

    /** [delegate], counting the reads of an aggregate's streams asked of it. */
    private class CountedLog(private val delegate: EventLog) : EventLog by delegate {
        val reads = AtomicInteger()

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            reads.incrementAndGet()
            return delegate.read(ref, fromVersion, toVersion)
        }
    }

    /** Ends the rebuild of the table's first claim, so that only a mark has it rebuilding again. */
    private suspend fun SnapshotRebuildStore.seal() {
        val table = checkNotNull(table(TYPE))
        if (table.rebuilding) replace(TYPE, table, table.finished()).assert().isTrue()
    }

    /** One replay to move it back and one to confirm it: neither a replay each round nor an entry for an operator. */
    @Test
    fun `the rebuild moves a snapshot past the end of its log back, confirms it, and replays it no more`(): Unit =
        runBlocking {
            val ref = stored { it.copyWith(version = 9) }
            val counted = CountedLog(log)
            val ledger = InMemoryFailureLedger()
            val skips = MaintenanceSkips(CONTEXT, Work.SNAPSHOT_REWRITE, { SkipLedger(ledger, 2) })
            val maintenance = maintenance(log = counted, skips = mapOf(SnapshotTargets.DEFAULT_STORE to skips))
                .apply { prepareWithMembership() }
            maintenance.refresh(ref).assert().isTrue()
            memory.load(ref)!!.staleVersion.assert().isEqualTo(9)
            memory.table(TYPE)!!.rebuilding.assert().isTrue()

            counted.reads.set(0)
            maintenance.maintain()
            counted.reads.get().assert().isEqualTo(2)
            memory.table(TYPE)!!.rebuilding.assert().isFalse()
            repeat(2) { maintenance.maintain() }
            counted.reads.get().assert().isEqualTo(2)

            val repaired = checkNotNull(memory.load(ref))
            repaired.version.assert().isEqualTo(3)
            repaired.staleVersion.assert().isNull()
            repaired.state.assert().contains("\"total\":3")
            ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).assert().isEmpty()

            // It goes with its log now: the loads that offered it have nothing marked or replayed again.
            maintenance.refresh(ref).assert().isFalse()
            memory.table(TYPE)!!.rebuilding.assert().isFalse()
        }

    @Test
    fun `without a skip ledger the rebuild moves a snapshot past the end of its log back too`(): Unit = runBlocking {
        val ref = stored { it.copyWith(version = 9) }
        val counted = CountedLog(log)
        val maintenance = maintenance(log = counted).apply { prepareWithMembership() }
        maintenance.refresh(ref).assert().isTrue()

        counted.reads.set(0)
        repeat(3) { maintenance.maintain() }

        counted.reads.get().assert().isEqualTo(2)
        memory.table(TYPE)!!.rebuilding.assert().isFalse()
        memory.load(ref)!!.let {
            it.version.assert().isEqualTo(3)
            it.staleVersion.assert().isNull()
        }
    }

    /** A gap is the log's own damage, which no rebuild mends: the snapshot is not ahead of a log that goes on past it. */
    @Test
    fun `a snapshot at a version its log lost is neither marked nor written`(): Unit = runBlocking {
        val ref = stored(commits = 4, at = 3) { it }
        val gapped = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                log.read(ref, fromVersion, toVersion).filter { it.version != 3 }
        }
        val maintenance = maintenance(log = gapped).apply { prepareWithMembership() }
        memory.seal()
        val row = memory.load(ref)
        val table = memory.table(TYPE)

        assertThrows<UnreplayableHistoryException> { maintenance.refresh(ref) }

        memory.load(ref).assert().isEqualTo(row)
        memory.table(TYPE).assert().isEqualTo(table)
    }

    /** [memory], whose first mark of a table fails, counting those that did not, and the rows marked stale. */
    private class FailingMark(private val memory: InMemorySnapshotStore) :
        SnapshotStore by memory,
        SnapshotRebuildStore by memory {
        override val rebuilds: SnapshotRebuildStore get() = this
        val staleMarks = AtomicInteger()
        val tableMarks = AtomicInteger()
        private var fails = true

        override suspend fun markStale(ref: AggregateRef): Boolean {
            staleMarks.incrementAndGet()
            return memory.markStale(ref)
        }

        override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
            if (before != null && after.marks > before.marks) {
                if (fails) {
                    fails = false
                    throw StorageUnavailableException("The store went down between the two marks.")
                }
                tableMarks.incrementAndGet()
            }
            return memory.replace(type, before, after)
        }
    }

    /** Refreshed until the table marks of [stores] stood, each of which fails its first: every row was marked once. */
    private suspend fun assertMarkedOnce(
        ref: AggregateRef,
        maintenance: SnapshotMaintenance,
        stores: List<FailingMark>,
    ) {
        stores.forEach { it.seal() }
        repeat(stores.size) {
            assertThrows<StorageUnavailableException> { maintenance.refresh(ref) }
        }
        maintenance.refresh(ref).assert().isTrue()
        stores.forEach { store ->
            store.load(ref)!!.staleVersion.assert().isEqualTo(9)
            store.table(TYPE)!!.rebuilding.assert().isTrue()
        }
        maintenance.refresh(ref).assert().isFalse()
        stores.forEach { store ->
            store.staleMarks.get().assert().isEqualTo(1)
            store.tableMarks.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `a table mark that fails after the row's is made by the next refresh, which marks no row again`(): Unit =
        runBlocking {
            val ref = stored { it.copyWith(version = 9) }
            val store = FailingMark(memory)
            assertMarkedOnce(ref, maintenance(store = store).apply { prepareWithMembership() }, listOf(store))
        }

    @Test
    fun `a copy's table mark that fails after its row's, and then its own store's, are made by the next refreshes`():
        Unit = runBlocking {
        val ref = stored { it.copyWith(version = 9) }
        val row = memory.load(ref)!!
        val copy = FailingMark(InMemorySnapshotStore().apply { save(row).written.assert().isTrue() })
        val own = FailingMark(memory)
        assertMarkedOnce(
            ref,
            maintenance(targets = copiedTo(copy, own)).apply { prepareWithMembership() },
            listOf(own, copy)
        )
    }

    @Test
    fun `a diverged or undecodable snapshot is rewritten immediately without waiting for a commit`(): Unit =
        runBlocking {
            val divergedRef = stored { it.copyWith(appendId = "append-lost") }
            val maintenance = maintenance().apply { prepareWithMembership() }
            maintenance.refresh(divergedRef).assert().isTrue()
            val fixedDiverged = memory.load(divergedRef)!!
            fixedDiverged.version.assert().isEqualTo(3)
            fixedDiverged.state.assert().contains("\"total\":3")
            replays.assert().containsExactly(divergedRef)

            val current = checkNotNull(memory.load(divergedRef))
            memory.rewrite(current.copyWith(state = "{bad"), current.tag).assert().isTrue()
            maintenance.refresh(divergedRef).assert().isTrue()
            val fixedUndecodable = memory.load(divergedRef)!!
            fixedUndecodable.version.assert().isEqualTo(3)
            fixedUndecodable.state.assert().contains("\"total\":3")
            replays.assert().containsExactly(divergedRef, divergedRef)
        }

    private suspend fun ofBadModel(): SnapshotRecord {
        val committed = kernel.execute(badModel, Command("c-bad", "r-bad", badRef, Add(1))) as CommandOutcome.Committed
        return codec.snapshotOf(
            badModel,
            badRef,
            committed.state as UnreadableAfterReplay,
            1,
            committed.stream.scope,
            committed.first!!.eventTime,
            committed.stream.commitTime,
            appendId = committed.stream.appendId,
        )
    }

    private suspend fun assertWrittenOnce(change: (SnapshotRecord) -> SnapshotRecord) {
        val own = ofBadModel()
        memory.save(change(own).copyWith(state = """{"value":7}""")).written.assert().isTrue()
        val maintenance = maintenance(model = badModel).apply { prepareWithMembership() }

        maintenance.refresh(badModel, badRef, codec, gate).assert().isTrue()

        val written = memory.load(badRef)!!
        written.state.assert().isEqualTo(own.state)
        written.schemaFingerprint.assert().isEqualTo(own.schemaFingerprint)
        written.lastEventTime.assert().isEqualTo(own.lastEventTime)
        replays.assert().containsExactly(badRef)
        maintenance.refresh(badModel, badRef, codec, gate).assert().isFalse()
        replays.assert().containsExactly(badRef)
        memory.load(badRef).assert().isEqualTo(written)
    }

    @Test
    fun `a diverged snapshot is written from the log, though the state replayed does not decode`(): Unit = runBlocking {
        assertWrittenOnce { it.copyWith(appendId = "append-lost") }
    }

    @Test
    fun `a snapshot of another schema is written from the log, though the state replayed does not decode`(): Unit =
        runBlocking { assertWrittenOnce { it.copyWith(schemaFingerprint = OTHER) } }

    @Test
    fun `a snapshot still undecodable after replay is not rewritten and remembers its tag to avoid storms`():
        Unit = runBlocking {
        val badSnapshot = ofBadModel()
        memory.save(badSnapshot).written.assert().isTrue()

        val rewrites = AtomicInteger()
        val tracked = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
            override val rebuilds: SnapshotRebuildStore get() = this

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                rewrites.incrementAndGet()
                return memory.rewrite(snapshot, before)
            }
        }
        val maintenance = maintenance(store = tracked, model = badModel).apply { prepareWithMembership() }

        maintenance.refresh(badModel, badRef, codec, gate).assert().isFalse()
        replays.assert().containsExactly(badRef)
        rewrites.get().assert().isZero()

        maintenance.refresh(badModel, badRef, codec, gate).assert().isFalse()
        replays.assert().containsExactly(badRef)
        rewrites.get().assert().isZero()

        memory.save(badSnapshot.copyWith(version = 2, state = """{"value":1}""")).written.assert().isTrue()
        maintenance.refresh(badModel, badRef, codec, gate).assert().isTrue()
        memory.load(badRef)!!.staleVersion.assert().isEqualTo(2)
    }

    @Test
    fun `discarded callback emits SnapshotRejected with target store name when reason is present and always offers`() {
        val observed = ArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val targets = SnapshotTargets(
            "primary",
            mapOf("primary" to memory, "other" to InMemorySnapshotStore()),
            mapOf(TYPE to SnapshotPlacement("other")),
        )
        val callback = refreshes.discarded(observer, targets)
        val ref = TYPE.ref("t", "o-1")

        callback(ref, null)
        observed.assert().isEmpty()

        callback(ref, SnapshotRejected.Reason.DIVERGED)
        observed.assert().containsExactly(SnapshotRejected(TYPE, "other", SnapshotRejected.Reason.DIVERGED))

        // Null targets falls back to DEFAULT_STORE.
        refreshes.discarded(observer, null)(ref, SnapshotRejected.Reason.AHEAD)
        observed.last().assert()
            .isEqualTo(SnapshotRejected(TYPE, SnapshotTargets.DEFAULT_STORE, SnapshotRejected.Reason.AHEAD))
    }

    @Test
    fun `ahead refresh skips copies not ahead, higher-epoch rows, and rows that markStale refuses`(): Unit =
        runBlocking {
            val ref = stored { it.copyWith(version = 9) }
            val validCopyRow = memory.load(ref)!!.copyWith(version = 2)
            val copy = InMemorySnapshotStore().apply { save(validCopyRow).written.assert().isTrue() }
            val maintenance = maintenance(targets = copiedTo(copy)).apply { prepareWithMembership() }
            maintenance.refresh(ref).assert().isTrue()
            memory.load(ref)!!.staleVersion.assert().isEqualTo(9)
            copy.load(ref)!!.staleVersion.assert().isNull()

            // Higher epoch row and markStale returning false both leave the row untouched.
            val ref2 = TYPE.ref("t", "o-higher")
            val higherEpochStore = InMemorySnapshotStore().apply {
                save(validCopyRow.copyWith(ref = ref2, version = 9, epoch = 5)).written.assert().isTrue()
            }
            maintenance(store = higherEpochStore).apply { prepareWithMembership() }.refresh(ref2).assert().isFalse()
            higherEpochStore.load(ref2)!!.staleVersion.assert().isNull()

            val refusingStore = object : SnapshotStore by memory, SnapshotRebuildStore by memory {
                override val rebuilds: SnapshotRebuildStore get() = this
                override suspend fun markStale(ref: AggregateRef): Boolean = false
            }
            val ref3 = TYPE.ref("t", "o-refused")
            memory.save(validCopyRow.copyWith(ref = ref3, version = 9)).written.assert().isTrue()
            maintenance(store = refusingStore).apply { prepareWithMembership() }.refresh(ref3).assert().isFalse()
        }

    private companion object {
        const val CONTEXT = "shop"
        const val OTHER = "0123456789abcdef"
        val TYPE = AggregateType(CONTEXT, "counter")
        val GROUP = LeaseGroup.of("shop-service", CONTEXT)
    }
}
