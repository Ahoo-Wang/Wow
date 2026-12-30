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

import kotlinx.coroutines.Job
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ContextQueries
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.access.AccessCapabilities
import me.ahoo.wow.runtime.access.EventsSources
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.cluster.ClusterChannel
import me.ahoo.wow.runtime.cluster.ClusterChannelHandler
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.NodeAddress
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.health.StoreActivity
import me.ahoo.wow.runtime.health.StoreWritePressure
import me.ahoo.wow.runtime.ledger.LedgerPublisher
import me.ahoo.wow.runtime.manifest.ManifestCheck
import me.ahoo.wow.runtime.snapshot.SnapshotMaintenance
import me.ahoo.wow.runtime.snapshot.SnapshotStatus
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.ParkedNotifier
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.timer.TimerLoop
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.WaitDeadlines
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.call.CommandCaller
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.WowVersion
import java.time.Clock
import kotlin.time.TimeSource

/**
 * One node of a service, assembled without a host: what a host (Spring Boot, a test, a
 * sample) wires to its ports.
 *
 * **Per bounded context** of the [models] ([contexts]): its log, kernel, executor, built-in subscriptions, lease
 * group ownership, wait coordinator and forward endpoint, which [ContextAssembly] wires.
 *
 * **Per node**: the [waits] registered here, the [signals] sender (a signal to this node goes straight to [waits],
 * one to another node through the host's remote sender), the [router] over every context's lease group, the
 * [gateway] that admits commands, the [registry] of models, the [forwardHandler] that hands a forwarded command
 * to its context's endpoint, and the [parked] entries of every subscription as an operator acts on them; each runtime
 * retries the entries of the partitions it runs over the long horizon and tells the [parkedNotifier] when one parks or
 * spends its retries.
 *
 * **Per topic** read for the subscriptions of other contexts' published streams, and for the receipts of its
 * sagas' commands: one [TopicSubscriptions] each, which [TopicAssembly] builds; a node with such subscriptions and no
 * [topics] is not built.
 *
 * **Commands across contexts**, when [topics] has a producer: a saga's command to an
 * aggregate of another context is sent to that context's command topic ([ContextNode.sender]); the receipts of those
 * rejected, and of those committed that the saga asked about, come back on the saga's context's receipts topic, read
 * in the lease group of that topic for the contexts whose sagas have `@OnRejected` or `@OnCommitted` handlers
 * ([SubscriptionFactory.receipts]). With [SourceTopics.intake], each context
 * executes the commands of its own command topic ([ContextNode.intake], [CommandIntake]), driven by its
 * [PartitionOwnership]: the owner of a log partition reads the same partition of the topic, and [start] fails unless
 * the topic has as many partitions as the log.
 *
 * **The failure ledger across services**: with [ServiceNodeOptions.ledger], the node publishes the
 * entries whose partitions it runs to the ops context ([ledgerPublisher]), from [start] until [stop] hands off; each
 * intake runs the ledger's system commands the ops context sends back on the node's [parked] entries.
 *
 * **The topic router**: the commands admitted for the aggregate types of
 * [ServiceNodeOptions.topicRouted] are written to their context's command topic ([TopicRouter]) and executed by the
 * owner of their log partition through the context's intake, which every such context runs; the node is not built
 * when it does not serve one of those types, or has no producer in [topics].
 *
 * **Topics**: [start] first validates or creates the topics the node's contexts own
 * ([topicRequirements]) as [SourceTopics.ddl] says, and fails when one is not as they need it.
 *
 * **Startup checks**: the [manifest] (normally [me.ahoo.wow.runtime.manifest.ManifestLoader]'s) names this
 * [service], and it and the [models] agree ([ManifestCheck]); otherwise the node is not built. Nor is it built
 * without a producer in [topics] when a saga of the [manifest] derives, schedules or handles the rejections of
 * commands of a context the node does not serve ([ContractDirectory.commandsOutside]), nor when a saga calls a context
 * the node serves, or one its [caller] does not reach ([ContractDirectory.contextsCalled]). The
 * [contracts] are
 * those of this [manifest] and its peers, checked when they were built; each context's waits name
 * subscriptions through them, so a chain may name one of another context.
 *
 * **Internal address**: the [address] the other nodes reach this node at, given when the node is built, or learned
 * with [bind] once the host's internal port is bound (a port the system chose, such as `0`), before [start].
 *
 * **Lifecycle** ([state]): [start] joins every context's lease group and the node is then [isReady]; [stop] hands
 * off, waits for the waits, closes the gateway, lets the executions end, closes the executors and the append queues,
 * in that order ([NodeLifecycle]). [listener] hears each [Step] once it is done; a step that fails is logged and the
 * next ones still run, and [stop] then throws the first failure.
 *
 * **The host** does the rest around it. Starting: open the backends ([BackendFactory]) → serve the internal port
 * (forwards to [forwardHandler], signals to [waits]) → [bind] its address, when the node was built without one →
 * [start] → serve the public port → report ready. Stopping:
 * report not ready and shut the public port down gracefully → [stop] → stop the internal port, which serves the
 * forwards and signals of the other nodes until then → close the backends. Its shutdown phase allows at least
 * [ServiceNodeOptions.stopBound] (90 seconds with the defaults).
 */
// The facade of a node: NodeAssembly builds it, NodeLifecycle runs it.
class ServiceNode @InternalWowApi constructor(
    val service: String,
    val node: String,
    /** This node's internal address, where the cluster channel and the signals reach it; null to [bind] it later. */
    address: String?,
    models: Collection<AggregateModel<*>>,
    val manifest: Manifest,
    backends: BackendFactory,
    channel: ClusterChannel,
    /** Sends signals to the other nodes of the service; a single node needs none. */
    remoteSignals: SignalSender = SignalSender.NONE,
    @property:InternalWowApi
    val options: ServiceNodeOptions = ServiceNodeOptions(),
    admission: AdmissionPlugins = AdmissionPlugins(),
    subscriptions: SubscriptionFactory = SubscriptionFactory.NONE,
    private val listener: (Step) -> Unit = {},
    /** The kernel's codec, shared with the snapshot subscriptions. */
    codec: EventCodec = EventCodec(),
    /** The contracts of the [manifest] and its peers ([ContractDirectory.load] reads the peers on the class path). */
    val contracts: ContractDirectory = ContractDirectory(manifest),
    /** Where the subscriptions of other contexts' published streams read them; none by default. */
    topics: SourceTopics? = null,
    /** Hears when an entry parks and when its automatic retries are spent; nobody by default. */
    parkedNotifier: ParkedNotifier = ParkedNotifier.NONE,
    /** The clock the node's timers fire by: the system's, unless a test moves it. */
    clock: Clock = Clock.systemUTC(),
    /**
     * Sees the node's work: admissions, executions, decisions, appends, the handling of every
     * subscription and the firing of timers; nothing by default.
     */
    observer: Observer = Observer.NONE,
    /**
     * The client of the other contexts' command gateways, through which the sagas call them
     * synchronously; none by default, and a call then fails.
     */
    caller: CommandCaller? = null,
    /**
     * The application's classifiers of its handlers' failures, asked after Wow's own and the handler's `@Retry` lists,
     * and before the modules' and built-in SPI rules ([RuntimeFailures.of]); none by default.
     */
    failureClassifiers: List<FailureClassifier> = emptyList(),
    /**
     * The queries the subscription handlers read with, by the tenant of the commit they handle: the
     * host's query API, resolved when a handler first reads; none by default, and a read then fails.
     */
    queries: ContextQueries = ContextQueries.NONE,
    /**
     * How the rebuilds of the subscriptions' states replay the log ([me.ahoo.wow.runtime.state.SharedStates.rebuild]):
     * the Spring Boot host passes its gate over the query bulkhead of the log's store, the one its state reads replay
     * under too; [ReplayGate.OPEN], the default for a node built without it, runs each replay at once.
     */
    replayGate: ReplayGate = ReplayGate.OPEN,
    /** Ends the node's waits at their deadlines: the runtime's deadline threads, unless a test holds them. */
    deadlines: WaitDeadlines = WaitDeadlines.SHARDED,
    /**
     * The application's describers of its handlers' failures, for the reason a parked aggregate records, asked
     * before the backends' and the runtime's own ([RuntimeFailures.of]); none by default, and the application's own
     * exceptions are recorded by their class names.
     */
    failureDescribers: List<FailureDescriber> = emptyList(),
    /**
     * Where each type's `events` model is served from, as the host's query plane binds it; none by default. A type
     * whose model is served from a store that cannot keep its history's access attributes current refuses the start
     * ([AccessCapabilities]).
     */
    eventsSources: EventsSources = EventsSources.NONE,
    /** Measures partition ownership reconcile and fence durations; a test passes its virtual time (#8501). */
    timeSource: TimeSource = TimeSource.Monotonic,
    /** The version of Wow this node runs: [WowVersion.CURRENT]; a test passes its own (#10495). */
    wowVersion: String? = WowVersion.CURRENT,
    /** Contexts of this service present on the class path but not hosted by this node (`wow.contexts`, #10331). */
    leftOutContexts: Set<String> = emptySet(),
    /**
     * The checks at the node's start that failed without refusing it, which its health shows: the host passes the one
     * it opened the stores and the transport with.
     */
    startChecks: StartChecks = StartChecks(),
) {
    private val assembly = NodeAssembly(
        service,
        node,
        address,
        models,
        manifest,
        backends,
        channel,
        remoteSignals,
        options,
        admission,
        subscriptions,
        codec,
        contracts,
        topics,
        parkedNotifier,
        clock,
        observer,
        caller,
        failureClassifiers,
        queries,
        replayGate,
        deadlines,
        failureDescribers,
        eventsSources,
        timeSource,
        wowVersion,
        leftOutContexts,
        startChecks,
    )

    /** This node's internal address: the cluster channel and the signals reach it there. Known once [hasAddress]. */
    val address: String get() = assembly.address

    /** Whether the node knows its [address]: it was built with one, or [bind] gave it. */
    val hasAddress: Boolean get() = assembly.hasAddress

    /**
     * The live nodes of this service known to this node, as `node -> address`: this node itself (once bound) plus the
     * live members read by every membership of this node (#7856).
     */
    @InternalWowApi
    fun knownMembers(): Map<String, String> = assembly.knownMembers()

    /**
     * The internal address (`host:port`) of [nodeId] in this service, from the node's live memberships; refreshes from
     * the lease stores (with a short cooldown) on miss or when [refresh] is true (#7856).
     */
    @InternalWowApi
    suspend fun memberAddress(nodeId: String, refresh: Boolean = false): String? =
        assembly.memberAddress(nodeId, refresh)

    /**
     * The append latency of the store [store] (`wow.stores.<name>`), as this node's logs on it measure
     * it; null when none of them is on it.
     */
    @InternalWowApi
    fun writePressure(store: String): StoreWritePressure? = assembly.writePressure(store)

    /** The record of the store [store] placed on the node: its health probe's, which gates its snapshot loads. */
    internal fun storeActivity(store: String): StoreActivity = assembly.storeActivity(store)

    /** The commands in flight in the executors of every context: one bound for the node. */
    internal val inFlight: InFlightLimit get() = assembly.inFlight

    /**
     * The fatal errors the node's work met ([NodeFatals]): after the first, the node is fatal until its process ends,
     * its liveness and readiness `DOWN` ([me.ahoo.wow.runtime.health.NodeHealth]).
     */
    @InternalWowApi
    val fatals: NodeFatals get() = assembly.fatals

    /** The aggregate models this node serves, the built-in job aggregates among them. */
    @InternalWowApi
    val registry: ModelRegistry get() = assembly.registry

    /** The waits started on this node. */
    @InternalWowApi
    val waits: WaitRegistry get() = assembly.waits

    /** The node's one firing loop of every context's timers. */
    @InternalWowApi
    val timerLoop: TimerLoop get() = assembly.timerLoop

    /** Where commands run: [Routing.PARTITIONED] over every context's lease group, or [Routing.LOCAL]. */
    @InternalWowApi
    val router: CommandRouter get() = assembly.router

    /** The parts of each bounded context, by its name. */
    @InternalWowApi
    val contexts: Map<String, ContextNode> get() = assembly.contexts

    /** The names of the bounded contexts the node hosts. */
    val hostedContexts: Set<String> get() = contexts.keys

    /** The node's clock: every wall time the node reads, its timers', leases' and waits' alike. */
    val clock: Clock get() = assembly.clock

    /**
     * Whether the snapshots of an aggregate type are being rebuilt or backfilled on its primary target:
     * its context's [SnapshotMaintenance.rebuilding]; false for a type whose snapshots are not kept here.
     */
    @InternalWowApi
    val snapshotStatus: SnapshotStatus get() = assembly.snapshotStatus

    /** Admits the commands of every context. */
    val gateway: CommandGateway get() = assembly.gateway

    /**
     * What the internal port serves to the cluster channel: a forwarded command goes to its context's endpoint; one
     * of a context this node does not host is refused as of an unknown type, so its sender runs it.
     */
    @InternalWowApi
    val forwardHandler: ClusterChannelHandler get() = assembly.forwardHandler

    /**
     * The subscriptions of other contexts' published streams, by the topic they read: one runtime
     * per topic on this node. Wow's own: health, pauses and tests read it; its type is internal to Wow.
     */
    @InternalWowApi
    val topicSubscriptions: Map<String, TopicSubscriptions> get() = assembly.topicSubscriptions

    /** The command topics the node's intakes read, and whether each has its log's partitions. */
    internal val commandTopics: CommandTopics get() = assembly.commandTopics

    /**
     * The parked entries of every subscription of the node, the built-in ones, the intakes' and those of other
     * contexts' topics included, as an operator lists and acts on them.
     */
    @InternalWowApi
    val parked: ParkedOps get() = assembly.parked

    /** What seals the cursors of a listing of the [parked] entries, so that every node of the service continues it. */
    @InternalWowApi
    val listingKeys: ListingKeys get() = assembly.listingKeys

    /**
     * Manual operational triggers for `@OnSchedule` jobs and aggregate pending timers, served on the public port when
     * `wow.http.ops.enabled` is true.
     */
    @InternalWowApi
    val schedules: ScheduleOps get() = assembly.schedules

    /**
     * Publishes the node's failure ledger to the ops context when [ServiceNodeOptions.ledger] says
     * where: the entries whose partitions the node runs, through that context's command topic.
     */
    @InternalWowApi
    val ledgerPublisher: LedgerPublisher? get() = assembly.ledgerPublisher

    /**
     * The topics the node's contexts own and use, which [start] validates or creates as
     * [SourceTopics.ddl] says: the command topic of each context that takes commands from it, with exactly its log's
     * partitions (and of a ledger-only context, except under [Ddl.VALIDATE] while ledger publishing is automatic,
     * #10655); the receipts topic of each context that reads its rejections; with a producer, the topic of each
     * stream its contexts publish, and, under [Ddl.VALIDATE], the command topic of each peer context whose
     * contract lists commands, where the gateway may relay them: that topic is the peer's, so
     * it is checked, never created. None without [topics].
     */
    @InternalWowApi
    val topicRequirements: List<TopicRequirement> get() = assembly.topicRequirements

    private val lifecycle = NodeLifecycle(assembly, listener)

    /** Where the node is in its lifecycle. */
    val state: State get() = lifecycle.state

    /** Whether the node serves commands: it has started and is not stopping. */
    val isReady: Boolean get() = state == State.RUNNING

    /**
     * Aggregate types recorded in the node's log stores that the service's model does not know (#10331), sorted by
     * `<context>.<aggregate>`: empty before [start], when every recorded type is known, or when no store could be
     * checked.
     */
    @InternalWowApi
    val unmodelledLogTypes: List<AggregateType> get() = assembly.unmodelled.current

    /** Where the checks at the node's start that fail without refusing it are recorded. */
    @InternalWowApi
    val startChecks: StartChecks get() = assembly.startChecks

    /** The checks at the node's start that failed without refusing it, each with its exception's class. */
    @InternalWowApi
    val failedChecks: Map<String, String> get() = assembly.startChecks.failures

    /** The node's own coroutine scopes still active, by name; none once stopped. */
    internal val activeScopes: Set<String> get() = lifecycle.activeScopes

    /** The parts of [context]. */
    @InternalWowApi
    fun context(context: String): ContextNode =
        requireNotNull(contexts[context]) { "Node $node hosts no context $context." }

    /**
     * Gives the node built without an internal address the [address] its host's internal port was bound at, such as
     * one whose port the system chose: before [start], once. An address is a host and a port and nothing else
     * ([NodeAddress.isAddress]): its members read it and its peers dial it (#7788).
     */
    @InternalWowApi
    fun bind(address: String) {
        require(NodeAddress.isAddress(address)) {
            "A node's internal address is a host and a port, nothing else: [$address] is not."
        }
        check(state == State.NEW) { "Node $node is $state; its address is bound before it starts." }
        assembly.bind(address)
    }

    /**
     * Registers the application's subscriptions and joins every context's lease group: heartbeats, reconciles, and
     * acquires its share of the partitions, starting their subscriptions. A start that fails stops what it started
     * and throws.
     *
     * With [standby] (the dual-run window of a migration's cut-over) the node starts serving
     * reads only: it registers the subscriptions but joins no lease group, so no subscription handles anything, no
     * parked entry is retried and no job or schedule runs, and its gateway refuses every command
     * ([FrameworkCodes.NODE_STANDBY]). [activate] then joins the groups, at the cut-over: a subscription that starts at
     * the end of its stream starts where the stream ends then, not where it ended when the node booted.
     *
     * Until it is ready to join, a node's gateway refuses every command on every port ([FrameworkCodes.NODE_STARTING]):
     * the host opens the internal port before it starts the node, and the start first decides whether the node is on
     * standby, creates its stores' schemas, prepares its topics and registers its subscriptions (#7310). It admits them
     * as it joins, a command of a partition it does not own yet going where any node's goes; a start that fails leaves
     * it refusing them, [FrameworkCodes.NODE_CLOSING] once the failed start has closed it.
     *
     * The host starts the node, as it takes it off standby ([activate]).
     */
    @InternalWowApi
    suspend fun start(standby: Boolean = false): Unit = lifecycle.start(standby)

    /** Whether the node is on standby: started with `standby` and not [activate]d yet. */
    @InternalWowApi
    val standby: Boolean get() = lifecycle.standby

    /** When and by whom the node was activated from standby; null while it is on standby or never was. */
    @InternalWowApi
    val activation: Activation? get() = lifecycle.activation

    /**
     * Activates a node started on standby, at a migration's cut-over: joins every context's lease group and every topic's,
     * starting the subscriptions there (one that starts at the end of its stream starts where the stream ends now),
     * the retries of the parked entries, the jobs and the snapshot maintenance. Its gateway admits commands from when
     * it starts to join, as a start's does (a command of a partition the node does not own yet goes where any node's
     * goes), so the node's own handlers are not refused as their partitions start; the node is [standby] until it has
     * joined, and an activation that fails leaves it refusing commands, [FrameworkCodes.NODE_CLOSING] once the failed
     * activation has stopped it. It is the operator's act, recorded for the audit: [by] names who activated it and
     * [reason] why, both logged with the time. A node not on standby is left as it is: the answer says when it was
     * activated, if it ever was. An activation that fails stops the node and throws.
     */
    @InternalWowApi
    suspend fun activate(by: String, reason: String? = null): Activation = lifecycle.activate(by, reason)

    /** Leaves the cluster and closes the node, in the order [NodeLifecycle] describes. Stopping twice does nothing. */
    suspend fun stop(): Unit = lifecycle.stop()

    /**
     * Runs [round] again and again in the node's own background, while it returns true and until the node stops: for a
     * host's own node-long work, such as the build of its query indexes. A round does its own failure handling, as the
     * node's loops do: it answers a store's refusal or failure itself, logs it, and asks again. Only what escapes it, a
     * bug or a fatal error, ends the loop, as the node's own loops end: the node's liveness `DOWN`, naming [loop].
     */
    @WowSpi
    fun launchWorker(loop: String, round: suspend () -> Boolean): Job = lifecycle.launchWorker(loop, round)

    /**
     * Where a node is in its lifecycle.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class State { NEW, STARTING, RUNNING, STOPPING, STOPPED }

    /**
     * The steps of [stop], in their order.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Step {
        /** Every context's partitions are handed off, its subscriptions stopped with their checkpoints saved. */
        HANDED_OFF,

        /** No wait is registered on the node any more, or the longest wait's timeout has passed. */
        WAITS_ENDED,

        /** The gateway refuses new requests, and its detached commands have finished. */
        GATEWAY_CLOSED,

        /** No command executes in a coordinator any more, or the bound on waiting for them has passed. */
        EXECUTIONS_ENDED,

        /**
         * Every context's coordinator is closed, cancelling what still executes, and its executor closed: its commands
         * finished, or the bound on waiting for them passed.
         */
        EXECUTORS_CLOSED,

        /** Every context's append queue is closed, what was queued committed. */
        LOGS_CLOSED,
    }

    companion object {
        /**
         * The aggregate models of [providers] (by default, those registered on the class path), their
         * factories' parameters from [dependencies]: a [me.ahoo.wow.kernel.MissingDependencyException] when one is
         * missing, so the node does not start.
         */
        fun models(
            dependencies: Dependencies,
            providers: List<ModelProvider> = ModelProvider.load(),
        ): List<AggregateModel<*>> = providers.flatMap { provider ->
            provider.models(dependencies).onEach {
                require(it.type.context == provider.context) {
                    "${provider.fragment} provides ${it.type}, which is not of its context ${provider.context}."
                }
            }
        }
    }
}
