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
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the [QuerySchemaCatalog] finds the storage of an aggregate model: the [QueryStorageAdapter] of the query
 * backend that serves it, or `null` when no backend does. The Catalog needs a storage's facts only, never its backend.
 */
@InternalWowApi
fun interface QueryStorageLocator {
    fun storage(aggregateType: AggregateType, model: QueryModel): QueryStorageAdapter?

    @InternalWowApi
    companion object {
        /** Locates no storage: every model of the Catalog is unavailable. */
        @JvmField
        val NONE: QueryStorageLocator = QueryStorageLocator { _, _ -> null }
    }
}

/**
 * The Catalog: compiles the query schema of every aggregate model this instance serves, one
 * provider per aggregate type and model, with its [compiler] (by default the model sources merged, see
 * [QueryModelCompiler.of]). Each storage only reports its native facts, through the storage adapter [storages]
 * locates. Gateways and point reads read their schema here.
 *
 * A schema follows its storage as the storage was when the schema was first compiled, and keeps it for the node's
 * life: a change made to a store's indexes or mapping outside a deployment (an index added or dropped, a mapping or
 * a `max_result_window` changed in place) is picked up when the node restarts. A schema that has not compiled yet, or
 * whose storage does not exist yet ([QueryModelSchema.provisional]), is compiled again by a later read. A model
 * without a backend, or whose backend reports an [UnavailableQueryStorageAdapter], has nothing to load: its provider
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
    private val aggregateNames = aggregates.toSet()
    private val providers = ConcurrentHashMap<Pair<AggregateType, QueryModel>, QueryModelSchemaProvider>()
    private val policyProviders = ConcurrentHashMap<AggregateType, QueryModelSchemaProvider>()

    init {
        datasets.all.forEach { requireDatasetName(it.name) }
        if (datasets !== QueryDatasets.NONE) {
            datasets.listen(
                object : QueryDatasetListener {
                    override fun validate(change: QueryDatasetChange) {
                        if (change is QueryDatasetChange.Added) requireDatasetName(change.dataset.name)
                    }

                    // Also on an addition: a reader may have asked for the name before it was served.
                    override fun apply(change: QueryDatasetChange) {
                        providers.remove(change.dataset.name to QueryModel.DATASET)
                    }
                },
            )
        }
    }

    private fun requireDatasetName(name: AggregateType) {
        require(name !in aggregateNames) { "Dataset [$name] must not take the name of an aggregate of its context." }
    }

    /** The schema provider of [aggregateType]'s [model], compiled once and shared by every reader. */
    fun provider(aggregateType: AggregateType, model: QueryModel): QueryModelSchemaProvider =
        providers.computeIfAbsent(aggregateType to model) { create(aggregateType, model) }

    /**
     * The snapshot schema [aggregateType]'s query policies are evaluated against when no backend serves its snapshot
     * queries: compiled from its declaration over the in-memory storage's facts, so a state of it can
     * be admitted in memory ([me.ahoo.wow.query.state.SnapshotPolicyGateway]) though it is never queried. It reads no
     * storage.
     */
    @InternalWowApi
    fun policyProvider(aggregateType: AggregateType): QueryModelSchemaProvider =
        policyProviders.computeIfAbsent(aggregateType) {
            compiler.compile(QuerySchemaContext(it, QueryModel.SNAPSHOT), InMemoryQueryStorageAdapter)
        }

    /**
     * [aggregateType]'s [model] compiled from its declarations over the in-memory storage's facts, as [policyProvider]
     * compiles the snapshot model: what the model refuses of its declarations alone (an alias, a deprecation, an
     * `x-wow-index`, a root of several kinds), reading no storage. A host's start with reads on asks it of the models
     * its query gateways compile (#7725); a real storage's own facts are met where the model is compiled over them, at
     * the first query or where the backend manages its indexes.
     */
    suspend fun declaredSchema(aggregateType: AggregateType, model: QueryModel): QueryModelSchema =
        if (model == QueryModel.SNAPSHOT) {
            policyProvider(aggregateType).schema()
        } else {
            compiler.compile(QuerySchemaContext(aggregateType, model), InMemoryQueryStorageAdapter).schema()
        }

    /** The current schema of [aggregateType]'s [model]. */
    suspend fun schema(aggregateType: AggregateType, model: QueryModel): QueryModelSchema =
        provider(aggregateType, model).schema()

    private fun create(aggregateType: AggregateType, model: QueryModel): QueryModelSchemaProvider =
        when (val storage = storages.storage(aggregateType, model)) {
            null -> UnavailableQueryModelSchemaProvider("No query backend is configured for aggregate[$aggregateType].")
            is UnavailableQueryStorageAdapter -> UnavailableQueryModelSchemaProvider(storage.message)
            else -> compiler.compile(QuerySchemaContext(aggregateType, model), storage)
        }
}

/** How the Catalog compiles one aggregate model: from its context and its storage's facts to a schema provider. */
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
                val eventsModel = events?.takeIf { context.model == QueryModel.EVENTS }
                DefaultQueryModelSchemaProvider(
                    context = context,
                    sources = declared,
                    adapter = eventsModel?.adapter(context.aggregateType, storage) ?: storage,
                    profile = eventsModel?.profile(context.aggregateType) ?: datasets.profile(context),
                    sensitivity = sensitivity,
                )
            }
        }
    }
}
