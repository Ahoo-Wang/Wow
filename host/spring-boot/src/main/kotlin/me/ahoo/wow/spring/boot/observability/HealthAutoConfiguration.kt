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

package me.ahoo.wow.spring.boot.observability

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.runtime.health.ComponentHealth
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import me.ahoo.wow.spring.boot.transport.SinkAutoConfiguration
import me.ahoo.wow.spring.boot.transport.SinkPreparationLifecycle
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.health.contributor.CompositeHealthContributor
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthContributor
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.util.ClassUtils
import kotlin.time.toKotlinDuration

/**
 * The node's health in Spring Boot Actuator, when the application has Actuator's health support
 * (`spring-boot-starter-actuator`), unless `wow.health.enabled=false` ([HealthProperties]):
 *
 * - a [NodeHealth] of the node, sampling from the bean's start to its end (it samples nothing while the node does
 *   not run);
 * - the contributor `wow`: one indicator per component (`node`, `ownership`, `stores`, `topics`, `subscriptions`,
 *   `schedules`, `maintenance`, `loops`, `executor`, `liveness`, plus `sinks` when the node runs sinks), each `UP`,
 *   `DEGRADED` (Spring Boot's status aggregation leaves it out, so it does not change a group's status) or `DOWN`, the
 *   parts of each in its details;
 *   and `queries`, each store's query bulkhead (its limit and write pressure), `DEGRADED` while an adaptive limit cannot
 *   be evaluated or a dataset's last change failed to commit, never `DOWN`, which no probe group reads;
 * - `wowReadiness`, [NodeHealth.readiness], and `wowLiveness`, [NodeHealth.liveness], which
 *   [HealthGroupsEnvironmentPostProcessor] adds to Actuator's availability probe groups: `/actuator/health/readiness`
 *   is `readinessState` and `wowReadiness`, `/actuator/health/liveness` is `livenessState` and `wowLiveness`;
 *   `/actuator/health/wow` is the `wow` contributor (a group cannot share its name).
 *
 * What a response shows beyond the status follows Actuator's own rules (`management.endpoint.health.show-details`,
 * `never` by default, and the web exposure): the host exposes no detail on the public port the application did not
 * ask for, and the details hold no message or address, only counts, states, names and exception class names.
 */
@AutoConfiguration(after = [WowAutoConfiguration::class, SinkAutoConfiguration::class])
@ConditionalOnClass(name = [HEALTH_INDICATOR])
@ConditionalOnBooleanProperty(name = [HealthGroupsEnvironmentPostProcessor.ENABLED], matchIfMissing = true)
class HealthAutoConfiguration {
    /**
     * The node's health, made at the start whatever `spring.main.lazy-initialization` says: its refusals of a
     * configuration (`parked-degraded-at` past `wow.node.max-parked`, a stall timeout not longer than the reconcile
     * timeout, an option that does not read) refuse the start, never the first health probe; and it samples from the
     * start, as without lazy initialization.
     */
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnMissingBean
    @Lazy(false)
    @InternalWowApi
    fun wowNodeHealth(
        node: ServiceNode,
        properties: WowProperties,
        sampler: NodeSampler,
        parts: ObjectProvider<NodeReadinessPart>,
    ): NodeHealth {
        val parkedDegradedAt = properties.health.subscriptions.parkedDegradedAt
        configCheck(
            parkedDegradedAt <= sampler.maxParked,
            "wow.health.subscriptions.parked-degraded-at",
            parkedDegradedAt,
            "Set it to at most wow.node.max-parked (${sampler.maxParked}), which the node counts parked entries up to.",
        ) { "wow.health.subscriptions.parked-degraded-at is $parkedDegradedAt, past wow.node.max-parked." }
        // A stuck reconcile makes the node leave the members first, so it never restarts holding its leases (#6852).
        val stallTimeout = properties.health.liveness.stallTimeout.toKotlinDuration()
        val reconcileTimeout = node.options.cluster.reconcileTimeout
        configCheck(
            stallTimeout > reconcileTimeout,
            "wow.health.liveness.stall-timeout",
            stallTimeout,
            "Set it longer than wow.cluster.reconcile-timeout ($reconcileTimeout), so a stuck node leaves the members " +
                "before its liveness fails.",
        ) { "wow.health.liveness.stall-timeout is $stallTimeout, not longer than wow.cluster.reconcile-timeout." }
        val options = configured("wow.health") { properties.health.options(properties.node.sampleInterval) }
        val readinessParts = parts.orderedStream().toList().map { part -> { part.health() } }
        return NodeHealth(node, sampler, options, readinessParts = readinessParts)
    }

    /**
     * `wow`: every component of the node's health, and `queries`, the stores' query bulkheads, the datasets' failed
     * changes, and query observer failure counts, when the node queries its stores, serves datasets, or runs a
     * [QueryEngine] ([queriesHealth]).
     */
    @Bean(WOW_CONTRIBUTOR)
    @InternalWowApi
    fun wowHealthContributor(
        health: NodeHealth,
        queries: ObjectProvider<QueryStores>,
        limits: ObjectProvider<AdaptiveQueryLimits>,
        datasets: ObjectProvider<QueryDatasets>,
        sinks: ObjectProvider<SinkPreparationLifecycle>,
        engine: ObjectProvider<QueryEngine>,
    ): HealthContributor {
        val components: MutableMap<String, HealthContributor> = COMPONENTS.associateWithTo(LinkedHashMap()) { name ->
            HealthIndicator { toHealth(health.health().components.first { it.name == name }) }
        }
        val stores = queries.ifAvailable ?: QueryStores()
        val served = datasets.ifAvailable
        val queryEngine = engine.ifAvailable
        if (stores.all.isNotEmpty() || served != null || queryEngine != null) {
            val adaptive = limits.orderedStream().toList()
            components[QUERIES] = HealthIndicator { queriesHealth(stores, adaptive, served, queryEngine) }
        }
        sinks.ifAvailable?.takeIf { it.hasTargets }?.let { lifecycle ->
            components[SINKS] = HealthIndicator { toHealth(lifecycle.health()) }
        }
        return CompositeHealthContributor.fromMap(components)
    }

    /** `wowReadiness`: whether the node can serve traffic. */
    @Bean(READINESS_INDICATOR)
    @InternalWowApi
    fun wowReadinessHealthIndicator(health: NodeHealth): HealthIndicator =
        HealthIndicator { toHealth(health.readiness()) }

    /** `wowLiveness`: whether the node is stuck. */
    @Bean(LIVENESS_INDICATOR)
    @InternalWowApi
    fun wowLivenessHealthIndicator(health: NodeHealth): HealthIndicator =
        HealthIndicator { toHealth(health.liveness()) }

    @InternalWowApi
    companion object {
        const val WOW_CONTRIBUTOR: String = "wowHealthContributor"
        const val READINESS_INDICATOR: String = "wowReadinessHealthIndicator"
        const val LIVENESS_INDICATOR: String = "wowLivenessHealthIndicator"

        /** Wow's status between `UP` and `DOWN`, which Actuator's default aggregation does not order. */
        val DEGRADED: Status = Status("DEGRADED")

        private val COMPONENTS = listOf(
            NodeHealth.NODE,
            NodeHealth.OWNERSHIP,
            NodeHealth.STORES,
            NodeHealth.SECONDARY_STORES,
            NodeHealth.TOPICS,
            NodeHealth.SUBSCRIPTIONS,
            NodeHealth.SCHEDULES,
            NodeHealth.MAINTENANCE,
            NodeHealth.LOOPS,
            NodeHealth.EXECUTOR,
            NodeHealth.LIVENESS,
        )

        /** The `queries` component of `wow`; informative, so it never takes a group down. */
        const val QUERIES: String = "queries"

        /** The `sinks` component of `wow` when the node configures sinks. */
        internal const val SINKS: String = SinkPreparationLifecycle.SINKS

        /**
         * Each store's query bulkhead: its limit, what runs and waits, and, when it adapts, its write pressure and its
         * failed evaluations; the changes of [datasets] a listener failed to commit; and [engine]'s observer failure
         * counts when any query observer callback has failed. `DEGRADED` while the last evaluation of a limit ([limits]
         * runs them) or the last change of a dataset failed, each named with the failure's class, never its message;
         * `UP` otherwise.
         */
        fun queriesHealth(
            stores: QueryStores,
            limits: AdaptiveQueryLimits? = null,
            datasets: QueryDatasets? = null,
            engine: QueryEngine? = null,
        ): Health = queriesHealth(stores, listOfNotNull(limits), datasets, engine)

        fun queriesHealth(
            stores: QueryStores,
            limits: Collection<AdaptiveQueryLimits>,
            datasets: QueryDatasets? = null,
            engine: QueryEngine? = null,
        ): Health {
            val failing = linkedMapOf<String, String>()
            limits.forEach { failing.putAll(it.failingStores) }
            stores.limits.forEach { limit ->
                limit.lastEvaluationFailure?.let { failing[limit.bulkhead.store] = it }
            }
            val details = LinkedHashMap<String, Any>(storeDetails(stores, failing))
            val failedCommits = datasets?.failedCommits.orEmpty()
            val commitFailures = datasets?.commitFailures ?: 0L
            if (commitFailures > 0 || failedCommits.isNotEmpty()) {
                details["datasetCommitFailures"] = commitFailures
            }
            if (failedCommits.isNotEmpty()) {
                details["failedDatasetCommits"] = failedCommits.mapKeys { it.key.toString() }.toSortedMap()
            }
            val observerFailures = engine?.observerFailures
            val observerFailureCount = observerFailures?.failures ?: 0L
            if (observerFailureCount > 0) {
                details["observerFailures"] = observerFailureCount
                observerFailures?.lastFailure?.let { details["lastObserverFailure"] = it }
            }
            val status = if (failing.isEmpty() && failedCommits.isEmpty()) Status.UP else DEGRADED
            return Health.status(status).withDetails(details).build()
        }

        /** What [queriesHealth] says of each store, by its name; [failing] gives the class of its limit's failure. */
        private fun storeDetails(stores: QueryStores, failing: Map<String, String>): Map<String, Any> {
            val limits = stores.limits.associateBy { it.bulkhead.store }
            return stores.all.associateBy { it.store }.toSortedMap().mapValues { (name, bulkhead) ->
                val details = linkedMapOf<String, Any>(
                    "limit" to bulkhead.limit,
                    "ceiling" to bulkhead.ceiling,
                    "running" to bulkhead.running,
                    "queued" to bulkhead.queued,
                    "adaptive" to (name in limits),
                )
                limits[name]?.let { limit ->
                    details["floor"] = limit.floor
                    details["pressure"] = limit.pressed
                    details["decreases"] = limit.decreases
                    limit.lastSample.appendP90?.let { details["appendP90Millis"] = it.inWholeMilliseconds }
                    limit.lastSample.baseline?.let { details["appendBaselineMillis"] = it.inWholeMilliseconds }
                    details["waitingForConnection"] = limit.lastSample.waitingForConnection
                    details["evaluationFailures"] = limit.evaluationFailures
                    failing[name]?.let { details["lastEvaluationFailure"] = it }
                }
                details
            }
        }

        /** [component] as Actuator's health: its status, its details, and each part's status and details under its name. */
        fun toHealth(component: ComponentHealth): Health {
            val details = LinkedHashMap<String, Any?>(component.details)
            component.components.forEach { details[it.name] = detailsOf(it) }
            return Health.status(statusOf(component.status)).withDetails(details.filterValues { it != null }).build()
        }

        private fun detailsOf(component: ComponentHealth): Map<String, Any?> {
            val details = linkedMapOf<String, Any?>("status" to component.status.name)
            details += component.details.filterValues { it != null }
            component.components.forEach { details[it.name] = detailsOf(it) }
            return details
        }

        fun statusOf(status: HealthStatus): Status = when (status) {
            HealthStatus.UP -> Status.UP
            HealthStatus.DEGRADED -> DEGRADED
            HealthStatus.DOWN -> Status.DOWN
        }
    }
}

/**
 * Adds the node's health to Actuator's groups, as defaults the application's own settings replace:
 * `management.endpoint.health.group.readiness.include=readinessState,wowReadiness`,
 * and `management.endpoint.health.group.liveness.include=livenessState,wowLiveness`. Only when [HealthAutoConfiguration] contributes them: Actuator
 * and its health support on the class path, `wow.health.enabled` not false, and the availability probes not turned
 * off (`management.endpoint.health.probes.enabled`), whose `readinessState` and `livenessState` the groups name.
 */
internal class HealthGroupsEnvironmentPostProcessor : EnvironmentPostProcessor {
    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val classLoader = application.classLoader
        if (!ClassUtils.isPresent(HEALTH_INDICATOR, classLoader) || !ClassUtils.isPresent(ENDPOINT, classLoader)) {
            return
        }
        // A setting that does not convert adds nothing: the properties' bean refuses a `wow.*` one, and Actuator turns
        // its probes off for a probes value other than `true`, so the groups would name indicators it never makes.
        if (WowProperties.ofOrNull(environment)?.health?.enabled != true || probes(environment) != true) {
            return
        }
        val defaults = DEFAULTS.filterKeys { !environment.containsProperty(it) }
        if (defaults.isNotEmpty()) {
            environment.propertySources.addLast(MapPropertySource(SOURCE, defaults))
        }
    }

    companion object {
        const val SOURCE: String = "wowHealthGroups"
        const val ENABLED: String = "wow.health.enabled"
        const val PROBES: String = "management.endpoint.health.probes.enabled"
        private const val ENDPOINT = "org.springframework.boot.actuate.endpoint.annotation.Endpoint"
        private const val GROUP = "management.endpoint.health.group"

        /** The members of the probe groups, unless the application names them. */
        val DEFAULTS: Map<String, Any> = linkedMapOf(
            "$GROUP.readiness.include" to "readinessState,wowReadiness",
            "$GROUP.liveness.include" to "livenessState,wowLiveness",
        )

        /**
         * Whether the availability probes are on (by default); null when the setting does not convert to a boolean,
         * which Actuator reads as off (its probes are on only for `true`).
         */
        private fun probes(environment: ConfigurableEnvironment): Boolean? = try {
            Binder.get(environment).bind(PROBES, Boolean::class.javaObjectType).orElse(true)
        } catch (refused: BindException) {
            null
        }
    }
}

/** Actuator's health support, present only when the application has it. */
internal const val HEALTH_INDICATOR = "org.springframework.boot.health.contributor.HealthIndicator"

/**
 * A part of the node's readiness that the host's own work adds beside the node's ([NodeHealth.readiness]), such as its
 * query indexes' builds: a bean of the host's, present only where that work runs. It reads what the work recorded and
 * never calls a store.
 */
@InternalWowApi
fun interface NodeReadinessPart {
    fun health(): ComponentHealth
}
