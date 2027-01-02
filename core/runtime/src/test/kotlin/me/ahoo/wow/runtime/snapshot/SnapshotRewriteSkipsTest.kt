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
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.hours

/**
 * A snapshot a rebuild cannot rewrite: one whose history does not replay is parked under `wow.snapshot.rewrite`, the
 * rebuild goes on, and the table is rebuilt once only such snapshots are left; a read or a rewrite a retry may change
 * stops the run; an operator retries or skips the parked one.
 */
class SnapshotRewriteSkipsTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    /**
     * The counter at [revision]; [poisoned], an amount of [POISON] no longer replays, as after a broken upgrade, failing
     * with an `Error` of the application's code when [error], an exception otherwise.
     */
    private fun model(revision: Int, poisoned: Boolean = false, error: Boolean = false): AggregateModel<Counter> =
        aggregate<Counter>(CONTEXT, "counter") {
            stateRevision(revision)
            initial { Counter() }
            decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
            evolve<Added> {
                if (poisoned && error && it.amount == POISON) {
                    throw NotImplementedError("No amount is $POISON any more.")
                }
                check(!poisoned || it.amount != POISON) { "No amount is $POISON any more." }
                total += it.amount
            }
        }

    private val log = InMemoryEventLog(2)
    private val codec = EventCodec()
    private val kernel = Kernel(log, codec)
    private val leases = InMemoryLeaseStore()
    private val ledger = InMemoryFailureLedger()
    private val type = AggregateType(CONTEXT, "counter")
    private val parked = SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)
    private val observed = ArrayList<ObservedEvent>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    /** [memory], whose rewrites of the aggregate `b` fail with [failure] while it is set. */
    private class Faulty(val memory: InMemorySnapshotStore = InMemorySnapshotStore()) : SnapshotStore by memory {
        var failure: Exception? = null

        override val rebuilds = object : SnapshotRebuildStore by memory {
            override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                failure?.takeIf { snapshot.ref.id == "b" }?.let { throw it }
                return memory.rewrite(snapshot, before)
            }
        }
    }

    private fun maintenance(
        model: AggregateModel<Counter>,
        store: SnapshotStore,
        skips: Boolean = true,
        with: MaintenanceSkips? = null,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node",
        listOf(model),
        SnapshotTargets.single(store),
        kernel,
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        skips = (with ?: skipsOf(Work.SNAPSHOT_REWRITE).takeIf { skips })
            ?.let { mapOf(SnapshotTargets.DEFAULT_STORE to it) }
            .orEmpty(),
    )

    private fun skipsOf(work: Work, subscriptionName: String = MaintenanceSkips.subscriptionOf(work)) =
        MaintenanceSkips(
            CONTEXT,
            work,
            { SkipLedger(ledger, 2) },
            FailureClassification.DEFAULT,
            observer,
            subscriptionName = subscriptionName,
        )

    /** The snapshots of `a`, `b` and `c`, committed and stored at revision 1; `b`'s history holds a [POISON]. */
    private suspend fun stored(store: SnapshotStore): List<AggregateRef> = listOf("a" to 1, "b" to POISON, "c" to 2)
        .map { (id, amount) ->
            val ref = type.ref("tenant", id)
            kernel.execute(model(1), Command("c-$id", "r-$id", ref, Add(amount)))
            store.save(codec.snapshotOf(model(1), ref, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
            ref
        }

    private fun skipped() = observed.filterIsInstance<ObservedEvent.MaintenanceSkipped>()

    @Test
    fun `a snapshot whose history does not replay should be parked, and the table rebuilt once only it is left`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val (a, b, c) = stored(store)
            val maintenance = maintenance(model(2, poisoned = true), store)
            maintenance.prepareWithMembership()
            // Caught up with the log: what keeps the type rebuilding is the table's rebuild alone.
            store.table(type)!!.let { store.replace(type, it, it.filled()).assert().isTrue() }
            maintenance.rebuilding(type).assert().isTrue()

            maintenance.maintain()

            store.load(a)!!.stateRevision.assert().isEqualTo(2)
            store.load(c)!!.stateRevision.assert().isEqualTo(2)
            // Left as stored, still pending: what a query reads of it, as of any snapshot not rewritten yet.
            store.load(b)!!.stateRevision.assert().isEqualTo(1)
            val epoch = checkNotNull(store.table(type)).epoch
            store.pending(type, epoch, limit = 10).map { it.ref }.assert().containsExactly(b)
            store.table(type)!!.rebuilding.assert().isFalse()
            maintenance.rebuilding(type).assert().isFalse()
            ledger.parked(parked, b)!!.reason.assert().startsWith("Its history did not replay: ")
                .doesNotContain("$POISON")
            skipped().map { it.type to it.work }.assert().containsExactly(type to Work.SNAPSHOT_REWRITE)
        }

    @Test
    fun `an id of a rebuild request whose history does not replay should be parked, and the others rebuilt`(): Unit =
        runBlocking {
            // #6759: the request's ids are rebuilt one after another; one that does not replay stopped the others, and
            // the request instance parked, holding back every later request to it.
            val store = InMemorySnapshotStore()
            val (a, b, c) = stored(store)
            val maintenance = maintenance(model(2, poisoned = true), store)
            maintenance.membership.heartbeat()
            maintenance.prepareWithMembership()
            maintenance.rebuildSubscription.handle(SubscribedEntry(rebuildRequest("b", "c"), null, emptyList()))
            store.load(c)!!.stateRevision.assert().isEqualTo(2)
            store.load(b)!!.stateRevision.assert().isEqualTo(1)
            ledger.parked(parked, b)!!.reason.assert().startsWith("Its history did not replay: ")
            // Not named by the request: left as it was.
            store.load(a)!!.stateRevision.assert().isEqualTo(1)
        }

    @Test
    fun `a snapshot whose replay meets an error of the application's code should be parked as one that does not replay`():
        Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val (a, b, c) = stored(store)
        val maintenance = maintenance(model(2, poisoned = true, error = true), store)
        maintenance.prepareWithMembership()
        store.table(type)!!.let { store.replace(type, it, it.filled()).assert().isTrue() }

        maintenance.maintain()

        store.load(a)!!.stateRevision.assert().isEqualTo(2)
        store.load(c)!!.stateRevision.assert().isEqualTo(2)
        store.load(b)!!.stateRevision.assert().isEqualTo(1)
        store.table(type)!!.rebuilding.assert().isFalse()
        ledger.parked(parked, b)!!.reason.assert().startsWith("Its history did not replay: ")
            .doesNotContain("$POISON")
    }

    @Test
    fun `a rewrite a retry may change should stop the run, parking nothing and leaving the table rebuilding`(): Unit =
        runBlocking {
            val store = Faulty()
            val (_, b) = stored(store)
            val maintenance = maintenance(model(2), store)
            maintenance.prepareWithMembership()
            store.failure = StorageUnavailableException("The snapshot store is down.")

            assertThrows<RoundFailure> { runBlocking { maintenance.maintain() } }.cause.assert()
                .isInstanceOf(StorageUnavailableException::class.java)

            store.memory.table(type)!!.rebuilding.assert().isTrue()
            ledger.count(parked, 10).assert().isZero()
            skipped().assert().isEmpty()
            store.failure = null
            maintenance.maintain()
            maintenance.maintain()
            store.memory.load(b)!!.stateRevision.assert().isEqualTo(2)
            store.memory.table(type)!!.rebuilding.assert().isFalse()
        }

    @Test
    fun `an operator's retry should rewrite the snapshot at the current revision once it replays, and resolve it`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val (_, b) = stored(store)
            maintenance(model(2, poisoned = true), store).apply {
                membership.heartbeat()
                prepareWithMembership()
            }.maintain()

            maintenance(model(2, poisoned = true), store).apply { membership.heartbeat() }
                .retry(SnapshotTargets.DEFAULT_STORE, b, parkingId = null).assert().isEqualTo(RetryOutcome.PARKED)
            (ledger.parked(parked, b) != null).assert().isTrue()

            // A deployment whose model replays the history again, at the table's revision.
            maintenance(model(2), store).apply { membership.heartbeat() }
                .retry(SnapshotTargets.DEFAULT_STORE, b, parkingId = null).assert().isEqualTo(RetryOutcome.RESOLVED)
            (ledger.parked(parked, b) != null).assert().isFalse()
            store.load(b)!!.stateRevision.assert().isEqualTo(2)
            store.load(b)!!.state.assert().contains("\"total\":$POISON")
            val epoch = checkNotNull(store.table(type)).epoch
            store.pending(type, epoch, limit = 10).assert().isEmpty()
        }

    @Test
    fun `a retry on a node of another revision should leave the rewrite to the table's revision, which resolves it`():
        Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val (_, b) = stored(store)
        maintenance(model(2, poisoned = true), store).apply {
            membership.heartbeat()
            prepareWithMembership()
        }.maintain()

        maintenance(model(1), store).apply { membership.heartbeat() }
            .retry(SnapshotTargets.DEFAULT_STORE, b, parkingId = null).assert().isEqualTo(RetryOutcome.PARKED)
        (ledger.parked(parked, b) != null).assert().isTrue()
        store.table(type)!!.rebuilding.assert().isTrue()

        val fixed = maintenance(model(2), store)
        fixed.maintain()
        (ledger.parked(parked, b) != null).assert().isFalse()
        store.load(b)!!.stateRevision.assert().isEqualTo(2)
    }

    @Test
    fun `an operator's skip should resolve the entry, and nothing should take the snapshot for rewritten`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val (_, b) = stored(store)
            val maintenance = maintenance(model(2, poisoned = true), store)
            maintenance.prepareWithMembership()
            maintenance.maintain()

            checkNotNull(maintenance.skips[SnapshotTargets.DEFAULT_STORE]).skip(b).assert().isTrue()

            (ledger.parked(parked, b) != null).assert().isFalse()
            store.load(b)!!.stateRevision.assert().isEqualTo(1)
            val epoch = checkNotNull(store.table(type)).epoch
            store.pending(type, epoch, limit = 10).map { it.ref }.assert().containsExactly(b)
            skipped().assert().hasSize(1)
        }

    @Test
    fun `a snapshot the log holds nothing of should be parked, and the table rebuilt`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val ghost = SnapshotRecord(type.ref("tenant", "ghost"), 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(ghost)
        val maintenance = maintenance(model(2), store)
        maintenance.prepareWithMembership()

        maintenance.maintain()

        store.load(ghost.ref).assert().isEqualTo(ghost)
        store.table(type)!!.rebuilding.assert().isFalse()
        ledger.parked(parked, ghost.ref)!!.reason.assert().isEqualTo("The log holds no stream of it.")
        skipped().assert().hasSize(1)
    }

    @Test
    fun `a snapshot with no stream whose type has no ledger should be left pending, the table rebuilding`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val ghost = SnapshotRecord(type.ref("tenant", "ghost"), 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
            store.save(ghost)
            val unledgered = MaintenanceSkips(CONTEXT, Work.SNAPSHOT_REWRITE, { null })
            val maintenance = maintenance(model(2), store, skips = false, with = unledgered)
            maintenance.prepareWithMembership()

            maintenance.maintain()

            store.table(type)!!.rebuilding.assert().isTrue()
            ledger.count(parked, 10).assert().isZero()
        }

    @Test
    fun `an operator's retry of a type it does not keep, or without skips, should resolve nothing`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            maintenance(model(2), store)
                .retry(SnapshotTargets.DEFAULT_STORE, AggregateType(CONTEXT, "other").ref("tenant", "a"), null)
                .assert().isEqualTo(RetryOutcome.PARKED)
            maintenance(model(2), store, skips = false)
                .retry(SnapshotTargets.DEFAULT_STORE, type.ref("tenant", "a"), null)
                .assert().isEqualTo(RetryOutcome.PARKED)
        }

    @Test
    fun `a rebuild request without skips should rebuild its ids, and stop at one whose history does not replay`():
        Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val (a, b, c) = stored(store)
        val maintenance = maintenance(model(2, poisoned = true), store, skips = false)
        maintenance.membership.heartbeat()
        maintenance.prepareWithMembership()
        maintenance.rebuildSubscription.handle(SubscribedEntry(rebuildRequest("a"), null, emptyList()))
        store.load(a)!!.stateRevision.assert().isEqualTo(2)
        // Nowhere to park it: the request fails as it did, and its subscription retries and parks it.
        val failing = SubscribedEntry(rebuildRequest("b", "c"), null, emptyList())
        assertThrows<UnreplayableHistoryException> { runBlocking { maintenance.rebuildSubscription.handle(failing) } }
        store.load(c)!!.stateRevision.assert().isEqualTo(1)
        store.load(b)!!.stateRevision.assert().isEqualTo(1)
    }

    /** An operator's request to rebuild the counters [ids], as the rebuild subscription reads it. */
    private fun rebuildRequest(vararg ids: String) = EventStreamRecord(
        ref = AggregateType(CONTEXT, SnapshotRebuilds.AGGREGATE).ref("tenant", type.name),
        version = 1,
        commandId = "c-rebuild",
        requestId = "r-rebuild",
        commandType = "$CONTEXT.${SnapshotRebuilds.AGGREGATE}.RebuildSnapshot",
        commitTime = 0L,
        events = listOf(
            EventRecord(
                SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED,
                1,
                ids.joinToString(prefix = """{"ids":[""", postfix = "]}") { "\"$it\"" },
            ),
        ),
        scope = Scope.NONE,
        appendId = "append-rebuild",
    )

    @Test
    fun `primary store rebuild success does not delete another store's snapshot rewrite skip`(): Unit = runBlocking {
        val mainStore = InMemorySnapshotStore()
        val searchStore = Faulty().apply { failure = me.ahoo.wow.spi.StorageRefusedException("bad doc") }
        val targets = SnapshotTargets(
            default = "main",
            stores = mapOf("search" to searchStore, "main" to mainStore),
            placements = mapOf(type to SnapshotPlacement(store = "main", copy = "search")),
        )
        val (_, b, _) = stored(mainStore)
        searchStore.save(codec.snapshotOf(model(1), b, Counter(), 1, Scope.NONE, 0, 0, appendId = "append-1"))
        val skipsByStore = mapOf(
            "main" to skipsOf(Work.SNAPSHOT_REWRITE, MaintenanceSkips.snapshotRewriteOf("main", "main")),
            "search" to skipsOf(Work.SNAPSHOT_REWRITE, MaintenanceSkips.snapshotRewriteOf("search", "main")),
        )
        val maintenance = snapshotMaintenanceWithMembership(
            CONTEXT,
            GROUP,
            "node",
            listOf(model(2)),
            targets,
            kernel,
            codec,
            log,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
            SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
            skips = skipsByStore,
        )
        maintenance.membership.heartbeat()
        maintenance.prepareWithMembership()
        searchStore.memory.table(type)!!.let { searchStore.memory.replace(type, it, it.filled()) }
        mainStore.table(type)!!.let { mainStore.replace(type, it, it.filled()) }

        maintenance.maintain()

        mainStore.load(b)!!.stateRevision.assert().isEqualTo(2)
        searchStore.load(b)!!.stateRevision.assert().isEqualTo(1)
        val searchSub = SubscriptionId(CONTEXT, "${MaintenanceSkips.SNAPSHOT_REWRITE}:search")
        ledger.parked(searchSub, b).assert().isNotNull()
        ledger.parked(parked, b).assert().isNull()

        // Operator retry of the named store resolves its skip entry once the store recovers.
        searchStore.failure = null
        maintenance.retry("search", b, parkingId = null).assert().isEqualTo(RetryOutcome.RESOLVED)
        searchStore.load(b)!!.stateRevision.assert().isEqualTo(2)
        ledger.parked(searchSub, b).assert().isNull()

        // rebuildRequested also parks failing target independently while succeeding target resolves cleanly.
        searchStore.failure = me.ahoo.wow.spi.StorageRefusedException("still bad")
        maintenance.rebuildSubscription.handle(SubscribedEntry(rebuildRequest("b"), null, emptyList()))
        ledger.parked(searchSub, b).assert().isNotNull()
        ledger.parked(parked, b).assert().isNull()
    }

    @Test
    fun `a rebuild without skips should stop at a snapshot whose history does not replay, as it did`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            stored(store)
            val maintenance = maintenance(model(2, poisoned = true), store, skips = false)
            maintenance.prepareWithMembership()

            assertThrows<RoundFailure> { runBlocking { maintenance.maintain() } }.cause.assert()
                .isInstanceOf(UnreplayableHistoryException::class.java)

            store.table(type)!!.rebuilding.assert().isTrue()
        }

    @Test
    fun `replayOnce memoizes non-fatal failures but propagates cancellation and fatal errors without memoizing`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val ref = type.ref("tenant", "replay-once")
            val counter = java.util.concurrent.atomic.AtomicInteger()
            var nextThrowable: Throwable? = IllegalStateException("non-fatal")
            val throwingLog = object : me.ahoo.wow.spi.log.EventLog by log {
                override fun read(
                    ref: AggregateRef,
                    fromVersion: Int,
                    toVersion: Int,
                ): kotlinx.coroutines.flow.Flow<EventStreamRecord> = kotlinx.coroutines.flow.flow {
                    counter.incrementAndGet()
                    nextThrowable?.let { throw it }
                }
            }
            val m = model(2)
            val rebuild = SnapshotTargetRebuild(
                targets = SnapshotTargets.single(store),
                records = RebuiltSnapshots(
                    me.ahoo.wow.kernel.Kernel(throwingLog, codec),
                    codec,
                    throwingLog,
                ),
                membership = me.ahoo.wow.runtime.access.ModelMembership(
                    GROUP,
                    "node",
                    listOf(m),
                    leases,
                    2.hours,
                ),
                epochs = me.ahoo.wow.runtime.access.ClaimEpochs(),
                recorded = { _, _, _ -> },
                matchesModel = { _, _ -> true },
            )

            // Non-fatal failure is memoized so sibling targets do not replay again.
            val nonFatal = rebuild.replayOnce(m, ref)
            assertThrows<IllegalStateException> { runBlocking { nonFatal() } }
            assertThrows<IllegalStateException> { runBlocking { nonFatal() } }
            counter.get().assert().isEqualTo(1)

            // CancellationException propagates without memoizing.
            counter.set(0)
            nextThrowable = kotlinx.coroutines.CancellationException("cancelled")
            val cancelled = rebuild.replayOnce(m, ref)
            assertThrows<kotlinx.coroutines.CancellationException> { runBlocking { cancelled() } }
            nextThrowable = null
            cancelled().assert().isNull()
            counter.get().assert().isEqualTo(2)

            // Fatal errors propagate without memoizing.
            counter.set(0)
            nextThrowable = OutOfMemoryError("fatal")
            val fatal = rebuild.replayOnce(m, ref)
            assertThrows<OutOfMemoryError> { runBlocking { fatal() } }
            nextThrowable = null
            fatal().assert().isNull()
            counter.get().assert().isEqualTo(2)
        }

    @Test
    fun `replayOnce propagates nested fatal errors without memoizing and treats stack overflow as non-fatal`(): Unit =
        runBlocking {
            val store = InMemorySnapshotStore()
            val ref = type.ref("tenant", "replay-once-nested")
            val counter = java.util.concurrent.atomic.AtomicInteger()
            var nextThrowable: Throwable? = null
            val throwingLog = object : me.ahoo.wow.spi.log.EventLog by log {
                override fun read(
                    ref: AggregateRef,
                    fromVersion: Int,
                    toVersion: Int,
                ): kotlinx.coroutines.flow.Flow<EventStreamRecord> = kotlinx.coroutines.flow.flow {
                    counter.incrementAndGet()
                    nextThrowable?.let { throw it }
                }
            }
            val m = model(2)
            val rebuild = SnapshotTargetRebuild(
                targets = SnapshotTargets.single(store),
                records = RebuiltSnapshots(me.ahoo.wow.kernel.Kernel(throwingLog, codec), codec, throwingLog),
                membership = me.ahoo.wow.runtime.access.ModelMembership(GROUP, "node", listOf(m), leases, 2.hours),
                epochs = me.ahoo.wow.runtime.access.ClaimEpochs(),
                recorded = { _, _, _ -> },
                matchesModel = { _, _ -> true },
            )
            carrying(OutOfMemoryError("nested")).forEach { failure ->
                counter.set(0)
                nextThrowable = failure
                val nested = rebuild.replayOnce(m, ref)
                assertThrows<OutOfMemoryError> { runBlocking { nested() } }.message.assert().isEqualTo("nested")
                nextThrowable = null
                nested().assert().isNull()
                counter.get().assert().isEqualTo(2)
            }
            counter.set(0)
            nextThrowable = overflown()
            val overflown = rebuild.replayOnce(m, ref)
            assertThrows<IllegalStateException> { runBlocking { overflown() } }
            nextThrowable = cancelledByFatal()
            assertThrows<IllegalStateException> { runBlocking { overflown() } }
            counter.get().assert().isEqualTo(1)
            val cancelledBy = rebuild.replayOnce(m, ref)
            assertThrows<kotlinx.coroutines.CancellationException> { runBlocking { cancelledBy() } }
        }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
        const val POISON = 13
    }
}
