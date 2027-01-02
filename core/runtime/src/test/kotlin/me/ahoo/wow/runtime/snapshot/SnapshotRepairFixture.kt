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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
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
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/**
 * A counter's [log], restored to an earlier point than its snapshot [store], and the maintenance over the two: the
 * commits the log lost are made in [lost], a log of their own.
 */
internal class SnapshotRepairFixture {
    data class Add(val amount: Int)
    data class Added(val amount: Int)

    /** [Added] of a newer release, whose note [model] leaves out: a snapshot it computes of one is incomplete. */
    data class Noted(val amount: Int, val note: String)
    class Counter {
        var total = 0
    }

    val log = InMemoryEventLog(PARTITIONS)
    val lost = InMemoryEventLog(PARTITIONS)
    val store = InMemorySnapshotStore()
    val ledger = InMemoryFailureLedger()
    val leases = InMemoryLeaseStore()
    val codec = EventCodec()
    val observed = CopyOnWriteArrayList<ObservedEvent>()
    val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            observed += event
        }
    }

    /** The counter at [revision], whose [accessRevision] alone moves its table's claim without a replay. */
    fun model(revision: Int = 1, accessRevision: Int = 1): AggregateModel<Counter> = aggregate(CONTEXT, TYPE.name) {
        stateRevision(revision)
        accessRevision(accessRevision)
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added>(ADDED) { total += it.amount }
    }

    /** The counter of a newer release at the same state revision, whose events carry a note. */
    val noting: AggregateModel<Counter> = aggregate(CONTEXT, TYPE.name) {
        initial { Counter() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Noted(body.amount, "noted")) }
        evolve<Noted>(ADDED) { total += it.amount }
    }

    /** Commits 10 to the counter [id] in [into], at [time], by [by], and answers its snapshot as [model] computes it. */
    suspend fun commit(
        id: String,
        into: EventLog = log,
        time: Long = 1_000L,
        by: AggregateModel<Counter> = model(),
    ): SnapshotRecord {
        val ref = TYPE.ref(TENANT, id)
        val version = into.read(ref).toList().size + 1
        val command = Command("c-$id-$version-$time", "r-$id-$version-$time", ref, Add(10))
        val committed = Kernel(into, codec, clock = { time }).execute(by, command) as CommandOutcome.Committed
        return checkNotNull(RebuiltSnapshots(Kernel(into, codec), codec, into).recordOf(model(), ref))
            .also { it.version.assert().isEqualTo(committed.stream.version) }
    }

    fun skips(ledger: InMemoryFailureLedger = this.ledger) =
        MaintenanceSkips(CONTEXT, Work.SNAPSHOT_REWRITE, { SkipLedger(ledger, PARTITIONS) }, observer = observer)

    fun targets(store: SnapshotStore = this.store, apart: Boolean = true) =
        SnapshotTargets(STORE, mapOf(STORE to store), apart = { apart })

    fun maintenance(
        store: SnapshotStore = this.store,
        log: EventLog = this.log,
        model: AggregateModel<Counter> = model(),
        apart: Boolean = true,
        node: String = "node-1",
    ) = snapshotMaintenanceWithMembership(
        CONTEXT,
        GROUP,
        node,
        listOf(model),
        targets(store, apart),
        Kernel(log, codec),
        codec,
        log,
        leases,
        listOf(LogProgress(GROUP, log, InMemoryCheckpointStore(), ledger)),
        SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        skips = mapOf(STORE to skips()),
        observer = observer,
    )

    suspend fun parked(): List<ParkedAggregate> =
        ledger.list(SubscriptionId(CONTEXT, MaintenanceSkips.SNAPSHOT_REWRITE))

    /** Marks [ref] stale and its table rebuilding, as the audit and the refreshes do. */
    suspend fun leaveToRebuild(ref: AggregateRef) {
        store.markStale(ref).assert().isTrue()
        checkNotNull(SnapshotTableMarks.markTable(store.rebuilds, TYPE))
    }

    /**
     * [delegate], whose reads of an aggregate fail while it is [down], or with [failure] once that is set, and find
     * nothing while it is [emptied].
     */
    class FailingLog(private val delegate: EventLog) : EventLog by delegate {
        @Volatile
        var down = false

        @Volatile
        var failure: Throwable? = null

        @Volatile
        var emptied = false

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
            failure?.let { throw it }
            if (down) throw StorageUnavailableException("The log is down.")
            if (!emptied) delegate.read(ref, fromVersion, toVersion).collect { emit(it) }
        }
    }

    companion object {
        const val ADDED = "shop.counter.Added"
        const val CONTEXT = "shop"
        const val STORE = SnapshotTargets.DEFAULT_STORE
        const val TENANT = "t"
        const val PARTITIONS = 2
        val TYPE = AggregateType(CONTEXT, "counter")
        val GROUP = LeaseGroup.of("shop-service", CONTEXT)
    }
}
