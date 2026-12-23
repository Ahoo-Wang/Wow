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

package me.ahoo.wow.runtime.source

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.ServiceMembership
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.PausedPartition
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionPauses
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.ThrottledPartition
import me.ahoo.wow.runtime.subscription.retryForever
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.withBoundedLock
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.transport.PartitionedSource
import java.time.Clock
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The [subscriptions] of one node that read another context's published [topic]: the
 * runtime of a log's subscriptions over the topic instead, so they keep the semantics of the log's (a shared tail per
 * partition, lanes per aggregate, a checkpoint per subscription and partition at the contiguous low watermark, parking
 * in the ledger), with no Kafka consumer group:
 *
 * - **Assignment**: the topic's partitions are leased in the lease group `(service, "topic:<topic>")`
 *   ([topicGroup]) and spread over the service's nodes by HRW, by the same [PartitionOwnership] as a context's
 *   log; the node reads the partitions it holds, each assigned to its consumer by hand.
 * - **Offsets**: each subscription's checkpoint per partition is in [checkpoints], in the lease group under the
 *   topic's incarnation ([TopicIncarnations.groupOf]): the offset to read next, saved once every record before it is
 *   done with. Nothing is committed to Kafka.
 * - **One reader per (node, topic)**: one [SubscriptionRuntime] reads each held partition once and fans its records
 *   out to every subscription of the topic.
 * - **Parking**: an aggregate parked by one of them is recorded in [ledger] with the offset of its record; retrying it
 *   re-scans that partition from there for the records keyed by the aggregate ([TopicEntries]); an entry whose offset
 *   the topic no longer retains is marked unrecoverable and can only be [skip]ped.
 * - **Delivery** is at least once: a handover or a restart hands over again what is past the saved
 *   checkpoint, and a subscription drops a copy of a version it remembers handling (`StateEventRecord.id`).
 *
 * [start] returns at once: the partitions are read once the topic has some, which it may not have yet when its
 * publisher has not started, and the lease group is joined then ([awaitStarted]). [stop] hands the held partitions
 * off, saving the checkpoints, and leaves the group.
 *
 * **Partitions added** while it reads: every [partitionRefreshInterval] it reads the topic's partitions
 * again, and when there are more, hands the held ones off, saving their checkpoints, saves a first checkpoint at the
 * beginning of each added partition for every subscription, where none is saved yet, and joins the group again over
 * all of them, so the new ones are read too, from their beginning, whatever each subscription's start says: a start
 * is what a subscription does with the history that existed when it first read the topic, and an added partition
 * holds only what was written since. A checkpoint another node saved there first, or moved on since, stays as it is
 * ([CheckpointStore.save] only moves one forward). A growth that no running node saw (every node was down while the
 * partitions were added) leaves no such checkpoint: the added partitions then start as each subscription's start
 * says. HRW gives each partition the same owner whatever their number, so the partitions held before are held again.
 * A topic's partitions are never fewer.
 */
@InternalWowApi
class TopicSubscriptions internal constructor(
    val service: String,
    val topic: String,
    val node: String,
    private val addressOf: () -> String,
    private val source: PartitionedSource,
    private val checkpoints: CheckpointStore,
    private val leases: LeaseStore,
    internal val ledger: FailureLedger,
    subscriptions: Collection<Subscription>,
    private val options: SubscriptionOptions,
    private val cluster: ClusterOptions,
    private val clock: Clock,
    private val context: CoroutineContext,
    private val signals: SignalSender,
    /**
     * How the topic's partitions are read, given the source of the incarnation joined, their number and that
     * incarnation: as published streams, or commands, or receipts.
     */
    private val entries: (PartitionedSource, Int, String?) -> EntrySource,
    /** Hears what the parked entries come to. */
    private val notifier: ParkedNotifier = ParkedNotifier.NONE,
    /**
     * How often the topic's partitions and incarnation are read again, for the partitions added and a topic created
     * again; never when infinite, so that such a topic is then joined only when the node starts again, its reads
     * refused until then. A host's is finite (`wow.kafka.topics.partition-refresh-interval`).
     */
    private val partitionRefreshInterval: Duration = Duration.INFINITE,
    /** Sees each message its subscriptions consume. */
    private val observer: Observer = Observer.NONE,
    /** How its subscriptions classify their handlers' failures. */
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
    /** The node's membership in its service on [leases], shared with its other lease groups. */
    private val membership: ServiceMembership? = null,
    /** The node's permits of partitions reading behind their head, shared by its runtimes; null for no bound. */
    private val catchUps: Semaphore? = null,
    /** The node's fatal errors: its runtime's lanes record theirs, and its scopes' handler records what escapes them. */
    private val fatals: NodeFatals = NodeFatals.NONE,
    /**
     * Whether the topic's partition count must be a valid Wow partition count ([Partitioner.isValidPartitions]): true
     * for published state streams so a peer reader never silently joins a topic auto-created by the broker at
     * `num.partitions`; false for receipts topics, which allow any partition count.
     */
    private val requireValidPartitions: Boolean = true,
    /** Measures partition ownership reconcile and fence durations; a test passes its virtual time (#8501). */
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : SubscriptionPauses {
    /**
     * The subscriptions of a topic of published state events, read as [TopicEntries]; the internal constructor takes
     * the entries of a topic of receipts or commands too, through a type it cannot expose.
     */
    constructor(
        service: String,
        topic: String,
        node: String,
        addressOf: () -> String,
        source: PartitionedSource,
        checkpoints: CheckpointStore,
        leases: LeaseStore,
        ledger: FailureLedger,
        subscriptions: Collection<Subscription>,
        options: SubscriptionOptions = SubscriptionOptions(),
        cluster: ClusterOptions = ClusterOptions(),
        clock: Clock = Clock.systemUTC(),
        context: CoroutineContext = Dispatchers.Default,
        signals: SignalSender = SignalSender.NONE,
        notifier: ParkedNotifier = ParkedNotifier.NONE,
        partitionRefreshInterval: Duration = Duration.INFINITE,
        observer: Observer = Observer.NONE,
        classification: FailureClassification = RuntimeFailures.DEFAULT,
        membership: ServiceMembership? = null,
        catchUps: Semaphore? = null,
        fatals: NodeFatals = NodeFatals.NONE,
        timeSource: TimeSource = TimeSource.Monotonic,
    ) : this(
        service,
        topic,
        node,
        addressOf,
        source,
        checkpoints,
        leases,
        ledger,
        subscriptions,
        options,
        cluster,
        clock,
        context,
        signals,
        { guarded, partitions, incarnation -> TopicEntries(topic, guarded, partitions, observer, incarnation) },
        notifier,
        partitionRefreshInterval,
        observer,
        classification,
        membership,
        catchUps,
        fatals,
        timeSource = timeSource,
    )

    /** The lease group of the topic's partitions: `(service, "topic:<topic>")`. */
    val group: LeaseGroup = topicGroup(service, topic)

    /** The topic's incarnations: each one's checkpoint group, and the guard of its reads. */
    private val incarnations = TopicIncarnations(
        topic,
        group,
        checkpoints,
        clock = clock,
        incarnationCacheTtl = if (partitionRefreshInterval.isFinite()) {
            minOf(partitionRefreshInterval, TopicIncarnations.DEFAULT_INCARNATION_CACHE_TTL)
        } else {
            TopicIncarnations.DEFAULT_INCARNATION_CACHE_TTL
        },
    )

    val subscriptions: List<Subscription> = subscriptions.toList()

    private val lifecycle = Mutex()
    private var scope: CoroutineScope? = null
    private var joining: Job? = null
    private var started = CompletableDeferred<Running>()

    /** The partitions' runtime and their ownership, once the topic's [partitions] and [incarnation] are known. */
    private class Running(
        val runtime: SubscriptionRuntime,
        val ownership: PartitionOwnership,
        val partitions: Int,
        val incarnation: String?,
    )

    @Volatile
    private var running: Running? = null

    @Volatile
    private var state: JoinState = JoinState.STOPPED

    /**
     * Where this node is in joining the topic's lease group, for a health model to report: a node
     * [JoinState.JOINING] for long does not read all its share. See [joinFailures] for why it waits.
     */
    val joinState: JoinState get() = state

    /**
     * The attempts to join that failed since the node last joined: to read the topic's partitions (none yet counts)
     * or to join its lease group; zero once it joined.
     */
    @Volatile
    var joinFailures: Int = 0
        private set

    /** Why the last attempt to join failed, while [joinFailures] is not zero. */
    @Volatile
    var lastJoinFailure: Exception? = null
        private set

    init {
        require(this.subscriptions.isNotEmpty()) { "Topic $topic has no subscription to read it." }
        this.subscriptions.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
            throw IllegalArgumentException("Topic $topic has two subscriptions named $it.")
        }
    }

    /** The runtime of the join begun last: it reads the partitions it has, before the join is done. */
    @Volatile
    private var begun: SubscriptionRuntime? = null

    /**
     * The runtime reading the partitions: once the group is joined, and before that as soon as it reads one, which is
     * then acted on here ([retry], [skip]) though the join still waits for another's lease (#10316).
     */
    val runtime: SubscriptionRuntime? get() = running?.runtime ?: begun?.takeIf { it.partitions.isNotEmpty() }

    /**
     * The group its subscriptions run in now, as their parked entries, notices, metrics and views carry it: the
     * checkpoint group of the incarnation its runtime reads
     * ([TopicIncarnations.groupOf]), which a join of another incarnation changes; the lease group's until it reads one.
     */
    internal val runtimeGroup: CheckpointGroup get() = runtime?.group ?: CheckpointGroup.of(group)

    /** The partitions of the topic its subscriptions have paused on a systemic failure here. */
    override fun paused(): List<PausedPartition> = runtime?.paused().orEmpty()

    /** The partitions of the topic its subscriptions throttle on backpressure here. */
    fun throttled(): List<ThrottledPartition> = runtime?.throttled().orEmpty()

    /** This node's ownership of the topic's partitions, once started. */
    val ownership: PartitionOwnership? get() = running?.ownership

    /**
     * Joins the lease group in the background, as soon as the topic has partitions: reads them (retrying while it has
     * none), then acquires this node's share and reads it, retrying until it joins: a join that fails,
     * the lease store unreachable say, is undone and tried again after [SubscriptionOptions.readRetry]'s backoff, and
     * [joinState] stays [JoinState.JOINING] meanwhile.
     */
    suspend fun start(): Unit = lifecycle.withLock {
        check(scope == null) { "The subscriptions of $topic on $node are already started." }
        check(!steppedOut) { "$node stepped out of the group of $topic after a fatal error." }
        val root = CoroutineScope(context + SupervisorJob() + fatals.contextOf(Component.OWNERSHIP, group.display))
        scope = root
        started = CompletableDeferred()
        joinFailures = 0
        state = JoinState.JOINING
        val deferred = started
        joining = root.launch {
            val partitions = readPartitions()
            val incarnation = readIncarnation()
            val run = join(partitions.size, incarnation, left = null, warnEarlier = true)
            deferred.complete(run)
            logger.info { "$node reads topic $topic (${partitions.size} partitions) for ${subscriptions.size} subscriptions." }
            if (partitionRefreshInterval.isFinite()) {
                launchLoop("partition refresh of $topic") { refresh() }
            }
        }
    }

    private suspend fun readPartitions(): List<Int> =
        retryForever(options.readRetry, { "read the partitions of $topic" }, ::joinFailed) {
            source.partitions(topic).also(::requirePartitions)
        }

    private suspend fun readIncarnation(): String? =
        retryForever(options.readRetry, { "read the incarnation of $topic" }, ::joinFailed) {
            source.incarnation(topic)
        }

    private fun requirePartitions(partitions: List<Int>) {
        check(partitions.isNotEmpty()) { "Topic $topic has no partitions yet." }
        check(partitions == partitions.indices.toList()) {
            "The partitions of $topic are not numbered from 0: $partitions."
        }
        if (requireValidPartitions && !Partitioner.isValidPartitions(partitions.size)) {
            throw InvalidTopicPartitionsException(topic, partitions.size)
        }
    }

    /**
     * Joins the lease group over [partitions] partitions of [incarnation] until it succeeds: each attempt that fails
     * has undone itself ([PartitionOwnership.start]), so the next one starts afresh.
     */
    private suspend fun join(
        partitions: Int,
        incarnation: String?,
        left: String? = null,
        warnEarlier: Boolean = false,
    ): Running {
        state = JoinState.JOINING
        // Before any subscription reads: checkpoints kept under no incarnation hold the join back until an operator
        // decides (#8064, #8086), the node's start having found none, or not been able to read them.
        retryForever(options.readRetry, { "join $topic over checkpoints of no incarnation" }, ::joinFailed) {
            incarnations.requireAdopted(incarnation, readers)
        }
        if (warnEarlier) {
            tellEarlier(incarnation, left)
        }
        val run = retryForever(
            options.readRetry,
            { "join ${group.display} over $partitions partitions" },
            ::joinFailed
        ) {
            joinOver(partitions, incarnation)
        }
        running = run
        joinFailures = 0
        lastJoinFailure = null
        state = JoinState.READING
        return run
    }

    private fun joinFailed(failure: Exception) {
        joinFailures++
        lastJoinFailure = failure
    }

    /**
     * Joins the lease group over [partitions] partitions, reading this node's share of them in [incarnation], whose
     * checkpoints are its own group's ([TopicIncarnations.groupOf]) and whose reads are guarded against another one.
     */
    private suspend fun joinOver(partitions: Int, incarnation: String?): Running {
        incarnations.record(incarnation)
        val earlierReaders = incarnations.earlierReaders(incarnation)
        val runtime = SubscriptionRuntime(
            incarnations.groupOf(incarnation),
            entries(incarnations.guarded(source, incarnation), partitions, incarnation),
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
            catchUps = catchUps,
            fatals = fatals,
            earlierReaders = earlierReaders,
        )
        val ownership = PartitionOwnership(
            group,
            node,
            addressOf,
            partitions,
            leases,
            cluster,
            runtime,
            context + fatals.contextOf(Component.OWNERSHIP, group.display),
            timeSource = timeSource,
            membership = membership,
            observer = observer,
        )
        begun = runtime
        ownership.start()
        if (steppedOut) {
            // Joined as the node stepped out: out again at once.
            ownership.stepOut(cluster.reconcileTimeout)
        }
        return Running(runtime, ownership, partitions, incarnation)
    }

    /**
     * Warns, once a join of [incarnation] is done, of the checkpoints its subscriptions keep under the topic's other
     * incarnations, which nothing reads any more ([TopicIncarnations.earlier]); [left] is the one they read until now.
     */
    private suspend fun tellEarlier(incarnation: String?, left: String?) {
        val report = try {
            incarnations.earlierReport(incarnation, left)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            logger.warn(failure) { "$node could not read the checkpoints of the earlier incarnations of $topic." }
            return
        }
        report?.let { logger.warn { it } }
    }

    /**
     * One round of the partitions' refresh: reads the topic's partitions and its incarnation after
     * [partitionRefreshInterval], and joins again when there are more partitions or another incarnation: the held
     * partitions are handed off with their checkpoints saved, then the group joined over all of them, retrying as
     * [start] does until it succeeds. More partitions of the same incarnation give each subscription a first checkpoint
     * at the beginning of each added partition ([startAddedAtBeginning]); another incarnation is joined with no
     * checkpoint of its own yet, so each subscription starts in it as its start says, and the one left is told of
     * ([tellEarlier]). Until the round, the reads of the incarnation left are refused ([TopicIncarnations.guarded]).
     */
    @Suppress("TooGenericExceptionCaught") // A refresh that fails is tried again at the next one.
    private suspend fun refresh() {
        delay(partitionRefreshInterval)
        val current = checkNotNull(running)
        val (count, incarnation) = try {
            source.partitions(topic).size to source.incarnation(topic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(
                failure
            ) {
                "$node failed to read the partitions or the incarnation of $topic; it tries again in " +
                    "$partitionRefreshInterval."
            }
            return
        }
        val recreated = incarnation != current.incarnation
        if (recreated && count == 0) {
            // Created again, and no partition yet: joined at the next round.
            return
        }
        if (recreated || count > current.partitions) {
            // Not cancelled half-way: the held partitions are handed off with their checkpoints saved.
            state = JoinState.JOINING
            withContext(NonCancellable) {
                current.ownership.stop()
                running = null
            }
            val (nextCount, nextIncarnation) = if (!requireValidPartitions || Partitioner.isValidPartitions(count)) {
                count to incarnation
            } else {
                readPartitions().size to readIncarnation()
            }
            if (nextIncarnation != current.incarnation) {
                join(nextCount, nextIncarnation, left = current.incarnation, warnEarlier = true)
            } else {
                startAddedAtBeginning(current.partitions until nextCount, nextIncarnation)
                join(nextCount, nextIncarnation)
                logger.info { "$node reads topic $topic over $nextCount partitions, ${current.partitions} before." }
            }
        }
    }

    /**
     * Saves, for every subscription, a first checkpoint at the beginning of each of the [added] partitions where it
     * has none: whichever node then starts one reads it from its beginning, whatever the subscription's start, since it
     * holds nothing of the history the start was about. A checkpoint saved there already, by a node that saw the growth
     * first and read on, is not moved back ([CheckpointStore.save]). Retried until it is stored, as a join is.
     */
    private suspend fun startAddedAtBeginning(added: IntRange, incarnation: String?) {
        val first = subscriptions.flatMap { subscription -> added.map { Checkpoint.of(subscription.name, it, 0L) } }
        retryForever(
            options.readRetry,
            { "save the first checkpoints of the partitions added to $topic" },
            ::joinFailed,
        ) {
            checkpoints.saveAll(incarnations.groupOf(incarnation), first)
        }
    }

    /**
     * At the node's start, before any handler of any subscription runs: the refusal of the topic's checkpoints kept
     * under no incarnation while none is kept under any of its incarnations ([TopicIncarnations.unadoptedAtStart]), its
     * subscriptions' alone ([readers]); null when there is none, and when the topic's incarnation or checkpoints cannot
     * be read now, which its join judges then ([join]).
     */
    internal suspend fun unadoptedAtStart(): UnadoptedCheckpointsException? =
        incarnations.unadoptedAtStart(readers) { source.incarnation(topic) }

    /** The topic's subscriptions on this node, whose checkpoints alone refuse its join ([join]). */
    private val readers: Set<String> get() = subscriptions.mapTo(mutableSetOf()) { it.name }

    /** Waits until the topic's partitions are known and the lease group joined. */
    suspend fun awaitStarted() {
        started.await()
    }

    /**
     * Leaves the group for good after the node's fatal error ([PartitionOwnership.stepOut]): joins no more, and hands off
     * what it holds within [bound], renewing no lease from then on. [stop] ends the rest.
     */
    internal suspend fun stepOut(bound: Duration) {
        steppedOut = true
        lifecycle.withBoundedLock(bound) {
            withTimeoutOrNull(bound) { joining?.cancelAndJoin() }
            running?.ownership?.stepOut(bound)
        }
    }

    /** Whether the node stepped out of the topic's group for good ([stepOut]): it joins it no more. */
    @Volatile
    private var steppedOut = false

    /** Hands off the partitions held, saving every checkpoint, and leaves the group; stopping twice does nothing. */
    suspend fun stop(): Unit = lifecycle.withLock {
        val root = scope ?: return@withLock
        try {
            joining?.cancelAndJoin()
            running?.ownership?.stop()
        } finally {
            state = JoinState.STOPPED
            running = null
            joining = null
            scope = null
            root.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    /**
     * Handles [subscription]'s parked aggregate [ref] again by re-scanning its partition from the offset parked
     * ([SubscriptionRuntime.retry]): [RetryOutcome.NOT_HERE] when this node does not read its partition now.
     */
    suspend fun retry(subscription: String, ref: AggregateRef, failedAt: Long? = null): RetryOutcome =
        runtime?.retry(subscription, ref, failedAt) ?: RetryOutcome.NOT_HERE

    /**
     * Resolves [subscription]'s parked aggregate [ref] without handling what was skipped ([SubscriptionRuntime.skip]):
     * false when this node does not read its partition now, whose owner skips it on a request.
     */
    suspend fun skip(subscription: String, ref: AggregateRef, failedAt: Long? = null): Boolean {
        requireNotNull(subscriptions.firstOrNull { it.name == subscription }) {
            "No subscription $subscription reads $topic."
        }
        return runtime?.skip(subscription, ref, failedAt) ?: false
    }

    override fun toString(): String = "TopicSubscriptions($topic, ${subscriptions.map { it.name }})"

    /** Where a node is in joining a topic's lease group ([joinState]). */
    @InternalWowApi
    enum class JoinState {
        /** Not started, or stopped. */
        STOPPED,

        /**
         * Started, but not reading its whole share of the topic: waiting for its partitions, retrying a join that
         * failed, joining over the leases of its share, or joining again over partitions added.
         */
        JOINING,

        /** Joined: reading this node's share of the topic's partitions. */
        READING,
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

/**
 * Refusal to join [topic] when its partition count ([partitions]) is not a valid Wow partition count
 * ([Partitioner.isValidPartitions]): most likely auto-created by the broker at `num.partitions`.
 */
internal class InvalidTopicPartitionsException(val topic: String, val partitions: Int) : IllegalStateException(
    "Topic $topic has $partitions partitions, which is not a valid Wow partition count " +
        "(a power of two dividing ${Partitioner.SLOTS}): probably created by the broker's topic auto-creation " +
        "(auto.create.topics.enable / num.partitions). Alter or recreate the topic with a valid Wow partition count.",
)
