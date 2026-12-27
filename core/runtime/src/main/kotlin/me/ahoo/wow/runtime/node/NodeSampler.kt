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
import me.ahoo.wow.runtime.subscription.SubscriptionProgress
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
 * by that much together. A partition of a topic that cannot be read, one without a leader say, is left out alone
 * ([NodeSample.unreadPartitions]), while the topic's others are read. A read logs a warning as it starts failing and a
 * line as it reads again, debug for the samples between, so a store down a while logs twice, not every sample. While
 * the node is not running, a sample reads nothing. [start] samples at once, then every [interval]; [close] stops it.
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
            val unreadPartitions = ConcurrentHashMap.newKeySet<Pair<CheckpointGroup, Int>>()
            val unreadParked = HashSet<ParkedSubscription>()
            val heads = heads(made, unreadHeads, unreadPartitions)
            val parked = parked(made, unreadParked)
            NodeSample(nanos(), heads, parked, latest, unreadHeads, unreadParked, unreadPartitions)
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
     * once, so that none waits for another's; a group it could read no head of in [unread], and the partitions of a
     * topic it could not read beside others it could in [unreadPartitions].
     */
    private suspend fun heads(
        made: MutableSet<String>,
        unread: MutableSet<CheckpointGroup>,
        unreadPartitions: MutableSet<Pair<CheckpointGroup, Int>>,
    ): Map<Pair<CheckpointGroup, Int>, PartitionOffsets> {
        val heads = ConcurrentHashMap<Pair<CheckpointGroup, Int>, PartitionOffsets>()
        coroutineScope {
            node.runtimes.forEach { runtime ->
                val partitions = runtime.positions().mapTo(HashSet()) { it.partition }
                if (partitions.isEmpty()) return@forEach
                val group = runtime.shown()
                val progress = runtime.progressOf
                launch {
                    val offsets = if (progress.perPartitionHeads) {
                        topicHeads(made, group, progress, partitions, unreadPartitions)
                    } else {
                        read(made, headsOf(group)) { progress.offsetsWithin(partitions, readTimeout).offsets }
                    }
                    if (offsets == null) unread += group
                    offsets?.forEach { (partition, held) -> heads[group to partition] = held }
                }
            }
        }
        return heads
    }

    /**
     * What each of [partitions] of the topic [group] reads holds, null when none could be read; one that could not be
     * while others were is in [unread]. The read bounds itself by [readTimeout] ([SubscriptionProgress.offsetsWithin]):
     * a bound around it ([read]) would end at the same moment, and could drop the partitions that answered. The topic,
     * or each partition left out, is said to fail and to read again as any read is.
     */
    private suspend fun topicHeads(
        made: MutableSet<String>,
        group: CheckpointGroup,
        progress: SubscriptionProgress,
        partitions: Set<Int>,
        unread: MutableSet<Pair<CheckpointGroup, Int>>,
    ): Map<Int, PartitionOffsets>? {
        val topic = headsOf(group)
        val each = partitions.associateWith { "read the head of partition $it of ${group.display}" }
        made += topic
        // Also while the whole topic is unread: a partition that failed before it did is failing still.
        made += each.values
        val answer = progress.offsetsWithin(partitions, readTimeout)
        if (answer.offsets.isEmpty()) {
            failed(topic, answer.failure)
            return null
        }
        recovered(topic)
        each.forEach { (partition, action) ->
            if (partition in answer.offsets) {
                recovered(action)
            } else {
                unread += group to partition
                failed(action, answer.failures[partition])
            }
        }
        return answer.offsets
    }

    /** The read of all of [group]'s heads, as the log names it. */
    private fun headsOf(group: CheckpointGroup): String = "read the heads of ${group.display}"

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
        recovered(action)
        return answer
    }

    /** The read to [action] answered: one that was failing is said to read again, and since when it failed. */
    private fun recovered(action: String) {
        failing.remove(action)?.let { since ->
            logger.info { "Node ${node.node} can $action again, after ${(nanos() - since).nanoseconds}." }
        }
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
 * read that failed is missing, and named in [unreadHeads], [unreadPartitions] or [unreadParked], so a reader tells a
 * subject it could not read from one that is gone. [previous] is the sample before it, for what grows.
 */
@InternalWowApi
class NodeSample internal constructor(
    val at: Long,
    val heads: Map<Pair<CheckpointGroup, Int>, PartitionOffsets>,
    val parked: Map<ParkedSubscription, Int>,
    previous: NodeSample?,
    /** The groups whose log's or topic's heads this sample could not read, none of them. */
    val unreadHeads: Set<CheckpointGroup>,
    /** The subscriptions whose parked entries this sample could not count. */
    val unreadParked: Set<ParkedSubscription>,
    /** The partitions of topics whose head this sample could not read, while it read others of the same group. */
    val unreadPartitions: Set<Pair<CheckpointGroup, Int>> = emptySet(),
) {
    /** The parked entries of the sample before this one, by subscription. */
    val previousParked: Map<ParkedSubscription, Int> = previous?.parked.orEmpty()

    /** Whether this sample could not read the head of [partition] of [group]: that one, or none of the group's. */
    fun isUnread(group: CheckpointGroup, partition: Int): Boolean =
        group in unreadHeads || (group to partition) in unreadPartitions

    /** The partitions of [group] this sample could not read while it read others ([unreadPartitions]), in order. */
    fun unreadPartitionsOf(group: CheckpointGroup): List<Int> =
        unreadPartitions.mapNotNull { (of, partition) -> partition.takeIf { of == group } }.sorted()

    /** Whether this sample read all the heads of [group] (a group with no positions was not read). */
    internal fun answered(group: CheckpointGroup): Boolean =
        group !in unreadHeads && unreadPartitions.none { it.first == group } && heads.keys.any { it.first == group }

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
