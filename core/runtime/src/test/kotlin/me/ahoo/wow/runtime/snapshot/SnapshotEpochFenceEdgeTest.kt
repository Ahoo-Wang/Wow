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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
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
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildContext
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

/**
 * Edge-case coverage for [SnapshotMaintenance], [SnapshotRebuildLoop], and [SnapshotTableMarks]:
 * startup/re-entry `bumpForeign` failures, pre-claim `rebuild`, CAS contention on claims/backfill/marks,
 * and rebuild loop exits when a table disappears, is removed, or advances epoch mid-scan.
 */
class SnapshotEpochFenceEdgeTest {
    data class Move(val department: String)
    data class Moved(val department: String)

    class Document(val id: String) {
        var department: String = ""
    }

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)
    private val type = AggregateType(CONTEXT, "document")
    private val codec = EventCodec()
    private val seq = AtomicInteger()

    private fun model(revision: Int = 1): AggregateModel<Document> = aggregate<Document>(CONTEXT, "document") {
        stateRevision(revision)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, cmd -> Decision.events(Moved(cmd.department)) }
        evolve<Moved> { department = it.department }
        access(department) { it.department }
    }

    private suspend fun commit(log: EventLog, m: AggregateModel<Document>, id: String, dept: String): AggregateRef {
        val ref = type.ref("tenant", id)
        val n = seq.incrementAndGet()
        Kernel(log, codec).execute(m, Command("c-$id-$n", "r-$id-$n", ref, Move(dept), scope = Scope("alice")))
        return ref
    }

    private fun maintenanceOf(
        log: InMemoryEventLog,
        store: SnapshotStore,
        leases: InMemoryLeaseStore,
        m: AggregateModel<Document>,
    ): SnapshotMaintenance = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node-1",
        listOf(m),
        SnapshotTargets.single(store),
        Kernel(log, codec),
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
    )

    @Test
    fun `bumpForeign swallows failures on startup, rethrows on re-entry, and skips absent or removed tables`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val leases = InMemoryLeaseStore()
            val backing = InMemorySnapshotStore()
            val m1 = model(revision = 1)
            var failTable = true
            val flaky = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun table(type: AggregateType): SnapshotTable? {
                    if (failTable) throw StorageUnavailableException("table unavailable")
                    return backing.table(type)
                }
            }
            val maint = maintenanceOf(log, flaky, leases, m1)
            // Startup (best-effort) logs and returns normally.
            maint.bumpForeign(throwOnFailure = false)
            // Re-entry must rethrow so membership stays un-held.
            assertThrows<StorageUnavailableException> { maint.bumpForeign(throwOnFailure = true) }
            // CancellationException always propagates even on startup.
            val cancelling = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this
                override suspend fun table(type: AggregateType): SnapshotTable? = throw CancellationException(
                    "cancelled"
                )
            }
            assertThrows<CancellationException> {
                maintenanceOf(log, cancelling, leases, m1).bumpForeign(throwOnFailure = false)
            }

            // Absent table and removed table are skipped without error.
            failTable = false
            maint.bumpForeign(throwOnFailure = true)
            val removed = SnapshotTable(
                1,
                AccessSchema.of(m1),
                epoch = 1,
                rebuilding = false,
                fill = SnapshotFill.SUBSCRIPTION,
                removed = true,
            )
            backing.replace(type, null, removed).assert().isTrue()
            maint.bumpForeign(throwOnFailure = true)
        }

    @Test
    fun `rebuild handles pre-claim rows, higher-epoch rows, and WrittenPending saves on own target`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val leases = InMemoryLeaseStore()
            val backing = InMemorySnapshotStore()
            val m1 = model(revision = 1)
            val a = commit(log, m1, "a", "sales")
            val b = commit(log, m1, "b", "ops")
            val c = commit(log, m1, "c", "eng")
            val maint = maintenanceOf(log, backing, leases, m1)
            maint.enterMembership(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()))

            // Before any table claim exists:
            // 1. Absent row -> saved at epoch 0.
            maint.rebuildForTest(a)
            backing.load(a)!!.epoch.assert().isEqualTo(0)
            // 2. Existing epoch 0 row -> rewritten at epoch 0.
            maint.rebuildForTest(a)
            backing.load(a)!!.version.assert().isEqualTo(1)
            // 3. Existing epoch > 0 row -> marked stale, not overwritten.
            val higherEpoch = codec.snapshotOf(
                m1,
                b,
                Document("b").apply { department = "ops" },
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1"
            )
                .copyWith(epoch = 2)
            backing.save(higherEpoch).assert().isEqualTo(SnapshotSaveOutcome.Written)
            maint.rebuildForTest(b)
            backing.load(b)!!.let {
                it.epoch.assert().isEqualTo(2)
                it.staleVersion.assert().isEqualTo(1)
            }

            // Now claim the table at epoch 1 and verify own-target edge cases:
            maint.prepareWithMembership()
            // Stored row with epoch > table.epoch -> skipped without overwriting.
            maint.rebuildForTest(b)
            backing.load(b)!!.epoch.assert().isEqualTo(2)
            // Missing row whose save answers WrittenPending -> marks table rebuilding.
            val pendingStore = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
                    backing.save(snapshot)
                    return SnapshotSaveOutcome.WrittenPending
                }
            }
            val maintPending = maintenanceOf(log, pendingStore, leases, m1)
            maintPending.enterMembership(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()))
            maintPending.rebuildForTest(c)
            backing.table(type)!!.marks.assert().isGreaterThan(0L)
        }

    @Test
    fun `prepare and claimLoop handle CAS contention, pending rows on empty log, and failed seal CAS`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val leases = InMemoryLeaseStore()
            val backing = InMemorySnapshotStore()
            val m1 = model(revision = 1)
            val ref = type.ref("tenant", "preexisting")
            // Pre-existing epoch-0 row in store while log is empty prevents empty-log seal.
            backing.save(
                codec.snapshotOf(m1, ref, Document("preexisting"), 1, Scope("alice"), 0, 0, appendId = "append-1"),
            )
            val claimContend = AtomicInteger(1)
            val fillContend = AtomicInteger(1)
            val contending = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun replace(
                    type: AggregateType,
                    before: SnapshotTable?,
                    after: SnapshotTable,
                ): Boolean {
                    if (before == null && claimContend.getAndDecrement() > 0) return false
                    val backfilling = before != null && !before.backfilled && after.backfilled
                    if (backfilling && fillContend.getAndDecrement() > 0) return false
                    return backing.replace(type, before, after)
                }
            }
            val maint = maintenanceOf(log, contending, leases, m1)
            maint.prepareWithMembership()
            // Pending row existed, so table is backfilled but stays rebuilding.
            backing.table(type)!!.let {
                it.backfilled.assert().isTrue()
                it.rebuilding.assert().isTrue()
            }

            // On a fresh store with empty log where the sealing CAS fails, prepare still succeeds with filled table.
            val backing2 = InMemorySnapshotStore()
            val sealFail = object : SnapshotStore by backing2, SnapshotRebuildStore by backing2 {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
                    if (before != null && before.rebuilding && !after.rebuilding) return false
                    return backing2.replace(type, before, after)
                }
            }
            maintenanceOf(log, sealFail, leases, m1).prepareWithMembership()
            backing2.table(type)!!.let {
                it.backfilled.assert().isTrue()
                it.rebuilding.assert().isTrue()
            }
        }

    @Test
    fun `SnapshotRebuildLoop stops when table disappears, row epoch exceeds claim, or table moves at end`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val leases = InMemoryLeaseStore()
            val m1 = model(revision = 1)
            val a = commit(log, m1, "a", "sales")
            val backing = InMemorySnapshotStore()
            backing.save(
                codec.snapshotOf(
                    m1,
                    a,
                    Document("a").apply { department = "sales" },
                    1,
                    Scope("alice"),
                    0,
                    0,
                    appendId = "append-1",
                ),
            )
            val table1 = SnapshotTable(
                1,
                AccessSchema.of(m1),
                epoch = 1,
                rebuilding = true,
                backfilled = true,
                fill = SnapshotFill.SUBSCRIPTION,
            )
            backing.replace(type, null, table1).assert().isTrue()

            // 1. Pending row reports epoch > claim.epoch -> loop stops without rewriting.
            val futureEpochStore = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> = listOf(PendingSnapshot(a, SnapshotTag(1, epoch + 1, "fp", null)))
            }
            maintenanceOf(log, futureEpochStore, leases, m1).maintain()
            backing.table(type)!!.rebuilding.assert().isTrue()

            // 2. Table disappears on ended() read -> loop exits cleanly.
            val tableReads = AtomicInteger()
            val vanishingStore = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> = emptyList()

                override suspend fun table(type: AggregateType): SnapshotTable? =
                    if (tableReads.incrementAndGet() >= 3) null else backing.table(type)
            }
            maintenanceOf(log, vanishingStore, leases, m1).maintain()
            backing.table(type)!!.rebuilding.assert().isTrue()

            // 3. Table becomes removed on ended() read -> recorded and exits cleanly.
            val removedReads = AtomicInteger()
            val removingStore = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this

                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> = emptyList()

                override suspend fun table(type: AggregateType): SnapshotTable? =
                    if (removedReads.incrementAndGet() >= 3) table1.copyWith(removed = true) else backing.table(type)
            }
            val maintRemoved = maintenanceOf(log, removingStore, leases, m1)
            maintRemoved.maintain()
            maintRemoved.removedFrom(type).assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        }

    @Test
    fun `SnapshotTableMarks passing skips clean own-epoch rows, marks older rows, and throws on CAS exhaustion`(): Unit =
        runBlocking {
            val m1 = model(revision = 1)
            val ref = type.ref("tenant", "a")
            val backing = InMemorySnapshotStore()
            val table = SnapshotTable(
                1,
                AccessSchema.of(m1),
                epoch = 2,
                rebuilding = false,
                backfilled = true,
                fill = SnapshotFill.SUBSCRIPTION,
            )
            backing.replace(type, null, table).assert().isTrue()
            val marks = SnapshotTableMarks(backing)
            val clean = codec.snapshotOf(
                m1,
                ref,
                Document("a"),
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1",
            ).copyWith(epoch = 2)
            // Fast path: clean row at ownEpoch == 2 does not mark table.
            marks.passing(clean, ownEpoch = 2)
            backing.table(type)!!.marks.assert().isEqualTo(0L)
            // Older epoch row marks table rebuilding.
            marks.passing(clean.copyWith(epoch = 1), ownEpoch = 2)
            backing.table(type)!!.let {
                it.rebuilding.assert().isTrue()
                it.marks.assert().isEqualTo(1L)
            }
            // CAS contention retries and eventually throws StorageBusyException when replace always fails.
            val alwaysBusy = object : SnapshotRebuildStore by backing {
                override suspend fun replace(
                    type: AggregateType,
                    before: SnapshotTable?,
                    after: SnapshotTable
                ): Boolean =
                    false
            }
            assertThrows<StorageBusyException> { SnapshotTableMarks.markTable(alwaysBusy, type) }
        }

    @Test
    fun `SnapshotGenerations claimed handles CAS retry, already-renewed generation, and CAS exhaustion`(): Unit =
        runBlocking {
            val m1 = model(revision = 1)
            val backing = InMemorySnapshotStore()
            val table1 = SnapshotTable(
                1,
                AccessSchema.of(m1),
                epoch = 1,
                rebuilding = false,
                fill = SnapshotFill.SUBSCRIPTION,
            )
            backing.replace(type, null, table1).assert().isTrue()

            // 1. Concurrent node already raised generation to 2 before retry reads table -> returns existing.
            val targets = SnapshotTargets(
                SnapshotTargets.DEFAULT_STORE,
                mapOf(SnapshotTargets.DEFAULT_STORE to backing),
                mapOf(type to SnapshotPlacement(SnapshotTargets.DEFAULT_STORE, generation = 2)),
            )
            val generations = SnapshotGenerations(targets)
            val raceOnce = AtomicInteger(1)
            val concurrent = object : SnapshotRebuildStore by backing {
                override suspend fun replace(
                    type: AggregateType,
                    before: SnapshotTable?,
                    after: SnapshotTable,
                ): Boolean {
                    if (raceOnce.getAndDecrement() > 0) {
                        backing.replace(type, before, after)
                        return false
                    }
                    return backing.replace(type, before, after)
                }
            }
            generations.claimed(SnapshotTargets.DEFAULT_STORE, type, concurrent, table1).generation
                .assert().isEqualTo(2)

            // 2. Replace always returns false -> exhausts attempts and falls back to latest table.
            val backing2 = InMemorySnapshotStore()
            backing2.replace(type, null, table1).assert().isTrue()
            val neverReplaces = object : SnapshotRebuildStore by backing2 {
                override suspend fun replace(
                    type: AggregateType,
                    before: SnapshotTable?,
                    after: SnapshotTable,
                ): Boolean = false
            }
            generations.claimed(SnapshotTargets.DEFAULT_STORE, type, neverReplaces, table1).generation
                .assert().isEqualTo(1)
        }

    @Test
    fun `SnapshotRebuildLoop exits when table disappears on claim or foreign member arrives before seal`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val leases = InMemoryLeaseStore()
            val m1 = model(revision = 1)
            val m2 = model(revision = 2)
            val backing = InMemorySnapshotStore()
            val table1 = SnapshotTable(
                1,
                AccessSchema.of(m1),
                epoch = 1,
                rebuilding = true,
                backfilled = true,
                fill = SnapshotFill.SUBSCRIPTION,
            )
            backing.replace(type, null, table1).assert().isTrue()

            // 1. Table vanishes right before rebuild loop's claim() call.
            val reads = AtomicInteger()
            val vanishOnLoop = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this
                override suspend fun table(type: AggregateType): SnapshotTable? =
                    if (reads.incrementAndGet() >= 2) null else backing.table(type)
            }
            maintenanceOf(log, vanishOnLoop, leases, m1).maintain()
            backing.table(type)!!.rebuilding.assert().isTrue()

            // 2. Foreign member joins after scan started (cleanForeign=false) right before ended() seals.
            val foreign = ModelMembership(GROUP, "foreign-2", listOf(m2), leases, 2.hours)
            val joinOnce = AtomicInteger(1)
            val foreignArrives = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
                override val rebuilds: SnapshotRebuildStore get() = this
                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> {
                    if (joinOnce.getAndDecrement() > 0) foreign.heartbeat()
                    return emptyList()
                }
            }
            maintenanceOf(log, foreignArrives, leases, m1).maintain()
            backing.table(type)!!.rebuilding.assert().isTrue()
        }

    @Test
    fun `SnapshotSubscription defers passStored when model membership is not held`(): Unit = runBlocking {
        val log = InMemoryEventLog(1)
        val store = InMemorySnapshotStore()
        val m1 = model(revision = 1)
        val ref = commit(log, m1, "a", "sales")
        val stream = log.read(ref).let { flow ->
            val list = ArrayList<me.ahoo.wow.spi.log.EventStreamRecord>()
            flow.collect { list += it }
            list.single()
        }
        store.save(
            codec.snapshotOf(
                m1,
                ref,
                Document("a").apply { department = "sales" },
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1",
            ),
        )
        val sub = SnapshotSubscription(
            CONTEXT,
            listOf(m1),
            store,
            Kernel(log, codec),
            log,
            codec,
            membershipHeld = { false },
        )
        assertThrows<StorageUnavailableException> {
            sub.subscription.handle(
                sub.subscription.decoder.decode(stream, me.ahoo.wow.spi.log.LogPosition(0, 1L), null),
            )
        }
    }

    @Test
    fun `SnapshotRebuildLoop attaches SnapshotRebuildContext when calling rewrite`(): Unit = runBlocking {
        val log = InMemoryEventLog(1)
        val leases = InMemoryLeaseStore()
        val backing = InMemorySnapshotStore()
        val m1 = model(revision = 1)
        val ref = commit(log, m1, "a", "sales")
        backing.save(
            codec.snapshotOf(
                m1,
                ref,
                Document("a").apply { department = "sales" },
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1",
            ),
        )
        val observed = ArrayList<Boolean>()
        val recording = object : SnapshotStore by backing, SnapshotRebuildStore by backing {
            override val rebuilds: SnapshotRebuildStore get() = this

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                observed += (currentCoroutineContext()[SnapshotRebuildContext.Key] != null)
                return backing.rewrite(snapshot, before)
            }
        }
        val maint = maintenanceOf(log, recording, leases, m1)
        maint.prepareWithMembership()
        maint.maintain()
        observed.assert().containsExactly(true)
    }

    private companion object {
        const val CONTEXT = "office"
        val GROUP = LeaseGroup.of("svc", "office")
    }
}
