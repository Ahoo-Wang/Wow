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

package me.ahoo.wow.runtime.contract

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.CommandIndex
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceBuild
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.runtime.wait.ReceiptHops
import me.ahoo.wow.runtime.wait.SourcedHops
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.log.EventStreamRecord
import tools.jackson.databind.json.JsonMapper

/**
 * The contracts a service knows: its own Manifest, [local], and the peer contracts, [peers]
 * (`META-INF/wow/contract.json` of each api jar on the class path, which the Gradle plugin packages from the context's
 * domain module; [load] reads them), without the contexts [local] serves ([PeerContracts.outside], DX gap G21: the
 * service's own api is on its class path, and on a class path that several services share, another service's api
 * carries no contract of this one). It answers, for any context of either:
 *
 * - whether a context is the service's own ([isLocal]), and its contract ([contextOf], [aggregateOf]);
 * - the stream a context publishes for an aggregate, with its topic and whether it carries the state ([publishedOf]);
 * - the full type name of a command a Manifest refers to by its schema, `#/$defs/<binary name>`, and
 *   back ([commandTypeOf], [schemaOf]);
 * - the contexts the service's sagas call synchronously ([contextsCalled]);
 * - the subscriptions of a context and their kinds ([subscriptionOf]); as a [SubscriptionDirectory], it lets a wait
 *   chain name a subscription of another context, and [over] puts it behind the subscription runtime of the node's
 *   own context, which knows its subscriptions' progress.
 *
 * **Startup checks**: building it fails with a [ContractException] listing every problem:
 *
 * - the peer contracts conflict ([PeerContracts.conflicts]): two of them declare one context;
 * - two events of one aggregate, in the service's Manifest or a peer contract, claim one name by their names or
 *   former ones ([PeerEvents.conflictsOf]): a record of that aggregate's stream under it could be read as either. A
 *   name is a name of its own aggregate's stream alone, so events of two aggregates never conflict;
 * - a subscription of [local] reads another context (`@OnEvent(aggregates = ["ctx.agg"])`) that no
 *   Manifest declares, an aggregate the context does not have, or one it does not publish;
 * - such a subscription reads events by type that the contract of that aggregate does not declare;
 * - such a subscription reads a stream published without the state (`includeState = false`) but its handler takes a
 *   state that is not nullable: its own Manifest source does not say `nullableState`, which the compiler records for
 *   `StateEvent<S?>` and `StateEvent<*>`. Each subscription answers for itself: another context's subscription of
 *   the same name says nothing of it.
 *
 * A command a saga refers to ([SubscriptionManifest.derives], [SubscriptionManifest.rejected]) is resolved
 * ([commandTypeOf]) but not checked here: a lifecycle command is no context's, and whether a chain may
 * follow a saga's hop into a context is the wait's check, from [derivedContextsOf].
 */
class ContractDirectory @InternalWowApi constructor(
    val local: Manifest,
    peers: List<ManifestFragment> = emptyList(),
) {
    /** The peer contracts given, each without the contexts [local] serves, and without those left with none. */
    @InternalWowApi
    val peers: List<ManifestFragment> = PeerContracts.outside(local.contexts.map { it.name }, peers)

    private val manifests: List<Manifest> = listOf(local) + this.peers.map { it.manifest }

    /** [local] and the [peers], as the fragments `wow-client` names commands and models by. */
    @InternalWowApi
    val fragments: List<ManifestFragment> get() = listOf(ManifestFragment(LOCAL_SOURCE, local)) + peers

    /** The names of the contexts [local] serves. */
    val localContexts: Set<String> get() = local.contexts.mapTo(LinkedHashSet()) { it.name }

    /** The names of the contexts the [peers] declare. */
    val peerContexts: Set<String> get() = peers.flatMapTo(LinkedHashSet()) { peer ->
        peer.manifest.contexts.map {
            it.name
        }
    }

    /** Every context of [local] and of the [peers], in that order. */
    val allContexts: List<ContextManifest> get() = manifests.flatMap { it.contexts }

    /** [local] and every peer Manifest, in that order. */
    internal val allManifests: List<Manifest> get() = manifests

    /** Every context by its name; on a conflict, which fails the startup, the service's own or the first peer's. */
    private val contexts: Map<String, Owned> = HashMap<String, Owned>().also { contexts ->
        manifests.forEach { manifest ->
            manifest.contexts.forEach { contexts.putIfAbsent(it.name, Owned(it, manifest === local)) }
        }
    }

    /** The commands of [local] and the [peers] by their schemas: `:manifest`'s one naming rule. */
    @InternalWowApi
    val commands: CommandIndex = CommandIndex(manifests)

    init {
        // The peers no longer hold a context of the service, so two contracts declaring one context are among the
        // peers alone; an event name claimed twice is within one aggregate, of any fragment.
        val problems = PeerContracts.conflicts(this.peers) + eventNameConflicts() +
            local.contexts.flatMap { context -> context.subscriptions.flatMap { sourceProblems(context, it) } }
        if (problems.isNotEmpty()) {
            throw ContractException(problems)
        }
    }

    private class Owned(val context: ContextManifest, val local: Boolean)

    /**
     * The names two events of one aggregate claim, by their names or former ones ([PeerEvents.conflictsOf]), in each of
     * [fragments], naming the fragment: a record of that aggregate's stream is read as the event its name claims, so a
     * name claimed twice there is refused here rather than resolved by which event was read last (#7567).
     */
    private fun eventNameConflicts(): List<String> = fragments.flatMap { fragment ->
        PeerEvents.conflictsOf(fragment.manifest.contexts).map { "${fragment.source}: $it" }
    }

    /** Whether [context] is one of this service's own. */
    fun isLocal(context: String): Boolean = contexts[context]?.local == true

    /** The contract of [context], this service's or a peer's. */
    fun contextOf(context: String): ContextManifest? = contexts[context]?.context

    /** The contract of the aggregate [type]. */
    fun aggregateOf(type: AggregateType): AggregateManifest? =
        contextOf(type.context)?.aggregates?.firstOrNull { it.name == type.name }

    /** The stream of [type]'s state events its context publishes, with its topic and `includeState`; null if none. */
    fun publishedOf(type: AggregateType): PublishedManifest? =
        contextOf(type.context)?.published?.firstOrNull { it.aggregate == type.name }

    /**
     * The full type name (`ctx.agg.Command`) of the command [reference] names: a schema reference
     * (`#/$defs/<key>`) resolves to the command of that schema or its `x-wow-class`, in whichever context decides it;
     * a full type name is itself when a context decides it. Null when no context of the service or its peers decides it.
     */
    fun commandTypeOf(reference: String): String? = commands.commandTypeOf(reference)

    /** The full type name (`ctx.agg.Command`) of the command class [className] (binary name), or null when none decides it. */
    @InternalWowApi
    fun commandTypeOfClass(className: String): String? = commands.commandTypeOfClass(className)

    /**
     * The aggregate types whose contract, the service's or a peer's, lists a command of the schema [schema]
     * (`#/$defs/<key>`), a mounted one left out: where a saga sends a command of that class whose ref it
     * leaves out. Empty when none does.
     */
    fun aggregatesOf(schema: String): List<AggregateType> =
        commands.aggregatesOf(schema).map { AggregateType(it.substringBefore('.'), it.substringAfter('.')) }

    /** The aggregate types whose contract lists a command of the JVM binary class [className], mounted left out. */
    @InternalWowApi
    fun aggregatesOfClass(className: String): List<AggregateType> =
        commands.aggregatesOfClass(className).map { AggregateType(it.substringBefore('.'), it.substringAfter('.')) }

    /** The schema reference of the command type [commandType] (`ctx.agg.Command`), as its context's Manifest gives it. */
    fun schemaOf(commandType: String): String? = commands.schemaOf(commandType)

    /** The JVM binary class name (`x-wow-class`) of the command type [commandType] (`ctx.agg.Command`). */
    @InternalWowApi
    fun classNameOf(commandType: String): String? = commands.classNameOf(commandType)

    /** The JVM binary class name (`x-wow-class`) of the schema reference [schema] (`#/$defs/<key>`). */
    @InternalWowApi
    fun classNameOfSchema(schema: String): String? = commands.classNameOfSchema(schema)

    /**
     * The property of the body of a command of [commandType] (`ctx.agg.Command`) that holds its aggregate's id, as its
     * context's Manifest names it; null for one whose request names its aggregate.
     */
    fun idPropertyOf(commandType: String): String? = commands.idPropertyOf(commandType)

    /** The subscription [name] (`processor.function`), or the shared subscription owning member [name], of [context]. */
    fun subscriptionOf(context: String, name: String): SubscriptionManifest? =
        contextOf(context)?.subscriptions?.firstOrNull { sub ->
            sub.name == name || sub.handlers.any { it.name == name }
        }

    /**
     * The kind of [subscription] of [context], as the context's Manifest lists it, or the built-in snapshot
     * subscription ([SystemSubscriptions.SNAPSHOT], and the `queryable` hop, [SystemSubscriptions.QUERYABLE]) of a
     * context with an aggregate that keeps snapshots. A subscription is known only when a wait chain can follow it
     * ([SubscriptionManifest.isWaitHop]): an `@OnRejected` handler alone is not.
     */
    fun kindOf(context: String, subscription: String): FunctionKind? {
        val owned = contextOf(context) ?: return null
        if (subscription == SystemSubscriptions.SNAPSHOT || subscription == SystemSubscriptions.QUERYABLE) {
            return FunctionKind.SYSTEM.takeIf { owned.aggregates.any { it.snapshot.enabled } }
        }
        val declared = subscriptionOf(context, subscription)?.takeIf { it.isWaitHop } ?: return null
        return when (declared.kind) {
            SubscriptionKind.PROJECTION -> FunctionKind.PROJECT
            SubscriptionKind.REACTOR -> FunctionKind.REACT
            SubscriptionKind.SAGA -> FunctionKind.SAGA
        }
    }

    /**
     * Whether [subscription] of [type]'s context handles the commits of [type]: the snapshot subscription when [type]
     * keeps snapshots; another one when it reads its own context and names no aggregates or [type]'s.
     */
    fun covers(subscription: String, type: AggregateType): Boolean {
        if (subscription == SystemSubscriptions.SNAPSHOT || subscription == SystemSubscriptions.QUERYABLE) {
            return aggregateOf(type)?.snapshot?.enabled == true
        }
        if (kindOf(type.context, subscription) == null) {
            return false
        }
        val source = subscriptionOf(type.context, subscription)!!.source
        return (source.context ?: type.context) == type.context &&
            (source.aggregates.isEmpty() || type.name in source.aggregates)
    }

    /** Whether a Manifest, the service's own or a peer's, declares [context]. */
    fun hasContext(context: String): Boolean = contextOf(context) != null

    /**
     * The contexts of the commands the saga [subscription] of [context] derives or calls, as its Manifest declares
     * them ([SubscriptionManifest.derives] and [SubscriptionManifest.calls]): each command's
     * own context, a schema reference resolved through the Manifest of the context that decides it ([commandTypeOf]).
     * Null when the subscription declares no `derives`, or when one of them cannot be resolved: a wait chain after
     * its hop is then not checked.
     */
    fun derivedContextsOf(context: String, subscription: String): Set<String>? {
        val declared = subscriptionOf(context, subscription)?.takeIf { it.rejected == null } ?: return null
        val derives = declared.derives ?: return null
        return (derives + declared.calls.orEmpty()).mapTo(LinkedHashSet()) { reference ->
            commandContextOf(reference) ?: return null
        }
    }

    /**
     * The context of the command [reference] names, resolved as [commandTypeOf] does; null when it cannot be: a
     * schema reference no Manifest decides, or a system command's name, which is no context's.
     */
    internal fun commandContextOf(reference: String): String? =
        (commandTypeOf(reference) ?: reference.takeUnless { isPlacedByNoName(it) })?.let { type ->
            commands.contextOf(type) ?: type.substringBefore('.')
        }

    /** Whether [reference] says no context by itself: a schema reference, or a system command's name (`wow.*`). */
    private fun isPlacedByNoName(reference: String): Boolean =
        Manifest.isSchemaRef(reference) || reference in SYSTEM_COMMANDS

    /**
     * The contexts the saga subscriptions of [local] call synchronously ([SubscriptionManifest.calls]),
     * by subscription (`context/processor.function`): each command's context, or [UNKNOWN_CONTEXT] for a command no
     * Manifest of the service or its peers decides. Unlike [commandsOutside], a called command needs no command topic:
     * the node calls its context's gateway.
     */
    fun contextsCalled(): Map<String, Set<String>> = local.contexts.flatMap { context ->
        context.subscriptions.mapNotNull { subscription ->
            val calls = subscription.calls.orEmpty()
            calls.takeIf { it.isNotEmpty() }?.let {
                "${context.name}/${subscription.name}" to it.mapTo(sortedSetOf()) { reference ->
                    commandContextOf(reference) ?: UNKNOWN_CONTEXT
                }
            }
        }
    }.toMap()

    /**
     * The commands the subscriptions of [local] send outside [hosted], the contexts a node serves (DX gap G9): for
     * each subscription (`context/processor.function`), the contexts of the commands its saga derives
     * ([SubscriptionManifest.derives]), handles the receipts of ([SubscriptionManifest.rejected],
     * [SubscriptionManifest.committed]) or schedules
     * ([SubscriptionManifest.schedules]) that [hosted] does not hold. Such a command goes through a command topic.
     * A command referred to by a schema no Manifest decides is another context's too, named
     * [UNKNOWN_CONTEXT], and so is a system command a saga sends, by its name or its class; a lifecycle command is no
     * context's and is left out.
     */
    fun commandsOutside(hosted: Set<String>): Map<String, Set<String>> = local.contexts.flatMap { context ->
        context.subscriptions.mapNotNull { subscription ->
            val references = subscription.derives.orEmpty() + subscription.rejected.orEmpty() +
                subscription.committed.orEmpty() + subscription.schedules.orEmpty()
            val outside = references.filterNot(::isLifecycle).mapNotNullTo(sortedSetOf()) { reference ->
                val type = if (isPlacedByNoName(reference)) commandTypeOf(reference) else reference
                val target = type?.let { commands.contextOf(it) ?: it.substringBefore('.') } ?: UNKNOWN_CONTEXT
                target.takeUnless { it in hosted }
            }
            outside.takeIf { it.isNotEmpty() }?.let { "${context.name}/${subscription.name}" to it }
        }
    }.toMap()

    /** Whether [reference] names a lifecycle command (by system name, system schema key, or `x-wow-class`). */
    private fun isLifecycle(reference: String): Boolean = reference in LIFECYCLE_NAMES ||
        (
            Manifest.isSchemaRef(reference) &&
                (
                    Manifest.schemaKey(reference) in LIFECYCLE_NAMES ||
                        commands.classNameOfSchema(reference) in LIFECYCLE_CLASSES
                    )
            )

    /**
     * This directory as a [SubscriptionDirectory] on its own, without a live runtime: a Manifest says nothing of a
     * subscription's progress (`hasHandled` is false).
     */
    internal fun asSubscriptionDirectory(): SubscriptionDirectory = object : SubscriptionDirectory, SourcedHops {
        override fun kindOf(context: String, subscription: String): FunctionKind? =
            this@ContractDirectory.kindOf(context, subscription)

        override fun covers(subscription: String, type: AggregateType): Boolean =
            this@ContractDirectory.covers(subscription, type)

        override fun hasContext(context: String): Boolean = this@ContractDirectory.hasContext(context)

        override fun derivedContextsOf(context: String, subscription: String): Set<String>? =
            this@ContractDirectory.derivedContextsOf(context, subscription)

        override fun isSourcedOnly(context: String, subscription: String): Boolean = false

        override fun sourceContextOf(context: String, subscription: String): String? =
            this@ContractDirectory.sourceContextOf(context, subscription)

        override fun isReceiptHandler(context: String, subscription: String): Boolean =
            this@ContractDirectory.isReceiptHandler(context, subscription)

        override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
    }

    /**
     * This directory behind [runtime], the subscription directory of the node's [ownContext]: a hop of it is
     * answered by [runtime], which knows the subscriptions the node runs on its log and their progress, and a hop of
     * one of its sourced subscriptions, which run apart from the log, by its Manifest, as a peer answers it (#7857); a
     * hop of any other context, this service's or a peer's, by the Manifests.
     */
    @InternalWowApi
    fun over(
        runtime: SubscriptionDirectory,
        ownContext: String
    ): SubscriptionDirectory = object : SubscriptionDirectory, SourcedHops {
        override fun kindOf(context: String, subscription: String): FunctionKind? =
            if (context == ownContext) {
                runtime.kindOf(context, subscription) ?: sourcedKindOf(context, subscription)
            } else {
                this@ContractDirectory.kindOf(context, subscription)
            }

        override fun isSourcedOnly(context: String, subscription: String): Boolean =
            context == ownContext && runtime.kindOf(context, subscription) == null &&
                sourcedKindOf(context, subscription) != null

        override fun sourceContextOf(context: String, subscription: String): String? =
            if (context == ownContext && runtime.kindOf(context, subscription) != null) {
                null
            } else {
                this@ContractDirectory.sourceContextOf(context, subscription)
            }

        override fun isReceiptHandler(context: String, subscription: String): Boolean =
            if (context == ownContext) {
                (runtime as? ReceiptHops)?.isReceiptHandler(context, subscription) == true
            } else {
                this@ContractDirectory.isReceiptHandler(context, subscription)
            }

        override fun covers(subscription: String, type: AggregateType): Boolean =
            if (type.context == ownContext) {
                runtime.covers(subscription, type)
            } else {
                this@ContractDirectory.covers(subscription, type)
            }

        override fun hasContext(context: String): Boolean =
            context == ownContext || this@ContractDirectory.hasContext(context)

        override fun derivedContextsOf(context: String, subscription: String): Set<String>? =
            this@ContractDirectory.derivedContextsOf(context, subscription)

        override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean =
            runtime.hasHandled(subscription, stream)
    }

    /**
     * The source context of [subscription] in [context] when it reads another context's published streams; null when
     * it reads its own context or is a receipt handler.
     */
    internal fun sourceContextOf(context: String, subscription: String): String? {
        val declared = subscriptionOf(context, subscription)?.takeUnless { it.isReceiptHandler } ?: return null
        return declared.source.context?.takeUnless { it == context }
    }

    /** Whether [subscription] of [context] is an `@OnCommitted` / `@OnRejected` receipt handler. */
    internal fun isReceiptHandler(context: String, subscription: String): Boolean =
        subscriptionOf(context, subscription)?.isReceiptHandler == true

    /**
     * The kind of [subscription] of [context] when it is a sourced one, reading another context's published streams,
     * as [kindOf] knows it; null for any other.
     */
    private fun sourcedKindOf(context: String, subscription: String): FunctionKind? =
        if (sourceContextOf(context, subscription) == null) null else kindOf(context, subscription)

    /** The problems of a subscription of [context] that reads another context's published streams. */
    private fun sourceProblems(context: ContextManifest, subscription: SubscriptionManifest): List<String> {
        val source = subscription.source.context
        if (source == null || source == context.name || subscription.isReceiptHandler) {
            return emptyList()
        }
        val where = "subscription ${context.name}.${subscription.name}"
        val other = contextOf(source) ?: return listOf("$where reads context $source, which no Manifest declares")
        val aggregates = subscription.source.aggregates.ifEmpty { other.published.map { it.aggregate } }
        return aggregates.mapNotNull { aggregate ->
            val published = other.published.firstOrNull { it.aggregate == aggregate }
            when {
                other.aggregates.none { it.name == aggregate } ->
                    "$where reads aggregate $source.$aggregate, which context $source does not have"

                published == null -> "$where reads aggregate $source.$aggregate, which context $source does not publish"

                !published.includeState && !subscription.source.nullableState ->
                    "$where reads $source.$aggregate, published without its state (${published.topic}), so its " +
                        "handler takes a nullable state: StateEvent<S?>"

                else -> null
            }
        } + eventProblems(where, other, aggregates, subscription.source.events)
    }

    /**
     * The [events] a handler of each event of a type reads from another context's [aggregates] that
     * [other]'s contract does not declare: its api on the class path is of another version than the contract.
     */
    private fun eventProblems(
        where: String,
        other: ContextManifest,
        aggregates: List<String>,
        events: List<String>,
    ): List<String> {
        val declared = other.aggregates.filter { it.name in aggregates }.flatMap { it.events }.map { it.name }.toSet()
        return events.filterNot { it in declared }.map {
            "$where reads the event $it, which the contract of ${other.name} does not declare for " +
                "${aggregates.joinToString()}: depend on the api module its service publishes"
        }
    }

    companion object {
        /** The directory of [local] alone: the service's own Manifest, without peer contracts. */
        @JvmStatic
        fun of(local: Manifest): ContractDirectory = ContractDirectory(local)

        /** What [commandsOutside] names the context of a command no Manifest of the service or its peers decides. */
        const val UNKNOWN_CONTEXT: String = "(a context no Manifest declares)"

        /** The source [fragments] names the service's own Manifest by. */
        const val LOCAL_SOURCE: String = "(the service's Manifest)"

        /** The lifecycle commands by their system names and binary class names: no context's. */
        private val LIFECYCLE_NAMES: Set<String> = Lifecycle.COMMANDS.keys.toHashSet()
        private val LIFECYCLE_CLASSES: Set<String> = Lifecycle.COMMANDS.values.mapTo(HashSet()) { it.name }

        /**
         * The system commands a saga sends, by their names: an assembled Manifest refers to one by its name
         * ([me.ahoo.wow.manifest.CommandReferences]), which names no context.
         */
        private val SYSTEM_COMMANDS: Set<String> = SystemCommandGroups.SENT_BY_A_SAGA.names

        /**
         * The directory of [local] and the peer contracts on [classLoader] ([ClassPathContracts], the one reader of
         * them); fails with a [ContractException] when a contract or a service build cannot be read, as when the
         * directory cannot be built, and with a [WowConfigurationException] naming [serviceKey], the property that gave
         * [local]'s service its name, when the builds on [classLoader] ([ServiceBuild]) name the service otherwise
         * ([requireBuilt]) or a contract says another service hosts one of its contexts ([requireHosted]).
         */
        fun load(
            local: Manifest,
            classLoader: ClassLoader = Thread.currentThread().contextClassLoader,
            mapper: JsonMapper = JsonMapper.builder().build(),
            serviceKey: String = SERVICE_KEY,
        ): ContractDirectory {
            val parse: (ByteArray) -> Any? = { bytes -> mapper.readValue(bytes, Map::class.java) }
            requireBuilt(local, ServiceBuild.load(classLoader, parse), serviceKey)
            val contracts = ClassPathContracts.load(classLoader, { contractLogger.warn { it } }, parse)
            requireHosted(local, contracts, serviceKey)
            return ContractDirectory(local, contracts)
        }

        /** The property that names a node's service unless the host says which did: `wow.service`. */
        const val SERVICE_KEY: String = "wow.service"

        /**
         * Fails unless every build of [builds] that serves a context [local] serves names [local]'s service: the name
         * its peers, its chart and its baseline know it by, which the build gave it (`wow { service }`). A class path
         * without a build, as when the service is built without Wow's Gradle plugin, is not checked.
         */
        internal fun requireBuilt(local: Manifest, builds: List<ServiceBuild>, serviceKey: String) {
            val service = local.service?.name ?: return
            val served = local.contexts.mapTo(HashSet()) { it.name }
            val build = builds.firstOrNull { build -> build.name != service && build.contexts.any { it in served } }
                ?: return
            throw WowConfigurationException(
                serviceKey,
                service,
                "The service runs as $service ($serviceKey), but its build names it ${build.name} (${build.source}): " +
                    "peers, its chart and its baseline know it by the name its build gives it.",
                "Set $serviceKey: ${build.name}, or name the service $service in its build (wow { service }).",
            )
        }

        /**
         * Fails unless every contract on the class path that declares a context [local] serves, and names the service
         * that hosts it, names [local]'s service: the service a peer finds by that name, which would otherwise be
         * another than this one. The failure names [serviceKey], the property that gave the service its name.
         */
        internal fun requireHosted(
            local: Manifest,
            contracts: List<ManifestFragment>,
            serviceKey: String = SERVICE_KEY,
        ) {
            val service = local.service?.name ?: return
            val served = local.contexts.mapTo(HashSet()) { it.name }
            contracts.forEach { contract ->
                val declared = contract.manifest.service?.name ?: return@forEach
                val contexts = contract.manifest.contexts.map { it.name }.filter { it in served }
                configCheck(
                    contexts.isEmpty() || declared == service,
                    serviceKey,
                    service,
                    "Set $serviceKey: $declared, or declare $service in the api module's domain module " +
                        "(wow { service }).",
                ) {
                    "The contract of $contexts (${contract.source}) says the service $declared hosts them, but this " +
                        "service is $service ($serviceKey): peers find it by the name its api module declares."
                }
            }
        }
    }
}

private val contractLogger = KotlinLogging.logger {}
