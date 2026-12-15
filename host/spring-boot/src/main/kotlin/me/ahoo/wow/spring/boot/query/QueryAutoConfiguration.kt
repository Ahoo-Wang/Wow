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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.client.AccessResolveClient
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.PeerClients
import me.ahoo.wow.client.RoutedQueryApi
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.http.ops.QueryIndexDrops
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.read.CommittedStateReads
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.ContextQueries
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.admission.AdaptiveLimitOptions
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.cache.QueryCountCache
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.ManifestTypes
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.DatasetAccessSourceResolver
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.GovernedAggregates
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaSource
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowAutoConfiguration.Companion.INTERNAL_HTTP_CLIENT
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.node.NodeIdentity
import me.ahoo.wow.spring.boot.node.QueryStreamsLifecycle
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.observability.NodeReadinessPart
import me.ahoo.wow.spring.boot.store.BeanStoreResources
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.storeDdlKey
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.net.http.HttpClient
import java.nio.file.Path
import kotlin.time.toKotlinDuration

/**
 * The query plane, active when wow-query is on the classpath (wow-http brings it)
 * and `wow.query.enabled` is not off. Over the node's Manifest it builds:
 *
 * - a [SnapshotQueryBackend] chosen by the classpath as the stores are: the application's own
 *   `QueryBindings<AggregateType>` bean when it has one, else, for each aggregate type, the query provider of the store its
 *   snapshot queries read: its primary snapshot store, or the one of its snapshot stores
 *   `wow.aggregates.[<context>.<aggregate>].query.snapshot.store` names (an Elasticsearch store, say); the snapshots in memory (or of the application's own
 *   [me.ahoo.wow.runtime.node.BackendFactory]) are not queried without one, and their routes are not served;
 * - the [EventQueryBackend] of each aggregate type's log store, from the query provider of the store's type
 *   (PostgreSQL or MongoDB in place, a log in memory scanned in memory unless `wow.query.memory.enabled` is false,
 *   any other log not queried), and the [QueryDatasets] of the dataset files ([HostDatasets]);
 * - the [QueryEngine]: this maps `wow.query.*` (sensitivity, the entry gates, the count caches)
 *   and the application's beans (its `QueryBindings<QueryDataset>`, [MaskStrategyResolver], [QuerySchemaSource],
 *   [ReadAuthorizer], [QueryFilter], [QueryObserver] and [DatasetVisibility] beans, and the [AccessPolicy] of each
 *   aggregate, which the engine checks against the Manifest) onto [QueryEngine.Builder], whose are
 *   every rule of the read side: the Catalog, the gateways of the three models and their policies, the policy gateways
 *   of the types whose snapshots are not queried and the state reads' [me.ahoo.wow.query.engine.ReadFacade]. The host decides no query policy itself (an architecture rule holds it);
 * - the node's typed [NodeQueryApi], in process over the same engine, under `wow.query.budgets.in-process.*`, a
 *   caller's queries and trusted code's;
 * - [HttpQueries], which the public routes serve (the datasets under `/wow/dataset`, seen as [DatasetVisibility]
 *   says: the application's bean, else by scope), and [QueryIndexesLifecycle], which manages
 *   the `x-wow-index` indexes at startup as each store's `ddl` says.
 */
@AutoConfiguration(after = [WowAutoConfiguration::class])
@ConditionalOnClass(name = [QUERY_MODULE])
@ConditionalOnProperty(prefix = QueryProperties.PREFIX, name = ["enabled"], matchIfMissing = true)
class QueryAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowQueryProperties(environment: Environment): QueryProperties = QueryProperties.of(environment)

    /** The node's queries, once it has a [ServiceNode]. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(ServiceNode::class)
    class NodeQueries {
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowQueryEntryPolicy(properties: QueryProperties): QueryEntryPolicy =
            configured(QueryProperties.PREFIX) { properties.entryPolicy() }

        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowSnapshotQueryBackend(
            manifest: Manifest,
            node: ServiceNode,
            backends: HostBackends,
            applicationBindings: ObjectProvider<QueryBindings<AggregateType>>,
            wow: ObjectProvider<WowProperties>,
        ): SnapshotQueryBackend {
            applicationBindings.ifAvailable?.let { return SnapshotQueryBackend(it) }
            // One backend per store the snapshots are on, each type's routed to its store's, from the
            // query provider of the store's type, with the store's own query settings.
            val byStore = backends.layout?.snapshotStores.orEmpty().associateWith { name ->
                val store = backends.stores.getValue(name)
                val options = wow.ifAvailable.storeQueryOptions(name)
                store.facet<StoreQueries>()?.snapshots(options)?.let { SnapshotQueryBackend.of(it, options.indexDdl) }
            }
            val types = ManifestTypes.snapshots(manifest, node.contexts.keys)
            // A type's snapshot queries read its copy where it has one, else its own store; its commands and its state
            // reads read its own store whatever the queries read.
            val storeOf = { type: AggregateType -> backends.querySnapshotStoreOf(type)?.name }
            val backend = SnapshotQueryBackend.routing(types, storeOf) { type -> storeOf(type)?.let(byStore::get) }
            val unserved = types.filterNot(backend::serves)
            if (unserved.isNotEmpty()) {
                logger.info {
                    "No snapshot query backend serves the snapshots of $unserved (${backends.type ?: "the application's"} " +
                        "stores): they are not queried; give the node a QueryBindings<AggregateType> bean to query them (the " +
                        "memory backend serves them unless wow.query.memory.enabled is false)."
                }
            }
            return backend
        }

        /**
         * The `events` query backend of each aggregate type, by its events store: the store
         * `wow.aggregates.[<context>.<aggregate>].query.events.store` names (an Elasticsearch store its event search
         * Sink writes, say), else the store its log is on. The application's own [EventQueryBackend] bean when it
         * has one, else the one of the query provider of the store's type: PostgreSQL's or MongoDB's over
         * the log in place (the store's `query-read-preference`), Elasticsearch's over the Sink's events index, and a
         * log in memory scanned in memory unless `wow.query.memory.enabled` is false, as its snapshots are queried
         * then.
         * Any other log, in memory without it, on a store whose type has no query provider, or the
         * application's own, is not queried: its `events` model is not served, and an info log says so. A store named
         * for a type that cannot serve its `events` queries fails the start.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowEventQueryBackend(
            manifest: Manifest,
            models: WowModels,
            backends: HostBackends,
            wow: ObjectProvider<WowProperties>,
        ): EventQueryBackend {
            val layout = backends.layout
            val configured = HostEventStores.configured(wow.ifAvailable, backends.stores.keys)
            val byStore = (layout?.logStores.orEmpty() + configured.values).associateWith { name ->
                val store = backends.stores.getValue(name)
                val options = wow.ifAvailable.storeQueryOptions(name)
                store.facet<StoreQueries>()?.events(options)
            }
            configured.forEach { (type, name) ->
                configNotNull(
                    byStore[name],
                    "wow.aggregates.[${type.context}.${type.name}].query.events.store",
                    "Name a store whose events a query backend reads.",
                    name,
                ) {
                    "wow.aggregates.[${type.context}.${type.name}].query.events.store is $name, a store of type " +
                        "${backends.stores.getValue(name).type} whose events are not queried."
                }
            }
            val storeOf = { type: AggregateType -> configured[type] ?: layout?.logStoreOf(type) }
            val indexed = { type: AggregateType ->
                storeOf(type)?.let(byStore::get)?.takeIf { it.managesIndexes }
            }
            val backend = EventQueryBackend(
                store = { type -> storeOf(type)?.takeIf { byStore[it] != null } },
                prepare = { type -> indexed(type)?.prepare(type) },
                indexes = { type, plan -> indexed(type)?.manageIndexes(type, plan) ?: QueryIndexReport.NONE },
                manages = { type -> indexed(type) != null },
                inspect = { type, plan -> indexed(type)?.inspectIndexes(type, plan) ?: QueryIndexReport.NONE },
                drop = { type, plan -> indexed(type)?.dropUnplannedIndexes(type, plan).orEmpty() },
                ddl = { type -> storeOf(type)?.let { wow.ifAvailable.storeQueryOptions(it).indexDdl } ?: Ddl.NONE },
            ) { type -> storeOf(type)?.let(byStore::get)?.binding(type) }
            // The node's contexts, without the node: the node's state rebuilds replay under these stores' bounds.
            val unserved = ManifestTypes.events(manifest, models.models.mapTo(HashSet()) { it.type.context })
                .filter { backend.binding(it) == null }
            if (unserved.isNotEmpty()) {
                logger.info {
                    "No events query backend serves the logs of $unserved (${backends.type ?: "the application's"} " +
                        "stores): their events are not queried; give the node an EventQueryBackend bean to query them " +
                        "(the memory backend serves them unless wow.query.memory.enabled is false)."
                }
            }
            return backend
        }

        /**
         * The datasets of the dataset files, `wow.query.dataset.config-directory` first, then
         * the classpath; an application may give its own [QueryDatasets], or add to this one while the node runs.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowQueryDatasets(properties: QueryProperties, beanFactory: ConfigurableListableBeanFactory): QueryDatasets =
            HostDatasets.load(
                Path.of(properties.dataset.configDirectory),
                beanFactory.beanClassLoader ?: QueryAutoConfiguration::class.java.classLoader,
            )

        /**
         * Which of the service's aggregates its access policies govern, as its [QueryEngine] resolved them: what the
         * ClickHouse Sink records of each aggregate in `wow_catalog`, so that the analytics catalog refuses their rows.
         * Asked when a Sink describes its tables, once the node has started.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowGovernedAggregates(engine: ObjectProvider<QueryEngine>): GovernedAggregates =
            GovernedAggregates.deferred { engine.getObject().access.governedAggregates() }

        /**
         * Layer 2 remote partial-evaluation client calling each owning context's internal
         * `POST /wow/internal/access/resolve` endpoint with the request's forwarded end-user identity headers
         * ([UserCredential.FORWARDED], never bare `Wow-Call`) and short-TTL fail-closed caching.
         */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnBean(EndpointResolver::class, NodeIdentity::class)
        @InternalWowApi
        fun wowAccessResolveClient(
            identity: NodeIdentity,
            endpoints: EndpointResolver,
            @Qualifier(INTERNAL_HTTP_CLIENT) client: HttpClient,
            wow: ObjectProvider<WowProperties>,
        ): AccessResolveClient = AccessResolveClient(
            service = identity.service,
            endpoints = endpoints,
            identityHeaders = UserCredential.FORWARDED::headers,
            httpClient = client,
            requestTimeout = (wow.ifAvailable ?: WowProperties()).peer.timeout.toKotlinDuration(),
        )

        /**
         * Resolves governed wide-table sources without a local policy or Layer 1 declarative IR via Layer 2
         * [AccessResolveClient] when available, failing closed otherwise.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowDatasetAccessSourceResolver(
            client: ObjectProvider<AccessResolveClient>,
        ): DatasetAccessSourceResolver =
            client.ifAvailable?.let(::RemoteDatasetAccessSourceResolver) ?: DatasetAccessSourceResolver.FAIL_CLOSED

        /**
         * The node's read side: the [QueryEngine] of the Manifest over the snapshot, events and dataset
         * backends, the application's schema sources, mask strategies, access policies, read authorizers, filters and
         * observers and its count caches, under `wow.query.*` (sensitivity, entry policy). The engine
         * holds every security rule of the read side; this only maps the configuration onto it.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowQueryEngine(
            manifest: Manifest,
            node: ServiceNode,
            properties: QueryProperties,
            backend: SnapshotQueryBackend,
            events: EventQueryBackend,
            datasets: QueryDatasets,
            entryPolicy: QueryEntryPolicy,
            beans: QueryBeans,
            counts: ObjectProvider<QueryCountCache>,
            masks: PayloadMasks,
            stores: QueryStores,
            wow: ObjectProvider<WowProperties>,
        ): QueryEngine = QueryEngine.Builder(manifest)
            .contexts(node.contexts.keys)
            .snapshots(backend.bindings, backend::serves)
            .snapshotsRemoved(node.snapshotStatus::removedFrom)
            .events(events.bindings)
            .datasets(datasets, beans.datasetBindings.bindings)
            .datasetVisibility(beans.datasetVisibility.ifAvailable)
            .schemaSources(beans.sources.orderedStream().toList())
            .maskStrategies(beans.strategies.getIfAvailable { MaskStrategyResolver.NONE })
            .sensitivity(properties.sensitivity.policy())
            .masks(masks)
            // The tenants commands and state reads act in.
            .tenants(node.gateway.tenants)
            .crossTenant(properties.allowCrossTenant)
            .accessPolicies(
                beans.access.orderedStream().toList(),
                node.aggregatesByState(),
                // A node of some of the service's contexts leaves the policies of the others' aggregates to theirs.
                strict = wow.ifAvailable?.contexts?.selection()?.isAll != false,
            )
            .readAuthorizers(beans.readers.orderedStream().toList())
            .datasetAccessSourceResolver(
                beans.datasetAccessSources.getIfAvailable { DatasetAccessSourceResolver.FAIL_CLOSED },
            )
            .datasetPolicyResolvers(beans.datasetPolicies.orderedStream().toList())
            .filters(beans.filters.orderedStream().toList())
            .observers(beans.observers.orderedStream().toList())
            .entryPolicy(entryPolicy)
            .bulkheads { type, model ->
                when (model) {
                    QueryModel.SNAPSHOT -> backend.storeOf(type)?.let(stores.bulkheads::get)
                    QueryModel.EVENTS -> events.storeOf(type)?.let(stores.bulkheads::get)
                    QueryModel.DATASET -> stores.datasets
                    else -> null
                }
            }
            .unpinnedEvents(stores::unpinned)
            .counts(
                counts.ifAvailable,
                // The events' own cache (a cache is keyed by type, not by model), valid while the type's snapshot
                // write checkpoint holds, which moves as the snapshots follow the log: off unless asked, as the
                // log runs ahead of that checkpoint.
                counts.ifAvailable?.takeIf { properties.countCache.events.enabled }?.let {
                    QueryCountCache(
                        node::snapshotCheckpointOf,
                        properties.countCache.options()
                    )
                },
            )
            .reading { type ->
                val context = node.contexts[type.context]
                // Events read as the model reads them now: current names and revisions, as typed.
                val model = context?.models?.firstOrNull { it.type == type }
                if (context == null || model == null) {
                    { it }
                } else {
                    { record -> context.codec.current(model, record) }
                }
            }
            .build()
            // The models this engine's gateways compile, compiled now over the in-memory storage's facts: one no query
            // could run on fails the start; a real storage's own facts are met at the first query (#7725).
            .also { engine -> runBlocking { engine.requireModels() } }

        /**
         * How the queries of each store run: the bulkheads of the stores (`wow.stores.<name>.query.
         * max-concurrent`, `wow.query.max-concurrent`, else the provider's from its pool), and whether each type's
         * events queries that name no aggregate run. They are built before the node, which replays its states under
         * them ([wowReplayGate]), so they take none of its beans: the node's write pressure is read as the bounds adapt
         * ([HostQueryNode]), and the events backend, which the application's may build over the node, when a query asks.
         */
        @Bean
        @InternalWowApi
        fun wowQueryStores(
            node: HostQueryNode,
            properties: QueryProperties,
            backends: HostBackends,
            events: ObjectProvider<EventQueryBackend>,
            wow: ObjectProvider<WowProperties>,
        ): QueryStores {
            val settings = wow.ifAvailable
            val backend by lazy { events.getObject() }
            // The bounds are wow-query's: the host maps its properties onto their settings.
            return configured(QueryProperties.PREFIX) {
                QueryStores.of(
                    properties.storeSettings(settings?.stores.orEmpty()),
                    backends.stores,
                    { name -> HostQueryBulkheads.pressureOf(node::started, name, backends.stores[name]) },
                ) { type ->
                    HostQueryBulkheads.unpinned(
                        type,
                        backend.storeOf(type),
                        properties.events.unpinned,
                        settings
                    )
                }
            }
        }

        /**
         * Evaluates the adaptive query bounds of the stores every period of their options, from the
         * bean's start to its end.
         */
        /** The node whose write pressure the stores' query bounds adapt to, once the context has built it. */
        @Bean
        @InternalWowApi
        fun wowQueryNode(nodes: ObjectProvider<ServiceNode>): HostQueryNode = HostQueryNode(nodes)

        @Bean(initMethod = "start", destroyMethod = "close")
        @InternalWowApi
        fun wowAdaptiveQueryLimits(stores: QueryStores): AdaptiveQueryLimits =
            AdaptiveQueryLimits(stores.limits, AdaptiveLimitOptions.DEFAULT_INTERVAL)

        /**
         * How the state reads replay the log of an aggregate without a snapshot, and the node's subscriptions
         * rebuild a state: under the query bulkhead of its log store, as that store's queries run; and whether that
         * store's writes pressed, as its adaptive bound read them, which the access walk gives way to. The node is
         * built with it ([ServiceNode]'s `replayGate`), so it depends on no bean of the node's.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowReplayGate(stores: QueryStores, backends: HostBackends): ReplayGate =
            if (stores.bulkheads.isEmpty()) {
                ReplayGate.OPEN
            } else {
                object : ReplayGate {
                    override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T =
                        stores.replay(backends.layout?.logStoreOf(ref.type), read)

                    override fun pressed(type: AggregateType): Boolean =
                        stores.pressed(backends.layout?.logStoreOf(type))

                    override fun toString(): String = "ReplayGate($stores)"
                }
            }

        /**
         * The bindings of the datasets: the application's `QueryBindings<QueryDataset>` bean, else the one dataset
         * backend on the class path that is available ([HostDatasets.provided]), else none.
         */
        @Bean(DATASET_BINDINGS)
        @InternalWowApi
        fun wowDatasetBindings(
            application: ObjectProvider<QueryBindings<QueryDataset>>,
            beanFactory: ConfigurableListableBeanFactory,
            environment: Environment,
        ): HostDatasetBindings = application.ifAvailable?.let { HostDatasetBindings(it) } ?: HostDatasetBindings(
            HostDatasets.provided(
                HostDatasets.providers(beanFactory.beanClassLoader),
                BeanStoreResources(beanFactory, DATASET_BINDINGS),
                ProviderSettingsSource(environment),
            ),
            provided = true,
        )

        /** The application's beans the engine is built of, which it may give or not. */
        @Bean
        @InternalWowApi
        fun wowQueryBeans(
            datasetBindings: HostDatasetBindings,
            datasetVisibility: ObjectProvider<DatasetVisibility>,
            strategies: ObjectProvider<MaskStrategyResolver>,
            sources: ObjectProvider<QuerySchemaSource>,
            filters: ObjectProvider<QueryFilter>,
            observers: ObjectProvider<QueryObserver>,
            access: ObjectProvider<AccessPolicy<*>>,
            readers: ObjectProvider<ReadAuthorizer>,
            datasetAccessSources: ObjectProvider<DatasetAccessSourceResolver>,
            datasetPolicies: ObjectProvider<DatasetPolicyResolver>,
        ): QueryBeans = QueryBeans(
            datasetBindings,
            datasetVisibility,
            strategies,
            sources,
            filters,
            observers,
            access,
            readers,
            datasetAccessSources,
            datasetPolicies,
        )

        /** The engine's schema Catalog. */
        @Bean
        @InternalWowApi
        fun wowQuerySchemaCatalog(engine: QueryEngine): QuerySchemaCatalog = engine.catalog

        /**
         * The engine's dataset gateways; the dataset bindings forget a dataset that leaves the [QueryDatasets].
         */
        @Bean
        @InternalWowApi
        fun wowDatasetQueryGateways(
            engine: QueryEngine,
            datasets: QueryDatasets,
            datasetBindings: HostDatasetBindings,
        ): DatasetQueryGateways = engine.datasets.also {
            datasetBindings.bindings?.let { HostDatasets.forgetOnRemoval(datasets, it) }
        }

        /**
         * Subscribes this host's [QueryDatasets] to an analytics catalog's incremental publication feed when
         * `wow.query.dataset.catalog.enabled=true`.
         */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(
            prefix = "${QueryProperties.PREFIX}.dataset.catalog",
            name = ["enabled"],
            havingValue = "true",
        )
        @InternalWowApi
        fun wowDatasetCatalogSubscriber(
            datasets: QueryDatasets,
            properties: QueryProperties,
            @Suppress("UnusedParameter") engine: QueryEngine,
        ): HostDatasetCatalogSubscriber = HostDatasetCatalogSubscriber(
            datasets = datasets,
            options = HostDatasetCatalogOptions.from(properties.dataset),
        )

        /**
         * The count cache of the snapshot gateways, unless `wow.query.count-cache.enabled` is off: each
         * count valid while the snapshot write checkpoint of its type on this node
         * ([me.ahoo.wow.runtime.node.ContextNode.snapshotCheckpoint]) holds.
         */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = QueryProperties.PREFIX, name = ["count-cache.enabled"], matchIfMissing = true)
        @InternalWowApi
        fun wowQueryCountCache(node: ServiceNode, properties: QueryProperties): QueryCountCache = QueryCountCache(
            { type -> node.contexts[type.context]?.snapshotCheckpoint(type) },
            configured("${QueryProperties.PREFIX}.count-cache") { properties.countCache.options() },
        )

        /** The query models the public routes serve: the engine's, `wow.query.budgets.http.default-list-size`. */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowHttpQueries(engine: QueryEngine, node: ServiceNode, properties: QueryProperties): HttpQueries =
            configured(QueryProperties.PREFIX) {
                HttpQueries.of(
                    engine,
                    properties.budgets.http.defaultListSize,
                    node.snapshotStatus,
                    properties.stream.streams(),
                    properties.sensitivity.displayShared,
                )
            }

        /**
         * The node's typed [NodeQueryApi]: the [engine]'s gateways and read facade, each aggregate
         * type found by its model's state class, its states read as the public port's state reads, its lists defaulted
         * by `wow.query.budgets.in-process.default-list-size` and its streams read in `wow.query.stream.chunk-size` chunks.
         * An application replaces it by declaring a [NodeQueryApi] bean, not by calling this method.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowQueryApi(
            engine: QueryEngine,
            node: ServiceNode,
            properties: QueryProperties,
            reads: ObjectProvider<StateReads>,
            peers: PeerClients,
            wow: ObjectProvider<WowProperties>,
        ): NodeQueryApi {
            val models = node.contexts.values.flatMap { it.models }
            val local = configured(QueryProperties.PREFIX) {
                inProcessQueryApi(
                    engine,
                    models,
                    reads,
                    properties,
                    wow.ifAvailable?.http?.errorStatuses().orEmpty(),
                )
            }
            // The peer contexts of wow.peers are read over HTTP.
            return if (peers.contexts.isEmpty()) {
                local
            } else {
                RoutedQueryApi(local, peers, models.mapTo(HashSet()) { it.stateType })
            }
        }

        /** The node's own queries, bounded by [properties]' in-process list size and stream chunks. */
        private fun inProcessQueryApi(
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

        /**
         * The queries of the subscription handlers ([ContextQueries.of]): the node's [NodeQueryApi] pinned to the tenant
         * of each commit, as trusted code; an application's own [NodeQueryApi] bean as a caller of that tenant.
         */
        @Bean
        @ConditionalOnMissingBean
        @InternalWowApi
        fun wowContextQueries(api: NodeQueryApi): ContextQueries = ContextQueries.of(api)

        /** Ends the open query streams before the public server's graceful shutdown waits for them. */
        @Bean
        @InternalWowApi
        fun wowQueryStreamsLifecycle(queries: HttpQueries): QueryStreamsLifecycle = QueryStreamsLifecycle(
            queries.streams
        )

        @Bean
        @InternalWowApi
        fun wowQueryIndexesLifecycle(
            manifest: Manifest,
            node: ServiceNode,
            wow: ObjectProvider<WowProperties>,
            backend: SnapshotQueryBackend,
            events: EventQueryBackend,
            catalog: QuerySchemaCatalog,
        ): QueryIndexesLifecycle = QueryIndexesLifecycle(
            manifest,
            ManifestTypes.snapshots(manifest, node.contexts.keys),
            backend,
            catalog,
            events,
            ManifestTypes.events(manifest, node.contexts.keys),
            node::launchWorker,
        ) { store ->
            storeDdlKey(wow.ifAvailable, store)
        }

        /**
         * The calling node's drop of an aggregate type's unplanned query indexes, which the operator's route serves
         * ([me.ahoo.wow.http.ops.queryIndexRoutes]): only where the host manages indexes under `auto`, so that under
         * `validate` and `none`, where the stores drop nothing, the route is not served at all.
         */
        @Bean
        @InternalWowApi
        fun wowQueryIndexDrops(lifecycle: QueryIndexesLifecycle): QueryIndexDrops? =
            lifecycle.takeIf { it.manages }?.let { QueryIndexDrops(it::drop) }

        /**
         * The node's readiness as far as its query indexes go ([QueryIndexesLifecycle.readiness]): only where the host
         * builds them under `auto`, so nothing is named where nothing is built.
         */
        @Bean
        @InternalWowApi
        fun wowQueryIndexesReadiness(lifecycle: QueryIndexesLifecycle): NodeReadinessPart? =
            lifecycle.takeIf { it.manages }?.let { NodeReadinessPart(it::readiness) }
    }

    private companion object {
        val logger = KotlinLogging.logger {}

        /** The name of the [HostDatasetBindings] bean, which closes the bindings a dataset backend opened. */
        const val DATASET_BINDINGS: String = "wowDatasetBindings"
    }
}

/** A class of wow-query, present only when the application has the module. */
internal const val QUERY_MODULE = "me.ahoo.wow.query.QueryModule"

/** The aggregate types this node serves whose state is of a class: what an access policy of that state governs. */
private fun ServiceNode.aggregatesByState(): (Class<*>) -> List<AggregateType> {
    val byState = registry.models.groupBy({ it.stateType }, { it.type })
    return { stateType -> byState[stateType].orEmpty() }
}

/** The snapshot write checkpoint of [type] on this node, or null when its context is not hosted here. */
private suspend fun ServiceNode.snapshotCheckpointOf(type: AggregateType): Long? =
    contexts[type.context]?.snapshotCheckpoint(type)
