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

package me.ahoo.wow.query.engine

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.admission.under
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.cache.QueryCountCache
import me.ahoo.wow.query.dataset.DatasetLineages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasetScope
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.events.EventQueryGateways
import me.ahoo.wow.query.events.UnpinnedEvents
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.mask.StartRefusals
import me.ahoo.wow.query.observe.QueryLogObserver
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.observe.QueryObserverFailures
import me.ahoo.wow.query.observe.observerFailuresOf
import me.ahoo.wow.query.observe.trackedQueryObserver
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.DatasetAccessSourceResolver
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.query.schema.named
import me.ahoo.wow.query.state.SnapshotPolicyGateway
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * The read side of a node, composed once: the gateways of the three query models (the
 * [snapshots] and [events] of each aggregate type a backend serves, the [datasets]), the schema [catalog] they compile
 * against, which aggregates and datasets a caller sees ([visibility], [datasetVisibility]), and the [reads] every entry
 * reads a state through. A host only maps its configuration onto a [Builder]; the security rules are the builder's:
 *
 * - every gateway runs the scope policy (the tenant, the owner of the aggregates their owners hold)
 *   first, then the access policies of the aggregates that have one ([AccessQueryPolicy], checked against the
 *   Manifest as the engine is built: [AccessPolicies.of]), then the application's policies, and is observed by the
 *   query log and the application's observers;
 * - when an access policy or an application's policy may hide an aggregate from a caller of its scope, a type whose
 *   snapshots are not queried still has its policies evaluated on its states ([SnapshotPolicyGateway]), so its state
 *   reads and its events fail closed;
 * - an aggregate the snapshot queries hide is hidden from the state reads too, and from the events model: an access
 *   policy by its filter on the access attributes each stream records, the aggregate's current ones; an
 *   application's policy, which reads the state, by pinning the events queries to the aggregates they name;
 * - every query of the snapshots and the events runs under its store's [QueryBulkhead], whichever entry
 *   asks, and an events query that names no aggregate is refused where [UnpinnedEvents.REFUSE] says so.
 */
@InternalWowApi
class QueryEngine private constructor(
    val catalog: QuerySchemaCatalog,
    snapshots: List<QueryGateway>,
    events: List<QueryGateway>,
    policies: List<QueryGateway>,
    val datasets: DatasetQueryGateways,
    val datasetVisibility: DatasetVisibility,
    masks: PayloadMasks,
    observer: QueryObserver,
    /** The tenant a caller's queries of each aggregate type are restricted to. */
    val tenants: TenantPolicy,
    /** Who each aggregate type belongs to besides its tenant, as the Manifest says. */
    val ownerships: QueryOwnership,
    /** Whether a caller that may act across scopes may query across tenants. */
    val crossTenant: Boolean,
    /** The access policies of the node's aggregates, each resolved to its aggregate. */
    val access: AccessPolicies,
    /**
     * Who may read each model at all, asked before every query, state read, trace and descriptor
     * ([QueryType.DESCRIBE][me.ahoo.wow.query.filter.QueryType.DESCRIBE]).
     */
    val readAuthorizer: ReadAuthorizer,
    private val contextErrorStatuses: Map<String, Map<String, Int>> = emptyMap(),
    private val manifestErrorStatuses: Map<String, Int> = emptyMap(),
) {
    /**
     * The read side's scope rules over [tenants] and [crossTenant]: an edge builds its callers with
     * them, and every gateway and state read checks an HTTP caller against them again ([QueryTargets.recheck]).
     */
    @InternalWowApi
    val targets: QueryTargets =
        QueryTargets(tenants, ownerships, access.ownerRestrictions { datasets[it]?.dataset }, crossTenant)

    private val snapshotGateways = snapshots.associateBy { checkNotNull(it.ref.aggregate) }
    private val eventGateways = events.associateBy { checkNotNull(it.ref.aggregate) }
    private val policyGateways = policies.associateBy { checkNotNull(it.ref.aggregate) }

    /** The snapshot query gateways, one per aggregate type a backend serves the snapshots of. */
    val snapshots: Collection<QueryGateway> get() = snapshotGateways.values

    /** The events query gateways, one per aggregate type a backend serves the events of. */
    val events: Collection<QueryGateway> get() = eventGateways.values

    /** The policy gateways of the types whose snapshots are not queried while policies may hide one. */
    val policies: Collection<QueryGateway> get() = policyGateways.values

    /** The snapshot query gateway of [type], or null when no backend serves its snapshots. */
    fun snapshots(type: AggregateType): QueryGateway? = snapshotGateways[type]

    /** The events query gateway of [type], or null when no backend serves its events. */
    fun events(type: AggregateType): QueryGateway? = eventGateways[type]

    /** The gateway whose policies decide which of [type]'s states a caller sees, or null when none applies. */
    fun visibility(type: AggregateType): QueryGateway? = snapshotGateways[type] ?: policyGateways[type]

    /** Every entry's state reads: read, check against [visibility], mask, observed as the queries are. */
    val reads: ReadFacade = ReadFacade(::visibility, masks, observer, targets, readAuthorizer)

    /** Counts failures of query observer callbacks for the `queries` health component (#11565). */
    val observerFailures: QueryObserverFailures = observerFailuresOf(observer)

    /** The HTTP status the Manifest's tables declare for [code] in [context], or null when undeclared. */
    internal fun errorStatus(code: String, context: String? = null): Int? =
        context?.let { contextErrorStatuses[it]?.get(code) } ?: manifestErrorStatuses[code]

    /**
     * Compiles, as a host with reads on starts, the models its query gateways compile (#7725): the snapshot model of
     * each type with a snapshot or a policy gateway, the `events` model of each with an `events` gateway, and the
     * `dataset` model of each available dataset gateway, over the in-memory storage's facts
     * ([QuerySchemaCatalog.declaredSchema]); no other, so a declaration no query reads is not compiled. Of what a start
     * compiles (the floor, `ManifestLoader`; every host, the payloads' masks, [PayloadMasks.requireCompiled]; a host
     * with reads on, this), this is what a model adds from the Manifest, dataset declarations and the application's
     * sources (an alias, a deprecation, an `x-wow-index`, a root of several kinds). A refusal fails the start, an
     * [IllegalStateException] listing each, naming the model, the aggregate or dataset and the read side's reason; a
     * failure that is no refusal (a source that throws) fails it as itself, the refusals met beside it listed. Still
     * met after the start: a real storage's own facts, at the first query, or at the start where the backend manages
     * its indexes.
     */
    @Suppress("TooGenericExceptionCaught") // Each failure is asked whether it is a refusal; any other is thrown again.
    suspend fun requireModels() {
        val refusals = StartRefusals("The read side refuses query models of the node's Manifest:")
        val models: List<QueryModelRef> = (snapshotGateways.keys + policyGateways.keys).map(QueryModelRef::Snapshot) +
            eventGateways.keys.map(QueryModelRef::Events) +
            datasets.all.filter { it.dataset.unavailable == null }.map { QueryModelRef.Dataset(it.dataset.name) }
        models.forEach { ref ->
            try {
                catalog.declaredSchema(ref)
            } catch (failure: RuntimeException) {
                refusals.failed("the ${ref.model} model of $ref", failure)
            }
        }
        refusals.complete()
    }

    /**
     * What a host gives the engine of [manifest], each from its configuration or the application: the [contexts] the
     * node hosts, the backends of the models, the schema sources and masks, the tenant options, the
     * application's policies, filters and observers, the count caches and how events are read.
     */
    @InternalWowApi
    class Builder(private val manifest: Manifest) {
        private var contexts: Set<String> = manifest.contexts.map { it.name }.toSet()
        private var snapshotBackend: QueryBindings<AggregateType>? = null
        private var servesSnapshots: (AggregateType) -> Boolean = { snapshotBackend != null }
        private var snapshotsRemoved: (AggregateType) -> String? = { null }
        private var eventBackend: QueryBindings<AggregateType>? = null
        private var datasets: QueryDatasets = QueryDatasets.NONE
        private var datasetBackend: QueryBindings<QueryDataset>? = null
        private var datasetVisibility: DatasetVisibility? = null
        private var sources: List<QuerySchemaSource> = emptyList()
        private var strategies: MaskStrategyResolver = MaskStrategyResolver.NONE
        private var sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT
        private var masks: PayloadMasks? = null
        private var tenants: TenantPolicy = TenantPolicy.CALLERS
        private var crossTenant: Boolean = false
        private var policies: List<QueryPolicy> = emptyList()
        private var accessPolicies: List<AccessPolicy<*>> = emptyList()
        private var aggregatesOf: (Class<*>) -> List<AggregateType> = { emptyList() }
        private var strictAccess: Boolean = true
        private var missingAccessAtRead: String? = null
        private var filters: List<QueryFilter> = emptyList()
        private var observers: List<QueryObserver> = emptyList()
        private var entryPolicy: QueryEntryPolicy = QueryEntryPolicy.DEFAULT
        private var readAuthorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL
        private var datasetAccessSourceResolver: DatasetAccessSourceResolver = DatasetAccessSourceResolver.FAIL_CLOSED

        @OptIn(WowSpi::class)
        private var datasetPolicyResolver: DatasetPolicyResolver = DatasetPolicyResolver.ALLOW_ALL

        private var snapshotCounts: QueryCountCache? = null
        private var eventCounts: QueryCountCache? = null
        private var reading: (AggregateType) -> ((EventRecord) -> EventRecord?) = { { it } }
        private var bulkheads: (QueryModelRef) -> QueryBulkhead? = { null }
        private var unpinned: (AggregateType) -> UnpinnedEvents = { UnpinnedEvents.ALLOW }
        private var freshness: ReadFreshnessSource = ReadFreshnessSource.NONE

        /** The contexts the node hosts: every context of the Manifest by default. */
        fun contexts(contexts: Set<String>) = apply { this.contexts = contexts }

        /** The snapshot query backend, serving the snapshots of each type [serves] says (every type by default). */
        fun snapshots(backend: QueryBindings<AggregateType>?, serves: ((AggregateType) -> Boolean)? = null) =
            apply {
                snapshotBackend = backend
                servesSnapshots = serves ?: { backend != null }
            }

        /**
         * The store the table a type's snapshot queries read was removed from under its record, by name, or null while
         * it is there: asked of each admitted snapshot query, which is then answered `wow.query.dataset-unavailable`
         * ([QueryDatasetUnavailableException.snapshotsRemoved]). None is removed by default.
         */
        fun snapshotsRemoved(removedFrom: (AggregateType) -> String?) = apply { snapshotsRemoved = removedFrom }

        /** The `events` query backend of each aggregate type, none for a type it does not serve. */
        fun events(backend: QueryBindings<AggregateType>?) = apply { eventBackend = backend }

        /** The datasets and their backend; without one, no dataset is served. */
        fun datasets(datasets: QueryDatasets, backend: QueryBindings<QueryDataset>?) = apply {
            this.datasets = datasets
            datasetBackend = backend
        }

        /** Which datasets a caller sees; by default, by scope ([DatasetVisibility.DEFAULT]). */
        fun datasetVisibility(visibility: DatasetVisibility?) = apply { datasetVisibility = visibility }

        /** The schema sources beyond the Manifest's state schemas, the application's. */
        fun schemaSources(sources: List<QuerySchemaSource>) = apply { this.sources = sources }

        /** The mask strategies the schemas and payload masks resolve. */
        fun maskStrategies(strategies: MaskStrategyResolver) = apply { this.strategies = strategies.named() }

        /** Whether a filter or sort may compare a `DISPLAY` value. */
        fun sensitivity(sensitivity: QuerySensitivityPolicy) = apply { this.sensitivity = sensitivity }

        /** The payload masks of states and events; by default the Manifest's, with the [maskStrategies]. */
        fun masks(masks: PayloadMasks?) = apply { this.masks = masks }

        /** The tenant a caller queries an aggregate type in. */
        fun tenants(tenants: TenantPolicy) = apply { this.tenants = tenants }

        /**
         * Whether a caller that may act across scopes may query across tenants
         * (`wow.query.allow-cross-tenant`); off by default.
         */
        fun crossTenant(enabled: Boolean) = apply { crossTenant = enabled }

        /** Wow's own query policies, after the scope one. */
        fun policies(policies: List<QueryPolicy>) = apply { this.policies = policies }

        /**
         * The access policies of the node's aggregates (the service's [AccessPolicy] beans), each of the aggregate
         * [aggregatesOf] gives for its state type, the types whose state is of that class. [strict] when the node hosts
         * every context of the service: a policy of no aggregate of the node is then refused, rather than left to the
         * node hosting its aggregate. [build] checks them against the Manifest ([AccessPolicies.of]).
         */
        @JvmOverloads
        fun accessPolicies(
            policies: List<AccessPolicy<*>>,
            aggregatesOf: (Class<*>) -> List<AggregateType>,
            strict: Boolean = true,
        ) = apply {
            accessPolicies = policies
            this.aggregatesOf = aggregatesOf
            strictAccess = strict
        }

        /**
         * Refuses an aggregate that declares access attributes and has no access policy where it is read, not when the
         * engine is built, the refusal ending with [wayOut], the caller's own words for the way out. Only the read side
         * of a spec (`wow-test-query`'s `MemoryQueries`) uses it: it builds the engine over every module on the test's
         * class path, most of whose aggregates a spec never reads, and a spec that reads one names its policy. A node
         * must not: it would start with aggregates no caller may read, which its build refuses at its start, before
         * any request.
         */
        @InternalWowApi
        fun refuseMissingAccessPoliciesAtRead(wayOut: String) = apply { missingAccessAtRead = wayOut }

        /** The application's query filters. */
        fun filters(filters: List<QueryFilter>) = apply { this.filters = filters }

        /** The application's query observers, beside the query log. */
        fun observers(observers: List<QueryObserver>) = apply { this.observers = observers }

        /** The entry gates and the in-process timeout. */
        fun entryPolicy(entryPolicy: QueryEntryPolicy) = apply { this.entryPolicy = entryPolicy }

        /**
         * Who may read each model at all ([ReadAuthorizer]), all of [authorizers] asked in their order: once per query,
         * state read, trace and descriptor ([QueryType.DESCRIBE][me.ahoo.wow.query.filter.QueryType.DESCRIBE]), before
         * anything is read. None by default: every caller may read, the rows still the access policies' and the default
         * rule's.
         */
        fun readAuthorizers(authorizers: List<ReadAuthorizer>) =
            apply { this.readAuthorizer = ReadAuthorizer.allOf(authorizers) }

        /** Resolves delegated remote access policies for governed dataset sources lacking local/declarative IR. */
        fun datasetAccessSourceResolver(resolver: DatasetAccessSourceResolver) =
            apply { this.datasetAccessSourceResolver = resolver }

        /** Layer 3 enterprise policy overlays for datasets, composed monotonically via `AND`. */
        @OptIn(WowSpi::class)
        fun datasetPolicyResolvers(resolvers: List<DatasetPolicyResolver>) =
            apply { this.datasetPolicyResolver = DatasetPolicyResolver.allOf(resolvers) }

        /** The count caches of the snapshot and the events gateways; none by default. */
        fun counts(snapshots: QueryCountCache?, events: QueryCountCache?) = apply {
            snapshotCounts = snapshots
            eventCounts = events
        }

        /** How each aggregate type's events are read: as its model reads them now. */
        fun reading(reading: (AggregateType) -> ((EventRecord) -> EventRecord?)) = apply { this.reading = reading }

        /**
         * The bulkhead of the store each model (snapshots, events, or dataset) is queried on,
         * one instance per store, null for none: the queries of every model on one store share it.
         */
        fun bulkheads(bulkheads: (ref: QueryModelRef) -> QueryBulkhead?) = apply {
            this.bulkheads = bulkheads
        }

        /** Whether each aggregate type's events queries that name no aggregate run ([UnpinnedEvents.ALLOW] by default). */
        fun unpinnedEvents(unpinned: (AggregateType) -> UnpinnedEvents) = apply { this.unpinned = unpinned }

        /** In-memory source of [me.ahoo.wow.api.read.FreshnessSignal] for every model; defaults to [ReadFreshnessSource.NONE]. */
        fun freshness(source: ReadFreshnessSource) = apply { freshness = source }

        fun build(): QueryEngine {
            val following = mutableListOf<AutoCloseable>()
            // An engine that fails to build leaves no listener on the datasets, which outlive it.
            return runCatching { build(following) }.onFailure { following.forEach(AutoCloseable::close) }.getOrThrow()
        }

        /** Builds the engine, adding to [following] what it registers with the datasets on the way. */
        private fun build(following: MutableList<AutoCloseable>): QueryEngine {
            val masks = masks ?: PayloadMasks(manifest, strategies)
            val access = AccessPolicies.of(
                manifest,
                contexts,
                accessPolicies,
                aggregatesOf,
                strictAccess,
                missingAccessAtRead,
                hasReadAuthorizer = readAuthorizer !== ReadAuthorizer.ALLOW_ALL,
            )
            resolveLineage(access)
            val catalog = catalog().also { following += it.following }
            val observer = trackedQueryObserver(listOf(QueryLogObserver()) + observers)
            val ownerships = QueryOwnership.of(manifest)
            val scope = scopePolicies(ownerships, access.ownerRestrictions(datasets::get), access)
            val gatewayPolicies = scope + accessPolicy(access) + policies
            following += datasets.requireAccess(access)
            val snapshots = snapshotGateways(catalog, gatewayPolicies, observer)
            val queried = snapshots.mapNotNull { it.ref.aggregate }.toSet()
            val policyGateways = policyGateways(catalog, queried, gatewayPolicies, access)
            val events = ManifestTypes.events(manifest, contexts).mapNotNull { type ->
                val binding = eventBackend?.binding(type) ?: return@mapNotNull null
                val ref = QueryModelRef.Events(type)
                EventQueryGateways.create(
                    aggregateType = type,
                    backend = binding.backend.under(bulkheads(ref)),
                    schemaProvider = catalog.provider(ref),
                    filters = filters,
                    policies = gatewayPolicies,
                    observer = observer,
                    entryPolicy = entryPolicy,
                    counts = eventCounts,
                    masks = masks,
                    reading = reading(type),
                    unpinned = unpinned(type),
                    authorizer = readAuthorizer,
                    freshness = { freshness.events(type) },
                )
            }
            val datasetGateways = datasetGateways(catalog, gatewayPolicies, observer)
            return QueryEngine(
                catalog,
                snapshots,
                events,
                policyGateways,
                datasetGateways,
                datasetVisibility ?: DatasetVisibility.of(access, ownerships),
                masks,
                observer,
                tenants,
                ownerships,
                crossTenant,
                access,
                readAuthorizer,
                manifest.contexts.associate { c -> c.name to c.errors.associate { it.code to it.status } },
                manifest.errors.associate { it.code to it.status },
            )
        }

        /**
         * The policy gateways of the types whose snapshots are not [queried], when an access or an application's
         * policy may hide an aggregate from a caller of its scope: a state read checks them through one.
         */
        private fun policyGateways(
            catalog: QuerySchemaCatalog,
            queried: Set<AggregateType>,
            gatewayPolicies: List<QueryPolicy>,
            access: AccessPolicies,
        ): List<QueryGateway> {
            if (policies.isEmpty() && access.governed.isEmpty()) {
                return emptyList()
            }
            return ManifestTypes.hosted(manifest, contexts).filterNot(queried::contains).map { type ->
                SnapshotPolicyGateway(type, catalog.policyProvider(type), gatewayPolicies, entryPolicy)
            }
        }

        /** The gateway of each dataset over the dataset backend; none without one, with a warning if any is declared. */
        private fun datasetGateways(
            catalog: QuerySchemaCatalog,
            gatewayPolicies: List<QueryPolicy>,
            observer: QueryObserver,
        ): DatasetQueryGateways {
            val factory = datasetBackend
            if (factory == null) {
                if (datasets.all.isNotEmpty()) {
                    logger.warn {
                        "No dataset query backend is wired: the datasets ${datasets.all.map { it.name }} are not " +
                            "served; add wow-clickhouse with wow.clickhouse.endpoint, or a QueryBindings<QueryDataset> bean."
                    }
                }
                return DatasetQueryGateways.NONE
            }
            return DatasetQueryGateways.of(
                datasets,
                catalog,
                factory,
                filters = filters,
                policies = gatewayPolicies,
                observer = observer,
                entryPolicy = entryPolicy,
                bulkhead = { name -> bulkheads(QueryModelRef.Dataset(name)) },
                authorizer = readAuthorizer,
                policyResolver = datasetPolicyResolver,
                freshness = freshness::dataset,
            )
        }

        /** The types whose snapshots a backend serves. */
        private fun servedSnapshots(): List<AggregateType> =
            if (snapshotBackend == null) {
                emptyList()
            } else {
                ManifestTypes.snapshots(manifest, contexts).filter(servesSnapshots)
            }

        private fun catalog(): QuerySchemaCatalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(snapshotBackend, datasetBackend, datasets, eventBackend),
            compiler = QueryModelCompiler.of(
                listOf(ManifestStateSchemas(manifest, strategies)) + sources,
                sensitivity,
                datasets,
                EventsQuerySchemas(manifest, strategies),
            ),
            aggregates = (servedSnapshots() + ManifestTypes.events(manifest, contexts)).distinct(),
            datasets = datasets,
        )

        private fun snapshotGateways(
            catalog: QuerySchemaCatalog,
            gatewayPolicies: List<QueryPolicy>,
            observer: QueryObserver,
        ): List<QueryGateway> {
            val factory = snapshotBackend ?: return emptyList()
            return servedSnapshots().map { type ->
                val ref = QueryModelRef.Snapshot(type)
                DefaultQueryGateway(
                    ref = ref,
                    backend = checkNotNull(factory.binding(type)) {
                        "The snapshots of $type are served, but the snapshot query backend answers no binding for them."
                    }.backend.under(bulkheads(ref)),
                    schemaProvider = catalog.provider(ref),
                    filters = filters,
                    policies = gatewayPolicies,
                    observer = observer,
                    entryPolicy = entryPolicy,
                    counts = snapshotCounts,
                    authorizer = readAuthorizer,
                    unavailable = {
                        snapshotsRemoved(type)?.let { QueryDatasetUnavailableException.snapshotsRemoved(type, it) }
                    },
                    freshness = { freshness.snapshots(type) },
                )
            }
        }

        /**
         * The scope policy every gateway runs first, the owner applying to the aggregates the Manifest says belong to
         * their owners, the owner and space to those without an access policy of their own.
         */
        private fun scopePolicies(
            ownerships: QueryOwnership,
            restrictions: OwnerRestrictions,
            access: AccessPolicies,
        ): List<QueryPolicy> = listOf(
            ScopeQueryPolicy(
                tenants,
                ownerships = ownerships,
                restrictions = restrictions,
                crossTenant = crossTenant,
                access = access,
            ),
        )

        /** The access policies' query policy, when an aggregate has one. */
        /**
         * Serves each dataset with its source's protection, held to its table, as its backend tells them
         * ([DatasetLineages]); bindings that tell no table's source are logged once.
         */
        private fun resolveLineage(access: AccessPolicies) {
            val backend = datasetBackend ?: return
            val sources = backend as? QueryDatasetSources ?: QueryDatasetSources.NONE.also {
                logger.warn {
                    "The dataset bindings $backend tell no table's source: a dataset of \"lineage\": \"none\" is " +
                        "served as declared, unchecked against its table, and any other is unavailable."
                }
            }
            datasets.resolveLineage(DatasetLineages(sources, strategies, access::hasPolicy, access::has)::resolve)
        }

        private fun accessPolicy(access: AccessPolicies): List<QueryPolicy> =
            if (access.governed.isEmpty() && datasetBackend == null) {
                emptyList()
            } else {
                listOf(AccessQueryPolicy(access, datasetAccessSourceResolver, readAuthorizer))
            }

        /**
         * Refuses a dataset bound to an aggregate the node does not have ([QueryDatasetScope.access]), now and as one
         * joins: no policy of it could decide its rows.
         */
        private fun QueryDatasets.requireAccess(access: AccessPolicies): AutoCloseable {
            if (this === QueryDatasets.NONE) return AutoCloseable {}
            val check = { dataset: QueryDataset ->
                val bound = dataset.scope.access?.aggregate
                require(bound == null || access.has(bound)) {
                    "Dataset [${dataset.name}] is bound to the aggregate $bound, which is not an aggregate of this " +
                        "node: its access policy cannot decide the dataset's rows."
                }
            }
            // Under the lock every change commits in: a dataset that joined between the check and the listener would
            // be checked by neither.
            return synchronized(this) {
                all.forEach(check)
                listen(
                    object : QueryDatasetListener {
                        override fun validate(change: QueryDatasetChange) {
                            if (change !is QueryDatasetChange.Removed) check(change.dataset)
                        }

                        override fun apply(change: QueryDatasetChange) = Unit
                    },
                )
            }
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
