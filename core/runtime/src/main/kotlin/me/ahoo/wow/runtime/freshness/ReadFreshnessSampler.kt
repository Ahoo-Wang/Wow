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

package me.ahoo.wow.runtime.freshness

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.runtime.health.RoundFailures
import me.ahoo.wow.runtime.health.currentReport
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.LogGroupNode
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.snapshot.isUnchecked
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Periodically samples every log group of a [ServiceNode] — including standby nodes, because they serve reads — so
 * queries answer their [FreshnessSignal] from memory with zero I/O on the query path (#10343).
 *
 * Every [interval] (10 s by default), for each log group of each hosted context:
 * 1. Reads `EventLog.heads` for all partitions in one round trip and retains at least [lagWindow] (60 s) of heads.
 * 2. Reads `CheckpointStore.list(group)` in one round trip (covering snapshots, backfills, and sinks across all nodes).
 * 3. Pre-filters with `FailureLedger.parkedSubscriptions(watched)` and confirms each returned subscription per
 *    aggregate type via `FailureLedger.list(..., limit = 1)` seeks (so skipped/awaited ledger rows that park no
 *    aggregate never trigger false `behind`, and parked counts above any fixed cap never degrade to `unknown`).
 * 4. Probes each configured store's replica check (`replicaProbes`), treating any `true` within [lagWindow] as a
 *    replica (covering multi-host pools that alternate between primary and standby).
 *
 * A subscription lags ([FreshnessSignal.LAGGING]) when any partition's checkpoint is below the head sampled at least
 * [lagWindow] ago. During the first [lagWindow], it answers [FreshnessSignal.CURRENT] only if checkpoints already reach
 * the oldest sampled head, and [FreshnessSignal.UNKNOWN] otherwise. A missing or failed sample answers
 * [FreshnessSignal.UNKNOWN] for the affected group or store.
 */
@InternalWowApi
class ReadFreshnessSampler(
    val node: ServiceNode,
    /** Additional per-type subscriptions to watch for lag and parked entries (e.g. ES events and ClickHouse sinks). */
    private val extraSubscriptions: (AggregateType) -> Collection<String> = { emptyList() },
    /** Per-store replica probes (`StoreQueries.readsReplica`), keyed by store name. */
    private val replicaProbes: Map<String, suspend () -> Boolean> = emptyMap(),
    val interval: Duration = DEFAULT_INTERVAL,
    val lagWindow: Duration = DEFAULT_LAG_WINDOW,
    readTimeout: Duration = DEFAULT_READ_TIMEOUT,
    val shapeCheckInterval: Duration = DEFAULT_SHAPE_CHECK_INTERVAL,
    shapeReadTimeout: Duration = DEFAULT_SHAPE_READ_TIMEOUT,
    private val context: CoroutineContext = Dispatchers.Default + node.fatals.contextOf(Component.NODE, "freshness"),
    private val nanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    init {
        require(interval.isPositive()) { "The freshness sample interval must be positive." }
        require(lagWindow.isPositive()) { "The freshness lag window must be positive." }
        require(shapeCheckInterval.isPositive()) { "The freshness shape check interval must be positive." }
        require(shapeReadTimeout.isPositive()) { "The freshness shape read timeout must be positive." }
    }

    private val readTimeout: Duration = minOf(readTimeout, interval)
    private val sampleTtl: Duration = interval * 3 + this.readTimeout
    private val headHistory = ConcurrentHashMap<GroupKey, ArrayDeque<HeadSample>>()
    private val groupSnapshots = ConcurrentHashMap<GroupKey, GroupSnapshot>()
    private val standbyTables = ConcurrentHashMap<GroupKey, SampleStatus>()
    private val replicaSamples = ConcurrentHashMap<String, SampleStatus>()
    private val lastReplicaTrue = ConcurrentHashMap<String, Long>()
    private val failing = ConcurrentHashMap<String, Long>()
    private val shapeFreshness = SnapshotShapeFreshness(
        checkInterval = shapeCheckInterval,
        retryInterval = interval,
        readTimeout = shapeReadTimeout,
        nanos = nanos,
        isStopped = ::isStopped,
        read = { action, timeout, failures, block ->
            read(action, timeout, retry = "backs off up to $shapeCheckInterval", failures = failures, block = block)
        },
    )

    @Volatile
    private var running: Job? = null

    /**
     * Starts isolated periodic sampling loops — one per log group, one per standby context's snapshot tables, and one
     * per store replica probe — so a non-cancellable blocking read on one store never stalls healthy groups. Starting
     * twice is a no-op.
     */
    @Synchronized
    fun start() {
        if (running != null) return
        val scope = CoroutineScope(context + SupervisorJob())
        running = scope.coroutineContext[Job]
        node.contexts.values.forEach { ctx ->
            ctx.logGroups.forEach { group ->
                val action = "sample read freshness of ${ctx.context}/${group.store}"
                scope.launchLoop("freshness:${ctx.context}:${group.store}") {
                    reportRound(action, worked = { it }) { sampledRound(action) { sampleGroup(ctx, group, it) } }
                    delay(interval)
                }
            }
            ctx.snapshotMaintenance?.let { maintenance ->
                maintenance.stores().forEach { store ->
                    val hasQueryTypes = maintenance.queryTypesOf(store).isNotEmpty()
                    val action = "sample standby snapshot tables of ${ctx.context}/$store"
                    scope.launchLoop("freshness:tables:${ctx.context}:$store") {
                        reportRound(action, worked = { it }) {
                            sampledRound(action) { failures ->
                                sampleStandbyTables(ctx, store, failures).also {
                                    if (hasQueryTypes) shapeFreshness.notifyIfEnded(ctx.context, maintenance, store)
                                }
                            }
                        }
                        delay(interval)
                    }
                    if (hasQueryTypes) shapeFreshness.launchIn(scope, ctx.context, maintenance, store)
                }
            }
        }
        replicaProbes.forEach { (store, probe) ->
            val action = "sample replica status of $store"
            scope.launchLoop("freshness:replica:$store") {
                reportRound(action, worked = { it }) { sampledRound(action) { sampleReplica(store, probe, it) } }
                delay(interval)
            }
        }
    }

    private suspend fun sampledRound(action: String, block: suspend (RoundFailures) -> Boolean): Boolean {
        val failures = RoundFailures()
        val sampled = block(failures)
        if (!sampled) currentReport(action).clear()
        failures.throwAll()
        return sampled
    }

    /** Stops periodic sampling. */
    @Synchronized
    override fun close() {
        running?.cancel()
        running = null
    }

    /** Takes one complete sample across all log groups, standby tables, due shape checks, and store replica probes. */
    suspend fun sample() {
        if (isStopped()) return
        coroutineScope {
            node.contexts.values.forEach { ctx ->
                ctx.logGroups.forEach { group -> launch { sampleGroup(ctx, group) } }
                ctx.snapshotMaintenance?.let { m ->
                    m.stores().forEach { store ->
                        launch {
                            sampleStandbyTables(ctx, store)
                            if (m.queryTypesOf(store).isNotEmpty()) shapeFreshness.sampleDue(m, store)
                        }
                    }
                }
            }
            replicaProbes.forEach { (store, probe) -> launch { sampleReplica(store, probe) } }
        }
    }

    /**
     * Current [FreshnessSignal] for snapshot queries of [type] (read from [queryStore] if named, else the type's
     * configured query snapshot store). Reads memory only and never suspends.
     */
    fun snapshots(type: AggregateType, queryStore: String? = null): FreshnessSignal {
        val ctx = node.contexts[type.context] ?: return FreshnessSignal.UNKNOWN
        val maintenance = ctx.snapshotMaintenance ?: return FreshnessSignal.UNKNOWN
        if (type !in maintenance.types) return FreshnessSignal.UNKNOWN
        val targets = maintenance.targets
        val storeName = queryStore ?: targets.placementOf(type).query
        var signal = storeReplicaSignal(storeName)
        // Asked before the table is: the audit records the mark it leaves there, then ends.
        if (maintenance.isUnchecked(storeName, type, node.standby)) signal = signal.merge(FreshnessSignal.UNKNOWN)
        if (node.standby) {
            val status = standbyTables[GroupKey(type.context, storeName)]
            if (status == null || !status.readable || isExpired(status.sampledAt)) {
                signal = signal.merge(FreshnessSignal.UNKNOWN)
            } else if (maintenance.rebuilding(type)) {
                signal = signal.merge(FreshnessSignal.REBUILDING)
            }
        } else if (maintenance.rebuilding(type)) {
            signal = signal.merge(FreshnessSignal.REBUILDING)
        }
        val querySubscription = targets.querySubscriptionOf(type)
        signal = signal.merge(subscriptionSignal(type, querySubscription, checkLag = true))
        val table = maintenance.tables()[storeName to type]
        val tableGeneration = table?.generation
        val configuredGeneration = targets.generationOf(storeName, type)
        listOfNotNull(tableGeneration, configuredGeneration).distinct().forEach { generation ->
            val backfill = targets.backfillNameOf(storeName, type, generation)
            signal = signal.merge(subscriptionSignal(type, backfill, checkLag = false))
        }
        val rewriteLedger = MaintenanceSkips.snapshotRewriteOf(storeName, targets.default)
        signal = signal.merge(subscriptionSignal(type, rewriteLedger, checkLag = false))
        signal = signal.merge(shapeFreshness.signal(type.context, type, storeName, table))
        return signal
    }

    /**
     * Current [FreshnessSignal] for `events` queries reading directly from [type]'s event log: always
     * [FreshnessSignal.CURRENT] unless the log store reads from a replica (or its replica probe is unreadable or stale).
     */
    fun logEvents(type: AggregateType, storeName: String? = null): FreshnessSignal {
        val ctx = node.contexts[type.context] ?: return FreshnessSignal.UNKNOWN
        val group = ctx.logGroups.firstOrNull { type in it.types } ?: return FreshnessSignal.UNKNOWN
        return storeReplicaSignal(storeName ?: group.store)
    }

    /**
     * Current [FreshnessSignal] for a read model fed by [subscriptionName] over [type]'s event log (such as an
     * Elasticsearch events sink or a ClickHouse dataset sink), combined with [storeName]'s replica status if given.
     */
    fun subscription(type: AggregateType, subscriptionName: String, storeName: String? = null): FreshnessSignal =
        storeReplicaSignal(storeName).merge(subscriptionSignal(type, subscriptionName, checkLag = true))

    /** Current replica signal for [store]: [FreshnessSignal.UNKNOWN] if reading a replica, unreadable, or stale, else [FreshnessSignal.CURRENT]. */
    internal fun storeReplicaSignal(store: String?): FreshnessSignal {
        if (store == null || store !in replicaProbes) return FreshnessSignal.CURRENT
        val sample = replicaSamples[store] ?: return FreshnessSignal.UNKNOWN
        if (!sample.readable || isExpired(sample.sampledAt)) return FreshnessSignal.UNKNOWN
        val seenTrueAt = lastReplicaTrue[store] ?: return FreshnessSignal.CURRENT
        return if (nanos() - seenTrueAt <= lagWindow.inWholeNanoseconds) {
            FreshnessSignal.UNKNOWN
        } else {
            FreshnessSignal.CURRENT
        }
    }

    private fun isStopped(): Boolean =
        node.state == ServiceNode.State.STOPPING || node.state == ServiceNode.State.STOPPED

    private fun isExpired(sampledAt: Long): Boolean = nanos() - sampledAt > sampleTtl.inWholeNanoseconds

    private fun subscriptionSignal(
        type: AggregateType,
        subscriptionName: String,
        checkLag: Boolean,
    ): FreshnessSignal {
        val ctx = node.contexts[type.context] ?: return FreshnessSignal.UNKNOWN
        val group = ctx.logGroups.firstOrNull { type in it.types } ?: return FreshnessSignal.UNKNOWN
        val snapshot = groupSnapshots[GroupKey(type.context, group.store)] ?: return FreshnessSignal.UNKNOWN
        if (!snapshot.readable || isExpired(snapshot.sampledAt)) return FreshnessSignal.UNKNOWN
        val parkedSignal = when {
            !snapshot.parkedReadable -> FreshnessSignal.UNKNOWN
            subscriptionName !in snapshot.watchedSubscriptions -> FreshnessSignal.UNKNOWN
            type in snapshot.parkedBySubscription[subscriptionName].orEmpty() -> return FreshnessSignal.HELD
            else -> FreshnessSignal.CURRENT
        }
        if (!checkLag) return parkedSignal
        return parkedSignal.merge(lagSignal(snapshot, subscriptionName))
    }

    private fun lagSignal(snapshot: GroupSnapshot, subscriptionName: String): FreshnessSignal {
        val saved = snapshot.checkpoints[subscriptionName].orEmpty()
        val reachedReference = (0 until snapshot.partitions).all { partition ->
            (saved[partition] ?: 0L) >= snapshot.referenceHeads[partition]
        }
        if (!reachedReference) {
            return if (snapshot.hasFullWindow) FreshnessSignal.LAGGING else FreshnessSignal.UNKNOWN
        }
        val proof = snapshot.proofHeads ?: return FreshnessSignal.CURRENT
        val reachedProof = (0 until snapshot.partitions).all { partition ->
            (saved[partition] ?: 0L) >= proof[partition]
        }
        return if (reachedProof) FreshnessSignal.CURRENT else FreshnessSignal.UNKNOWN
    }

    private suspend fun sampleStandbyTables(ctx: ContextNode, store: String, failures: RoundFailures? = null): Boolean {
        val maintenance = ctx.snapshotMaintenance?.takeIf { !isStopped() && node.standby } ?: return false
        val ok = read("read snapshot tables of ${ctx.context}/$store", failures = failures) {
            maintenance.refreshTables(store)
        }
        standbyTables[GroupKey(ctx.context, store)] = SampleStatus(sampledAt = nanos(), readable = ok != null)
        return true
    }

    private suspend fun sampleReplica(
        store: String,
        probe: suspend () -> Boolean,
        failures: RoundFailures? = null,
    ): Boolean {
        if (isStopped()) return false
        val result = read("check replica status of store $store", failures = failures) { probe() }
        val now = nanos()
        replicaSamples[store] = SampleStatus(sampledAt = now, readable = result != null)
        if (result == true) lastReplicaTrue[store] = now
        return true
    }

    private suspend fun sampleGroup(ctx: ContextNode, group: LogGroupNode, failures: RoundFailures? = null): Boolean {
        if (isStopped()) return false
        val key = GroupKey(ctx.context, group.store)
        val partitions = group.log.partitions
        val (checkpointsStore, ledger) = portsOf(ctx, group)
        val checkpointGroup = CheckpointGroup.of(ctx.group)

        val headsMap = read("read heads of ${ctx.context}/${group.store}", failures = failures) {
            group.log.heads((0 until partitions).toList())
        }
        val headsAt = nanos()
        val window = headsMap?.let {
            recordHeads(key, headsAt, LongArray(partitions) { partition -> it[partition] ?: 0L })
        }
        val checkpointsList = read("read checkpoints of ${ctx.context}/${group.store}", failures = failures) {
            checkpointsStore.list(checkpointGroup)
        }
        if (window == null || checkpointsList == null) {
            groupSnapshots[key] = GroupSnapshot.unreadable(nanos())
            return true
        }

        val bySubscription = HashMap<String, MutableMap<Int, Long>>()
        checkpointsList.forEach { checkpoint ->
            bySubscription.getOrPut(checkpoint.subscription) { HashMap() }[checkpoint.partition] = checkpoint.position
        }

        val watched = watchedSubscriptions(ctx, group)
        val parkedBySubscription = sampleParked(ctx, group, ledger, watched, failures)

        groupSnapshots[key] = GroupSnapshot(
            sampledAt = nanos(),
            readable = true,
            partitions = partitions,
            referenceHeads = window.referenceHeads,
            proofHeads = window.proofHeads,
            hasFullWindow = window.hasFullWindow,
            checkpoints = bySubscription,
            watchedSubscriptions = watched.keys.mapTo(HashSet()) { it.name },
            parkedReadable = parkedBySubscription != null,
            parkedBySubscription = parkedBySubscription.orEmpty(),
        )
        return true
    }

    private fun portsOf(ctx: ContextNode, group: LogGroupNode): Pair<CheckpointStore, FailureLedger> =
        if (group.store == ctx.backends.store) {
            ctx.backends.checkpoints to ctx.backends.ledger
        } else {
            val found = ctx.backends.groups.first { it.store == group.store }
            found.checkpoints to found.ledger
        }

    private fun recordHeads(key: GroupKey, now: Long, heads: LongArray): HeadWindow {
        val deque = headHistory.computeIfAbsent(key) { ArrayDeque() }
        synchronized(deque) {
            deque.addLast(HeadSample(now, heads))
            val windowNanos = lagWindow.inWholeNanoseconds
            val ttlNanos = sampleTtl.inWholeNanoseconds
            var referenceIndex = -1
            for (index in deque.indices) {
                if (now - deque[index].at >= windowNanos) {
                    referenceIndex = index
                } else {
                    break
                }
            }
            if (referenceIndex >= 0) {
                repeat(referenceIndex) { deque.removeFirst() }
                val reference = deque.first()
                val next = deque[1]
                val gap = next.at - reference.at > ttlNanos
                return HeadWindow(reference.heads, next.heads.takeIf { gap }, hasFullWindow = true)
            }
            return HeadWindow(deque.first().heads, proofHeads = null, hasFullWindow = false)
        }
    }

    private fun watchedSubscriptions(ctx: ContextNode, group: LogGroupNode): Map<SubscriptionId, Set<AggregateType>> {
        val watched = LinkedHashMap<SubscriptionId, MutableSet<AggregateType>>()
        fun watch(name: String, type: AggregateType) {
            watched.getOrPut(SubscriptionId(ctx.context, name)) { LinkedHashSet() } += type
        }
        val maintenance = ctx.snapshotMaintenance
        if (maintenance != null) {
            val targets = maintenance.targets
            val tables = maintenance.tables()
            group.types.forEach { type ->
                if (type !in maintenance.types) return@forEach
                val storeName = targets.placementOf(type).query
                watch(targets.querySubscriptionOf(type), type)
                val tableGen = tables[storeName to type]?.generation
                val configGen = targets.generationOf(storeName, type)
                listOfNotNull(tableGen, configGen).distinct().forEach { gen ->
                    watch(targets.backfillNameOf(storeName, type, gen), type)
                }
                watch(MaintenanceSkips.snapshotRewriteOf(storeName, targets.default), type)
            }
        }
        group.types.forEach { type ->
            extraSubscriptions(type).forEach { name -> watch(name, type) }
        }
        return watched
    }

    private suspend fun sampleParked(
        ctx: ContextNode,
        group: LogGroupNode,
        ledger: FailureLedger,
        watched: Map<SubscriptionId, Set<AggregateType>>,
        failures: RoundFailures?,
    ): Map<String, Set<AggregateType>>? {
        if (watched.isEmpty()) return emptyMap()
        val candidates = read("list parked subscriptions of ${ctx.context}/${group.store}", failures = failures) {
            ledger.parkedSubscriptions(watched.keys)
        } ?: return null
        watched.keys.forEach { sub ->
            if (sub !in candidates) failing.remove("check parked entries of ${sub.context}/${sub.name}")
        }
        if (candidates.isEmpty()) return emptyMap()
        val parked = HashMap<String, Set<AggregateType>>()
        for (subscription in candidates) {
            val types = watched[subscription] ?: continue
            val action = "check parked entries of ${subscription.context}/${subscription.name}"
            val found = read(action, failures = failures) { parkedTypesOf(ledger, subscription, types) } ?: return null
            if (!found.readable) {
                failures?.record(action, IllegalStateException("Parked seek did not advance."))
                return null
            }
            if (found.types.isNotEmpty()) parked[subscription.name] = found.types
        }
        return parked
    }

    /**
     * Finds which of [candidateTypes] have at least one parked entry under [subscription] by seeking past each
     * encountered aggregate type with `limit = 1` in code-point order, avoiding any fixed `maxParked` cap and
     * filtering out non-parked ledger rows that `parkedSubscriptions` may still report.
     */
    private suspend fun parkedTypesOf(
        ledger: FailureLedger,
        subscription: SubscriptionId,
        candidateTypes: Set<AggregateType>,
    ): ParkedTypesResult {
        val found = HashSet<AggregateType>()
        var after: AggregateRef? = null
        var steps = 0
        while (steps < MAX_PARKED_SEEK_STEPS) {
            steps++
            val entry = ledger.list(subscription, after = after, limit = 1).firstOrNull() ?: break
            val type = entry.ref.type
            if (type in candidateTypes) {
                found += type
                if (found.size == candidateTypes.size) break
            }
            val jump = AggregateRef(type, HIGH_KEY, HIGH_KEY)
            val nextAfter = if (compareRefs(jump, entry.ref) > 0) jump else entry.ref
            if (after != null && compareRefs(nextAfter, after) <= 0) return ParkedTypesResult(false, emptySet())
            after = nextAfter
        }
        if (steps >= MAX_PARKED_SEEK_STEPS) return ParkedTypesResult(readable = false, types = emptySet())
        return ParkedTypesResult(readable = true, types = found)
    }

    @Suppress("TooGenericExceptionCaught") // Sampled read failures degrade to UNKNOWN and surface via RoundFailures.
    private suspend fun <T : Any> read(
        action: String,
        timeout: Duration = readTimeout,
        retry: String? = null,
        failures: RoundFailures? = null,
        block: suspend () -> T,
    ): T? {
        val answer = try {
            withTimeoutOrNull(timeout) { block() }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            Fatals.fatalIn(failure)?.let { throw it }
            // Inside a loop, LoopReport owns the single WARN/INFO log; direct sample() calls log here.
            if (failures != null) failures.record(action, failure) else failed(action, timeout, retry, failure)
            return null
        }
        if (answer == null) {
            val timedOut = StorageTimeoutException(timeout.toJavaDuration())
            if (failures != null) failures.record(action, timedOut) else failed(action, timeout, retry, null)
            return null
        }
        if (failures != null) return answer
        failing.remove(action)?.let { since ->
            logger.info { "Node ${node.node} can $action again, after ${(nanos() - since).nanoseconds}." }
        }
        return answer
    }

    private fun failed(action: String, timeout: Duration, retry: String?, failure: Exception?) {
        val what = if (failure == null) "takes longer than $timeout to $action" else "fails to $action"
        val again = retry ?: "tries again every $interval"
        if (failing.putIfAbsent(action, nanos()) != null) {
            val detail = retry ?: "sampling again in $interval"
            logger.debug(failure?.redacted()) { "Node ${node.node} $what again; $detail." }
            return
        }
        logger.warn(failure?.redacted()) {
            "Node ${node.node} $what, and $again; affected query models answer " +
                "Wow-Freshness: unknown until the read succeeds."
        }
    }

    private data class GroupKey(val context: String, val store: String)
    private class HeadSample(val at: Long, val heads: LongArray)
    private class HeadWindow(val referenceHeads: LongArray, val proofHeads: LongArray?, val hasFullWindow: Boolean)
    private class ParkedTypesResult(val readable: Boolean, val types: Set<AggregateType>)
    private class SampleStatus(val sampledAt: Long, val readable: Boolean)

    private class GroupSnapshot(
        val sampledAt: Long,
        val readable: Boolean,
        val partitions: Int,
        val referenceHeads: LongArray,
        val proofHeads: LongArray?,
        val hasFullWindow: Boolean,
        val checkpoints: Map<String, Map<Int, Long>>,
        val watchedSubscriptions: Set<String>,
        val parkedReadable: Boolean,
        val parkedBySubscription: Map<String, Set<AggregateType>>,
    ) {
        companion object {
            fun unreadable(sampledAt: Long): GroupSnapshot = GroupSnapshot(
                sampledAt = sampledAt,
                readable = false,
                partitions = 0,
                referenceHeads = LongArray(0),
                proofHeads = null,
                hasFullWindow = false,
                checkpoints = emptyMap(),
                watchedSubscriptions = emptySet(),
                parkedReadable = false,
                parkedBySubscription = emptyMap(),
            )
        }
    }

    @InternalWowApi
    companion object {
        val DEFAULT_INTERVAL: Duration = 10.seconds
        val DEFAULT_LAG_WINDOW: Duration = 60.seconds
        val DEFAULT_READ_TIMEOUT: Duration = 5.seconds
        val DEFAULT_SHAPE_CHECK_INTERVAL: Duration = 1.hours
        val DEFAULT_SHAPE_READ_TIMEOUT: Duration = 2.minutes

        /** Valid UTF-8 non-blank Unicode code point near the top of the code-point space for per-type index seeks. */
        private val HIGH_KEY: String = String(Character.toChars(0x10FFFD)).repeat(4)
        private const val MAX_PARKED_SEEK_STEPS = 1_000
        private val logger = KotlinLogging.logger {}

        private fun compareRefs(left: AggregateRef, right: AggregateRef): Int =
            compareCodePoints(left.type.context, right.type.context).takeIf { it != 0 }
                ?: compareCodePoints(left.type.name, right.type.name).takeIf { it != 0 }
                ?: compareCodePoints(left.tenantId, right.tenantId).takeIf { it != 0 }
                ?: compareCodePoints(left.id, right.id)

        private fun compareCodePoints(left: String, right: String): Int {
            var i = 0
            var j = 0
            while (i < left.length && j < right.length) {
                val a = left.codePointAt(i)
                val b = right.codePointAt(j)
                if (a != b) return a.compareTo(b)
                i += Character.charCount(a)
                j += Character.charCount(b)
            }
            return (left.length - i).compareTo(right.length - j)
        }
    }
}
