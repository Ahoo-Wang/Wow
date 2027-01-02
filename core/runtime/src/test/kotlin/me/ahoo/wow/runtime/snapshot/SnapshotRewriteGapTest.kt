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
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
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
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * Non-contiguous log histories in [SnapshotMaintenance] / [RebuiltSnapshots] (#8758) and runtime state readers
 * ([KernelStateReads], [SharedStateReader], #8755): a broken log is distinguished from an empty log, parked as
 * unreplayable, kept parked on operator retry until repaired, and never folded into a state read or shared view.
 */
class SnapshotRewriteGapTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    class Counter {
        var total = 0
    }

    private fun model(revision: Int): AggregateModel<Counter> = aggregate<Counter>(CONTEXT, "counter") {
        stateRevision(revision)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added> { total += it.amount }
    }

    private val codec = EventCodec()
    private val leases = InMemoryLeaseStore()
    private val ledger = InMemoryFailureLedger()
    private val type = AggregateType(CONTEXT, "counter")
    private val parked = SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE)
    private val broken = type.ref("tenant", "b")
    private val observed = ArrayList<ObservedEvent>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    private class BrokenEventLog(
        val delegate: InMemoryEventLog,
        private val broken: AggregateRef,
        var override: List<EventStreamRecord>? = null,
    ) : EventLog by delegate {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val served = override?.takeIf { ref == broken } ?: return delegate.read(ref, fromVersion, toVersion)
            return served.filter { it.version in fromVersion..toVersion }.asFlow()
        }
    }

    private fun maintenance(
        log: EventLog,
        model: AggregateModel<Counter>,
        store: SnapshotStore,
        skipsLedger: InMemoryFailureLedger = ledger,
        skips: Boolean = true,
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        "node",
        listOf(model),
        SnapshotTargets.single(store),
        Kernel(log, codec),
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), skipsLedger)),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        skips = MaintenanceSkips(
            CONTEXT,
            Work.SNAPSHOT_REWRITE,
            { SkipLedger(skipsLedger, 2) },
            FailureClassification.DEFAULT,
            observer,
        ).takeIf { skips }?.let { mapOf(SnapshotTargets.DEFAULT_STORE to it) }.orEmpty(),
    )

    private suspend fun seedThree(backing: InMemoryEventLog, store: SnapshotStore): Triple<AggregateRef, AggregateRef, AggregateRef> {
        val m1 = model(1)
        val kernel = Kernel(backing, codec)
        val a = type.ref("tenant", "a")
        val c = type.ref("tenant", "c")
        for ((ref, amounts) in listOf(a to listOf(1, 2), broken to listOf(10, 20, 30), c to listOf(5))) {
            var lastVersion = 0
            amounts.forEachIndexed { index, amount ->
                kernel.execute(m1, Command("c-${ref.id}-$index", "r-${ref.id}-$index", ref, Add(amount)))
                lastVersion = index + 1
            }
            val state = Counter().also { it.total = amounts.sum() }
            store.save(
                codec.snapshotOf(m1, ref, state, lastVersion, Scope.NONE, 0, 0, appendId = "append-$lastVersion"),
            )
        }
        return Triple(a, broken, c)
    }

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
    fun `in-place rebuild parks non-contiguous history as unreplayable, not empty, and rebuilds healthy snapshots`():
        Unit = runBlocking {
        for ((label, transform) in listOf<Pair<String, (List<EventStreamRecord>) -> List<EventStreamRecord>>>(
            "missing v2" to { streams -> listOf(streams[0], streams[2]) },
            "duplicate v3" to { streams -> streams + streams[2] },
            "missing v1" to { streams -> listOf(streams[1], streams[2]) },
        )) {
            observed.clear()
            val runLedger = InMemoryFailureLedger()
            val backing = InMemoryEventLog(2)
            val store = InMemorySnapshotStore()
            val (a, b, c) = seedThree(backing, store)
            val full = backing.read(b).toList()
            val log = BrokenEventLog(backing, b, override = transform(full))
            val maintenance = maintenance(log, model(2), store, skipsLedger = runLedger)
            maintenance.prepareWithMembership()
            store.table(type)!!.let { store.replace(type, it, it.filled()).assert().isTrue() }

            maintenance.maintain()

            store.load(a)!!.stateRevision.assert().describedAs(label).isEqualTo(2)
            store.load(c)!!.stateRevision.assert().describedAs(label).isEqualTo(2)
            store.load(b)!!.stateRevision.assert().describedAs(label).isEqualTo(1)
            val epoch = checkNotNull(store.table(type)).epoch
            store.pending(type, epoch, limit = 10).map { it.ref }.assert().describedAs(label).containsExactly(b)
            store.table(type)!!.rebuilding.assert().describedAs(label).isFalse()
            val reason = runLedger.parked(parked, b)!!.reason
            reason.assert().describedAs(label)
                .startsWith("Its history did not replay: ")
                .contains("expected version")
                .isNotEqualTo("The log holds no stream of it.")
            observed.filterIsInstance<ObservedEvent.MaintenanceSkipped>()
                .map { it.type to it.work }
                .assert().describedAs(label).containsExactly(type to Work.SNAPSHOT_REWRITE)
        }
    }

    @Test
    fun `operator retry on non-contiguous snapshot returns false and leaves it parked until repaired`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog(2)
            val store = InMemorySnapshotStore()
            seedThree(backing, store)
            val full = backing.read(broken).toList()
            val log = BrokenEventLog(backing, broken, override = listOf(full[0], full[2]))
            val maintenance = maintenance(log, model(2), store)
            maintenance.membership.heartbeat()
            maintenance.prepareWithMembership()
            store.table(type)!!.let { store.replace(type, it, it.filled()).assert().isTrue() }
            maintenance.maintain()

            (ledger.parked(parked, broken) != null).assert().isTrue()

            // Still broken: retry MUST NOT resolve the parked entry!
            maintenance.retry(SnapshotTargets.DEFAULT_STORE, broken, parkingId = null)
                .assert().isEqualTo(RetryOutcome.PARKED)
            (ledger.parked(parked, broken) != null).assert().isTrue()
            store.load(broken)!!.stateRevision.assert().isEqualTo(1)

            // Once repaired, retry rewrites at revision 2 and resolves the entry.
            log.override = null
            maintenance.retry(SnapshotTargets.DEFAULT_STORE, broken, parkingId = null)
                .assert().isEqualTo(RetryOutcome.RESOLVED)
            (ledger.parked(parked, broken) != null).assert().isFalse()
            store.load(broken)!!.stateRevision.assert().isEqualTo(2)
            store.load(broken)!!.state.assert().contains("\"total\":60")
        }

    @Test
    fun `rebuild request parks non-contiguous id and rebuilds the rest, and direct rebuild throws`(): Unit =
        runBlocking {
            val backing = InMemoryEventLog(2)
            val store = InMemorySnapshotStore()
            val (_, b, c) = seedThree(backing, store)
            val full = backing.read(b).toList()
            val log = BrokenEventLog(backing, b, override = listOf(full[0], full[2]))
            val maintenance = maintenance(log, model(2), store)
            maintenance.membership.heartbeat()
            maintenance.prepareWithMembership()

            maintenance.rebuildSubscription.handle(SubscribedEntry(rebuildRequest("b", "c"), null, emptyList()))

            store.load(c)!!.stateRevision.assert().isEqualTo(2)
            store.load(b)!!.stateRevision.assert().isEqualTo(1)
            ledger.parked(parked, b)!!.reason.assert().startsWith("Its history did not replay: ")

            // Without skips, a rebuild request throws UnreplayableHistoryException directly.
            val withoutSkips = maintenance(log, model(2), store, skips = false).apply {
                membership.heartbeat()
                prepareWithMembership()
            }
            assertThrows<UnreplayableHistoryException> { runBlocking { withoutSkips.rebuildForTest(b) } }
        }

    @Test
    fun `control genuinely empty log still parks as empty log`(): Unit = runBlocking {
        val backing = InMemoryEventLog(2)
        val store = InMemorySnapshotStore()
        val ghost = SnapshotRecord(type.ref("tenant", "ghost"), 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(ghost)
        val maintenance = maintenance(backing, model(2), store)
        maintenance.prepareWithMembership()

        maintenance.maintain()

        store.load(ghost.ref).assert().isEqualTo(ghost)
        ledger.parked(parked, ghost.ref)!!.reason.assert().isEqualTo("The log holds no stream of it.")
    }

    @Test
    fun `KernelStateReads and SharedStateReader refuse non-contiguous histories`(): Unit = runBlocking {
        val m1 = model(1)
        val backing = InMemoryEventLog(2)
        val kernel = Kernel(backing, codec)
        kernel.execute(m1, Command("c-1", "r-1", broken, Add(10)))
        kernel.execute(m1, Command("c-2", "r-2", broken, Add(20)))
        kernel.execute(m1, Command("c-3", "r-3", broken, Add(30)))
        val full = backing.read(broken).toList()

        for (corrupted in listOf(listOf(full[0], full[2]), full + full[2])) {
            val log = BrokenEventLog(backing, broken, override = corrupted)
            val snapshots = InMemorySnapshotStore()
            val brokenKernel = Kernel(log, codec, snapshots = snapshots)
            val reads = KernelStateReads(
                ModelRegistry(listOf(m1)),
                mapOf(CONTEXT to KernelStateReads.ContextReads(brokenKernel, snapshots)),
                minVersionWait = 10.milliseconds,
            )

            // No snapshot: latest, at(version), at(instant), trace, latest(minVersion) fail on the broken log.
            listOf<suspend () -> Any?>(
                { reads.latest(broken) },
                { reads.at(broken, 3) },
                { reads.at(broken, Instant.MAX) },
                { reads.trace(broken, 1, 3, 10) },
                { reads.latest(broken, 3) },
            ).forEach { read -> assertThrows<IllegalStateException> { runBlocking { read() } } }

            // With a stored v1 snapshot matching v1: caughtUp fails too, instead of adopting the broken tail.
            val v1Snap = codec.snapshotOf(
                m1,
                broken,
                Counter().also { it.total = 10 },
                1,
                full[0].scope,
                firstEventTime = full[0].commitTime,
                lastEventTime = full[0].commitTime,
                appendId = full[0].appendId,
                operator = full[0].operator,
                firstOperator = full[0].operator,
            )
            snapshots.save(v1Snap)
            assertThrows<IllegalStateException> { runBlocking { reads.caughtUp(broken) } }

            // SharedStateReader rebuilding v3 from broken log (with or without v1 snapshot) throws IllegalStateException.
            val views = SharedStates(codec, mapOf("proj" to setOf(type)))
            val reader = SharedStateReader("proj", listOf(m1), brokenKernel, codec, views, snapshots)
            assertThrows<IllegalStateException> { runBlocking { reader.read(full[2]) } }
            assertThrows<IllegalStateException> { runBlocking { reader.read(full[2], null) } }
        }
    }

    private companion object {
        const val CONTEXT = "shop"
        val GROUP = LeaseGroup.of("service", "shop")
    }
}
