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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.ORDER
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.freshness.ReadFreshnessSampler
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotPlacement
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * What [RestoredLogs] leaves to the snapshot audit, of the tables of which a start cannot tell whether they go with their
 * log: which ones those are, from which commit on they are checked, and that they are planned before it returns.
 */
class RestoredSnapshotAuditPlanTest {
    private val nodes = ArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private fun node(
        log: EventLog,
        snapshots: SnapshotTargets,
        clock: Clock = Clock.systemUTC(),
        placed: ContextBackends.() -> ContextBackends = { this },
    ): ServiceNode {
        val backends = InMemoryBackends(PARTITIONS).backends(SHOP).copyWith(log = log, snapshots = snapshots).placed()
        return ServiceNode(
            SHOP_SERVICE,
            "node-${nodes.size + 1}",
            "node.internal:9090",
            listOf(orderModel(), cartModel()),
            shopManifest(),
            BackendFactory { backends },
            LoopbackClusterChannel(),
            options = fastNodeOptions().copyWith(snapshots = SnapshotOptions(maintenanceInterval = 100.milliseconds)),
            clock = clock,
        ).also { nodes += it }
    }

    private suspend fun ServiceNode.addItems(id: String) = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "cart",
            command = "AddItems",
            body = CommandBody.of("""{"items":["apple"]}"""),
            caller = Caller(TENANT, Scope(ownerId = "alice")),
            aggregateId = id,
            wait = WaitPlan.SNAPSHOT,
        ),
    )

    /**
     * [delegate] as a store that cannot name its newest snapshot, as PostgreSQL and MongoDB cannot, adding each time it is
     * asked for the snapshots after to [asked].
     */
    private fun unnamed(
        delegate: SnapshotStore,
        down: Boolean = false,
        asked: MutableList<Long> = CopyOnWriteArrayList(),
    ): SnapshotStore = object : SnapshotStore by delegate {
        override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by delegate.rebuilds {
            override suspend fun newest(type: AggregateType): SnapshotNewest = SnapshotNewest.Unsupported
            override suspend fun committedAfter(
                type: AggregateType,
                commitTime: Long,
                after: AggregateRef?,
                limit: Int,
            ): List<AggregateRef> {
                asked += commitTime
                if (down) throw StorageUnavailableException("The snapshot store is down.")
                return delegate.rebuilds.committedAfter(type, commitTime, after, limit)
            }
        }
    }

    private fun apart(store: SnapshotStore) = SnapshotTargets("apart", mapOf("apart" to store), apart = { true })

    private class SetClock(@Volatile var now: Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now)
    }

    /** The log and the snapshots of a node that added items to the carts [ids], all within one millisecond. */
    private suspend fun ran(vararg ids: String) = ranAt(ids.map { it to NOW })

    /** The log and the snapshots of a node that added items to a cart at each of [commits]. */
    private suspend fun ranAt(commits: List<Pair<String, Long>>): Pair<InMemoryEventLog, InMemorySnapshotStore> {
        val log = InMemoryEventLog(PARTITIONS)
        val snapshots = InMemorySnapshotStore()
        val clock = SetClock(NOW)
        val first = node(log, apart(snapshots), clock)
        first.start()
        commits.forEach { (id, time) ->
            clock.now = time
            first.addItems(id)
        }
        val versions = commits.groupingBy { it.first }.eachCount()
        eventually { versions.all { (id, version) -> snapshots.load(CART.ref(TENANT, id))?.version == version } }
        first.stop()
        return log to snapshots
    }

    /** What a backup of [log] holds of each cart: its commits up to a version. */
    private suspend fun restored(log: EventLog, vararg carts: Pair<String, Int>) =
        InMemoryEventLog(PARTITIONS).also { backup ->
            carts.forEach { (id, version) ->
                log.read(CART.ref(TENANT, id), 1, version).toList().forEach { backup.append(it) }
            }
        }

    /** One append group commits its streams within a millisecond, and a backup may be taken in between. */
    @Test
    fun `a commit lost in the same millisecond as the last one the log kept is found`(): Unit = runBlocking {
        val (log, snapshots) = ran("kept", "lost")

        node(restored(log, "kept" to 1), apart(unnamed(snapshots))).start()

        eventually { snapshots.load(CART.ref(TENANT, "lost"))?.staleVersion != null }
        snapshots.load(CART.ref(TENANT, "kept"))!!.staleVersion.assert().isNull()
    }

    /** A commit's time is read as its attempt opens: a slow attempt appends after a later one, and is lost before it. */
    @Test
    fun `a lost commit earlier than the last one the log kept is found and moved back`(): Unit = runBlocking {
        val (log, snapshots) = ranAt(listOf("c-1" to NOW, "c-1" to NOW + 10_000L, "c-2" to NOW + 40_000L))
        val asked = CopyOnWriteArrayList<Long>()

        node(restored(log, "c-1" to 1, "c-2" to 1), apart(unnamed(snapshots, asked = asked))).start()

        eventually { snapshots.load(CART.ref(TENANT, "c-1"))?.let { it.version == 1 && it.staleVersion == null } == true }
        snapshots.load(CART.ref(TENANT, "c-2"))!!.staleVersion.assert().isNull()
        asked.toSet().assert().containsExactly(NOW + 40_000L - 60_000L)
    }

    /** An imported history may be of any time: the margin before the first there is does not wrap around to the last. */
    @Test
    fun `the margin before the earliest time there is leaves out no snapshot`(): Unit = runBlocking {
        val (log, snapshots) = ran("c-1")
        val earliest = InMemoryEventLog(PARTITIONS)
        log.read(CART.ref(TENANT, "c-1")).toList()
            .forEach { earliest.append(it.copyWith(commitTime = Long.MIN_VALUE + 1)) }
        val asked = CopyOnWriteArrayList<Long>()

        node(earliest, apart(unnamed(snapshots, asked = asked))).start()

        eventually { asked.isNotEmpty() }
        asked.toSet().assert().containsExactly(Long.MIN_VALUE)
    }

    @Test
    fun `each log group's newest commit is read once for all its types, and each table is planned before it returns`():
        Unit = runBlocking {
        val (log, snapshots) = ran("c-1")
        val tails = AtomicInteger()
        val counted = object : EventLog by log {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> {
                tails.incrementAndGet()
                return log.tail(partition, after)
            }
        }
        val standby = node(counted, apart(unnamed(snapshots)))
        standby.start(standby = true)
        val context = standby.context(SHOP)
        val audit = context.snapshotMaintenance!!.audit
        audit.isPending("apart", CART).assert().isFalse()

        RestoredLogs.requireNoneBehind(mapOf(context to emptyList()))

        listOf(CART, ORDER).forEach { audit.isPending("apart", it).assert().isTrue() }
        // One commit: one partition holds any, and one of the two types asked for it.
        tails.get().assert().isEqualTo(1)
    }

    @Test
    fun `an empty log beside a store that does not answer is left to the audit`(): Unit = runBlocking {
        val (_, snapshots) = ran("c-1")
        val standby = node(InMemoryEventLog(PARTITIONS), apart(unnamed(snapshots, down = true)))
        standby.start(standby = true)
        val context = standby.context(SHOP)

        RestoredLogs.requireNoneBehind(mapOf(context to emptyList()))

        context.snapshotMaintenance!!.audit.isPending("apart", CART).assert().isTrue()
    }

    @Test
    fun `a start that is refused plans nothing`(): Unit = runBlocking {
        val (_, snapshots) = ran("c-1")
        val targets = SnapshotTargets(
            "own",
            mapOf("own" to unnamed(InMemorySnapshotStore(), down = true), "copy" to snapshots),
            fallback = SnapshotPlacement("own", "copy"),
        )
        val standby = node(InMemoryEventLog(PARTITIONS), targets)
        standby.start(standby = true)
        val context = standby.context(SHOP)

        assertThrows<SnapshotsAheadException> {
            runBlocking { RestoredLogs.requireNoneBehind(mapOf(context to emptyList())) }
        }

        context.snapshotMaintenance!!.audit.isPending("own", CART).assert().isFalse()
    }

    /** The refusal names what it could read of the table's record; what stops the node is no refusal. */
    @Test
    fun `a refusal goes without the recorded generation, but not past a fatal error or a cancellation`(): Unit =
        runBlocking {
            val (_, snapshots) = ran("c-1")
            var record: suspend (AggregateType) -> SnapshotTable? = { snapshots.table(it) }
            val scripted = object : SnapshotStore by snapshots {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by snapshots.rebuilds {
                    override suspend fun table(type: AggregateType): SnapshotTable? = record(type)
                }
            }
            val standby = node(InMemoryEventLog(PARTITIONS), apart(scripted))
            standby.start(standby = true)
            val checked = mapOf(standby.context(SHOP) to emptyList<Subscription>())

            record = { null }
            assertThrows<SnapshotsAheadException> { RestoredLogs.requireNoneBehind(checked) }.message.assert()
                .contains("from 1 to 2")
            record = { throw IllegalStateException("A driver wraps it.", OutOfMemoryError("Out of memory.")) }
            assertThrows<OutOfMemoryError> { RestoredLogs.requireNoneBehind(checked) }
            record = { throw CancellationException("The node stops.") }
            assertThrows<CancellationException> { RestoredLogs.requireNoneBehind(checked) }
            record = { snapshots.table(it) }
        }

    /** The host's placements tell: two stores of other names may be on one database, and an own store or a copy apart. */
    @Test
    fun `placed stores are apart by their database, whatever their names`(): Unit = runBlocking {
        val (_, snapshots) = ran("c-1")
        val logDatabase = Any()
        fun over(location: Any) = node(
            InMemoryEventLog(PARTITIONS),
            apart(unnamed(snapshots)),
            placed = placed("apart", logDatabase, location),
        )

        assertThrows<SnapshotsAheadException> { runBlocking { over(Any()).start() } }
        over(logDatabase).start()
    }

    /** Nothing checked them yet: its activation does, before it answers them as a node that started does. */
    @Test
    fun `a node on standby answers unknown for snapshots on another database than their log, until it is activated`():
        Unit = runBlocking {
        suspend fun onStandby(targets: SnapshotTargets, placed: ContextBackends.() -> ContextBackends = { this }) =
            node(InMemoryEventLog(PARTITIONS), targets, placed = placed).also { it.start(standby = true) }

        val standby = onStandby(apart(InMemorySnapshotStore()))
        signalOf(standby).assert().isEqualTo(FreshnessSignal.UNKNOWN)
        signalOf(onStandby(SnapshotTargets.single(InMemorySnapshotStore()))).assert()
            .isEqualTo(FreshnessSignal.CURRENT)

        // The copy its queries read, where the configuration places it: beside its log, or on a database of its own.
        val logDatabase = Any()
        listOf(logDatabase to FreshnessSignal.CURRENT, Any() to FreshnessSignal.UNKNOWN).forEach { (location, signal) ->
            val copied = SnapshotTargets(
                "main",
                mapOf("main" to InMemorySnapshotStore(), "copy" to InMemorySnapshotStore()),
                fallback = SnapshotPlacement("main", "copy"),
            )
            signalOf(onStandby(copied, placed("copy", logDatabase, location))).assert().isEqualTo(signal)
        }

        standby.activate(by = "ops").activated.assert().isTrue()
        eventually { signalOf(standby) == FreshnessSignal.CURRENT }
    }

    private suspend fun signalOf(node: ServiceNode): FreshnessSignal = ReadFreshnessSampler(node).use {
        it.sample()
        it.snapshots(CART)
    }

    /** Backends whose log is on the store `main`, on [logDatabase], and whose snapshot store [name] is on [location]. */
    private fun placed(name: String, logDatabase: Any, location: Any): ContextBackends.() -> ContextBackends = {
        val logStore = PlacedStore("main", logDatabase)
        val snapshotStore = PlacedStore(name, location)
        copyWith(
            store = "main",
            stores = PlacedStores(setOf(logStore), setOf(snapshotStore)),
            placements = LogPlacements(listOf(logStore, snapshotStore), logStore, emptyMap()),
        )
    }

    private class PlacedStore(name: String, override val location: Any) : Store(StoreConfig(name, "fake")) {
        override val durable: Boolean = false
        override suspend fun probe() = Unit
        override fun openCheckpoints() = Opened.of(InMemoryCheckpointStore())
        override fun openLeases() = Opened.of(InMemoryLeaseStore())
        override fun openLedger() = Opened.of(InMemoryFailureLedger())
        override fun openReservations() = Opened.of(InMemoryReservationStore())
        override fun openLog(context: String, partitions: Int) = Opened.of(InMemoryEventLog(partitions))
        override fun openSnapshots(context: String) = Opened.of(InMemorySnapshotStore())
        override fun openTimers(context: String, partitions: Int) = Opened.of(InMemoryTimerStore())
    }

    private companion object {
        const val PARTITIONS = 2

        /** When the first commit of each history is made. */
        const val NOW = 1_000_000L
    }
}
