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

package me.ahoo.wow.test.query

import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryModels
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.MissingDependencyException
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestMerger
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetBuilder
import me.ahoo.wow.query.dataset.QueryDatasetSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.get
import me.ahoo.wow.query.dataset.toAggregateType
import me.ahoo.wow.query.engine.CommittedStates
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.test.GivenAggregate
import me.ahoo.wow.test.ProcessorSpec
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap

/**
 * A real read side for a processor spec ([ProcessorSpec.givenQueries]): the query engine of the Manifest the modules on
 * the class path declare, over snapshots held in memory. A handler's reads run as on a node: the filters, the scope and
 * tenant policies and the budgets apply (a host's defaults), and the snapshots decode as the aggregates' state classes.
 *
 * The Manifest and the state classes come from the modules' binding index ([ModelProvider]) and the peer contracts on
 * the class path ([ClassPathContracts], [PeerContracts.RESOURCE]): each local module's fragment and each
 * non-colliding peer contract, merged, and each state class the Manifest names by its binary name (`#/$defs/<binary
 * name>`, as the compiler writes it), so a state is read by its class whatever the model takes, the node's `QueryApi`
 * or any other service. Peer aggregates whose domain state classes are absent can be seeded and queried through their
 * `@StateView` classes. A state a hand-written fragment names otherwise comes from the module's models, built with the
 * dependencies given, else from the states given to it ([snapshot]).
 *
 * ```kotlin
 * sagaSpec(handlers) {
 *     givenQueries(memoryQueries { snapshots(Stock.TYPE, "mug" to Stock(7), "cup" to Stock(0)) })
 *     whenEvent(...) { ... }
 * }
 * ```
 *
 * Snapshot queries (with state reads by id) and in-memory datasets ([dataset]) are served through the real
 * [QueryEngine]; the events model is not. A spec builds one with [memoryQueries] or [of].
 */
class MemoryQueries @InternalWowApi constructor(
    private val manifest: Manifest,
    stateTypes: Map<AggregateType, Class<*>> = emptyMap(),
    private val access: List<AccessPolicy<*>> = emptyList(),
    private val filters: List<QueryFilter> = emptyList(),
) : TenantQueryApi {
    private val storage = InMemoryQueryStorage()
    private val committed = ConcurrentHashMap<AggregateRef, Snapshot<JsonNode>>()
    private val stateTypes = ConcurrentHashMap(stateTypes)
    private val datasets = QueryDatasets()
    private val datasetBindings = MemoryDatasetBindings()
    private val datasetTables = ConcurrentHashMap<DatasetName, String>()

    /** Held while a snapshot is checked and written to [storage] and [committed], so the two always agree. */
    private val holding = Any()

    // A read masks the tree it is handed: each one gets its own copy, and the stored state stays whole.
    private val states = CommittedStates { ref -> committed[ref]?.let(::copyOf) }

    private val engine: QueryEngine by lazy {
        QueryEngine.Builder(manifest)
            .snapshots(storage) { aggregateOf(it) != null }
            .datasets(datasets, datasetBindings)
            .accessPolicies(
                access,
                { state ->
                    StateView.typeOf(state)?.let(::listOf)
                        ?: this.stateTypes.filterValues { it == state }.keys.toList()
                },
            )
            // A spec reads few of the aggregates of the modules on its class path: one of them without a policy is
            // refused where the spec reads it, as a node refuses it at its start.
            .refuseMissingAccessPoliciesAtRead(MISSING_ACCESS_POLICY)
            .filters(filters)
            .entryPolicy(QueryEntryPolicy(inProcess = QueryBudget.IN_PROCESS_DEFAULT))
            .build()
    }

    /** The typed API over [engine], rebuilt when a state gives a type its first state class. */
    @Volatile
    private var api: InProcessQueryApi? = null

    private fun api(): InProcessQueryApi = api ?: InProcessQueryApi(
        engine,
        ReadModels(stateTypes.map { (type, stateType) -> ReadModels.Model(type, stateType) }),
        latest = states,
    ).also { api = it }

    private fun aggregateOf(type: AggregateType): AggregateManifest? =
        manifest.contexts.firstOrNull { it.name == type.context }?.aggregates?.firstOrNull { it.name == type.name }

    /**
     * Holds [state] as the latest snapshot of the aggregate [id] of [type] in [tenantId]: what the snapshot queries
     * and a state read by id of it return. [owner] is its scope, the owner and space the scope policies check, and
     * [access] its declared access attributes by name (a single one's value, a multiple one's values).
     *
     * A snapshot given again for the aggregate replaces the one held, in both reads together, at its version or a
     * later one, as a rebuilt snapshot replaces a stored one; one of an earlier version is refused, since the reads
     * would otherwise answer two states of one aggregate.
     */
    fun snapshot(
        type: AggregateType,
        id: String,
        state: Any,
        tenantId: String = Caller.DEFAULT_TENANT,
        owner: Scope = Scope.NONE,
        version: Int = 1,
        access: Map<String, Any?> = emptyMap(),
        deleted: Boolean = false,
    ): MemoryQueries = apply {
        val aggregate = requireNotNull(aggregateOf(type)) {
            "No module on the class path declares the aggregate $type: neither a Manifest fragment " +
                "(META-INF/wow/manifest) nor a peer contract (${PeerContracts.RESOURCE}) declares it."
        }
        StateView.typeOf(state.javaClass)?.let { viewType ->
            require(viewType == type) {
                "The state view ${state.javaClass.name} views $viewType, not $type."
            }
        }
        if (stateTypes.putIfAbsent(type, state.javaClass) == null) {
            api = null
        }
        val ref = type.ref(tenantId, id)
        val tree: JsonNode = WowJson.mapper.valueToTree(state)
        val stored = AccessValues.of(WowJson.mapper.valueToTree(access)).orEmpty()
        val record = SnapshotRecord(
            ref = ref,
            version = version,
            schemaFingerprint = aggregate.state.fingerprint ?: NO_FINGERPRINT,
            state = WowJson.mapper.writeValueAsString(tree),
            scope = owner,
            deleted = deleted,
            firstEventTime = 0,
            lastEventTime = 0,
            access = stored,
        )
        // The snapshot queries' storage and the state reads take the same snapshot, or neither does.
        synchronized(holding) {
            refuseEarlier(ref, version)
            check(storage.rewrite(record)) { "$ref: the snapshot queries hold a later snapshot than the state reads." }
            committed[ref] = Snapshot.of(ref, version, owner, stored, deleted, null, 0, 0, tree)
            datasetBindings.storage.putAccess(type, tenantId, id, version, AccessValues.ofStream(stored, owner))
        }
    }

    /** Refuses a snapshot of [ref] at [version] earlier than the one held, naming where a version comes from. */
    private fun refuseEarlier(ref: AggregateRef, version: Int) {
        val held = committed[ref]?.version
        require(held == null || version >= held) {
            "$ref holds the snapshot of version $held: a snapshot given again replaces it at that version or a later " +
                "one, not at $version (a snapshot of events is at the count of its events, one of snapshots(...) at " +
                "1; snapshot(type, id, state, version = ...) gives another)."
        }
    }

    /**
     * Holds the state [events] leave the aggregate [id] of [model] in as its latest snapshot, in [tenantId], at the
     * version of its last event, the count of [events], one commit per event: [model] replays them as
     * [ProcessorSpec.givenAggregate] does, so the state is the one the aggregate's own sourcing builds. An event
     * [model] has no sourcing function for is refused. [owner] and [deleted] are the snapshot's, as [snapshot] of a state takes them; its access attributes
     * are those [model] reads from the state.
     *
     * A state given as a map is written to JSON without the state class: a misspelled field is dropped, and the state
     * reads back with that field's default. Built from the events, the snapshot holds what the aggregate would.
     */
    fun <S : Any> snapshot(
        model: AggregateModel<S>,
        id: String,
        vararg events: Any,
        tenantId: String = Caller.DEFAULT_TENANT,
        owner: Scope = Scope.NONE,
        deleted: Boolean = false,
    ): MemoryQueries = apply {
        require(events.isNotEmpty()) { "The snapshot of $id of ${model.type} is the state of at least one event." }
        val state = GivenAggregate(model, model.type.ref(tenantId, id), events.toList(), owner).state
        if (stateTypes.putIfAbsent(model.type, model.stateType) == null) {
            api = null
        }
        snapshot(model.type, id, state, tenantId, owner, events.size, EventCodec().accessOf(model, state), deleted)
    }

    /**
     * Holds each of [states], an aggregate id to its state, as a snapshot of [type] in [tenantId] at version 1; see
     * [snapshot]. One of them refused, none is held.
     */
    fun snapshots(
        type: AggregateType,
        vararg states: Pair<String, Any>,
        tenantId: String = Caller.DEFAULT_TENANT,
    ): MemoryQueries = apply {
        synchronized(holding) {
            states.forEach { (id, _) -> refuseEarlier(type.ref(tenantId, id), 1) }
            states.forEach { (id, state) -> snapshot(type, id, state, tenantId) }
        }
    }

    /**
     * Registers [dataset] with its in-memory [rows] (maps, POJOs, or [ObjectNode]s) and optional source-level
     * [sourceProtections] (for lineage masking) and [provisional] cold-start state. Every read runs through the real
     * `QueryEngine` and `InMemoryQueryBackend` pipeline (scope, visibility, access policies, masking, budgets, and
     * aggregations).
     */
    @JvmOverloads
    fun dataset(
        dataset: QueryDataset,
        rows: Collection<Any> = emptyList(),
        sourceProtections: Map<String, QueryDatasetSource.Column> = emptyMap(),
        provisional: Boolean = false,
    ): MemoryQueries = apply {
        val bound = MemoryDatasetBindings.bind(dataset)
        val table = MemoryDatasetBindings.tableOf(bound)
        val rowNodes = rows.map(MemoryDatasetBindings::toRow)
        val datasetName = bound.datasetName
        datasetBindings.setProvisional(datasetName, provisional)
        datasetBindings.storage.protect(table, sourceProtections)
        datasetBindings.storage.put(table, rowNodes)
        datasetTables[datasetName] = table
        datasets.put(bound)
    }

    /**
     * Declares a dataset under [name] with [block] and seeds its in-memory [rows]; see [dataset].
     */
    fun dataset(
        name: DatasetName,
        rows: Collection<Any> = emptyList(),
        sourceProtections: Map<String, QueryDatasetSource.Column> = emptyMap(),
        provisional: Boolean = false,
        unavailable: String? = null,
        block: QueryDatasetBuilder.() -> Unit,
    ): MemoryQueries {
        val declared = QueryDataset.of(name, block)
        val configured = unavailable?.let(declared::withUnavailable) ?: declared
        return dataset(configured, rows, sourceProtections, provisional)
    }

    /**
     * Declares a dataset under `{context}.{name}` with [block] and seeds its in-memory [rows]; see [dataset].
     */
    fun dataset(
        context: String,
        name: String,
        rows: Collection<Any> = emptyList(),
        sourceProtections: Map<String, QueryDatasetSource.Column> = emptyMap(),
        provisional: Boolean = false,
        unavailable: String? = null,
        block: QueryDatasetBuilder.() -> Unit,
    ): MemoryQueries = dataset(DatasetName.of(context, name), rows, sourceProtections, provisional, unavailable, block)

    /** Replaces the in-memory rows of the already-registered dataset [name]. */
    fun datasetRows(name: DatasetName, rows: Collection<Any>): MemoryQueries = apply {
        val table = requireNotNull(datasetTables[name]) { "Dataset [$name] is not registered." }
        datasetBindings.storage.put(table, rows.map(MemoryDatasetBindings::toRow))
    }

    /** Replaces the in-memory rows of the already-registered dataset [name]. */
    fun datasetRows(name: DatasetName, vararg rows: Any): MemoryQueries = datasetRows(name, rows.toList())

    /** Replaces the in-memory rows of the already-registered dataset `{context}.{name}`. */
    fun datasetRows(context: String, name: String, vararg rows: Any): MemoryQueries =
        datasetRows(DatasetName.of(context, name), rows.toList())

    /** Marks the registered dataset [name] unavailable with [reason], or available again when [reason] is `null`. */
    fun datasetUnavailable(name: DatasetName, reason: String?): MemoryQueries = apply {
        val current = requireNotNull(datasets[name.toAggregateType()]) { "Dataset [$name] is not registered." }
        datasets.replace(current.withUnavailable(reason))
    }

    /**
     * Marks the registered dataset [name] as [provisional] (cold-start: [isDatasetProvisional] reports `true`
     * and queries return empty results) or materialized (`provisional=false`, serving seeded rows).
     */
    @JvmOverloads
    fun datasetProvisional(name: DatasetName, provisional: Boolean = true): MemoryQueries = apply {
        val current = requireNotNull(datasets[name.toAggregateType()]) { "Dataset [$name] is not registered." }
        datasetBindings.setProvisional(name, provisional)
        datasets.replace(current)
    }

    /**
     * Records the current access attributes of [aggregate]'s [id] in [tenantId] at [version] for datasets bound to
     * that aggregate via [me.ahoo.wow.query.dataset.QueryDatasetScope.access]. Snapshots seeded via [snapshot] also
     * record their access attributes automatically.
     */
    @JvmOverloads
    fun datasetAccess(
        aggregate: AggregateType,
        id: String,
        access: Map<String, Any?>?,
        tenantId: String = Caller.DEFAULT_TENANT,
        owner: Scope = Scope.NONE,
        version: Int = 1,
    ): MemoryQueries = apply {
        val normalized = access?.let {
            AccessValues.ofStream(AccessValues.of(WowJson.mapper.valueToTree(it)).orEmpty(), owner)
        }
        datasetBindings.storage.putAccess(aggregate, tenantId, id, version, normalized)
    }

    /**
     * Describes the dataset [name] through the real `QueryEngine` (enforcing subject checks, dataset visibility, and
     * unavailable refusals), returning its `QueryModelDescriptor` JSON tree. When [caller] is `null`, describes as
     * trusted in-process code.
     */
    @Suppress("TooGenericExceptionCaught") // Maps QueryError runtime exceptions to WowProblemException once here.
    suspend fun describeDataset(name: DatasetName, caller: Caller? = null): ObjectNode {
        val queryCaller = caller?.let { QueryCaller(it, QueryEntry.IN_PROCESS) } ?: QueryCaller.IN_PROCESS
        val descriptor = try {
            QueryTargets.checkSubject(queryCaller)
            val gateway = engine.datasets[name]?.takeIf {
                caller == null || engine.datasetVisibility.visible(it.dataset, queryCaller)
            } ?: throw Misuse.Argument("No dataset $name is served.")
            gateway.describe(QueryEntry.IN_PROCESS, queryCaller)
        } catch (failure: RuntimeException) {
            throw (failure as? QueryError)
                ?.let { FrameworkErrors.problemOf(it.errorCode, it.message, cause = failure) }
                ?: failure
        }
        return QueryJson.mapper.valueToTree(descriptor) as ObjectNode
    }

    /** Describes `{context}.{name}` through the real `QueryEngine`; see [describeDataset]. */
    suspend fun describeDataset(context: String, name: String, caller: Caller? = null): ObjectNode =
        describeDataset(DatasetName.of(context, name), caller)

    /**
     * Whether the compiled schema of dataset [name] is currently provisional (cold-start: storage not yet materialized).
     */
    suspend fun isDatasetProvisional(name: DatasetName): Boolean {
        val type = name.toAggregateType()
        require(datasets[type] != null) { "Dataset [$name] is not registered." }
        return engine.catalog.schema(type, QueryModel.DATASET).provisional
    }

    override fun of(caller: Caller): Queries = api().of(caller)

    override fun of(caller: Caller, target: TargetScope): Queries = api().of(caller, target)

    /**
     * The queries of [caller] admitted in [target] as [acting], as a node's ([InProcessQueryApi.of] a target). The test
     * kit's engine has no tenant policy, so no type's tenant is fixed and a target is never refused for naming another.
     */
    override fun of(caller: Caller, acting: Caller, target: TargetScope): Queries = api().of(caller, acting, target)

    override fun trusted(): TrustedQueries = api().trusted()

    /** A handler's queries of [tenantId], pinned to it as on a node ([InProcessQueryApi.tenant]). */
    override fun tenant(tenantId: String): SubscriptionQueries = api().tenant(tenantId)

    override fun toString(): String = "MemoryQueries(${stateTypes.keys})"

    private fun copyOf(stored: Snapshot<JsonNode>): Snapshot<JsonNode> = Snapshot.of(
        stored.ref,
        stored.version,
        stored.scope,
        stored.access,
        stored.deleted,
        stored.operator,
        stored.firstEventTime,
        stored.lastEventTime,
        stored.state.deepCopy(),
        stored.firstOperator,
        stored.schedules,
    )

    companion object {
        private const val NO_FINGERPRINT = "memory"

        /** The way out a refusal of an aggregate without its access policy names, where a spec reads it. */
        internal const val MISSING_ACCESS_POLICY =
            "a spec that reads it passes the policy to memoryQueries(access = …)."

        /**
         * The read side of the modules and peer contracts on [classLoader]'s class path: their merged Manifest (local
         * [ModelProvider] fragments first, plus non-colliding contexts from [ClassPathContracts]), the state classes it
         * names by their binary names, and those of the models [dependencies] build.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            classLoader: ClassLoader = Thread.currentThread().contextClassLoader,
            dependencies: Dependencies = Dependencies.NONE,
            access: List<AccessPolicy<*>> = emptyList(),
            filters: List<QueryFilter> = emptyList(),
        ): MemoryQueries {
            val providers = ModelProvider.load(classLoader)
            val fragments = providers.map { it.fragment }.distinct().map { fragment(classLoader, it) }
            val localContexts = fragments.flatMap { it.manifest.contexts }.mapTo(HashSet()) { it.name }
            val localDefs = fragments.flatMap { it.manifest.defs.keys }.toSet()
            val peers = peerFragments(classLoader, localContexts, localDefs)
            val manifest = ManifestMerger.merge(fragments + peers)
            val built = providers.flatMap { provider ->
                try {
                    provider.models(dependencies)
                } catch (_: MissingDependencyException) {
                    // Its types take their state classes from the Manifest, else from the states a spec gives them.
                    emptyList()
                }
            }.associate { it.type to it.stateType }
            return MemoryQueries(manifest, declared(manifest, classLoader) + built, access, filters)
        }

        /**
         * Peer contract fragments on [classLoader] trimmed to contexts not already declared by local fragments (or an
         * earlier peer contract) and to the snapshot-read surface [MemoryQueries] serves. Stripping peer commands,
         * events, subscriptions, published streams, service routes, query routes and top-level `errors`, and
         * deduplicating `$defs` keys against [localDefs] and earlier peers, prevents cross-version framework schemas
         * (such as `wow.schedule.*`) or shared value-object `$defs` from colliding in [ManifestMerger.merge] while
         * keeping each peer aggregate's state schema, ownership, access attributes and context domain errors.
         */
        private fun peerFragments(
            classLoader: ClassLoader,
            localContexts: Set<String>,
            localDefs: Set<String>,
        ): List<ManifestFragment> {
            val seenContexts = localContexts.toMutableSet()
            val seenDefs = localDefs.toMutableSet()
            return ClassPathContracts.load(
                classLoader,
                {},
            ) { bytes -> WowJson.mapper.readValue(bytes, Map::class.java) }.mapNotNull { fragment ->
                val kept = fragment.manifest.contexts
                    .filter { seenContexts.add(it.name) }
                    .map(::peerContextForQueries)
                if (kept.isEmpty()) return@mapNotNull null
                val trimmed = fragment.manifest.copyWith(contexts = kept, errors = emptyList())
                val reachable = SchemaWalk.reachable(
                    trimmed.schemaRefs.filter(Manifest::isSchemaRef).map(Manifest::schemaKey),
                    fragment.manifest.defs,
                )
                val defs = reachable.filterKeys { seenDefs.add(it) }
                ManifestFragment(fragment.source, trimmed.copyWith(defs = defs))
            }
        }

        private fun peerContextForQueries(context: ContextManifest): ContextManifest = context.copyWith(
            aggregates = context.aggregates.map { aggregate ->
                aggregate.copyWith(
                    commands = emptyList(),
                    events = emptyList(),
                    queries = aggregate.queries.map { it.copyWith(routes = emptyList()) },
                    schedules = null,
                )
            },
            subscriptions = emptyList(),
            published = emptyList(),
            commands = emptyList(),
            routes = emptyList(),
        )

        /** The state classes [manifest] names by `x-wow-class` that [classLoader] has, by aggregate type. */
        private fun declared(manifest: Manifest, classLoader: ClassLoader): Map<AggregateType, Class<*>> =
            manifest.contexts.flatMap { context ->
                context.aggregates.mapNotNull { aggregate ->
                    val name = schemaClassName(aggregate.state.schema, manifest.defs) ?: return@mapNotNull null
                    runCatching { Class.forName(name, false, classLoader) }.getOrNull()
                        ?.let { AggregateType(context.name, aggregate.name) to it }
                }
            }.toMap()

        private fun fragment(classLoader: ClassLoader, source: String): ManifestFragment {
            val bytes = checkNotNull(classLoader.getResourceAsStream(source)?.use { it.readBytes() }) {
                "The Manifest fragment $source is not on the class path."
            }
            val tree = WowJson.mapper.readValue(bytes, Map::class.java)
            return ManifestFragment(source, ManifestTree.read(tree, ManifestTree.REFUSE))
        }
    }
}

/**
 * The read side of the modules on the class path ([MemoryQueries.of]), with the snapshots [block] gives:
 * `memoryQueries { snapshots(Stock.TYPE, "mug" to Stock(7)) }`.
 */
fun memoryQueries(
    dependencies: Dependencies = Dependencies.NONE,
    access: List<AccessPolicy<*>> = emptyList(),
    filters: List<QueryFilter> = emptyList(),
    block: MemoryQueries.() -> Unit = {},
): MemoryQueries = MemoryQueries.of(dependencies = dependencies, access = access, filters = filters).apply(block)

/**
 * Serves the handlers' reads from a [memoryQueries] holding [states], each an aggregate id to its state, as snapshots of
 * [type] in [tenantId]. It replaces the queries given before: a spec that reads several types gives one
 * [memoryQueries].
 */
fun ProcessorSpec.givenSnapshots(
    type: AggregateType,
    vararg states: Pair<String, Any>,
    tenantId: String = Caller.DEFAULT_TENANT,
): MemoryQueries = memoryQueries { snapshots(type, *states, tenantId = tenantId) }.also(::givenQueries)

/**
 * Serves the handlers' reads from a [memoryQueries] holding the snapshot of the aggregate [id] of [model] in
 * [tenantId], in the state [events] leave it in ([MemoryQueries.snapshot]). It replaces the queries given before: a
 * spec that reads several aggregates gives one [memoryQueries].
 */
fun <S : Any> ProcessorSpec.givenSnapshots(
    model: AggregateModel<S>,
    id: String,
    vararg events: Any,
    tenantId: String = Caller.DEFAULT_TENANT,
): MemoryQueries = memoryQueries { snapshot(model, id, *events, tenantId = tenantId) }.also(::givenQueries)

/**
 * Serves the handlers' reads from a [memoryQueries] holding [dataset] and its [rows]. Replaces any queries given
 * before; a spec that reads several models gives one [memoryQueries].
 */
fun ProcessorSpec.givenDataset(
    dataset: QueryDataset,
    rows: Collection<Any> = emptyList(),
): MemoryQueries = memoryQueries { dataset(dataset, rows) }.also(::givenQueries)

/**
 * Serves the handlers' reads from a [memoryQueries] holding the dataset declared under [name] by [block] and its
 * [rows]. Replaces any queries given before; a spec that reads several models gives one [memoryQueries].
 */
fun ProcessorSpec.givenDataset(
    name: DatasetName,
    rows: Collection<Any> = emptyList(),
    block: QueryDatasetBuilder.() -> Unit,
): MemoryQueries = memoryQueries { dataset(name, rows, block = block) }.also(::givenQueries)

/** The rows of the dataset `{context}.{name}` decoded as [R]; see [QueryModels.datasets]. */
inline fun <reified R : Any> QueryModels.datasets(context: String, name: String): DatasetQueries<R> =
    datasets(DatasetName.of(context, name), R::class.java)

/** The rows of the dataset `{context}.{name}` as [ObjectNode]s; see [QueryModels.datasets]. */
@JvmName("dynamicDatasets")
fun QueryModels.datasets(context: String, name: String): DatasetQueries<ObjectNode> =
    datasets(DatasetName.of(context, name), ObjectNode::class.java)
