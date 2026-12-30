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

import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.cluster.ServiceMembership
import me.ahoo.wow.runtime.command.CommandIntake
import me.ahoo.wow.runtime.command.MessageEntries
import me.ahoo.wow.runtime.command.Receipts
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.ledger.LedgerCommands
import me.ahoo.wow.runtime.ledger.LedgerPublisher
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.subscription.LeaseStore

/**
 * What a [ServiceNode] reads and owns on topics.
 *
 * **Per topic** read for the subscriptions of other contexts' published streams ([SubscriptionFactory.sourced]):
 * one [TopicSubscriptions] of every subscription reading it, in the lease group `(service, "topic:<topic>")`, keeping
 * its checkpoints and parked aggregates in the stores of the first context (in the order of the models) that reads it.
 * The topic is the publishing context's ([ContractDirectory.publishedOf]) in the node's [SourceTopics]; a node with
 * such subscriptions and no topics is not built.
 *
 * **Receipts**: the receipts topic of each context whose sagas have `@OnRejected` or `@OnCommitted` handlers
 * ([SubscriptionFactory.receipts]), read in the lease group of that topic. **Intakes**: the [CommandIntake] of each
 * context that takes commands from its topic. **Requirements**: the topics the contexts own and use, which the node's
 * start validates or creates.
 */
internal class TopicAssembly(private val wiring: NodeWiring, private val manifest: Manifest) {
    private val service = wiring.service
    private val node = wiring.node
    private val clock = wiring.clock
    private val address: String get() = wiring.address()
    private val options = wiring.options
    private val observer = wiring.observer
    private val contracts = wiring.contracts
    private val topics = wiring.topics
    private val signals = wiring.signals
    private val notifiers = wiring.notifiers
    private val catchUps = wiring.topicCatchUps
    private val classification = wiring.classification
    private val inFlight = wiring.inFlight

    private fun membershipOf(leases: LeaseStore): ServiceMembership = wiring.membershipOf(leases)

    private fun takesCommands(context: String): Boolean = wiring.takesCommands(context)

    /**
     * The topic subscriptions of [contexts], by the topic they read: the [application]'s sourced subscriptions, then
     * the receipts.
     */
    fun subscriptions(
        contexts: Collection<ContextNode>,
        application: SubscriptionFactory,
    ): Map<String, TopicSubscriptions> = sourced(contexts, application) + receipts(contexts, application)

    /**
     * The runtimes of the topics the [application]'s sourced subscriptions read: each type's published stream, by its
     * topic in [topics].
     */
    private fun sourced(
        contexts: Collection<ContextNode>,
        application: SubscriptionFactory,
    ): Map<String, TopicSubscriptions> {
        val readers = LinkedHashMap<String, MutableList<Pair<ContextNode, Subscription>>>()
        contexts.forEach { context ->
            application.sourced(context).forEach { sourced ->
                sourced.types.forEach { type ->
                    val name = sourced.subscription.name
                    val published = requireNotNull(contracts.publishedOf(type)) {
                        "$name of ${context.context} reads $type, which no Manifest of the service or its peers publishes."
                    }
                    require(sourced.subscription.context == context.context) {
                        "$name reads $type for ${context.context}, but belongs to ${sourced.subscription.context}: " +
                            "a sourced subscription belongs to the context that reads (Subscription.context)."
                    }
                    val sources = configNotNull(topics, NodeChecks.TRANSPORT, NodeChecks.TRANSPORT_FIX) {
                        "$name of ${context.context} reads the topic ${published.topic} of $type, but node $node reads " +
                            "no topics."
                    }
                    val readersOfTopic = readers.getOrPut(sources.topicOf(published.topic)) { ArrayList() }
                    if (readersOfTopic.none { it.second === sourced.subscription }) {
                        readersOfTopic += context to sourced.subscription
                    }
                }
            }
        }
        return readers.mapValues { (topic, read) ->
            val sources = checkNotNull(topics)
            val backends = read.first().first.backends
            TopicSubscriptions(
                service = service,
                topic = topic,
                node = node,
                addressOf = { address },
                source = sources.source,
                checkpoints = backends.checkpoints,
                leases = backends.leases,
                membership = membershipOf(backends.leases),
                ledger = backends.ledger,
                subscriptions = read.map { it.second },
                options = options.subscription,
                cluster = options.cluster,
                signals = signals,
                notifier = notifiers,
                partitionRefreshInterval = sources.partitionRefreshInterval,
                observer = observer,
                classification = classification,
                catchUps = catchUps,
                startSearches = wiring.startSearches,
                fatals = wiring.fatals,
                timeSource = wiring.timeSource,
                onResolved = wiring.onResolved,
            )
        }
    }

    /**
     * The runtimes of the receipts topics of the contexts whose sagas the [application] gives `@OnRejected` or
     * `@OnCommitted` handlers ([SubscriptionFactory.receipts]), each in the lease group of its topic and the stores of its
     * context. None without [topics]: no command left for another context then.
     */
    private fun receipts(
        contexts: Collection<ContextNode>,
        application: SubscriptionFactory,
    ): Map<String, TopicSubscriptions> {
        val sources = topics ?: return emptyMap()
        return contexts.mapNotNull { context ->
            val handler = application.receipts(context) ?: return@mapNotNull null
            val topic = sources.receiptsOf(context.context)
            val deriving = DerivingPark(
                context,
                options.subscription.parked,
                classification,
                clock,
                notifiers,
                wiring.channel,
            )
            val receipts = Receipts(
                context.context,
                contracts,
                handler,
                settleAwaited = deriving::settle,
                parkDeriving = deriving::park,
            )
            topic to TopicSubscriptions(
                service = service,
                topic = topic,
                node = node,
                addressOf = { address },
                source = sources.source,
                checkpoints = context.backends.checkpoints,
                leases = context.backends.leases,
                membership = membershipOf(context.backends.leases),
                ledger = context.backends.ledger,
                subscriptions = listOf(receipts.subscription),
                options = options.subscription,
                cluster = options.cluster,
                clock = clock,
                context = Dispatchers.Default,
                signals = signals,
                notifier = notifiers,
                entries = { source, partitions, incarnation ->
                    val logPartitions = context.backends.log.partitions
                    MessageEntries.receipts(topic, source, partitions, logPartitions, observer, incarnation)
                },
                partitionRefreshInterval = sources.partitionRefreshInterval,
                observer = observer,
                classification = classification,
                catchUps = catchUps,
                startSearches = wiring.startSearches,
                fatals = wiring.fatals,
                requireValidPartitions = false,
                timeSource = wiring.timeSource,
                onResolved = wiring.onResolved,
            )
        }.toMap()
    }

    /**
     * The command intake of each of [contexts] that takes commands from its topic, running the ledger's system
     * commands on the node's [parked] entries, which the [ledgerPublisher] publishes.
     */
    fun intakes(
        contexts: Collection<ContextNode>,
        parked: ParkedOps,
        ledgerPublisher: () -> LedgerPublisher?,
    ): Map<ContextNode, CommandIntake> = contexts.filter { it.intake != null }.associateWith {
        val ledger = LedgerCommands(parked, options.ledger?.context ?: Ledger.OPS_CONTEXT) { ledgerPublisher() }
        val ledgerOnly = !takesCommands(it.context)
        CommandIntake(
            it.context,
            it.models,
            it.coordinator,
            topics!!,
            it.admission.withCallPermits(service, wiring.admission.callPermits),
            ledger,
            inFlight,
            ledgerOnly = ledgerOnly,
            clock = clock,
            observer = observer,
        )
    }

    /**
     * The topics [contexts] own and use ([ServiceNode.topicRequirements]), given the node's [topicSubscriptions].
     */
    fun requirements(
        contexts: Collection<ContextNode>,
        topicSubscriptions: Map<String, TopicSubscriptions>,
    ): List<TopicRequirement> {
        val sources = topics ?: return emptyList()
        val requirements = ArrayList<TopicRequirement>()
        contexts.forEach { context ->
            val partitions = context.backends.log.partitions
            val takes = takesCommands(context.context)
            val optional = !takes && sources.ddl == Ddl.VALIDATE && options.ledger?.automatic == true
            if (context.intake != null && !optional) {
                // A node that takes the ledger's commands alone creates the topic under auto, requires it under
                // validate when ledger publishing is explicit, and leaves it to CommandTopics under auto publishing
                // (#10655); on another partition count it warns and runs without ledger commands.
                requirements += TopicRequirement(
                    sources.commandsOf(context.context),
                    partitions,
                    if (takes) TopicRequirement.Count.EXACT else TopicRequirement.Count.ANY,
                    "the command topic of context ${context.context}, with as many partitions as its log",
                )
            }
            val receipts = sources.receiptsOf(context.context)
            if (receipts in topicSubscriptions) {
                requirements += TopicRequirement(
                    receipts,
                    partitions,
                    TopicRequirement.Count.AT_LEAST,
                    "the receipts topic of context ${context.context}, with at least as many partitions as its log",
                )
            }
            if (sources.producer != null) {
                manifest.contexts.firstOrNull { it.name == context.context }?.published.orEmpty().forEach {
                    requirements += TopicRequirement(
                        sources.topicOf(it.topic),
                        partitions,
                        TopicRequirement.Count.AT_LEAST,
                        "the published stream of ${context.context}.${it.aggregate}, with at least as many " +
                            "partitions as its log",
                    )
                }
            }
        }
        if (sources.producer != null && sources.ddl == Ddl.VALIDATE) {
            contracts.peers.flatMap { it.manifest.contexts }
                .filter { context -> context.aggregates.any { aggregate -> aggregate.domainCommands.any { !it.mounted } } }
                .forEach { peer ->
                    requirements += TopicRequirement(
                        sources.commandsOf(peer.name),
                        1,
                        TopicRequirement.Count.ANY,
                        "the command topic of peer context ${peer.name}, where this node sends its commands",
                    )
                }
        }
        return requirements.distinctBy { it.topic }
    }
}
