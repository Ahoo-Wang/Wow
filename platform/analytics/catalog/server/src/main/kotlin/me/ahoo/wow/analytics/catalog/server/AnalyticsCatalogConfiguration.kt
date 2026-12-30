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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetPolicy
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetSources
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetWarehouse
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.clickhouse.ClickHouseClients
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.cosec.CoSecCommandAuthorizer
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.platform.console.ConsoleViewStoreRoutes
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.platform.console.relay.RelayLifecycle
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import me.ahoo.wow.spring.boot.store.HostBackends
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/**
 * The analytics catalog's beans: who calls it and what each caller may send or read, and the catalog's ports.
 *
 * - Who calls it: CoSec's callers, from the identity the CoSec gateway verified and forwarded (the `cosec` profile,
 *   CoSec's gateway mode reading `CoSec-Identity`); in development without CoSec, the host's, from the `Wow-*`
 *   identity headers any client sets (`DevelopmentCallerResolver`), of which a request without a user is no caller
 *   here ([requireSignedInCaller]): it is answered 401, as behind the gateway. A node outside development without
 *   CoSec does not start.
 * - What each may send: [AnalyticsCatalogAuthorizer], by role, or CoSec's policies when CoSec decides the requests
 *   itself (its `AuthorizationChecker`) and `wow.cosec.authorizer.enabled` is on; what each may read:
 *   [AnalyticsCatalogReaderRole]; which service route each may call: [CatalogRouteAuthorizer], and CoSec's policies
 *   too where they decide.
 * - The ClickHouse client: one client of `wow.clickhouse.endpoint` and its credentials ([ClickHouseClients]) the
 *   catalog, its datasets' warehouse, and the host's Sink and dataset backend share, closed with the context.
 * - The catalog: the [WarehouseCatalog] of the ClickHouse server that client reaches, over
 *   `wow.analytics.catalog.databases` (`wow.clickhouse.database` when none), or [WarehouseCatalog.NONE] without one; the [TrustedWriters] of `wow.analytics.catalog.trusted-writers`,
 *   and the [CatalogInserterWatcher] that warns of any other account that may insert into a `wow_catalog`; the
 *   [KnownAggregates] of the sources' snapshots (plus the host's own Manifest aggregates for dataset name checks); the [DatasetSources] a dataset's definition is checked against,
 *   the sources' latest states; and the [CatalogWatcher] that syncs what changed every
 *   `wow.analytics.catalog.refresh-interval` with its `catalogWatch` health component (covering both watchers),
 *   unless `wow.analytics.catalog.watch.enabled=false`; the inserters' own component, `catalogInserters`, is there
 *   either way. Of the nodes running each watcher, one holds its lease ([acquireWatchLease]).
 * - The datasets (-2): the [DatasetWarehouse] their versions' views are created in, on the same
 *   ClickHouse server ([DatasetWarehouse.NONE] without one), the [DatasetPolicy] of `wow.analytics.catalog.datasets.*`,
 *   the [DatasetUpgradeRecompiler] that has every published version compiled again after a start, and, unless
 *   `wow.analytics.catalog.datasets.serving.enabled=false`, the [DatasetPublicationWatcher] that serves the published
 *   versions on this node, with its readiness (`datasetPublications`, out of service until its first read) and its
 *   metrics (`wow.analytics.catalog.datasets.sync.age`, `wow.analytics.catalog.datasets.publication.lag`, seconds,
 *   and `wow.analytics.catalog.datasets.refused`).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AnalyticsCatalogProperties::class, ConsoleProperties::class)
class AnalyticsCatalogConfiguration {
    /**
     * Who sends what: steps aside when CoSec decides ([CoSecCommandAuthorizer], its policies alone, this one then having
     * no objection); otherwise the catalog's roles decide ([AnalyticsCatalogAuthorizer]).
     */
    @Bean
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun analyticsCatalogAuthorizer(cosec: ObjectProvider<CoSecCommandAuthorizer>): CommandAuthorizer =
        if (cosec.ifAvailable == null) AnalyticsCatalogAuthorizer() else CommandAuthorizer.ALLOW_ALL

    @Bean
    fun analyticsCatalogReaderRole(): ReadAuthorizer = AnalyticsCatalogReaderRole()

    /** Who calls the catalog's service routes, by role, whether or not CoSec's policies decide them too. */
    @Bean
    fun catalogRouteAuthorizer(): ServiceRouteAuthorizer = CatalogRouteAuthorizer()

    /** The catalog's roles, declared platform roles: the edge refuses a caller of another tenant that holds one. */
    @Bean
    fun analyticsCatalogPlatformRoles(): PlatformRoles = AnalyticsCatalogRoles.PLATFORM

    /** Shutdown signal aborting open view-store relay streams after the web server stops. */
    @Bean
    fun analyticsCatalogRelayLifecycle(): RelayLifecycle = RelayLifecycle()

    /**
     * Runtime console configuration (`GET /console-config.json`) and, when enabled with an upstream URL, the
     * server-side `/view-store/...` relay.
     */
    @Bean
    fun analyticsCatalogConsoleViewStoreRouter(
        consoleProperties: ConsoleProperties,
        resourceFactory: ObjectProvider<ReactorResourceFactory>,
        environment: Environment,
        lifecycle: RelayLifecycle,
    ): RouterFunction<ServerResponse> = ConsoleViewStoreRoutes.router(
        consoleProperties,
        RelayHttpClients.webClient(
            responseTimeout = consoleProperties.viewStore.timeout,
            resourceFactory = resourceFactory.ifAvailable,
        ),
        environment,
        lifecycle,
    )

    /** The publication feed the query nodes poll, a service route: `GET /analytics-catalog/publications`. */
    @Bean
    fun datasetPublicationsRoute(queries: ObjectProvider<NodeQueryApi>): DatasetPublicationsRoute =
        DatasetPublicationsRoute { queries.getObject() }

    /**
     * The service's one ClickHouse client, of `wow.clickhouse.*` as the Sink and the dataset backend read it: they use
     * it rather than each opening its own, and never close it; the context closes it.
     */
    // region shared-client
    @Bean(destroyMethod = "close")
    @OptIn(WowSpi::class)
    @ConditionalOnProperty(prefix = ClickHouseClients.PREFIX, name = ["endpoint"])
    fun analyticsCatalogClickHouseClient(environment: Environment): Client {
        val settings = Binder.get(environment)
            .bind(ClickHouseClients.PREFIX, Bindable.mapOf(String::class.java, String::class.java))
            .orElse(emptyMap())
            .orEmpty()
        return ClickHouseClients.of(settings)
    }
    // endregion

    /** The warehouse catalog: over `databases`, else `wow.clickhouse.database`, its one reader. */
    @Bean
    @OptIn(WowSpi::class)
    fun warehouseCatalog(
        client: ObjectProvider<Client>,
        properties: AnalyticsCatalogProperties,
        environment: Environment,
    ): WarehouseCatalog {
        val warehouse = client.ifAvailable ?: return WarehouseCatalog.NONE.also {
            logger.warn { "No ClickHouse client (wow.clickhouse.endpoint): the catalog has no warehouse table." }
        }
        val databases = properties.databases.filter { it.isNotBlank() }.ifEmpty {
            listOf(
                clickHouseSettings(environment)[ClickHouseClients.DATABASE.key]?.takeIf { it.isNotBlank() }
                    ?: ClickHouseClients.DATABASE.default,
            )
        }
        return ClickHouseWarehouseCatalog(warehouse, properties.connection, databases)
    }

    @Bean
    fun trustedWriters(properties: AnalyticsCatalogProperties): TrustedWriters =
        TrustedWriters.of(properties.trustedWriters)

    /**
     * Warns of the accounts outside the trusted writers that may insert into a database's `wow_catalog`, on the node
     * holding [INSERTERS_LEASE_GROUP].
     */
    @Bean
    @OptIn(WowSpi::class)
    @ConditionalOnProperty(prefix = ClickHouseClients.PREFIX, name = ["endpoint"])
    fun catalogInserterWatcher(
        client: ObjectProvider<Client>,
        catalog: WarehouseCatalog,
        properties: AnalyticsCatalogProperties,
        node: ObjectProvider<ServiceNode>,
        backends: ObjectProvider<HostBackends>,
    ): CatalogInserterWatcher {
        val leaseTtl = watchLeaseTtl(CatalogInserterWatcher.DEFAULT_INTERVAL)
        return CatalogInserterWatcher(
            client.getObject(),
            catalog.databases,
            properties.trustedWriters.filterValues { it.isNotEmpty() }.keys.toSet(),
            launch = { loop, round -> node.getObject().launchWorker(loop, round) },
            isLeader = { acquireWatchLease(node.getObject(), backends.ifAvailable, INSERTERS_LEASE_GROUP, leaseTtl) },
            releaseLeader = { releaseWatchLease(node.getObject(), backends.ifAvailable, INSERTERS_LEASE_GROUP) },
        )
    }

    @Bean
    fun knownAggregates(
        queries: ObjectProvider<NodeQueryApi>,
        manifest: ObjectProvider<Manifest>,
    ): KnownAggregates = QueriedKnownAggregates(
        local = { manifest.ifAvailable?.let(::aggregatesOf).orEmpty() },
        queries = { queries.getObject() },
    )

    private fun aggregatesOf(manifest: Manifest): Set<AggregateType> = manifest.contexts.flatMap { context ->
        context.aggregates.map { AggregateType(context.name, it.name) }
    }.toSet()

    @Bean
    fun datasetSources(queries: ObjectProvider<NodeQueryApi>): DatasetSources =
        QueriedDatasetSources { queries.getObject() }

    /**
     * The reference actions of the datasets' rows: the commands of the peers
     * `wow.peers` describes by their Manifest (`contract: manifest`), read with the service's [WowClient]
     * in `wow.peer.mode`, and sent as the caller through the node's [CommandClient], each context in its own mode:
     * the context's service routes, the edge mounts them from the Manifest. A caller is offered those of the datasets
     * this node serves it, as every bean that guards their queries decides ([CatalogDatasetReads]).
     */
    @Bean
    @OptIn(ExperimentalWowApi::class, WowSpi::class)
    fun datasetReferenceActions(
        queries: ObjectProvider<NodeQueryApi>,
        client: ObjectProvider<WowClient>,
        observers: ObjectProvider<Observer>,
        served: QueryDatasets,
        visibility: ObjectProvider<DatasetVisibility>,
        readers: ObjectProvider<ReadAuthorizer>,
        policies: ObjectProvider<DatasetPolicyResolver>,
    ): DatasetReferenceActions {
        // At the first call: a guard may read through the node, which mounts this bean's routes as it starts.
        val reads = lazy {
            CatalogDatasetReads(
                served,
                visibility.ifAvailable ?: DatasetVisibility.DEFAULT,
                ReadAuthorizer.allOf(readers.orderedStream().toList()),
                DatasetPolicyResolver.allOf(policies.orderedStream().toList()),
            )
        }
        return DatasetReferenceActions(
            datasets = { id ->
                queries.getObject().trusted().snapshots<DatasetState>().let {
                    it.state(it.type.ref(AnalyticsCatalogContext.TENANT_ID, id))?.state
                }
            },
            // No lambda: it would answer of the caller where it acts alone, and not of whose call it is.
            reads = object : DatasetReads {
                override suspend fun of(dataset: String, caller: Caller): DatasetRead = reads.value.of(dataset, caller)

                override suspend fun of(dataset: String, acting: Caller, origin: Caller): DatasetRead =
                    reads.value.of(dataset, acting, origin)
            },
            manifests = { context, caller -> client.getObject().manifestOf(context, caller) },
            described = { client.getObject().manifestPeers },
            observer = Observer.of(observers.orderedStream().toList()),
        )
    }

    /**
     * `GET /analytics-catalog/settings`: what a console offers depends on (`CatalogSettings`), the roles deciding as
     * [analyticsCatalogAuthorizer] has them decide.
     */
    @Bean
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun catalogSettingsRoute(
        catalog: WarehouseCatalog,
        properties: AnalyticsCatalogProperties,
        cosec: ObjectProvider<CoSecCommandAuthorizer>,
    ): CatalogSettingsRoute = CatalogSettingsRoute.of(catalog, properties, rolesDecide = cosec.ifAvailable == null)

    @Bean
    fun datasetWarehouse(client: ObjectProvider<Client>): DatasetWarehouse =
        client.ifAvailable?.let(::ClickHouseDatasetWarehouse) ?: DatasetWarehouse.NONE

    @Bean
    fun datasetPolicy(properties: AnalyticsCatalogProperties): DatasetPolicy =
        DatasetPolicy(
            database = properties.datasets.database,
            retention = properties.datasets.retention.toKotlinDuration(),
            approvePublications = properties.requirePublicationApproval,
            approveSources = properties.requireSourceApproval,
        )

    /**
     * Has every published dataset compiled again by this release's rules after the start, whether or not the warehouse
     * is watched or this node serves the datasets: what they protect is not a switch's to leave as it was.
     */
    @Bean
    @OptIn(WowSpi::class)
    fun datasetUpgradeRecompiler(
        queries: ObjectProvider<NodeQueryApi>,
        commands: ObjectProvider<CommandClient>,
        node: ObjectProvider<ServiceNode>,
    ): DatasetUpgradeRecompiler = DatasetUpgradeRecompiler(
        QueriedPublishedDatasets { queries.getObject() },
        { commands.getObject() },
        launch = { loop, round -> node.getObject().launchWorker(loop, round) },
    )

    @Bean
    @OptIn(ExperimentalWowApi::class, WowSpi::class)
    @ConditionalOnProperty(prefix = DATASETS, name = ["serving.enabled"], matchIfMissing = true)
    fun datasetPublicationWatcher(
        queries: ObjectProvider<NodeQueryApi>,
        datasets: QueryDatasets,
        properties: AnalyticsCatalogProperties,
        meters: ObjectProvider<MeterRegistry>,
        node: ObjectProvider<ServiceNode>,
    ): DatasetPublicationWatcher {
        val watcher = DatasetPublicationWatcher(
            { queries.getObject() },
            datasets,
            properties.datasets.refreshInterval,
            properties.datasets.reconcileInterval,
            launch = { loop, round -> node.getObject().launchWorker(loop, round) },
        )
        meters.ifAvailable?.let { registry ->
            Gauge.builder(DATASETS_SYNC_AGE, watcher) { watcher.syncAge() }
                .description("Seconds since the node last read the datasets' publications; NaN before the first read.")
                .baseUnit("seconds")
                .register(registry)
            Gauge.builder(DATASETS_PUBLICATION_LAG, watcher) { it.lag.toMillis() / MILLIS }
                .description("Seconds the newest publication the node applied took to be served.")
                .baseUnit("seconds")
                .register(registry)
            Gauge.builder(DATASETS_REFUSED, watcher) { it.refused.size.toDouble() }
                .description("Published datasets this node refused to serve.")
                .register(registry)
        }
        return watcher
    }

    /**
     * `datasetPublications`: out of service until the node read the datasets' publications once, then `DEGRADED` while
     * the last read failed (the node goes on serving the versions it has) or a listener has not followed a dataset's
     * last change (`failedCommits`, by dataset). Each failure is named by its class.
     */
    @Bean
    @ConditionalOnProperty(prefix = DATASETS, name = ["serving.enabled"], matchIfMissing = true)
    fun datasetPublicationsHealthIndicator(watcher: DatasetPublicationWatcher): HealthIndicator = HealthIndicator {
        val lastError = watcher.lastError
        val failedCommits = watcher.failedCommits
        val commitFailures = watcher.commitFailures
        val builder = if (watcher.synced) {
            val degraded = lastError != null || failedCommits.isNotEmpty()
            val serving = if (degraded) Health.status(DEGRADED) else Health.up()
            serving.withDetail("lastSuccess", Instant.ofEpochMilli(watcher.lastSuccess).toString())
            val refused = watcher.refused
            if (refused.isNotEmpty()) {
                serving.withDetail("refused", refused.keys.map { it.toString() })
            }
            serving
        } else {
            Health.outOfService().withDetail("reason", "the datasets' publications were never read")
        }
        lastError?.let { builder.withDetail("lastError", it) }
        if (commitFailures > 0 || failedCommits.isNotEmpty()) {
            builder.withDetail("commitFailures", commitFailures)
        }
        if (failedCommits.isNotEmpty()) {
            builder.withDetail("failedCommits", failedCommits.mapKeys { it.key.toString() }.toSortedMap())
        }
        builder.build()
    }

    /**
     * `catalogWatch`: `DEGRADED` (never `DOWN`) while any database or table fails to sync, ClickHouse insert grants
     * cannot be read, or untrusted accounts may insert into `wow_catalog`; `UP` otherwise (the catalog goes on
     * serving). Absent when `wow.analytics.catalog.watch.enabled=false`.
     */
    @Bean
    @ConditionalOnProperty(prefix = AnalyticsCatalogProperties.PREFIX, name = ["watch.enabled"], matchIfMissing = true)
    fun catalogWatchHealthIndicator(
        watcher: CatalogWatcher,
        inserters: ObjectProvider<CatalogInserterWatcher>,
    ): HealthIndicator = HealthIndicator {
        catalogWatchHealth(watcher.healthSnapshot(), inserters.ifAvailable?.healthSnapshot())
    }

    /**
     * `catalogInserters`: `DEGRADED` (never `DOWN`) while the ClickHouse insert grants cannot be read, untrusted
     * accounts may insert into a `wow_catalog`, or a configured database's `wow_catalog` is hidden or cannot be probed;
     * `UP` otherwise. Present wherever the [CatalogInserterWatcher] is, whatever `watch.enabled` says.
     */
    @Bean
    @OptIn(WowSpi::class)
    @ConditionalOnProperty(prefix = ClickHouseClients.PREFIX, name = ["endpoint"])
    fun catalogInsertersHealthIndicator(inserters: CatalogInserterWatcher): HealthIndicator = HealthIndicator {
        catalogInsertersHealth(inserters.healthSnapshot())
    }

    @Bean
    @OptIn(WowSpi::class)
    @ConditionalOnProperty(prefix = AnalyticsCatalogProperties.PREFIX, name = ["watch.enabled"], matchIfMissing = true)
    fun catalogWatcher(
        catalog: WarehouseCatalog,
        commands: ObjectProvider<CommandClient>,
        properties: AnalyticsCatalogProperties,
        queries: ObjectProvider<NodeQueryApi>,
        node: ObjectProvider<ServiceNode>,
        backends: ObjectProvider<HostBackends>,
        trustedWriters: TrustedWriters,
    ): CatalogWatcher {
        val leaseTtl = watchLeaseTtl(properties.refreshInterval)
        return CatalogWatcher(
            catalog,
            { commands.getObject() },
            properties.refreshInterval,
            QueriedCatalogSources { queries.getObject() },
            launch = { loop, round -> node.getObject().launchWorker(loop, round) },
            isLeader = { acquireWatchLease(node.getObject(), backends.ifAvailable, WATCH_LEASE_GROUP, leaseTtl) },
            releaseLeader = { releaseWatchLease(node.getObject(), backends.ifAvailable, WATCH_LEASE_GROUP) },
            trustedWriters = trustedWriters,
            leaseRenewEvery = leaseTtl.dividedBy(WATCH_LEASE_MULTIPLIER),
        )
    }

    /** The settings under `wow.clickhouse`, keys relative to it, as the Sink and the dataset backend read them. */
    @OptIn(WowSpi::class)
    private fun clickHouseSettings(environment: Environment): Map<String, String> =
        Binder.get(environment).bind(ClickHouseClients.PREFIX, Bindable.mapOf(String::class.java, String::class.java))
            .orElse(emptyMap())
            .orEmpty()

    companion object {
        /**
         * Requires a signed-in caller: in development, a request without a user is no caller here
         * ([DevelopmentCallerResolver] gives the anonymous one), so the edge answers it 401 on every route, as CoSec's
         * resolver has it answered, and the console asks who calls. The health probes and the console's assets are
         * not the edge's routes, and answer without a caller.
         */
        @Bean
        @JvmStatic
        fun requireSignedInCaller(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is DevelopmentCallerResolver) SignedInCallerResolver(bean) else bean
        }

        /** Wow's status between `UP` and `DOWN`: informative without taking readiness or liveness down. */
        val DEGRADED: Status = Status("DEGRADED")

        /** Dedicated maintenance lease group for [CatalogWatcher]; only nodes with watching enabled compete. */
        internal const val WATCH_LEASE_GROUP: String = "#analytics-catalog-watch"

        /** Dedicated maintenance lease group for [CatalogInserterWatcher]; independent of `watch.enabled`. */
        internal const val INSERTERS_LEASE_GROUP: String = "#analytics-catalog-inserters"

        /** The singleton partition of a watcher's maintenance lease group. */
        private const val WATCH_PARTITION: Int = 0
        private const val WATCH_LEASE_MULTIPLIER: Long = 3L
        private val MIN_WATCH_LEASE_TTL: Duration = Duration.ofSeconds(30)

        /** Computes the lease TTL for a watcher polling every [interval], spanning three ticks (at least 30 s). */
        internal fun watchLeaseTtl(interval: Duration): Duration =
            maxOf(interval.multipliedBy(WATCH_LEASE_MULTIPLIER), MIN_WATCH_LEASE_TTL)

        /**
         * Acquires or extends [groupName]'s singleton lease for [node] for [ttl], so only nodes actually running that
         * watcher compete for it. A node whose [backends] are absent or have no store for the catalog watches locally.
         */
        @OptIn(WowSpi::class)
        internal suspend fun acquireWatchLease(
            node: ServiceNode,
            backends: HostBackends?,
            groupName: String,
            ttl: Duration,
        ): Boolean {
            val leases = backends?.contexts?.get(AnalyticsCatalogContext.NAME)?.leases ?: return true
            val group = LeaseGroup.of(node.service, groupName)
            return leases.acquire(group, WATCH_PARTITION, node.node, ttl.toKotlinDuration()) != null
        }

        /** Releases [groupName]'s singleton lease held by [node] on graceful shutdown. */
        @OptIn(WowSpi::class)
        internal suspend fun releaseWatchLease(
            node: ServiceNode,
            backends: HostBackends?,
            groupName: String,
        ) {
            val leases = backends?.contexts?.get(AnalyticsCatalogContext.NAME)?.leases ?: return
            val group = LeaseGroup.of(node.service, groupName)
            leases.release(group, WATCH_PARTITION, node.node)
        }

        private fun isInsertersDegraded(inserters: CatalogInserterWatcher.HealthSnapshot?): Boolean =
            inserters != null && (
                inserters.grantsReadable == false ||
                    inserters.warnedDatabases.isNotEmpty() ||
                    inserters.hiddenCatalogDatabases.isNotEmpty() ||
                    inserters.failingCatalogDatabases.isNotEmpty()
                )

        internal fun catalogInsertersHealth(inserters: CatalogInserterWatcher.HealthSnapshot): Health {
            val builder = if (isInsertersDegraded(inserters)) Health.status(DEGRADED) else Health.up()
            appendInsertersHealth(builder, inserters)
            return builder.build()
        }

        internal fun catalogWatchHealth(
            watch: CatalogWatcher.HealthSnapshot,
            inserters: CatalogInserterWatcher.HealthSnapshot?,
        ): Health {
            val degraded = watch.failingDatabases.isNotEmpty() ||
                watch.failingTables.isNotEmpty() ||
                isInsertersDegraded(inserters)
            val builder = if (degraded) Health.status(DEGRADED) else Health.up()
            builder.withDetail("watching", watch.watching)
            if (watch.watching) {
                watch.lastAllSucceededAt?.let { builder.withDetail("lastSuccess", it.toString()) }
            }
            if (watch.failingDatabases.isNotEmpty()) {
                builder.withDetail("failingDatabases", watch.failingDatabases)
            }
            if (watch.failingTables.isNotEmpty()) {
                builder.withDetail("failingTables", watch.failingTables)
            }
            if (inserters != null) {
                appendInsertersHealth(builder, inserters)
            }
            return builder.build()
        }

        private fun appendInsertersHealth(
            builder: Health.Builder,
            inserters: CatalogInserterWatcher.HealthSnapshot,
        ) {
            inserters.grantsReadable?.let { builder.withDetail("grantsReadable", it) }
            if (inserters.grantsReadable == false) {
                inserters.grantsError?.let { builder.withDetail("grantsError", it) }
            }
            if (inserters.warnedDatabases.isNotEmpty()) {
                builder.withDetail("untrustedInserterDatabases", inserters.warnedDatabases)
            }
            if (inserters.hiddenCatalogDatabases.isNotEmpty()) {
                builder.withDetail("hiddenCatalogDatabases", inserters.hiddenCatalogDatabases)
            }
            if (inserters.failingCatalogDatabases.isNotEmpty()) {
                builder.withDetail("failingCatalogDatabases", inserters.failingCatalogDatabases)
            }
        }

        const val PREFIX: String = AnalyticsCatalogProperties.PREFIX
        const val DATASETS: String = "${AnalyticsCatalogProperties.PREFIX}.datasets"

        /** Gauge, in seconds: since the node last read the datasets' publications. Named apart from the keys. */
        const val DATASETS_SYNC_AGE: String = "wow.analytics.catalog.datasets.sync.age"

        /** Gauge, in seconds: how long the newest publication the node applied took to be served. */
        const val DATASETS_PUBLICATION_LAG: String = "wow.analytics.catalog.datasets.publication.lag"

        /** Gauge: published datasets this node refused to serve. */
        const val DATASETS_REFUSED: String = "wow.analytics.catalog.datasets.refused"
        private const val MILLIS = 1000.0

        private val logger = KotlinLogging.logger {}
    }
}
