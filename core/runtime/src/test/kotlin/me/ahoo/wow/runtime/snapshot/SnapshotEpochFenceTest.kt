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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Epoch-fenced snapshot rebuild invariants: a finished table holds only rows of its own claim, foreign-epoch and
 * unclaimed live saves mark the table rebuilding before checkpoint advancement, membership gating blocks writes and
 * refreshes after lapse, and access-only rebuilds re-derive clean snapshots in O(1) without replaying history.
 */
class SnapshotEpochFenceTest {
    data class Move(val department: String)
    data class Moved(val department: String)

    class Document(val id: String) {
        var department: String = ""
    }

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)
    private val type = AggregateType(CONTEXT, "document")
    private val codec = EventCodec()

    private fun model(
        revision: Int = 1,
        accessRevision: Int = 1,
        transform: (String) -> String = { it },
    ): AggregateModel<Document> = aggregate<Document>(CONTEXT, "document") {
        stateRevision(revision)
        accessRevision(accessRevision)
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, cmd -> Decision.events(Moved(cmd.department)) }
        evolve<Moved> { department = it.department }
        access(department) { transform(it.department) }
    }

    private val commandSeq = AtomicInteger()

    private suspend fun commit(log: EventLog, m: AggregateModel<Document>, id: String, vararg depts: String): AggregateRef {
        val ref = type.ref("tenant", id)
        val kernel = Kernel(log, codec)
        depts.forEach { dept ->
            val seq = commandSeq.incrementAndGet()
            kernel.execute(m, Command("c-$id-$seq", "r-$id-$seq", ref, Move(dept), scope = Scope("alice")))
        }
        return ref
    }

    private fun maintenanceOf(
        log: EventLog,
        store: SnapshotStore,
        leases: InMemoryLeaseStore,
        m: AggregateModel<Document>,
        node: String = "node-2",
        ledger: InMemoryFailureLedger = InMemoryFailureLedger(),
        skips: MaintenanceSkips? = null,
    ): SnapshotMaintenance {
        val targets = SnapshotTargets.single(store)
        val options = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours)
        val models = listOf(m)
        val membership = ModelMembership(
            GROUP,
            node,
            models,
            leases,
            options.memberTtl,
            extra = SnapshotWriter.tagsOf(models, targets),
        )
        return SnapshotMaintenance(
            CONTEXT,
            GROUP,
            node,
            models,
            targets,
            Kernel(log, codec),
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
            membership,
            options,
            skips = skips?.let { mapOf(SnapshotTargets.DEFAULT_STORE to it) }.orEmpty(),
        )
    }

    @Test
    fun `a finished table holds only rows of its own claim`(): Unit = runBlocking {
        val log = InMemoryEventLog(1)
        val store = InMemorySnapshotStore()
        val m2 = model(revision = 2)
        val a = commit(log, model(revision = 1), "a", "sales")
        val b = commit(log, model(revision = 1), "b", "legal")

        val maint = maintenanceOf(log, store, InMemoryLeaseStore(), m2)
        maint.membership.heartbeat()
        maint.prepare()
        maint.maintain()
        val claimed = checkNotNull(store.table(type))
        claimed.epoch.assert().isEqualTo(1)
        claimed.rebuilding.assert().isFalse()

        val writes0 = SnapshotWrites(store, maxBatch = 8, epochOf = { 0 })
        fun docSnap(ref: AggregateRef, dept: String, version: Int, epoch: Int = 0) = codec.snapshotOf(
            m2,
            ref,
            Document(ref.id).apply { department = dept },
            version,
            Scope("alice"),
            0,
            0,
            appendId = "append-$version",
            epoch = epoch,
        )
        val snapA = docSnap(a, "sales", 1)
        val snapB1 = docSnap(b, "legal", 1, epoch = claimed.epoch)
        store.save(snapB1).assert().isEqualTo(SnapshotSaveOutcome.Written)
        writes0.save(snapA).assert().isTrue()
        store.table(type)!!.let {
            it.rebuilding.assert().isTrue()
            it.marks.assert().isGreaterThan(claimed.marks)
        }
        val marksAfterA = store.table(type)!!.marks

        commit(log, m2, "b", "hr")
        writes0.save(docSnap(b, "hr", 2)).assert().isTrue()
        store.table(type)!!.let {
            it.rebuilding.assert().isTrue()
            it.marks.assert().isGreaterThan(marksAfterA)
        }
        store.load(b)!!.staleVersion.assert().isEqualTo(2)

        maint.maintain()
        store.table(type)!!.rebuilding.assert().isFalse()
        store.pending(type, epoch = 1, limit = 10).assert().isEmpty()
        listOf(a, b).forEach { ref ->
            val row = checkNotNull(store.load(ref))
            row.epoch.assert().isEqualTo(1)
            row.staleVersion.assert().isNull()
        }
    }

    @Test
    fun `membership lapse gates ClaimEpochs, SnapshotWrites, operator rebuild, and SnapshotRefreshes`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val log = InMemoryEventLog(1)
            val store = InMemorySnapshotStore()
            val leases = InMemoryLeaseStore()
            val m1 = model(revision = 1)
            val ref = commit(log, m1, "a", "sales")

            val membership = ModelMembership(GROUP, "node-1", listOf(m1), leases, ttl = 30.seconds, time = time)
            val epochs = ClaimEpochs<Pair<String, AggregateType>> { membership.held }
            epochs.learn(SnapshotTargets.DEFAULT_STORE to type, 2, own = true)
            // Before heartbeat: membership is not held, so ClaimEpochs returns 0.
            membership.held.assert().isFalse()
            epochs.get(SnapshotTargets.DEFAULT_STORE to type).assert().isEqualTo(0)

            // After heartbeat: held is true and own epoch is visible.
            membership.heartbeat()
            membership.held.assert().isTrue()
            epochs.get(SnapshotTargets.DEFAULT_STORE to type).assert().isEqualTo(2)

            // After 2/3 of TTL (20s): held turns false and ClaimEpochs drops to 0.
            time += 21.seconds
            membership.held.assert().isFalse()
            epochs.get(SnapshotTargets.DEFAULT_STORE to type).assert().isEqualTo(0)

            // SnapshotWrites refuses before save when membership is not held.
            val writes = SnapshotWrites(store, maxBatch = 8, membershipHeld = { membership.held })
            val snap = codec.snapshotOf(
                m1,
                ref,
                Document("a").apply { department = "sales" },
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1",
            )
            assertThrows<StorageUnavailableException> { runBlocking { writes.save(snap) } }
            store.load(ref).assert().isNull()

            // SnapshotWrites also refuses checkpoint advancement if membership lapses mid-save.
            val heldFlag = AtomicBoolean(true)
            val lapsingStore = object : SnapshotStore by store {
                override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
                    heldFlag.set(false)
                    return store.saveAll(snapshots)
                }
            }
            val lapsingWrites = SnapshotWrites(lapsingStore, maxBatch = 8, membershipHeld = { heldFlag.get() })
            assertThrows<StorageUnavailableException> { runBlocking { lapsingWrites.save(snap) } }

            // Operator rebuild(ref) and SnapshotRefreshes are gated on membership.held.
            val maint = SnapshotMaintenance(
                CONTEXT,
                GROUP,
                "node-1",
                listOf(m1),
                SnapshotTargets.single(store),
                Kernel(log, codec),
                codec,
                log,
                leases,
                listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), InMemoryFailureLedger())),
                membership,
                SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 30.seconds),
                time = time,
                epochs = epochs,
            )
            assertThrows<StorageUnavailableException> { runBlocking { maint.rebuildForTest(ref) } }
            maint.refresh(m1, ref, codec, ReplayGate.OPEN).assert().isFalse()
        }

    @Test
    fun `foreign-epoch live save marks table rebuilding`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        store.prepare(type)
        val table = SnapshotTable.of(
            revision = 1,
            accessSchema = "department:string;revision=2",
            epoch = 2,
            marks = 0L,
            rebuilding = false,
            backfilled = true,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        store.replace(type, null, table).assert().isTrue()

        val ref = type.ref("tenant", "a")
        val v1Epoch2 = SnapshotRecord.of(
            ref = ref,
            version = 1,
            schemaFingerprint = "fp",
            state = """{"id":"a","department":"sales"}""",
            firstEventTime = 1L,
            lastEventTime = 1L,
            epoch = 2,
            appendId = "append-1",
        )
        store.save(v1Epoch2).assert().isEqualTo(SnapshotSaveOutcome.Written)

        // Foreign node at epoch 1 writes higher version v2 over epoch 2 -> WrittenPending + table marked rebuilding.
        val foreignWrites = SnapshotWrites(store, maxBatch = 8, epochOf = { 1 })
        foreignWrites.save(v1Epoch2.copyWith(version = 2)).assert().isTrue()
        store.load(ref)!!.let {
            it.version.assert().isEqualTo(2)
            it.epoch.assert().isEqualTo(1)
            it.staleVersion.assert().isEqualTo(2)
        }
        store.table(type)!!.let {
            it.rebuilding.assert().isTrue()
            it.marks.assert().isEqualTo(1L)
        }
    }

    private suspend fun seedEpoch1(
        backing: InMemoryEventLog,
        store: InMemorySnapshotStore,
        m1: AggregateModel<Document>,
        refs: List<Pair<AggregateRef, Boolean>>,
    ) {
        val rebuilt1 = RebuiltSnapshots(Kernel(backing, codec), codec, backing)
        store.prepare(type)
        val table1 = SnapshotTable.of(
            revision = 1,
            accessSchema = me.ahoo.wow.runtime.access.AccessSchema.of(m1),
            epoch = 1,
            marks = 0L,
            rebuilding = false,
            backfilled = true,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        store.replace(type, null, table1).assert().isTrue()
        refs.forEach { (ref, isDeleted) ->
            store.save(rebuilt1.recordOf(m1, ref)!!.copyWith(epoch = 1, deleted = isDeleted)).written.assert().isTrue()
        }
    }

    @Test
    fun `rederived distinguishes Derived, Replay, and Skip without reading the log`(): Unit = runBlocking {
        val backing = InMemoryEventLog(1)
        val logReads = AtomicInteger()
        val countingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                backing.read(ref, fromVersion, toVersion).onStart { logReads.incrementAndGet() }
        }
        val store = InMemorySnapshotStore()
        val m1 = model(revision = 1, accessRevision = 1)
        val m2 = model(revision = 1, accessRevision = 2) { it.uppercase() }
        val clean = commit(backing, m1, "a-clean", "sales")
        val deleted = commit(backing, m1, "b-deleted", "legal")
        val stale = commit(backing, m1, "c-stale", "ops")
        val moved = commit(backing, m1, "d-moved", "hr")
        seedEpoch1(backing, store, m1, listOf(clean to false, deleted to true, stale to false, moved to false))
        store.markStale(stale).assert().isTrue()

        val kernel2 = Kernel(countingLog, codec)
        val cleanRow = checkNotNull(store.load(clean))
        val derived = rederived(kernel2, m2, PendingSnapshot(clean, cleanRow.tag), cleanRow, epoch = 2)
        derived.assert().isInstanceOf(Rederivation.Derived::class.java)
        (derived as Rederivation.Derived).record.let {
            it.epoch.assert().isEqualTo(2)
            it.access.assert().isEqualTo(mapOf("department" to "SALES"))
        }
        val deletedRow = checkNotNull(store.load(deleted))
        val derivedDeleted = rederived(kernel2, m2, PendingSnapshot(deleted, deletedRow.tag), deletedRow, epoch = 2)
        derivedDeleted.assert().isInstanceOf(Rederivation.Derived::class.java)
        (derivedDeleted as Rederivation.Derived).record.let {
            it.deleted.assert().isTrue()
            it.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
        }
        val staleRow = checkNotNull(store.load(stale))
        rederived(kernel2, m2, PendingSnapshot(stale, staleRow.tag), staleRow, epoch = 2)
            .assert().isSameAs(Rederivation.Replay)
        val movedRow = checkNotNull(store.load(moved))
        val movedTag =
            SnapshotTag(movedRow.version + 1, movedRow.epoch, movedRow.schemaFingerprint, movedRow.staleVersion)
        rederived(kernel2, m2, PendingSnapshot(moved, movedTag), movedRow, epoch = 2)
            .assert().isSameAs(Rederivation.Skip)
        logReads.get().assert().isZero()
    }

    @Test
    fun `access-only rebuild derives clean snapshots without replaying history and parks derivation failures`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog(1)
            val logReads = AtomicInteger()
            val countingLog = object : EventLog by backing {
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    backing.read(ref, fromVersion, toVersion).onStart { logReads.incrementAndGet() }
            }
            val store = InMemorySnapshotStore()
            val ledger = InMemoryFailureLedger()
            val m1 = model(revision = 1, accessRevision = 1)
            val m2 = model(revision = 1, accessRevision = 2) { dept ->
                check(dept != "poison") { "Cannot derive access for poison." }
                dept.uppercase()
            }
            val clean = commit(backing, m1, "a-clean", "sales")
            val deleted = commit(backing, m1, "b-deleted", "legal")
            val stale = commit(backing, m1, "c-stale", "ops")
            val poisoned = commit(backing, m1, "d-poison", "poison")
            seedEpoch1(backing, store, m1, listOf(clean to false, deleted to true, stale to false, poisoned to false))
            store.markStale(stale).assert().isTrue()

            val skips = MaintenanceSkips(
                CONTEXT,
                Work.SNAPSHOT_REWRITE,
                { SkipLedger(ledger, 1) },
                FailureClassification.DEFAULT,
            )
            val maint = maintenanceOf(countingLog, store, InMemoryLeaseStore(), m2, ledger = ledger, skips = skips)
            maint.membership.heartbeat()
            maint.prepare()
            maint.maintain()

            // Only the stale row required replaying the log (1 read total, not 4); clean and deleted were derived.
            logReads.get().assert().isEqualTo(1)
            store.load(clean)!!.access.assert().isEqualTo(mapOf("department" to "SALES"))
            store.load(deleted)!!.let {
                it.deleted.assert().isTrue()
                it.access.assert().isEqualTo(mapOf("department" to "LEGAL"))
            }
            store.load(stale)!!.let {
                it.staleVersion.assert().isNull()
                it.access.assert().isEqualTo(mapOf("department" to "OPS"))
            }
            ledger.parked(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE), poisoned).assert().isNotNull()
            store.table(type)!!.rebuilding.assert().isFalse()
        }

    @Test
    fun `incomplete rebuild never overwrites a complete snapshot at the same version and state revision`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val store = InMemorySnapshotStore()
            val m1 = model(revision = 1)
            val ref = commit(log, m1, "a", "sales")
            val complete = codec.snapshotOf(
                m1,
                ref,
                Document("a").apply { department = "sales" },
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1"
            )
            store.save(complete).assert().isEqualTo(SnapshotSaveOutcome.Written)
            val table = SnapshotTable.of(
                revision = 1,
                accessSchema = me.ahoo.wow.runtime.access.AccessSchema.of(m1),
                epoch = 2,
                rebuilding = true,
                backfilled = true,
                fill = SnapshotFill.SUBSCRIPTION,
            )
            store.replace(type, null, table).assert().isTrue()
            val incomplete = complete.copyWith(schemaFingerprint = "${complete.schemaFingerprint} without Move:field")
            val loop = SnapshotRebuildLoop(
                "node-old",
                InMemoryLeaseStore(),
                SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
                skips = emptyMap(),
                kernel = Kernel(log, codec),
                membership = ModelMembership(GROUP, "node-old", listOf(m1), InMemoryLeaseStore(), 2.hours),
                time = TestTimeSource(),
            ) { _, _ -> incomplete }
            val lease = LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/default/document")
            loop.run("default", type, lease, store, m1) {}
            store.load(ref)!!.let {
                it.incomplete.assert().isFalse()
                it.schemaFingerprint.assert().isEqualTo(complete.schemaFingerprint)
            }
        }

    @Test
    fun `a clean scan begun while a foreign member is alive never seals even if that member leaves mid-scan`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val backing = InMemorySnapshotStore()
            val leases = InMemoryLeaseStore()
            val m1 = model(revision = 1)
            val m2 = model(revision = 2)
            val a = commit(log, m1, "a", "sales")
            val oldMember = ModelMembership(GROUP, "old-1", listOf(m1), leases, 2.hours)
            oldMember.heartbeat()
            var leaveDuringScan = true
            val hooked = object : SnapshotStore by backing, me.ahoo.wow.spi.snapshot.SnapshotRebuildStore by backing {
                override val rebuilds: me.ahoo.wow.spi.snapshot.SnapshotRebuildStore get() = this

                override suspend fun pending(
                    type: AggregateType,
                    epoch: Int,
                    after: AggregateRef?,
                    limit: Int,
                ): List<PendingSnapshot> {
                    if (leaveDuringScan && after == null) {
                        leaveDuringScan = false
                        // Old node inserts a row at epoch 0 and leaves mid-scan while new's scan is already running.
                        backing.save(
                            codec.snapshotOf(
                                m1,
                                a,
                                Document("a").apply { department = "sales" },
                                1,
                                Scope("alice"),
                                0,
                                0,
                                appendId = "append-1"
                            )
                        )
                        oldMember.leave()
                        return emptyList()
                    }
                    return backing.pending(type, epoch, after, limit)
                }
            }
            val maint = maintenanceOf(log, hooked, leases, m2)
            maint.membership.heartbeat()
            maint.prepare()
            // Because old-1 was alive when the scan began, the scan must NOT seal on the empty result; it restarts,
            // finds a, rewrites it to revision 2 / epoch 1, and only seals after a clean scan with no foreign member.
            maint.maintain()
            backing.table(type)!!.rebuilding.assert().isFalse()
            backing.load(a)!!.let {
                it.stateRevision.assert().isEqualTo(2)
                it.epoch.assert().isEqualTo(1)
            }
        }

    @Test
    fun `a heartbeat ending a lapse clears ClaimEpochs and bumps foreign claims before held turns true`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val store = InMemorySnapshotStore()
            val leases = InMemoryLeaseStore()
            val m1 = model(revision = 1)
            val m2 = model(revision = 2)
            val targets = SnapshotTargets.single(store)
            val membership = ModelMembership(
                GROUP,
                "node-1",
                listOf(m1),
                leases,
                ttl = 30.seconds,
                time = time,
                extra = SnapshotWriter.tagsOf(listOf(m1), targets),
            )
            val epochs = ClaimEpochs<Pair<String, AggregateType>> { membership.held }
            val maint = SnapshotMaintenance(
                CONTEXT, GROUP, "node-1", listOf(m1), targets, Kernel(InMemoryEventLog(1), codec),
                codec, InMemoryEventLog(1), leases,
                listOf(LogProgress(GROUP, InMemoryEventLog(1), InMemoryCheckpointStore(), InMemoryFailureLedger())),
                membership,
                SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 30.seconds),
                time = time, epochs = epochs,
            )
            membership.heartbeat()
            maint.prepare()
            epochs.get("default" to type).assert().isEqualTo(1)
            // Pause past 2/3 TTL; meanwhile node-2 claims revision 2 (epoch 2) and finishes it.
            time += 21.seconds
            membership.held.assert().isFalse()
            val table1 = checkNotNull(store.table(type))
            store.replace(type, table1, table1.claimed(2, me.ahoo.wow.runtime.access.AccessSchema.of(m2)).finished())
                .assert().isTrue()

            // Heartbeat recovers from lapse: clears ClaimEpochs and bumps foreign table's marks BEFORE held turns true!
            var heldDuringReenter: Boolean? = null
            membership.onReenter {
                heldDuringReenter = membership.held
                epochs.clear()
                maint.bumpForeign()
            }
            membership.heartbeat()
            heldDuringReenter.assert().isFalse()
            membership.held.assert().isTrue()
            epochs.get("default" to type).assert().isEqualTo(0)
            store.table(type)!!.let {
                it.rebuilding.assert().isTrue()
                it.marks.assert().isGreaterThan(0L)
            }
        }

    @Test
    fun `failed mark after an epoch 0 insert still marks the table rebuilding on retry when save is refused`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            val backing = InMemorySnapshotStore()
            val m1 = model(revision = 1)
            val ref = commit(log, m1, "a", "sales")
            backing.prepare(type)
            backing.replace(
                type,
                null,
                SnapshotTable.of(1, rebuilding = false, backfilled = true, fill = SnapshotFill.SUBSCRIPTION)
            )
                .assert().isTrue()
            val failMarks = AtomicInteger(1)
            val flaky = object : SnapshotStore by backing, me.ahoo.wow.spi.snapshot.SnapshotRebuildStore by backing {
                override val rebuilds: me.ahoo.wow.spi.snapshot.SnapshotRebuildStore get() = this

                override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
                    if (failMarks.getAndDecrement() > 0) throw StorageUnavailableException("Mark failed.")
                    return backing.replace(type, before, after)
                }
            }
            val writes0 = SnapshotWrites(flaky, maxBatch = 8, epochOf = { 0 })
            val snap = codec.snapshotOf(
                m1,
                ref,
                Document("a").apply { department = "sales" },
                1,
                Scope("alice"),
                0,
                0,
                appendId = "append-1",
            )
            assertThrows<StorageUnavailableException> { writes0.save(snap) }
            backing.load(ref).assert().isNotNull()
            backing.table(type)!!.rebuilding.assert().isFalse()

            // Retry gets Refused (row already exists at v1, epoch 0), yet SnapshotTableMarks still marks the table!
            writes0.save(snap).assert().isFalse()
            backing.table(type)!!.let {
                it.rebuilding.assert().isTrue()
                it.marks.assert().isGreaterThan(0L)
            }
        }

    private companion object {
        const val CONTEXT = "office"
        val GROUP = LeaseGroup.of("svc", "office")
    }
}
