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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies that [SnapshotSubscription] never remembers a version or lets its entry pass when a refused save, mismatch
 * rewrite, or higher-epoch stale mark finds the row missing or moved back, unless the table is recorded removed or the
 * row is of a newer state revision; that it remembers no higher version than the one it handled; and that nothing
 * passes while model membership is not held.
 */
class RefusedSnapshotSaveTest : SnapshotSubscriptionFixtures() {
    private val now = System.currentTimeMillis()
    private val lostCreator = Operator("lost-creator", "t")

    private class MovingStore(val backing: InMemorySnapshotStore = InMemorySnapshotStore()) :
        SnapshotStore by backing {
        val saveCalls = AtomicInteger()
        val loadCalls = AtomicInteger()
        val tableReads = AtomicInteger()

        /** Runs on each snapshot asked to be saved, before the store decides on it. */
        @Volatile
        var beforeSave: (suspend (SnapshotRecord) -> Unit)? = null

        @Volatile
        var afterRefusedSave: (suspend (SnapshotRecord) -> Unit)? = null

        @Volatile
        var beforeRewrite: (suspend (SnapshotRecord, SnapshotTag) -> Unit)? = null

        @Volatile
        var beforeMarkStale: (suspend (AggregateRef) -> Unit)? = null

        @Volatile
        var onLoad: (suspend (AggregateRef) -> Unit)? = null

        @Volatile
        var onTable: (suspend () -> Unit)? = null

        @Volatile
        var removedTable = false

        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by backing.rebuilds {
            override suspend fun table(type: AggregateType): SnapshotTable? {
                tableReads.incrementAndGet()
                onTable?.invoke()
                val existing = backing.rebuilds.table(type)
                return if (removedTable) {
                    (existing ?: SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION))
                        .copyWith(removed = true)
                } else {
                    existing
                }
            }

            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                beforeRewrite?.invoke(snapshot, before)
                if (removedTable) return false
                return backing.rebuilds.rewrite(snapshot, before)
            }

            override suspend fun markStale(ref: AggregateRef): Boolean {
                beforeMarkStale?.invoke(ref)
                if (removedTable) return false
                return backing.rebuilds.markStale(ref)
            }
        }

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            saveCalls.incrementAndGet()
            beforeSave?.invoke(snapshot)
            val outcome = if (removedTable) SnapshotSaveOutcome.Refused else backing.save(snapshot)
            if (!outcome.written) {
                afterRefusedSave?.invoke(snapshot)
            }
            return outcome
        }

        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> {
            saveCalls.addAndGet(snapshots.size)
            snapshots.forEach { beforeSave?.invoke(it) }
            val outcomes = if (removedTable) {
                snapshots.map { SnapshotSaveOutcome.Refused }
            } else {
                backing.saveAll(snapshots)
            }
            snapshots.forEachIndexed { index, snapshot ->
                if (!outcomes[index].written) {
                    afterRefusedSave?.invoke(snapshot)
                }
            }
            return outcomes
        }

        override suspend fun load(ref: AggregateRef): SnapshotRecord? {
            loadCalls.incrementAndGet()
            onLoad?.invoke(ref)
            return if (removedTable) null else backing.load(ref)
        }

        override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
            loadCalls.addAndGet(refs.size)
            refs.forEach { onLoad?.invoke(it) }
            return if (removedTable) emptyMap() else backing.loadAll(refs)
        }
    }

    /** One attempt an entry: a failure that is not systemic parks at once, so only a systemic one is retried. */
    private fun fastOptions(): SubscriptionOptions {
        val base = testOptions(maxAttempts = 1)
        return SubscriptionOptions(
            maxInFlight = base.maxInFlight,
            retry = base.retry,
            checkpointInterval = base.checkpointInterval,
            stopTimeout = base.stopTimeout,
            readRetry = base.readRetry,
            systemic = SystemicFailureOptions(
                initialBackoff = 10.milliseconds,
                maxBackoff = 50.milliseconds,
            ),
        )
    }

    private data class Harness(
        val store: MovingStore,
        val ledger: InMemoryFailureLedger,
        val subscription: SnapshotSubscription,
        val runtime: SubscriptionRuntime,
        val coordinator: WaitCoordinator,
    ) {
        /** Handles the entry of [stream] once, outside the [runtime]: a failure is thrown, and nothing retries it. */
        suspend fun handle(stream: EventStreamRecord) {
            subscription.subscription.handle(subscription.subscription.decoder.decode(stream, null, null))
        }
    }

    private fun harness(
        model: AggregateModel<Counter> = counter,
        epochOf: ((AggregateType) -> Int)? = { 1 },
        membershipHeld: () -> Boolean = { true },
    ): Harness {
        val moving = MovingStore()
        val ledger = InMemoryFailureLedger()
        val subKernel = Kernel(log, codec, snapshots = moving)
        val sub = SnapshotSubscription(
            "shop",
            listOf(model),
            moving,
            subKernel,
            log,
            codec,
            epochOf = epochOf,
            membershipHeld = membershipHeld,
        )
        val rt = SubscriptionRuntime(
            testGroup("shop"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(sub.subscription),
            fastOptions(),
            signals = signals,
        ).also { runtimes += it }
        val exec = Executor(subKernel, views = sub.views)
        val coord = WaitCoordinator(exec, registry, rt, signals, origin, WaitOptions())
        return Harness(moving, ledger, sub, rt, coord)
    }

    private suspend fun claimTable(moving: MovingStore, revision: Int = 1, epoch: Int = 1) {
        moving.backing.rebuilds.replace(
            counter.type,
            null,
            SnapshotTable.of(revision = revision, epoch = epoch, fill = SnapshotFill.SUBSCRIPTION),
        ).assert().isTrue()
    }

    private fun lostSnapshot(
        version: Int,
        total: Int,
        epoch: Int = 1,
        model: AggregateModel<Counter> = counter,
    ): SnapshotRecord = codec.snapshotOf(
        model,
        ref("a"),
        Counter().apply { this.total = total },
        version,
        Scope.NONE,
        firstEventTime = now - 9_000L,
        lastEventTime = now - 3_000L,
        appendId = "append-lost-$version",
        operator = lostCreator,
        firstOperator = lostCreator,
    ).copyWith(epoch = epoch)

    /** Has [moving] hold [lost] just before it first decides on a save of [version]: never in a race with the tail. */
    private fun plantBeforeSaveOf(version: Int, moving: MovingStore, lost: SnapshotRecord) {
        val planted = AtomicBoolean(false)
        moving.beforeSave = { snapshot ->
            if (snapshot.version == version && planted.compareAndSet(false, true)) {
                moving.backing.save(lost).written.assert().isTrue()
            }
        }
    }

    private suspend fun retractRow(moving: MovingStore, target: SnapshotRecord?) {
        moving.backing.rebuilds.markStale(ref("a")).assert().isTrue()
        val marked = moving.backing.load(ref("a"))!!
        moving.backing.rebuilds.retract(ref("a"), marked.tag, target).assert().isTrue()
    }

    /** What a rebuild does with a row ahead of its log: moves it back to [target], confirms it, seals the table. */
    private suspend fun rebuildTo(moving: MovingStore, target: SnapshotRecord) {
        val rebuilds = moving.backing.rebuilds
        SnapshotTableMarks.markTable(rebuilds, counter.type).assert().isNotNull()
        retractRow(moving, target)
        rebuilds.rewrite(target, moving.backing.load(ref("a"))!!.tag).assert().isTrue()
        val marked = rebuilds.table(counter.type)!!
        rebuilds.replace(counter.type, marked, marked.finished()).assert().isTrue()
        moving.backing.load(ref("a"))!!.staleVersion.assert().isNull()
    }

    /** Commits [versions] versions of counter `a`, each adding one, on a node whose views no [harness] shares. */
    private suspend fun committed(versions: Int): List<EventStreamRecord> {
        repeat(versions) { executor.execute(counter, add("a", wait = WaitPlan.COMMITTED)) }
        return log.read(ref("a"), 1, versions).toList()
    }

    /** The snapshot of [stream], one of [committed]'s, that matches the log. */
    private fun loggedSnapshot(
        stream: EventStreamRecord,
        epoch: Int = 1,
        model: AggregateModel<Counter> = counter,
    ): SnapshotRecord = codec.snapshotOf(
        model,
        stream.ref,
        Counter().apply { total = stream.version },
        stream.version,
        stream.scope,
        firstEventTime = stream.commitTime,
        lastEventTime = stream.commitTime,
        appendId = stream.appendId,
        epoch = epoch,
    )

    /** [moving] holds counter `a` at [version], in the state its log tells. */
    private suspend fun assertLogged(moving: MovingStore, version: Int) {
        val stored = moving.backing.load(ref("a"))!!
        stored.version.assert().isEqualTo(version)
        stored.state.assert().isEqualTo("""{"total":$version}""")
    }

    private fun counterAtRevision(revision: Int): AggregateModel<Counter> = aggregate<Counter>("shop", "counter") {
        stateRevision(revision)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private fun subscriptionId() = SubscriptionId("shop", SystemSubscriptions.SNAPSHOT)

    @Test
    fun `row deleted between refused save and re-read stores snapshot before entry handled and wait ends`(): Unit =
        runBlocking {
            val h = harness()
            claimTable(h.store)
            val deleted = AtomicBoolean(false)
            plantBeforeSaveOf(version = 1, h.store, lostSnapshot(version = 5, total = 500))
            h.store.afterRefusedSave = {
                if (deleted.compareAndSet(false, true)) {
                    retractRow(h.store, target = null)
                }
            }
            h.runtime.start(setOf(0))

            h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            val stream1 = log.read(ref("a"), 1, 1).toList().single()
            h.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream1).assert().isTrue()
            val stored = h.store.backing.load(ref("a"))
            stored.assert().isNotNull()
            stored!!.version.assert().isEqualTo(1)
            stored.state.assert().isEqualTo("""{"total":1}""")
            h.ledger.parked(subscriptionId(), ref("a")).assert().isNull()
        }

    @Test
    fun `row deleted before mismatch rewrite stores snapshot before entry handled and wait ends`(): Unit =
        runBlocking {
            val h = harness()
            claimTable(h.store)
            val deleted = AtomicBoolean(false)
            plantBeforeSaveOf(version = 1, h.store, lostSnapshot(version = 1, total = 99))
            h.store.beforeRewrite = { _, _ ->
                if (deleted.compareAndSet(false, true)) {
                    retractRow(h.store, target = null)
                }
            }
            h.runtime.start(setOf(0))

            h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            val stream1 = log.read(ref("a"), 1, 1).toList().single()
            h.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream1).assert().isTrue()
            val stored = h.store.backing.load(ref("a"))
            stored.assert().isNotNull()
            stored!!.version.assert().isEqualTo(1)
            stored.state.assert().isEqualTo("""{"total":1}""")
            h.ledger.parked(subscriptionId(), ref("a")).assert().isNull()
        }

    @Test
    fun `row deleted before stale mark under higher claim epoch stores snapshot before entry handled and wait ends`():
        Unit = runBlocking {
        val h = harness(epochOf = { 1 })
        claimTable(h.store, epoch = 2)
        val deleted = AtomicBoolean(false)
        plantBeforeSaveOf(version = 1, h.store, lostSnapshot(version = 1, total = 99, epoch = 2))
        h.store.beforeMarkStale = {
            if (deleted.compareAndSet(false, true)) {
                retractRow(h.store, target = null)
            }
        }
        h.runtime.start(setOf(0))

        h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val stream1 = log.read(ref("a"), 1, 1).toList().single()
        h.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream1).assert().isTrue()
        val stored = h.store.backing.load(ref("a"))
        stored.assert().isNotNull()
        stored!!.version.assert().isEqualTo(1)
        stored.state.assert().isEqualTo("""{"total":1}""")
        h.ledger.parked(subscriptionId(), ref("a")).assert().isNull()
    }

    @Test
    fun `row moved back to lower version after refusal stores snapshot before entry handled and wait ends`(): Unit =
        runBlocking {
            val h = harness()
            claimTable(h.store)
            h.runtime.start(setOf(0))

            h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val v1Stored = h.store.backing.load(ref("a"))!!
            v1Stored.version.assert().isEqualTo(1)

            val retracted = AtomicBoolean(false)
            plantBeforeSaveOf(version = 2, h.store, lostSnapshot(version = 5, total = 500))
            h.store.afterRefusedSave = {
                if (retracted.compareAndSet(false, true)) {
                    retractRow(h.store, target = v1Stored)
                }
            }

            h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            val stream2 = log.read(ref("a"), 2, 2).toList().single()
            h.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream2).assert().isTrue()
            val stored = h.store.backing.load(ref("a"))!!
            stored.version.assert().isEqualTo(2)
            stored.state.assert().isEqualTo("""{"total":2}""")
            stored.staleVersion.assert().isNull()
            h.ledger.parked(subscriptionId(), ref("a")).assert().isNull()
        }

    @Test
    fun `table recorded removed passes across save, rewrite, and higher-epoch stale mark without writing`(): Unit =
        runBlocking {
            // 1. save path: refused because table is recorded removed
            val h1 = harness()
            claimTable(h1.store)
            h1.store.removedTable = true
            h1.runtime.start(setOf(0))
            h1.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val stream1 = log.read(ref("a"), 1, 1).toList().single()
            h1.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream1).assert().isTrue()
            h1.store.backing.load(ref("a")).assert().isNull()
            h1.store.tableReads.get().assert().isEqualTo(1)
            // Redelivery of the remembered version makes no extra store calls.
            val savesBefore = h1.store.saveCalls.get()
            val loadsBefore = h1.store.loadCalls.get()
            val tablesBefore = h1.store.tableReads.get()
            h1.subscription.subscription.handle(h1.subscription.subscription.decoder.decode(stream1, null, null))
            h1.store.saveCalls.get().assert().isEqualTo(savesBefore)
            h1.store.loadCalls.get().assert().isEqualTo(loadsBefore)
            h1.store.tableReads.get().assert().isEqualTo(tablesBefore)
            h1.runtime.stop()

            // 2. nextMismatchTarget path: row disappears because table is recorded removed before rewrite
            val h2 = harness()
            claimTable(h2.store)
            h2.store.backing.save(lostSnapshot(version = 1, total = 99)).written.assert().isTrue()
            h2.store.beforeRewrite = { _, _ -> h2.store.removedTable = true }
            h2.store.tableReads.set(0)
            h2.subscription.subscription.handle(h2.subscription.subscription.decoder.decode(stream1, null, null))
            h2.store.tableReads.get().assert().isEqualTo(1)
            h2.store.backing.load(ref("a"))!!.state.assert().isEqualTo("""{"total":99}""")

            // 3. markHigherEpochMismatch path: markStale returns false because table is recorded removed
            val h3 = harness(epochOf = { 1 })
            claimTable(h3.store, epoch = 2)
            h3.store.backing.save(lostSnapshot(version = 1, total = 99, epoch = 2)).written.assert().isTrue()
            h3.store.beforeMarkStale = { h3.store.removedTable = true }
            h3.store.tableReads.set(0)
            h3.subscription.subscription.handle(h3.subscription.subscription.decoder.decode(stream1, null, null))
            h3.store.tableReads.get().assert().isEqualTo(1)
            h3.store.backing.load(ref("a"))!!.staleVersion.assert().isNull()
        }

    @Test
    fun `lower version refused by a row of a newer state revision passes once without retry`(): Unit = runBlocking {
        val rev2 = counterAtRevision(2)
        // Case 6a: stored v1 at rev 2 refuses incoming v2 at rev 1 -> passes once, marks stale, no retry.
        val h1 = harness(model = counter)
        claimTable(h1.store, revision = 2, epoch = 2)
        h1.store.backing.save(lostSnapshot(version = 1, total = 10, epoch = 2, model = rev2)).written.assert().isTrue()
        h1.runtime.start(setOf(0))

        // Commit v1 (handled first so v1's save is excluded), then v2 is refused by v1@rev2 (newer state revision).
        h1.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        h1.store.saveCalls.set(0)
        val marksBefore = h1.store.backing.rebuilds.table(counter.type)!!.marks
        h1.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        val stream2 = log.read(ref("a"), 2, 2).toList().single()
        h1.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream2).assert().isTrue()
        // Saved once (no retry loop): the row stays at rev 2, marked stale at 2, and the refusal marked its table once.
        h1.store.saveCalls.get().assert().isEqualTo(1)
        h1.store.backing.rebuilds.table(counter.type)!!.let {
            it.rebuilding.assert().isTrue()
            it.marks.assert().isEqualTo(marksBefore + 1)
        }
        h1.store.backing.load(ref("a"))!!.let {
            it.version.assert().isEqualTo(1)
            it.stateRevision.assert().isEqualTo(2)
            it.staleVersion.assert().isEqualTo(2)
        }
        h1.ledger.parked(subscriptionId(), ref("a")).assert().isNull()
        h1.runtime.stop()

        // Case 6b: lost v5 at rev 2 refuses v2 at rev 1, then retracted to v1 at rev 2 (staleVersion = 1, not covering v2)
        // -> first attempt fails with StorageUnavailableException so the retry raises staleVersion = 2 and marks rebuilding.
        val h2 = harness(model = counter)
        claimTable(h2.store, revision = 2, epoch = 2)
        val v1Rev2 = lostSnapshot(version = 1, total = 10, epoch = 2, model = rev2)
        val h2Exec = Executor(Kernel(log, codec, snapshots = h2.store), views = h2.subscription.views)
        h2Exec.execute(counter, add("b", wait = WaitPlan.COMMITTED))
        val streamB2 = (h2Exec.execute(counter, add("b", wait = WaitPlan.COMMITTED)) as CommandOutcome.Committed).stream
        val refB = ref("b")
        val v5BRev2 = lostSnapshot(version = 5, total = 500, epoch = 2, model = rev2).copyWith(ref = refB)
        val v1BRev2 = v1Rev2.copyWith(ref = refB)
        h2.store.backing.save(v5BRev2).written.assert().isTrue()
        val retracted = AtomicBoolean(false)
        h2.store.afterRefusedSave = {
            if (retracted.compareAndSet(false, true)) {
                h2.store.backing.rebuilds.markStale(refB).assert().isTrue()
                val marked = h2.store.backing.load(refB)!!
                h2.store.backing.rebuilds.retract(refB, marked.tag, v1BRev2).assert().isTrue()
            }
        }
        h2.store.saveCalls.set(0)
        assertThrows<StorageUnavailableException> {
            h2.subscription.subscription.handle(h2.subscription.subscription.decoder.decode(streamB2, null, null))
        }
        h2.store.backing.load(refB)!!.staleVersion.assert().isEqualTo(1)
        h2.subscription.subscription.handle(h2.subscription.subscription.decoder.decode(streamB2, null, null))
        h2.store.saveCalls.get().assert().isEqualTo(2)
        h2.store.backing.rebuilds.table(counter.type)!!.rebuilding.assert().isTrue()
        h2.store.backing.load(refB)!!.let {
            it.version.assert().isEqualTo(1)
            it.stateRevision.assert().isEqualTo(2)
            it.staleVersion.assert().isEqualTo(2)
        }
    }

    @Test
    fun `accepted save makes no extra store load or table read`(): Unit = runBlocking {
        val h = harness()
        claimTable(h.store)
        h.store.loadCalls.set(0)
        h.store.tableReads.set(0)
        h.runtime.start(setOf(0))

        h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // The one load is the executor's, of a new aggregate; the subscription reads the view, and nothing of the store.
        h.store.loadCalls.get().assert().isEqualTo(1)
        h.store.tableReads.get().assert().isZero()
        h.store.backing.load(ref("a"))!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `retried entry that loaded a higher row fails and retries when that row is deleted after refusal`(): Unit =
        runBlocking {
            val h = harness()
            claimTable(h.store)
            val exec = Executor(Kernel(log, codec, snapshots = h.store), views = h.subscription.views)
            val stream1 = (
                exec.execute(
                    counter,
                    add("a", wait = WaitPlan.COMMITTED)
                ) as CommandOutcome.Committed
                ).stream
            val stream2 = (
                exec.execute(
                    counter,
                    add("a", wait = WaitPlan.COMMITTED)
                ) as CommandOutcome.Committed
                ).stream
            h.subscription.subscription.handle(h.subscription.subscription.decoder.decode(stream2, null, null))
            h.store.backing.load(ref("a"))!!.version.assert().isEqualTo(2)

            val deleted = AtomicBoolean(false)
            h.store.afterRefusedSave = {
                if (deleted.compareAndSet(false, true)) {
                    retractRow(h.store, target = null)
                }
            }
            val retriedEntry = h.subscription.subscription.decoder.decode(stream1, null, null).copy(retried = true)
            assertThrows<StorageUnavailableException> {
                h.subscription.subscription.handle(retriedEntry)
            }
            h.store.backing.load(ref("a")).assert().isNull()

            h.subscription.subscription.handle(retriedEntry)
            h.store.backing.load(ref("a"))!!.let {
                it.version.assert().isEqualTo(1)
                it.state.assert().isEqualTo("""{"total":1}""")
            }
        }

    @Test
    fun `refused save over a higher version that stays passes without reading table record`(): Unit = runBlocking {
        val h = harness()
        claimTable(h.store)
        val exec = Executor(Kernel(log, codec, snapshots = h.store), views = h.subscription.views)
        exec.execute(counter, add("a", wait = WaitPlan.COMMITTED))
        val stream2 = (exec.execute(counter, add("a", wait = WaitPlan.COMMITTED)) as CommandOutcome.Committed).stream
        h.store.backing.save(lostSnapshot(version = 5, total = 500)).written.assert().isTrue()
        h.store.loadCalls.set(0)
        h.store.tableReads.set(0)

        h.subscription.subscription.handle(h.subscription.subscription.decoder.decode(stream2, null, null))
        h.store.loadCalls.get().assert().isEqualTo(1)
        h.store.tableReads.get().assert().isZero()
        h.store.backing.load(ref("a"))!!.version.assert().isEqualTo(5)
    }

    @Test
    fun `membership loss during post-refusal re-read fails with StorageUnavailableException`(): Unit = runBlocking {
        val held = AtomicBoolean(true)
        val h = harness(membershipHeld = { held.get() })
        claimTable(h.store)
        h.store.backing.save(lostSnapshot(version = 5, total = 500)).written.assert().isTrue()
        h.store.onLoad = { held.set(false) }

        val exec = Executor(Kernel(log, codec, snapshots = h.store), views = h.subscription.views)
        // Execute v1 on a clean log while store holds v5 (kernel rejects v5 ahead of log and replays empty -> appends v1).
        exec.execute(counter, add("a", wait = WaitPlan.COMMITTED))
        val stream1 = log.read(ref("a"), 1, 1).toList().single()
        held.set(true)

        assertThrows<StorageUnavailableException> {
            h.subscription.subscription.handle(h.subscription.subscription.decoder.decode(stream1, null, null))
        }
    }

    @Test
    fun `membership loss during mismatch reload remembers neither a higher row nor a matching one`(): Unit =
        runBlocking {
            val stream1 =
                (executor.execute(counter, add("a", wait = WaitPlan.COMMITTED)) as CommandOutcome.Committed).stream
            // What another writer leaves just before the rewrite: a later version, or the log's own of a newer claim.
            listOf<(SnapshotRecord) -> SnapshotRecord>(
                { it.copyWith(version = 2) },
                { it.copyWith(epoch = 2) },
            ).forEach { left ->
                val held = AtomicBoolean(true)
                val h = harness(membershipHeld = { held.get() })
                claimTable(h.store)
                h.store.backing.save(lostSnapshot(version = 1, total = 99)).written.assert().isTrue()
                h.store.beforeRewrite = { snapshot, before ->
                    h.store.backing.rebuilds.rewrite(left(snapshot), before).assert().isTrue()
                    h.store.onLoad = { held.set(false) }
                }
                val entry = h.subscription.subscription.decoder.decode(stream1, null, null)
                assertThrows<StorageUnavailableException> {
                    h.subscription.subscription.handle(entry)
                }

                // Nothing was remembered: with membership back, the entry asks the store again.
                h.store.onLoad = null
                held.set(true)
                h.store.loadCalls.set(0)
                h.subscription.subscription.handle(entry)
                h.store.loadCalls.get().assert().isEqualTo(1)
            }
        }

    @Test
    fun `missing row of a table without a record fails and names the refused snapshot`(): Unit = runBlocking {
        val h = harness()
        plantBeforeSaveOf(version = 1, h.store, lostSnapshot(version = 5, total = 500))
        h.store.afterRefusedSave = { retractRow(h.store, target = null) }
        val exec = Executor(Kernel(log, codec, snapshots = h.store), views = h.subscription.views)
        val stream1 = (exec.execute(counter, add("a", wait = WaitPlan.COMMITTED)) as CommandOutcome.Committed).stream

        val failure = assertThrows<StorageUnavailableException> {
            h.subscription.subscription.handle(h.subscription.subscription.decoder.decode(stream1, null, null))
        }
        failure.message.assert().contains(ref("a").toString(), "version 1")
        h.store.tableReads.get().assert().isEqualTo(1)
    }

    @Test
    fun `row moved back to lower version after refusal fails the entry, and its retry stores the snapshot`(): Unit =
        runBlocking {
            val (stream1, stream2) = committed(2)
            val h = harness()
            claimTable(h.store)
            h.handle(stream1)
            plantBeforeSaveOf(version = 2, h.store, lostSnapshot(version = 5, total = 500))
            h.store.afterRefusedSave = { retractRow(h.store, target = loggedSnapshot(stream1)) }

            val failure = assertThrows<StorageUnavailableException> { h.handle(stream2) }
            failure.message.assert().contains(ref("a").toString(), "version 1", "version 2")
            assertLogged(h.store, version = 1)

            h.handle(stream2)
            assertLogged(h.store, version = 2)
        }

    @Test
    fun `higher row passed over and then moved back does not keep the next commit from being stored`(): Unit =
        runBlocking {
            val (_, stream2) = committed(2)
            val h = harness()
            claimTable(h.store)
            h.store.backing.save(lostSnapshot(version = 5, total = 500)).written.assert().isTrue()
            h.runtime.start(setOf(0))
            eventually { h.runtime.hasHandled(SystemSubscriptions.SNAPSHOT, stream2) }
            // Passed over without a view: the higher row is there, and nothing was offered to the store.
            h.store.saveCalls.get().assert().isZero()
            rebuildTo(h.store, loggedSnapshot(stream2))

            h.coordinator.execute(counter, add("a", wait = WaitPlan.SNAPSHOT)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            assertLogged(h.store, version = 3)
            h.ledger.parked(subscriptionId(), ref("a")).assert().isNull()
        }

    @Test
    fun `higher row met by a mismatch rewrite and then moved back does not keep the next version from being stored`():
        Unit = runBlocking {
        val (stream1, stream2) = committed(2)
        val h = harness()
        claimTable(h.store)
        h.store.backing.save(lostSnapshot(version = 1, total = 99)).written.assert().isTrue()
        h.store.beforeRewrite = { _, before ->
            h.store.backing.rebuilds.rewrite(lostSnapshot(version = 5, total = 500), before).assert().isTrue()
        }
        h.handle(stream1)
        h.store.backing.load(ref("a"))!!.version.assert().isEqualTo(5)
        rebuildTo(h.store, loggedSnapshot(stream1))

        h.handle(stream2)
        assertLogged(h.store, version = 2)
    }

    @Test
    fun `row moved back before its stale mark fails the entry, and its retry stores the snapshot`(): Unit =
        runBlocking {
            val (stream1, stream2) = committed(2)
            val h = harness(epochOf = { 1 })
            claimTable(h.store, epoch = 2)
            h.store.backing.save(lostSnapshot(version = 2, total = 99, epoch = 2)).written.assert().isTrue()
            h.store.beforeMarkStale = { retractRow(h.store, target = loggedSnapshot(stream1, epoch = 2)) }

            assertThrows<StorageUnavailableException> { h.handle(stream2) }
            // The mark was made, on the row moved back.
            h.store.backing.rebuilds.table(counter.type)!!.rebuilding.assert().isTrue()
            assertLogged(h.store, version = 1)

            h.handle(stream2)
            assertLogged(h.store, version = 2)
        }

    @Test
    fun `row moved back to a newer state revision before its stale mark retries once to mark the entry version`():
        Unit = runBlocking {
        val (stream1, stream2) = committed(2)
        val h = harness(epochOf = { 1 })
        claimTable(h.store, revision = 2, epoch = 2)
        h.store.backing.save(lostSnapshot(version = 2, total = 99, epoch = 2)).written.assert().isTrue()
        val retracted = AtomicBoolean(false)
        h.store.beforeMarkStale = {
            if (retracted.compareAndSet(false, true)) {
                retractRow(h.store, target = loggedSnapshot(stream1, epoch = 2, model = counterAtRevision(2)))
            }
        }

        assertThrows<StorageUnavailableException> { h.handle(stream2) }
        h.handle(stream2)
        h.store.backing.rebuilds.table(counter.type)!!.rebuilding.assert().isTrue()
        assertPassedOverNewerRevision(h, stream2)
    }

    @Test
    fun `row moved back to a newer state revision before its mismatch rewrite retries once to mark the entry version`():
        Unit = runBlocking {
        val (stream1, stream2) = committed(2)
        val h = harness()
        claimTable(h.store, revision = 2)
        h.store.backing.save(lostSnapshot(version = 2, total = 99)).written.assert().isTrue()
        val retracted = AtomicBoolean(false)
        h.store.beforeRewrite = { _, _ ->
            if (retracted.compareAndSet(false, true)) {
                retractRow(h.store, target = loggedSnapshot(stream1, model = counterAtRevision(2)))
            }
        }

        assertThrows<StorageUnavailableException> { h.handle(stream2) }
        h.handle(stream2)
        h.store.backing.rebuilds.table(counter.type)!!.rebuilding.assert().isTrue()
        assertPassedOverNewerRevision(h, stream2)
    }

    /** [stream], version 2, passed over the row of version 1 at state revision 2, stale at 2 for its rebuild. */
    private suspend fun assertPassedOverNewerRevision(h: Harness, stream: EventStreamRecord) {
        assertLogged(h.store, version = 1)
        h.store.backing.load(ref("a"))!!.let {
            it.stateRevision.assert().isEqualTo(2)
            it.staleVersion.assert().isEqualTo(2)
        }
        h.store.loadCalls.set(0)
        h.store.saveCalls.set(0)
        h.handle(stream)
        h.store.loadCalls.get().assert().isZero()
        h.store.saveCalls.get().assert().isZero()
    }

    @Test
    fun `row moved back at the same state revision before its mismatch rewrite fails, and the retry stores`(): Unit =
        runBlocking {
            val (stream1, stream2) = committed(2)
            val h = harness()
            claimTable(h.store)
            h.store.backing.save(lostSnapshot(version = 2, total = 99)).written.assert().isTrue()
            h.store.beforeRewrite = { _, _ -> retractRow(h.store, target = loggedSnapshot(stream1)) }

            assertThrows<StorageUnavailableException> { h.handle(stream2) }
            assertLogged(h.store, version = 1)

            h.handle(stream2)
            assertLogged(h.store, version = 2)
        }

    @Test
    fun `membership loss while the table of a stale stored row is marked fails and remembers nothing`(): Unit =
        runBlocking {
            val stream1 = committed(1).single()
            val held = AtomicBoolean(true)
            val h = harness(membershipHeld = { held.get() })
            claimTable(h.store)
            h.store.backing.save(loggedSnapshot(stream1)).written.assert().isTrue()
            h.store.backing.rebuilds.markStale(ref("a")).assert().isTrue()
            h.store.onTable = { held.set(false) }

            assertThrows<StorageUnavailableException> { h.handle(stream1) }
            // Marked, so membership was held up to there.
            h.store.backing.rebuilds.table(counter.type)!!.rebuilding.assert().isTrue()

            h.store.onTable = null
            held.set(true)
            h.store.loadCalls.set(0)
            // Not remembered: the store is asked again, and no more once the entry has passed.
            repeat(2) { h.handle(stream1) }
            h.store.loadCalls.get().assert().isEqualTo(1)
        }

    @Test
    fun `remembered version passes again only while membership is held`(): Unit = runBlocking {
        val stream1 = committed(1).single()
        val held = AtomicBoolean(true)
        val h = harness(membershipHeld = { held.get() })
        claimTable(h.store)
        h.handle(stream1)
        assertLogged(h.store, version = 1)
        h.store.loadCalls.set(0)
        h.store.saveCalls.set(0)

        held.set(false)
        assertThrows<StorageUnavailableException> { h.handle(stream1) }
        held.set(true)
        h.handle(stream1)
        // Remembered all along: neither asked anything of the store.
        h.store.loadCalls.get().assert().isZero()
        h.store.saveCalls.get().assert().isZero()
    }
}
