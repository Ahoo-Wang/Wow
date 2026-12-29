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

package me.ahoo.wow.spring.boot.store

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.store.BackendSelection
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.store.StorePlacements
import me.ahoo.wow.runtime.store.StoreTypes
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.query.MemoryQueries
import me.ahoo.wow.spring.boot.transport.PortProviders
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.beans.factory.config.NamedBeanHolder
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A store in memory (`memory`): for one node, whose data does not outlive it. Each context's snapshots come from
 * [snapshotsOf], an [InMemorySnapshotStore] unless a test wraps it. With [queries] (`wow.query.memory.enabled`, on
 * unless false), every snapshot written is also written there, the in-memory reference query backend the snapshot queries read.
 * Its logs are scanned in memory for the `events` queries unless [scansEvents] is false (`wow.query.memory.enabled`).
 */
internal class MemoryStore(
    config: StoreConfig,
    val queries: InMemoryQueryStorage? = null,
    private val snapshotsOf: (context: String) -> SnapshotStore = { InMemorySnapshotStore() },
    scansEvents: Boolean = true,
) : Store(config) {
    override val location: Any get() = this

    override val durable: Boolean get() = false

    override suspend fun probe() = Unit

    private val memoryQueries = MemoryQueries(this, queries, scansEvents).takeIf { queries != null || scansEvents }

    private val openedLogs = CopyOnWriteArrayList<InMemoryEventLog>()

    /** The place of a type's history is the store: each has its own memory. */
    private val heldLogs = object : HeldLogs {
        override suspend fun placeOf(type: AggregateType): Any? {
            val log = openedLog(type.context)?.accessWalks
            return this@MemoryStore.takeIf {
                log?.aggregates(type, after = null, limit = 1)?.refs.orEmpty().isNotEmpty()
            }
        }

        override suspend fun types(): Set<AggregateType> =
            openedLogs.flatMapTo(LinkedHashSet()) { it.recordedTypes() }

        override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
            (openedLog(type.context) as? InMemoryEventLog)?.outside(type, tenant)
    }

    /**
     * Its queries ([MemoryQueries]): its snapshots when they are queried ([queries]), its logs when it scans them. And
     * the logs it holds ([HeldLogs]).
     */
    override fun <F : Any> facet(type: Class<F>): F? = when (type) {
        StoreQueries::class.java -> memoryQueries?.let(type::cast)
        HeldLogs::class.java -> type.cast(heldLogs)
        else -> null
    }

    override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

    override fun openLeases(): Opened<LeaseStore> = Opened.of(InMemoryLeaseStore(config.clock))

    override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

    override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

    override fun openLog(context: String, partitions: Int): Opened<EventLog> =
        Opened.of(InMemoryEventLog(partitions, context).also { openedLogs += it })

    override fun openSnapshots(context: String): Opened<SnapshotStore> =
        Opened.of(snapshotsOf(context).let { store -> queries?.let { QueriedSnapshotStore(store, it) } ?: store })

    override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())
}

/**
 * The memory stores' provider, built into the host: their snapshots queryable when [memoryQueries]
 * (`wow.query.memory.enabled`, on unless false).
 */
internal class MemoryStoreProvider(private val memoryQueries: Boolean = false) : StoreProvider {
    override val type: String = StoreTypes.MEMORY

    override val requirement: String = "nothing"

    /** Never what `wow.backend=auto` takes: a node in memory loses what it committed when it stops. */
    override fun available(config: StoreConfig): Boolean = false

    override fun open(config: StoreConfig): Store =
        MemoryStore(config, queries = InMemoryQueryStorage().takeIf { memoryQueries }, scansEvents = memoryQueries)
}

/** A snapshot store that also writes each snapshot it writes into [queries], the snapshot queries' storage. */
internal class QueriedSnapshotStore(private val store: SnapshotStore, private val queries: InMemoryQueryStorage) :
    SnapshotStore by store {
    override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome =
        store.save(snapshot).also { outcome -> if (outcome.written) queries.save(snapshot) }

    override suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> =
        store.saveAll(snapshots).also { outcomes ->
            outcomes.forEachIndexed { index, outcome -> if (outcome.written) queries.save(snapshots[index]) }
        }

    /** The store's rebuild control plane, whose rewrites and retracts reach [queries] too. */
    override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by store.rebuilds {
        override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean =
            store.rebuilds.rewrite(snapshot, before).also { written -> if (written) queries.rewrite(snapshot) }

        override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
            val retracted = store.rebuilds.retract(ref, before, snapshot)
            if (retracted) {
                queries.retract(ref, snapshot)
                // A save may have landed in the store, and reached the queries, between the two: the retract above then
                // took it out of the queries again. What the store holds now goes back in, unless a newer one is there.
                store.load(ref)?.let(queries::save)
            }
            return retracted
        }
    }
}

/** Opens the node's store instances through the store providers ([StoreProviders]). */
internal object StoreInstances {
    private val logger = KotlinLogging.logger {}

    /**
     * The stores of `wow.stores`, by name, each opened by the provider of its `type`; when it names none, the one store
     * `wow.backend` selects ([BackendSelection]), named [ContextBackends.DEFAULT_STORE]. Each store is given the options
     * its provider declares ([StoreProvider.options]): the `wow.<type>.<key>` settings of its type, then its own
     * (`wow.stores.<name>.<key>`, every key but the host's [StoreProperties.RESERVED]), each read by [settings] of
     * its prefix,
     * a setting its provider does not declare failing the start, naming the ones it does. It is given the application's beans as [resources],
     * `wow.ddl` unless it names its own, the tails' polling, the [service], the node's [clock] and the [observer] it
     * tells what it meets ([StoreConfig.observer]). `wow.backend=auto`
     * without a durable backend opens a store in memory only with a [memoryOptIn] ([BackendSelection.memoryOptIn]),
     * and fails otherwise; with it, the node runs for development, and each store is told so
     * ([StoreConfig.development]).
     */
    fun open(
        properties: WowProperties,
        providers: StoreProviders,
        resources: StoreResources,
        service: String = "",
        memoryOptIn: String? = null,
        clock: Clock = Clock.systemUTC(),
        settings: ProviderSettingsSource,
        observer: Observer = Observer.NONE,
    ): Map<String, Store> {
        val polling = configured("wow.log") { properties.log.tailPolling() }
        fun open(name: String, type: String, store: StoreProperties?, key: String): Store {
            val provider = providers.of(type, key)
            val config = StoreConfig(
                name = name,
                type = type,
                ddl = store?.ddl ?: properties.ddl,
                options = optionsOf(provider, settings, "wow.$type", name.takeIf { store != null }),
                polling = polling,
                service = service,
                resources = resources,
                development = memoryOptIn != null,
                clock = clock,
                observer = observer,
            )
            return provider.open(config)
        }
        if (properties.stores.isEmpty()) {
            val name = ContextBackends.DEFAULT_STORE
            val type = BackendSelection.select(
                properties.backend,
                providers.stores,
                resources,
                memoryOptIn,
            ) { provider -> settings.options("wow.${provider.type}", provider.options) }
            return mapOf(name to open(name, type, null, "wow.backend"))
        }
        configCheck(
            StoreTypes.of(properties.backend) == StoreTypes.AUTO,
            "wow.backend",
            properties.backend,
            "Give each store of wow.stores its type, and leave wow.backend unset.",
        ) { "wow.backend is ${properties.backend}, but wow.stores names the stores." }
        // Each store recorded as it is opened: one failing to open closes those opened before it ([Closing]).
        val opened = LinkedHashMap<String, Store>()
        Closing.onFailure(opened.values) {
            properties.stores.forEach { (name, store) ->
                val key = storeKey(name)
                val type = StoreTypes.of(
                    configNotNull(
                        store.type?.takeIf { it.isNotBlank() },
                        "$key.type",
                        "Set it to one of ${providers.types}."
                    ) {
                        "$key.type is not set."
                    },
                )
                configCheck(type != StoreTypes.AUTO, "$key.type", type, "Name the type: one of ${providers.types}.") {
                    "$key.type is auto, which only wow.backend may be."
                }
                opened[name] = open(name, type, store, "$key.type")
            }
        }
        return opened
    }

    /**
     * The node's backends over [stores], opened in this order: each aggregate type of [types] placed as [placements]
     * say ([StoreLayout]), its logs of [partitions] partitions, or null for the count each was created with
     * ([HostBackends.of]). They own the stores from then on ([HostBackends.close]); a layout that fails closes them
     * ([Closing]). A log or snapshots in memory is logged as a warning.
     */
    fun backends(
        stores: Map<String, Store>,
        placements: StorePlacements,
        types: List<AggregateType>,
        partitions: Int?,
    ): HostBackends = Closing.onFailure(stores.values) {
        val layout = StoreLayout.of(placements, stores, types)
        val memory = (layout.logStores + layout.snapshotStores).filterNot { stores.getValue(it).durable }
        if (memory.isNotEmpty()) {
            logger.warn {
                "Wow keeps data in memory on the stores $memory (wow.backend=memory, a store of type memory, or no " +
                    "DataSource or MongoClient backs it in a profile of wow.dev-profiles): it does not outlive the " +
                    "node, and serves one node only."
            }
        }
        HostBackends.of(stores, layout, partitions)
    }

    /**
     * The options of a store of [provider]'s type: those of its type ([type], `wow.<type>.*`) its provider declares for
     * every store of the type, under the store's own (`wow.stores.<store>.*`, a map option's keys one by one), each
     * read in every form Spring binds ([ProviderSettingsSource]). A key of the store that names no option of its
     * provider, in any of those forms, nor one the host reserves ([StoreProperties.RESERVED]), fails, naming it and
     * the declared options.
     */
    private fun optionsOf(
        provider: StoreProvider,
        settings: ProviderSettingsSource,
        type: String,
        store: String?,
    ): Map<String, String> {
        val typeOptions = settings.options(type, provider.options)
        if (store == null) {
            return typeOptions
        }
        val key = storeKey(store)
        settings.keys(key).firstOrNull { own ->
            !StoreProperties.isReserved(own) && provider.options.none { PortProviders.names(own, it) }
        }?.let { own ->
            throw WowConfigurationException(
                "$key.$own",
                null,
                "$key.$own is not an option of the ${provider.type} stores.",
                "Set only the options of the ${provider.type} stores: ${provider.options.map { it.key }.sorted()}.",
            )
        }
        return typeOptions + settings.options(key, provider.options, ProviderOption.Scope.entries)
    }
}

/**
 * Spring Boot's map-binding key for store [name]: `wow.stores.[<name>]` when [name] holds a dot, `wow.stores.<name>`
 * otherwise (#9184).
 */
internal fun storeKey(name: String): String =
    if ('.' in name) "wow.stores.[$name]" else "wow.stores.$name"

/** The ddl configuration key for [store] under [wow]: the store's own key when set, else `wow.ddl` (#9184). */
internal fun storeDdlKey(wow: WowProperties?, store: String?): String =
    if (store != null && wow?.stores?.get(store)?.ddl != null) "${storeKey(store)}.ddl" else "wow.ddl"

/**
 * The application's beans as the resources that the bean named [user] opens its stores, Sinks or transport over (a
 * `DataSource`, a `MongoClient`), and closes them before the context ends. Each bean it gives is declared a dependency of
 * [user], so Spring destroys [user] first, and so closes nothing over a resource already closed, whichever of the two
 * it created first.
 */
internal class BeanStoreResources(
    private val beanFactory: ConfigurableListableBeanFactory,
    private val user: String,
) : StoreResources {
    override fun has(type: Class<*>): Boolean = beanFactory.getBeanNamesForType(type).isNotEmpty()

    override fun <T : Any> resource(type: Class<T>, name: String?, key: String): T {
        val resource = if (name.isNullOrBlank()) {
            configCheck(has(type), key, null, "Set it, or declare a ${type.simpleName} bean.") {
                "$key is not set, and there is no ${type.simpleName} bean."
            }
            beanFactory.resolveNamedBean(type)
        } else {
            configCheck(
                beanFactory.containsBean(name) && beanFactory.isTypeMatch(name, type),
                key,
                name,
                "Name a ${type.simpleName} bean.",
            ) { "$key names $name, which is no ${type.simpleName} bean." }
            NamedBeanHolder(name, beanFactory.getBean(name, type))
        }
        beanFactory.registerDependentBean(resource.beanName, user)
        return resource.beanInstance
    }
}

/** The `wow.<type>.<key>` settings the providers of the node declare for every instance of their type. */
internal object ProviderOptionKeys {
    /** The [ProviderOption.Scope.TYPE] options of each provider type, each with its key, `wow.<type>.<key>`. */
    fun of(providers: List<Pair<String, List<ProviderOption<*>>>>): List<Pair<String, ProviderOption<*>>> =
        providers.flatMap { (type, options) ->
            options.filter { it.scope == ProviderOption.Scope.TYPE }.map { "wow.$type.${it.key}" to it }
        }
}
