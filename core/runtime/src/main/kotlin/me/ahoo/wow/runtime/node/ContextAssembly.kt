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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.StateCache
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LruStateCache
import me.ahoo.wow.runtime.access.AccessCapabilities
import me.ahoo.wow.runtime.access.AccessStamping
import me.ahoo.wow.runtime.access.AccessWalking
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.ForwardEndpoint
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.ServiceMembership
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.cluster.shownLogGroup
import me.ahoo.wow.runtime.command.IntakeIncarnation
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.log.LogGroupRouter
import me.ahoo.wow.runtime.log.PartitionAppendQueue
import me.ahoo.wow.runtime.reservation.ReservationRouter
import me.ahoo.wow.runtime.reservation.ReservationSubscription
import me.ahoo.wow.runtime.schedule.PartitionJobs
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.snapshot.SnapshotAssembly
import me.ahoo.wow.runtime.snapshot.SnapshotHops
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.runtime.snapshot.SnapshotRefreshes
import me.ahoo.wow.runtime.snapshot.SnapshotSubscription
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.LogGroupDirectory
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.timer.ContextCommandTypes
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.timer.DetailedTimerFirer
import me.ahoo.wow.runtime.timer.TimerFireResult
import me.ahoo.wow.runtime.timer.TimerFirer
import me.ahoo.wow.runtime.timer.TimerRunner
import me.ahoo.wow.runtime.timer.TimersSubscription
import me.ahoo.wow.runtime.wait.AcceptedCommands
import me.ahoo.wow.runtime.wait.ReceiptHops
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.ImportCutover
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work.ACCESS_WALK as WALK
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work.SNAPSHOT_REWRITE as REWRITE

/**
 * Wires one bounded context of a [ServiceNode] from its [ContextBackends]: a [PartitionAppendQueue] over the context's
 * log groups (configured by [ServiceNodeOptions.appendQueue]) → a [Kernel] with its state cache, snapshot and
 * reservation stores → an [Executor] recording the shared states the context's state consumers share; the built-in
 * [SnapshotSubscription] (for the aggregates whose Manifest enables snapshots) and [ReservationSubscription], in a
 * [SubscriptionRuntime] per log group; a [PartitionOwnership] of the lease group `(service, context)`; with a timer
 * store, the built-in [TimersSubscription] and a [TimerRunner] driven by that ownership; the runtime of the context's
 * command topic when it takes commands from it. [Parts.complete] then adds what needs the node's router: the
 * [WaitCoordinator] and the [ForwardEndpoint].
 */
internal class ContextAssembly(private val wiring: NodeWiring) {
    private val service = wiring.service
    private val node = wiring.node
    private val clock = wiring.clock
    private val address: String get() = wiring.address()
    private val options = wiring.options
    private val admission = wiring.admission
    private val observer = wiring.observer
    private val channel = wiring.channel
    private val contracts = wiring.contracts
    private val topics = wiring.topics
    private val registry = wiring.registry
    private val waits = wiring.waits
    private val signals = wiring.signals
    private val origin = wiring.origin
    private val sender = wiring.sender
    private val caller = wiring.caller
    private val queries = wiring.queries
    private val peerEvents = wiring.peerEvents
    private val notifiers = wiring.notifiers
    private val classification = wiring.classification
    private val inFlight = wiring.inFlight
    private val timerLoop = wiring.timerLoop
    private val stateCacheCapacity = wiring.stateCacheCapacity
    private val stateCacheBytes = wiring.stateCacheBytes
    private val committedHandlers = wiring.committedHandlers
    private val fatals = wiring.fatals

    private fun membershipOf(leases: LeaseStore): ServiceMembership = wiring.membershipOf(leases)

    private fun takesCommands(context: String): Boolean = wiring.takesCommands(context)

    /**
     * The runtime of [context]'s command topic when the node takes commands from topics ([SourceTopics.intake]) or
     * publishes its ledger: in its log's lease [group] and stores, shown in a group of its own ([IntakeIncarnation]).
     */
    private fun intakeOf(context: String, group: LeaseGroup, backends: ContextBackends): SubscriptionRuntime? =
        topics?.takeIf { takesCommands(context) || options.ledger != null }?.let {
            val incarnation = IntakeIncarnation(it.source, it.commandsOf(context), group, backends.checkpoints)
            SubscriptionRuntime(
                CheckpointGroup.of(group),
                incarnation.entries(backends.log.partitions, observer),
                incarnation.checkpoints,
                backends.ledger,
                options = options.subscription,
                signals = signals,
                notifier = notifiers,
                observer = observer,
                classification = classification,
                clock = clock,
                tellsOrphans = false, // The log group's runtime has the group's name and tells its orphans.
                shown = { incarnation.shown },
                catchUps = wiring.topicCatchUps,
                startSearches = wiring.startSearches,
                fatals = fatals,
                onResolved = wiring.onResolved,
            ).also { runtime -> incarnation.reads = { runtime.subscriptionIds.isNotEmpty() } }
        }

    /**
     * The state cache of [context]'s kernel, of [stateCacheCapacity] states or [stateCacheBytes] of them weighed by the
     * sizes [codec] measures, each eviction observed.
     */
    private fun stateCacheOf(context: String, codec: EventCodec): StateCache {
        val evicted = { observer.observed(ObservedEvent.StateCache(context, ObservedEvent.StateCache.Outcome.EVICTED)) }
        return when (val capacity = stateCacheCapacity) {
            null -> LruStateCache(
                maxBytes = checkNotNull(stateCacheBytes),
                evicted = evicted,
                weigh = codec.sizes::bytesOf,
            )
            0 -> StateCache.None
            else -> LruStateCache(capacity = capacity, evicted = evicted)
        }
    }

    fun assemble(
        context: String,
        models: List<AggregateModel<*>>,
        backends: ContextBackends,
        codec: EventCodec,
        application: SubscriptionFactory,
        jobs: List<ScheduleJob>?,
        nodeModels: Collection<AggregateModel<*>> = models,
    ): Parts {
        val states = stateCacheOf(context, codec)
        // Each group's own commits reach its tails in memory; its sequences are its own.
        val parts = logGroupsOf(context, models, backends)
        val groups = parts.map { it.withLog(wiring.handoffOf(context, it.log, states)) }
        val routed = routedLog(groups)
        val log = PartitionAppendQueue(
            routed,
            options.appendQueue,
            wiring.contextOf(Component.APPEND_QUEUE, context),
            capacity = options.executor.maxInFlight,
        )
        val names = ContextCommandTypes(models, contracts, nodeModels)
        val reserved = reservationsOf(backends, groups)
        val group = LeaseGroup.of(service, context)
        val ttl = minOf(options.snapshots.memberTtl, options.access.memberTtl)
        val tags = wiring.nodeSnapshots.writerTags(models, backends.snapshots)
        val membership = ModelMembership(group, node, models, backends.leases, ttl, { address }, extra = tags)
        val accessEpochs = ClaimEpochs<AggregateType> { membership.held }
        val snapshotEpochs = ClaimEpochs<Pair<String, AggregateType>> { membership.held }
        val refreshes = SnapshotRefreshes(context)
        val kernel = kernelOf(log, backends, reserved, codec, names, states, refreshes, accessEpochs::get)
        val snaps = wiring.nodeSnapshots.assembly(
            context, models, backends, kernel, routed, codec, refreshes, snapshotEpochs, membership::held, observer,
        )
        val readers = stateReaders(context, models, snaps.readers, application)
        val views = SharedStates(codec, readers, options.sharedStates, gate = wiring.replayGate, observer = observer)
        val snapshots = snaps.subscriptions(views, options.snapshots, options.sharedStates.capacity)
        val keys = reserved?.let { ReservationSubscription(context, KeyReservations(it, log, clock::millis), observer) }
        val firing = LateFirer()
        val progress = progressOf(group, groups)
        val ledgers = parts.flatMap { p -> p.types.map { it to SkipLedger(p.ledger, p.log.partitions) } }.toMap()
        val maintenance = maintenanceOf(snaps, group, backends, progress, ledgers, membership)
        val walk = skipsOf(context, WALK, ledgers)
        val stamping = stampingOf(context, models, kernel, parts, progress, backends, walk, membership, accessEpochs)
        membership.onReenter {
            accessEpochs.clear()
            snapshotEpochs.clear()
            maintenance?.bumpForeign(throwOnFailure = true)
            stamping.walking?.bumpForeign(throwOnFailure = true)
        }
        val builtIns = snapshots.map { it.subscription } + stamping.subscription +
            listOfNotNull(maintenance?.rebuildSubscription, keys?.subscription)
        val logGroups = groups.mapIndexed { index, part ->
            val shown = shownLogGroup(group, part.store, default = index == 0)
            logGroupOf(context, group, shown, part, builtIns, timersOf(context, part, firing))
        }
        val intake = intakeOf(context, group, backends)
        val partitionJobs = jobsOf(context, models, backends.log.partitions, jobs)
        return Parts(
            context, models, group, log, kernel, executorOf(kernel, views), snapshots, maintenance, keys,
            logGroups.first().subscriptions, ownershipOf(group, backends, logGroups, intake, states, partitionJobs),
            backends, codec, views, intake, logGroups.first().timers, firing, logGroups, names, stamping.walking,
            partitionJobs, AcceptedCommands(context, ledgers::get, classification, clock), membership, accessEpochs,
        )
    }

    private fun skipsOf(
        context: String,
        work: Work,
        ledgers: Map<AggregateType, SkipLedger>,
        subscriptionName: String = MaintenanceSkips.subscriptionOf(work),
    ): MaintenanceSkips =
        MaintenanceSkips(context, work, ledgers::get, classification, observer, clock, subscriptionName)

    /** The bringing-in-line of [context]'s [jobs] as the node acquires their partitions; none without such a job. */
    private fun jobsOf(context: String, models: List<AggregateModel<*>>, partitions: Int, jobs: List<ScheduleJob>?) =
        jobs?.let {
            val coroutines = wiring.contextOf(Component.TIMER, "jobs:$context")
            PartitionJobs.of(node, context, it, models, options, partitions, admission.ids.global, coroutines)
        }

    /** The context's executor over [kernel], its commands reading the shared states of [views]. */
    private fun executorOf(kernel: Kernel, views: SharedStates): Executor = Executor(
        kernel,
        options.executor.laneCapacity,
        options.executor.maxBatch,
        views.forExecutor(),
        inFlight,
        clock = clock,
        fatals = fatals,
        decideTimeout = options.executor::decideTimeoutOf,
    )

    /** The context's snapshot maintenance in its lease [group], when it keeps snapshots, parking per store. */
    private fun maintenanceOf(
        snaps: SnapshotAssembly,
        group: LeaseGroup,
        backends: ContextBackends,
        progress: List<LogProgress>,
        ledgers: Map<AggregateType, SkipLedger>,
        membership: ModelMembership,
    ): SnapshotMaintenance? = snaps.maintenance(
        group,
        node,
        backends.leases,
        progress,
        options.snapshots,
        { address },
        { subscriptionName -> skipsOf(group.name, REWRITE, ledgers, subscriptionName) },
        membership,
    )

    /**
     * The built-in subscription `wow.access` of [context] and the context's access walks, in [progress]'s lease group:
     * each type's history is stamped and walked on its log group's own log ([parts], before the hand-over wraps it),
     * when that log keeps stamps and walks; the walks wait for [progress]'s writer checkpoints, read under the replay
     * gate, give way to write pressure, and park failures with [skips].
     */
    private fun stampingOf(
        context: String,
        models: List<AggregateModel<*>>,
        kernel: Kernel,
        parts: List<GroupParts>,
        progress: List<LogProgress>,
        backends: ContextBackends,
        skips: MaintenanceSkips,
        membership: ModelMembership,
        accessEpochs: ClaimEpochs<AggregateType>,
    ): AccessStamping {
        val declaring = models.filter { it.accessAttributes.isNotEmpty() }.mapTo(HashSet()) { it.type }
        val declared = parts.flatMap { p ->
            p.types.filter { it in declaring }.map { AccessCapabilities.Declared(it, p.store, p.log) }
        }
        AccessCapabilities.requireDeclared(declared)
        val logs = parts.flatMap { part -> part.types.map { it to part.log } }.toMap()
        val progressByType = parts.zip(progress).flatMap { (part, p) -> part.types.map { it to p } }.toMap()
        val walking = AccessWalking(
            context, progress.first().group, node, models, kernel, logs::get, backends.leases, options.access,
            { address }, observer, wiring.replayGate, skips = skips, progressOf = progressByType::get,
            membership = membership, epochs = accessEpochs, ownsMembership = false,
        )
        walking.serve() // Before any lifecycle starts, so a store created from now on records its walk.
        return AccessStamping(
            context,
            models,
            kernel,
            { logs[it]?.accessWalks },
            options.access,
            walking,
            observer,
            epochs = accessEpochs,
        )
    }

    /**
     * This node's share of the partitions of [group], whose log groups [logGroups] read them, the first the context's
     * own, with its command [intake]; [states] drops the states of each partition that changes hands.
     */
    private fun ownershipOf(
        group: LeaseGroup,
        backends: ContextBackends,
        logGroups: List<LogGroupNode>,
        intake: SubscriptionRuntime?,
        states: StateCache,
        jobs: PartitionJobs?,
    ): PartitionOwnership {
        // Read once, as the ownership's own count is: the hook runs on every hand-off.
        val partitions = backends.log.partitions
        return PartitionOwnership(
            group,
            node,
            { this.address },
            partitions,
            backends.leases,
            options.cluster,
            logGroups.first().subscriptions,
            wiring.contextOf(Component.OWNERSHIP, group.display),
            timeSource = wiring.timeSource,
            // Connected ahead of the first forward, so its timeout is not spent opening a connection.
            peers = { peer -> if (options.routing == Routing.PARTITIONED) channel.connect(peer.address) },
            intake = intake,
            timers = logGroups.mapNotNull { it.timers?.runner } + listOfNotNull(jobs),
            groups = logGroups.drop(1).map { it.subscriptions },
            partitionChanged = { partition -> states.invalidate(partition, partitions) },
            // Each log group's log gave the partition's owner sequences of its own.
            drained = { partition -> logGroups.forEach { it.log.handedOff(partition) } },
            membership = membershipOf(backends.leases),
            observer = observer,
        )
    }

    /**
     * A log group [part] of [context] on this node, [shown] to operators under a name of its own: the runtime of its
     * subscriptions in [group], the [builtIns] and its [timers]' `timers` subscription among them, over its log,
     * checkpoints and ledger, which also hold the cut-over of a migrated context's imported history ([ImportCutover]).
     */
    private fun logGroupOf(
        context: String,
        group: LeaseGroup,
        shown: CheckpointGroup,
        part: GroupParts,
        builtIns: List<Subscription>,
        timers: ContextTimers?,
    ): LogGroupNode {
        val runtime = SubscriptionRuntime(
            CheckpointGroup.of(group),
            part.log,
            part.checkpoints,
            part.ledger,
            builtIns + listOfNotNull(timers?.subscription?.subscription),
            options.subscription,
            signals = signals,
            notifier = notifiers,
            observer = observer,
            classification = classification,
            clock = clock,
            cutover = CheckpointGroup.of(ImportCutover.groupOf(context)),
            catchUps = wiring.logCatchUps,
            startSearches = wiring.startSearches,
            fatals = fatals,
            covering = part.covering,
            shown = shown,
            onResolved = wiring.onResolved,
        )
        return LogGroupNode(part.store, part.types, part.log, runtime, timers)
    }

    /**
     * The log groups of [context]: its default one, of every aggregate type of [models] no other group
     * names, then each of [backends]' other groups, whose types must be the context's.
     */
    private fun logGroupsOf(
        context: String,
        models: List<AggregateModel<*>>,
        backends: ContextBackends,
    ): List<GroupParts> {
        val types = models.mapTo(LinkedHashSet()) { it.type }
        backends.groups.forEach { group ->
            val foreign = group.types - types
            require(foreign.isEmpty()) {
                "The log group ${group.store} of context $context holds $foreign, which are not its aggregate types $types."
            }
        }
        val grouped = backends.groups.flatMapTo(HashSet()) { it.types }
        val default = GroupParts(
            backends.store,
            types - grouped,
            backends.log,
            backends.checkpoints,
            backends.ledger,
            backends.timers,
            backends.reservations,
            backends.covering,
        )
        return listOf(default) + backends.groups.map {
            GroupParts(it.store, it.types, it.log, it.checkpoints, it.ledger, it.timers, it.reservations)
        }
    }

    /**
     * The context's reservations, each aggregate type's in its log group's store; a group without one
     * uses the default group's.
     */
    private fun reservationsOf(backends: ContextBackends, groups: List<GroupParts>): ReservationStore? =
        ReservationRouter.of(
            backends.reservations,
            groups.drop(1).flatMap { group ->
                group.reservations?.let { store -> group.types.map { it to store } }.orEmpty()
            }.toMap(),
        )

    /** The context's log, each aggregate type's streams read from its log group's. */
    private fun routedLog(groups: List<GroupParts>): EventLog = LogGroupRouter.of(
        groups.first().log,
        groups.drop(1).flatMap { group -> group.types.map { it to group.log } }.toMap(),
    )

    /**
     * Where the subscriptions of each of [groups] keep their checkpoints: under the context's [group] alone, each in its
     * own store. A store's name, and which one is the default, are configuration, so neither is in the key (#11118).
     */
    private fun progressOf(group: LeaseGroup, groups: List<GroupParts>): List<LogProgress> =
        groups.map { LogProgress(group, it.log, it.checkpoints, it.ledger) }

    /** The kernel of a context over its [log], with its state cache, snapshot and reservation stores and [refreshes]. */
    private fun kernelOf(
        log: PartitionAppendQueue,
        backends: ContextBackends,
        reservations: ReservationStore?,
        codec: EventCodec,
        names: CommandTypes,
        states: StateCache,
        refreshes: SnapshotRefreshes,
        accessEpochs: (AggregateType) -> Int,
    ) =
        Kernel(
            log,
            codec = codec,
            clock = clock::millis, // The node's one clock: a hold expires by it, as a timer and a lease do.
            reservations = reservations,
            states = states,
            snapshots = backends.snapshotLoads,
            commandTypes = names,
            ids = admission.ids,
            observer = observer,
            options = KernelOptions(
                recentRequests = options.stateCache.recentRequests,
                maxEarlyWait = options.timers.maxEarlyWait,
                snapshotLoadTimeout = options.snapshots.loadTimeout,
                logReadTimeout = options.logReadTimeout,
            ),
            snapshotTailReaders = backends.snapshotTails::of,
            policies = admission.policies,
            discarded = refreshes.discarded(observer, backends.snapshots),
            accessEpochs = accessEpochs,
        )

    /** The scheduled commands of one log group of [context]: its `timers` subscription and [TimerRunner]. */
    private fun timersOf(context: String, group: GroupParts, firer: TimerFirer): ContextTimers? =
        group.timers?.let { store ->
            val runner = TimerRunner(context, store, group.ledger, firer, timerLoop, classification)
            val sub = TimersSubscription(context, store, group.log.partitions, runner::cancelled, runner::offer)
            ContextTimers(sub, runner)
        }

    /**
     * The state consumers of [context]: the subscription of each snapshot target, of the types it
     * keeps ([snapshots]), and the readers the [application]'s subscriptions name.
     */
    private fun stateReaders(
        context: String,
        models: List<AggregateModel<*>>,
        snapshots: Map<String, Set<AggregateType>>,
        application: SubscriptionFactory,
    ): Map<String, Set<AggregateType>> {
        val readers = LinkedHashMap<String, Set<AggregateType>>(snapshots)
        application.stateReaders(context, models).forEach { (reader, types) ->
            readers.merge(reader, types) { left, right -> left + right }
        }
        return readers
    }

    /** A context's parts before the node's router exists. */
    inner class Parts(
        val context: String,
        val models: List<AggregateModel<*>>,
        val group: LeaseGroup,
        val log: PartitionAppendQueue,
        val kernel: Kernel,
        val executor: Executor,
        val snapshots: List<SnapshotSubscription>,
        val maintenance: SnapshotMaintenance?,
        val reservations: ReservationSubscription?,
        val subscriptions: SubscriptionRuntime,
        val ownership: PartitionOwnership,
        val backends: ContextBackends,
        val codec: EventCodec,
        val views: SharedStates,
        val intake: SubscriptionRuntime?,
        val timers: ContextTimers?,
        val firing: LateFirer,
        val logGroups: List<LogGroupNode>,
        val commandTypes: CommandTypes,
        val accessWalking: AccessWalking?,
        val jobs: PartitionJobs?,
        val accepted: AcceptedCommands,
        val modelMembership: ModelMembership,
        val accessEpochs: ClaimEpochs<AggregateType>,
    ) {
        fun complete(router: CommandRouter): ContextNode {
            val runtimes = logGroups.drop(1).flatMap { group -> group.types.map { it to group.subscriptions } }.toMap()
            val runtime = if (runtimes.isEmpty()) subscriptions else LogGroupDirectory(subscriptions, runtimes)
            val snapshotHops = maintenance?.let { SnapshotHops(runtime, context, it.targets, it.types) } ?: runtime
            val directory = contracts.over(ReceiptHops(snapshotHops, context, committedHandlers(context)), context)
            val coordinator = WaitCoordinator(
                executor,
                waits,
                directory,
                signals,
                origin,
                options.wait,
                waitIds = admission.ids.global::next,
                router = router,
                executionContext = wiring.contextOf(Component.EXECUTOR, context),
                topicRouter = topicRouterOf(context, backends),
                observer = observer,
                clock = clock,
                deadlines = wiring.deadlines, accepted = accepted,
            )
            val endpoint = ForwardEndpoint(coordinator, models, listOf(ownership), clock, observer = observer)
            return ContextNode(
                context, models, group, log, kernel, executor,
                snapshots.firstOrNull { it.name == SystemSubscriptions.SNAPSHOT } ?: snapshots.firstOrNull(),
                reservations, subscriptions, ownership, coordinator, endpoint, backends, codec, views, intake, sender,
                timers, admission.ids, logGroups, commandTypes, snapshots, maintenance, caller, registry.contexts,
                queries, peerEvents, admission.validators, accessWalking, admission.tenants,
                admission.authorizer ?: CommandAuthorizer.ALLOW_ALL,
                admission.platformRoles, admission.policies, options.logReadTimeout, accepted,
                modelMembership, accessEpochs, wiring.sinkHeap,
            ).also {
                firing.firer = ContextTimerFirer(models, coordinator, it.admission, sender, observer)
                jobs?.forward = { model, command -> coordinator.forward(model, command, null) }
            }
        }
    }

    /** The topic router of [context]'s types in [ServiceNodeOptions.topicRouted], if any. */
    private fun topicRouterOf(context: String, backends: ContextBackends): TopicRouter? {
        val types = options.topicRouted.filterTo(LinkedHashSet()) { it.context == context }
        if (types.isEmpty()) {
            return null
        }
        val transport = checkNotNull(topics)
        return TopicRouter(
            types,
            transport.commandsOf(context),
            backends.log.partitions,
            checkNotNull(transport.producer)
        )
    }

    /** The context's timer firer, known once its coordinator is: the runner is built before it. */
    internal class LateFirer : DetailedTimerFirer {
        @Volatile
        lateinit var firer: DetailedTimerFirer

        override suspend fun fire(timer: Timer): String = firer.fire(timer)

        override suspend fun fireDetailed(timer: Timer, effectiveNow: Long?, realNow: Long): TimerFireResult =
            firer.fireDetailed(timer, effectiveNow, realNow)
    }
}

/** The shared states an executor records commits in: none when no reader of the context reads any aggregate type. */
private fun SharedStates.forExecutor(): SharedStates? = takeIf { it.types.isNotEmpty() }
