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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedList
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.ListResult
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.admission.under
import me.ahoo.wow.query.backend.PositionedRecord
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyEnforcement
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ReadDeniedException
import me.ahoo.wow.query.policy.allows
import me.ahoo.wow.query.policy.authorizeOrThrow
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap

/**
 * The query gateway of one dataset: the [QueryGateway] operations (`single`, `list`, `paged`, `cursor`, `count`,
 * `aggregate`, `describe`), each with its explicit [QueryCaller][me.ahoo.wow.query.QueryCaller], admitted against the
 * dataset's schema with the same filters, policies, budgets and masking as an
 * aggregate's snapshots. Its [aggregateType] is the dataset's name.
 */
@InternalWowApi
interface DatasetQueryGateway : QueryGateway {
    val dataset: QueryDataset
}

/** A [DatasetQueryGateway] over [backend], admitting against the schema [schemaProvider] compiles. */
@InternalWowApi
@OptIn(WowSpi::class)
class DefaultDatasetQueryGateway private constructor(
    override val dataset: QueryDataset,
    private val delegate: DefaultQueryGateway,
    private val policyResolver: DatasetPolicyResolver,
) : DatasetQueryGateway, QueryGateway by delegate {
    constructor(
        dataset: QueryDataset,
        backend: QueryBackend,
        schemaProvider: QueryModelSchemaProvider,
        filters: List<QueryFilter> = emptyList(),
        policies: List<QueryPolicy> = emptyList(),
        observer: QueryObserver = QueryObserver.NONE,
        entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
        policyResolver: DatasetPolicyResolver = DatasetPolicyResolver.ALLOW_ALL,
    ) : this(
        dataset = dataset,
        delegate = DefaultQueryGateway(
            dataset.name,
            backend,
            schemaProvider,
            filters,
            if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) {
                policies
            } else {
                policies + DatasetPolicyEnforcement.ROW_FILTER_POLICY
            },
            observer,
            entryPolicy,
            model = QueryModel.DATASET,
            authorizer = authorizer,
        ),
        policyResolver = policyResolver,
    ) {
        require(backend.aggregateType == dataset.name) {
            "The backend of [${backend.aggregateType}] does not serve dataset [${dataset.name}]."
        }
    }

    private suspend fun <T> withPolicy(
        operation: QueryType,
        query: Any,
        caller: QueryCaller,
        block: suspend (DatasetPolicyDecision) -> T,
    ): T {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return block(DatasetPolicyDecision.ALLOW)
        val decision = DatasetPolicyEnforcement.evaluate(policyResolver, dataset, operation, caller)
        DatasetPolicyEnforcement.validateQuery(query, decision, dataset)
        val rowFilter = DatasetPolicyEnforcement.compileRowFilter(decision, dataset)
        return withContext(DatasetPolicyEnforcement.ActiveRowFilter(rowFilter)) { block(decision) }
    }

    override suspend fun single(query: SingleQuery, caller: QueryCaller): ObjectNode? =
        withPolicy(QueryType.SINGLE, query, caller) { decision ->
            delegate.single(query, caller)?.let { DatasetPolicyEnforcement.applyColumnActions(it, decision, dataset) }
        }

    override fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode> {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return delegate.list(query, caller)
        return flow {
            val decision = DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.LIST, caller)
            DatasetPolicyEnforcement.validateQuery(query, decision, dataset)
            val rowFilter = DatasetPolicyEnforcement.compileRowFilter(decision, dataset)
            emitAll(
                delegate.list(query, caller)
                    .flowOn(DatasetPolicyEnforcement.ActiveRowFilter(rowFilter))
                    .map { DatasetPolicyEnforcement.applyColumnActions(it, decision, dataset) },
            )
        }
    }

    override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult =
        withPolicy(QueryType.LIST, query, caller) { decision ->
            val result = delegate.listResult(query, caller)
            if (decision.columnActions.isEmpty()) {
                result
            } else {
                result.copy(
                    list = result.list.map { DatasetPolicyEnforcement.applyColumnActions(it, decision, dataset) },
                )
            }
        }

    override fun stream(
        query: ListQuery,
        caller: QueryCaller,
        after: String?,
        chunkSize: Int,
    ): Flow<PositionedRecord> {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return delegate.stream(query, caller, after, chunkSize)
        return flow {
            val decision = DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.LIST, caller)
            DatasetPolicyEnforcement.validateQuery(query, decision, dataset)
            val rowFilter = DatasetPolicyEnforcement.compileRowFilter(decision, dataset)
            emitAll(
                delegate.stream(query, caller, after, chunkSize)
                    .flowOn(DatasetPolicyEnforcement.ActiveRowFilter(rowFilter))
                    .map { positioned ->
                        PositionedRecord(
                            DatasetPolicyEnforcement.applyColumnActions(positioned.record, decision, dataset),
                            positioned.position,
                        )
                    },
            )
        }
    }

    override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
        withPolicy(QueryType.PAGED, query, caller) { decision ->
            val page = delegate.paged(query, caller)
            if (decision.columnActions.isEmpty()) {
                page
            } else {
                page.copy(list = page.list.map { DatasetPolicyEnforcement.applyColumnActions(it, decision, dataset) })
            }
        }

    override suspend fun cursor(query: CursorQuery, caller: QueryCaller): CursorPage<ObjectNode> =
        withPolicy(QueryType.CURSOR, query, caller) { decision ->
            val page = delegate.cursor(query, caller)
            if (decision.columnActions.isEmpty()) {
                page
            } else {
                page.copy(list = page.list.map { DatasetPolicyEnforcement.applyColumnActions(it, decision, dataset) })
            }
        }

    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
        withPolicy(QueryType.COUNT, query, caller) { decision ->
            val result = delegate.count(query, caller)
            val min = decision.minGroupCount
            if (min != null && min > 1 && result.count in 1L until min.toLong()) {
                CountResult(0L, exact = false)
            } else {
                result
            }
        }

    override fun aggregate(query: AggregationQuery, caller: QueryCaller): Flow<ObjectNode> {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return delegate.aggregate(query, caller)
        return flow {
            val decision = DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.AGGREGATION, caller)
            DatasetPolicyEnforcement.validateQuery(query, decision, dataset)
            val rowFilter = DatasetPolicyEnforcement.compileRowFilter(decision, dataset)
            val plan = DatasetPolicyEnforcement.enforceKAnonymity(query, decision.minGroupCount)
            val minK = decision.minGroupCount?.takeIf { it > 1 }?.toLong()
            emitAll(
                delegate.aggregate(plan.query, caller)
                    .flowOn(DatasetPolicyEnforcement.ActiveRowFilter(rowFilter))
                    .mapNotNull { row ->
                        val count = plan.countAlias?.let { row.get(it)?.asLong() }
                        if (minK != null && count != null && count < minK) {
                            null
                        } else {
                            if (plan.stripAlias != null) row.remove(plan.stripAlias)
                            row
                        }
                    },
            )
        }
    }

    override suspend fun describe(entry: QueryEntry, caller: QueryCaller, defaultListSize: Int?): QueryModelDescriptor {
        val decision = DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.DESCRIBE, caller)
        val base = delegate.describe(entry, caller, defaultListSize)
        return DatasetPolicyEnforcement.applyDescriptor(base, decision)
    }

    override suspend fun allowsDescribe(caller: QueryCaller): Boolean {
        if (!delegate.allowsDescribe(caller)) return false
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return true
        return try {
            DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.DESCRIBE, caller)
            true
        } catch (_: ReadDeniedException) {
            false
        }
    }
}

/**
 * The gateways of the datasets a node serves, by dataset name, following [QueryDatasets]: a dataset that joins or
 * changes gets a new gateway, one that leaves loses its own.
 */
@InternalWowApi
class DatasetQueryGateways(gateways: Collection<DatasetQueryGateway>) {
    private val byName = ConcurrentHashMap(gateways.associateBy { it.dataset.name })

    init {
        require(byName.size == gateways.size) { "Dataset gateways must have unique names." }
    }

    val all: Collection<DatasetQueryGateway>
        get() = byName.values

    /** The gateway of [name], or `null` when this node serves no such dataset. */
    operator fun get(name: AggregateType): DatasetQueryGateway? = byName[name]

    @InternalWowApi
    companion object {
        @JvmField
        val NONE: DatasetQueryGateways = DatasetQueryGateways(emptyList())

        /**
         * The gateways of [datasets], each [create]d for its dataset, now and whenever one joins or changes; a dataset
         * that is [unavailable][QueryDataset.unavailable] gets one that answers every query with why.
         * [requireServable] refuses a dataset no gateway can be made for (no backend serves its binding, say) before
         * it joins. A gateway is created once the change is applied, so it reads the schema of the declaration it
         * serves: build this after the Catalog that follows the same [datasets].
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            datasets: QueryDatasets,
            requireServable: (QueryDataset) -> Unit = {},
            create: (QueryDataset) -> DatasetQueryGateway,
        ): DatasetQueryGateways =
            build(datasets, requireServable, ReadAuthorizer.ALLOW_ALL, DatasetPolicyResolver.ALLOW_ALL, create)

        @OptIn(WowSpi::class)
        private fun build(
            datasets: QueryDatasets,
            requireServable: (QueryDataset) -> Unit,
            authorizer: ReadAuthorizer,
            policyResolver: DatasetPolicyResolver,
            create: (QueryDataset) -> DatasetQueryGateway,
        ): DatasetQueryGateways {
            val served = { dataset: QueryDataset ->
                if (dataset.unavailable == null) {
                    create(dataset)
                } else {
                    UnavailableDatasetQueryGateway(dataset, authorizer, policyResolver)
                }
            }
            datasets.all.forEach(requireServable)
            val gateways = DatasetQueryGateways(datasets.all.map(served))
            if (datasets === QueryDatasets.NONE) return gateways
            datasets.listen(
                object : QueryDatasetListener {
                    override fun prepare(change: QueryDatasetChange): () -> Unit {
                        val name = change.dataset.name
                        return when (change) {
                            is QueryDatasetChange.Removed -> ({ gateways.byName.remove(name) })
                            else -> {
                                requireServable(change.dataset)
                                ({ gateways.byName[name] = served(change.dataset) })
                            }
                        }
                    }

                    override fun apply(change: QueryDatasetChange) {
                        val name = change.dataset.name
                        when (change) {
                            is QueryDatasetChange.Removed -> gateways.byName.remove(name)
                            else -> gateways.byName[name] = served(change.dataset)
                        }
                    }
                },
            )
            return gateways
        }

        /**
         * The gateways of [datasets], each over the backend [bindings] gives and the schema [catalog] compiles for it
         * (a Catalog built over the same [datasets] and [bindings], see `QueryBackendStorages`); a dataset [bindings]
         * do not serve is refused before it joins. Each dataset's queries run under the [bulkhead] it gives,
         * none by default.
         */
        @JvmStatic
        @JvmOverloads
        @InternalWowApi
        @OptIn(WowSpi::class)
        fun of(
            datasets: QueryDatasets,
            catalog: QuerySchemaCatalog,
            bindings: QueryBindings<QueryDataset>,
            filters: List<QueryFilter> = emptyList(),
            policies: List<QueryPolicy> = emptyList(),
            observer: QueryObserver = QueryObserver.NONE,
            entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT,
            bulkhead: (AggregateType) -> QueryBulkhead? = { null },
            authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
            policyResolver: DatasetPolicyResolver = DatasetPolicyResolver.ALLOW_ALL,
        ): DatasetQueryGateways = build(
            datasets,
            requireServable = { dataset ->
                val backend = bindings.served(dataset).backend
                require(backend.aggregateType == dataset.name) {
                    "The backend of [${backend.aggregateType}] does not serve dataset [${dataset.name}]."
                }
            },
            authorizer,
            policyResolver,
        ) { dataset ->
            DefaultDatasetQueryGateway(
                dataset = dataset,
                backend = bindings.served(dataset).backend.under(bulkhead(dataset.name)),
                schemaProvider = catalog.provider(dataset.name, QueryModel.DATASET),
                filters = filters,
                policies = policies,
                observer = observer,
                entryPolicy = entryPolicy,
                authorizer = authorizer,
                policyResolver = policyResolver,
            )
        }
    }
}

/**
 * The gateway of a dataset that cannot be queried now ([QueryDataset.unavailable]): every query and the descriptor
 * check the caller's subject and [authorizer] first (so an unauthorized caller learns nothing of the dataset's state),
 * then fail with a [QueryDatasetUnavailableException], before anything reads its table.
 */
@ExperimentalWowApi
@OptIn(WowSpi::class)
internal class UnavailableDatasetQueryGateway(
    override val dataset: QueryDataset,
    private val authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    private val policyResolver: DatasetPolicyResolver = DatasetPolicyResolver.ALLOW_ALL,
) : DatasetQueryGateway {
    override val aggregateType: AggregateType get() = dataset.name
    override val entryPolicy: QueryEntryPolicy get() = QueryEntryPolicy.DEFAULT

    private suspend fun authorize(operation: QueryType, caller: QueryCaller) {
        QueryTargets.checkSubject(caller)
        authorizer.authorizeOrThrow(caller) {
            ReadAction(aggregateType, QueryModel.DATASET, operation, caller.entry, caller.vouched)
        }
        DatasetPolicyEnforcement.evaluate(policyResolver, dataset, operation, caller)
    }

    private suspend fun unavailable(operation: QueryType, caller: QueryCaller): QueryDatasetUnavailableException {
        authorize(operation, caller)
        return QueryDatasetUnavailableException(dataset.name, checkNotNull(dataset.unavailable))
    }

    override suspend fun single(query: SingleQuery, caller: QueryCaller): ObjectNode? =
        throw unavailable(QueryType.SINGLE, caller)

    override fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode> = flow {
        throw unavailable(QueryType.LIST, caller)
    }

    override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult =
        throw unavailable(QueryType.LIST, caller)

    override suspend fun resumes(query: ListQuery, caller: QueryCaller): Boolean {
        authorize(QueryType.LIST, caller)
        return false
    }

    override fun stream(
        query: ListQuery,
        caller: QueryCaller,
        after: String?,
        chunkSize: Int,
    ): Flow<PositionedRecord> = flow { throw unavailable(QueryType.LIST, caller) }

    override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
        throw unavailable(QueryType.PAGED, caller)

    override suspend fun cursor(query: CursorQuery, caller: QueryCaller): CursorPage<ObjectNode> =
        throw unavailable(QueryType.CURSOR, caller)

    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
        throw unavailable(QueryType.COUNT, caller)

    override fun aggregate(query: AggregationQuery, caller: QueryCaller): Flow<ObjectNode> = flow {
        throw unavailable(QueryType.AGGREGATION, caller)
    }

    override suspend fun describe(entry: QueryEntry, caller: QueryCaller, defaultListSize: Int?): QueryModelDescriptor =
        throw unavailable(QueryType.DESCRIBE, caller)

    override suspend fun allowsDescribe(caller: QueryCaller): Boolean {
        QueryTargets.checkSubject(caller)
        val authorized = authorizer.allows(caller) {
            ReadAction(aggregateType, QueryModel.DATASET, QueryType.DESCRIBE, caller.entry, caller.vouched)
        }
        if (!authorized) return false
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return true
        return try {
            DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.DESCRIBE, caller)
            true
        } catch (_: ReadDeniedException) {
            false
        }
    }
}

/** The binding of [dataset]; a dataset these bindings do not serve fails with an [IllegalArgumentException]. */
private fun QueryBindings<QueryDataset>.served(dataset: QueryDataset): QueryBackendBinding<QueryBackend> {
    val binding = binding(dataset)
    require(binding != null) { "No dataset backend serves dataset [${dataset.name}]: its bindings answer none." }
    return binding
}
