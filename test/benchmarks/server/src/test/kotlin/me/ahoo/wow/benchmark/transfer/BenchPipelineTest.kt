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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.benchmark.transfer

import com.mongodb.connection.ConnectionPoolSettings
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.mongo.MongoPoolGauge
import me.ahoo.wow.runtime.state.SerializedState
import me.ahoo.wow.runtime.state.SharedStateOptions
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.tailFiltered
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** The per-second line of the saga pipeline, and the counts `bench-signals` adds for it. */
@OptIn(InternalWowApi::class)
class BenchPipelineTest {
    @Test
    fun `a snapshot should give each section's fields in order, every value a number`() {
        val line = BenchPipeline {
            linkedMapOf(
                "appendDepth" to linkedMapOf("queued" to 3, "handedStreams" to 40),
                "appendCalls" to linkedMapOf("calls" to 10L, "streams" to 2_048L),
                "handoff" to emptyMap(),
                "window" to sortedMapOf("onPrepared" to 1_024, "onAmountEntered" to 7),
            )
        }.snapshot()

        line!!.substringAfter(',').assert().isEqualTo(
            "\"appendDepth\":{\"queued\":3,\"handedStreams\":40}," +
                "\"appendCalls\":{\"calls\":10,\"streams\":2048}," +
                "\"window\":{\"onAmountEntered\":7,\"onPrepared\":1024}}",
        )
        line.assert().startsWith("{\"t\":")
    }

    @Test
    fun `a node with nothing to say should log nothing`() {
        BenchPipeline { null }.snapshot().assert().isNull()
        BenchPipeline { mapOf("window" to emptyMap()) }.snapshot().assert().isNull()
        BenchPipeline.callsOf(BenchPipeline.BenchStoreTimes()).assert().isEmpty()
    }

    @Test
    fun `the stores' calls should be sections of their own, each once something of its kind was called`(): Unit =
        runBlocking {
            val times = BenchPipeline.BenchStoreTimes()
            times.saves.timed(3) { Thread.sleep(2) }
            BenchPipeline.callsOf(times).keys.assert().containsExactly("snapshotClock")
            times.appends.timed(5) { Thread.sleep(2) }
            times.appends.timed(7) { }

            val sections = BenchPipeline.callsOf(times)
            sections.keys.assert().containsExactly("appendCalls", "appendClock", "snapshotClock")
            sections["appendCalls"].assert().isEqualTo(linkedMapOf("calls" to 2L, "streams" to 12L))
            sections.getValue("appendClock").keys.assert().containsExactly("calls", "call")
            // In microseconds: the two milliseconds the first call slept, and more.
            sections.getValue("appendClock").getValue("call").toLong().assert().isGreaterThanOrEqualTo(2_000L)
            sections.getValue("snapshotClock").keys.assert().containsExactly("calls", "call", "snapshots", "writing")
            sections.getValue("snapshotClock").getValue("snapshots").assert().isEqualTo(3L)
            sections.getValue("snapshotClock").getValue("writing").assert().isEqualTo(0)
        }

    @Test
    fun `a call that throws should be timed too, and be in the store no longer`(): Unit = runBlocking {
        val times = BenchPipeline.BenchCallTimes()
        val failure = runCatching {
            times.timed<Unit>(4) {
                times.inFlight.assert().isEqualTo(1)
                times.calls.assert().isZero()
                Thread.sleep(2)
                error("The store is down.")
            }
        }.exceptionOrNull()
        failure.assert().isInstanceOf(IllegalStateException::class.java).hasMessage("The store is down.")
        times.inFlight.assert().isZero()
        times.calls.assert().isEqualTo(1L)
        times.items.assert().isEqualTo(4L)
        times.micros.assert().isGreaterThanOrEqualTo(2_000L)
    }

    @Test
    fun `a timed log should pass on its burst ceiling and its filtered tail, and none it does not have`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(PARTITIONS)
            val capable = object : EventLog by memory, AppendConcurrency, FilteredTailLog {
                override val catchUpAppendsInFlight: Int = 6

                override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> =
                    flowOf(TailSignal.Advanced.of(LogPosition(partition, 41)))
            }
            val timed = BenchPipeline.TimedEventLog(capable, BenchPipeline.BenchCallTimes())
            timed.catchUpAppendsInFlight.assert().isEqualTo(6)
            timed.tailFiltered(1, null, setOf("account")).toList().map { it.position }.assert()
                .containsExactly(LogPosition(1, 41))
            timed.partitions.assert().isEqualTo(PARTITIONS)
            timed.appendsAcrossPartitions.assert().isEqualTo(memory.appendsAcrossPartitions)

            BenchPipeline.TimedEventLog(memory, BenchPipeline.BenchCallTimes()).catchUpAppendsInFlight.assert().isZero()
        }

    @Test
    fun `a timed store should pass on every member a store leaves open`() {
        fun signature(method: Method) = method.name to method.parameterTypes.toList()
        val open = Store::class.java.declaredMethods.filter {
            !it.isSynthetic && listOf(Modifier::isFinal, Modifier::isStatic, Modifier::isPrivate).none { of ->
                of(it.modifiers)
            }
        }.map(::signature)
        // The control: members of each kind known to be open, so the filter lets them through.
        open.map { it.first }.assert()
            .contains("getLocation", "getHoldsLogs", "facet", "probe", "openLog", "openSnapshotTails", "closeStore")
        val passed = BenchPipeline.TimedStore::class.java.declaredMethods.map(::signature).toSet()
        open.filterNot { it in passed }.assert().isEmpty()
    }

    @Test
    fun `a timed store should be the store it wraps but for the time of its calls, and close its lease store once`(): Unit =
        runBlocking {
            val inner = OwnStore()
            val times = BenchPipeline.BenchStoreTimes()
            val provider = BenchPipeline.TimedStoreProvider(inner.provider(), times)
            provider.type.assert().isEqualTo("postgres")
            val store = provider.open(inner.config)
            store.toString().assert().isEqualTo(inner.toString())
            store.location.assert().isSameAs(inner)
            listOf(store.durable, store.holdsLogs, store.holdsSnapshots).assert().containsExactly(true, true, false)
            store.facet(StorePool::class.java).assert().isSameAs(inner.pool)
            store.probe()
            inner.probes.assert().isEqualTo(1)

            val log = store.log(TransferContext.NAME, PARTITIONS)
            val snapshots = store.snapshots(TransferContext.NAME)
            store.snapshotTails(TransferContext.NAME).assert().isSameAs(inner.tails)
            store.checkpoints.assert().isSameAs(inner.checkpoints)
            store.ledger.assert().isSameAs(inner.ledger)
            store.reservations.assert().isSameAs(inner.reservations)
            store.timers(TransferContext.NAME, PARTITIONS).assert()
                .isSameAs(inner.timers(TransferContext.NAME, PARTITIONS))
            store.leases.assert().isNotSameAs(inner.leases)
            store.createSchemas()
            store.createSchemas()
            inner.schemas.assert().containsExactlyInAnyOrder("log", "leases")

            val appended = log.appendAll(listOf("a", "b").map { Append.of(stream(it), null) })
            appended.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            val ref = stream("a").ref
            snapshots.saveAll(listOf(SnapshotRecord(ref, 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)))
            inner.snapshots(TransferContext.NAME).load(ref)?.version.assert().isEqualTo(1)
            listOf(times.appends.calls, times.appends.items).assert().containsExactly(1L, 2L)
            listOf(times.saves.calls, times.saves.items).assert().containsExactly(1L, 1L)

            store.close()
            store.close()
            inner.leaseCloses.assert().isEqualTo(1)
            inner.closes.assert().isEqualTo(1)
        }

    @Test
    fun `the server's PostgreSQL and MongoDB providers should be timed, their types and options their own`() {
        val configuration = BenchPipelineConfiguration()
        val times = configuration.benchStoreTimes()
        val providers = listOf(configuration.benchPostgresStores(times), configuration.benchMongoStores(times))
        providers.map { it.type }.assert().containsExactly("postgres", "mongo")
        providers.forEach { provider ->
            provider.assert().isInstanceOf(BenchPipeline.TimedStoreProvider::class.java)
            provider.options.map { it.key }.assert().contains("operation-timeout")
            provider.available(StoreConfig.of("bench", provider.type)).assert().isFalse()
        }
    }

    @Test
    fun `the views section should sum what the shared states hold and what they evicted, by why`() {
        val type = AggregateType("shop", "counter")
        val views = SharedStates(EventCodec(), mapOf("wow.snapshot" to setOf(type)), SharedStateOptions(capacity = 1))
        views.put(type.ref("t", "a"), SerializedState(1, "{}"))
        views.put(type.ref("t", "b"), SerializedState(1, "{}"))
        BenchPipeline.viewsOf(listOf(views)).assert().isEqualTo(
            linkedMapOf<String, Number>(
                "held" to 1,
                "bytes" to 4L,
                "evictedCapacity" to 1L,
                "evictedBytes" to 0L,
                "evictedTtl" to 0L,
                "evictedPassed" to 0L,
            ),
        )
    }

    @Test
    fun `bench-signals should count the push-backs, the throttles and the rebuilds with the gate's wait`() {
        val signals = BenchSignals()
        val type = AggregateType("transfer", "account")
        val group = CheckpointGroup.of(LeaseGroup.of("bench", "transfer"))
        signals.observed(ObservedEvent.Backpressured(group, "onPrepared", 0, "wow.command.busy"))
        signals.observed(ObservedEvent.Backpressured(group, "onPrepared", 1, "wow.query.busy"))
        signals.observed(ObservedEvent.PartitionThrottled(group, "onPrepared", 0, true))
        signals.observed(ObservedEvent.PartitionThrottled(group, "onPrepared", 0, false))
        signals.observed(ObservedEvent.StateRebuilt(type, true, ObservedEvent.StateRebuilt.Outcome.RAN, 120))
        signals.observed(ObservedEvent.StateRebuilt(type, true, ObservedEvent.StateRebuilt.Outcome.REFUSED, 200))
        signals.observed(ObservedEvent.StateRebuilt(type, false, ObservedEvent.StateRebuilt.Outcome.RAN, 0))

        signals.snapshot().substringAfter(',').assert().isEqualTo(
            "\"backpressureCode\":{\"wow.command.busy\":1,\"wow.query.busy\":1}," +
                "\"backpressured\":{\"onPrepared\":2}," +
                "\"partitionThrottled\":{\"onPrepared\":1}," +
                "\"partitionUnthrottled\":{\"onPrepared\":1}," +
                "\"stateRebuildWait\":{\"millis\":320}," +
                "\"stateRebuilt\":{\"gated-ran\":1,\"gated-refused\":1,\"ungated-ran\":1}}",
        )
        signals.close()
    }

    @Test
    fun `the pool section should say a MongoDB pool's waiting check-outs and size, and a pool not started nothing`() {
        val gauge = MongoPoolGauge().also { it.applyTo(ConnectionPoolSettings.builder()) }
        BenchPipeline.poolsOf(emptyMap(), mapOf("gauge" to gauge)).assert()
            .isEqualTo(mapOf("pool" to linkedMapOf("waiting" to 0, "max" to 100)))
        // A HikariCP pool starts on its first connection: until then it says nothing, and the line leaves it out.
        HikariDataSource().use { source ->
            BenchPipeline.poolsOf(mapOf("dataSource" to source), mapOf("gauge" to gauge)).assert().isEqualTo(
                mapOf(
                    "pool.dataSource" to emptyMap(),
                    "pool.gauge" to linkedMapOf("waiting" to 0, "max" to 100),
                ),
            )
        }
    }

    @Test
    fun `bench-signals should count a store's fallbacks by capability and reason`() {
        val signals = BenchSignals()
        val load = ObservedEvent.StoreFellBack.Capability.SNAPSHOT_LOAD
        signals.observed(ObservedEvent.StoreFellBack("transfer", load, ObservedEvent.StoreFellBack.Reason.TIMED_OUT))
        signals.observed(ObservedEvent.StoreFellBack("transfer", load, ObservedEvent.StoreFellBack.Reason.TIMED_OUT))
        signals.observed(ObservedEvent.StoreFellBack("transfer", load, ObservedEvent.StoreFellBack.Reason.FAILED))
        signals.snapshot().substringAfter(',').assert()
            .isEqualTo("\"storeFellBack\":{\"snapshot-load/failed\":1,\"snapshot-load/timed-out\":2}}")
        signals.close()
    }

    private fun stream(id: String) = EventStreamRecord(
        ref = AggregateType(TransferContext.NAME, TransferContext.ACCOUNT).ref("tenant", id),
        version = 1,
        commandId = "command-$id",
        requestId = id,
        commandType = "transfer.OpenAccount",
        commitTime = 1L,
        events = listOf(EventRecord("transfer.AccountOpened", 1, "{}")),
        scope = Scope.NONE,
    )

    /**
     * A store of its own answers, its ports in memory: its lease store closes, as PostgreSQL's does, and its log and
     * its leases have a schema.
     */
    private class OwnStore : Store(StoreConfig.of("bench", "postgres")) {
        val schemas = ArrayList<String>()
        val pool: StorePool = object : StorePool {
            override val queryConnections: Int? = null
            override val sharedWithAppends: Boolean = false
            override fun waitingForConnection(): Int? = null
        }
        val tails = SnapshotTailReader { _, _ -> error("Read by nobody.") }
        var probes = 0
        var leaseCloses = 0
        var closes = 0

        fun provider(): StoreProvider = object : StoreProvider {
            override val type: String = config.type
            override fun available(config: StoreConfig): Boolean = true
            override fun open(config: StoreConfig): Store = this@OwnStore
        }

        override val location: Any get() = this
        override val durable: Boolean get() = true
        override val holdsSnapshots: Boolean get() = false

        override fun <F : Any> facet(type: Class<F>): F? =
            if (type == StorePool::class.java) type.cast(pool) else null

        override suspend fun probe() {
            probes++
        }

        override fun openLog(context: String, partitions: Int): Opened<EventLog> =
            Opened.of(InMemoryEventLog(partitions, context)) { schemas += "log" }

        override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(InMemorySnapshotStore())

        override fun openSnapshotTails(context: String): SnapshotTailReader = tails

        override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

        override fun openLeases(): Opened<LeaseStore> = Opened.of(ClosingLeases()) { schemas += "leases" }

        override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

        override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

        override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())

        override fun closeStore() {
            closes++
        }

        private inner class ClosingLeases : LeaseStore by InMemoryLeaseStore(), AutoCloseable {
            override fun close() {
                leaseCloses++
            }
        }
    }

    private companion object {
        const val PARTITIONS = 2
    }
}
