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

package me.ahoo.wow.spring.boot.query

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.http.read.CommittedStateReads
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.events.UnpinnedEvents
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.store.EventStoreQueries
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.query.store.SnapshotStoreQueries
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.WritePressure
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.AGGREGATE_KEY_FIX
import me.ahoo.wow.spring.boot.store.MemoryStore
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import java.util.concurrent.ConcurrentHashMap

/**
 * The snapshot query backend of the node: the [bindings] of each aggregate type's backend and storage facts (null when
 * no backend serves the node's snapshots), and, for a backend the host manages, how it [prepare]s an aggregate's
 * storage and [manages][manageIndexes] its `x-wow-index` indexes and those of its access attributes at startup.
 */
@InternalWowApi
class SnapshotQueryBackend(
    val bindings: QueryBindings<AggregateType>?,
    private val prepare: (AggregateType) -> Unit = {},
    private val indexes: ((AggregateType, QueryIndexPlan) -> QueryIndexReport)? = null,
    /** Whether the backend queries [AggregateType]'s snapshots: every type's, when it has [bindings]. */
    private val serves: (AggregateType) -> Boolean = { bindings != null },
    /** The store whose query bulkhead [AggregateType]'s snapshot queries run under; none for the application's own. */
    private val store: (AggregateType) -> String? = { null },
    /** What stands of a type's planned indexes, changing nothing ([SnapshotStoreQueries.inspectIndexes]). */
    private val inspect: ((AggregateType, QueryIndexPlan) -> QueryIndexReport)? = null,
    /** The drop of a type's managed indexes its plan does not name ([SnapshotStoreQueries.dropUnplannedIndexes]). */
    private val drop: ((AggregateType, QueryIndexPlan) -> List<String>)? = null,
    /** The index `ddl` of the store of [AggregateType]'s snapshot queries: whether the host builds its indexes. */
    private val ddl: (AggregateType) -> Ddl = { Ddl.AUTO },
) {
    /** Whether the host manages this backend's indexes; an application's own backend manages its own. */
    val managesIndexes: Boolean get() = bindings != null && indexes != null

    /** Whether the backend queries [type]'s snapshots: their store has a query backend. */
    fun serves(type: AggregateType): Boolean = serves.invoke(type)

    /** Makes sure [type]'s storage exists, so its facts are the storage's own. */
    fun prepare(type: AggregateType) = prepare.invoke(type)

    /** The store [type]'s snapshot queries run on, or null when the host does not know it. */
    fun storeOf(type: AggregateType): String? = store.invoke(type)

    /** Manages [plan], [type]'s indexes planned on its query model, as the `ddl` of its store says. */
    fun manageIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
        indexes?.invoke(type, plan) ?: QueryIndexReport.NONE

    /** What stands of [plan], [type]'s planned indexes, changing nothing. */
    fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
        inspect?.invoke(type, plan) ?: QueryIndexReport.NONE

    /** Drops [type]'s managed indexes [plan] does not name, once it stands: their names. */
    fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan): List<String> =
        drop?.invoke(type, plan).orEmpty()

    /** The index `ddl` of the store of [type]'s snapshot queries. */
    fun ddlOf(type: AggregateType): Ddl = ddl.invoke(type)

    @InternalWowApi
    companion object {
        /** No backend: the node's snapshots are not queried. */
        @JvmField
        val NONE: SnapshotQueryBackend = SnapshotQueryBackend(null)

        /** The snapshot queries of one store ([StoreQueries.snapshots]), opened with the index [ddl], as a backend. */
        fun of(queries: SnapshotStoreQueries, ddl: Ddl = Ddl.AUTO): SnapshotQueryBackend = SnapshotQueryBackend(
            bindings = queries,
            prepare = queries::prepare,
            indexes = queries::manageIndexes.takeIf { queries.managesIndexes },
            inspect = queries::inspectIndexes.takeIf { queries.managesIndexes },
            drop = queries::dropUnplannedIndexes.takeIf { queries.managesIndexes },
            ddl = { ddl },
        )

        /**
         * The backend of each aggregate type's snapshot store, [storeOf]: [backendOf] gives it, null
         * when its store has none, whose snapshots are then not [serves]d and have no binding. [NONE] when no type's
         * store has one.
         */
        fun routing(
            types: Collection<AggregateType>,
            storeOf: (AggregateType) -> String? = { null },
            backendOf: (AggregateType) -> SnapshotQueryBackend?,
        ): SnapshotQueryBackend {
            if (types.none { backendOf(it) != null }) {
                return NONE
            }
            return SnapshotQueryBackend(
                bindings = { type -> backendOf(type)?.bindings?.binding(type) },
                prepare = { type -> backendOf(type)?.prepare(type) },
                indexes = { type, plan -> backendOf(type)?.manageIndexes(type, plan) ?: QueryIndexReport.NONE },
                serves = { type -> backendOf(type)?.serves(type) == true },
                store = { type -> storeOf(type)?.takeIf { backendOf(type) != null } },
                inspect = { type, plan -> backendOf(type)?.inspectIndexes(type, plan) ?: QueryIndexReport.NONE },
                drop = { type, plan -> backendOf(type)?.dropUnplannedIndexes(type, plan).orEmpty() },
                ddl = { type -> backendOf(type)?.ddlOf(type) ?: Ddl.NONE },
            )
        }
    }
}

/**
 * The queries of a store in memory, its [StoreQueries] facet: its snapshots from the in-memory reference query
 * backend it was given ([MemoryStore.queries]), when it was given one, and its logs scanned in memory
 * ([InMemoryEventQueryStorage.of]) for the `events` model, when it [scansEvents]; `wow.query.memory.enabled` false
 * turns both off.
 */
internal class MemoryQueries(
    private val store: Store,
    private val queries: InMemoryQueryStorage?,
    private val scansEvents: Boolean,
) : StoreQueries {
    override fun snapshots(options: StoreQueryOptions): SnapshotStoreQueries? = queries?.let { storage ->
        object : SnapshotStoreQueries {
            override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> = storage.binding(key)

            // Memory holds no index: it manages none ([managesIndexes] false).
            override fun manageIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

            override fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

            override fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan) = emptyList<String>()
        }
    }

    override fun events(options: StoreQueryOptions): EventStoreQueries? {
        if (!scansEvents) return null
        val scanned = ConcurrentHashMap<String, InMemoryEventQueryStorage>()
        return object : EventStoreQueries {
            override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? =
                store.openedLog(key.context)?.let { log ->
                    scanned.computeIfAbsent(key.context) { InMemoryEventQueryStorage.of(log) }.binding(key)
                }

            // Memory holds no index: it manages none ([managesIndexes] false).
            override fun manageIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

            override fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

            override fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan) = emptyList<String>()
        }
    }
}

/**
 * The `events` query backend of the node: the [bindings] of each aggregate type's events backend and
 * storage facts, none for a type no backend serves (its events are then not queried), and the [store] its queries run
 * on, null for the application's own backend. For a store whose events queries manage indexes
 * ([me.ahoo.wow.query.store.EventStoreQueries]), how it [prepare]s a type's log and [manages][manageIndexes] the indexes of
 * its access attributes at startup. It is not itself [QueryBindings], so that it is never taken for the application's
 * snapshot bindings bean.
 */
@InternalWowApi
class EventQueryBackend(
    private val store: (AggregateType) -> String? = { null },
    private val prepare: (AggregateType) -> Unit = {},
    private val indexes: ((AggregateType, QueryIndexPlan) -> QueryIndexReport)? = null,
    /** Whether the store of [AggregateType]'s events queries manages their indexes, of those [indexes] serves: all. */
    private val manages: (AggregateType) -> Boolean = { true },
    /** What stands of the indexes of a type's access attributes on its log, changing nothing. */
    private val inspect: ((AggregateType, QueryIndexPlan) -> QueryIndexReport)? = null,
    /** The drop of the managed indexes of a type's log its plan does not name. */
    private val drop: ((AggregateType, QueryIndexPlan) -> List<String>)? = null,
    /** The index `ddl` of the store of [AggregateType]'s events queries: whether the host builds its indexes. */
    private val ddl: (AggregateType) -> Ddl = { Ddl.AUTO },
    val bindings: QueryBindings<AggregateType>,
) {
    /** Whether the host manages this backend's indexes; an application's own backend manages its own. */
    val managesIndexes: Boolean get() = indexes != null

    /**
     * Whether the host manages the indexes of [type]'s log: its events queries run on a store that manages them, not
     * an index a Sink writes (Elasticsearch's), whose mapping indexes the attributes itself.
     */
    fun managesIndexes(type: AggregateType): Boolean = managesIndexes && manages(type)

    /** The binding of [type]'s events backend, or null when none serves them. */
    fun binding(type: AggregateType): QueryBackendBinding<QueryBackend>? = bindings.binding(type)

    /** The store [type]'s events queries run on, or null when the host does not know it. */
    fun storeOf(type: AggregateType): String? = store.invoke(type)

    /** Makes sure [type]'s log exists, so an index has a table or a collection to be on. */
    fun prepare(type: AggregateType) = prepare.invoke(type)

    /** Manages [plan], the indexes of [type]'s access attributes on its `events` model, as its store's `ddl` says. */
    fun manageIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
        indexes?.invoke(type, plan) ?: QueryIndexReport.NONE

    /** What stands of [plan], the indexes of [type]'s access attributes on its log, changing nothing. */
    fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport =
        inspect?.invoke(type, plan) ?: QueryIndexReport.NONE

    /** Drops the managed indexes of [type]'s log [plan] does not name, once it stands: their names. */
    fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan): List<String> =
        drop?.invoke(type, plan).orEmpty()

    /** The index `ddl` of the store of [type]'s events queries. */
    fun ddlOf(type: AggregateType): Ddl = ddl.invoke(type)

    @InternalWowApi
    companion object {
        /** No backend: the node's events are not queried. */
        @JvmField
        val NONE: EventQueryBackend = EventQueryBackend { null }
    }
}

/**
 * The stores the `events` queries of the aggregate types run on (one events backend per aggregate
 * type, chosen by configuration as its other stores are).
 */
internal object HostEventStores {
    /**
     * The aggregate types whose `wow.aggregates.[<context>.<aggregate>].query.events.store` names a store, each with
     * that store, one of [stores]; any other type's events are queried on its log store.
     */
    fun configured(properties: WowProperties?, stores: Set<String>): Map<AggregateType, String> =
        properties?.aggregates.orEmpty().mapNotNull { (key, aggregate) ->
            val store = aggregate.query.events.store ?: return@mapNotNull null
            val context = key.substringBefore('.', "")
            val name = key.substringAfter('.', "")
            configCheck(context.isNotBlank() && name.isNotBlank(), "wow.aggregates.[$key]", key, AGGREGATE_KEY_FIX) {
                "wow.aggregates.[$key] names no aggregate type."
            }
            configCheck(
                store in stores,
                "wow.aggregates.[$key].query.events.store",
                store,
                "Name one of the stores of wow.stores: $stores.",
            ) { "wow.aggregates.[$key].query.events.store is $store, which is none of the stores." }
            AggregateType(context, name) to store
        }.toMap()
}

/**
 * What the host gives `wow-query`'s query bounds ([me.ahoo.wow.query.store.QueryStores]): each store's
 * write pressure as the node measures it, and whether an aggregate type's events queries that name no aggregate run.
 */
internal object HostQueryBulkheads {
    /**
     * The write pressure of [store], read at each sample: its appends' latency as the started [node] measures it, when
     * a log of the node is on it, and the callers waiting for a connection of its pool, when it says. Without a
     * started node (not built yet, or stopped), its appends give none.
     */
    fun pressureOf(node: () -> ServiceNode?, name: String, store: Store?): WritePressure {
        val pool = store?.facet<StorePool>()
        return WritePressure {
            val latency = (node()?.writePressure(name) ?: WritePressure.NONE).sample()
            pool?.let { latency.waiting(it.waitingForConnection() ?: 0) } ?: latency
        }
    }

    /**
     * Whether [type]'s events queries that name no aggregate run: its
     * `wow.aggregates.[<context>.<aggregate>].query.events.unpinned`, else that of its events [store], else [global].
     */
    fun unpinned(
        type: AggregateType,
        store: String?,
        global: UnpinnedEvents,
        properties: WowProperties?,
    ): UnpinnedEvents = properties?.aggregates?.get("${type.context}.${type.name}")?.query?.events?.unpinned
        ?: store?.let { properties?.stores?.get(it)?.query?.events?.unpinned }
        ?: global
}

/**
 * The node whose write pressure the stores' query bounds adapt to ([HostQueryBulkheads.pressureOf]), taken once the
 * context has built every singleton. The bounds cannot take the node as a parameter: the node is built with the
 * gate its state rebuilds replay under ([me.ahoo.wow.runtime.state.ReplayGate]), which is built over them.
 */
@InternalWowApi
class HostQueryNode(private val nodes: ObjectProvider<ServiceNode>) : SmartInitializingSingleton {
    @Volatile
    private var node: ServiceNode? = null

    /** The node once it started and until it stopped; null before it is built, before it starts and once it stopped. */
    fun started(): ServiceNode? = node?.takeIf {
        it.state == ServiceNode.State.RUNNING || it.state == ServiceNode.State.STOPPING
    }

    override fun afterSingletonsInstantiated() {
        node = nodes.ifAvailable
    }
}

/** The node's own in-process queries, bounded by [properties]' in-process list size and stream chunks. */
internal fun inProcessQueryApi(
    engine: QueryEngine,
    models: List<AggregateModel<*>>,
    reads: ObjectProvider<StateReads>,
    properties: QueryProperties,
    statusOverrides: Map<String, Int>,
): InProcessQueryApi = InProcessQueryApi(
    engine,
    ReadModels(
        models.map { model ->
            ReadModels.Model(model.type, model.stateType) { name -> model.findEventType(name)?.type }
        },
    ),
    // The public port's bridge, so that a read of a minimum version answers in process as over HTTP.
    latest = CommittedStateReads { reads.ifAvailable ?: StateReads.NONE },
    defaultListSize = properties.budgets.inProcess.defaultListSize,
    chunkSize = properties.stream.chunkSize,
    statusOverrides = statusOverrides,
)
