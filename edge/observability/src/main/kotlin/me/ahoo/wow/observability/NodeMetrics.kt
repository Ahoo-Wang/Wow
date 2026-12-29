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

package me.ahoo.wow.observability

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.access.AccessWalking
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.failing
import me.ahoo.wow.runtime.node.overdueTimers
import me.ahoo.wow.runtime.node.pauses
import me.ahoo.wow.runtime.node.runtimes
import me.ahoo.wow.runtime.node.stalled
import me.ahoo.wow.runtime.node.throttled
import me.ahoo.wow.spi.subscription.CheckpointGroup
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.DurationUnit

/**
 * The gauges of a [node] that are read, not heard, set in [meters] from each of the node's samples ([sampler]):
 *
 * - [WowMetrics.PARKED_AGGREGATES]: how many entries each subscription of each group has parked, as the node's ledgers
 *   list them ([ServiceNode.parked]), counted up to the sampler's cap (`wow.node.max-parked`): a count past it reads as
 *   the cap, so a flood of parked entries costs one bounded read per sample, shared with the node's health. The ledgers are the service's, shared by its
 *   nodes, so one node reports them ([reportsParked]): the one that runs partition 0 of the service's first log group
 *   (by context name), or every node of a service without one. Summed across nodes, the count is the service's once.
 * - [WowMetrics.POSITION], [WowMetrics.BACKLOG] and [WowMetrics.PROGRESS]: for each subscription of each runtime
 *   (`ServiceNode.runtimes`: of a log, a command topic or another context's topic), in each partition it runs on this
 *   node ([me.ahoo.wow.runtime.subscription.SubscriptionRuntime.positions]), its watermark, the entries after it, and
 *   the share of the partition it has handled: how far a rebuild (a subscription under a new name, from the beginning)
 *   has come. What a topic's retention dropped is neither before it nor after it, but for what the subscription has in
 *   hand ([NodeSample.remaining]).
 * - [WowMetrics.STALLED]: for each subscription in each partition that has a position here, how long its oldest attempt
 *   has run, once that is its stalled-after or longer ([me.ahoo.wow.runtime.subscription.StalledPartition],
 *   `ServiceNode.stalled`), else 0.
 * - [WowMetrics.PAUSED_PARTITIONS], [WowMetrics.THROTTLED_PARTITIONS] and [WowMetrics.FAILING_PARTITIONS]: for each
 *   subscription that has a position here (and any with failing partitions, such as restarting ones without a
 *   position), how many of its partitions on this node it has paused on a systemic failure (`ServiceNode.pauses`),
 *   throttles on backpressure (`ServiceNode.throttled`), or cannot read (`ServiceNode.failing`): 0 while it runs or
 *   reads them all, so one series per subscription, not one per partition.
 *
 * - [WowMetrics.EXECUTOR_IN_FLIGHT], [WowMetrics.EXECUTOR_LANES] and [WowMetrics.APPEND_QUEUE_DEPTH], per context: the
 *   commands in its executor, the aggregates with commands in flight, and the appends queued on its partitions,
 *   which show a store slowing down before the node refuses commands as busy.
 * - [WowMetrics.TIMER_OVERDUE], per context: how long the oldest due timer this node could read has waited to be sent
 *   (`ServiceNode.overdueTimers`, including timers waiting for retry backoff), 0 while none is overdue and reads
 *   succeed, and no series while the node runs the timers of no partition or reads fail with nothing known due.
 * - [WowMetrics.ACCESS_WALK_PENDING] and [WowMetrics.ACCESS_WALK_WALKED], per context and aggregate type: 1 until the
 *   access walk of the type of this node's access schema has completed, and the aggregates it has stamped, as this
 *   node last read its log ([me.ahoo.wow.runtime.access.AccessWalking.ownWalk]); while the log records another
 *   schema's walk, which it keeps while a node of that schema is left, 1 and 0. Every node reads the one record, so
 *   each node of one schema reports the same.
 * - [WowMetrics.SNAPSHOT_INCOMPLETE], per context, aggregate type and store: the incomplete snapshots this node's
 *   rebuild left to a node of a newer release when it last tried
 *   ([me.ahoo.wow.runtime.snapshot.SnapshotMaintenance.leftAlone]), and no series for a table it left none in.
 *
 * A gauge a sample no longer takes (a partition handed off to another node, the parked count of a node that no
 * longer reports it) is removed from [meters], so it does not report its last value forever. One whose subject is
 * still there but that the sample could not read (a ledger's count or a log's or topic's heads failing or slower than the read
 * timeout, [NodeSample.unreadParked], [NodeSample.isUnread]) keeps its last value until a sample reads it again, so an
 * alert on it neither clears nor fires by itself; the sampler logs the read's failure as it starts and as it ends.
 *
 * The sampler's owner starts and closes it; these gauges follow each of its samples.
 */
@InternalWowApi
class NodeMetrics(
    private val node: ServiceNode,
    private val meters: MeterRegistry,
    /** The node's one sampler, which its health reads too; its owner starts and closes it. */
    private val sampler: NodeSampler,
) {
    private val gauges = ConcurrentHashMap<Pair<String, Tags>, Pair<AtomicReference<Double>, Gauge>>()

    init {
        sampler.listen { sample -> sampled(sample) }
    }

    /** Takes one sample of the node ([NodeSampler.sample]), which sets every gauge. */
    suspend fun sample() {
        sampler.sample()
    }

    /**
     * Sets the access walk gauges of each type whose walk [walking] has read, from the walk of this node's schema:
     * another schema's, which the log keeps while a node of it is left, is not this node's.
     */
    private fun walks(walking: AccessWalking, taken: MutableSet<Pair<String, Tags>>) {
        walking.walks().keys.forEach { type ->
            val tags = WowMetrics.ACCESS_WALK_PENDING.tagsOf(walking.context, type.name)
            taken += gauge(WowMetrics.ACCESS_WALK_PENDING, tags, if (walking.pending(type)) 1.0 else 0.0)
            taken += gauge(WowMetrics.ACCESS_WALK_WALKED, tags, (walking.ownWalk(type)?.walked ?: 0L).toDouble())
        }
    }

    /** Sets every gauge from [sample], and removes the gauges it no longer takes. */
    private fun sampled(sample: NodeSample) {
        val taken = HashSet<Pair<String, Tags>>()
        if (reportsParked()) {
            parked(sample, taken)
        }
        node.contexts.forEach { (name, context) ->
            val tags = WowMetrics.EXECUTOR_IN_FLIGHT.tagsOf(name)
            taken += gauge(WowMetrics.EXECUTOR_IN_FLIGHT, tags, context.executor.commandsInFlight.toDouble())
            taken += gauge(WowMetrics.EXECUTOR_LANES, tags, context.executor.activeLanes.toDouble())
            taken += gauge(WowMetrics.APPEND_QUEUE_DEPTH, tags, context.log.queued.toDouble())
        }
        node.overdueTimers.forEach { (name, overdue) ->
            val tags = WowMetrics.TIMER_OVERDUE.tagsOf(name)
            taken += gauge(WowMetrics.TIMER_OVERDUE, tags, overdue.toDouble(DurationUnit.SECONDS))
        }
        node.contexts.values.mapNotNull(ContextNode::accessWalking).forEach { walks(it, taken) }
        node.contexts.values.mapNotNull(ContextNode::snapshotMaintenance).flatMap { it.leftAlone() }.forEach { table ->
            val tags = WowMetrics.SNAPSHOT_INCOMPLETE.tagsOf(table.type.context, table.type.name, table.store)
            taken += gauge(WowMetrics.SNAPSHOT_INCOMPLETE, tags, table.incomplete.toDouble())
        }
        val paused = node.pauses.paused().groupingBy { subscriptionTags(it.group, it.subscription) }.eachCount()
        val throttled = node.throttled.groupingBy { subscriptionTags(it.group, it.subscription) }.eachCount()
        val failing = node.failing.entries.associate { (key, partitions) ->
            subscriptionTags(key.first, key.second) to partitions.size
        }
        val stalled = node.stalled.associate {
            WowMetrics.STALLED.tagsOf(*groupTags(it.group), it.subscription, it.partition.toString()) to
                it.stalledFor.toDouble(DurationUnit.SECONDS)
        }
        val subscriptions = positions(sample, stalled, taken)
        subscriptions.forEach { tags ->
            taken += gauge(WowMetrics.PAUSED_PARTITIONS, tags, (paused[tags] ?: 0).toDouble())
            taken += gauge(WowMetrics.THROTTLED_PARTITIONS, tags, (throttled[tags] ?: 0).toDouble())
        }
        (subscriptions + failing.keys).forEach { tags ->
            taken += gauge(WowMetrics.FAILING_PARTITIONS, tags, (failing[tags] ?: 0).toDouble())
        }
        (gauges.keys - taken).forEach { key -> gauges.remove(key)?.let { (_, gauge) -> meters.remove(gauge) } }
    }

    /**
     * Sets the gauges of each subscription's position in each partition the node runs from [sample], its stall from
     * [stalled], into [taken]; returns the subscriptions they are of.
     */
    private fun positions(
        sample: NodeSample,
        stalled: Map<Tags, Double>,
        taken: MutableSet<Pair<String, Tags>>,
    ): Set<Tags> {
        val subscriptions = HashSet<Tags>()
        node.runtimes.forEach { runtime ->
            val group = runtime.shown()
            runtime.positions().forEach { position ->
                val tags = WowMetrics.POSITION.tagsOf(
                    *groupTags(group),
                    position.subscription,
                    position.partition.toString()
                )
                taken += gauge(WowMetrics.POSITION, tags, position.watermark.toDouble())
                taken += gauge(WowMetrics.STALLED, tags, stalled[tags] ?: 0.0)
                val remaining = sample.remaining(group, position)
                if (remaining != null) {
                    taken += gauge(WowMetrics.BACKLOG, tags, (remaining.end - remaining.start).toDouble())
                    taken += gauge(WowMetrics.PROGRESS, tags, progress(remaining.start, remaining.end))
                } else if (sample.isUnread(group, position.partition)) {
                    // A head the sample could not read keeps the backlog and progress at their last values, not wrong.
                    taken += WowMetrics.BACKLOG.name to tags
                    taken += WowMetrics.PROGRESS.name to tags
                }
                subscriptions += subscriptionTags(group, position.subscription)
            }
        }
        return subscriptions
    }

    /** Sets the parked gauges from [sample] into [taken]; a count it could not take keeps its gauge's last value. */
    private fun parked(sample: NodeSample, taken: MutableSet<Pair<String, Tags>>) {
        sample.parked.forEach { (subscription, count) ->
            taken += gauge(
                WowMetrics.PARKED_AGGREGATES,
                WowMetrics.PARKED_AGGREGATES.tagsOf(*groupTags(subscription.group), subscription.name),
                count.toDouble(),
            )
        }
        // The entries are still parked: the sample could not count them.
        sample.unreadParked.forEach { subscription ->
            taken += WowMetrics.PARKED_AGGREGATES.name to
                WowMetrics.PARKED_AGGREGATES.tagsOf(*groupTags(subscription.group), subscription.name)
        }
    }

    /**
     * Whether this node reports the service's parked entries: it runs partition 0 of the service's first log group, by
     * context name, so one node of the service does at a time; every node of a service without a log group does.
     */
    fun reportsParked(): Boolean {
        val designated = node.contexts.toSortedMap().values.firstNotNullOfOrNull { it.logGroups.firstOrNull() }
            ?: return true
        return DESIGNATED_PARTITION in designated.subscriptions.partitions
    }

    /** Sets the gauge [metric] of [tags] to [value], registering it the first time; its key. */
    private fun gauge(metric: MetricSpec, tags: Tags, value: Double): Pair<String, Tags> {
        val key = metric.name to tags
        gauges.computeIfAbsent(key) { _ ->
            val holder = AtomicReference(value)
            holder to metric.gauge(meters, holder, tags) { it.get() }
        }.first.set(value)
        return key
    }

    private fun subscriptionTags(group: CheckpointGroup, subscription: String): Tags =
        WowMetrics.PAUSED_PARTITIONS.tagsOf(*groupTags(group), subscription)

    @InternalWowApi
    companion object {
        /** The partition of the service's first log group whose owner reports the parked entries. */
        private const val DESIGNATED_PARTITION: Int = 0

        /** The share of a log of [head] entries a subscription at [watermark] has handled: 1 for an empty log. */
        fun progress(watermark: Long, head: Long): Double =
            if (head <= 0) 1.0 else (watermark.toDouble() / head).coerceIn(0.0, 1.0)
    }
}
