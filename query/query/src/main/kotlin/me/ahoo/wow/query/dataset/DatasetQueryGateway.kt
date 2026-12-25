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
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.DatasetPolicyEnforcement
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.DeniedColumns
import me.ahoo.wow.query.policy.EffectiveDataset
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ReadDeniedException
import me.ahoo.wow.query.policy.allows
import me.ahoo.wow.query.policy.authorizeOrThrow
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.PrioritizedQuerySchemaDeclaration
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaMerger
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.unlessUnavailable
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

    /**
     * The caller-scoped [EffectiveDataset] view for [caller], or `null` when [allowsDescribe] refuses [caller].
     * The policy is asked once for authorization and column restrictions alike.
     */
    suspend fun effectiveDataset(caller: QueryCaller): EffectiveDataset?

    /**
     * The columns the dataset's policy denies [caller], for an answer about the dataset that names columns to leave
     * out; `null` for a caller [allowsDescribe] refuses. The policy is asked once for both.
     */
    suspend fun deniedColumns(caller: QueryCaller): DeniedColumns? = effectiveDataset(caller)?.denied

    /**
     * The [version][QueryModelDescriptor.version] of the descriptor [describe] answers on [entry] the caller [effective]
     * was taken for ([effectiveDataset]), equal to that describe's `ETag`, with no caller asked about again; `null`
     * when the dataset's schema or its storage is unavailable now.
     */
    suspend fun describeVersion(entry: QueryEntry, effective: EffectiveDataset, defaultListSize: Int?): String?
}

/** A [DatasetQueryGateway] over [backend], admitting against the schema [schemaProvider] compiles. */
@InternalWowApi
@OptIn(WowSpi::class)
class DefaultDatasetQueryGateway private constructor(
    override val dataset: QueryDataset,
    private val schemaProvider: QueryModelSchemaProvider,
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
        schemaProvider = schemaProvider,
        delegate = DefaultQueryGateway(
            dataset.name,
            backend,
            schemaProvider,
            if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) {
                filters
            } else {
                listOf(DatasetPolicyEnforcement.K_ANONYMITY_FILTER) + filters
            },
            if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) {
                policies
            } else {
                policies + DatasetPolicyEnforcement.ROW_FILTER_POLICY
            },
            observer,
            entryPolicy,
            model = QueryModel.DATASET,
            authorizer = if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) {
                authorizer
            } else {
                DatasetPolicyEnforcement.after(authorizer)
            },
            maskedPaths = DatasetPolicyEnforcement::maskedPaths,
        ),
        policyResolver = policyResolver,
    ) {
        require(backend.aggregateType == dataset.name) {
            "The backend of [${backend.aggregateType}] does not serve dataset [${dataset.name}]."
        }
    }

    /**
     * Runs [block] as [query]'s operation under Layer 3: admission asks the policy right after the authorizer
     * ([DatasetPolicyEnforcement.after]), before anything of the query is judged.
     */
    private suspend fun <T> under(
        query: Any?,
        positions: Boolean = false,
        definition: suspend () -> LogicalQuerySchema? = { schemaProvider.schema().definition },
        block: suspend (DatasetPolicyEnforcement.Operation) -> T,
    ): T {
        val operation = DatasetPolicyEnforcement.Operation(policyResolver, dataset, definition, query, positions)
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return block(operation)
        return withContext(operation) { block(operation) }
    }

    /** [under] for a flow: [block]'s admission runs when the flow is collected, and [read] on each thing it emits. */
    private fun <T, R : Any> flowUnder(
        query: Any,
        positions: Boolean = false,
        block: () -> Flow<T>,
        read: DatasetPolicyEnforcement.Operation.(T) -> R?,
    ): Flow<R> = flow {
        val operation = DatasetPolicyEnforcement.Operation(
            policyResolver,
            dataset,
            { schemaProvider.schema().definition },
            query,
            positions,
        )
        emitAll(block().flowOn(operation).mapNotNull { operation.read(it) })
    }

    override suspend fun single(query: SingleQuery, caller: QueryCaller): ObjectNode? =
        under(query) { operation -> delegate.single(query, caller)?.let(operation::applied) }

    override fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode> {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return delegate.list(query, caller)
        return flowUnder(query, block = { delegate.list(query, caller) }) { applied(it) }
    }

    override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult = under(query) { operation ->
        val result = delegate.listResult(query, caller)
        result.copy(list = operation.applied(result.list))
    }

    /** Never while the policy protects a column of the unique key, whose value every position holds. */
    override suspend fun resumes(query: ListQuery, caller: QueryCaller): Boolean = under(query) { operation ->
        delegate.resumes(query, caller) && !operation.effective.protectsPosition
    }

    override fun stream(
        query: ListQuery,
        caller: QueryCaller,
        after: String?,
        chunkSize: Int,
    ): Flow<PositionedRecord> {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return delegate.stream(query, caller, after, chunkSize)
        return flowUnder(query, positions = true, block = { delegate.stream(query, caller, after, chunkSize) }) {
            PositionedRecord(applied(it.record), it.position)
        }
    }

    override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
        under(query) { operation ->
            val page = delegate.paged(query, caller)
            page.copy(list = operation.applied(page.list))
        }

    override suspend fun cursor(query: CursorQuery, caller: QueryCaller): CursorPage<ObjectNode> =
        under(query, positions = true) { operation ->
            val page = delegate.cursor(query, caller)
            page.copy(list = operation.applied(page.list))
        }

    /**
     * The count of [query] under the policy's k-anonymity minimum, which its admission decides: every count below the
     * minimum (`0..minGroupCount-1`) answers `0`, not exact, so zero matches and small matches are indistinguishable.
     * A count that stopped at a [CountQuery.limit] below the minimum is counted again up to the minimum, then cut to
     * the limit, so a limit never turns a count the minimum lets through into 0 (#10143). An entry whose count budget
     * is below the minimum refuses that count: it answers 0, not exact, as a count below the minimum does, so neither
     * the refusal nor its absence tells two counts below it apart.
     */
    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult = under(query) { operation ->
        val result = delegate.count(query, caller)
        val min = operation.decision.minGroupCount?.takeIf { it > 1 }?.toLong()
        val limit = query.limit
        // Stopped at a limit below the minimum: counted again up to it.
        val again = min?.takeIf { limit != null && limit < it && !result.exact }
        val whole = again?.let { recount(query, it.toInt(), caller) } ?: result
        when {
            min != null && whole.count < min -> CountResult(0L, exact = false)
            limit != null && whole.count > limit -> CountResult(limit.toLong(), exact = false)
            else -> whole
        }
    }

    /** [query] counted again up to [min]; a refusal of that limit by the entry's budget is a count below [min]. */
    private suspend fun recount(query: CountQuery, min: Int, caller: QueryCaller): CountResult = try {
        delegate.count(CountQuery(query.filter, min), caller)
    } catch (refused: QueryRequestException) {
        if (refused.violation !is QueryViolation.SizeOutOfRange) throw refused
        CountResult(0L, exact = false)
    }

    override fun aggregate(query: AggregationQuery, caller: QueryCaller): Flow<ObjectNode> {
        if (policyResolver === DatasetPolicyResolver.ALLOW_ALL) return delegate.aggregate(query, caller)
        return flowUnder(query, block = { delegate.aggregate(query, caller) }) { row ->
            val plan = kAnonymity
            val minK = decision.minGroupCount?.takeIf { it > 1 }?.toLong()
            if (minK != null && plan != null && plan.hides(row, minK)) {
                null
            } else {
                plan?.stripAliases?.forEach(row::remove)
                row
            }
        }
    }

    override suspend fun describe(entry: QueryEntry, caller: QueryCaller, defaultListSize: Int?): QueryModelDescriptor =
        under(null) { operation ->
            val base = delegate.describe(entry, caller, defaultListSize)
            operation.effective.applyDescriptor(base)
        }

    override suspend fun allowsDescribe(caller: QueryCaller): Boolean = effectiveDataset(caller) != null

    override suspend fun describeVersion(
        entry: QueryEntry,
        effective: EffectiveDataset,
        defaultListSize: Int?,
    ): String? = unlessUnavailable {
        effective.applyDescriptor(delegate.describeUnchecked(entry, defaultListSize)).version
    }

    override suspend fun effectiveDataset(caller: QueryCaller): EffectiveDataset? = try {
        under(
            query = null,
            definition = { unlessUnavailable { schemaProvider.schema().definition } ?: dataset.declaredDefinition() },
        ) { operation ->
            if (delegate.allowsDescribe(caller)) operation.effective else null
        }
    } catch (_: ReadDeniedException) {
        null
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
                    override fun validate(change: QueryDatasetChange) {
                        if (change !is QueryDatasetChange.Removed) {
                            requireServable(change.dataset)
                        }
                    }

                    @Suppress("TooGenericExceptionCaught") // Evict stale gateway on build failure before rethrowing.
                    override fun apply(change: QueryDatasetChange) {
                        when (change) {
                            is QueryDatasetChange.Removed -> gateways.byName.remove(change.dataset.name)
                            else -> try {
                                gateways.byName[change.dataset.name] = served(change.dataset)
                            } catch (failure: RuntimeException) {
                                // Never leave a previous gateway serving an older policy if replacement fails (#9821).
                                gateways.byName.remove(change.dataset.name)
                                throw failure
                            }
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

    override suspend fun allowsDescribe(caller: QueryCaller): Boolean = effectiveDataset(caller) != null

    override suspend fun describeVersion(
        entry: QueryEntry,
        effective: EffectiveDataset,
        defaultListSize: Int?,
    ): String? = null

    override suspend fun effectiveDataset(caller: QueryCaller): EffectiveDataset? {
        QueryTargets.checkSubject(caller)
        val authorized = authorizer.allows(caller) {
            ReadAction(aggregateType, QueryModel.DATASET, QueryType.DESCRIBE, caller.entry, caller.vouched)
        }
        if (!authorized) return null
        return try {
            val decision = DatasetPolicyEnforcement.evaluate(policyResolver, dataset, QueryType.DESCRIBE, caller)
            DatasetPolicyEnforcement.viewOf(dataset, decision) { dataset.declaredDefinition() }
        } catch (_: ReadDeniedException) {
            null
        }
    }
}

/** Compiles [QueryDataset.declaration] alone into a [LogicalQuerySchema] for unavailable or listing fallbacks. */
internal fun QueryDataset.declaredDefinition(): LogicalQuerySchema? = unlessUnavailable {
    QuerySchemaMerger().merge(
        QuerySchemaDeclaration(emptyMap()),
        listOf(PrioritizedQuerySchemaDeclaration(0, declaration)),
        extensionRoots = null,
    )
}

/** The binding of [dataset]; a dataset these bindings do not serve fails with an [IllegalArgumentException]. */
private fun QueryBindings<QueryDataset>.served(dataset: QueryDataset): QueryBackendBinding<QueryBackend> {
    val binding = binding(dataset)
    require(binding != null) { "No dataset backend serves dataset [${dataset.name}]: its bindings answer none." }
    return binding
}
