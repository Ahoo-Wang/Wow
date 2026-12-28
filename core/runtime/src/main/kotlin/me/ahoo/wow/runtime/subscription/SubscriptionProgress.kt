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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.transport.BoundedOffsets
import kotlin.time.Duration

/**
 * How far the subscriptions of a [SubscriptionRuntime]'s [group] have come: in a partition this node runs, the
 * running worker's, else the checkpoint saved. Its runtime's `directory` names the subscriptions registered, and
 * `running` gives its run; null while it is stopped.
 */
internal class SubscriptionProgress(
    private val group: CheckpointGroup,
    private val source: EntrySource,
    private val checkpoints: CheckpointStore,
    private val ledger: FailureLedger,
    private val directory: Map<String, Subscription>,
    private val resolveName: (String) -> String? = { it.takeIf(directory::containsKey) },
    private val running: () -> Running?,
) {
    /** The workers of the run, by subscription and partition; null while the runtime is stopped. */
    private fun workers(): Map<Pair<String, Int>, SubscriptionWorker>? = running()?.workers

    /**
     * Whether [subscription] is past [stream] for good: its progress in the stream's partition (the
     * running worker's watermark, else the saved checkpoint) is at or past the stream's position, and the stream's
     * aggregate is not parked.
     */
    suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean =
        handlingOf(subscription, stream.ref, stream.version) == StreamHandling.HANDLED

    /**
     * Where [subscription] stands with the stream of [ref] at [version]: [StreamHandling.HANDLED] when it is past it
     * for good ([hasHandled]); past it but with the aggregate parked under it, [StreamHandling.PARKED], so a caller can
     * say what the operator does; not past it, [StreamHandling.PENDING]; [StreamHandling.UNKNOWN] when the
     * subscription or the stream's position is not known here. The ledger is read only once the progress is past.
     */
    suspend fun handlingOf(subscription: String, ref: AggregateRef, version: Int): StreamHandling {
        val target = resolveName(subscription) ?: return StreamHandling.UNKNOWN
        val id = directory[target]?.takeIf { it.filter.context == ref.type.context }?.id
            ?: return StreamHandling.UNKNOWN
        val position = source.positionOf(ref, version) ?: return StreamHandling.UNKNOWN
        val progress = workers()?.get(target to position.partition)?.watermark
            ?: checkpoints.loadCheckpoint(group, target, position.partition)?.position
            ?: 0L
        return when {
            progress < position.sequence -> StreamHandling.PENDING
            ledger.parked(id, ref) != null -> StreamHandling.PARKED
            else -> StreamHandling.HANDLED
        }
    }

    /**
     * How far [subscription] has come over all [partitions] of its source: the sum, over each partition, of its
     * progress there. In a partition this node runs, the worker's [SubscriptionWorker.progress], which grows the
     * moment an entry completes, even above an entry still running; in the others, the saved checkpoint (else 0),
     * which another node moves forward. The sum changes when the subscription completed an entry: the snapshot
     * subscription's is the validator of the cached counts, so a count after a write this node
     * completed sees the write. Null when [subscription] is not registered.
     *
     * The checkpoints of the partitions not run here are read in one call of the store, the subscription's list, not
     * one call each (RT-15): a count query asks this before it may use a cached count. None is read when every
     * partition runs here.
     */
    suspend fun progress(subscription: String, partitions: Int): Long? {
        if (!directory.containsKey(subscription)) {
            return null
        }
        val workers = workers()
        val here = (0 until partitions).map { workers?.get(subscription to it)?.progress }
        val saved = if (here.any { it == null }) {
            checkpoints.list(group, subscription).associate { it.partition to it.position }
        } else {
            emptyMap()
        }
        return here.withIndex().sumOf { (partition, progress) -> progress ?: saved[partition] ?: 0L }
    }

    /**
     * Where each subscription stands in each partition this runtime runs on this node: its watermark,
     * the sequence up to which every entry is complete, and the entries it took above it. Against the source's head it
     * is how far a subscription, a rebuild under a new name among them, has come. Empty while the runtime is stopped.
     * One still looking for the instant it starts at is listed too, as [SubscriptionPosition.locating]. Reads the
     * workers' own fields, with no lock.
     */
    fun positions(): List<SubscriptionPosition> = workers()?.values?.map(::positionOf).orEmpty()

    private fun positionOf(worker: SubscriptionWorker) = SubscriptionPosition(
        worker.subscription.name,
        worker.partition,
        worker.watermark,
        worker.inFlight,
        worker.saves.locating,
    )

    /**
     * [positions], in the partitions of its context's log this runtime reads now. None of a topic (waiting health
     * tracks log partitions only, #10643); nor of a partition held back or stopping; nor of a subscription there that
     * waits for a catch-up permit or still looks for its start ([PartitionRunner.readsFor]), nor of an unprepared
     * [me.ahoo.wow.spi.sink.PreparableSink] still waiting for `prepare()` to succeed, each of which stands still though
     * its log lacks nothing (#10643).
     */
    fun reading(): List<SubscriptionPosition> {
        val run = running()?.takeIf { source.topic == null } ?: return emptyList()
        return run.workers.values.filter { worker ->
            run.partitions[worker.partition]?.runner?.readsFor(worker) == true &&
                !worker.subscription.needsPreparation
        }.map(::positionOf)
    }

    /** Whether [offsetsWithin] bounds itself, leaving out what it could not read ([EntrySource.perPartitionHeads]). */
    val perPartitionHeads: Boolean get() = source.perPartitionHeads

    /** What each of [partitions] of the source holds now ([EntrySource.offsetsWithin]): what [positions] stand in. */
    suspend fun offsetsWithin(partitions: Collection<Int>, timeout: Duration): BoundedOffsets =
        source.offsetsWithin(partitions, timeout)

    /**
     * The partitions the runtime's subscriptions cannot read, each a subscription in a partition this node runs whose
     * reads fail, the last one included ([ReadFailures]), or whose restart does ([PartitionRestarts]), for every
     * subscription; empty while the runtime is stopped.
     */
    fun failing(now: Long = System.nanoTime()): List<FailingPartition> {
        val run = running() ?: return emptyList()
        return run.partitions.values.flatMap { it.runner.failing(now) } +
            run.restarting.flatMap { (partition, restart) ->
                directory.keys.mapNotNull { restart.failures.of(it, partition, now) }
            }
    }

    /** Partitions run here where any subscription waits now for a catch-up permit. */
    fun catchUpWaitingPartitions(): Set<Int> = catchUpWaiting { it.waitingForCatchUp }.toSet()

    /** Partitions run here where [subscription] waits now for a catch-up permit, in order. */
    fun catchUpWaitingPartitions(subscription: String): List<Int> =
        catchUpWaiting { subscription in it.catchUpWaitingWorkers() }.sorted()

    private fun catchUpWaiting(waits: (PartitionRunner) -> Boolean): List<Int> =
        running()?.partitions?.values?.filter { waits(it.runner) }?.map { it.partition }.orEmpty()
}

/** The partitions run here waiting now for a catch-up permit; empty while the runtime is stopped. */
@InternalWowApi
fun SubscriptionRuntime.catchUpWaitingPartitions(): Set<Int> = progressOf.catchUpWaitingPartitions()

/** The partitions run here where [subscription] waits now for a catch-up permit, in order. */
@InternalWowApi
fun SubscriptionRuntime.catchUpWaitingPartitions(subscription: String): List<Int> =
    progressOf.catchUpWaitingPartitions(subscription)

/**
 * Where [subscription] stands in [partition] of its source: every entry up to the sequence [watermark] is complete,
 * and [inFlight] entries above it are taken and not yet below it, the window its in-flight bound
 * ([SubscriptionOptions.maxInFlight]) limits. While [locating], it stands at 0 because it still looks for the instant
 * it starts at ([SubscriptionStart.At]), not for having come that far: it is never caught up, however little there is.
 */
@InternalWowApi
data class SubscriptionPosition(
    val subscription: String,
    val partition: Int,
    val watermark: Long,
    val inFlight: Int,
    val locating: Boolean = false,
)

/** Where a subscription stands with one stream ([SubscriptionProgress.handlingOf]). */
internal enum class StreamHandling {
    /** Past the stream for good: its progress is at or past the stream's position, the aggregate not parked. */
    HANDLED,

    /** Not past the stream yet: running it, retrying it, or not come to it. */
    PENDING,

    /** Past the stream, its aggregate parked under the subscription: an operator retries or skips it. */
    PARKED,

    /** The subscription, or the stream's position, is not known here. */
    UNKNOWN,
}
