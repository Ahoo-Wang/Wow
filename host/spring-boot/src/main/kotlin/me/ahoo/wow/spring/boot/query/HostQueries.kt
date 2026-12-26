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
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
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
 * One store's query route for a model: the [store]'s name, its [queries] bindings and optional index management
 * capability, and the index [ddl] that governs whether the host validates or builds its indexes.
 */
@InternalWowApi
class StoreQueryRoute(
    val store: String,
    val queries: StoreQueryBindings,
    val ddl: Ddl,
) {
    /** Whether the host builds and drops indexes on this route: the store manages them and its `ddl` creates. */
    val buildsIndexes: Boolean get() = ddl.creates && queries.indexes != null
}

/**
 * The snapshot query backend of the node: the [bindings] of each aggregate type's backend and storage facts (null when
 * no backend serves the node's snapshots), and, for stores the host manages, each served type's [StoreQueryRoute].
 */
@InternalWowApi
class SnapshotQueryBackend(
    val bindings: QueryBindings<AggregateType>?,
    private val routes: ((AggregateType) -> StoreQueryRoute?)? = null,
) {
    /** Whether the backend queries [type]'s snapshots: their store has a query backend. */
    fun serves(type: AggregateType): Boolean = routes?.let { it(type) != null } ?: (bindings != null)

    /** The host-managed route of [type]'s snapshot queries, or null for an application's own bindings or an unserved type. */
    fun routeOf(type: AggregateType): StoreQueryRoute? = routes?.invoke(type)

    /** The store [type]'s snapshot queries run on, or null when the host does not know it. */
    fun storeOf(type: AggregateType): String? = routeOf(type)?.store

    @InternalWowApi
    companion object {
        /** No backend: the node's snapshots are not queried. */
        @JvmField
        val NONE: SnapshotQueryBackend = SnapshotQueryBackend(null)

        /**
         * The route of each aggregate type's snapshot store: [routeOf] gives it, null when its store has none, whose
         * snapshots are then not [serves]d and have no binding. [NONE] when no type's store has one.
         */
        fun routing(
            types: Collection<AggregateType>,
            routeOf: (AggregateType) -> StoreQueryRoute?,
        ): SnapshotQueryBackend {
            if (types.none { routeOf(it) != null }) {
                return NONE
            }
            return SnapshotQueryBackend(
                bindings = { type -> routeOf(type)?.queries?.binding(type) },
                routes = routeOf,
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
    override fun snapshots(options: StoreQueryOptions): StoreQueryBindings? =
        queries?.let { storage -> StoreQueryBindings { storage.binding(it) } }

    override fun events(options: StoreQueryOptions): StoreQueryBindings? {
        if (!scansEvents) return null
        val scanned = ConcurrentHashMap<String, InMemoryEventQueryStorage>()
        return StoreQueryBindings { key ->
            store.openedLog(key.context)?.let { log ->
                scanned.computeIfAbsent(key.context) { InMemoryEventQueryStorage.of(log) }.binding(key)
            }
        }
    }

    override suspend fun readsReplica(): Boolean = false
}

/**
 * The `events` query backend of the node: the [bindings] of each aggregate type's events backend and storage facts,
 * none for a type no backend serves (its events are then not queried), and, for stores the host manages, each served
 * type's [StoreQueryRoute]. It is not itself [QueryBindings], so that it is never taken for the application's snapshot
 * bindings bean.
 */
@InternalWowApi
class EventQueryBackend(
    private val routes: (AggregateType) -> StoreQueryRoute? = { null },
    val bindings: QueryBindings<AggregateType>,
) {
    /** The binding of [type]'s events backend, or null when none serves them. */
    fun binding(type: AggregateType): QueryBackendBinding<QueryBackend>? = bindings.binding(type)

    /** The host-managed route of [type]'s events queries, or null for an application's own backend or an unserved type. */
    fun routeOf(type: AggregateType): StoreQueryRoute? = routes.invoke(type)

    /** The store [type]'s events queries run on, or null when the host does not know it. */
    fun storeOf(type: AggregateType): String? = routeOf(type)?.store

    @InternalWowApi
    companion object {
        /** No backend: the node's events are not queried. */
        @JvmField
        val NONE: EventQueryBackend = EventQueryBackend { null }

        /** The route of each aggregate type's events store: [routeOf] gives it, null when its store has none. */
        fun routing(routeOf: (AggregateType) -> StoreQueryRoute?): EventQueryBackend = EventQueryBackend(
            routes = routeOf,
            bindings = { type -> routeOf(type)?.queries?.binding(type) },
        )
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
