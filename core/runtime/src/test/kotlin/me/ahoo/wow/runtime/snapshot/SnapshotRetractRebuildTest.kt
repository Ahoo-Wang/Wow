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
import me.ahoo.wow.api.access.AccessAttribute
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
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours

/**
 * Red-before-fix guard suite for Wave 3J L95 snapshot repair:
 * - [SnapshotRebuildLoop] retracts ahead snapshots to the log's lower version (leaving `staleVersion` set) and confirms
 *   on a second replay, including across a crash between the two visits;
 * - [SnapshotRebuildLoop] never auto-deletes a row absent from the log, parking it in the failure ledger instead;
 * - [rederived] verifies snapshots against the log on apart stores before stamping a new epoch so lost/diverged rows
 *   are never laundered by an access-only rebuild;
 * - [SnapshotTargetRebuild] operator retry deletes a no-stream row via `retract(ref, tag, null)` with Wave 2E race
 *   safety across `true`, thrown-after-apply, and `false`-with-absent-row outcomes.
 */
class SnapshotRetractRebuildTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)
    class Counter {
        var total = 0
        var dept: String = "sales"
    }

    private val codec = EventCodec()
    private val leases = InMemoryLeaseStore()

    private val deptAttr = AccessAttribute.single<Counter, String>("dept", String::class.java)

    private fun model(
        stateRevision: Int = 1,
        accessRevision: Int = 1,
        deriveDept: (Counter) -> String = { it.dept },
    ): AggregateModel<Counter> = aggregate<Counter>(CONTEXT, TYPE.name) {
        stateRevision(stateRevision)
        accessRevision(accessRevision)
        access(deptAttr) { deriveDept(it) }
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private fun maintenance(
        log: EventLog,
        store: SnapshotStore,
        model: AggregateModel<Counter> = model(),
        ledger: InMemoryFailureLedger = InMemoryFailureLedger(),
        apart: Boolean = true,
        options: SnapshotOptions =
            SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        node: String = "node-1",
    ): SnapshotMaintenance {
        val skips = MaintenanceSkips(CONTEXT, Work.SNAPSHOT_REWRITE, { SkipLedger(ledger, 2) })
        val targets = SnapshotTargets(
            default = SnapshotTargets.DEFAULT_STORE,
            stores = mapOf(SnapshotTargets.DEFAULT_STORE to store),
            apart = { apart },
        )
        return snapshotMaintenanceWithMembership(
            CONTEXT,
            GROUP,
            node,
            listOf(model),
            targets,
            Kernel(log, codec),
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
            options,
            skips = mapOf(SnapshotTargets.DEFAULT_STORE to skips),
        )
    }

    private suspend fun commit(
        log: EventLog,
        model: AggregateModel<Counter>,
        id: String,
        commits: Int,
    ): Pair<AggregateRef, SnapshotRecord> {
        val kernel = Kernel(log, codec)
        val ref = TYPE.ref("t", id)
        lateinit var last: CommandOutcome.Committed
        repeat(commits) { i ->
            last = kernel.execute(model, Command("c-$id-$i", "r-$id-$i", ref, Add(10))) as CommandOutcome.Committed
        }
        val snapshot = codec.snapshotOf(
            model,
            ref,
            last.state as Counter,
            last.stream.version,
            last.stream.scope,
            last.first!!.eventTime,
            last.stream.commitTime,
            appendId = last.stream.appendId,
        )
        return ref to snapshot
    }

    @Test
    fun `rebuild loop retracts ahead stale snapshot to lower version and confirms on second replay`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(2)
            val m = model()
            val (ref, v2) = commit(log, m, "ahead-1", commits = 2)
            val store = InMemorySnapshotStore()
            val ledger = InMemoryFailureLedger()
            store.save(v2.copyWith(version = 5, state = """{"total":50,"dept":"sales"}""")).written.assert().isTrue()

            val retracts = AtomicInteger()
            val rewrites = AtomicInteger()
            val tracked = object : SnapshotStore by store, SnapshotRebuildStore by store {
                override val rebuilds: SnapshotRebuildStore get() = this
                override suspend fun retract(
                    ref: AggregateRef,
                    before: SnapshotTag,
                    snapshot: SnapshotRecord?,
                ): Boolean {
                    retracts.incrementAndGet()
                    return store.retract(ref, before, snapshot)
                }

                override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                    rewrites.incrementAndGet()
                    return store.rewrite(snapshot, before)
                }
            }
            val maint = maintenance(log, tracked, m, ledger).apply { prepareWithMembership() }
            store.markStale(ref).assert().isTrue()
            SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))

            maint.maintain()

            retracts.get().assert().isEqualTo(1)
            rewrites.get().assert().isEqualTo(1)
            val repaired = checkNotNull(store.load(ref))
            repaired.version.assert().isEqualTo(2)
            repaired.staleVersion.assert().isNull()
            repaired.state.assert().contains("\"total\":20")
            store.table(TYPE)!!.rebuilding.assert().isFalse()
            ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).assert().isEmpty()
        }

    @Test
    fun `crash between retract and confirmation leaves row stale at lower version until restart confirms and seals`():
        Unit = runBlocking {
        val log = InMemoryEventLog(2)
        val m = model()
        val (ref, v2) = commit(log, m, "crash-1", commits = 2)
        val store = InMemorySnapshotStore()
        store.save(v2.copyWith(version = 5, state = """{"total":50,"dept":"sales"}""")).written.assert().isTrue()

        // Bound rebuildMaxPages = 1 so the first node completes retract and stops before the second visit (crash window).
        val firstNode = maintenance(
            log,
            store,
            m,
            options = SnapshotOptions(
                maintenanceInterval = 1.hours,
                leaseTtl = 2.hours,
                memberTtl = 2.hours,
                rebuildMaxPages = 1,
            ),
            node = "node-1",
        ).apply { prepareWithMembership() }
        store.markStale(ref).assert().isTrue()
        SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))

        firstNode.maintain()
        firstNode.stopWithMembership()

        // Between the two visits: row is durably at v2 AND still marked stale at v2; table is still rebuilding.
        val mid = checkNotNull(store.load(ref))
        mid.version.assert().isEqualTo(2)
        mid.staleVersion.assert().isEqualTo(2)
        store.table(TYPE)!!.rebuilding.assert().isTrue()

        // A second node starts after the crash, confirms v2 against the log, clears staleVersion, and seals the table.
        val secondNode = maintenance(log, store, m, node = "node-2").apply { prepareWithMembership() }
        secondNode.maintain()
        secondNode.stopWithMembership()

        val confirmed = checkNotNull(store.load(ref))
        confirmed.version.assert().isEqualTo(2)
        confirmed.staleVersion.assert().isNull()
        store.table(TYPE)!!.rebuilding.assert().isFalse()
    }

    @Test
    fun `rebuild loop never auto-deletes a row absent from the log and parks it in the failure ledger`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(2)
            val lostLog = InMemoryEventLog(2)
            val m = model()
            val (ref, v1) = commit(lostLog, m, "ghost-1", commits = 1)
            val store = InMemorySnapshotStore()
            val ledger = InMemoryFailureLedger()
            store.save(v1).written.assert().isTrue()

            val maint = maintenance(log, store, m, ledger).apply { prepareWithMembership() }
            store.markStale(ref).assert().isTrue()
            SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))

            maint.maintain()

            // Row is NOT auto-deleted; aggregate is parked in the failure ledger.
            store.load(ref).assert().isNotNull()
            val parked = ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE))
            parked.map { it.ref }.assert().containsExactly(ref)
        }

    @Test
    fun `access-only rebuild on apart store verifies rows against log and never launders diverged or ahead rows`():
        Unit = runBlocking {
        val log = InMemoryEventLog(2)
        val m1 = model(stateRevision = 1, accessRevision = 1)
        val m2 = model(stateRevision = 1, accessRevision = 2) { it.dept.uppercase() }
        val (aheadRef, aheadV1) = commit(log, m1, "ahead-launder", commits = 1)
        val (divRef, divV1) = commit(log, m1, "div-launder", commits = 1)
        val (goodRef, goodV1) = commit(log, m1, "good-launder", commits = 1)

        val store = InMemorySnapshotStore()
        // Seed epoch 1 with m1, then swap in an ahead row (v4) and a diverged same-version row (wrong lastEventTime).
        val m1Maint = maintenance(log, store, m1).apply { prepareWithMembership() }
        m1Maint.maintain()
        m1Maint.stopWithMembership()

        store.save(aheadV1.copyWith(version = 4, epoch = 1, state = """{"total":40,"dept":"sales"}"""))
            .written.assert().isTrue()
        val badDiv = divV1.copyWith(
            epoch = 1,
            lastEventTime = divV1.lastEventTime + 999L,
            state = """{"total":99,"dept":"sales"}""",
            appendId = "lost-history-append",
        )
        store.save(badDiv).written.assert().isTrue()
        store.save(goodV1.copyWith(epoch = 1)).written.assert().isTrue()

        // Access-revision bump triggers epoch-2 rebuild on the apart store.
        val m2Maint = maintenance(log, store, m2, apart = true).apply { prepareWithMembership() }
        repeat(3) { m2Maint.maintain() }
        m2Maint.stopWithMembership()

        store.table(TYPE)!!.rebuilding.assert().isFalse()
        // Ahead row was NOT laundered to epoch 2 at v4 — it was marked stale, retracted, and confirmed at v1!
        val fixedAhead = checkNotNull(store.load(aheadRef))
        fixedAhead.version.assert().isEqualTo(1)
        fixedAhead.epoch.assert().isEqualTo(2)
        fixedAhead.staleVersion.assert().isNull()
        fixedAhead.state.assert().contains("\"total\":10")

        // Diverged row was NOT laundered — it was replayed from the log with true state and lastEventTime!
        val fixedDiv = checkNotNull(store.load(divRef))
        fixedDiv.version.assert().isEqualTo(1)
        fixedDiv.epoch.assert().isEqualTo(2)
        fixedDiv.lastEventTime.assert().isEqualTo(divV1.lastEventTime)
        fixedDiv.state.assert().contains("\"total\":10")

        // Good row derived cleanly to epoch 2 with uppercase dept.
        val fixedGood = checkNotNull(store.load(goodRef))
        fixedGood.epoch.assert().isEqualTo(2)
        fixedGood.access.assert().isEqualTo(mapOf("dept" to "SALES"))
    }

    @Test
    fun `operator retry deletes a no-stream row via retract null and resolves the ledger`(): Unit = runBlocking {
        val log = InMemoryEventLog(2)
        val lostLog = InMemoryEventLog(2)
        val m = model()
        val (ref, v1) = commit(lostLog, m, "ops-del-1", commits = 1)
        val store = InMemorySnapshotStore()
        val ledger = InMemoryFailureLedger()
        store.save(v1).written.assert().isTrue()

        val maint = maintenance(log, store, m, ledger).apply { prepareWithMembership() }
        store.markStale(ref).assert().isTrue()
        SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))
        maint.maintain()

        val parked = ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).single()
        maint.retry(SnapshotTargets.DEFAULT_STORE, ref, parked.parkingId).assert().isEqualTo(RetryOutcome.RESOLVED)
        store.load(ref).assert().isNull()
        ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).assert().isEmpty()
    }

    @Test
    fun `operator retry re-reads log and saves concurrent v1 after retract null returns true`(): Unit = runBlocking {
        val log = InMemoryEventLog(2)
        val lostLog = InMemoryEventLog(2)
        val m = model()
        val (ref, v1) = commit(lostLog, m, "race-true", commits = 1)
        val store = InMemorySnapshotStore()
        val ledger = InMemoryFailureLedger()
        store.save(v1.copyWith(version = 3, state = """{"total":30,"dept":"sales"}""")).written.assert().isTrue()

        val concurrentCommitted = AtomicBoolean(false)
        val racingStore = object : SnapshotStore by store, SnapshotRebuildStore by store {
            override val rebuilds: SnapshotRebuildStore get() = this
            override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
                val deleted = store.retract(ref, before, snapshot)
                if (deleted && snapshot == null && concurrentCommitted.compareAndSet(false, true)) {
                    // Simulate a concurrent v1 commit whose save was refused over the stale row right before delete.
                    commit(log, m, "race-true", commits = 1)
                }
                return deleted
            }
        }
        val maint = maintenance(log, racingStore, m, ledger).apply { prepareWithMembership() }
        store.markStale(ref).assert().isTrue()
        SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))
        maint.maintain()

        val parked = ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).single()
        maint.retry(SnapshotTargets.DEFAULT_STORE, ref, parked.parkingId).assert().isEqualTo(RetryOutcome.RESOLVED)
        val saved = checkNotNull(store.load(ref))
        saved.version.assert().isEqualTo(1)
        saved.state.assert().contains("\"total\":10")
    }

    @Test
    fun `operator retry recovers concurrent v1 when retract null throws after deleting and keeps ledger durable`():
        Unit = runBlocking {
        val log = InMemoryEventLog(2)
        val lostLog = InMemoryEventLog(2)
        val m = model()
        val (ref, v1) = commit(lostLog, m, "race-throw", commits = 1)
        val store = InMemorySnapshotStore()
        val ledger = InMemoryFailureLedger()
        store.save(v1.copyWith(version = 3, state = """{"total":30,"dept":"sales"}""")).written.assert().isTrue()

        val throwOnce = AtomicBoolean(true)
        val racingStore = object : SnapshotStore by store, SnapshotRebuildStore by store {
            override val rebuilds: SnapshotRebuildStore get() = this
            override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
                val deleted = store.retract(ref, before, snapshot)
                if (deleted && snapshot == null && throwOnce.compareAndSet(true, false)) {
                    commit(log, m, "race-throw", commits = 1)
                    throw StorageUnavailableException("Connection dropped after delete applied.")
                }
                return deleted
            }
        }
        val maint = maintenance(log, racingStore, m, ledger).apply { prepareWithMembership() }
        store.markStale(ref).assert().isTrue()
        SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))
        maint.maintain()

        val parked = ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).single()
        // First retry throws after delete applied: entry stays parked durably, and concurrent v1 is recovered!
        maint.retry(SnapshotTargets.DEFAULT_STORE, ref, parked.parkingId).assert().isEqualTo(RetryOutcome.PARKED)
        ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).assert().hasSize(1)
        val saved = checkNotNull(store.load(ref))
        saved.version.assert().isEqualTo(1)
        saved.state.assert().contains("\"total\":10")

        // Second retry confirms v1 and resolves the ledger cleanly.
        maint.retry(SnapshotTargets.DEFAULT_STORE, ref, parked.parkingId).assert().isEqualTo(RetryOutcome.RESOLVED)
        ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).assert().isEmpty()
    }

    @Test
    fun `operator retry re-reads log when retract null returns false with absent row`(): Unit = runBlocking {
        val log = InMemoryEventLog(2)
        val lostLog = InMemoryEventLog(2)
        val m = model()
        val (ref, v1) = commit(lostLog, m, "race-false-absent", commits = 1)
        val store = InMemorySnapshotStore()
        val ledger = InMemoryFailureLedger()
        store.save(v1.copyWith(version = 3, state = """{"total":30,"dept":"sales"}""")).written.assert().isTrue()

        val racingStore = object : SnapshotStore by store, SnapshotRebuildStore by store {
            override val rebuilds: SnapshotRebuildStore get() = this
            override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
                if (snapshot == null) {
                    // Simulate another actor deleting the row right before our retract returns false,
                    // plus a concurrent v1 commit whose save had been refused.
                    store.retract(ref, before, null)
                    commit(log, m, "race-false-absent", commits = 1)
                    return false
                }
                return store.retract(ref, before, snapshot)
            }
        }
        val maint = maintenance(log, racingStore, m, ledger).apply { prepareWithMembership() }
        store.markStale(ref).assert().isTrue()
        SnapshotTableMarks.markTable(store.rebuilds, TYPE, checkNotNull(store.table(TYPE)))
        maint.maintain()

        val parked = ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)).single()
        maint.retry(SnapshotTargets.DEFAULT_STORE, ref, parked.parkingId).assert().isEqualTo(RetryOutcome.RESOLVED)
        val saved = checkNotNull(store.load(ref))
        saved.version.assert().isEqualTo(1)
        saved.state.assert().contains("\"total\":10")
    }

    private companion object {
        const val CONTEXT = "shop"
        val TYPE = AggregateType(CONTEXT, "counter")
        val GROUP = LeaseGroup.of("shop-service", CONTEXT)
    }
}
