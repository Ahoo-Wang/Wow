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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.ImportCutover
import me.ahoo.wow.spi.subscription.SubscriptionId
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/**
 * Runs the subscriptions of one subscription [group] over the partitions this node owns (–§3).
 *
 * Which partitions those are is decided outside, by the partition leases
 * ([me.ahoo.wow.runtime.cluster.PartitionOwnership]): passed to [start], then moved one at a time with
 * [startPartition] and [stopPartition] as the node acquires and hands off partitions. For each partition
 * the runtime reads the log once and fans the entries out to every subscription ([PartitionRunner]); each
 * subscription keeps its own checkpoint per partition, runs one aggregate's entries in version order and different
 * aggregates in parallel, and parks an aggregate whose handler keeps failing ([SubscriptionWorker]).
 *
 * Duplicates are possible above a checkpoint (an entry handled but not yet saved when the node stopped or crashed),
 * never below it, so handlers are idempotent by (`ref`, `version`).
 *
 * It takes part in waits: a subscription signals, through [signals], the wait an entry carries when
 * the wait's next hop is that subscription; and as the [SubscriptionDirectory] of its group it tells a wait which
 * subscriptions there are, of what kind, and whether one has handled a stream.
 *
 * The same runtime reads another context's published topic instead of the log
 * ([me.ahoo.wow.runtime.source.TopicSubscriptions]): its partitions are leased the same way, its entries fanned out
 * through one shared tail per partition, its checkpoints (the offset after the last record completed) kept in the
 * same store, and its parked aggregates in the same ledger, each with the offset to re-scan from.
 */
@InternalWowApi
class SubscriptionRuntime internal constructor(
    val group: CheckpointGroup,
    private val source: EntrySource,
    private val checkpoints: CheckpointStore,
    internal val ledger: FailureLedger,
    subscriptions: Collection<Subscription> = emptyList(),
    internal val options: SubscriptionOptions = SubscriptionOptions(),
    private val clock: Clock = Clock.systemUTC(),
    private val context: CoroutineContext = Dispatchers.Default,
    private val signals: SignalSender = SignalSender.NONE,
    private val notifier: ParkedNotifier = ParkedNotifier.NONE,
    /** Sees each entry its subscriptions handle. */
    private val observer: Observer = Observer.NONE,
    /** How its subscriptions classify their handlers' failures. */
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
    /** Whether its first start warns of the group's [orphans]: false for a context's command intake. */
    private val tellsOrphans: Boolean = true,
    /** The group its views, notices and metrics name it by, at each read: [group]; an intake's under its incarnation. */
    internal val shown: () -> CheckpointGroup = { group },
    /**
     * The checkpoint group of the log's import cut-over ([ImportCutover.groupOf]): the entries up to it are handed
     * over as imported ([SubscribedEntry.imported]). Null for a runtime that reads a topic; a context that was never
     * migrated has no row in it, so none of its entries is.
     */
    private val cutover: CheckpointGroup? = null,
    /**
     * The node's permits of partitions reading behind their head ([SubscriptionOptions.maxCatchUps]), which every
     * runtime of the node shares; null for no bound.
     */
    private val catchUps: Semaphore? = null,
    /**
     * Where its lanes record the fatal error that stops one, and the handler of what escapes its coroutines: its
     * node's ([NodeFatals]).
     */
    private val fatals: NodeFatals = NodeFatals.NONE,
    /** Subscriptions that read an earlier incarnation of this topic (#8086); empty for a log or a fresh topic. */
    earlierReaders: Set<String> = emptySet(),
) : SubscriptionDirectory, SubscriptionPauses {
    /** The runtime of a context's own [log]; the internal constructor takes any source, a topic's among them. */
    constructor(
        group: CheckpointGroup,
        log: EventLog,
        checkpoints: CheckpointStore,
        ledger: FailureLedger,
        subscriptions: Collection<Subscription> = emptyList(),
        options: SubscriptionOptions = SubscriptionOptions(),
        clock: Clock = Clock.systemUTC(),
        context: CoroutineContext = Dispatchers.Default,
        signals: SignalSender = SignalSender.NONE,
        notifier: ParkedNotifier = ParkedNotifier.NONE,
        observer: Observer = Observer.NONE,
        classification: FailureClassification = RuntimeFailures.DEFAULT,
        cutover: CheckpointGroup? = null,
        catchUps: Semaphore? = null,
        fatals: NodeFatals = NodeFatals.NONE,
    ) : this(
        group,
        LogSource(log),
        checkpoints,
        ledger,
        subscriptions,
        options,
        clock,
        context,
        signals,
        notifier,
        observer,
        classification,
        cutover = cutover,
        catchUps = catchUps,
        fatals = fatals,
    )

    private val lifecycle = Mutex()

    /** The parkings this runtime's workers resolve while a ledger read that may park one in memory is open (#9781). */
    private val marks = ResolutionMarks()

    private val retries = ParkedRetries(shown, ledger, options.parked, clock, notifier, marks)
    private val subscriptions = LinkedHashMap<String, Subscription>()

    /** The registered subscriptions by name, read by waits from any thread. */
    private val directory = ConcurrentHashMap<String, Subscription>()

    /** Maps each member handler name of a shared saga subscription to its owning subscription's name. */
    private val memberToSubscription = ConcurrentHashMap<String, String>()

    /** The checkpoints the group's subscriptions left behind under a name it no longer has. */
    private val orphanCheckpoints = GroupOrphans(group, ledger, directory)

    /** Takes the entries parked under a shared subscription's former member names over, at a start and a scan. */
    private val formerMembers = FormerMemberEntries(shown, source, ledger)

    /** Where each subscription starts in a partition, and the partition's cut-over. */
    private val workerStarts =
        WorkerStarts(group, shown, source, checkpoints, options, formerMembers, cutover, earlierReaders)

    /** The scan of the parked entries, every [ParkedRetryOptions.scanInterval]. */
    private val parkedScan = ParkedScan(group, source, retries, formerMembers, directory)

    /** How the workers' checkpoints are saved: every tick, at once when a held lane asks, and on a stop. */
    private val flush = CheckpointFlush(group, checkpoints, options.checkpointInterval)

    @Volatile
    private var running: Running? = null

    /** How far the subscriptions have come: the running workers', else the saved checkpoints. */
    internal val progressOf = SubscriptionProgress(
        group,
        source,
        checkpoints,
        ledger,
        directory,
        ::subscriptionNameOf,
    ) { running?.workers }

    /** The partitions whose oldest attempt has run its stalled-after: read on demand, logged from the parked scan. */
    private val stalls = StalledPartitions(shown, options)

    /** Whether the first start told of the checkpoints no subscription of the group has. */
    private var orphansTold = false

    init {
        subscriptions.forEach(::register)
    }

    private fun register(subscription: Subscription) {
        require(subscriptions.putIfAbsent(subscription.name, subscription) == null) {
            "Subscription ${subscription.name} is already registered in group ${group.display}."
        }
        // A retry budget that does not add up fails the assembly, not the first partition the node acquires.
        val retry = options.retryOf(subscription)
        // A paced run waits up to its interval, then for its write, within one attempt.
        require(subscription.minRunInterval * 2 <= retry.timeout) {
            "Subscription ${subscription.name} paces its writes to ${subscription.paced} to one every " +
                "${subscription.minRunInterval}, so a run may wait that long before its write, and that is more " +
                "than half its handler timeout of ${retry.timeout}: lower the interval, or raise the timeout " +
                "(wow.subscription.retry.timeout, or " +
                "wow.subscriptions.[${subscription.context}.${subscription.name}].retry.timeout)."
        }
        directory[subscription.name] = subscription
        subscription.memberNames.forEach { member ->
            memberToSubscription[member] = subscription.name
        }
    }

    /** Whether the runtime is running. */
    val isRunning: Boolean get() = running != null

    /** The partitions the runtime is reading now. */
    val partitions: Set<Int> get() = running?.partitions?.keys?.toSet().orEmpty()

    /** Checks registered checkpoints against the source's head before the node opens its gateway (#8764). */
    internal suspend fun checkCheckpoints(): Unit = lifecycle.withLock { workerStarts.checkAll(subscriptions.keys) }

    /** Starts reading [partitions], each subscription from its checkpoint; more can be started later. */
    suspend fun start(partitions: Set<Int> = emptySet()): Unit = lifecycle.withLock {
        check(running == null) { "Subscription group ${group.display} is already running." }
        partitions.forEach(source::requirePartition)
        val root = SupervisorJob()
        val scope = CoroutineScope(context + root + fatals.contextOf(Component.SUBSCRIPTION, group.display))
        val run = Running(root, scope, ParkedAtStart(source, ledger, scope))
        var started = false
        try {
            // Who read each partition before this start: a subscription that starts where it joins reads a partition
            // from the beginning only when none did, whichever subscription starts first.
            val saved = checkpoints.list(group)
            run.startHeads.putAll(workerStarts.requireWithinHead(saved, subscriptions.keys))
            run.joined = joinedIn(saved)
            if (tellsOrphans && !orphansTold) {
                orphansTold = true
                orphanCheckpoints.tellOrphans(saved)
            }
            val startsByPartition = workerStarts.startsIn(run, subscriptions.values, partitions)
            partitions.forEach { open(run, it, startsByPartition.getValue(it)) }
            started = true
        } finally {
            if (!started) {
                root.cancel()
            }
        }
        flush.launchIn(run)
        run.scope.launchLoop("parked scan") {
            delay(options.parked.scanInterval)
            parkedScan.scanQuietly(run)
            stalls.report(run.workers.values)
        }
        running = run
    }

    /**
     * Starts reading [partition] on the running runtime, each subscription from its checkpoint: the node has just
     * acquired it. Nothing happens when it is read already; a start of it already running is waited for.
     *
     * What the start reads, each subscription's parked aggregates and checkpoint and the partition's cut-over row, is
     * read at once and outside the runtime's lifecycle mutex, so the partitions a reconcile starts together do not
     * queue behind each other's round trips; the checkpoints its subscriptions start at for the first time are saved
     * in one write. Only opening the partition's workers holds the mutex.
     *
     * With [reads], the partition reads nothing until that job completes: neither its entries nor its parked retries.
     * Its subscriptions stand at their checkpoints meanwhile, and their lag counts what waits. A node holds back the
     * partitions its first reconcile starts this way ([me.ahoo.wow.runtime.cluster.PartitionOwnership.start]): the
     * backlog the first of them would read at once, a history migrate-data imported say, would slow down the starts of
     * the others.
     *
     * A stop of [partition] under way ([stopPartition]) ends first: the node never reads a partition twice.
     */
    suspend fun startPartition(partition: Int, reads: Job? = null) {
        source.requirePartition(partition)
        val begun = CompletableDeferred<Unit>()
        val (run, named) = claim(partition, begun) ?: return
        try {
            val starts = workerStarts.startsIn(run, named, partition)
            lifecycle.withLock {
                val current = checkNotNull(running) { "Subscription group ${group.display} is not running." }
                if (current.partitions.containsKey(partition)) {
                    return@withLock
                }
                // A subscription added meanwhile, or a runtime started again, reads its start here.
                val known = if (current === run) starts else emptyMap()
                val missing = subscriptions.values.filter { it.name !in known }
                open(current, partition, known + workerStarts.startsIn(current, missing, partition), reads)
            }
        } finally {
            run.starting.remove(partition, begun)
            begun.complete(Unit)
        }
    }

    /**
     * Claims the start of [partition] for [begun]: the run and the subscriptions to start, or null when the partition
     * is read already or a start of it running is done. A stop of it under way is waited for, then asked again.
     */
    private suspend fun claim(partition: Int, begun: CompletableDeferred<Unit>): Pair<Running, List<Subscription>>? {
        while (true) {
            val stopping = lifecycle.withLock {
                val current = checkNotNull(running) { "Subscription group ${group.display} is not running." }
                current.stopping[partition] ?: when {
                    current.partitions.containsKey(partition) -> return null
                    current.starting.putIfAbsent(partition, begun) != null -> null
                    else -> return current to subscriptions.values.toList()
                }
            }
            if (stopping == null) {
                running?.starting?.get(partition)?.join()
                return null
            }
            stopping.join()
        }
    }

    /**
     * Stops reading [partition] as [stop] does for all of them: waits at most [SubscriptionOptions.stopTimeout] for
     * its entries in flight and saves its checkpoints, so the node can hand the partition off. The
     * other partitions keep running. Nothing happens when it is not read; a start of it running is waited for first,
     * a stop of it under way waited for instead.
     *
     * The lifecycle mutex is held only to take the partition out of the run: its drain and its save run outside it,
     * so the partitions a hand-off stops together drain together (RT-14), and a start of the partition waits for them.
     */
    suspend fun stopPartition(partition: Int) {
        running?.starting?.get(partition)?.join()
        val ended = CompletableDeferred<Unit>()
        var other: Job? = null
        val claimed = lifecycle.withLock {
            val run = running ?: return
            val part = run.partitions.remove(partition)
            if (part == null) {
                other = run.stopping[partition]
                null
            } else {
                run.stopping[partition] = ended
                run to part
            }
        }
        if (claimed == null) {
            other?.join()
            return
        }
        val (run, part) = claimed
        try {
            halt(listOf(part))
        } finally {
            part.workers.forEach { run.workers.remove(it.subscription.name to partition) }
            run.stopping.remove(partition, ended)
            ended.complete(Unit)
        }
    }

    private fun open(run: Running, partition: Int, starts: Map<String, WorkerStart>, reads: Job? = null) {
        val part = PartitionRun(partition, run, reads, source, options, catchUps)
        run.partitions[partition] = part
        val workers = subscriptions.values.map { worker(run, part, starts.getValue(it.name)) }
        part.runner.start(workers)
    }

    /**
     * Registers [subscription]. On a running runtime it starts at once in every partition: it catches up from its
     * checkpoint (or as [Subscription.startFrom] says) on its own read, then joins the shared tail.
     */
    suspend fun add(subscription: Subscription): Unit = lifecycle.withLock {
        register(subscription)
        val run = running ?: return@withLock
        val starts = try {
            workerStarts.startsFor(subscription, run)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            subscriptions.remove(subscription.name)
            directory.remove(subscription.name)
            subscription.memberNames.forEach { memberToSubscription.remove(it, subscription.name) }
            throw failure
        }
        run.partitions.values.forEach { part -> part.runner.attach(worker(run, part, starts.getValue(part.partition))) }
    }

    /**
     * Stops reading, waits at most [SubscriptionOptions.stopTimeout] for the entries in flight, abandons the rest,
     * and saves every checkpoint. An abandoned entry is above the saved checkpoint and is handled after a restart.
     * The partitions stopping on their own ([stopPartition]) end before the run does: no checkpoint is saved after it.
     */
    suspend fun stop(): Unit = lifecycle.withLock {
        val run = running ?: return@withLock
        running = null
        try {
            halt(run.partitions.values.toList())
        } finally {
            try {
                run.stopping.values.forEach { it.join() }
            } finally {
                run.root.cancelAndJoin()
                // Once the parked scan, which reports the stalls, has stopped: a scan during the stop reports none.
                stalls.clear()
            }
        }
    }

    /**
     * Stops reading [parts], abandons at once the work not started (the entries queued in the lanes, and what a
     * subscription's handlers wait for that has not started, [SubscriptionStops]), waits within the stop timeout for
     * the handlings running, abandons what is left and saves the checkpoints of what is done, in one call of the store a
     * partition, each tried whatever the others' came to; the first failure is thrown. A wait that times out is told,
     * one line a subscription and partition with handlings left.
     */
    @Suppress("TooGenericExceptionCaught") // Kept, and thrown once every partition's save was tried.
    private suspend fun halt(parts: List<PartitionRun>) {
        parts.forEach { it.readersJob.cancelAndJoin() }
        val workers = parts.flatMap { it.workers }
        val partitions = parts.mapTo(HashSet()) { it.partition }
        val stops = workers.mapNotNullTo(LinkedHashSet()) { it.subscription.stops }
        workers.forEach { it.abandon() }
        stops.forEach { it.stopping(partitions) }
        awaitRunning(workers)
        parts.forEach { it.lanesJob.cancelAndJoin() }
        workers.forEach { it.abandon() }
        stops.forEach { it.stopped(partitions) }
        var failure: Exception? = null
        for (part in parts) {
            try {
                flush.save(part.workers)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                failure = failure ?: failed
            }
        }
        failure?.let { throw it }
    }

    /** Waits within the stop timeout for the handlings [workers] run; a wait that times out is told, one line a worker. */
    private suspend fun awaitRunning(workers: List<SubscriptionWorker>) {
        if (withTimeoutOrNull(options.stopTimeout) { workers.forEach { it.running.awaitNone() } } != null) {
            return
        }
        workers.filter { it.running.value > 0 }.forEach {
            logger.warn {
                "Subscription ${it.subscription.name} of group ${group.display} stopped partition ${it.partition} with " +
                    "${it.running.value} handlings still running after ${options.stopTimeout}: they are abandoned, " +
                    "and the next owner handles their entries again from the checkpoint."
            }
        }
    }

    /**
     * Handles [subscription]'s parked aggregate [ref] again from its parked version, then resolves its ledger
     * entry; the aggregate's new entries are handled after it, in version order (see [SubscriptionWorker.retry]).
     * When [failedAt] is given, only the parking at that time is retried ([RetryOutcome.STALE] when the entry stands
     * at another time, #8996).
     *
     * @return what it came to; [RetryOutcome.NOT_HERE] when the runtime does not run the aggregate's partition here
     * (now), whose owner retries it on a request.
     */
    suspend fun retry(subscription: String, ref: AggregateRef, failedAt: Long? = null): RetryOutcome {
        // An operator's retry: on a state topic, it accepts a version the topic did not deliver and goes on past it.
        return when (val place = placeOf(subscription, ref)) {
            null -> RetryOutcome.NOT_HERE
            Place.NotParked -> RetryOutcome.NOT_PARKED
            is Place.Run -> place.worker.retry(ref, acceptGaps = true, failedAt = failedAt)
        }
    }

    /**
     * Resolves [subscription]'s parked aggregate [ref] without handling what was skipped; its new entries are
     * handled from now on.
     *
     * @return true when the aggregate was parked; false when it was not, a retry of it is running, or the runtime
     * does not run its partition here (now): its owner skips it on a request, never resolved behind the owner's back.
     */
    suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long? = null): Boolean {
        requireNotNull(subscriptions[subscription]) { "No subscription $subscription in group ${group.display}." }
        val place = placeOf(subscription, ref) as? Place.Run ?: return false
        return place.worker.skip(ref, failedAt)
    }

    /** The subscriptions registered, by their contexts and names, read from any thread. */
    val subscriptionIds: Set<SubscriptionId> get() = directory.values.mapTo(HashSet()) { it.id }

    /**
     * Whether the runtime runs [subscription] in [ref]'s partition here now: [retry] and [skip] act on the aggregate
     * at once. Otherwise its owner is another node, which takes an operator's request from the ledger.
     */
    suspend fun runsPartitionOf(subscription: String, ref: AggregateRef): Boolean = placeOf(subscription, ref) != null

    /**
     * Tells the worker running [entry]'s subscription and partition here, if any, that [entry] is parked in the ledger
     * (#7456), so later live entries of [entry]'s aggregate are held back until it is retried or skipped.
     *
     * @return true when this node runs that worker, false when another node holds the partition.
     */
    internal fun parkedExternally(entry: ParkedAggregate): Boolean {
        val worker = running?.workers?.get(entry.subscription.name to entry.partition) ?: return false
        worker.parkedExternally(entry)
        return true
    }

    /**
     * Reads [ref]'s standing entry under [subscription] from the ledger, after a writer parked it, and tells the worker
     * running its partition here, if any, to hold [ref]'s later live entries back: [parkedExternally] fenced by the read
     * (#9781), so a parking this node's worker resolved since, or before the read found nothing, is never parked in its
     * memory again.
     *
     * @return the entry read, null when the parking was resolved meanwhile; and whether another node runs that
     * worker, which is then to be told (#8940).
     */
    internal suspend fun parkedStanding(
        subscription: SubscriptionId,
        ref: AggregateRef,
    ): Pair<ParkedAggregate?, Boolean> = marks.reading { mark ->
        val stored = ledger.parked(subscription, ref) ?: return@reading null to false
        val worker = running?.workers?.get(stored.subscription.name to stored.partition)
        worker?.parkedExternally(stored, mark)
        stored to (worker == null)
    }

    /**
     * Reads [ref]'s standing entry under [subscription] from the ledger and tells the worker running [partition] here,
     * if any, to hold [ref]'s later live entries back (#8940). Does nothing when this node does not hold [partition]
     * or the entry has already been resolved.
     */
    internal suspend fun parkedExternally(subscription: SubscriptionId, partition: Int, ref: AggregateRef) {
        val worker = running?.workers?.get(subscription.name to partition) ?: return
        marks.reading { mark ->
            val entry = ledger.parked(subscription, ref) ?: return
            worker.parkedExternally(entry, mark)
        }
    }

    /** Waits for an active retry of [ref] in [subscription]'s [partition] here, if any, before an external park writes. */
    internal suspend fun awaitRetry(subscription: String, partition: Int, ref: AggregateRef) {
        running?.workers?.get(subscription to partition)?.retrying(ref)?.let { runCatching { it.await() } }
    }

    /**
     * Resolves [name] to the registered subscription's name in this group: [name] itself when directly registered, or
     * the shared subscription that owns the member handler [name]; null when unknown.
     */
    internal fun subscriptionNameOf(name: String): String? = when {
        directory.containsKey(name) -> name
        else -> memberToSubscription[name]
    }

    override fun kindOf(context: String, subscription: String): FunctionKind? {
        val resolved = subscriptionNameOf(subscription) ?: return null
        return directory[resolved]?.takeIf { it.filter.context == context }?.kind
    }

    /** Whether [subscription]'s filter takes streams of [type]: its context, and its aggregates when it names any. */
    override fun covers(subscription: String, type: AggregateType): Boolean {
        val resolved = subscriptionNameOf(subscription) ?: return false
        val filter = directory[resolved]?.filter ?: return false
        return filter.context == type.context && (filter.aggregates.isEmpty() || type.name in filter.aggregates)
    }

    /** Whether [subscription] is past [stream] for good ([SubscriptionProgress.hasHandled]). */
    override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean =
        progressOf.hasHandled(subscription, stream)

    /** How far [subscription] has come over all [partitions] of its source ([SubscriptionProgress.progress]). */
    suspend fun progress(subscription: String, partitions: Int): Long? = progressOf.progress(subscription, partitions)

    /** The checkpoints saved in the group: of each subscription of its name that has read its stream. */
    internal suspend fun saved(): List<Checkpoint> = checkpoints.list(group)

    /** [GroupOrphans.orphans] of the group's [saved] checkpoints. */
    internal suspend fun orphans(saved: List<Checkpoint>, maxParked: Int): List<OrphanCheckpoints> =
        orphanCheckpoints.orphans(saved, maxParked)

    /** Where each subscription stands in each partition this runtime runs here ([SubscriptionProgress.positions]). */
    fun positions(): List<SubscriptionPosition> = progressOf.positions()

    /**
     * The partitions this runtime's subscriptions have paused on a systemic failure, each a
     * subscription in a partition this node runs; empty while the runtime is stopped.
     */
    override fun paused(): List<PausedPartition> = running?.workers?.values?.mapNotNull { it.paused }.orEmpty()

    /**
     * The partitions this runtime's subscriptions throttle on backpressure, each a subscription in a
     * partition this node runs; empty while the runtime is stopped.
     */
    fun throttled(): List<ThrottledPartition> = running?.workers?.values?.mapNotNull { it.throttled }.orEmpty()

    /**
     * The partitions where an attempt of this runtime's subscriptions has run its stalled-after or longer
     * ([SubscriptionOptions.stalledAfterOf]), each a subscription in a partition this node runs; empty while stopped.
     */
    fun stalled(now: Long = System.nanoTime()): List<StalledPartition> =
        running?.workers?.values?.let { stalls.of(it, now) }.orEmpty()

    /**
     * Where an operator's action on [subscription]'s [ref] runs: the worker where its parked entry's later entries are
     * ([EntrySource.partitionOf]), else its ref's; [Place.NotParked] for an aggregate not parked that the source places
     * only by its records (a state topic), which has nothing to act on; null when this runtime does not run that
     * partition here (now).
     */
    private suspend fun placeOf(subscription: String, ref: AggregateRef): Place? {
        val workers = running?.workers ?: return null
        val parked = directory[subscription]?.let { ledger.parked(it.id, ref) }
        val partition = parked?.let { source.partitionOf(it) } ?: source.partitionOf(ref) ?: return Place.NotParked
        return workers[subscription to partition]?.let(Place::Run)
    }

    /** Where [placeOf] says an operator's action runs. */
    private sealed interface Place {
        /** On [worker], which runs the aggregate's partition here. */
        class Run(val worker: SubscriptionWorker) : Place

        /** Nowhere: the aggregate is not parked, and its source places it only by its records. */
        data object NotParked : Place
    }

    /** [start]'s subscription's worker in [part], at its checkpoint: its first one saved already. */
    private fun worker(run: Running, part: PartitionRun, start: WorkerStart): SubscriptionWorker {
        val partition = part.partition
        val subscription = start.subscription
        return SubscriptionWorker(
            group = shown(),
            subscription = subscription,
            partition = partition,
            source = source,
            ledger = ledger,
            options = options,
            clock = clock,
            lanes = part.lanes,
            signals = signals,
            notifier = notifier,
            observer = observer,
            classification = classification,
            checkpoint = start.checkpoint,
            parked = start.parked,
            importedThrough = workerStarts.importedThroughOf(partition),
            fatals = fatals,
            saveSoon = { run.saveRequests.trySend(Unit) },
            leaderEpoch = start.leaderEpoch,
            marks = marks,
        ).also {
            part.workers += it
            run.workers[subscription.name to partition] = it
        }
    }
}

/**
 * Where [subscription] stands in [partition] of its source: every entry up to the sequence [watermark] is complete,
 * and [inFlight] entries above it are taken and not yet below it, the window its in-flight bound
 * ([SubscriptionOptions.maxInFlight]) limits.
 */
@InternalWowApi
data class SubscriptionPosition(val subscription: String, val partition: Int, val watermark: Long, val inFlight: Int)

private val logger = KotlinLogging.logger {}
