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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Where the [QuerySchemaCatalog] finds the storage of a read model: the [QueryStorageAdapter] of the query
 * backend that serves it, or `null` when no backend does. The Catalog needs a storage's facts only, never its backend.
 */
@InternalWowApi
fun interface QueryStorageLocator {
    fun storage(ref: QueryModelRef): QueryStorageAdapter?

    @InternalWowApi
    companion object {
        /** Locates no storage: every model of the Catalog is unavailable. */
        @JvmField
        val NONE: QueryStorageLocator = QueryStorageLocator { null }
    }
}

/**
 * The Catalog: compiles the query schema of every read model this instance serves, one
 * provider per [QueryModelRef], with its [compiler] (by default the model sources merged, see
 * [QueryModelCompiler.of]). Each storage only reports its native facts, through the storage adapter [storages]
 * locates. Gateways and point reads read their schema here.
 *
 * A schema follows its storage as the storage was when the schema was first compiled, and keeps it for the node's
 * life: a change made to a store's indexes or mapping outside a deployment (an index added or dropped, a mapping or
 * a `max_result_window` changed in place) is picked up when the node restarts. A schema that has not compiled yet, or
 * whose storage does not exist yet ([QueryModelSchema.provisional]), is compiled again by a later read. A model
 * without a backend has nothing to load: its provider
 * fails every load. Each dataset of [datasets] is compiled as its [QueryModel.DATASET] model, and again when it
 * changes.
 */
@InternalWowApi
class QuerySchemaCatalog(
    private val storages: QueryStorageLocator = QueryStorageLocator.NONE,
    private val compiler: QueryModelCompiler = QueryModelCompiler.of(),
    /** The aggregate types whose names no dataset of [datasets] may take. */
    aggregates: Collection<AggregateType> = emptyList(),
    /**
     * The datasets this Catalog compiles. A dataset occupies a name slot of its context, so
     * it never takes the name of one of [aggregates]: the Catalog refuses such a dataset now and when it joins later.
     * A dataset that joins, changes or leaves drops its compiled schema, so the next reader compiles the current
     * declaration; the Catalog follows [datasets] before any listener registered after it is built, such as the
     * gateways. Compile datasets with [QueryModelCompiler.of]`(datasets = ...)` and locate their storage with
     * `QueryBackendStorages(datasetBindings = ..., datasets = ...)` over the same instance.
     */
    private val datasets: QueryDatasets = QueryDatasets.NONE,
) {
    private val aggregateNames = aggregates.mapTo(HashSet()) { it.context to it.name }
    private val providers = ConcurrentHashMap<QueryModelRef, QueryModelSchemaProvider>()
    private val policyProviders = ConcurrentHashMap<AggregateType, QueryModelSchemaProvider>()

    /** How many changes of [datasets] this Catalog followed: another count means that they changed. */
    private val generation = AtomicLong()

    /** Ends this Catalog's following of [datasets] when closed: for one whose engine could not be built. */
    internal val following: AutoCloseable = if (datasets === QueryDatasets.NONE) AutoCloseable {} else follow()

    private fun follow(): AutoCloseable =
        // Under the lock every change commits in: a dataset that joined between the check of the names and the
        // listener would be checked by neither, and could take an aggregate's name.
        synchronized(datasets) {
            datasets.all.forEach { requireDatasetName(it.name) }
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        if (change is QueryDatasetChange.Added) requireDatasetName(change.dataset.name)
                    }

                    // Also on an addition: a reader may have asked for the name before it was served.
                    override fun apply(change: QueryDatasetChange) {
                        generation.incrementAndGet()
                        providers.remove(QueryModelRef.Dataset(change.dataset.name))
                    }
                },
            )
        }

    private fun requireDatasetName(name: DatasetName) {
        require((name.context to name.name) !in aggregateNames) {
            "Dataset [$name] must not take the name of an aggregate of its context."
        }
    }

    /**
     * The schema provider of [ref], compiled once and shared by every reader. No lock is held while it is created: its
     * storage is a host's code to locate, which may wait for another thread's change of [datasets]. One of a dataset
     * created while they changed is dropped and created again, so none is kept of a dataset as it was.
     */
    fun provider(ref: QueryModelRef): QueryModelSchemaProvider {
        if (ref !is QueryModelRef.Dataset || datasets === QueryDatasets.NONE) {
            return providers[ref] ?: create(ref).let { providers.putIfAbsent(ref, it) ?: it }
        }
        var provider: QueryModelSchemaProvider? = providers[ref]
        while (provider == null) {
            val seen = synchronized(datasets) { generation.get() }
            val created = create(ref)
            provider = synchronized(datasets) {
                if (generation.get() == seen) providers.putIfAbsent(ref, created) ?: created else providers[ref]
            }
        }
        return provider
    }

    /**
     * The snapshot schema [aggregateType]'s query policies are evaluated against when no backend serves its snapshot
     * queries: compiled from its declaration over the in-memory storage's facts, so a state of it can
     * be admitted in memory ([me.ahoo.wow.query.state.SnapshotPolicyGateway]) though it is never queried. It reads no
     * storage.
     */
    @InternalWowApi
    fun policyProvider(aggregateType: AggregateType): QueryModelSchemaProvider =
        policyProviders.computeIfAbsent(aggregateType) {
            compiler.compile(QuerySchemaContext(QueryModelRef.Snapshot(it)), InMemoryQueryStorageAdapter)
        }

    /**
     * [ref] compiled from its declarations over the in-memory storage's facts, as [policyProvider]
     * compiles the snapshot model: what the model refuses of its declarations alone (an alias, a deprecation, an
     * `x-wow-index`, a root of several kinds), reading no storage. A host's start with reads on asks it of the models
     * its query gateways compile (#7725); a real storage's own facts are met where the model is compiled over them, at
     * the first query or where the backend manages its indexes.
     */
    suspend fun declaredSchema(ref: QueryModelRef): QueryModelSchema =
        if (ref is QueryModelRef.Snapshot) {
            policyProvider(ref.type).schema()
        } else {
            compiler.compile(QuerySchemaContext(ref), InMemoryQueryStorageAdapter).schema()
        }

    /** The current schema of [ref]. */
    suspend fun schema(ref: QueryModelRef): QueryModelSchema =
        provider(ref).schema()

    private fun create(ref: QueryModelRef): QueryModelSchemaProvider =
        when (val storage = storages.storage(ref)) {
            null -> UnavailableQueryModelSchemaProvider("No query backend is configured for [$ref].")
            else -> compiler.compile(QuerySchemaContext(ref), storage)
        }
}

/** How the Catalog compiles one read model: from its context and its storage's facts to a schema provider. */
@InternalWowApi
fun interface QueryModelCompiler {
    fun compile(context: QuerySchemaContext, storage: QueryStorageAdapter): QueryModelSchemaProvider

    @InternalWowApi
    companion object {
        /**
         * Merges the declarations of [sources] into the logical model under [sensitivity] and compiles the storage's
         * facts about it. [datasets] supplies each dataset model's fields and record layout, [events] each aggregate's
         * `events` model's: its declaration, its profile and the revision rule of its storage facts.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            sources: List<QuerySchemaSource> = emptyList(),
            sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT,
            datasets: QueryDatasets = QueryDatasets.NONE,
            events: EventsQuerySchemas? = null,
        ): QueryModelCompiler {
            val declared = listOfNotNull(
                datasets.schemaSource.takeUnless { datasets === QueryDatasets.NONE },
                events,
            ).let { sources + it }
            return QueryModelCompiler { context, storage ->
                val eventsRef = context.ref as? QueryModelRef.Events
                val eventsModel = events?.takeIf { eventsRef != null }
                DefaultQueryModelSchemaProvider(
                    context = context,
                    sources = declared,
                    adapter = if (eventsModel != null && eventsRef != null) {
                        eventsModel.adapter(eventsRef.type, storage)
                    } else {
                        storage
                    },
                    profile = if (eventsModel != null && eventsRef != null) {
                        eventsModel.profile(eventsRef.type)
                    } else {
                        datasets.profile(context)
                    },
                    sensitivity = sensitivity,
                )
            }
        }
    }
}
