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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.health.RoundFailures
import me.ahoo.wow.runtime.health.StoreActivity
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.subscription.SubscriptionPosition
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.transport.PartitionOffsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One sampler of what a [node] reports that is read rather than heard, every [interval]: the head of each partition the
 * node has positions in, of a log or of a topic, and how many entries each subscription has parked, by its group and
 * name ([ParkedSubscription]: each context has its own `snapshot`), counted up to [maxParked]. Both its health and its
 * gauges read the one sample ([latest]), so the ledgers are read once per interval, whoever reports them.
 *
 * Each [listen]er is told every sample, in order, a failing one isolated from the others. A read that fails or takes
 * longer than [readTimeout] (at most [interval]) is left out of its sample, named among what it could not read
 * ([NodeSample.unreadHeads], [NodeSample.unreadParked]), and the next one tries again, so a store that hangs delays its
 * readers by that much at most; the heads are read at once, so any number of logs and topics that hang delay the sample
 * by that much together. A read logs a warning as it starts failing and a line as it reads again, debug for the
 * samples between, so a store down a while logs twice, not every sample. While the node is not running, a sample reads
 * nothing. [start] samples at once, then every [interval]; [close] stops it.
 */
@InternalWowApi
class NodeSampler(
    val node: ServiceNode,
    val interval: Duration = DEFAULT_INTERVAL,
    val maxParked: Int = DEFAULT_MAX_PARKED,
    readTimeout: Duration = DEFAULT_READ_TIMEOUT,
    /** Where it samples: by default with the node's handler, so its loop's end is the node's ([launchLoop]). */
    private val context: CoroutineContext = Dispatchers.Default + node.fatals.contextOf(Component.NODE, "sampler"),
    private val nanos: () -> Long = System::nanoTime,
) : AutoCloseable {
    init {
        require(interval.isPositive()) { "The sample interval is positive." }
        require(maxParked >= 1) { "At least one parked entry is counted." }
    }

    private val readTimeout: Duration = minOf(readTimeout, interval)

    private val listeners = CopyOnWriteArrayList<suspend (NodeSample) -> Unit>()

    /** The reads failing now, by what they read, each since when ([nanos]). */
    private val failing = ConcurrentHashMap<String, Long>()

    @Volatile
    private var running: Job? = null

    /** The last sample taken, [NodeSample.EMPTY] before the first. */
    @Volatile
    var latest: NodeSample = NodeSample.EMPTY
        private set

    /** Tells [listener] of every sample from now on. */
    fun listen(listener: suspend (NodeSample) -> Unit) {
        listeners += listener
    }

    /** Samples at once, then every [interval]; starting twice does nothing. */
    @Synchronized
    fun start() {
        if (running != null) {
            return
        }
        running = CoroutineScope(context + SupervisorJob()).launchLoop("sampler") {
            reportRound("tell the readers of the node's sample") { told(take()).throwAll() }
            delay(interval)
        }
    }

    /** Takes one sample, keeps it as [latest] and tells every listener of it. */
    suspend fun sample(): NodeSample {
        val sample = take()
        told(sample).failure()?.let { failure ->
            logger.debug(failure.redacted()) {
                "Node ${node.node} told not every reader of its sample: ${failure.message}."
            }
        }
        return sample
    }

    /** Tells every listener of [sample], in order, a failing one isolated from the others: which of them failed. */
    private suspend fun told(sample: NodeSample): RoundFailures {
        val failures = RoundFailures()
        listeners.forEachIndexed { index, listener -> failures.attempt("listener ${index + 1}") { listener(sample) } }
        return failures
    }

    private suspend fun take(): NodeSample {
        val made = ConcurrentHashMap.newKeySet<String>()
        val sample = if (node.state == ServiceNode.State.RUNNING) {
            val unreadHeads = ConcurrentHashMap.newKeySet<CheckpointGroup>()
            val unreadParked = HashSet<ParkedSubscription>()
            val heads = heads(made, unreadHeads)
            val parked = parked(made, unreadParked)
            NodeSample(nanos(), heads, parked, latest, unreadHeads, unreadParked)
        } else {
            NodeSample(nanos(), emptyMap(), emptyMap(), latest, emptySet(), emptySet())
        }
        // A read the node no longer makes (a group handed off, a node stopped) is not failing any more.
        failing.keys.retainAll(made)
        latest = sample
        return sample
    }

    /**
     * What each partition the node has positions in holds, by the group its runtime is shown under and the partition:
     * one read of each runtime's log or topic for all its partitions ([SubscriptionRuntime.progressOf]), every runtime's at
     * once, so that none waits for another's; a group it could not read in [unread].
     */
    private suspend fun heads(
        made: MutableSet<String>,
        unread: MutableSet<CheckpointGroup>,
    ): Map<Pair<CheckpointGroup, Int>, PartitionOffsets> {
        val heads = ConcurrentHashMap<Pair<CheckpointGroup, Int>, PartitionOffsets>()
        coroutineScope {
            node.runtimes.forEach { runtime ->
                val partitions = runtime.positions().mapTo(HashSet()) { it.partition }
                if (partitions.isEmpty()) return@forEach
                val group = runtime.shown()
                launch {
                    val offsets = read(made, "read the heads of ${group.display}") {
                        runtime.progressOf.offsets(partitions)
                    }
                    if (offsets == null) unread += group
                    offsets?.forEach { (partition, held) -> heads[group to partition] = held }
                }
            }
        }
        return heads
    }

    /**
     * How many entries each subscription has parked, by its group and name, each up to [maxParked]; a subscription it
     * could not count in [unread].
     */
    private suspend fun parked(
        made: MutableSet<String>,
        unread: MutableSet<ParkedSubscription>,
    ): Map<ParkedSubscription, Int> {
        val parked = HashMap<ParkedSubscription, Int>()
        node.parked.groupedSubscriptions.forEach { subscription ->
            val counted = read(made, "count the parked entries of ${subscription.group.display}/${subscription.name}") {
                node.parked.count(subscription, maxParked)
            }
            if (counted == null) unread += subscription else parked[subscription] = counted
        }
        return parked
    }

    /**
     * [block], the sample's read to [action], recorded in [made]: what it read, null when it did not in [readTimeout].
     * One that fails, a cancellation of its own included, or takes longer is left out of the sample, and the next tries
     * again ([failed]); one that reads after failing says so, and since when it failed.
     */
    @Suppress("TooGenericExceptionCaught") // Left out of the sample; the next one tries again.
    private suspend fun <T : Any> read(made: MutableSet<String>, action: String, block: suspend () -> T): T? {
        made += action
        val answer = try {
            withTimeoutOrNull(readTimeout) { block() }
        } catch (failure: Exception) {
            // The sample's own cancellation ends it; one the read ended with is a failure of the read.
            currentCoroutineContext().ensureActive()
            failed(action, failure)
            return null
        }
        if (answer == null) {
            failed(action, null)
            return null
        }
        failing.remove(action)?.let { since ->
            logger.info { "Node ${node.node} can $action again, after ${(nanos() - since).nanoseconds}." }
        }
        return answer
    }

    /**
     * The read to [action] failed with [failure], or took longer than [readTimeout] without one: a warning as it starts
     * failing, naming what its readers do meanwhile, debug while it fails again, so a store down a while logs twice
     * (this, and the line as it reads again), not every sample.
     */
    private fun failed(action: String, failure: Exception?) {
        val what = if (failure == null) {
            "takes longer than $readTimeout to $action"
        } else {
            "fails to $action (${FailureReasons.DEFAULT.reasonOf(failure)})"
        }
        val logged = failure?.let(FailureReasons.DEFAULT::forLog)
        if (failing.putIfAbsent(action, nanos()) != null) {
            logger.debug(logged) { "Node ${node.node} $what again; sampling again in $interval." }
            return
        }
        logger.warn(logged) {
            "Node ${node.node} $what, and tries again every $interval; until it can, the node's health leaves it " +
                "out and its gauges keep their last values."
        }
    }

    /** Stops sampling. */
    @Synchronized
    override fun close() {
        running?.cancel()
        running = null
    }

    @InternalWowApi
    companion object {
        val DEFAULT_INTERVAL: Duration = 10.seconds
        const val DEFAULT_MAX_PARKED: Int = 10_000
        val DEFAULT_READ_TIMEOUT: Duration = 5.seconds
        private val logger = KotlinLogging.logger {}
    }
}

/**
 * One sample of a node, taken [at] (`System.nanoTime()`): the [heads] of the partitions its subscriptions read, by the
 * group they are shown under and the partition, and the [parked] entries of each subscription, by its group and name; a
 * read that failed is missing, and named in [unreadHeads] or [unreadParked], so a reader tells a subject it could not
 * read from one that is gone. [previous] is the sample before it, for what grows.
 */
@InternalWowApi
class NodeSample internal constructor(
    val at: Long,
    val heads: Map<Pair<CheckpointGroup, Int>, PartitionOffsets>,
    val parked: Map<ParkedSubscription, Int>,
    previous: NodeSample?,
    /** The groups whose log's or topic's heads this sample could not read. */
    val unreadHeads: Set<CheckpointGroup>,
    /** The subscriptions whose parked entries this sample could not count. */
    val unreadParked: Set<ParkedSubscription>,
) {
    /** The parked entries of the sample before this one, by subscription. */
    val previousParked: Map<ParkedSubscription, Int> = previous?.parked.orEmpty()

    /** Whether this sample read the heads of [group] (a group with no positions was not read). */
    internal fun answered(group: CheckpointGroup): Boolean =
        group !in unreadHeads && heads.keys.any { it.first == group }

    /**
     * What a subscription of [group] at [position] has yet to handle of its partition, up to the head the sample read:
     * empty once it has caught up, also with what retention left of a topic, and never less than the entries it has in
     * hand, which retention may have passed meanwhile. One that still looks for the instant it starts at
     * ([SubscriptionPosition.locating]) has all the partition holds to handle, and at least one entry, so that nothing
     * takes it for caught up on an empty partition. Null when the sample has no head of the partition: it could not
     * read it, or the node has taken the partition since.
     */
    fun remaining(group: CheckpointGroup, position: SubscriptionPosition): PartitionOffsets? =
        heads[group to position.partition]?.let { held ->
            if (position.locating) {
                return@let PartitionOffsets.of(0, (held.end - held.start).coerceAtLeast(1))
            }
            val next = position.watermark.coerceIn(held.start, held.end)
            PartitionOffsets.of(minOf(next, held.end - position.inFlight).coerceAtLeast(0), held.end)
        }

    @InternalWowApi
    companion object {
        /** No sample yet. */
        val EMPTY: NodeSample = NodeSample(StoreActivity.NONE, emptyMap(), emptyMap(), null, emptySet(), emptySet())
    }
}
