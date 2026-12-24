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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.ImportCutover
import me.ahoo.wow.spi.transport.TransportUnavailableException
import java.util.concurrent.ConcurrentHashMap

/**
 * Where a [SubscriptionRuntime]'s subscriptions start in a partition of its [source]: each at its checkpoint in
 * [group], or, the first time, where its start puts it ([options]' overrides, else its own), saved before it reads;
 * with its parked aggregates there; and the partition's import [cutover], read once. On a source that verifies its head
 * ([LogSource]), a saved checkpoint past what [source] reaches is refused with [CheckpointPastHeadException] instead
 * of read from in silence (#8764). It reads the store and holds the cut-over of each partition; the runtime opens the
 * workers.
 */
internal class WorkerStarts(
    private val group: CheckpointGroup,
    /** The group operator-facing messages name it by: [group], or an intake's under its incarnation. */
    private val shown: () -> CheckpointGroup,
    private val source: EntrySource,
    private val checkpoints: CheckpointStore,
    private val options: SubscriptionOptions,
    /** Takes the entries parked under a shared subscription's former member names over at every start. */
    private val formerMembers: FormerMemberEntries,
    /** The checkpoint group of the log's import cut-over; null for a topic. */
    private val cutover: CheckpointGroup?,
    /** Subscriptions with checkpoints in an earlier named incarnation of this topic (#8086); empty otherwise. */
    private val earlierReaders: Set<String> = emptySet(),
) {
    /** Per partition, the sequence up to which the log holds imported history ([cutover]); 0 for none. */
    private val importedThrough = ConcurrentHashMap<Int, Long>()

    /** Heads read by [checkAll] before the node opens its gateway, consumed once by the next [requireWithinHead]. */
    private var checkedHeads: Map<Int, Long>? = null

    /** The cut-over of [partition], which [startsIn] read before its workers open: what [SubscriptionWorker] takes. */
    fun importedThroughOf(partition: Int): Long =
        checkNotNull(importedThrough[partition]) { "The cut-over of $partition is read first." }

    /**
     * Checks all saved checkpoints of [registered] subscriptions against [source], remembering the heads read so the
     * following [SubscriptionRuntime.start] does not issue a second batch read.
     */
    suspend fun checkAll(registered: Set<String>) {
        checkedHeads = requireWithinHead(checkpoints.list(group), registered)
    }

    /**
     * Refuses to start when any checkpoint in [saved] of a [registered] subscription is past what [source] reaches
     * (or names a partition [source] does not have), returning the heads read (empty when none is above 0 or [source]
     * does not verify heads). The heads are read once after [saved], so a concurrent append and save on another node
     * never looks past the head.
     */
    suspend fun requireWithinHead(saved: List<Checkpoint>, registered: Set<String>): Map<Int, Long> {
        val remembered = checkedHeads
        checkedHeads = null
        val positive = saved.filter { it.subscription in registered && it.position > 0L }
        if (positive.isEmpty()) {
            return emptyMap()
        }
        if (remembered != null &&
            positive.all { remembered[it.partition]?.let { head -> it.position <= head } == true }
        ) {
            return remembered
        }
        val heads = source.verifiedHeads(positive.mapTo(LinkedHashSet()) { it.partition }) ?: return emptyMap()
        val past = positive.mapNotNull { checkpoint ->
            val head = heads[checkpoint.partition]
            if (head == null || checkpoint.position > head) {
                PastHead(checkpoint.subscription, checkpoint.partition, checkpoint.position, head)
            } else {
                null
            }
        }
        failIfPast(past)
        return heads
    }

    /**
     * Where each of [named] starts in [partition] of [run], read at once: its parked aggregates there, and its
     * checkpoint, or, for one that has none yet, where its start puts it among the subscriptions [Running.joined] had
     * read the partition, asked once for those that start alike and saved at once, 0 included, so a restart before the
     * first save does not move the start to a later end. Any saved checkpoint past what [source] reaches refuses the
     * partition before any first checkpoint is saved ([Running.startHeads] spares a redundant read on the partition's
     * first start when every saved checkpoint is at or below it). Those first checkpoints are saved in one write. While
     * the source cannot tell one of those it is asked for, none of these is saved: they are placed before the partition
     * is read ([placing]), and a restart meanwhile asks for each of them anew. The partition's cut-over row is read
     * alongside, for its workers.
     */
    suspend fun startsIn(run: Running, named: Collection<Subscription>, partition: Int): Map<String, WorkerStart> =
        startsIn(run, named, setOf(partition)).getValue(partition)

    /**
     * Where each of [named] starts across [partitions] of [run], batching former-member adoptions and startup parked
     * ledger reads across all of [named] and [partitions] together.
     */
    suspend fun startsIn(
        run: Running,
        named: Collection<Subscription>,
        partitions: Set<Int>,
    ): Map<Int, Map<String, WorkerStart>> {
        if (partitions.isEmpty()) {
            return emptyMap()
        }
        if (named.isEmpty()) {
            coroutineScope { partitions.forEach { launch { importedThrough(it) } } }
            return partitions.associateWith { emptyMap() }
        }
        val checkpointsAndTakeover = coroutineScope {
            partitions.forEach { partition -> launch { importedThrough(partition) } }
            named.map { subscription ->
                async {
                    if (subscription.memberNames.isNotEmpty()) {
                        formerMembers.adopt(subscription, partitions) { run.workers[subscription.name to it] }
                    }
                    subscription to partitions.associateWith { partition ->
                        val saved = loadCheckpoint(subscription.name, partition)
                        val takeover = takeOverCheckpointIfNeeded(subscription, saved, partition)
                        saved to takeover
                    }
                }
            }.awaitAll()
        }
        val parkedBySubscription = run.parked.parkedIn(named, partitions)
        val loadedByPartition = partitions.associateWith { partition ->
            checkpointsAndTakeover.map { (subscription, byPartition) ->
                val (saved, takeover) = byPartition.getValue(partition)
                Loaded(subscription, saved, takeover, parkedBySubscription[subscription.id]?.get(partition).orEmpty())
            }
        }
        loadedByPartition.forEach { (partition, loaded) ->
            checkLoadedIn(partition, loaded, run.startHeads.remove(partition))
        }
        return loadedByPartition.mapValues { (partition, loaded) ->
            resolveAndSaveStarts(run, partition, loaded)
        }
    }

    private suspend fun resolveAndSaveStarts(
        run: Running,
        partition: Int,
        loaded: List<Loaded>,
    ): Map<String, WorkerStart> {
        val told = try {
            firstsIn(run, partition, loaded.filter { it.existing == null }.map { it.subscription })
        } catch (failure: TransportUnavailableException) {
            // None, not those told: one saved alone says that the group read the partition before, and after a restart
            // one that starts where it joins would start at the end ([startOf]).
            logger.warn(failure) {
                "Nothing of partition $partition of group ${shown().display} is read, and no first checkpoint is " +
                    "saved, until the source tells where each subscription starts there: ${failure.message}"
            }
            emptyMap()
        }
        val starts = loaded.map {
            WorkerStart(it.subscription, it.saved, it.existing ?: told[it.subscription.name], it.parked)
        }
        val first = starts.filter { it.first }
            .map { Checkpoint.of(it.subscription.name, partition, it.checkpoint, it.leaderEpoch) }
        if (first.isNotEmpty()) {
            checkpoints.saveAll(group, first)
        }
        return starts.associateBy { it.subscription.name }
    }

    /**
     * The first checkpoint of each of [subscriptions] in [partition] of [run], where the source tells that it starts:
     * asked once for those that start alike.
     */
    private suspend fun firstsIn(
        run: Running,
        partition: Int,
        subscriptions: List<Subscription>,
    ): Map<String, Checkpoint> {
        val joined = run.joined[partition].orEmpty()
        val starts = subscriptions.associate { it.name to startOf(it, joined) }
        val told = coroutineScope {
            starts.values.distinct().associateWith { async { source.checkpointOf(it, partition) } }
                .mapValues { it.value.await() }
        }
        return starts.mapValues { (name, start) -> Checkpoint.of(name, partition, told.getValue(start)) }
    }

    /**
     * What places those of [workers] in [partition] of [run] that have no checkpoint yet, since the source could not
     * tell where each of them starts ([WorkerStart.told]), before the partition is read ([PartitionRunner.start]): it
     * asks again, saves their first checkpoints, then moves each worker to its own, as past a message it passes over.
     * Null when all were told.
     */
    fun placing(
        run: Running,
        partition: Int,
        workers: List<SubscriptionWorker>,
        starts: Map<String, WorkerStart>,
    ): (suspend () -> Unit)? {
        val untold = workers.filterNot { starts.getValue(it.subscription.name).told }
        if (untold.isEmpty()) {
            return null
        }
        return {
            val first = firstsIn(run, partition, untold.map { it.subscription })
            checkpoints.saveAll(group, first.values.toList())
            untold.forEach { worker ->
                val checkpoint = first.getValue(worker.subscription.name)
                worker.saves.saved(checkpoint)
                if (checkpoint.position > 0L) {
                    worker.accept(PassedOverMessage.entryOf(LogPosition(partition, checkpoint.position), null))
                }
            }
        }
    }

    /**
     * Where [subscription] starts in each running partition of [run], with its parked aggregates there: every saved
     * checkpoint is checked against [source]'s head before any first checkpoint is saved or answered, so a refusal
     * attaches nothing.
     */
    suspend fun startsFor(subscription: Subscription, run: Running): Map<Int, WorkerStart> {
        val partitions = run.partitions.keys
        if (subscription.memberNames.isNotEmpty() && partitions.isNotEmpty()) {
            formerMembers.adopt(subscription, partitions) { run.workers[subscription.name to it] }
        }
        val loaded = partitions.associateWith { partition ->
            val saved = loadCheckpoint(subscription.name, partition)
            val takenOver = takeOverCheckpointIfNeeded(subscription, saved, partition)
            saved to takenOver
        }
        val positive = loaded.mapNotNull { (partition, pair) ->
            val position = pair.first?.position ?: pair.second?.position
            position?.takeIf { it > 0L }?.let { partition to it }
        }
        if (positive.isNotEmpty()) {
            val heads = source.verifiedHeads(positive.map { it.first })
            if (heads != null) {
                failIfPast(
                    positive.mapNotNull { (partition, position) ->
                        val head = heads.getValue(partition)
                        if (position > head) PastHead(subscription.name, partition, position, head) else null
                    },
                )
            }
        }
        val parked = run.parked.parkedIn(subscription, partitions)
        val joined = joinedSubscriptions()
        val starts = loaded.mapValues { (partition, pair) ->
            val (saved, takenOver) = pair
            val checkpoint = saved ?: takenOver
                ?: source.checkpointOf(startOf(subscription, joined[partition].orEmpty()), partition)
                    .let { Checkpoint.of(subscription.name, partition, it) }
            WorkerStart(subscription, saved, checkpoint, parked[partition].orEmpty())
        }
        starts.forEach { (partition, start) ->
            if (start.first) {
                if (start.leaderEpoch == null) {
                    checkpoints.save(group, subscription.name, partition, start.checkpoint)
                } else {
                    checkpoints.save(group, subscription.name, partition, start.checkpoint, start.leaderEpoch)
                }
            }
        }
        return starts
    }

    /**
     * Returns where [subscription], a shared ordered saga, starts from its former members' checkpoints in [partition]:
     * the lowest of its former members' checkpoints in [partition] when it has none of its own there ([saved] is null)
     * and no operator `start` override; else, or when none of them has one, null. A checkpoint only moves forward, so a
     * member that moves in after [subscription] saved one does not take it back; an override says where [subscription]
     * reads from, not what becomes of its members' parked aggregates.
     */
    private suspend fun takeOverCheckpointIfNeeded(
        subscription: Subscription,
        saved: Checkpoint?,
        partition: Int,
    ): Checkpoint? {
        if (subscription.memberNames.isEmpty() || saved != null || options.starts.containsKey(subscription.id)) {
            return null
        }
        val former = subscription.memberNames.mapNotNull { member ->
            loadCheckpoint(member, partition)?.let { member to it }
        }
        val lowest = former.minWithOrNull(
            compareBy<Pair<String, Checkpoint>>({ it.second.position }, { it.second.leaderEpoch ?: Int.MAX_VALUE }),
        )?.second ?: return null
        logger.info {
            val sources = former.joinToString { (member, cp) -> "$member@${cp.position}" }
            "Subscription ${subscription.name} of group ${shown().display} partition $partition takes over " +
                "former members ($sources) at ${lowest.position}."
        }
        return lowest
    }

    /** Loads the checkpoint of [subscription] in [partition], reading leader epochs when [source] is a topic. */
    private suspend fun loadCheckpoint(subscription: String, partition: Int): Checkpoint? =
        if (source.topic != null) {
            checkpoints.loadCheckpoint(group, subscription, partition)
        } else {
            checkpoints.load(group, subscription, partition)?.let { Checkpoint.of(subscription, partition, it) }
        }

    private suspend fun checkLoadedIn(partition: Int, loaded: List<Loaded>, knownHead: Long?) {
        val positive = loaded.mapNotNull { entry ->
            entry.existing?.position?.takeIf { it > 0L }?.let { entry.subscription.name to it }
        }
        if (positive.isEmpty() || (knownHead != null && positive.all { (_, saved) -> saved <= knownHead })) {
            return
        }
        val head = source.verifiedHeads(listOf(partition))?.get(partition) ?: return
        failIfPast(
            positive.mapNotNull { (name, saved) ->
                if (saved > head) PastHead(name, partition, saved, head) else null
            },
        )
    }

    private fun failIfPast(past: List<PastHead>) {
        if (past.isEmpty()) {
            return
        }
        val ordered = past.sortedWith(compareBy(PastHead::subscription, PastHead::partition))
        val failure = CheckpointPastHeadException(shown(), source.name, ordered)
        logger.error { failure.message }
        throw failure
    }

    private class Loaded(
        val subscription: Subscription,
        val saved: Checkpoint?,
        val takenOver: Checkpoint?,
        val parked: Map<AggregateRef, ParkedAggregate>,
    ) {
        /** Where it starts when it need not ask the source; null when it must. */
        val existing: Checkpoint? get() = saved ?: takenOver
    }

    /**
     * Where [subscription] starts without a checkpoint: as the host overrides it, else as it says, where it joins the
     * partition's stream, ending after it when a subscription of [joined] other than it read that partition before —
     * unless [subscription] already read an earlier incarnation of this topic ([earlierReaders]), in which case it is
     * joining a recreated incarnation rather than being added late (#8086). A partition no other subscription read is
     * new to the group, whatever the others read: a topic's partition added since (read from its beginning,
     * `TopicSubscriptions`), or one no node has started yet.
     */
    private fun startOf(subscription: Subscription, joined: Set<String>): SubscriptionStart =
        options.starts[subscription.id]
            ?: SubscriptionStart.of(
                subscription.startFrom,
                joined = subscription.name !in earlierReaders &&
                    subscription.memberNames.none { it in earlierReaders } &&
                    joined.any { it != subscription.name },
            )

    /** Per partition, the subscriptions of the group with a checkpoint there: those that have read it. */
    suspend fun joinedSubscriptions(): Map<Int, Set<String>> = joinedIn(checkpoints.list(group))

    /**
     * The sequence up to which [partition] holds the history migrate-data imported: its [cutover] row, read once per
     * partition (the cut-over does not move once V10 runs); 0 when the context was never migrated.
     */
    private suspend fun importedThrough(partition: Int): Long {
        importedThrough[partition]?.let { return it }
        val through = cutover?.let { checkpoints.load(it, ImportCutover.SUBSCRIPTION, partition) } ?: 0L
        return importedThrough.putIfAbsent(partition, through) ?: through
    }
}

/**
 * Where [subscription] starts in a partition: at [start], its [first] checkpoint there, to be saved, when it had none
 * [saved], with its [parked] aggregates. At 0, nothing to be saved, while it is not [told] one, since the source could
 * not tell where it, or one asked for with it, starts: it is placed before it reads ([WorkerStarts.placing]).
 */
internal class WorkerStart(
    val subscription: Subscription,
    saved: Checkpoint?,
    start: Checkpoint?,
    val parked: Map<AggregateRef, ParkedAggregate>,
) {
    val told: Boolean = start != null
    val first: Boolean = saved == null && told
    val checkpoint: Long = start?.position ?: 0L
    val leaderEpoch: Int? = start?.leaderEpoch
}

/**
 * A saved checkpoint of [subscription] in [partition] at [checkpoint] that is past what its source reaches: [head]
 * (null when [partition] is not a partition of the source).
 */
internal data class PastHead(
    val subscription: String,
    val partition: Int,
    val checkpoint: Long,
    val head: Long?,
)

/**
 * One or more saved checkpoints of [group] are past what [source] reaches ([past]): the log was restored behind its
 * checkpoints or its counters were reset on an emptied log. Starting from them would skip every entry written below
 * each checkpoint in silence, so the start refuses (#8764).
 */
internal class CheckpointPastHeadException(
    val group: CheckpointGroup,
    val source: String,
    val past: List<PastHead>,
) : IllegalStateException(describe(group, source, past)) {
    companion object {
        private fun describe(group: CheckpointGroup, source: String, past: List<PastHead>): String {
            val listed = past.joinToString("; ") { entry ->
                val at = entry.head?.let { "head $it" } ?: "not a partition of $source"
                "${entry.subscription} partition ${entry.partition} at ${entry.checkpoint} ($at)"
            }
            return "Subscription group ${group.display} has checkpoints past $source: $listed. " +
                "Reading from them would skip every entry written below those positions. " +
                "With every node of the service stopped, restore a consistent backup of the log and its " +
                "checkpoints together, or reset the checkpoints to match the restored log (operate/backup)."
        }
    }
}

/** Per partition, the subscriptions of [saved] with a checkpoint there: those that have read it. */
internal fun joinedIn(saved: List<Checkpoint>): Map<Int, Set<String>> =
    saved.groupBy({ it.partition }, { it.subscription }).mapValues { (_, names) -> names.toSet() }

/** The runtime's: a refusal of checkpoints past the source's head logs under its category. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
