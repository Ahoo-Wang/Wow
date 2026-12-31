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

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.mongo.MongoPoolGauge
import me.ahoo.wow.runtime.log.HandoffLog
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.tailFiltered
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.ServiceLoader
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder

/**
 * The saga pipeline's depths and the stores' calls, logged once a second as `bench-pipeline {json}` at WARN, only
 * with `bench.pipeline.enabled=true` (off by default, so every other run measures a node that counts none of it):
 * where a command's chain queues between one commit and the next, which the executor's in-flight count does not
 * see. One line a second for the node, the shape of `bench-signals`' and `bench-query-limits`':
 * `{"t": <seconds since start>, "<section>": {"<field>": <number>, …}, …}`, every value a number, so a reader takes a
 * section it knows and passes over one it does not. A section is left out while the node has nothing for it.
 *
 * - `appendDepth`, now, summed over the contexts: `queued`, the appends not taken into a batch yet (the
 *   `wow.log.append_queue.depth` gauge's read); `handedStreams`, the streams of the lanes' groups handed to the
 *   committers and not yet taken into a call.
 * - `appendCalls`, cumulative from the node's start: the `calls` of the log ([EventLog.appendAll]) and the `streams`
 *   they carried. Streams over calls between two lines is the mean call of that second.
 * - `appendClock`, cumulative from the node's start: the `calls` again, and their time, `call`, from each one's entry to
 *   its return, thrown or not, in microseconds summed over them. Its growth over that of the calls between two lines is
 *   the mean call of that second.
 * - `snapshotClock`, cumulative from the node's start, the same for the snapshots' writes ([SnapshotStore.saveAll]):
 *   the `calls`, their time `call` and the `snapshots` they carried, and `writing` now, the calls in the store.
 * - `views`, of the snapshot subscriptions' shared states (#8687): the views `held` and the `bytes` they hold now, and
 *   cumulative from the node's start the views evicted over the capacity (`evictedCapacity`), over the bytes
 *   (`evictedBytes`), past their age (`evictedTtl`) and once every reader passed them (`evictedPassed`).
 * - `handoff`, cumulative from the node's start: the entries the tails `delivered` from memory and their `storeReads`.
 * - `window` and `windowMax`, now, per subscription: the entries its workers took above their watermarks, summed over
 *   the partitions and the largest one partition's, against its in-flight bound (`wow.subscription.max-in-flight`).
 * - `pool`, now, the store's connection pool: on PostgreSQL, HikariCP's `active` and `idle` connections, the threads
 *   `waiting` for one and its `max` (its public pool MXBean; the server sets no size, so HikariCP's default of 10 is
 *   every append, snapshot write, checkpoint, tail read and load of the node); on MongoDB, the check-outs `waiting`
 *   and a server pool's `max` ([MongoPoolGauge], which the client is built with). `pool.<bean>` for each, when there
 *   are several.
 *
 * - `outcomes`, cumulative from the node's start: what the node names to its observers, counted by [BenchOutcomes],
 *   the line's one observer: the commands that arrived and were refused, the forwards taken from peers and those that
 *   failed by outcome, the executions, the appends' outcomes and the state cache's.
 *
 * Every read is of an atomic or volatile field, with no lock taken on the path a command or an entry runs. The calls
 * of the stores are timed around the stores, not in them: with the line on, the PostgreSQL and MongoDB providers give
 * a [TimedStore], whose log and snapshots add each merged call to [BenchStoreTimes] (two clock reads and five atomic
 * adds a call, none an append) and pass everything else on. The hand-off's channels have no depth to read without a
 * count on every entry, and the throttle's waiters are behind its monitor, so neither is here; the throttled
 * partitions are the `partitionThrottled` less `partitionUnthrottled` of `bench-signals`.
 *
 * The node's queues are Wow's internal API, which an application does not use (the architecture's internal opt-in
 * rule): this class is the benchmark server's one exception, a reader of the node it measures, its store wrappers
 * nested in it for that. No other class of the server names those types, so a change to them breaks this file alone.
 */
@OptIn(InternalWowApi::class)
class BenchPipeline(private val sections: () -> Map<String, Map<String, Number>>?) : AutoCloseable {
    private val started = System.currentTimeMillis()
    private val ticker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "bench-pipeline").apply { isDaemon = true }
    }

    fun start() {
        ticker.scheduleAtFixedRate({ snapshot()?.let { log.warn("bench-pipeline {}", it) } }, 1, 1, TimeUnit.SECONDS)
    }

    override fun close() {
        ticker.shutdownNow()
    }

    /** The sections as one JSON object, in their order; null when there are none. */
    fun snapshot(): String? {
        val read = sections()?.filterValues { it.isNotEmpty() }
        if (read.isNullOrEmpty()) return null
        return buildString {
            append("{\"t\":").append((System.currentTimeMillis() - started) / MILLIS_PER_SECOND)
            read.forEach { (section, fields) ->
                append(",\"").append(section).append("\":{")
                append(fields.entries.joinToString(",") { "\"${it.key}\":${it.value}" })
                append('}')
            }
            append('}')
        }
    }

    /** The calls of one kind a store took ([timed]): how many, what they carried, their time, and those in it now. */
    class BenchCallTimes {
        private val made = LongAdder()
        private val carried = LongAdder()
        private val spent = LongAdder()
        private val flying = AtomicInteger()

        /** The calls that ended, thrown ones among them. */
        val calls: Long get() = made.sum()

        /** The streams or snapshots those calls carried. */
        val items: Long get() = carried.sum()

        /** Those calls' time, in microseconds summed over them. */
        val micros: Long get() = spent.sum() / NANOS_PER_MICRO

        /** The calls in the store now. */
        val inFlight: Int get() = flying.get()

        /** Runs [call], one of [items] streams or snapshots, timed to its return or its failure. */
        suspend fun <T> timed(items: Int, call: suspend () -> T): T {
            flying.incrementAndGet()
            val started = System.nanoTime()
            try {
                return call()
            } finally {
                spent.add(System.nanoTime() - started)
                carried.add(items.toLong())
                // Last, so a reader of the calls sees the time and the items of each one it counts.
                made.increment()
                flying.decrementAndGet()
            }
        }

        private companion object {
            const val NANOS_PER_MICRO = 1_000L
        }
    }

    /** The node's store calls: its logs' [appends] and its snapshots' [saves], of every store and context together. */
    class BenchStoreTimes(
        val appends: BenchCallTimes = BenchCallTimes(),
        val saves: BenchCallTimes = BenchCallTimes(),
    )

    /** [inner], its group appends added to [times]; the optional capabilities the runtime asks a log for passed on. */
    internal class TimedEventLog(private val inner: EventLog, private val times: BenchCallTimes) :
        EventLog by inner,
        AppendConcurrency,
        FilteredTailLog {
        override val catchUpAppendsInFlight: Int get() = (inner as? AppendConcurrency)?.catchUpAppendsInFlight ?: 0

        override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> =
            inner.tailFiltered(partition, after, aggregates)

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            times.timed(streams.size) { inner.appendAll(streams) }
    }

    /** [inner], its group saves added to [times]. */
    internal class TimedSnapshotStore(private val inner: SnapshotStore, private val times: BenchCallTimes) :
        SnapshotStore by inner {
        override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> =
            times.timed(snapshots.size) { inner.saveAll(snapshots) }
    }

    /**
     * [inner], its logs and snapshots timed. Every member [Store] leaves open is passed on, so the node finds the
     * facets, the health and the tails of the store itself. [inner] keeps its ports: it creates their schemas and
     * closes them, once, as this store closes.
     */
    internal class TimedStore(private val inner: Store, private val times: BenchStoreTimes) : Store(inner.config) {
        override val location: Any get() = inner.location
        override val durable: Boolean get() = inner.durable
        override val holdsLogs: Boolean get() = inner.holdsLogs
        override val holdsSnapshots: Boolean get() = inner.holdsSnapshots

        override fun <F : Any> facet(type: Class<F>): F? = inner.facet(type)

        override suspend fun probe() = inner.probe()

        override fun openLog(context: String, partitions: Int): Opened<EventLog> =
            opened(TimedEventLog(inner.log(context, partitions), times.appends))

        override fun openSnapshots(context: String): Opened<SnapshotStore> =
            opened(TimedSnapshotStore(inner.snapshots(context), times.saves))

        override fun openSnapshotTails(context: String): SnapshotTailReader? = inner.snapshotTails(context)

        override fun openCheckpoints(): Opened<CheckpointStore> = opened(inner.checkpoints)

        /** Never the lease store itself: PostgreSQL's closes, and [inner] closes it. */
        override fun openLeases(): Opened<LeaseStore> = opened(object : LeaseStore by inner.leases {})

        override fun openLedger(): Opened<FailureLedger> = opened(inner.ledger)

        override fun openReservations(): Opened<ReservationStore> = opened(inner.reservations)

        override fun openTimers(context: String, partitions: Int): Opened<TimerStore> =
            opened(inner.timers(context, partitions))

        override fun closeStore() = inner.close()

        override fun toString(): String = inner.toString()

        /** [port], a port of [inner]'s or over one, whose schema [inner] creates with those of its other ports. */
        private fun <P : Any> opened(port: P): Opened<P> = Opened.of(port) { inner.createSchemas() }
    }

    /** [inner], each store it opens a [TimedStore]. */
    internal class TimedStoreProvider(private val inner: StoreProvider, private val times: BenchStoreTimes) :
        StoreProvider by inner {
        override fun open(config: StoreConfig): Store = TimedStore(inner.open(config), times)
    }

    companion object {
        private val log = LoggerFactory.getLogger(BenchPipeline::class.java)
        private const val MILLIS_PER_SECOND = 1_000

        /** The line of the node among [beans]. */
        fun of(beans: BeanFactory): BenchPipeline {
            val node = beans.getBean(ServiceNode::class.java)
            val listed = beans as? ListableBeanFactory
            val hikari = listed?.getBeansOfType(HikariDataSource::class.java).orEmpty()
            val gauges = listed?.getBeansOfType(MongoPoolGauge::class.java).orEmpty()
            val outcomes = listed?.getBeansOfType(BenchOutcomes::class.java).orEmpty().values.firstOrNull()
            val times = listed?.getBeansOfType(BenchStoreTimes::class.java).orEmpty().values.firstOrNull()
                ?: BenchStoreTimes()
            return BenchPipeline {
                sectionsOf(node, times) + poolsOf(hikari, gauges) +
                    outcomes?.let { mapOf("outcomes" to it.counts()) }.orEmpty()
            }
        }

        /** The provider of [type] on the classpath, each store it opens timed into [times]. */
        internal fun timedProvider(type: String, times: BenchStoreTimes): StoreProvider =
            TimedStoreProvider(ServiceLoader.load(StoreProvider::class.java).single { it.type == type }, times)

        /**
         * The pools of [hikari] and [gauges] now, as `pool`, or `pool.<bean>` each when there are several: a pool not
         * started yet says nothing.
         */
        internal fun poolsOf(
            hikari: Map<String, HikariDataSource>,
            gauges: Map<String, MongoPoolGauge>,
        ): Map<String, Map<String, Number>> {
            val pools = hikari.mapValues { (_, source) ->
                source.hikariPoolMXBean?.let { pool ->
                    linkedMapOf(
                        "active" to pool.activeConnections,
                        "idle" to pool.idleConnections,
                        "waiting" to pool.threadsAwaitingConnection,
                        "max" to source.maximumPoolSize,
                    )
                }.orEmpty()
            } + gauges.mapValues { (_, gauge) ->
                gauge.waiting()?.let { waiting ->
                    linkedMapOf("waiting" to waiting, "max" to (gauge.maxConnections ?: 0))
                }.orEmpty()
            }
            return if (pools.size == 1) mapOf("pool" to pools.values.single()) else pools.mapKeys { "pool.${it.key}" }
        }

        /**
         * The sections of [node] now: its contexts' append queues, its stores' calls ([times]), its log groups'
         * hand-off logs and positions.
         */
        private fun sectionsOf(node: ServiceNode, times: BenchStoreTimes): Map<String, Map<String, Number>> {
            val queues = node.contexts.values.map { it.log }
            val groups = node.contexts.values.flatMap { it.logGroups }
            // A group's log is its hand-off log (ContextAssembly hands each group's commits to its tails).
            val handoffs = groups.mapNotNull { it.log as? HandoffLog }
            val positions = groups.flatMap { it.subscriptions.positions() }.groupBy { it.subscription }.toSortedMap()
            val snapshots = node.contexts.values.flatMap { it.snapshotSubscriptions }
            return buildMap {
                put(
                    "appendDepth",
                    linkedMapOf(
                        "queued" to queues.sumOf { it.queued },
                        "handedStreams" to queues.sumOf { it.handedStreams },
                    ),
                )
                putAll(callsOf(times))
                put("views", viewsOf(snapshots.map { it.views }.distinct()))
                if (handoffs.isNotEmpty()) {
                    put(
                        "handoff",
                        linkedMapOf(
                            "delivered" to handoffs.sumOf { it.delivered },
                            "storeReads" to handoffs.sumOf { it.storeReads },
                        ),
                    )
                }
                put("window", positions.mapValues { (_, each) -> each.sumOf { it.inFlight } })
                put("windowMax", positions.mapValues { (_, each) -> each.maxOf { it.inFlight } })
            }
        }

        /** The sections of the stores' calls, `appendCalls`, `appendClock` and `snapshotClock`; none of a kind not called. */
        internal fun callsOf(times: BenchStoreTimes): Map<String, Map<String, Number>> = buildMap {
            val appends = times.appends
            val calls = appends.calls
            if (calls > 0) {
                put("appendCalls", linkedMapOf("calls" to calls, "streams" to appends.items))
                put("appendClock", linkedMapOf("calls" to calls, "call" to appends.micros))
            }
            val saves = times.saves
            val writes = saves.calls
            if (writes > 0) {
                put(
                    "snapshotClock",
                    linkedMapOf(
                        "calls" to writes,
                        "call" to saves.micros,
                        "snapshots" to saves.items,
                        "writing" to saves.inFlight,
                    ),
                )
            }
        }

        /** The `views` section: what the snapshot subscriptions' shared states hold now, and what they evicted, by why. */
        internal fun viewsOf(views: List<SharedStates>): Map<String, Number> = linkedMapOf(
            "held" to views.sumOf { it.size },
            "bytes" to views.sumOf { it.bytes },
            "evictedCapacity" to views.sumOf { it.evictions.capacity },
            "evictedBytes" to views.sumOf { it.evictions.bytes },
            "evictedTtl" to views.sumOf { it.evictions.ttl },
            "evictedPassed" to views.sumOf { it.evictions.passed },
        )
    }
}

/** [BenchPipeline] on the node, with `bench.pipeline.enabled=true` only. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "bench.pipeline", name = ["enabled"], havingValue = "true")
class BenchPipelineConfiguration {
    @Bean(initMethod = "start", destroyMethod = "close")
    fun benchPipeline(beans: BeanFactory): BenchPipeline = BenchPipeline.of(beans)

    /** The node's outcomes, counted by an observer the host composes with any other ([BenchOutcomes]). */
    @Bean
    fun benchOutcomes(): BenchOutcomes = BenchOutcomes()

    /** The calls of the node's PostgreSQL and MongoDB stores, which the line reads. */
    @Bean
    fun benchStoreTimes(): BenchPipeline.BenchStoreTimes = BenchPipeline.BenchStoreTimes()

    /** The PostgreSQL provider, timed: a bean takes the place of the one of its type on the classpath. */
    @Bean
    fun benchPostgresStores(times: BenchPipeline.BenchStoreTimes): StoreProvider =
        BenchPipeline.timedProvider("postgres", times)

    /** The MongoDB provider, timed as the PostgreSQL one is. */
    @Bean
    fun benchMongoStores(times: BenchPipeline.BenchStoreTimes): StoreProvider =
        BenchPipeline.timedProvider("mongo", times)
}
