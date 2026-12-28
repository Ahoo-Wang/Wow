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
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.ImportCutover
import me.ahoo.wow.spi.transport.TransportUnavailableException
import java.util.concurrent.ConcurrentHashMap

/**
 * Where a [SubscriptionRuntime]'s subscriptions start in a partition of its [source]: each at its checkpoint in
 * [group], or, the first time, where its start puts it ([options]' overrides, else its own), stored before it reads
 * ([CheckpointStore.begin]: those of a partition all or none, each starting at the one that stands then);
 * with its parked aggregates there; and the partition's import [cutover], read once. On a source that verifies its head
 * ([LogSource]), a saved checkpoint past what [source] reaches is refused with [CheckpointPastHeadException] instead
 * of read from in silence (#8764). It reads the store and holds the cut-over of each partition; the runtime opens the
 * workers.
 */
internal class WorkerStarts(
    private val group: CheckpointGroup,
    /** The group operator-facing messages name it by ([SubscriptionRuntime.shown]). */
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
    /** Node-wide instant-start search permits shared across runtimes; null falls back to [options]. */
    startSearches: Semaphore? = null,
) {
    /** Whether [source] can trim its oldest records (topics, not the context's event log). */
    private val canTrim: Boolean get() = source.topic != null

    private fun isFirstRead(asked: Checkpoint?, standing: Checkpoint?): Boolean =
        canTrim && asked != null && asked == standing

    /** Per partition, the sequence up to which the log holds imported history ([cutover]); 0 for none. */
    private val importedThrough = ConcurrentHashMap<Int, Long>()

    private val searches = StartSearches(
        source = source,
        options = options,
        permits = startSearches,
        place = { run, partition, workers, starts, fresh -> placeWorkers(run, partition, workers, starts, fresh) },
        sync = { run, partition, workers -> syncFirstReads(group, checkpoints, run, partition, workers) },
    )

    /** Heads read by [checkAll] before the node opens its gateway, consumed once by the next [requireWithinHead]. */
    private var checkedHeads: Map<Int, Long>? = null

    /** The cut-over of [partition], which [startsIn] read before its workers open: what [SubscriptionWorker] takes. */
    fun importedThroughOf(partition: Int): Long =
        checkNotNull(importedThrough[partition]) { "The cut-over of $partition is read first." }

    /**
     * Checks all saved checkpoints of [registered] subscriptions against [source], remembering the heads read so the
     * following [SubscriptionRuntime.start] does not issue a second batch read. When the group has no checkpoint yet,
     * refuses with [RenamedServiceException] if another service holds checkpoints under the same group name (#10697).
     */
    suspend fun checkAll(registered: Set<String>) {
        val saved = checkpoints.list(group)
        if (saved.isEmpty()) {
            requireNotRenamed()
        }
        checkedHeads = requireWithinHead(saved, registered)
    }

    private suspend fun requireNotRenamed() {
        val holders = checkpoints.services(group.group.name)
        // Its own among them: another node of the service stored its first checkpoints since the group was listed.
        if (holders.isEmpty() || group.group.service in holders) {
            return
        }
        val failure = RenamedServiceException(shown(), group, holders)
        logger.error { failure.message }
        throw failure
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
     * read the partition, asked once for those that start alike and stored at once, 0 included, so a restart before the
     * first save does not move the start to a later end (except an unprepared [me.ahoo.wow.spi.sink.PreparableSink],
     * whose computed start is held in memory and stored only after its own `prepare()` succeeds on this node). Any
     * saved checkpoint past what [source] reaches refuses the partition before any first checkpoint is stored
     * ([Running.startHeads] spares a redundant read on the partition's first start when every saved checkpoint is at or
     * below it). Those first checkpoints are stored all or none ([begin]): one alone would make the others late
     * joiners after a restart ([startOf], #10764). While the source cannot tell one of those it is asked for, none of
     * these is stored: they are placed before the partition is read ([opening]), and a restart meanwhile asks for each
     * of them anew. One that starts at an instant is only named here ([WorkerStart.search]): its search reads the
     * partition from the first entry, beside the partition's other work ([StartSearch], #10654), and it takes no part
     * in the others' all or none, as its start does not depend on who read the partition before. The partition's
     * cut-over row is read alongside, for its workers.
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
                        val saved = checkpoints.loadCheckpoint(group, subscription.name, partition)
                        val takeover = takeOverCheckpointIfNeeded(subscription, saved, partition)
                        saved to takeover
                    }
                }
            }.awaitAll()
        }
        val loadedByPartition = partitions.associateWith { partition ->
            checkpointsAndTakeover.map { (subscription, byPartition) ->
                val (saved, takeover) = byPartition.getValue(partition)
                Loaded(subscription, saved, takeover)
            }
        }
        loadedByPartition.forEach { (partition, loaded) ->
            checkLoadedIn(partition, loaded, run.startHeads.remove(partition))
        }
        val standing = loadedByPartition.mapValues { (partition, loaded) -> standingIn(run, partition, loaded) }
        // After the checkpoints: one that another owner moved on is past what it parked, which this then finds.
        val parkedBySubscription = run.parked.parkedIn(named, partitions) { sub, p ->
            standing[p]?.saved?.get(sub.name)?.position ?: 0L
        }
        return standing.mapValues { (partition, resolved) ->
            named.associate {
                val parked = parkedBySubscription[it.id]?.get(partition).orEmpty()
                it.name to WorkerStart(
                    it,
                    resolved.saved[it.name],
                    parked,
                    resolved.pending[it.name],
                    firstRead = it.name in resolved.firstReads,
                    pendingFirstRead = it.name in resolved.pendingFirstReads,
                    search = searchOf(it).takeIf { _ -> it.name !in resolved.saved && it.name !in resolved.pending },
                )
            }
        }
    }

    private class Standing(
        val saved: Map<String, Checkpoint>,
        val pending: Map<String, Checkpoint>,
        val firstReads: Set<String>,
        val pendingFirstReads: Set<String>,
    )

    /**
     * The checkpoint that stands for each of [loaded] in [partition] of [run], by subscription: its saved one, or its
     * first one, stored here ([begin]). An unprepared [me.ahoo.wow.spi.sink.PreparableSink] with no saved checkpoint
     * has its first position computed now and kept in [Standing.pending] without writing to the store, so commits made
     * while `prepare()` retries are not skipped and nothing above 0 is persisted before `prepare()` succeeds. It holds
     * none for those the source cannot tell a start for now, which are placed later ([opening]), nor for those that
     * start at an instant, which is searched for later.
     */
    private suspend fun standingIn(run: Running, partition: Int, loaded: List<Loaded>): Standing {
        val joined = run.joined[partition].orEmpty()
        val unstored = loaded.filter { it.existing == null }.map { it.subscription }
        val starts = unstored.filter { searchOf(it) == null }.associate { it.name to startOf(it, joined) }
        val told = try {
            firstsIn(partition, starts)
        } catch (failure: TransportUnavailableException) {
            // None, not those told: one saved alone says that the group read the partition before, and after a restart
            // one that starts where it joins would start at the end ([startOf]).
            logger.warn(RuntimeFailures.DEFAULT.forLog(failure)) {
                "Nothing of partition $partition of group ${shown().display} is read, and no first checkpoint is " +
                    "saved, until the source tells where each subscription starts there: " +
                    "${RuntimeFailures.DEFAULT.reasonOf(failure)}."
            }
            emptyMap()
        }
        val (deferred, immediate) = loaded.partition { it.saved == null && it.subscription.needsPreparation }
        val first = immediate.filter { it.saved == null }.mapNotNull { it.takenOver ?: told[it.subscription.name] }
        val pending = deferred.mapNotNull { it.takenOver ?: told[it.subscription.name] }.associateBy { it.subscription }
        val saved = (immediate.mapNotNull { it.saved } + begin(first)).associateBy { it.subscription }
        val firstReads = if (!canTrim) {
            emptySet()
        } else {
            buildSet {
                for ((name, asked) in told) {
                    if (saved[name] == asked) {
                        add(name)
                    }
                }
            }
        }
        val pendingFirstReads = if (!canTrim) {
            emptySet()
        } else {
            deferred.filter { it.takenOver == null && it.subscription.name in told }
                .mapTo(HashSet()) { it.subscription.name }
        }
        return Standing(saved, pending, firstReads, pendingFirstReads)
    }

    /**
     * Stores the [first] checkpoints that are not there yet, all or none, and answers those that stand
     * ([CheckpointStore.begin]): where their subscriptions start. One may stand already, another owner's or that of an
     * earlier try whose answer was lost, and may have moved on since. A node that read this very source stored it a
     * moment ago, so it is not checked against the head as those loaded are ([checkLoadedIn]).
     */
    private suspend fun begin(first: List<Checkpoint>): List<Checkpoint> =
        if (first.isEmpty()) emptyList() else checkpoints.begin(group, first)

    /**
     * The first checkpoint of each of [starts] in [partition], where the source tells that it starts: asked once for
     * those that start alike.
     */
    private suspend fun firstsIn(
        partition: Int,
        starts: Map<String, SubscriptionStart>,
    ): Map<String, Checkpoint> {
        val told = coroutineScope {
            starts.values.distinct().associateWith { async { source.checkpointOf(it, partition) } }
                .mapValues { it.value.await() }
        }
        return starts.mapValues { (name, start) -> Checkpoint.of(name, partition, told.getValue(start)) }
    }

    /**
     * Opening hooks for [part] of [run] before its [workers] start reading ([PartitionRunner.start]):
     * - `place` / `workerPlaces`: place untold workers all or none (non-preparable ones together before the partition
     *   reads; unprepared [me.ahoo.wow.spi.sink.PreparableSink] ones individually after their own `prepare()` succeeds).
     * - `searches`: one for each instant workers without a checkpoint start at, run once the partition opened.
     * - `syncFirstReads`: re-checks the first checkpoints of the workers it is given, right before these read.
     */
    fun opening(
        run: Running,
        part: PartitionRun,
        workers: List<SubscriptionWorker>,
        starts: Map<String, WorkerStart>,
    ): PartitionOpening {
        val partition = part.partition
        val (searching, known) = workers.partition { starts.getValue(it.subscription.name).search != null }
        val untold = known.filterNot { starts.getValue(it.subscription.name).told }
        val (deferred, immediate) = untold.partition { it.subscription.needsPreparation }
        val partitionAttempted = HashMap<String, MutableSet<Checkpoint>>()
        val partitionPlace: (suspend () -> Unit)? = if (immediate.isEmpty()) {
            null
        } else {
            suspend { placeWorkers(run, partition, immediate, attempted = partitionAttempted) }
        }
        val workerPlaces: Map<SubscriptionWorker, suspend () -> Unit> = deferred.associateWith { worker ->
            val start = starts.getValue(worker.subscription.name)
            val precomputed = listOfNotNull(start.pending).associateBy { it.subscription }
            val fresh = if (start.pendingFirstRead) setOf(worker.subscription.name) else emptySet()
            val attempted = HashMap<String, MutableSet<Checkpoint>>()
            suspend { placeWorkers(run, partition, listOf(worker), precomputed, fresh, attempted) }
        }
        return PartitionOpening(
            place = partitionPlace,
            workerPlaces = workerPlaces,
            searches = searching.groupBy { checkNotNull(starts.getValue(it.subscription.name).search) }
                .map { (at, workers) -> searches.of(run, partition, at, workers) },
            syncFirstReads = { waited -> syncFirstReads(group, checkpoints, run, partition, waited) },
        )
    }

    /**
     * Adds [worker], which starts at [start], to the running [part] of [run] ([PartitionRunner.attach]): at its
     * checkpoint, once its sink is prepared and it is placed there, or once its search found where it starts.
     */
    fun attach(run: Running, part: PartitionRun, worker: SubscriptionWorker, start: WorkerStart) {
        val partition = part.partition
        val workers = listOf(worker)
        when {
            start.search != null -> part.runner.attach(searches.of(run, partition, start.search, workers))
            start.told -> part.runner.attach(worker)
            else -> part.runner.attach(worker) {
                val precomputed = listOfNotNull(start.pending).associateBy { it.subscription }
                val fresh = if (start.pendingFirstRead) setOf(worker.subscription.name) else emptySet()
                placeWorkers(run, partition, workers, precomputed, fresh)
            }
        }
    }

    /** The instant [subscription] starts at without a checkpoint, whoever read the partition before; null for none. */
    private fun searchOf(subscription: Subscription): SubscriptionStart.At? =
        options.starts[subscription.id] as? SubscriptionStart.At

    private suspend fun placeWorkers(
        run: Running,
        partition: Int,
        workers: List<SubscriptionWorker>,
        precomputed: Map<String, Checkpoint> = emptyMap(),
        freshPrecomputed: Set<String> = emptySet(),
        attempted: MutableMap<String, MutableSet<Checkpoint>> = HashMap(),
    ): Map<String, Checkpoint> {
        val joined = run.joined[partition].orEmpty()
        val missing = workers.map { it.subscription }.filter { it.name !in precomputed }
        val missingStarts = missing.associate { it.name to startOf(it, joined) }
        val asked = if (missingStarts.isEmpty()) precomputed else precomputed + firstsIn(partition, missingStarts)
        val fresh = freshPrecomputed + missingStarts.keys
        fresh.forEach { name ->
            asked[name]?.let { attempted.computeIfAbsent(name) { HashSet() }.add(it) }
        }
        val standing = begin(workers.map { asked.getValue(it.subscription.name) }).associateBy { it.subscription }
        workers.forEach { worker ->
            val name = worker.subscription.name
            val checkpoint = standing.getValue(name)
            val firstRead = canTrim && name in fresh && checkpoint in attempted[name].orEmpty()
            moveWorkerTo(run, worker, partition, checkpoint, firstRead)
        }
        return standing
    }

    /**
     * Where [subscription] starts in each running partition of [run], with its parked aggregates there: every saved
     * checkpoint is checked against [source]'s head before any first checkpoint is stored or answered, so a refusal
     * attaches nothing. Its first checkpoints are stored all or none, over all of those partitions ([begin]), but for
     * one that starts at an instant, which each partition is searched for once it is attached ([attach]).
     */
    suspend fun startsFor(subscription: Subscription, run: Running): Map<Int, WorkerStart> {
        val partitions = run.partitions.keys
        if (subscription.memberNames.isNotEmpty() && partitions.isNotEmpty()) {
            formerMembers.adopt(subscription, partitions) { run.workers[subscription.name to it] }
        }
        val loaded = partitions.associateWith { partition ->
            val saved = checkpoints.loadCheckpoint(group, subscription.name, partition)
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
        val askedFresh = HashMap<Int, Checkpoint>()
        val search = searchOf(subscription)
        val standing = if (subscription.needsPreparation || search != null) {
            emptyMap()
        } else {
            val joined = joinedSubscriptions()
            val first = loaded.filterValues { (saved, _) -> saved == null }.map { (partition, pair) ->
                pair.second ?: run {
                    val start = startOf(subscription, joined[partition].orEmpty())
                    val checkpoint = Checkpoint.of(subscription.name, partition, source.checkpointOf(start, partition))
                    askedFresh[partition] = checkpoint
                    checkpoint
                }
            }
            begin(first).associateBy { it.partition }
        }
        val starts = loaded.mapValues { (p, pair) -> pair.first ?: standing[p] }
        // After the checkpoints, as in [startsIn].
        val parked = run.parked.parkedIn(subscription, partitions) { p -> starts[p]?.position ?: 0L }
        return starts.mapValues { (partition, start) ->
            val firstRead = isFirstRead(askedFresh[partition], start)
            val at = search.takeIf { start == null }
            WorkerStart(subscription, start, parked[partition].orEmpty(), firstRead = firstRead, search = at)
        }
    }

    /**
     * Returns where [subscription], a shared ordered saga, starts from its former members' checkpoints in [partition]:
     * the lowest of its former members' checkpoints in [partition], as its own first one, when it has none there
     * ([saved] is null) and no operator `start` override; else, or when none of them has one, null. A checkpoint only
     * moves forward, so a member that moves in after [subscription] saved one does not take it back; an override says
     * where [subscription] reads from, not what becomes of its members' parked aggregates.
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
            checkpoints.loadCheckpoint(group, member, partition)?.let { member to it }
        }
        val lowest = former.minWithOrNull(
            compareBy<Pair<String, Checkpoint>>({ it.second.position }, { it.second.leaderEpoch ?: Int.MAX_VALUE }),
        )?.second ?: return null
        logger.info {
            val sources = former.joinToString { (member, cp) -> "$member@${cp.position}" }
            "Subscription ${subscription.name} of group ${shown().display} partition $partition takes over " +
                "former members ($sources) at ${lowest.position}."
        }
        return Checkpoint.of(subscription.name, partition, lowest.position, lowest.leaderEpoch)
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
        val failure = CheckpointPastHeadException(shown(), group, source.name, ordered)
        logger.error { failure.message }
        throw failure
    }

    private class Loaded(
        val subscription: Subscription,
        val saved: Checkpoint?,
        val takenOver: Checkpoint?,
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
        val row = cutover?.let { checkpoints.loadCheckpoint(it, ImportCutover.SUBSCRIPTION, partition) }
        val through = row?.position ?: 0L
        return importedThrough.putIfAbsent(partition, through) ?: through
    }
}

/**
 * Where [subscription] starts in a partition: at [start], the checkpoint that stands there, with its [parked]
 * aggregates. At 0, nothing stored, while it is not [told] one (either because the source could not tell where it
 * starts, or because an unprepared [me.ahoo.wow.spi.sink.PreparableSink] waits to store [pending] until its own
 * `prepare()` succeeds): it is placed before it reads ([WorkerStarts.opening] / [WorkerStarts.attach]). With
 * [search], where it starts is yet to be found ([StartSearch]).
 */
internal class WorkerStart(
    val subscription: Subscription,
    start: Checkpoint?,
    val parked: Map<AggregateRef, ParkedAggregate>,
    val pending: Checkpoint? = null,
    /** Whether [start] was freshly placed by this start and should begin with [me.ahoo.wow.spi.transport.ReadPosition.First]. */
    val firstRead: Boolean = false,
    /** Whether [pending] was freshly computed (not taken over) for a deferred [me.ahoo.wow.spi.sink.PreparableSink]. */
    val pendingFirstRead: Boolean = false,
    /** The instant it starts at, which its partition is searched for; null when its start is known, or soon told. */
    val search: SubscriptionStart.At? = null,
) {
    val told: Boolean = start != null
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
 * One or more saved checkpoints of [group], kept under [stored], are past what [source] reaches ([past]): the log was
 * restored behind its checkpoints or its counters were reset on an emptied log. Starting from them would skip every
 * entry written below each checkpoint in silence, so the start refuses (#8764).
 */
internal class CheckpointPastHeadException(
    val group: CheckpointGroup,
    val stored: CheckpointGroup,
    val source: String,
    val past: List<PastHead>,
) : IllegalStateException(describe(group.displayStoredAs(stored), source, past)) {
    companion object {
        private fun describe(group: String, source: String, past: List<PastHead>): String {
            val listed = past.joinToString("; ") { entry ->
                val at = entry.head?.let { "head $it" } ?: "not a partition of $source"
                "${entry.subscription} partition ${entry.partition} at ${entry.checkpoint} ($at)"
            }
            return "Subscription group $group has checkpoints past $source: $listed. " +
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
