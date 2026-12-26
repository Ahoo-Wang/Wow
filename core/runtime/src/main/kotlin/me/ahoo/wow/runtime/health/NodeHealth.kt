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

package me.ahoo.wow.runtime.health

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.runtimes
import me.ahoo.wow.runtime.source.InvalidTopicPartitionsException
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException
import me.ahoo.wow.runtime.subscription.PausedPartition
import me.ahoo.wow.runtime.subscription.StalledPartition
import me.ahoo.wow.runtime.subscription.SubscriptionPauses
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The health of a [node], host-agnostic: a host maps it to its probes (Spring Boot's Actuator, say).
 *
 * **Components** ([health]), each `UP`, `DEGRADED` or `DOWN` by the [options]:
 *
 * - `node`: the node's lifecycle state; `DOWN` unless it is `RUNNING`, and `DOWN` for good once the node is fatal
 *   ([NodeFatals]), with the fatal error under `fatal`. Lists any aggregate types recorded in the log stores that the
 *   service's model does not know under [UNMODELLED_LOG_TYPES] without changing its status (#10331).
 * - `ownership`: each lease group the node takes part in (each context's; each topic's it reads):
 * the partitions it owns against its share by HRW, the members, whether a hand-over is in progress,
 *   and the context's lease store. `DOWN` when the lease store is down, when the ownership does not run, or when the
 *   node has owned none of a share that is not empty for [HealthOptions.handoverGrace]; `DEGRADED` when it owns
 *   another set than its share for that long, the lease store failed lately, or the node stepped out of the group for
 *   good (`steppedOut`: after its fatal error, or once its lease renewals ended), forwarding its commands to the
 *   group's other nodes. On a node on standby
 *   ([ServiceNode.standby]), which joins no lease group until it is activated, a group that does not run
 *   is `UP`, marked `standby`: the node serves reads.
 * - `stores`: each event log (one per log group), from the node's own calls, [NodeSampler]'s reads of its heads, and a
 *   fallback probe of partition 0's head every [HealthOptions.sampleInterval] when the sample did not read it (standby,
 *   no owned partitions, or unread), plus each store instance the write path needs (one holding a log, a type's primary
 *   snapshot store) from its probe ([me.ahoo.wow.spi.store.Store.probe]): the last success, the failures lately and
 *   since when they fail. `DOWN` when its calls have failed (or its probe has not answered) for
 *   [HealthOptions.storeDownAfter] with no success since.
 * - `secondaryStores`: each other placed store instance (an additional snapshot store, a query or search store), from
 *   its probe, as `stores` shows one; never part of readiness: its outage degrades the reads it serves, not the node.
 * - `topics`: each topic the node reads, by where it is in joining its lease group:
 *   `DOWN` while it is joining when [HealthOptions.topicsRequired], `DEGRADED` otherwise; `UP`, marked `standby`, while
 *   a node on standby has not joined it.
 * - `subscriptions`: each subscription of each runtime, by its group and name, from the node's last sample
 *   ([NodeSampler]): its lag behind the head of its log or topic in the partitions it runs here, its parked entries
 *   (the service's, from the ledgers: each context's `snapshot` its own), the partitions it has paused
 *   ([SubscriptionPauses], each runtime's systemic pauses), those it stalled in, those it cannot read, and those it
 *   waits idle behind a log head in ([SubscriptionsHealth]). Never `DOWN`: a subscription that falls behind does not
 *   stop the node from serving.
 * - `schedules`: unknown non-sharded `@OnSchedule` jobs whose ticks this node keeps retrying (`unknownJobs`,
 *   `<context>.<job>`, [SchedulesHealth]); `DEGRADED` while any is present, never `DOWN` and never part of readiness.
 * - `loops`: the background loops whose rounds have failed for [HealthOptions.storeDownAfter] with none that worked
 *   between them, though the stores may answer their probes ([LoopsHealth]); `DEGRADED` while there is one, never
 *   `DOWN` and never part of readiness.
 * - `executor`: the commands in flight against `wow.executor.max-in-flight`, and per context the
 *   executor's commands, appends queued, and detached `accepted` counts (`retrying`, `waitingForLedger`, `overflow`);
 *   `DEGRADED` at [HealthOptions.executorSaturation] or whenever `waitingForLedger > 0` or `overflow > 0`.
 * - `liveness`: see [liveness].
 *
 * **Readiness** ([readiness], whether the node can serve traffic): `node`, `stores`, `ownership` and `topics`; `DOWN`
 * when one of them is, `UP` otherwise (a degraded node still serves).
 *
 * **Liveness** ([liveness], whether the process is stuck, so a restart helps): `DOWN` from the node's first fatal error
 * ([ServiceNode.fatals]: an error of the JVM its own work met, out of memory say; [NodeFatals.isFatal]) until the
 * process ends, whatever the node's state, with that error under `fatal` (the part of the node, what it ran, the
 * partition, the error's class, when) and the count of them under `fatalErrors`: nothing in the process recovers from
 * it. Then `DOWN` for good once one of its loops ended ([endedLiveness]), the first named under `ended`. Otherwise
 * `DOWN` only when the node runs and, for [HealthOptions.stallTimeout], one of these holds:
 *
 * - `dispatcher`: its dispatcher has not ticked;
 * - `drivers`: the dispatcher of the backends' blocking driver calls ([drivers]) has not run a tick of its own. Every
 *   store and topic call of the node runs there, so a wedged one (every carrier of the virtual threads pinned, say)
 *   stops the node's leases, heartbeats and reads, with no call failing;
 * - `reconcile`: a reconcile of one of its lease groups has finished no step. The node left the group's members after
 *   the group's `reconcileTimeout`, which is shorter, so the others run its partitions meanwhile;
 * - `kernel`: commands are in flight, every log answered within that time, and none finished in it.
 *
 * Each is measured on its own (the drivers tick on the drivers alone), so more than one may hold at once: the details
 * list every one under `stalls`, in this order, and name the first as `stalled`.
 *
 * A storage outage never fails it: a store call that fails or times out returns, and a reconcile waiting on a slow
 * store ends once it answers, while a restart would not bring the stores back, and a restart storm would only add
 * load to them. So the bound is minutes, well above what a slow store under load takes. A starting node is `DOWN` only
 * as `reconcile`, a reconcile of `group` having finished no step for `stalledMillis` past it; a stopping node is live.
 *
 * A probe reads what was recorded and sampled: it never calls a store. [sampler], the node's one sampler, which its
 * owner starts and closes, samples the node; each of its samples probes the stores the node has not called and checks
 * the hand-overs. [start] starts the dispatcher's tick, once the node has started; [close] stops it.
 */
@InternalWowApi
class NodeHealth(
    val node: ServiceNode,
    /** The node's one sampler, which its gauges read too; its owner starts and closes it. */
    private val sampler: NodeSampler,
    val options: HealthOptions = HealthOptions(),
    private val context: CoroutineContext = Dispatchers.Default + node.fatals.contextOf(Component.NODE, "health"),
    /** Where the backends run their blocking driver calls: [VirtualThreads.dispatcher], which every backend shares. */
    private val drivers: CoroutineContext = VirtualThreads.dispatcher,
    private val nanos: () -> Long = System::nanoTime,
    /**
     * The partitions a runtime has paused: by default what it tells as [SubscriptionPauses]; a host or
     * a test may give another source.
     */
    private val pausedOf: (SubscriptionRuntime) -> List<PausedPartition> = SubscriptionRuntime::paused,
    /** The partitions a runtime reports stalled: by default its own ([SubscriptionRuntime.stalled]). */
    private val stalledOf: (SubscriptionRuntime) -> List<StalledPartition> = SubscriptionRuntime::stalled,
    /** The wall clock the pauses' `since` is of (epoch milliseconds): the node's. */
    private val clock: Clock = node.clock,
    /**
     * The host's own parts of the readiness beside the node's ([readiness]), such as its query indexes: each reads what
     * its work recorded and never calls a store, as every part of this class does.
     */
    private val readinessParts: List<() -> ComponentHealth> = emptyList(),
) : AutoCloseable {

    @Volatile
    private var running: Job? = null

    @Volatile
    private var lastTick: Long = StoreActivity.NONE

    /** When [drivers] last ran a tick. */
    @Volatile
    private var lastDriverTick: Long = StoreActivity.NONE

    /** The node's logs and lease stores, with what was seen of their calls. */
    private val stores: NodeStores = NodeStores.of(node)

    /** Since when each lease group's owned partitions differ from its share, by group name. */
    private val mismatches = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastSample: NodeSample = NodeSample.EMPTY

    /** The `subscriptions` component, from the last sample. */
    private val subscriptionsHealth = SubscriptionsHealth(options, clock, nanos, pausedOf, stalledOf)

    /** How long a probe or a sampled read may take: [HealthOptions.storeDownAfter], at least a second. */
    private val probeTimeout: Duration = options.storeDownAfter.coerceAtLeast(MIN_PROBE_TIMEOUT)

    init {
        sampler.listen(::sampled)
    }

    /** How often the dispatcher ticks: every second, or four times within a shorter stall timeout. */
    private val tick: Duration = minOf(TICK, options.stallTimeout / TICKS_PER_STALL)

    /**
     * Starts the dispatcher's tick, and the drivers' tick run from it, every second (more often within a short stall
     * timeout). Starting twice does nothing.
     */
    @Synchronized
    fun start() {
        if (running != null) {
            return
        }
        lastTick = nanos()
        lastDriverTick = lastTick
        val root = SupervisorJob()
        val scope = CoroutineScope(context + root)
        scope.launchLoop("dispatcher tick") {
            lastTick = nanos()
            delay(tick)
        }
        // On the drivers alone, so a stalled dispatcher does not stop it, nor stalled drivers the dispatcher's.
        (scope + drivers).launchLoop("drivers tick") {
            lastDriverTick = nanos()
            delay(tick)
        }
        running = root
    }

    /** Stops the tick; [start] starts it again. */
    @Synchronized
    override fun close() {
        running?.cancel()
        running = null
    }

    /** Whether [start]ed and not [close]d. */
    val isRunning: Boolean get() = running != null

    /** Takes one sample of the node ([NodeSampler.sample]), which every reader of the sampler is told of. */
    suspend fun sample() {
        sampler.sample()
    }

    /**
     * Each sample, while the node runs: probes each log's head when the sample did not already read it (a standby or
     * partitionless node, or an unread group), probes each context's lease store and placed stores so a store the node
     * is not calling still shows how it is, keeps the sample for the subscriptions, and checks the ownerships'
     * hand-overs.
     */
    private suspend fun sampled(sample: NodeSample) {
        if (node.state != ServiceNode.State.RUNNING) {
            return
        }
        stores.logs.forEach { store ->
            if (!sample.answered(store.group)) {
                probe(store.activity) { store.log.head(0) }
            }
        }
        stores.leases.forEach { store ->
            val group = node.contexts[store.context]?.group ?: return@forEach
            probe(store.activity) { store.leases.members(group.service) }
        }
        stores.placed.forEach { placed -> probe(placed.activity) { placed.activity.recorded { placed.store.probe() } } }
        subscriptionsHealth.sampled(node.runtimes, sample)
        lastSample = sample
        ownership()
    }

    /** The node's health, every component. */
    fun health(): ComponentHealth = ComponentHealth.of(
        WOW,
        listOf(
            nodeState(),
            ownership(),
            stores(),
            secondaryStores(),
            topics(),
            subscriptions(),
            schedules(),
            LoopsHealth.of(node.fatals, options),
            executor(),
            liveness()
        ),
    )

    /**
     * Whether the node can serve traffic: `DOWN` when `node`, `stores`, `ownership` or `topics` is, or one of the host's
     * [readinessParts].
     */
    fun readiness(): ComponentHealth {
        val parts = listOf(nodeState(), stores(), ownership(), topics()) + readinessParts.map { it() }
        val down = parts.any { it.status == HealthStatus.DOWN }
        return ComponentHealth(READINESS, if (down) HealthStatus.DOWN else HealthStatus.UP, components = parts)
    }

    /** Whether the process is stuck or fatal (see the class description): `DOWN` only then. */
    fun liveness(): ComponentHealth = fatalLiveness() ?: endedLiveness(node, clock.millis()) ?: stallLiveness()

    /** `DOWN` with the node's first fatal error, for good; null while it has met none. */
    private fun fatalLiveness(): ComponentHealth? = node.fatals.first?.let { fatal ->
        ComponentHealth(
            LIVENESS,
            HealthStatus.DOWN,
            linkedMapOf("state" to node.state.name, FATAL to details(fatal), "fatalErrors" to node.fatals.count),
        )
    }

    /** `DOWN` while one of the stalls of the class description holds. */
    private fun stallLiveness(): ComponentHealth {
        val now = nanos()
        val limit = node.inFlight
        val inFlight = limit.inFlight
        val tickAge = ago(now, lastTick)
        val driverTickAge = ago(now, lastDriverTick)
        val progressAge = (now - limit.lastProgress).nanoseconds
        val details = linkedMapOf<String, Any?>(
            "state" to node.state.name,
            "commandsInFlight" to inFlight,
            "lastTickMillis" to tickAge?.inWholeMilliseconds,
            "lastDriverTickMillis" to driverTickAge?.inWholeMilliseconds,
            "lastProgressMillis" to progressAge.inWholeMilliseconds,
        )
        if (node.state != ServiceNode.State.RUNNING || !isRunning) {
            return notRunningLiveness(node.state, ownerships(), options.stallTimeout, details)
        }
        val stall = options.stallTimeout
        val stalls = mutableListOf<String>()
        if (tickAge != null && tickAge >= stall) {
            stalls += STALLED_DISPATCHER
        }
        if (driverTickAge != null && driverTickAge >= stall) {
            stalls += STALLED_DRIVERS
        }
        val reconciling = ownerships().mapNotNull { ownership ->
            ownership.stalledFor?.takeIf { it >= stall }?.let { ownership.group.display to it }
        }.maxByOrNull { it.second }
        if (reconciling != null) {
            stalls += STALLED_RECONCILE
            details["group"] = reconciling.first
            details["reconcilingMillis"] = reconciling.second.inWholeMilliseconds
        }
        val storesAnswer = stores.logs.all { store -> ago(now, store.activity.lastSuccess)?.let { it < stall } == true }
        if (inFlight > 0 && progressAge >= stall && storesAnswer) {
            stalls += STALLED_KERNEL
        }
        if (stalls.isEmpty()) {
            return ComponentHealth(LIVENESS, HealthStatus.UP, details)
        }
        details["stalled"] = stalls.first()
        details["stalls"] = stalls
        return ComponentHealth(LIVENESS, HealthStatus.DOWN, details)
    }

    private fun nodeState(): ComponentHealth {
        val fatal = node.fatals.first
        val details =
            linkedMapOf<String, Any?>("service" to node.service, "node" to node.node, "state" to node.state.name)
        val unmodelled = node.unmodelledLogTypes
        if (unmodelled.isNotEmpty()) {
            details[UNMODELLED_LOG_TYPES] = unmodelled.map { it.toString() }
        }
        fatal?.let { details[FATAL] = details(it) }
        val up = node.state == ServiceNode.State.RUNNING && fatal == null
        return ComponentHealth(NODE, if (up) HealthStatus.UP else HealthStatus.DOWN, details)
    }

    /** What a probe shows of [fatal]: the class alone of its error, whose message may carry data. */
    private fun details(fatal: NodeFatal): Map<String, Any?> = linkedMapOf(
        "component" to fatal.component.value,
        "name" to fatal.name,
        "partition" to fatal.partition,
        "error" to fatal.error,
        "fatalMillis" to (clock.millis() - fatal.at).coerceAtLeast(0),
    )

    private fun stores(): ComponentHealth = ComponentHealth.of(
        STORES,
        stores.logs.map { store ->
            storeHealth(store.activity.name, store.activity, mapOf("context" to store.context, "store" to store.store))
        } + placedHealth(writePath = true),
    )

    private fun secondaryStores(): ComponentHealth = ComponentHealth.of(
        SECONDARY_STORES,
        placedHealth(writePath = false)
    )

    private fun placedHealth(writePath: Boolean): List<ComponentHealth> =
        stores.placed.filter { it.writePath == writePath }.map { placed ->
            storeHealth(
                "${StoreActivity.STORE}:${placed.store.name}",
                placed.activity,
                mapOf("store" to placed.store.name, "type" to placed.store.type),
            )
        }

    private fun storeHealth(name: String, activity: StoreActivity, extra: Map<String, Any?>): ComponentHealth {
        val now = nanos()
        val failingFor = ago(now, activity.failingSince)
        val probingFor = ago(now, activity.probing)
        val failures = activity.failuresWithin(options.storeWindow)
        val down = options.storeDownAfter
        val status = when {
            // A probe under way has not failed: it counts only once it outlives its own timeout (a call that ignores
            // the timeout's cancellation); one that times out has failed, from then on.
            probingFor != null && probingFor >= probeTimeout -> HealthStatus.DOWN
            failingFor != null && failingFor >= down -> HealthStatus.DOWN
            failingFor != null || probingFor != null && probingFor >= options.sampleInterval -> HealthStatus.DEGRADED
            failures > 0 -> HealthStatus.DEGRADED
            else -> HealthStatus.UP
        }
        val details = LinkedHashMap<String, Any?>(extra)
        details["kind"] = activity.kind
        details["lastSuccessMillis"] = ago(now, activity.lastSuccess)?.inWholeMilliseconds
        details["failures"] = failures
        failingFor?.let { details["failingMillis"] = it.inWholeMilliseconds }
        probingFor?.let { details["probingMillis"] = it.inWholeMilliseconds }
        activity.lastError?.takeIf { failures > 0 || failingFor != null }?.let { details["lastError"] = it }
        return ComponentHealth(name, status, details)
    }

    /** Every lease group the node takes part in: each context's, and each topic's it reads. */
    private fun ownerships(): List<PartitionOwnership> =
        node.contexts.values.map { it.ownership } + node.topicSubscriptions.values.mapNotNull { it.ownership }

    private fun ownership(): ComponentHealth {
        val leases = stores.leases.associateBy { it.context }
        val groups = node.contexts.values.map { context ->
            ownershipHealth(context.ownership, leases[context.context]?.activity)
        } + node.topicSubscriptions.values.mapNotNull { topic -> topic.ownership?.let { ownershipHealth(it, null) } }
        val live = groups.mapTo(HashSet()) { it.name }
        mismatches.keys.retainAll(live)
        return ComponentHealth.of(OWNERSHIP, groups)
    }

    private fun ownershipHealth(ownership: PartitionOwnership, leases: StoreActivity?): ComponentHealth {
        val name = ownership.group.display
        val target = ownership.target
        val owned = ownership.owned
        val leaseStore = leases?.let { storeHealth(LEASE_STORE, it, emptyMap()) }
        val details = linkedMapOf<String, Any?>(
            "partitions" to ownership.partitions,
            "share" to target.size,
            "owned" to owned.size,
            "members" to ownership.routes.members.size,
            "handover" to (owned != target),
        )
        leaseStore?.let { details[LEASE_STORE] = mapOf("status" to it.status.name) + it.details }
        val handover = handoverStatus(name, owned, target)
        val standby = !ownership.isRunning && node.standby
        val steppedOut = ownership.isSteppedOut
        val status = when {
            standby -> HealthStatus.UP
            !ownership.isRunning -> HealthStatus.DOWN
            // Out of the group for good: the node forwards its commands, its share the other nodes'.
            steppedOut -> HealthStatus.worst(listOfNotNull(leaseStore?.status, HealthStatus.DEGRADED))
            else -> HealthStatus.worst(listOfNotNull(leaseStore?.status, handover))
        }
        if (!ownership.isRunning) {
            details["running"] = false
        }
        if (standby) {
            details[STANDBY] = true
        }
        ownership.fenced.takeIf { it }?.let { details["fenced"] = true }
        if (steppedOut) {
            details["steppedOut"] = true
        }
        return ComponentHealth(name, status, details)
    }

    /** `UP` while [owned] is the [target] or a hand-over is within its grace; see the class description after it. */
    private fun handoverStatus(group: String, owned: Set<Int>, target: Set<Int>): HealthStatus {
        if (owned == target) {
            mismatches.remove(group)
            return HealthStatus.UP
        }
        val now = nanos()
        val since = mismatches.putIfAbsent(group, now) ?: now
        return when {
            (now - since).nanoseconds < options.handoverGrace -> HealthStatus.UP
            owned.isEmpty() && target.isNotEmpty() -> HealthStatus.DOWN
            else -> HealthStatus.DEGRADED
        }
    }

    private fun topics(): ComponentHealth = ComponentHealth.of(
        TOPICS,
        node.topicSubscriptions.map { (topic, subscriptions) ->
            val state = subscriptions.joinState
            val standby = state == TopicSubscriptions.JoinState.STOPPED && node.standby
            val status = when (state) {
                TopicSubscriptions.JoinState.READING -> HealthStatus.UP
                TopicSubscriptions.JoinState.JOINING ->
                    if (options.topicsRequired) HealthStatus.DOWN else HealthStatus.DEGRADED

                TopicSubscriptions.JoinState.STOPPED -> if (standby) HealthStatus.UP else HealthStatus.DOWN
            }
            val details = linkedMapOf<String, Any?>(
                "state" to state.name,
                "subscriptions" to subscriptions.subscriptions.map { it.name },
                "joinFailures" to subscriptions.joinFailures,
            )
            if (standby) {
                details[STANDBY] = true
            }
            subscriptions.lastJoinFailure?.let { failure ->
                details["lastJoinFailure"] = failure::class.java.simpleName
                // A refusal the operator answers: unadopted checkpoints, or a non-Wow partition count.
                if (failure is UnadoptedCheckpointsException || failure is InvalidTopicPartitionsException) {
                    details["refusal"] = failure.message
                }
            }
            ComponentHealth(topic, status, details)
        },
    )

    private fun subscriptions(): ComponentHealth = subscriptionsHealth.of(node.runtimes, lastSample)

    private fun schedules(): ComponentHealth = SchedulesHealth.of(node)

    private fun executor(): ComponentHealth {
        val limit = node.inFlight
        val saturated = limit.inFlight >= limit.max * options.executorSaturation
        val acceptedStats = node.contexts.mapValues { (_, context) -> context.accepted.stats() }
        val acceptedDegraded = acceptedStats.values.any { it.waitingForLedger > 0 || it.overflow > 0L }
        return ComponentHealth(
            EXECUTOR,
            if (saturated || acceptedDegraded) HealthStatus.DEGRADED else HealthStatus.UP,
            linkedMapOf(
                "commandsInFlight" to limit.inFlight,
                "maxInFlight" to limit.max,
                "contexts" to node.contexts.mapValues { (name, context) ->
                    val accepted = acceptedStats.getValue(name)
                    linkedMapOf(
                        "commandsInFlight" to context.executor.commandsInFlight,
                        "appendsQueued" to context.log.queued,
                        "accepted" to linkedMapOf(
                            "retrying" to accepted.retrying,
                            "waitingForLedger" to accepted.waitingForLedger,
                            "overflow" to accepted.overflow,
                        ),
                    )
                },
            ),
        )
    }

    /** Calls a store with [call] as a probe, recorded in its [activity]: a probe without an answer is a failure. */
    @Suppress("TooGenericExceptionCaught") // A failed probe is recorded by the store's record; the next one follows.
    private suspend fun probe(activity: StoreActivity, call: suspend () -> Unit) {
        activity.probeStarted()
        try {
            val answered = withTimeoutOrNull(probeTimeout) {
                call()
                true
            }
            if (answered == null) {
                activity.failed(TimeoutException("The probe of $activity did not answer."))
                activity.probeFailed()
            } else {
                activity.probeAnswered()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.debug(failure) { "The health probe of $activity failed." }
            activity.probeFailed()
        } finally {
            activity.probeEnded()
        }
    }

    private fun ago(now: Long, at: Long): Duration? = if (at == StoreActivity.NONE) null else (now - at).nanoseconds

    @InternalWowApi
    companion object {
        const val WOW: String = "wow"
        const val READINESS: String = "readiness"
        const val LIVENESS: String = "liveness"
        const val NODE: String = "node"
        const val OWNERSHIP: String = "ownership"
        const val STORES: String = "stores"
        const val SECONDARY_STORES: String = "secondaryStores"
        const val TOPICS: String = "topics"
        const val SUBSCRIPTIONS: String = "subscriptions"
        const val SCHEDULES: String = "schedules"
        const val LOOPS: String = "loops"
        const val EXECUTOR: String = "executor"
        const val LEASE_STORE: String = "leaseStore"

        /** The detail of `node` and `liveness` that holds the node's first fatal error. */
        const val FATAL: String = "fatal"

        /** The detail of `node` that lists aggregate types recorded in the log stores and unknown to the model (#10331). */
        const val UNMODELLED_LOG_TYPES: String = "unmodelledLogTypes"

        /** The liveness's stalls, in the order it lists them. */
        const val STALLED_DISPATCHER: String = "dispatcher"
        const val STALLED_DRIVERS: String = "drivers"
        const val STALLED_RECONCILE: String = "reconcile"
        const val STALLED_KERNEL: String = "kernel"

        /** The detail that marks a lease group or a topic a node on standby has not joined. */
        private const val STANDBY = "standby"
        private val TICK: Duration = 1.seconds
        private const val TICKS_PER_STALL = 4
        private val MIN_PROBE_TIMEOUT: Duration = 1.seconds
        private val logger = KotlinLogging.logger {}
    }
}
