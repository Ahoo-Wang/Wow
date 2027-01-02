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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildRequested
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A rolling upgrade that adds a field to an event and keeps the state revision (#10399), over one log and one snapshot
 * store: [older], the model of node N, leaves the field `discount` of the events [newer] commits, node N+1's, out of
 * its states, so the snapshots N writes of them are incomplete: 10 where the log says 7. Time is the test's: [time]
 * moves the nodes' maintenance and the leases alike.
 */
abstract class IncompleteSnapshotFixtures {
    data class Placed(val amount: Int)
    data class Discounted(val amount: Int, val discount: Int = 0)
    data class Place(val amount: Int, val discount: Int = 0)

    class Order(val number: String) {
        var total: Int = 0
    }

    /** Node N's model. */
    protected val older: AggregateModel<Order> = aggregate<Order>(TYPE.context, TYPE.name) {
        initial { Order(it.id) }
        access(NUMBER) { it.number }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.amount)) }
        evolve<Placed>(PLACED) { total += it.amount }
    }

    /** Node N+1's model, whose replay fails on a discount of [unreadable]. */
    protected fun newer(unreadable: Int? = null): AggregateModel<Order> = aggregate<Order>(TYPE.context, TYPE.name) {
        initial { Order(it.id) }
        access(NUMBER) { it.number }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Discounted(body.amount, body.discount)) }
        evolve<Discounted>(PLACED) {
            check(it.discount != unreadable) { "This discount no longer replays." }
            total += it.amount - it.discount
        }
    }

    protected val newer: AggregateModel<Order> = newer()

    protected val time = TestTimeSource()
    private val started = time.markNow()
    protected val now: Duration get() = started.elapsedNow()

    protected val codec = EventCodec()
    protected val log = InMemoryEventLog(partitions = 1)
    protected val store = MarkedStore()
    protected val leases = InMemoryLeaseStore(clockOf { now.inWholeMilliseconds })
    protected val ledger = InMemoryFailureLedger()

    /**
     * [memory], recording the marks that set a table rebuilding, the first [failing] of which fail unwritten; its table
     * told as removed under its record while [removed], and the snapshot of [unreadable] loaded as none.
     */
    protected class MarkedStore(
        val memory: InMemorySnapshotStore = InMemorySnapshotStore(),
    ) : SnapshotStore by memory {
        var failing = 0
        var removed = false
        var unreadable: AggregateRef? = null

        /** The state revision of each mark that set a table rebuilding, in order. */
        val marks = CopyOnWriteArrayList<Int>()

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = memory.load(ref).takeIf { ref != unreadable }

        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by memory {
            override suspend fun table(type: AggregateType): SnapshotTable? =
                memory.table(type)?.let { if (removed) it.copyWith(removed = true) else it }

            override suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean {
                if (after.rebuilding && (before == null || after.marks > before.marks)) {
                    if (failing > 0) {
                        failing--
                        throw StorageUnavailableException("The mark failed.")
                    }
                    marks += after.revision
                }
                return memory.replace(type, before, after)
            }
        }
    }

    /**
     * One node of the context: its snapshot maintenance, and when it replayed which aggregate; the log is busy when it
     * reads [unreadable]. It reaches the context's snapshots and leases through [store] and [leases].
     */
    protected inner class Node(
        name: String,
        model: AggregateModel<Order>,
        options: SnapshotOptions = SnapshotOptions(),
        store: SnapshotStore = this@IncompleteSnapshotFixtures.store,
        leases: LeaseStore = this@IncompleteSnapshotFixtures.leases,
    ) {
        val replays = CopyOnWriteArrayList<Pair<String, Duration>>()
        var unreadable: AggregateRef? = null
        private val read = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
                replays += ref.id to now
                if (ref == unreadable) throw StorageUnavailableException("The log is busy.")
                return log.read(ref, fromVersion, toVersion)
            }
        }
        val maintenance = snapshotMaintenanceWithMembership(
            TYPE.context,
            GROUP,
            name,
            listOf(model),
            SnapshotTargets.single(store),
            Kernel(read, codec),
            codec,
            read,
            leases,
            listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
            options,
            skips = mapOf(
                SnapshotTargets.DEFAULT_STORE to MaintenanceSkips(
                    TYPE.context,
                    Work.SNAPSHOT_REWRITE,
                    { SkipLedger(ledger, 2) },
                    FailureClassification.DEFAULT,
                ),
            ),
            time = time,
        )

        suspend fun round() = maintenance.maintain()

        /** This node's rounds for the next [span], one every maintenance interval, as a running node's come. */
        suspend fun rounds(span: Duration) {
            val until = now + span
            while (now < until) {
                time += ROUND
                round()
            }
        }

        /** Handles an operator's request to rebuild the snapshot of [ref], as the node's subscription of them does. */
        suspend fun requestRebuild(ref: AggregateRef) {
            val body = WowJson.mapper.writeValueAsString(SnapshotRebuildRequested(listOf(ref.id)))
            val stream = EventStreamRecord(
                ref = AggregateType(TYPE.context, SnapshotRebuilds.AGGREGATE).ref(ref.tenantId, TYPE.name),
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "wow.snapshot.RebuildSnapshot",
                commitTime = 1,
                events = listOf(EventRecord(SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED, 1, body)),
                scope = Scope.NONE,
            )
            maintenance.rebuildSubscription.handle(SubscribedEntry(stream, null, emptyList()))
        }

        /** When this node replayed the aggregate [ref]. */
        fun replaysOf(ref: AggregateRef): List<Duration> = replays.filter { it.first == ref.id }.map { it.second }
    }

    /** The order [id], placed with one commit of [by] for each of [discounts], 10 less it. */
    protected suspend fun placed(
        id: String,
        vararg discounts: Int = intArrayOf(DISCOUNT),
        by: AggregateModel<Order> = newer,
    ): AggregateRef {
        val ref = TYPE.ref("t", id)
        discounts.forEach { commit(by, ref, it) }
        return ref
    }

    protected suspend fun commit(by: AggregateModel<Order>, ref: AggregateRef, discount: Int): CommandOutcome.Committed {
        val request = "$ref-${requests++}"
        return Kernel(log, codec).execute(by, Command("c-$request", "r-$request", ref, Place(AMOUNT, discount)))
            as CommandOutcome.Committed
    }

    private var requests = 0

    /** The snapshot of [ref] at its latest version, as a node of [model] writes it. */
    protected suspend fun snapshotBy(model: AggregateModel<Order>, ref: AggregateRef): SnapshotRecord =
        RebuiltSnapshots(Kernel(log, codec), codec, log).recordOf(model, ref)!!

    /** [snapshotBy] node N of an order whose events it leaves a field of out: incomplete. */
    protected suspend fun incompleteOf(ref: AggregateRef): SnapshotRecord = snapshotBy(older, ref).also {
        it.schemaFingerprint.assert().endsWith(" without OrderPlaced:${Placed::class.java.name}.discount")
    }

    /** What node N's write of [ref] leaves: its incomplete snapshot, stale, in a table marked rebuilding. */
    protected suspend fun leftIncomplete(ref: AggregateRef) {
        val epoch = store.memory.table(TYPE)?.epoch ?: 1
        store.save(incompleteOf(ref).copyWith(epoch = epoch)).written.assert().isTrue()
        leftStale(ref)
    }

    /** The stored snapshot of [ref] left stale, in a table marked rebuilding. */
    protected suspend fun leftStale(ref: AggregateRef) {
        store.memory.markStale(ref).assert().isTrue()
        SnapshotTableMarks.markTable(store.memory, TYPE).assert().isNotNull()
    }

    /** The table claimed at state revision 1, as the first node of the service did, nothing to rebuild in it. */
    protected suspend fun claimed() {
        store.memory.prepare(TYPE)
        val table = SnapshotTable.of(
            revision = 1,
            accessSchema = AccessSchema.of(older),
            rebuilding = false,
            backfilled = false,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        store.memory.replace(TYPE, store.memory.table(TYPE), table).assert().isTrue()
    }

    protected suspend fun rebuilding(): Boolean = store.memory.table(TYPE)!!.rebuilding

    protected suspend fun pending(): List<AggregateRef> {
        val epoch = store.memory.table(TYPE)?.epoch ?: 1
        return store.memory.pending(TYPE, epoch = epoch, limit = 200).map { it.ref }
    }

    protected suspend fun totalOf(ref: AggregateRef): Int {
        val state = store.load(ref)!!.state
        return WowJson.mapper.readTree(state)["total"].asInt()
    }

    protected companion object {
        const val PLACED = "shop.order.OrderPlaced"
        const val AMOUNT = 10
        const val DISCOUNT = 3
        val TYPE = AggregateType("shop", "order")
        val NUMBER = AccessAttribute.single<Order, String>("number", String::class.java)
        val GROUP: LeaseGroup = LeaseGroup.of("svc", "shop")

        /** The lease under which one node at a time rebuilds the table. */
        val REBUILD_LEASE: LeaseGroup =
            LeaseGroup.of(GROUP.service, "${GROUP.name}#snapshot-rebuild/${SnapshotTargets.DEFAULT_STORE}/${TYPE.name}")

        /** The ledger's subscription of the snapshots a rebuild parks. */
        val REWRITES = SubscriptionId(TYPE.context, MaintenanceSkips.SNAPSHOT_REWRITE)
        val ROUND: Duration = 5.seconds
    }
}
